package com.weatherwidget.desktop

import androidx.compose.material.icons.filled.DataUsage
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.WaterDrop
import com.weatherwidget.data.local.desktop.SwitchRefreshLog
import com.weatherwidget.shared.util.DayTap
import com.weatherwidget.shared.util.PreviousLocationToggle
import com.weatherwidget.shared.util.SettingsRefreshAllSources
import com.weatherwidget.shared.util.UserRefreshStampKey
import com.weatherwidget.shared.util.WeatherSourceOrdering
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import com.weatherwidget.data.model.ForecastProduct
import com.weatherwidget.data.model.ForecastSnapshot
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.model.DataStatus
import com.weatherwidget.data.model.deriveDataStatus
import com.weatherwidget.data.model.isOfflineException
import com.weatherwidget.data.model.isOfflineExceptionName
import com.weatherwidget.shared.util.LocationChangePaintPolicy
import com.weatherwidget.shared.util.PreferredSourceHome
import com.weatherwidget.shared.graph.ZoomStage
import com.weatherwidget.shared.util.DayClickResolver
import com.weatherwidget.shared.util.NoHourlyChecker
import com.weatherwidget.shared.util.TemperatureInterpolator
import com.weatherwidget.shared.util.Log
import com.weatherwidget.shared.util.WeatherConditionResolver
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopDbPaths
import com.weatherwidget.data.local.desktop.CurrentTempStatus
import com.weatherwidget.data.local.desktop.CurrentTempStatusLog
import com.weatherwidget.data.remote.SourceErrorDetails
import com.weatherwidget.data.local.desktop.DesktopQuotaState
import com.weatherwidget.data.remote.RateLimitNotice
import com.weatherwidget.data.remote.QuotaNotice
import com.weatherwidget.data.remote.FetchErrorCode
import com.weatherwidget.data.remote.GoogleQuota
import com.weatherwidget.data.remote.IpGeolocationApi
import com.weatherwidget.data.remote.NominatimApi
import com.weatherwidget.desktop.theme.WeatherDarkColorScheme
import com.weatherwidget.desktop.theme.WeatherTypography
import com.weatherwidget.util.NavigationUtils
import io.ktor.client.plugins.HttpTimeout
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import javax.swing.SwingUtilities
import androidx.compose.runtime.CompositionLocalProvider
import com.weatherwidget.shared.util.RefreshNotice
import com.weatherwidget.shared.util.ViewingActualsRefresh
import com.weatherwidget.shared.util.ViewingForecastRefresh
import com.weatherwidget.shared.util.RefreshOutcome
import com.weatherwidget.shared.util.UserRefreshThrottle
import com.weatherwidget.shared.observations.ActualsProviderResolver
import kotlin.math.roundToInt

private const val TAG = "Main"

/** Oldest timestamp present in a loaded forecast (oldest observation or hourly point), or null. */
private fun oldestLoadedMs(f: ForecastSnapshot): Long? =
    listOfNotNull(
        f.raw.rawObservations.minOfOrNull { it.timestamp },
        f.raw.hourly.minOfOrNull { it.dateTime },
    ).minOrNull()

internal fun runDesktopUiApplication() = application {
    // Rename the AWT Event Dispatch Thread (which handles Compose UI) to be equally descriptive.
    SwingUtilities.invokeLater {
        Thread.currentThread().name = "WeatherUI"
    }

    MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
        val startupSmoke = remember { System.getProperty("weatherwidget.desktop.startupSmoke") == "true" }
        val configStore = remember { DesktopConfigStore() }
        var config by remember { mutableStateOf(configStore.load()) }

        // Publish settings to the ActualsProviderResolver seam on load and on every change, rather
        // than having the blend re-read the config file nine times a paint.
        DisposableEffect(Unit) {
            DesktopActualsPreference.install()
            onDispose { }
        }
        LaunchedEffect(config) {
            DesktopActualsPreference.publish(config)
        }

        // Persistence layer
        val weatherDb = remember { DesktopWeatherDatabase(DesktopDbPaths.defaultDbPath()).apply { initialize() } }
        val weatherDao = remember { DesktopWeatherDao(weatherDb) }
        remember(weatherDao) {
            com.weatherwidget.shared.util.AppLog.install { tag, message, level ->
                DesktopAppLogQueue.write("app_log") { weatherDao.log(tag, message, level) }
            }
            DesktopSourceViews.install(weatherDao)
            DesktopSourceSwitch.install(weatherDao)
            DesktopAppLogQueue.install(weatherDao)
        }
        // The four-second refresh toast every window shows (plans/261015-refresh-queued-toast-all-surfaces.md).
        val refreshNotice = remember { RefreshNoticeState(log = { DesktopAppLogQueue.log(RefreshNotice.TAG, it, "INFO") }) }
        RefreshNoticeExpiry(refreshNotice)

        remember(weatherDao) {
            com.weatherwidget.widget.CurrentTemperatureResolver.dbLogger = { tag, message, level ->
                // Persistence boundary: VERBOSE (high-frequency render/poll trace) stays ephemeral
                // (console/autostart log) and is never persisted, keeping the DB log sparse. DEBUG+ persist,
                // queued: written inline, a row held this process's cache reload for the 5 s busy timeout.
                if (level != "VERBOSE") DesktopAppLogQueue.log(tag, message, level)
            }
        }

        var popupVisible by remember { mutableStateOf(config != null) }
        // Edge-triggered show counter: a boolean can't re-fire an effect when it's already
        // true, so bump this on every show request to reliably raise an already-open window.
        var showRequestId by remember { mutableStateOf(0) }
        var dataUpdateCount by remember { mutableStateOf(0) }
        val rainStartBannerStore = remember { RainStartBannerStore() }
        var rainStartBanner by remember { mutableStateOf(rainStartBannerStore.load()) }
        LaunchedEffect(dataUpdateCount, popupVisible, showRequestId) {
            rainStartBanner = withContext(Dispatchers.IO) { rainStartBannerStore.load() }
        }
        // Once a local day, what the shared estimator makes of source_view_days (checked on each
        // data update; the helper skips when today's line is already written).
        LaunchedEffect(dataUpdateCount, config) {
            config?.let { DesktopSourceViews.logDailyIfDue(it.effectiveSources) }
        }

        LaunchedEffect(config) {
            Log.i(TAG, "config loaded: config != null is ${config != null}")
        }
        var pickerVisible by remember { mutableStateOf(config == null) }
        var pickerShowRequestId by remember { mutableStateOf(0) }
        var settingsVisible by remember { mutableStateOf(false) }
        var settingsShowRequestId by remember { mutableStateOf(0) }
        var comparisonVisible by remember { mutableStateOf(false) }
        var comparisonShowRequestId by remember { mutableStateOf(0) }
        // Day the forecast-history window opens on. Seeded from the hourly graph's viewed center
        // date (Android parity: TemperatureTouchTargets passes centerTime.toLocalDate()), so
        // opening history while viewing a past day lands on THAT day, not today.
        var comparisonInitialDate by remember { mutableStateOf(LocalDate.now()) }
        var currentObservationsVisible by remember { mutableStateOf(false) }
        var currentObservationsShowRequestId by remember { mutableStateOf(0) }
        var appLogsVisible by remember { mutableStateOf(false) }
        var appLogsShowRequestId by remember { mutableStateOf(0) }
        var iconGalleryVisible by remember { mutableStateOf(false) }
        var iconGalleryShowRequestId by remember { mutableStateOf(0) }
        var usageStatsVisible by remember { mutableStateOf(false) }
        var usageStatsShowRequestId by remember { mutableStateOf(0) }
        var simLoopVisible by remember { mutableStateOf(false) }
        var radarVisible by remember { mutableStateOf(false) }
        // Owned here rather than in either child window: full refresh work runs on uiScope and
        // survives closing Settings or Stations/Observations.
        var refreshInFlight by remember { mutableStateOf(false) }
        // Keyed by UserRefreshStampKey (source at the site), not the bare source id:
        // plans/261122-user-refresh-stamps-per-site.md.
        val lastUserRefreshMsByKey = remember { mutableStateMapOf<String, Long>() }
        val desktopClients = remember { DesktopClients(weatherDao) }
        // Held as a top-level remember so SettingsWindow can call friendlyName() directly for the
        // reverse-geocoded location label, without going through the higher-level LocationResolver
        // wrapper that LocationPicker uses.
        val sharedLocationResolver = remember {
            com.weatherwidget.data.repository.SharedLocationResolver(
                nominatimApi = NominatimApi(desktopClients.httpClient, desktopClients.json),
                ipGeolocationApi = IpGeolocationApi(desktopClients.httpClient, desktopClients.json),
                googleGeocodingApi = com.weatherwidget.data.remote.GoogleGeocodingApi(
                    httpClient = desktopClients.httpClient,
                    json = desktopClients.json,
                ) {
                    config?.settings?.apiKeys?.get(WeatherSource.GOOGLE_WEATHER.id)?.takeIf { it.isNotBlank() }
                        ?: DesktopApiKeys.DEFAULTS[WeatherSource.GOOGLE_WEATHER.id].orEmpty()
                },
            )
        }
        val locationResolver = remember {
            LocationResolver(
                phoneLocator = PhoneLocator(),
                timezoneLocator = TimezoneLocator(),
                sharedLocationResolver = sharedLocationResolver,
            )
        }

        var forecast by remember { mutableStateOf<ForecastSnapshot?>(null) }
        var dataStatus by remember { mutableStateOf<DataStatus>(DataStatus.Loading) }
        // Place name of a location-picker save whose new site had nothing cached; drives the
        // "Getting weather for {place}…" interstitial until the first fetch lands (or fails).
        // Android parity: WidgetStateManager.getPendingLocationFetch.
        var pendingLocationLabel by remember { mutableStateOf<String?>(null) }
        // When the picker saved: the daemon's location-change result counts only from here.
        var pendingLocationPickedAtMs by remember { mutableStateOf(0L) }
        // One tick per daemon location-change result ([DesktopLocationRefreshResult]).
        val locationRefreshTicks = remember { kotlinx.coroutines.flow.MutableStateFlow(0) }
        // Transient "Fetching older data…" banner shown while an on-demand deep-history pull runs.
        var historyFetchToast by remember { mutableStateOf<String?>(null) }
        // "Getting weather for {place}…" over the cached graph while a picker save's fetch runs;
        // takes precedence over historyFetchToast in the popup's single banner slot.
        var locationBanner by remember { mutableStateOf<LocationBanner?>(null) }
        var noDataSourceId by remember { mutableStateOf<String?>(null) }
        // While a picker save's fetch runs, a cache reload for the new site that can't draw today
        // (nothing cached, or two-week-old rows) must not replace the previous site's graph under
        // the banner with an empty one. Every reload path goes through this.
        fun holdForLocationChange(snapshot: ForecastSnapshot): Boolean =
            (pendingLocationLabel != null || locationBanner != null) &&
                !LocationChangePaintPolicy.hasTodayRow(snapshot.raw.daily, LocalDate.now())
        var currentTempFetchError by remember { mutableStateOf<String?>(null) }
        // The shared pill drawn over the graph for [currentTempFetchError] (its text is the details
        // card the pill opens). Null for the warm-up notice, which has no pill.
        var currentTempFetchPill by remember { mutableStateOf<DesktopFailurePill?>(null) }
        // What the pill's details card shows (shared [SourceErrorDetails], as Android's error page).
        var currentTempFetchDetails by remember { mutableStateOf<SourceErrorDetails.Content?>(null) }
        // True when the failure is offline-classified during the post-wake grace window: the banner
        // renders as a calm "waiting for network" notice instead of a hard error.
        var currentTempFetchIsWarmup by remember { mutableStateOf(false) }
        // Banner state lives only in this UI process; without a durable transition row the
        // "did a banner appear during that resume?" question is unanswerable after the fact.
        var lastLoggedBannerState by remember { mutableStateOf("none") }
        val uiScope = rememberCoroutineScope()
        // User refreshes start here (the rule Android shares): a fetch outlives whatever window asked.
        val refreshRunner = remember(uiScope) {
            com.weatherwidget.shared.util.UserRefreshRunner(uiScope) { tag, message, level -> weatherDao.log(tag, message, level) }
        }
        val currentConfig = config
        // Every fetch that stores data runs in the daemon: this process exits 400 ms after its last
        // window closes (plans/261112-desktop-fetches-run-in-daemon.md). It only waits for the reply.
        val fetchClient = remember { DaemonFetchClient(appDataDir()) }
        // One per process, like Android's: one fetch per source at a time.
        val tapForecastRun = remember { com.weatherwidget.shared.util.TapForecastRefreshRun(System::currentTimeMillis) }

        val weatherService = remember(currentConfig?.lat, currentConfig?.lon, currentConfig?.settings?.weatherSource, currentConfig?.settings?.apiKeys, currentConfig?.personalStationWeight()) {
            currentConfig?.let {
                DesktopWeatherService(it.lat, it.lon, it.displaySource, it.settings.apiKeys, weatherDao, isForeground = true, nowcastStore = DesktopNowcast.store, radarNowStore = DesktopRadarNow.store, tafStore = DesktopTaf.store, personalStationWeight = it.personalStationWeight())
            }
        }
        val repository = remember(weatherService, currentConfig?.lat, currentConfig?.lon, currentConfig?.settings?.weatherSource, currentConfig?.settings?.personalStationDiscount, currentConfig?.settings?.cloudCoverHour) {
            val service = weatherService
            currentConfig?.let { cfg ->
                service?.let {
                    DesktopWeatherRepository(
                        it, weatherDao, cfg.lat, cfg.lon, cfg.displaySource, cfg.personalStationWeight(),
                        cloudCoverHour = { cfg.settings.cloudCoverHour },
                        radarNowSampler = it.radarNowSampler,
                    )
                }
            }
        }

        val wakeViewingGate = remember { WakeViewingGate() }
        val viewingCheckInFlight = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
        val viewingTriggerCallback = remember { java.util.concurrent.atomic.AtomicReference<((String, RefreshNoticeSurface) -> Unit)?>(null) }
        fun triggerViewedSourceCheck(origin: String, surface: RefreshNoticeSurface = RefreshNoticeSurface.POPUP) {
            viewingTriggerCallback.get()?.invoke(origin, surface)
        }
        fun armPostWakeViewingCheck() {
            val wakeId = wakeViewingGate.onWake(popupVisible) ?: return
            uiScope.launch {
                delay(DesktopViewingTriggers.POST_WAKE_FALLBACK_MS)
                if (wakeViewingGate.consumeOnFallback(wakeId, popupVisible)) {
                    triggerViewedSourceCheck("popup_wake", RefreshNoticeSurface.POPUP)
                }
            }
        }
        fun consumePostWakeViewingCheckIfPending() {
            if (wakeViewingGate.consumeOnDataUpdate(popupVisible)) {
                triggerViewedSourceCheck("popup_wake", RefreshNoticeSurface.POPUP)
            }
        }

        // Single reload path shared by every "data changed" trigger — socket push, file watch, resume
        // heartbeat, popup show. Re-reads the DB cache into Compose state; loadCached() reflects the
        // live DB, so this is always current. rememberUpdatedState keeps the repository reference fresh
        // so a lambda captured once (e.g. in a LaunchedEffect(Unit) watcher) still sees the latest repo.
        val currentRepository = rememberUpdatedState(repository)
        val currentConfigState = rememberUpdatedState(currentConfig)
        val snapshotCache = remember { DesktopSnapshotCache() }
        val reloadDeduplicator = remember { DesktopReloadDeduplicator() }
        var activeReloadJob by remember { mutableStateOf<Job?>(null) }
        // Shared UI wall clock passed to the header status resolver and hourly TemperatureGraph.
        // Advanced on every STATUS_TICK_MS boundary AND synced on every data reload / wake / resume
        // so a monotonic delay() frozen across suspend can never clip fresh observations.
        var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
        val statusClock = remember { DesktopStatusClock(nowMs) }
        var clockResyncEpoch by remember { mutableStateOf(0) }
        var statusUpdateCount by remember { mutableStateOf(0) }
        var uiNotifyConnected by remember { mutableStateOf(false) }
        fun syncUiClock(now: Long = System.currentTimeMillis(), reason: String) {
            val prev = nowMs
            val result = statusClock.sync(now)
            nowMs = result.nowMs
            if (result.resyncTicker) {
                clockResyncEpoch++
                Log.i(
                    TAG,
                    "UI clock resynced ($reason): prev=$prev now=$now scheduled=${result.previousBoundaryMs} deltaMs=${now - prev}",
                )
            }
        }
        // The one way a finished load reaches the popup: only from the repository still selected.
        // false = dropped, see [DesktopSnapshotPublish].
        fun publishIfCurrent(repo: DesktopWeatherRepository, snapshot: ForecastSnapshot, origin: String): Boolean {
            val current = currentRepository.value
            if (DesktopSnapshotPublish.isCurrent(repo, current)) {
                forecast = snapshot
                syncUiClock(reason = "publish:$origin")
                currentConfigState.value?.let { cfg ->
                    snapshotCache.put(DesktopSnapshotCache.keyFor(cfg, snapshot.sourceId), snapshot)
                }
                DesktopSourceSwitch.onDataShown(snapshot.sourceId)
                return true
            }
            val line = DesktopSnapshotPublish.dropLine(repo.sourceId, current?.sourceId, origin)
            Log.i(TAG, "${DesktopSnapshotPublish.DROP_TAG} $line")
            DesktopAppLogQueue.log(DesktopSnapshotPublish.DROP_TAG, line, "INFO")
            return false
        }
        // The selected source has no rows here (loadCached returned null). Keeping the old snapshot
        // would leave one source's forecast under another's name, for good if the fetch fails. Startup
        // and location changes have their own screens. [fetchEnded]: without a cache the daemon always
        // fetches and only notifies when that ends, so a notification with still no rows means it
        // found none.
        fun adoptEmptySource(repo: DesktopWeatherRepository, fetchEnded: Boolean) {
            val current = forecast ?: return
            if (pendingLocationLabel != null || locationBanner != null) return
            val currentIsEmpty = current.raw.hourly.isEmpty() && current.raw.daily.isEmpty()
            if (current.sourceId == repo.sourceId && !currentIsEmpty) return
            if (current.sourceId != repo.sourceId && !publishIfCurrent(repo, repo.emptySnapshot(), "empty_source")) return
            if (fetchEnded) noDataSourceId = repo.sourceId
        }
        val reloadCachedForecast: (String) -> Unit = remember {
            fn@{ reason: String ->
                if (!reloadDeduplicator.shouldRun(reason)) return@fn
                val repo = currentRepository.value ?: return@fn
                snapshotCache.invalidateAll()
                activeReloadJob?.cancel()
                activeReloadJob = uiScope.launch {
                    try {
                        val cached = repo.loadCached()
                        if (cached == null) {
                            adoptEmptySource(repo, fetchEnded = reason == "socket:push" || reason == "watch")
                        }
                        cached?.takeUnless { holdForLocationChange(it) }?.let {
                            // Dropped when a switch landed during this load: the new repository's own
                            // load is already running, so no reload here.
                            if (publishIfCurrent(repo, it, "reload:$reason")) {
                                // The daemon's own fetch for a just-picked site can land before the
                                // UI-side one: rows are here, so the interstitial (or the error it
                                // became) is over.
                                if (dataStatus is DataStatus.FetchingLocation || dataStatus is DataStatus.Error) {
                                    dataStatus = DataStatus.Live(System.currentTimeMillis())
                                }
                            }
                        }
                        syncUiClock(reason = "reload:$reason")
                        dataUpdateCount++
                        if (reason != "show" && !reason.startsWith("stale_publish:")) {
                            consumePostWakeViewingCheckIfPending()
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Reload cache ($reason) failed: ${e.message}")
                    }
                }
            }
        }

        // A fetch finished for a repository no longer selected: nothing else will repaint, because the
        // new repository's load already ran, so read its rows now.
        fun publishOrReload(repo: DesktopWeatherRepository, snapshot: ForecastSnapshot, origin: String) {
            if (!publishIfCurrent(repo, snapshot, origin)) reloadCachedForecast("stale_publish:$origin")
        }

        /** The source the daemon's switch refresh fetched ([SwitchRefreshLog]); [fallback] without a row. */
        fun switchResultSource(fallback: WeatherSource): WeatherSource =
            weatherDao.getLatestSwitchRefreshResult()
                ?.let { (_, message) -> SwitchRefreshLog.parseSourceId(message) }
                ?.let(WeatherSource::fromId)
                ?: fallback

        /** The daemon's refresh after a source switch, on the popup: the click is the UI's, the fetch is not. */
        fun announceSwitchRefresh(signal: SwitchRefreshSignal) {
            val origin = "source_switch"
            // The state, not currentConfig: the socket client keeps this closure across source switches.
            val source = WeatherSource.fromDisplaySource(config?.displaySource ?: "")
            when (signal) {
                SwitchRefreshSignal.QUEUED ->
                    refreshNotice.show(RefreshNotice.Queued(RefreshNotice.Kind.FORECAST, source.shortDisplayName), RefreshNoticeSurface.POPUP, origin, source.id)
                // The fetched source, not the displayed one: a switch onward while it fetched made the
                // popup say "Couldn't refresh NWS" over an Open-Meteo timeout (2026-11-12).
                SwitchRefreshSignal.REFRESHED -> {
                    val fetched = switchResultSource(source)
                    refreshNotice.showOutcome(RefreshOutcome.Refreshed, fetched.shortDisplayName, RefreshNoticeSurface.POPUP, origin, fetched.id)
                }
                SwitchRefreshSignal.FAILED -> {
                    val fetched = switchResultSource(source)
                    refreshNotice.showOutcome(failedOutcome(weatherDao, fetched.id), fetched.shortDisplayName, RefreshNoticeSurface.POPUP, origin, fetched.id)
                }
            }
        }

        // Non-lossy daemon → UI push: reload the instant the daemon signals a change, and on every
        // (re)connect (which catches a change that landed while disconnected — daemon restart, resume).
        // Complements the lossy `.data-updated` file watcher below. Keyed on the reload lambda so a
        // repository change rebinds the client with a fresh reload target.
        DisposableEffect(reloadCachedForecast) {
            val active = java.util.concurrent.atomic.AtomicBoolean(true)
            val client = UiNotifyClient(
                appDataDir(),
                onSwitchRefresh = { signal -> uiScope.launch { announceSwitchRefresh(signal) } },
                onLocationRefresh = { locationRefreshTicks.value++ },
                onWake = {
                    uiScope.launch {
                        syncUiClock(reason = "socket:wake")
                        dataUpdateCount++
                        armPostWakeViewingCheck()
                    }
                },
                onStatusUpdated = {
                    uiScope.launch {
                        val now = System.currentTimeMillis()
                        val prev = nowMs
                        val result = statusClock.recordTick(now)
                        nowMs = result.nowMs
                        if (result.resyncTicker) {
                            clockResyncEpoch++
                            Log.i(
                                TAG,
                                "UI clock resynced (socket:status): prev=$prev now=$now scheduled=${result.previousBoundaryMs} deltaMs=${now - prev}",
                            )
                        }
                        statusUpdateCount++
                    }
                },
                onConnectionChanged = { connected ->
                    if (active.get()) {
                        uiScope.launch {
                            if (active.get()) uiNotifyConnected = connected
                        }
                    }
                },
            ) { reason -> reloadCachedForecast("socket:$reason") }
            client.start()
            onDispose {
                active.set(false)
                client.close()
            }
        }

        // Reload whenever the popup is (re)shown, so looking at it always yields current data even if a
        // push/watch event was somehow missed. showRequestId starts at 0 (no show yet) and bumps per show.
        LaunchedEffect(showRequestId) {
            if (showRequestId > 0) reloadCachedForecast("show")
        }

        // Helper to save config and notify the daemon
        val saveConfigAndNotify = remember {
            { newConfig: DesktopConfig, source: String ->
                val prev = config
                val resolution = resolveDesktopConfigSave(prev, newConfig, source)
                val effective = resolution.config

                // app_logs rows for the breadcrumbs below, written only after the save and the trigger
                // (commitDesktopConfigSave).
                val pendingLogRows = mutableListOf<Pair<String, String>>()
                if (prev != null) {
                    val settingsChanges = resolution.settingsChanges
                    if (settingsChanges.isNotEmpty()) {
                        val line = "CONFIG_SAVE source=$source settings-fields-changed: " +
                            settingsChanges.joinToString(", ")
                        val level = if (source == "settings" || source == "settings-close") "INFO" else "WARN"
                        if (source == "settings" || source == "settings-close") Log.i(TAG, line) else Log.w(TAG, line)
                        // Persist the same breadcrumb to the queryable app_logs DB. This bug was invisible
                        // there because CONFIG_SAVE went only to the console/autostart file.
                        pendingLogRows += "source=$source settings-fields-changed: ${settingsChanges.joinToString(", ")}" to level
                    }

                    // Positive proof the merge is working: a non-settings writer carried stale settings
                    // values that were corrected before persisting. The label is persisted too: without
                    // it the app_logs row read exactly like a settings wipe (2026-11-21).
                    val mergedAway = resolution.mergedAwaySettings
                    if (mergedAway.isNotEmpty()) {
                        val line = "CONFIG_SAVE source=$source merged-away-stale-settings: " +
                            mergedAway.joinToString(", ")
                        Log.i(TAG, line)
                        pendingLogRows += "source=$source merged-away-stale-settings: ${mergedAway.joinToString(", ")}" to "INFO"
                    }

                    // Non-settings fields (window geometry, zoom, view mode, …). Every change goes to the
                    // console; only LOST fields (DesktopConfig lostFields) are persisted, as WARN, so window
                    // drags do not flood app_logs (plans/261121-desktop-location-change-freshness-and-config-clobber.md).
                    val topLevel = resolution.topLevelChanges
                    if (topLevel.isNotEmpty()) {
                        val line = "CONFIG_SAVE source=$source top-level-fields-changed: " + topLevel.joinToString(", ")
                        val lost = topLevel.lostFields()
                        if (lost.isEmpty()) {
                            Log.i(TAG, line)
                        } else {
                            Log.w(TAG, line)
                            pendingLogRows += "source=$source top-level-fields-lost: ${lost.joinToString(", ")}" to "WARN"
                        }
                    }
                }

                commitDesktopConfigSave(
                    save = {
                        configStore.save(effective)
                        config = effective
                        // Sync cache-hit swap on source toggle: update forecast in the same
                        // Compose state snapshot as config so Compose skips Frame #1 (new label
                        // over old graph) and draws the new source on the very first frame.
                        if (prev != null && effective.displaySource != prev.displaySource &&
                            effective.lat == prev.lat && effective.lon == prev.lon
                        ) {
                            val cached = snapshotCache.get(DesktopSnapshotCache.keyFor(effective, effective.displaySource))
                            if (cached != null && !holdForLocationChange(cached)) {
                                forecast = cached
                                syncUiClock(reason = "source_switch")
                                DesktopSourceSwitch.onDataShown(cached.sourceId)
                            }
                        }
                        DesktopLocationChangeFeedback.pendingPlaceName(source, prev, effective)?.let { place ->
                            pendingLocationPickedAtMs = System.currentTimeMillis()
                            pendingLocationLabel = place
                        }
                    },
                    signalDaemon = {
                        runCatching {
                            val trigger = appDataDir().resolve(CONFIG_CHANGED_TRIGGER)
                            java.nio.file.Files.writeString(trigger, "", java.nio.charset.StandardCharsets.UTF_8)
                        }
                    },
                    logRows = pendingLogRows,
                    // DesktopAppLogQueue is the background writer, so hand the rows over directly.
                    logExecutor = { it.run() },
                    log = { message, level -> DesktopAppLogQueue.log("CONFIG_SAVE", message, level) },
                )
                if (DesktopViewingTriggers.isViewingInteractionConfigChange(prev, effective, source)) {
                    triggerViewedSourceCheck("popup_interaction", RefreshNoticeSurface.POPUP)
                }
                // A source cycle shows no notice, whatever the daemon fetches for it (user, 2026-10-15).
                Unit
            }
        }


        // On-demand deep-history pull: fired by WidgetPopup when the hourly graph is zoomed/panned
        // past cached data. Runs in this UI process's own repository (no daemon IPC); on success it
        // reloads the cache so the graph extends. The in-flight flag + repository's own depth guard
        // keep rapid zoom ticks from stacking fetches; needsDeeperHistory avoids flashing the toast
        // when the requested span is already covered.
        var historyFetchInFlight by remember { mutableStateOf(false) }
        val onNeedHistory: (Int) -> Unit = remember(repository) {
            fn@{ neededBackHours: Int ->
                val repo = repository ?: return@fn
                if (historyFetchInFlight || !repo.needsDeeperHistory(neededBackHours)) return@fn
                historyFetchInFlight = true
                val oldestBefore = forecast?.let { oldestLoadedMs(it) }
                historyFetchToast = "Fetching older data…"
                val shownAt = System.currentTimeMillis()
                weatherDao.log(
                    "HISTORY_FETCH_TOAST",
                    "action=shown neededBackHours=$neededBackHours source=${currentConfig?.displaySource}",
                    "INFO",
                )
                uiScope.launch {
                    try {
                        val cfg = currentConfig ?: return@launch
                        val fetched = fetchClient.send(
                            FetchRequest(FetchRequest.Kind.HISTORY_DEPTH, cfg.displaySource, cfg.lat, cfg.lon, "history_zoom", "history_depth", backHours = neededBackHours),
                        ).changed
                        if (fetched) repo.loadCached()?.let { publishOrReload(repo, it, "history") }
                        // The DB already holds all retained history (loadCached reads the full window),
                        // and an on-demand fetch can only add RECENT obs (NWS serves ~7 days), never
                        // older. So if the oldest loaded point didn't move further back, there is
                        // genuinely no older data — tell the user that instead of implying a fetch.
                        val oldestAfter = forecast?.let { oldestLoadedMs(it) }
                        val extended = oldestAfter != null && oldestBefore != null && oldestAfter < oldestBefore
                        historyFetchToast = if (extended) null else "Reached end of stored history"
                        weatherDao.log(
                            "HISTORY_FETCH_TOAST",
                            "action=${if (extended) "cleared" else "end_of_history"} fetched=$fetched " +
                                "neededBackHours=$neededBackHours shownMs=${System.currentTimeMillis() - shownAt}",
                            "INFO",
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "On-demand history fetch failed: ${e.message}")
                        historyFetchToast = "Couldn't load older data"
                        weatherDao.log("HISTORY_FETCH_TOAST", "action=failed neededBackHours=$neededBackHours ${e.message}", "WARN")
                    } finally {
                        historyFetchInFlight = false
                    }
                }
            }
        }
        // Daily-view tap on a day whose hourly the displayed source has not stored. Google keeps
        // 72 h and fetches a later day here (HourlyOnDemand); every other source already holds its
        // whole horizon, so there is nothing to fetch and this resolves from memory. The completion
        // callback always fires so the popup never strands on its "Fetching…" banner.
        val onNeedHourlyRefresh: (LocalDate, (List<HourlyForecast>) -> Unit) -> Unit = remember(repository) {
            { date: LocalDate, onComplete: (List<HourlyForecast>) -> Unit ->
                val repo = repository
                if (repo == null) {
                    onComplete(forecast?.raw?.hourly ?: emptyList())
                } else {
                    uiScope.launch {
                        try {
                            val cfg = currentConfig
                            val changed = cfg != null && fetchClient.send(
                                FetchRequest(FetchRequest.Kind.HOURLY_DAY, cfg.displaySource, cfg.lat, cfg.lon, "day_tap", "day_hourly", date = date.toString()),
                            ).changed
                            if (changed) repo.loadCached()?.let { publishOrReload(repo, it, "day_hourly") }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e(TAG, "On-demand hourly fetch failed: ${e.message}")
                        } finally {
                            onComplete(forecast?.raw?.hourly ?: emptyList())
                        }
                    }
                }
            }
        }

        // Auto-dismiss the transient end-of-history / failure messages (a successful extend clears the
        // toast immediately).
        LaunchedEffect(historyFetchToast) {
            if (historyFetchToast == "Couldn't load older data" || historyFetchToast == "Reached end of stored history") {
                kotlinx.coroutines.delay(3000)
                historyFetchToast = null
            }
        }

        // Exit on close logic:
        val anyWindowOpen = popupVisible || pickerVisible || settingsVisible || comparisonVisible || currentObservationsVisible || appLogsVisible || iconGalleryVisible || simLoopVisible || radarVisible
        LaunchedEffect(anyWindowOpen) {
            if (!anyWindowOpen) {
                Log.i(TAG, "All windows closed. Ephemeral UI process exiting...")
                // Grace period for Compose/EDT teardown before hard exit.
                kotlin.concurrent.thread(isDaemon = true, name = "quit-hard-exit") {
                    Thread.sleep(400)
                    kotlin.system.exitProcess(0)
                }
                desktopClients.close()
                exitApplication()
            }
        }

        // Load cached forecast once, then run a resume-aware safety-net reload. The socket push and
        // the `.data-updated` watcher are the primary update paths; this loop bounds the damage of a
        // missed event (or a dead watcher) instead of leaving the UI stale forever. Two hazards it
        // must survive: a missed notification, and suspend/resume. It ticks at a SHORT cadence rather
        // than one long delay() because delay() runs on the monotonic clock and freezes during
        // suspend — a single long sleep would not fire promptly on wake. Each tick reloads when either
        // the fallback interval elapsed OR a suspend-sized wall-clock jump reveals we just resumed
        // (isSuspendJump, mirroring the daemon's heartbeat). That closes the hole where a laptop woke,
        // the daemon re-fetched, but its notification was dropped and the UI's timer was frozen.
        LaunchedEffect(repository) {
            val repo = repository ?: return@LaunchedEffect
            try {
                noDataSourceId = null
                val cfg = currentConfigState.value
                val cacheKey = cfg?.let { DesktopSnapshotCache.keyFor(it, repo.sourceId) }
                val memoryCached = cacheKey?.let { snapshotCache.get(it) }
                if (memoryCached != null && forecast === memoryCached) {
                    // Already applied synchronously inside saveConfigAndNotify on the click.
                    DesktopSourceSwitch.onDataShown(memoryCached.sourceId)
                } else {
                    val cached = if (memoryCached != null) {
                        memoryCached
                    } else {
                        Log.i(TAG, "Loading cached data...")
                        repo.loadCached()?.also { loaded ->
                            if (cacheKey != null) snapshotCache.put(cacheKey, loaded)
                        }
                    }
                    if (cached == null) adoptEmptySource(repo, fetchEnded = false)
                    if (cached != null && !holdForLocationChange(cached)) {
                        forecast = cached
                        syncUiClock(reason = "initial_cache")
                        DesktopSourceSwitch.onDataShown(cached.sourceId)
                        val lastFetch = if (memoryCached != null) {
                            (dataStatus as? DataStatus.Live)?.updatedAt ?: System.currentTimeMillis()
                        } else {
                            cfg?.let { weatherDao.getLastSuccessfulFetch(it.settings.weatherSource, it.lat, it.lon) } ?: System.currentTimeMillis()
                        }
                        dataStatus = DataStatus.Live(lastFetch)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load initial cache: ${e.message}")
            }

            var lastReloadMs = System.currentTimeMillis()
            var expectedMs = System.currentTimeMillis()
            while (true) {
                delay(UI_FALLBACK_TICK_MS)
                val now = System.currentTimeMillis()
                val gapMs = now - expectedMs
                val resumed = isSuspendJump(UI_FALLBACK_TICK_MS, gapMs, SUSPEND_JUMP_SLACK_MS)
                expectedMs = now
                if (resumed || statusClock.hasMissedBoundary(now)) {
                    syncUiClock(now, reason = if (resumed) "fallback:resume" else "fallback:missed_boundary")
                }
                if (resumed) {
                    armPostWakeViewingCheck()
                }
                if (!resumed && now - lastReloadMs < UI_FALLBACK_RELOAD_MS) continue
                if (!fallbackReloadAdmitted(resumed)) continue
                try {
                    snapshotCache.invalidateAll()
                    repo.loadCached()?.takeUnless { holdForLocationChange(it) }?.let { loaded ->
                        publishIfCurrent(repo, loaded, "fallback")
                    }
                    // Also re-evaluates the status banner (see the dataUpdateCount-keyed effect).
                    dataUpdateCount++
                    lastReloadMs = now
                    if (resumed) Log.i(TAG, "UI resume detected (gap=${gapMs}ms) — reloaded cache.")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Fallback cache reload failed: ${e.message}")
                }
            }
        }

        // Background pre-warm of DesktopSnapshotCache for the other visible sources at this site,
        // so even the very first click on an API hits RAM synchronously instead of waiting on SQLite.
        // Waits briefly so initial popup paint settles first; cancels cleanly on site/settings/data change.
        LaunchedEffect(
            currentConfig?.lat,
            currentConfig?.lon,
            currentConfig?.settings?.visibleSources,
            currentConfig?.settings?.personalStationDiscount,
            currentConfig?.settings?.actualsProviders,
            dataUpdateCount,
        ) {
            val cfg = currentConfig ?: return@LaunchedEffect
            val service = weatherService ?: return@LaunchedEffect
            delay(600)
            val sources = cfg.effectiveSources
            for (srcId in sources) {
                val key = DesktopSnapshotCache.keyFor(cfg, srcId)
                if (snapshotCache.get(key) != null) continue
                try {
                    val prewarmRepo = DesktopWeatherRepository(
                        service,
                        weatherDao,
                        cfg.lat,
                        cfg.lon,
                        srcId,
                        cfg.personalStationWeight(),
                        cloudCoverHour = { cfg.settings.cloudCoverHour },
                        radarNowSampler = service.radarNowSampler,
                    )
                    val loaded = prewarmRepo.loadCached()
                    if (loaded != null) {
                        snapshotCache.put(key, loaded)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.v(TAG, "Pre-warm loadCached($srcId) skipped: ${e.message}")
                }
                kotlinx.coroutines.yield()
            }
        }

        // Setup-driven location change (Android parity: LocationUpdater.paintInterstitialIfUncached).
        // Keyed on the repository so it runs after the new site's repository exists. Every picker
        // move is confirmed and fetched here, in the UI process, so its outcome is known:
        //  - the new site has a forecast row for today → show its cached graph at once, no banner
        //    (switching home ↔ work must not blank it, nor claim to be loading what is shown);
        //  - it does not → drop the snapshot (the previous city, or a stale one with nothing in the
        //    visible window — that painted an empty graph for 26 s on 2026-09-28) and show the
        //    full-screen interstitial naming the place.
        // The window fetches nothing: the daemon's `.config-changed` launch refresh is the one fetch,
        // deciding by LocationChangeRefreshPolicy (shared with Android) against the new site's own
        // last fetch. A move with a drawable cache needs nothing more here. Otherwise the window waits
        // for the daemon's result for this site (DesktopLocationRefreshResult): success → Live;
        // failure or no answer → an Error naming the place, or a brief failure banner over the cache.
        LaunchedEffect(repository, pendingLocationLabel) {
            val label = pendingLocationLabel ?: return@LaunchedEffect
            val repo = repository ?: return@LaunchedEffect
            val cfg = currentConfig ?: return@LaunchedEffect
            if (!LocationChangePaintPolicy.isSameSite(cfg.lat to cfg.lon, repo.latitude, repo.longitude)) {
                // Stale repository from before recomposition; the keyed rerun handles the new one.
                return@LaunchedEffect
            }
            // Named from the label when it leads with the place; otherwise "the new location" until
            // the reverse lookup (the same compact name Android's save toast uses) fills it in.
            var place = LocationChangePaintPolicy.shortPlaceNameOrNull(label)
            val token = Any()
            fun ownsBanner() = locationBanner?.token === token
            try {
                val cached = runCatching { repo.loadCached() }.getOrNull()
                val decision = DesktopLocationChangeFeedback.decide(cached, hasRenderOnScreen = forecast != null, LocalDate.now())
                if (decision.feedback == LocationChangePaintPolicy.Feedback.INTERSTITIAL) {
                    LocationChangePaintPolicy.log(LocationChangePaintPolicy.Action.RENDER_INTERSTITIAL, label, write = weatherDao::log)
                    forecast = null
                    dataStatus = DataStatus.FetchingLocation(DesktopLocationChangeFeedback.placePhrase(place))
                } else if (decision.adoptCached) {
                    // The new site's own graph is the feedback; a "Getting weather for…" banner over
                    // it read as still loading (2026-09-29). The refresh below runs silently.
                    LocationChangePaintPolicy.log(LocationChangePaintPolicy.Action.CACHE_ADOPTED, label, write = weatherDao::log)
                    forecast = cached
                    dataStatus = DataStatus.Live(System.currentTimeMillis())
                } else {
                    LocationChangePaintPolicy.log(LocationChangePaintPolicy.Action.BANNER_SHOWN, label, "under=previous_site", write = weatherDao::log)
                    locationBanner = LocationBanner(token, DesktopLocationChangeFeedback.fetchingMessage(place))
                }
                val naming = if (place != null) null else launch {
                    val friendly = runCatching {
                        sharedLocationResolver.friendlyName(repo.latitude, repo.longitude)
                    }.getOrNull() ?: return@launch
                    place = friendly
                    if (ownsBanner() && locationBanner?.failed == false) {
                        locationBanner = LocationBanner(token, DesktopLocationChangeFeedback.fetchingMessage(friendly))
                    }
                    if (dataStatus is DataStatus.FetchingLocation) {
                        dataStatus = DataStatus.FetchingLocation(friendly)
                    }
                }
                if (decision.adoptCached) {
                    naming?.cancel()
                    return@LaunchedEffect
                }
                refreshInFlight = true
                try {
                    val ok = kotlinx.coroutines.withTimeoutOrNull(LOCATION_REFRESH_WAIT_MS) {
                        locationRefreshTicks.map {
                            withContext(Dispatchers.IO) {
                                DesktopLocationRefreshResult.since(weatherDao, repo.latitude, repo.longitude, pendingLocationPickedAtMs)
                            }
                        }.filterNotNull().first()
                    }
                    if (ok == true) {
                        repo.loadCached()?.let { publishIfCurrent(repo, it, "location_change") }
                        dataStatus = DataStatus.Live(System.currentTimeMillis())
                        dataUpdateCount++
                        LocationChangePaintPolicy.log(LocationChangePaintPolicy.Action.CLEARED, label, write = weatherDao::log)
                        if (ownsBanner()) locationBanner = null
                    } else {
                        val why = if (ok == null) "no_result_in_${LOCATION_REFRESH_WAIT_MS / 1000}s" else "daemon_fetch_failed"
                        LocationChangePaintPolicy.log(LocationChangePaintPolicy.Action.RENDER_ERROR, label, why, write = weatherDao::log)
                        val phrase = DesktopLocationChangeFeedback.placePhrase(place)
                        if (dataStatus is DataStatus.FetchingLocation) {
                            dataStatus = DataStatus.Error("Couldn\u2019t get weather for $phrase \u2014 check the network, then Refresh")
                        }
                        if (ownsBanner()) {
                            locationBanner = LocationBanner(token, DesktopLocationChangeFeedback.failedMessage(place), failed = true)
                        }
                    }
                } finally {
                    refreshInFlight = false
                    naming?.cancel()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Superseded (another pick, or a repository rebuild): don't strand our banner.
                if (ownsBanner()) locationBanner = null
                throw e
            } finally {
                if (pendingLocationLabel == label) pendingLocationLabel = null
            }
        }

        // A failure banner is informational: show it briefly, then get out of the way.
        LaunchedEffect(locationBanner) {
            val banner = locationBanner ?: return@LaunchedEffect
            if (banner.failed) {
                kotlinx.coroutines.delay(4000)
                if (locationBanner === banner) locationBanner = null
            }
        }

        LaunchedEffect(repository, config, forecast, dataUpdateCount, showRequestId) {
            val repo = repository ?: return@LaunchedEffect
            val activeConfig = config ?: return@LaunchedEffect
            val controller = DesktopStatusBannerController(
                scope = this,
                weatherDao = weatherDao,
                config = { config },
                onStateChanged = { state ->
                    currentTempFetchError = state.error
                    currentTempFetchPill = state.pill
                    currentTempFetchDetails = state.details
                    currentTempFetchIsWarmup = state.isWarmup
                },
                lastLoggedBannerState = lastLoggedBannerState,
                onLogBannerState = { state, prev ->
                    weatherDao.log("CURR_TEMP_BANNER", "state=$state (was $prev)", "INFO")
                    lastLoggedBannerState = state
                },
            )
            controller.updateStatus()
        }

        // Surface the popup for any show request. Bumping showRequestId edge-triggers the
        // raise-to-front effect even when the window is already visible (just buried).
        fun requestShowPopup() {
            popupVisible = true
            showRequestId++
        }

        fun quit() {
            // Signal daemon to quit first
            runCatching {
                val quitFile = appDataDir().resolve(QUIT_TRIGGER)
                java.nio.file.Files.writeString(quitFile, "", java.nio.charset.StandardCharsets.UTF_8)
            }
            // Spawn hard-exit daemon thread first so it runs even if EDT teardown or HTTP close hangs.
            kotlin.concurrent.thread(isDaemon = true, name = "quit-hard-exit") {
                Thread.sleep(400)
                kotlin.system.exitProcess(0)
            }
            desktopClients.close()
            exitApplication()
        }

        // Fallback signal path alongside the socket push: see [DataUpdateWatcher].
        DataUpdateWatcher(
            onShowRequested = ::requestShowPopup,
            onDataUpdated = { reloadCachedForecast("watch") },
        )


        // Fallback time ticker when disconnected from the daemon's ui-notify.sock (standalone UI
        // or daemon restart). While connected, the daemon drives STATUS_TICK_MS by pushing
        // STATUS_TICK_BYTE *after* committing current_status, so the UI never races the daemon's
        // SQLite write on the same :00.000 boundary. Keyed on clockResyncEpoch so any missed
        // wall-clock boundary across suspend cancels a frozen monotonic delay().
        LaunchedEffect(clockResyncEpoch, uiNotifyConnected) {
            if (uiNotifyConnected) return@LaunchedEffect
            while (true) {
                val waitMs = statusClock.scheduleNextDelayMs(System.currentTimeMillis())
                kotlinx.coroutines.delay(waitMs)
                nowMs = System.currentTimeMillis()
            }
        }

        // Phase 3: consume the daemon-published snapshot; fall back to the values loadCached()
        // already resolved when the daemon hasn't published yet (e.g. startup/preview paths, or
        // when switching sources before the daemon publishes).
        val publishedStatus = remember(forecast, currentConfig, nowMs, dataUpdateCount, statusUpdateCount) {
            val cfg = currentConfig
            if (cfg != null) weatherDao.getCurrentStatus(cfg.lat, cfg.lon, cfg.displaySource) else null
        }
        val effectiveDisplayValues = remember(publishedStatus, forecast, nowMs) {
            com.weatherwidget.widget.CurrentStatusPolicy.resolve(
                status = publishedStatus,
                snapshot = forecast,
                nowMs = nowMs,
            )
        }
        val resolvedCurrentTemp = effectiveDisplayValues.currentTemp
        val resolvedDeltaFromYesterday = effectiveDisplayValues.deltaFromYesterday

        // Main window's icon: the current temperature. Other windows show a glyph (WindowIcons.kt).
        val textMeasurer = remember { createTrayTextMeasurer() }
        val appIcon = remember(resolvedCurrentTemp, currentConfig?.settings?.useCelsius) {
            val useCelsius = currentConfig?.settings?.useCelsius
                ?: com.weatherwidget.shared.util.UnitDefaults.defaultUseCelsius(java.util.Locale.getDefault())
            TemperatureTrayPainter(resolvedCurrentTemp, textMeasurer, useCelsius)
        }

        LaunchedEffect(startupSmoke) {
            if (startupSmoke) {
                exitApplication()
            }
        }

        /**
         * A refresh's ending, on the surface that asked: "Google refreshed · Hourly forecast quota used ·
         * resets 12 AM" — the shared rule Android uses
         * (plans/261016-history-refresh-outcome-shared-desktop-parity.md).
         */
        fun announceRefreshDone(origin: String, sourceId: String, ok: Boolean, startedAtMs: Long, surface: RefreshNoticeSurface = refreshNoticeSurface(origin)) {
            val outcome = historyRefreshOutcome(weatherDao, sourceId, ok, startedAtMs)
            weatherDao.log(
                RefreshOutcome.DONE_TAG,
                RefreshOutcome.doneLine(ok, "source=$sourceId", System.currentTimeMillis() - startedAtMs, outcome),
                RefreshOutcome.doneLevel(ok),
            )
            if (origin == "settings") {
                refreshNotice.showAllSourcesOutcome(outcome, surface, origin)
            } else {
                refreshNotice.showOutcome(outcome, WeatherSource.fromId(sourceId).shortDisplayName, surface, origin, sourceId)
            }
        }

        fun announceSettingsRefreshDone(
            origin: String,
            refreshedSourceId: String,
            failedSourceIds: List<String>,
            succeededCount: Int,
            startedAtMs: Long,
            surface: RefreshNoticeSurface = refreshNoticeSurface(origin),
        ) {
            if (failedSourceIds.isEmpty()) {
                announceRefreshDone(origin, refreshedSourceId, ok = true, startedAtMs, surface)
                return
            }
            val now = System.currentTimeMillis()
            val outcome: RefreshOutcome = if (failedSourceIds.size == 1) {
                failedOutcome(weatherDao, failedSourceIds.single(), now)
            } else {
                RefreshOutcome.Failed()
            }
            val text = SettingsRefreshAllSources.outcomeText(
                failedSourceIds = failedSourceIds,
                succeededCount = succeededCount,
                shortName = { WeatherSource.fromId(it).shortDisplayName },
                singleFailedText = { id ->
                    RefreshOutcome.text(
                        outcome as RefreshOutcome.Failed,
                        WeatherSource.fromId(id).shortDisplayName,
                        ::formatClockTime,
                        nowMs = now,
                    )
                },
            )
            weatherDao.log(
                RefreshOutcome.DONE_TAG,
                RefreshOutcome.doneLine(false, "source=${failedSourceIds.joinToString(",")}", now - startedAtMs, outcome),
                RefreshOutcome.doneLevel(false),
            )
            refreshNotice.showAllSourcesOutcome(outcome, surface, origin, customText = text)
        }

        // Opening the popup, interacting inside it, focusing it, resuming while visible, or opening
        // Forecast Comparison / Observations are the desktop moments the user is known to be
        // looking: the source refreshes past the limit and says so (ViewingForecastRefresh;
        // user, 2026-11-01), and actual temperature follows the unified battery-aware viewing rule
        // (ViewingActualsRefresh).
        val viewingForecastRequests = remember { java.util.concurrent.ConcurrentHashMap<String, Long>() }
        val viewingActualsRequests = remember { java.util.concurrent.ConcurrentHashMap<String, Long>() }
        suspend fun checkViewedSource(origin: String, surface: RefreshNoticeSurface) {
            val repo = repository
            val cfg = currentConfig
            if (repo == null || cfg == null || refreshInFlight) return
            if (!viewingCheckInFlight.compareAndSet(false, true)) return
            try {
                val power = withContext(Dispatchers.IO) { PowerDetector.getPowerState() }
                val nowMs = System.currentTimeMillis()
                val forecastHost = DesktopViewingForecastHost(weatherDao, cfg.displaySource, cfg.lat, cfg.lon, power, viewingForecastRequests) {
                    val source = WeatherSource.fromDisplaySource(cfg.displaySource)
                    val startedAtMs = System.currentTimeMillis()
                    refreshNotice.show(RefreshNotice.Queued(RefreshNotice.Kind.FORECAST, source.shortDisplayName), surface, origin, source.id)
                    try {
                        val viewed = refreshRunner.start("viewing_refresh") {
                            fetchClient.send(FetchRequest(FetchRequest.Kind.FORECAST, cfg.displaySource, cfg.lat, cfg.lon, origin, "viewing_forecast_stale"))
                            repo.loadCached()
                        }.await()
                        viewed?.let { publishOrReload(repo, it, origin) }
                        dataUpdateCount++
                        notifyRefreshRequested()
                        announceRefreshDone(origin, source.id, ok = true, startedAtMs, surface)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        weatherDao.log("VIEWING_FORECAST", "failed ${e::class.simpleName}: ${e.message}", "WARN")
                        dataUpdateCount++
                        announceRefreshDone(origin, source.id, ok = false, startedAtMs, surface)
                    }
                }
                withContext(Dispatchers.IO) { ViewingForecastRefresh.run(forecastHost, origin, nowMs) }

                val actualsHost = DesktopViewingActualsHost(weatherDao, cfg.displaySource, cfg.lat, cfg.lon, power, viewingActualsRequests, nowMs) {
                    try {
                        val response = fetchClient.send(
                            FetchRequest(FetchRequest.Kind.OBSERVATIONS, cfg.displaySource, cfg.lat, cfg.lon, origin, "viewing_actuals:$origin"),
                        )
                        if (response.changed) {
                            repo.loadCached()?.let { publishOrReload(repo, it, origin) }
                            dataUpdateCount++
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        weatherDao.log(ViewingActualsRefresh.LOG_TAG, "failed ${e::class.simpleName}: ${e.message}", "WARN")
                    }
                }
                withContext(Dispatchers.IO) { ViewingActualsRefresh.run(actualsHost, origin, nowMs) }
            } finally {
                viewingCheckInFlight.set(false)
            }
        }
        SideEffect {
            viewingTriggerCallback.set { origin, surface ->
                uiScope.launch { checkViewedSource(origin, surface) }
            }
        }
        // Keyed on visibility too: a new UI process opens its popup with showRequestId still 0.
        LaunchedEffect(showRequestId, popupVisible) {
            if (popupVisible) {
                checkViewedSource("popup_open", RefreshNoticeSurface.POPUP)
            } else {
                wakeViewingGate.onPopupHidden()
            }
        }
        LaunchedEffect(comparisonShowRequestId) { if (comparisonShowRequestId > 0) checkViewedSource("history_open", RefreshNoticeSurface.COMPARISON) }
        LaunchedEffect(currentObservationsShowRequestId) { if (currentObservationsShowRequestId > 0) checkViewedSource("observations_open", RefreshNoticeSurface.CURRENT_OBSERVATIONS) }

        /**
         * Free, non-blocking user-triggered radar check (2-min throttle in the daemon), even when
         * forecasts are rate-limited or fresh (plans/261203-radar-refresh-live-priority-and-user-trigger.md).
         */
        fun triggerUserRadarRefresh(origin: String) {
            val cfg = currentConfig ?: return
            val sourceId = WeatherSource.fromDisplaySource(cfg.displaySource).id
            uiScope.launch {
                try {
                    val response = fetchClient.send(
                        FetchRequest(
                            kind = FetchRequest.Kind.RADAR,
                            sourceId = sourceId,
                            lat = cfg.lat,
                            lon = cfg.lon,
                            origin = origin,
                            reason = "user_refresh:$origin",
                        ),
                    )
                    if (response.changed) {
                        dataUpdateCount++
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "User radar refresh failed origin=$origin: ${e.message}")
                }
            }
        }

        fun requestFullRefresh(origin: String) {
            val repo = repository
            weatherDao.log(
                "REFRESH_CLICK",
                "origin=$origin repository=" +
                    (if (repo == null) "NULL (no-op)" else "present") +
                    " config=" +
                    (currentConfig?.let { "lat=${it.lat} lon=${it.lon} src=${it.displaySource}" }
                        ?: "null"),
                "INFO",
            )
            val surface = refreshNoticeSurface(origin)
            if (repo == null || refreshInFlight) {
                if (refreshInFlight) {
                    weatherDao.log("REFRESH_CLICK", "origin=$origin suppressed=in_flight", "INFO")
                }
                refreshNotice.show(
                    RefreshNotice.NotQueued(if (refreshInFlight) RefreshNotice.Reason.IN_PROGRESS else RefreshNotice.Reason.NO_LOCATION),
                    surface,
                    origin,
                )
                return
            }

            // Free radar check (2-min throttle) even when forecasts are fresh or rate-limited.
            triggerUserRadarRefresh(origin)

            val currentSource = WeatherSource.fromDisplaySource(currentConfig?.displaySource ?: "")
            val sourceId = currentSource.id
            val nowMs = System.currentTimeMillis()
            // Settings → Refresh data: every usable source not fetched or refreshed in the last 10
            // minutes, partitioned once here (plans/261113-settings-refresh-skips-fresh-sources.md).
            val settingsPartition = currentConfig?.takeIf { origin == "settings" }?.let { cfg ->
                desktopSettingsRefreshPartition(weatherDao, cfg, { lastUserRefreshMsByKey[it] }, nowMs).also { weatherDao.log(SettingsRefreshAllSources.TAG, it.logLine(), "INFO") }
            }
            if (settingsPartition != null) {
                if (settingsPartition.allFresh) {
                    refreshNotice.show(RefreshNotice.NotQueued(RefreshNotice.Reason.ALL_FRESH), surface, origin)
                    return
                }
                settingsPartition.fetch.forEach { lastUserRefreshMsByKey[UserRefreshStampKey.of(it, currentConfig?.lat, currentConfig?.lon)] = nowMs }
            } else when (val decision = UserRefreshThrottle.check(lastUserRefreshMsByKey[UserRefreshStampKey.of(sourceId, currentConfig?.lat, currentConfig?.lon)], nowMs, currentConfig?.let { weatherDao.getLastSuccessfulFetch(sourceId, it.lat, it.lon) })) {
                is UserRefreshThrottle.Decision.Throttled -> {
                    weatherDao.log(
                        "REFRESH_CLICK",
                        "origin=$origin source=$sourceId suppressed=rate_limited elapsedMin=${decision.elapsedMinutes} waitMin=${decision.remainingMinutes}",
                        "INFO",
                    )
                    refreshNotice.show(
                        RefreshNotice.NotQueued(
                            RefreshNotice.Reason.RATE_LIMITED,
                            sourceName = currentSource.name,
                            elapsedMinutes = decision.elapsedMinutes,
                            remainingMinutes = decision.remainingMinutes,
                        ),
                        surface,
                        origin,
                    )
                    return
                }
                is UserRefreshThrottle.Decision.Allowed -> {
                    lastUserRefreshMsByKey[UserRefreshStampKey.of(sourceId, currentConfig?.lat, currentConfig?.lon)] = nowMs
                }
            }

            refreshInFlight = true
            // A fresh displayed source is skipped; the notice then names no source.
            val displayedFetched = settingsPartition == null || sourceId in settingsPartition.fetch
            refreshNotice.show(
                RefreshNotice.Queued(RefreshNotice.Kind.FORECAST, currentSource.shortDisplayName.takeIf { displayedFetched }),
                surface,
                origin,
                // Names the displayed source only when it fetches it; otherwise it speaks for none.
                currentSource.id.takeIf { displayedFetched },
            )
            val startedAtMs = System.currentTimeMillis()
            val refreshedSourceId = WeatherSource.fromDisplaySource(currentConfig?.displaySource ?: "").id
            // Through the shared runner on the application-owned scope: removing either child window
            // from composition cannot cancel the fetch or discard its result.
            val cfgAtTap = currentConfig
            val refresh = if (!displayedFetched) null else refreshRunner.start("user_refresh:$origin") {
                // Popup/panel Refresh takes the targeted fast path + tail (like Android's
                // widget_tap_to_refresh); Settings "Refresh data" keeps the inline observation window.
                fetchClient.send(
                    // Built with the command line's requests (DesktopRefreshRequests).
                    DesktopRefreshRequests.displayedForecast(
                        refreshedSourceId, cfgAtTap?.lat ?: 0.0, cfgAtTap?.lon ?: 0.0, origin,
                        allSources = origin == "settings",
                    ),
                )
                repo.loadCached()
            }
            uiScope.launch {
                fun clearRefreshStampIfAt(id: String) {
                    val key = UserRefreshStampKey.of(id, cfgAtTap?.lat, cfgAtTap?.lon)
                    if (lastUserRefreshMsByKey[key] == nowMs) {
                        lastUserRefreshMsByKey.remove(key)
                    }
                }
                try {
                    if (settingsPartition != null) {
                        val failedIds = mutableListOf<String>()
                        var succeededCount = 0
                        if (refresh != null) {
                            try {
                                refresh.await()?.let { publishOrReload(repo, it, origin) }
                                succeededCount++
                                // A Refresh is the way out the location-change error message points at.
                                if (dataStatus is DataStatus.FetchingLocation || dataStatus is DataStatus.Error) {
                                    dataStatus = DataStatus.Live(System.currentTimeMillis())
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                failedIds += refreshedSourceId
                                clearRefreshStampIfAt(refreshedSourceId)
                                weatherDao.log(
                                    "REFRESH_CLICK",
                                    "origin=$origin source=$refreshedSourceId refresh failed ${e::class.simpleName}: ${e.message}",
                                    "WARN",
                                )
                            }
                            dataUpdateCount++
                            weatherDao.log(
                                "REFRESH_CLICK",
                                "origin=$origin daemon refresh completed",
                                "INFO",
                            )
                            // UI -> daemon direction: only notify after the refreshed rows are durable.
                            notifyRefreshRequested()
                            weatherDao.log(
                                "REFRESH_CLICK",
                                "origin=$origin notifyRefreshRequested() sent",
                                "INFO",
                            )
                        }
                        // Settings → Refresh data covers every usable source; the displayed one above
                        // published first. Same app-owned runner, so closing Settings cannot cancel it.
                        val cfg = currentConfig
                        val otherIds = settingsPartition.fetch.filter { it != refreshedSourceId }
                        if (otherIds.isNotEmpty()) {
                            try {
                                val (othersResponse, cached) = refreshRunner.start("user_refresh:settings_all_sources") {
                                    val resp = fetchClient.send(
                                        DesktopRefreshRequests.otherSources(refreshedSourceId, cfg.lat, cfg.lon, origin, otherIds),
                                    )
                                    resp to repo.loadCached()
                                }.await()
                                cached?.let { publishOrReload(repo, it, "settings_all_sources") }
                                othersResponse.failedSourceIds.forEach { failedId ->
                                    failedIds += failedId
                                    clearRefreshStampIfAt(failedId)
                                }
                                succeededCount += (otherIds.size - othersResponse.failedSourceIds.size).coerceAtLeast(0)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                otherIds.forEach { failedId ->
                                    failedIds += failedId
                                    clearRefreshStampIfAt(failedId)
                                }
                                weatherDao.log(
                                    "REFRESH_CLICK",
                                    "origin=$origin other_sources failed ${e::class.simpleName}: ${e.message}",
                                    "WARN",
                                )
                            }
                            dataUpdateCount++
                            notifyRefreshRequested()
                        }
                        announceSettingsRefreshDone(origin, refreshedSourceId, failedIds, succeededCount, startedAtMs, surface)
                    } else {
                        refresh?.await()?.let { publishOrReload(repo, it, origin) }
                        // A Refresh is the way out the location-change error message points at.
                        if (dataStatus is DataStatus.FetchingLocation || dataStatus is DataStatus.Error) {
                            dataStatus = DataStatus.Live(System.currentTimeMillis())
                        }
                        dataUpdateCount++
                        weatherDao.log(
                            "REFRESH_CLICK",
                            "origin=$origin daemon refresh completed",
                            "INFO",
                        )
                        // UI -> daemon direction: only notify after the refreshed rows are durable.
                        notifyRefreshRequested()
                        weatherDao.log(
                            "REFRESH_CLICK",
                            "origin=$origin notifyRefreshRequested() sent",
                            "INFO",
                        )
                        announceRefreshDone(origin, refreshedSourceId, ok = true, startedAtMs, surface)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    weatherDao.log("REFRESH_CLICK", "origin=$origin refresh cancelled", "WARN")
                    throw e
                } catch (e: Exception) {
                    // A launched child must not take down uiScope and the unrelated UI features it owns.
                    clearRefreshStampIfAt(refreshedSourceId)
                    dataUpdateCount++
                    weatherDao.log(
                        "REFRESH_CLICK",
                        "origin=$origin refresh failed ${e::class.simpleName}: ${e.message}",
                        "WARN",
                    )
                    announceRefreshDone(origin, refreshedSourceId, ok = false, startedAtMs, surface)
                } finally {
                    refreshInFlight = false
                }
            }
        }

        /**
         * The Current Observations window's Refresh: current observations only — the displayed source's
         * forced recent-only fetch the current-temp loop makes, never the forecast (user, 2026-10-14;
         * plans/261014-observations-refresh-fetches-observations-only.md), on any viewed day.
         */
        fun requestObservationsRefresh() {
            val origin = "observations"
            val repo = repository
            weatherDao.log(
                "REFRESH_CLICK",
                "origin=$origin scope=observations repository=" +
                    (if (repo == null) "NULL (no-op)" else "present"),
                "INFO",
            )
            if (repo == null || refreshInFlight) {
                if (refreshInFlight) {
                    weatherDao.log("REFRESH_CLICK", "origin=$origin suppressed=in_flight", "INFO")
                }
                refreshNotice.show(
                    RefreshNotice.NotQueued(if (refreshInFlight) RefreshNotice.Reason.IN_PROGRESS else RefreshNotice.Reason.NO_LOCATION),
                    RefreshNoticeSurface.CURRENT_OBSERVATIONS,
                    origin,
                )
                return
            }

            val currentSource = WeatherSource.fromDisplaySource(currentConfig?.displaySource ?: "")
            val obsKey = UserRefreshStampKey.of("${currentSource.id}:observations", currentConfig?.lat, currentConfig?.lon)
            val nowMs = System.currentTimeMillis()
            val lastRefresh = lastUserRefreshMsByKey[obsKey]
            // Observations only: the forecast fetch time does not apply.
            when (val decision = UserRefreshThrottle.check(lastRefresh, nowMs, lastFetchMs = null)) {
                is UserRefreshThrottle.Decision.Throttled -> {
                    // Observations stay throttled, but still allow a free radar check (2-min throttle).
                    triggerUserRadarRefresh(origin)
                    weatherDao.log(
                        "REFRESH_CLICK",
                        "origin=$origin source=${currentSource.id} suppressed=rate_limited elapsedMin=${decision.elapsedMinutes} waitMin=${decision.remainingMinutes}",
                        "INFO",
                    )
                    refreshNotice.show(
                        RefreshNotice.NotQueued(
                            RefreshNotice.Reason.RATE_LIMITED,
                            sourceName = currentSource.name,
                            elapsedMinutes = decision.elapsedMinutes,
                            remainingMinutes = decision.remainingMinutes,
                        ),
                        RefreshNoticeSurface.CURRENT_OBSERVATIONS,
                        origin,
                    )
                    return
                }
                is UserRefreshThrottle.Decision.Allowed -> {
                    lastUserRefreshMsByKey[obsKey] = nowMs
                }
            }

            refreshInFlight = true
            refreshNotice.show(RefreshNotice.Queued(RefreshNotice.Kind.OBSERVATIONS, WeatherSource.fromDisplaySource(currentConfig?.displaySource ?: "").shortDisplayName), RefreshNoticeSurface.CURRENT_OBSERVATIONS, origin)
            val startedAtMs = System.currentTimeMillis()
            val refreshedSourceId = WeatherSource.fromDisplaySource(currentConfig?.displaySource ?: "").id
            // The shared runner, as in requestFullRefresh: closing the window cannot cancel it.
            val cfgAtTap = currentConfig
            val refresh = refreshRunner.start("user_refresh:$origin") {
                fetchClient.send(
                    FetchRequest(FetchRequest.Kind.OBSERVATIONS, refreshedSourceId, cfgAtTap?.lat ?: 0.0, cfgAtTap?.lon ?: 0.0, origin, "user_refresh:$origin"),
                )
                repo.loadCached()
            }
            uiScope.launch {
                try {
                    refresh.await()?.let { publishOrReload(repo, it, origin) }
                    dataUpdateCount++
                    notifyRefreshRequested()
                    weatherDao.log("REFRESH_CLICK", "origin=$origin completed", "INFO")
                    announceRefreshDone(origin, refreshedSourceId, ok = true, startedAtMs, RefreshNoticeSurface.CURRENT_OBSERVATIONS)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    weatherDao.log("REFRESH_CLICK", "origin=$origin refresh cancelled", "WARN")
                    throw e
                } catch (e: Exception) {
                    weatherDao.log(
                        "REFRESH_CLICK",
                        "origin=$origin refresh failed ${e::class.simpleName}: ${e.message}",
                        "WARN",
                    )
                    announceRefreshDone(origin, refreshedSourceId, ok = false, startedAtMs, RefreshNoticeSurface.CURRENT_OBSERVATIONS)
                } finally {
                    refreshInFlight = false
                }
            }
        }

        /**
         * Forecast Comparison' refresh: the viewed source only (user, 2026-10-09). The displayed
         * source goes through [requestFullRefresh] — this window's repository is built for it — and
         * any other source through a repository of its own, as the daemon's non-active loop does.
         */
        fun requestSourceRefresh(source: WeatherSource, origin: String) {
            val cfg = currentConfig ?: return
            if (source.id == cfg.displaySource) {
                requestFullRefresh(origin)
                return
            }
            weatherDao.log("REFRESH_CLICK", "origin=$origin source=${source.id}", "INFO")
            if (refreshInFlight) {
                weatherDao.log("REFRESH_CLICK", "origin=$origin suppressed=in_flight", "INFO")
                refreshNotice.show(RefreshNotice.NotQueued(RefreshNotice.Reason.IN_PROGRESS), refreshNoticeSurface(origin), origin)
                return
            }

            // Free radar check (2-min throttle) even when this source's forecast is rate-limited.
            triggerUserRadarRefresh(origin)

            val nowMs = System.currentTimeMillis()
            val stampKey = UserRefreshStampKey.of(source.id, cfg.lat, cfg.lon)
            val lastRefresh = lastUserRefreshMsByKey[stampKey]
            when (val decision = UserRefreshThrottle.check(lastRefresh, nowMs, weatherDao.getLastSuccessfulFetch(source.id, cfg.lat, cfg.lon))) {
                is UserRefreshThrottle.Decision.Throttled -> {
                    weatherDao.log(
                        "REFRESH_CLICK",
                        "origin=$origin source=${source.id} suppressed=rate_limited elapsedMin=${decision.elapsedMinutes} waitMin=${decision.remainingMinutes}",
                        "INFO",
                    )
                    refreshNotice.show(
                        RefreshNotice.NotQueued(
                            RefreshNotice.Reason.RATE_LIMITED,
                            sourceName = source.name,
                            elapsedMinutes = decision.elapsedMinutes,
                            remainingMinutes = decision.remainingMinutes,
                        ),
                        refreshNoticeSurface(origin),
                        origin,
                    )
                    return
                }
                is UserRefreshThrottle.Decision.Allowed -> {
                    lastUserRefreshMsByKey[stampKey] = nowMs
                }
            }

            refreshInFlight = true
            val startedAtMs = System.currentTimeMillis()
            // The rule Android shares (`:shared` TapForecastRefreshRun): the fetch starts at once on the
            // runner, so closing the window cannot cancel it. Desktop has no deferred retry.
            val notice = try {
                tapForecastRun.request(
                    host = DesktopTapForecastHost(
                        weatherDao = weatherDao,
                        request = { sourceId, reason ->
                            DesktopRefreshRequests.displayedForecast(sourceId, cfg.lat, cfg.lon, origin, allSources = false, reason = reason)
                        },
                        send = fetchClient::send,
                    ) { sourceId, ok, error ->
                        try {
                            if (ok) {
                                dataUpdateCount++
                                notifyRefreshRequested()
                                weatherDao.log("REFRESH_CLICK", "origin=$origin source=$sourceId completed", "INFO")
                            } else {
                                weatherDao.log(
                                    "REFRESH_CLICK",
                                    "origin=$origin source=$sourceId failed ${error?.let { "${it::class.simpleName}: ${it.message}" }}",
                                    "WARN",
                                )
                            }
                            announceRefreshDone(origin, sourceId, ok = ok, startedAtMs)
                        } finally {
                            refreshInFlight = false
                        }
                    },
                    runner = refreshRunner,
                    sourceId = source.id,
                    sourceName = source.shortDisplayName,
                    reason = "user_refresh:$origin",
                )
            } catch (e: Exception) {
                refreshInFlight = false
                throw e
            }
            if (notice !is RefreshNotice.Queued) refreshInFlight = false
            refreshNotice.show(notice, refreshNoticeSurface(origin), origin, source.id)
        }

        if (comparisonVisible && currentConfig != null) {
            CompositionLocalProvider(LocalRefreshNotice provides refreshNotice) { ForecastComparisonWindow(
                icon = rememberWindowGlyphIcon("drawable/ic_forecast_comparison_line.xml"),
                weatherDao = weatherDao,
                config = currentConfig,
                showRequestId = comparisonShowRequestId,
                initialDate = comparisonInitialDate,
                onClose = { comparisonVisible = false },
                saves = DataWindowSaves.forForecastComparison(saveConfigAndNotify),
                dataUpdateCount = dataUpdateCount,
                isRefreshing = refreshInFlight,
                onRefreshSource = { source -> requestSourceRefresh(source, "history") },
                onOpenSettings = {
                    settingsVisible = true
                    settingsShowRequestId++
                },
            ) }
        }

        if (currentObservationsVisible && currentConfig != null && repository != null) {
            CompositionLocalProvider(LocalRefreshNotice provides refreshNotice) { CurrentObservationsWindow(
                icon = rememberWindowGlyphIcon("drawable/ic_thermometer.xml"),
                weatherDao = weatherDao,
                config = currentConfig,
                showRequestId = currentObservationsShowRequestId,
                // Same "DB changed" signal the popup reloads on, so the stations list tracks the
                // live DB instead of freezing at the snapshot taken when the window was opened.
                dataUpdateCount = dataUpdateCount,
                isRefreshing = refreshInFlight,
                onRefreshData = { requestObservationsRefresh() },
                onClose = { currentObservationsVisible = false },
                saves = DataWindowSaves.forStations(saveConfigAndNotify),
            ) }
        }

        if (iconGalleryVisible) {
            IconGalleryWindowHost(
                icon = rememberWindowGlyphIcon(Icons.Default.GridView),
                showRequestId = iconGalleryShowRequestId,
                onClose = { iconGalleryVisible = false },
            )
        }

        if (usageStatsVisible) {
            UsageStatsWindowHost(
                icon = rememberWindowGlyphIcon(Icons.Default.DataUsage),
                weatherDao = weatherDao,
                showRequestId = usageStatsShowRequestId,
                onClose = { usageStatsVisible = false },
            )
        }

        if (appLogsVisible) {
            AppLogsWindow(
                icon = rememberWindowGlyphIcon(Icons.Default.Description),
                weatherDao = weatherDao,
                showRequestId = appLogsShowRequestId,
                onClose = { appLogsVisible = false },
            )
        }

        if (pickerVisible) {
            LocationPickerWindowHost(
                locationResolver = locationResolver,
                isFirstLaunch = config == null,
                recentLocations = config?.recentLocations ?: emptyList(),
                current = config?.let(DesktopLocationToggle::currentSetting),
                icon = rememberWindowGlyphIcon(Icons.Default.Place),
                showRequestId = pickerShowRequestId,
                onClose = { pickerVisible = false },
                onResolved = { saved ->
                    saveConfigAndNotify(saved, DesktopLocationChangeFeedback.PICKER_SOURCE)
                    pickerVisible = false
                    popupVisible = true
                    showRequestId++
                },
            )
        }

        if (settingsVisible && config != null) {
            CompositionLocalProvider(LocalRefreshNotice provides refreshNotice) { SettingsWindowHost(
                config = config!!,
                icon = rememberWindowGlyphIcon("drawable/ic_settings_gear.xml"),
                isRefreshing = refreshInFlight,
                weatherDao = weatherDao,
                locationResolver = sharedLocationResolver,
                showRequestId = settingsShowRequestId,
                onSaveConfig = saveConfigAndNotify,
                onClose = { settingsVisible = false },
                onExit = { quit() },
                onUpdateLocation = {
                    pickerVisible = true
                    pickerShowRequestId++
                },
                onTogglePreviousLocation = { target ->
                    val current = config ?: return@SettingsWindowHost
                    val nowMs = System.currentTimeMillis()
                    val line = PreviousLocationToggle.usedLogLine(
                        DesktopLocationToggle.currentSetting(current), target, current.locationToggleUsedAtMs,
                    )
                    Log.i(TAG, line)
                    com.weatherwidget.shared.util.AppLog.i("CONFIG", line)
                    saveConfigAndNotify(
                        DesktopLocationToggle.switched(current, target, nowMs),
                        DesktopLocationChangeFeedback.TOGGLE_SOURCE,
                    )
                },
                onOpenIconGallery = {
                    iconGalleryVisible = true
                    iconGalleryShowRequestId++
                },
                onOpenUsageStats = {
                    usageStatsVisible = true
                    usageStatsShowRequestId++
                },
                onRefreshData = { requestFullRefresh("settings") },
                onViewAppLogs = {
                    appLogsVisible = true
                    appLogsShowRequestId++
                },
                onDominantTempWatchArmed = {
                    // The baseline is the reading painted right now, not whatever the daemon's next
                    // fetch brings — that fetch may carry the very change being waited for.
                    val snapshot = forecast
                    val repo = repository
                    uiScope.launch(Dispatchers.IO) {
                        try {
                            val dominant = if (snapshot != null && repo != null) {
                                repo.resolveDominantContribution(snapshot.raw, System.currentTimeMillis())
                            } else {
                                null
                            }
                            val saved = DominantTempWatchStore().primeBaseline(dominant)
                            weatherDao.log(
                                DominantTempWatchStore.LOG_TAG,
                                if (saved != null) {
                                    "baseline station=${saved.baselineStationId} tempF=${saved.baselineTempF} origin=arm"
                                } else {
                                    "arm_no_baseline snapshot=${snapshot != null} dominant=${dominant?.stationId} origin=arm"
                                },
                                "INFO",
                            )
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e(TAG, "Dominant-temp watch arm-time baseline failed", e)
                        }
                    }
                },
                onRainStartWatchArmed = {
                    val cfg = currentConfig
                    if (cfg != null) {
                        uiScope.launch(Dispatchers.IO) {
                            try {
                                com.weatherwidget.shared.notify.RainStartWatchRunner(
                                    DesktopRainStartWatchHost(
                                        store = RainStartWatchStore(),
                                        weatherDao = weatherDao,
                                        displaySourceId = cfg.displaySource,
                                    ),
                                ).primeOnArm(cfg.lat, cfg.lon)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.e(TAG, "Rain-start watch arm-time baseline failed", e)
                            }
                        }
                    }
                },
            ) }
        }

        if (popupVisible && currentConfig != null) {
            CompositionLocalProvider(LocalRefreshNotice provides refreshNotice) { PopupWindowHost(
                config = currentConfig,
                forecast = forecast,
                dataStatus = dataStatus,
                resolvedCurrentTemp = resolvedCurrentTemp,
                resolvedDeltaFromYesterday = resolvedDeltaFromYesterday,
                noDataSourceId = noDataSourceId,
                clockMs = nowMs,
                dataUpdateCount = dataUpdateCount,
                showRequestId = showRequestId,
                icon = appIcon,
                onClose = { popupVisible = false },
                onUpdateLocation = {
                    popupVisible = false
                    pickerVisible = true
                    pickerShowRequestId++
                },
                onUpdateConfig = { newConfig ->
                    saveConfigAndNotify(newConfig, "popup")
                },
                onOpenSettings = {
                    settingsVisible = true
                    settingsShowRequestId++
                },
                onOpenCurrentObservations = { _ ->
                    currentObservationsVisible = true
                    currentObservationsShowRequestId++
                },
                onOpenComparison = { viewedDate ->
                    Log.d(TAG, "OpenHistory: viewedDate=$viewedDate (hourlyOffset=${currentConfig.hourlyOffset})")
                    comparisonInitialDate = viewedDate
                    comparisonVisible = true
                    comparisonShowRequestId++
                },
                onOpenSimLoop = {
                    simLoopVisible = true
                },
                onOpenRadar = {
                    radarVisible = true
                },
                onNeedHistory = onNeedHistory,
                onNeedHourlyRefresh = onNeedHourlyRefresh,
                onDayClickAudit = { message ->
                    Log.d(DayTap.TAG, message)
                    weatherDao.log(DayTap.TAG, message, "DEBUG")
                    triggerViewedSourceCheck("popup_interaction", RefreshNoticeSurface.POPUP)
                },
                onHourlyAudit = { tag, message -> weatherDao.log(tag, message, "INFO") },
                transientMessage = locationBanner?.text ?: historyFetchToast,
                currentTempFetchError = currentTempFetchError,
                currentTempFetchPill = currentTempFetchPill,
                currentTempFetchIsWarmup = currentTempFetchIsWarmup,
                currentTempFetchDetails = currentTempFetchDetails,
                rainStartBanner = rainStartBanner,
                onDismissRainStartBanner = {
                    rainStartBanner = null
                    uiScope.launch(Dispatchers.IO) {
                        rainStartBannerStore.clear()
                        weatherDao.log(com.weatherwidget.shared.notify.RainStartWatchRunner.LOG_TAG, "banner_dismissed", "INFO")
                    }
                    triggerViewedSourceCheck("popup_interaction", RefreshNoticeSurface.POPUP)
                },
                onWindowGainedFocus = {
                    triggerViewedSourceCheck("popup_focus", RefreshNoticeSurface.POPUP)
                },
            ) }
        }

        if (radarVisible && currentConfig != null) {
            RadarWindow(
                icon = rememberWindowGlyphIcon(Icons.Default.Radar),
                config = currentConfig,
                httpClient = desktopClients.httpClient,
                onClose = { radarVisible = false },
            )
        }

        if (simLoopVisible && currentConfig != null) {
            OpenMeteoRainLoopWindow(
                icon = rememberWindowGlyphIcon(Icons.Default.WaterDrop),
                config = currentConfig,
                httpClient = desktopClients.httpClient,
                onClose = { simLoopVisible = false },
                onSpeedChosen = { seconds ->
                    if (currentConfig.rainMapSecondsPerHour != seconds) {
                        saveConfigAndNotify(currentConfig.copy(rainMapSecondsPerHour = seconds), "rain-map-window")
                    }
                },
            )
        }
    }
}

/**
 * Fallback signal path alongside the socket push (UiNotifyClient): watches `.ui-show` and
 * `.data-updated`, and self-heals by rebuilding the WatchService when a key is invalidated.
 * Extracted from `runDesktopUiApplication` (Phase 2 of the duplication/complexity review).
 */
@Composable
private fun DataUpdateWatcher(
    onShowRequested: () -> Unit,
    onDataUpdated: () -> Unit,
) {
    // Watch for external show request (`.ui-show`) and data updates (`.data-updated`). This is the
    // fallback signal path alongside the socket push (UiNotifyClient above): Java's WatchService
    // drops/coalesces events, so it can't be the only signal. It must also SELF-HEAL — the old
    // code did `if (!key.reset()) break`, so a single reset failure (or a closed service) killed
    // the watcher permanently, after which only the slow poll remained. Here a dead watch re-arms:
    // the inner loop exits, the outer loop rebuilds the WatchService and re-registers, after a
    // short pause to avoid a tight spin if the directory is persistently unwatchable.
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val dir = appDataDir()
            java.nio.file.Files.createDirectories(dir)
            while (true) {
                runCatching { java.nio.file.Files.deleteIfExists(dir.resolve(UI_SHOW_TRIGGER)) }
                runCatching { java.nio.file.Files.deleteIfExists(dir.resolve(DATA_UPDATED_TRIGGER)) }

                val watchService = java.nio.file.FileSystems.getDefault().newWatchService()
                try {
                    dir.register(
                        watchService,
                        java.nio.file.StandardWatchEventKinds.ENTRY_CREATE,
                        java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
                    )
                    var watchValid = true
                    while (watchValid) {
                        val key = watchService.take() // Blocks until an event occurs
                        for (event in key.pollEvents()) {
                            val name = (event.context() as? java.nio.file.Path)?.toString()
                            if (name == UI_SHOW_TRIGGER) {
                                Log.i(TAG, "WatchService: .ui-show trigger detected. Bumping showRequestId.")
                                runCatching { java.nio.file.Files.deleteIfExists(dir.resolve(UI_SHOW_TRIGGER)) }
                                SwingUtilities.invokeLater { onShowRequested() }
                            } else if (name == DATA_UPDATED_TRIGGER) {
                                Log.i(TAG, "WatchService: .data-updated trigger detected. Reloading cache...")
                                runCatching { java.nio.file.Files.deleteIfExists(dir.resolve(DATA_UPDATED_TRIGGER)) }
                                // Deliberately no dataStatus write: the daemon touches this trigger
                                // on fetch *failures* too, and a bare trigger carries no outcome —
                                // assuming Live here erased the offline/stale indication. Fetch
                                // outcome reaches the UI through the CURRENT_TEMP_STATUS log
                                // contract, re-read when dataUpdateCount bumps (reloadCachedForecast).
                                onDataUpdated()
                            }
                        }
                        if (!key.reset()) watchValid = false // watch invalid → rebuild below
                    }
                    Log.w(TAG, "WatchService key invalidated — re-arming watcher.")
                } catch (e: java.nio.file.ClosedWatchServiceException) {
                    Log.w(TAG, "WatchService closed — re-arming watcher.")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    runCatching { watchService.close() }
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "WatchService loop error: ${e.message} — re-arming watcher.")
                } finally {
                    runCatching { watchService.close() }
                }
                delay(1000L) // pause before re-arming so a persistent failure can't tight-spin
            }
        }
    }
}


/** Which window's Refresh asked, for its notice. */
internal fun refreshNoticeSurface(origin: String): RefreshNoticeSurface = when (origin) {
    "history" -> RefreshNoticeSurface.COMPARISON
    "observations" -> RefreshNoticeSurface.CURRENT_OBSERVATIONS
    else -> RefreshNoticeSurface.SETTINGS
}
