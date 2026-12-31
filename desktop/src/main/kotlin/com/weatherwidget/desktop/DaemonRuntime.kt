package com.weatherwidget.desktop

import kotlinx.coroutines.withTimeoutOrNull
import com.weatherwidget.shared.util.BatteryTier
import com.weatherwidget.shared.util.ForecastSyncOrder
import com.weatherwidget.shared.util.PreUnplugFetchRunner
import com.weatherwidget.data.remote.ForecastSchedule
import com.weatherwidget.data.remote.ForecastHorizonCadence
import com.weatherwidget.data.model.ForecastParts
import com.weatherwidget.data.model.ForecastSnapshot
import com.weatherwidget.data.model.DataStatus
import com.weatherwidget.data.model.deriveDataStatus
import com.weatherwidget.data.model.isOfflineException
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.toReading
import com.weatherwidget.data.local.desktop.DesktopDbPaths
import com.weatherwidget.data.local.desktop.CurrentTempStatusLog
import com.weatherwidget.data.local.desktop.WakeEventLog
import com.weatherwidget.data.local.desktop.DesktopSourceRetryState
import com.weatherwidget.data.local.desktop.SwitchRefreshLog
import com.weatherwidget.data.remote.FetchErrorCode
import com.weatherwidget.shared.util.SourceListEdit
import com.weatherwidget.shared.util.SourceRetry
import com.weatherwidget.shared.util.SettingsRefreshAllSources
import com.weatherwidget.shared.notify.DominantTempWatch
import com.weatherwidget.shared.notify.DominantTempWatchDecision
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.util.ViewingActualsRefresh
import com.weatherwidget.shared.util.ViewingRefreshPolicy
import com.weatherwidget.shared.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import java.nio.file.Files
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import kotlin.system.exitProcess

/**
 * Repaint hook for desktop's climate-normals settles: reloads cached data, publishes to the panel,
 * and notifies the UI process only while the settled site/source is still displayed.
 */
internal fun climateNormalsCachedHook(
    stillDisplayed: () -> Boolean,
    loadCached: suspend () -> ForecastSnapshot?,
    publish: (ForecastSnapshot) -> Unit,
    notifyDataUpdated: () -> Unit,
): suspend () -> Unit = {
    if (stillDisplayed()) {
        loadCached()?.let(publish)
        notifyDataUpdated()
    }
}

private const val TAG = "DaemonProcess"
private const val OBS_LOOP_PLAN_TAG = "OBS_LOOP_PLAN"

/** An observation fetch skipped because the same source's is already in flight (LaunchRefreshJobs.observationKey). */
private const val OBS_FETCH_COALESCED_TAG = "OBS_FETCH_COALESCED"
private const val DOMINANT_TEMP_WATCH_TAG = DominantTempWatchStore.LOG_TAG

/** How often the daemon sights the charger for the pre-unplug rule; well inside ChargeHistory.MAX_ESTIMATE_GAP_MS. */
private const val CHARGE_SIGHTING_INTERVAL_MS = 5 * 60_000L

/**
 * Owns the desktop daemon's long-lived state and the refresh/kick/watcher coroutines that used to
 * be nested inside `runDaemon`. Extracted in Phase 2 of
 * plans/260909-desktop-android-duplication-and-complexity-review.md so the daemon entry point reads
 * as ordered wiring. The bodies are moved verbatim; only the captured locals became fields.
 */
internal class DaemonRuntime(
    private val appDir: Path,
    private val configStore: DesktopConfigStore,
    private val weatherDao: DesktopWeatherDao,
    initialConfig: DesktopConfig?,
    private val daemonScope: CoroutineScope,
    private val forecastState: MutableStateFlow<ForecastSnapshot?>,
    private val dataStatusState: MutableStateFlow<DataStatus>,
    private val configState: MutableStateFlow<DesktopConfig?>,
) {
    private var currentConfig: DesktopConfig? = initialConfig
    private var uiProcess: Process? = null
    // Set while handing off for a timezone change: the successor's `.quit-<id>` also reaches the
    // newer-instance paths below, which must then kill the UI too — it is running in the old zone.
    @Volatile private var zoneRestartInProgress = false
    private var logindMonitor: Process? = null
    private var networkMonitor: Process? = null
    private var upowerMonitor: Process? = null

    /**
     * The shared pre-unplug rule (plans/261028-learned-unplug-prediction.md): a notebook's AC sessions
     * teach it when the machine leaves the charger; the forecast loop plans with the prediction as its
     * `wakeAtMs` and is woken to re-plan when the armed check moves. No clock alarms on desktop.
     */
    private val preUnplug = PreUnplugFetchRunner(
        DesktopPreUnplugHost(weatherDao, DesktopChargeHistoryStore.default(), wake = ::wakeForecastLoop),
    )

    /**
     * Wakes the forecast loop (3c) before its planned sleep ends, with the reason, when something it
     * cannot see from its own clock may have made a fetch due sooner: the power cadence tier changed
     * (UPower) or the screen came on. Conflated: several signals during one sleep are one wake.
     * Resume and network restore restart the loops instead. Best-effort: a lost signal costs at most
     * [ForecastSchedule.MAX_SLEEP_MS]. performance/261011-desktop-forecast-loop-sleep-until-due.md
     */
    private val forecastLoopWake = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.CONFLATED)

    fun wakeForecastLoop(reason: String) {
        forecastLoopWake.trySend(reason)
    }

    /**
     * Desktop's [SourceRetry.Host]: any failed source, shown or not; armed as a [SourceRetryLog] row the forecast
     * loop sleeps toward (plans/261112-refresh-failure-reason-and-retry.md).
     */
    private val sourceRetryState by lazy { DesktopSourceRetryState(weatherDao) }
    private fun sourceRetryHost(wakeLoop: Boolean) = DesktopSourceRetryHost(
        weatherDao,
        charging = { PowerDetector.getPowerState().isCharging },
        screenOn = { ScreenStateDetector.isScreenOn() },
        wake = if (wakeLoop) ({ wakeForecastLoop("source_retry_armed") }) else null,
    )

    /**
     * The window process's fetches, run here so closing its last window never kills one
     * (plans/261112-desktop-fetches-run-in-daemon.md). Each request gets its own foreground service, as the
     * window's had (network usage stays tagged FG); a result for the displayed source at the current
     * site is published to the panel. A failed forecast arms [SourceRetry].
     */
    private val fetchServer = DaemonFetchServer(appDir, daemonScope, weatherDao::log) { request -> executeFetchRequest(request) }

    private suspend fun executeFetchRequest(request: FetchRequest): FetchResponse {
        lastUserInteractionMs.set(System.currentTimeMillis())
        val cfg = currentConfig
            ?: return FetchResponse(ok = false, errorClass = "NoLocation", errorMessage = "no location configured")
        fun repoFor(sourceId: String): Pair<DesktopWeatherService, DesktopWeatherRepository> {
            val service = DesktopWeatherService(
                request.lat, request.lon, sourceId, cfg.settings.apiKeys, weatherDao,
                isForeground = true, nowcastStore = DesktopNowcast.store, radarNowStore = DesktopRadarNow.store,
                tafStore = DesktopTaf.store,
                personalStationWeight = cfg.personalStationWeight(),
            )
            return service to DesktopWeatherRepository(
                service, weatherDao, request.lat, request.lon, sourceId, cfg.personalStationWeight(),
                cloudCoverHour = { currentConfig?.settings?.cloudCoverHour ?: com.weatherwidget.shared.settings.DisplaySettings.DEFAULT_CLOUD_COVER_HOUR },
                radarNowSampler = service.radarNowSampler,
            )
        }
        fun displayedHere() = currentConfig?.let {
            it.displaySource == request.sourceId && it.lat == request.lat && it.lon == request.lon
        } == true
        fun publish(snapshot: ForecastSnapshot?) {
            if (snapshot != null && displayedHere()) {
                panelPublisher.publishForecastState(snapshot)
                dataStatusState.value = DataStatus.Live(System.currentTimeMillis())
            }
        }

        if (request.kind == FetchRequest.Kind.RADAR) {
            val runner = userRadarRefresh
            val outcome = if (runner != null) {
                runner.run(request.lat, request.lon, request.reason) { notifyDataUpdated() }
            } else {
                val (service, _) = repoFor(request.sourceId)
                try {
                    service.radarNowSampler?.let { sampler ->
                        com.weatherwidget.shared.observations.UserRadarRefresh(
                            sampler,
                            log = { tag, message, level -> DesktopAppLogQueue.log(tag, message, level) },
                        ).run(request.lat, request.lon, request.reason) { notifyDataUpdated() }
                    }
                } finally {
                    service.close()
                }
            }
            val changed = (outcome as? com.weatherwidget.shared.observations.UserRadarRefresh.Outcome.Refreshed)?.refresh?.changed == true
            if (outcome is com.weatherwidget.shared.observations.UserRadarRefresh.Outcome.Refreshed) {
                checkRainStartWatch("user_radar", request.lat, request.lon)
            }
            return FetchResponse(
                ok = outcome !is com.weatherwidget.shared.observations.UserRadarRefresh.Outcome.Failed,
                changed = changed,
            )
        }

        if (request.kind == FetchRequest.Kind.OTHER_SOURCES) {
            activeUserSyncs.incrementAndGet()
            val outcome = try {
                SettingsRefreshAllSources.refreshOthers(
                    cfg.displaySource,
                    request.sourceIds ?: SettingsRefreshAllSources.order(cfg.displaySource, cfg.effectiveSources),
                    refresh = { sourceId ->
                        val (service, repo) = repoFor(sourceId)
                        try {
                            runForecastSync(repo, DesktopSyncRequest.forSettingsOtherSource(sourceId, request.reason, request.userRefresh)).snapshot
                        } finally {
                            service.close()
                        }
                    },
                    log = weatherDao::log,
                    // The user asked for every source: a timed-out one is retried though no screen shows it.
                    onFailure = { sourceId, e ->
                        onForecastFetchFailed(sourceId, e, trigger = "request:${request.origin}", wakeLoop = true)
                    },
                )
            } finally {
                activeUserSyncs.decrementAndGet()
            }
            notifyDataUpdated()
            return FetchResponse(ok = true, failedSourceIds = outcome.failed.keys.toList())
        }

        val (service, repo) = repoFor(request.sourceId)
        try {
            val changed = when (request.kind) {
                FetchRequest.Kind.FORECAST -> {
                    val snapshot = try {
                        // A single-source user refresh paints first; Settings "Refresh data"
                        // (observationWindow = true) is inline, history fill included, and publishes once.
                        runForecastSync(repo, DesktopSyncRequest.forFetchRequest(request, cfg.effectiveSources)).snapshot
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onForecastFetchFailed(request.sourceId, e, trigger = "request:${request.origin}", wakeLoop = true)
                        notifyDataUpdated()
                        throw e
                    }
                    publish(snapshot)
                    true
                }
                FetchRequest.Kind.OBSERVATIONS -> {
                    val obsKey = LaunchRefreshJobs.observationKey(request.sourceId, request.lat, request.lon)
                    val snapshot = launchRefreshJobs.fetchOnce(obsKey) {
                        repo.refreshObservations(reason = request.reason)
                    }
                    if (snapshot != null) {
                        publish(snapshot)
                        checkDominantTempWatch(repo, snapshot, request.reason)
                        checkRainStartWatch(request.reason)
                    }
                    snapshot != null
                }
                FetchRequest.Kind.HOURLY_DAY -> {
                    val date = java.time.LocalDate.parse(requireNotNull(request.date) { "HOURLY_DAY needs a date" })
                    repo.extendHourlyFor(date).also { if (it) publish(repo.loadCached()) }
                }
                FetchRequest.Kind.HISTORY_DEPTH ->
                    repo.ensureHistory(requireNotNull(request.backHours) { "HISTORY_DEPTH needs backHours" })
                        .also { if (it) publish(repo.loadCached()) }
                FetchRequest.Kind.OTHER_SOURCES, FetchRequest.Kind.RADAR -> error("handled above")
            }
            notifyDataUpdated()
            return FetchResponse(ok = true, changed = changed)
        } finally {
            service.close()
        }
    }

    /** The source-switch refresh ended: which source, for the popup ([SwitchRefreshLog]), then the byte. */
    private fun announceSwitchResult(sourceId: String, ok: Boolean) {
        weatherDao.log(SwitchRefreshLog.TAG, SwitchRefreshLog.result(sourceId, ok), "INFO")
        notifySwitchRefresh(if (ok) SwitchRefreshSignal.REFRESHED else SwitchRefreshSignal.FAILED)
    }

    /**
     * After a forecast fetch of [sourceId] failed with [e]: arm its retry if it gets one. [wakeLoop] for a
     * failure outside the forecast loop, so the sleeping loop re-plans toward the retry; the loop's own
     * failures must not wake it, or a due source would be fetched again at once.
     */
    private suspend fun onForecastFetchFailed(
        sourceId: String,
        e: Exception,
        trigger: String,
        wakeLoop: Boolean,
    ) {
        SourceRetry.onFailure(sourceRetryHost(wakeLoop), sourceId, FetchErrorCode.of(e), trigger, System.currentTimeMillis())
    }

    private fun earliestSourceRetry(config: DesktopConfig, nowMs: Long): Pair<String, Long>? =
        (listOf(config.displaySource) + config.effectiveSources.filter { it != config.displaySource })
            .mapNotNull { id -> sourceRetryState.retryAtMs(id, nowMs)?.let { id to it } }
            .minByOrNull { it.second }

    /**
     * Collects and synchronously consumes every due `SOURCE_RETRY` across [config]'s sources so an
     * async settle-time retry cannot re-trigger on the next wake check. Sources in [cadenceDue] are
     * still consumed (their cadence fetch is the attempt) and omitted from the returned list.
     */
    private suspend fun collectDueSourceRetries(
        config: DesktopConfig,
        nowMs: Long,
        isCharging: Boolean,
        screenOn: Boolean,
        cadenceDue: Set<String>,
    ): List<Pair<String, Int>> {
        val ordered = listOf(config.displaySource) + config.effectiveSources.filter { it != config.displaySource }
        return ordered.mapNotNull { sourceId ->
            if (!sourceRetryState.isDue(sourceId, nowMs)) return@mapNotNull null
            val attempt = sourceRetryState.pending(sourceId)?.attempt ?: 1
            sourceRetryState.consume(sourceId)
            if (sourceId in cadenceDue) return@mapNotNull null
            if (SourceRetry.shouldFire(isCharging, screenOn, sourceId) { tag, message, lvl -> weatherDao.log(tag, message, lvl) }) {
                sourceId to attempt
            } else {
                null
            }
        }
    }

    /**
     * Runs each due retry in [retrySources] under [LaunchRefreshJobs.fetchOnce] so an in-flight
     * launch refresh for the same source/site is never duplicated. Returns `true` if any failed.
     */
    private suspend fun runDueSourceRetries(
        retrySources: List<Pair<String, Int>>,
        config: DesktopConfig,
        activeRepo: DesktopWeatherRepository,
        wakeLoopOnFailure: Boolean,
    ): Boolean {
        var anyFailed = false
        for ((retrySource, attempt) in retrySources) {
            val isActive = retrySource == config.displaySource
            val key = LaunchRefreshJobs.key(retrySource, config.lat, config.lon)
            val startMs = System.currentTimeMillis()
            try {
                if (isActive) {
                    val outcome = launchRefreshJobs.fetchOnce(key) {
                        Log.i(TAG, "Loop forecast retry starting for active source: $retrySource...")
                        runForecastSync(activeRepo, DesktopSyncRequest.forSourceRetry(retrySource, SourceRetry.REASON))
                    } ?: continue
                    if (launchRefreshPublishes(config, currentConfig)) {
                        panelPublisher.publishForecastState(outcome.snapshot)
                        dataStatusState.value = DataStatus.Live(System.currentTimeMillis())
                        notifyDataUpdated()
                    }
                    if (outcome.horizonShortfall == null) {
                        SourceRetry.logRecovered(retrySource, attempt, System.currentTimeMillis() - startMs) { tag, msg, lvl ->
                            weatherDao.log(tag, msg, lvl)
                        }
                    }
                    Log.i(TAG, "Active source forecast retry successful.")
                } else {
                    val ran = launchRefreshJobs.fetchOnce(key) {
                        Log.i(TAG, "Loop retry of source $retrySource after a failed refresh...")
                        val retryService = DesktopWeatherService(
                            config.lat, config.lon, retrySource, config.settings.apiKeys, weatherDao,
                            nowcastStore = DesktopNowcast.store, radarNowStore = DesktopRadarNow.store,
                            tafStore = DesktopTaf.store,
                            personalStationWeight = config.personalStationWeight(),
                        )
                        try {
                            runForecastSync(
                                DesktopWeatherRepository(
                                    retryService, weatherDao, config.lat, config.lon, retrySource, config.personalStationWeight(),
                                    cloudCoverHour = { currentConfig?.settings?.cloudCoverHour ?: com.weatherwidget.shared.settings.DisplaySettings.DEFAULT_CLOUD_COVER_HOUR },
                                    radarNowSampler = retryService.radarNowSampler,
                                ),
                                DesktopSyncRequest.forSourceRetry(retrySource, SourceRetry.REASON),
                            )
                        } finally {
                            retryService.close()
                        }
                    }
                    if (ran != null) {
                        if (ran.horizonShortfall == null) {
                            SourceRetry.logRecovered(retrySource, attempt, System.currentTimeMillis() - startMs) { tag, msg, lvl ->
                                weatherDao.log(tag, msg, lvl)
                            }
                        }
                        notifyDataUpdated()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                anyFailed = true
                val isOffline = isOfflineException(e)
                val reason = if (isOffline) "offline" else "source_error"
                weatherDao.log("REFRESH_FAIL", "retry $retrySource: $reason ${e.message}", "WARN")
                onForecastFetchFailed(retrySource, e, trigger = SourceRetry.REASON, wakeLoop = wakeLoopOnFailure)
                if (isActive && launchRefreshPublishes(config, currentConfig)) {
                    val lastSuccess = weatherDao.getLastSuccessfulFetch(config.displaySource, config.lat, config.lon)
                    dataStatusState.value = deriveDataStatus(
                        cachePresent = forecastState.value != null,
                        lastFetchMs = lastSuccess,
                        refreshFailed = true,
                        failureIsOffline = isOffline,
                    )
                    notifyDataUpdated()
                }
            }
        }
        return anyFailed
    }

    /**
     * Wakes the observation loop to re-plan its wait (screen on, power change). Conflated; a wake
     * never fetches sooner than the shared interval since the last fetch allows.
     */
    private val observationLoopWake = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.CONFLATED)

    fun wakeObservationLoop(reason: String) {
        observationLoopWake.trySend(reason)
    }

    /** Screen-on wake, from any signal: the ScreenSaver D-Bus line or the presence tick's off → on edge. */
    private fun onScreenCameOn(reason: String) {
        wakeObservationLoop(reason)
        // Screen on shortens the forecast cadence (8 h → 4 h).
        wakeForecastLoop("screen")
    }

    /** One [com.weatherwidget.shared.observations.RadarWatch] tick; a changed level or drop count repaints the UI now. */
    private suspend fun tickRadarWatch(watch: com.weatherwidget.shared.observations.RadarWatch?, lat: Double, lon: Double) {
        watch ?: return
        try {
            val refresh = watch.tick(lat, lon, screenOn = !presence.isAway) ?: return
            checkRainStartWatch("radar_watch", lat, lon)
            if (refresh.changed) notifyDataUpdated()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "radar watch tick failed", e)
        }
    }

    /** Away state: no background fetching while nobody is at the machine (DesktopPresence). */
    private val presence = DesktopPresence(onScreenOn = { onScreenCameOn("screen_edge") })

    /** Logs an away ↔ present change; a return catches up observations now and wakes the forecast loop. */
    private fun onPresenceTransition(transition: DesktopPresence.Transition?) {
        transition ?: return
        weatherDao.log(DesktopPresence.LOG_TAG, transition.line, "INFO")
        if (!transition.away) {
            kickObservationCatchUp("presence:return")
            wakeForecastLoop("return")
        }
    }
    private var screensaverMonitor: Process? = null
    private var fetchJob: Job? = null
    // Launch refreshes live beside fetchJob, not in it: a source change restarts the loops but
    // leaves the fetch already in flight running (plans/261012-desktop-source-change-keeps-in-flight-fetch.md).
    private val launchRefreshJobs = LaunchRefreshJobs(daemonScope)
    private val viewingActualsRequests = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var weatherService: DesktopWeatherService? = null
    private var repo: DesktopWeatherRepository? = null
    @Volatile private var userRadarRefresh: com.weatherwidget.shared.observations.UserRadarRefresh? = null

    /**
     * `:shared` TargetedForecastSyncRun: a forecast the user forced for one source paints, then a
     * debounced tail fills observations and recomputes actuals (plans/261123-shared-targeted-sync-paint-then-tail.md).
     */
    private val targetedSync = com.weatherwidget.shared.util.TargetedForecastSyncRun(System::currentTimeMillis)
    private val activeUserSyncs = java.util.concurrent.atomic.AtomicInteger(0)
    private val lastUserInteractionMs = java.util.concurrent.atomic.AtomicReference<Long?>(null)
    private val postSyncTail = DesktopPostSyncTail(daemonScope) { ids, followUps -> runPostSyncTail(ids, followUps) }
    private val hourlyBackfill = DesktopHourlyBackfillCoordinator(
        scope = daemonScope,
        log = { tag, message, level -> weatherDao.log(tag, message, level) },
        isExternalPending = { postSyncTail.state() != com.weatherwidget.shared.util.TargetedForecastSyncRun.TailState.NONE },
    )

    private fun targetedSyncHost(
        activeRepo: DesktopWeatherRepository,
        paint: suspend () -> Unit = {},
    ): DesktopTargetedSyncHost = DesktopTargetedSyncHost(
        repo = activeRepo,
        weatherDao = weatherDao,
        tail = postSyncTail,
        visibleSources = { currentConfig?.effectiveSources?.toSet().orEmpty() },
        backgroundSources = {
            val cfg = currentConfig
            if (cfg == null) emptyList()
            else (listOf(cfg.displaySource) + DesktopSourceFetchGate.otherSources(weatherDao, cfg)).map(WeatherSource::fromId)
        },
        displayedSources = { currentConfig?.let { setOf(it.displaySource) }.orEmpty() },
        userSyncActive = { activeUserSyncs.get() > 0 },
        lastInteractionMs = { lastUserInteractionMs.get() },
        publish = {
            val cfg = currentConfig
            if (cfg != null && activeRepo.sourceId == cfg.displaySource &&
                activeRepo.latitude == cfg.lat && activeRepo.longitude == cfg.lon
            ) {
                activeRepo.loadCached()?.let { panelPublisher.publishForecastState(it) }
                notifyDataUpdated()
            }
        },
        paint = paint,
        onObservationHistoryAttempted = {
            hourlyBackfill.markSiteAttempted(activeRepo.latitude, activeRepo.longitude)
        },
    )

    /**
     * `:shared` `ClimateNormalsRun.ensureForSite`, in parallel with a launch or current-conditions
     * refresh and never before its paint (plans/261122-climate-normals-warm-and-repaint-shared.md,
     * plans/261122-climate-normals-retry-on-routine-refresh.md). Newly cached normals reload, publish,
     * and notify the UI process only while the settled site/source is still displayed.
     */
    private fun launchClimateNormalsSettle(
        activeRepo: DesktopWeatherRepository,
        reason: String,
        stillDisplayed: () -> Boolean,
    ) {
        daemonScope.launch {
            try {
                activeRepo.ensureClimateNormals(
                    reason = reason,
                    onCached = climateNormalsCachedHook(
                        stillDisplayed = stillDisplayed,
                        loadCached = { activeRepo.loadCached() },
                        publish = { panelPublisher.publishForecastState(it) },
                        notifyDataUpdated = ::notifyDataUpdated,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "[$reason] ensureClimateNormals failed: ${e.message}", e)
            }
        }
    }

    /**
     * Runs deferred radar + Aviation TAF enrichments at lower priority *after* the new actual
     * temperature has already been published to the panel and UI, avoiding both network blocking
     * and SQLite/CPU contention during temp publish
     * (plans/261218-desktop-fast-actual-temp-after-resume.md). Reloads and notifies only if either
     * enrichment changed stored data while the same site/source is still displayed.
     */
    private fun launchPostPublishEnrichments(
        activeRepo: DesktopWeatherRepository,
        reason: String,
        stillDisplayed: () -> Boolean,
        runEnrichments: suspend () -> Boolean,
    ) {
        daemonScope.launch(Dispatchers.IO) {
            try {
                val changed = runEnrichments()
                checkRainStartWatch("${reason}_enrichment")
                if (changed && stillDisplayed()) {
                    activeRepo.loadCached()?.let { panelPublisher.publishForecastState(it) }
                    notifyDataUpdated()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "[$reason] post-publish radar/TAF enrichment failed: ${e.message}")
            }
        }
    }

    /**
     * Checks the site's stored observations using `:shared` [HourlyObservationBackfillPolicy]
     * asynchronously *after* fast temperature publish and heals any NWS/official-station gap via
     * `:shared` [NwsGapFillRun.recent], matching Android's `OBS_HOURLY_BACKFILL` path
     * (plans/261220-shared-hourly-observation-gap-backfill.md).
     */
    private fun launchHourlyBackfillIfNeeded(
        activeRepo: DesktopWeatherRepository,
        config: DesktopConfig,
        snapshot: ForecastSnapshot?,
        reason: String,
        stillDisplayed: () -> Boolean,
    ) {
        val observations = snapshot?.raw?.rawObservations ?: return
        val displaySource = WeatherSource.fromDisplaySource(config.displaySource)
        daemonScope.launch(Dispatchers.IO) {
            try {
                hourlyBackfill.maybeLaunch(
                    lat = config.lat,
                    lon = config.lon,
                    displaySource = displaySource,
                    observations = observations,
                    reason = reason,
                    stillSameSite = {
                        val cur = currentConfig
                        cur != null && cur.lat == config.lat && cur.lon == config.lon
                    },
                    stillDisplayed = stillDisplayed,
                    runBackfill = { lookbackHours ->
                        activeRepo.fillRecentObservationWindow(lookbackHours)
                    },
                    onRowsStored = {
                        activeRepo.loadCached()?.let { panelPublisher.publishForecastState(it) }
                        notifyDataUpdated()
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "[$reason] hourly observation backfill check failed: ${e.message}")
            }
        }
    }

    /** The tail, against whatever the daemon displays when it comes due. */
    private suspend fun runPostSyncTail(
        sourceIds: Set<String>,
        followUps: Set<com.weatherwidget.data.remote.SourceFetchTable.FollowUp> = emptySet(),
    ) {
        val activeRepo = repo
        if (activeRepo == null) {
            weatherDao.log(com.weatherwidget.shared.util.TargetedForecastSyncRun.TAG_RESULT, "skipped=no_repo", "INFO")
            return
        }
        targetedSync.runTail(targetedSyncHost(activeRepo), sourceIds, followUps)
    }

    /**
     * The one desktop entry point for a forecast fetch (plans/261128-uniform-forecast-sync.md): reads
     * whether someone is looking now ([someoneLooking]), asks `:shared` [ForecastSyncOrder], logs
     * `SYNC_ORDER`, and runs that order. Returns the outcome for the caller to publish, behind its own
     * "still displayed" gate. A fetch failure throws as [DesktopWeatherRepository.refreshWithOutcome] does.
     * `DesktopForecastFetchGuardTest` keeps every other daemon call site off the repository's refresh.
     */
    internal suspend fun runForecastSync(
        activeRepo: DesktopWeatherRepository,
        request: DesktopSyncRequest,
    ): DesktopWeatherRepository.RefreshOutcome {
        val trigger = request.trigger(someoneLooking())
        weatherDao.log(ForecastSyncOrder.TAG, ForecastSyncOrder.line(trigger, request.reason), "INFO")
        val sourceId = activeRepo.sourceId
        val priorRetry = sourceRetryState.pending(sourceId)
        if (request.userInitiated) activeUserSyncs.incrementAndGet()
        try {
            val outcome = when (ForecastSyncOrder.of(trigger)) {
                ForecastSyncOrder.Order.PAINT_FIRST -> refreshPaintFirst(activeRepo, request)
                ForecastSyncOrder.Order.INLINE -> {
                    val inlineOutcome = activeRepo.refreshWithOutcome(
                        userLocationChange = request.userLocationChange,
                        reason = request.reason,
                        parts = request.parts,
                        horizon = request.horizon,
                        userRefresh = request.userRefresh,
                    )
                    if (request.fillObservationHistory) {
                        // Settings: the history fill lands before the one publish, as Android.
                        val served = request.servedSourceIds.map(WeatherSource::fromId)
                        val rows = activeRepo.refreshObservationWindow(served, reason = request.reason)
                        if (rows > 0) {
                            hourlyBackfill.markSiteAttempted(activeRepo.latitude, activeRepo.longitude)
                            inlineOutcome.copy(snapshot = activeRepo.loadCached() ?: inlineOutcome.snapshot)
                        } else {
                            inlineOutcome
                        }
                    } else {
                        inlineOutcome
                    }
                }
            }
            val shortfall = outcome.horizonShortfall
            if (shortfall != null) {
                val nowMs = System.currentTimeMillis()
                weatherDao.log(
                    com.weatherwidget.data.remote.ForecastHorizonCoverage.LOG_TAG,
                    com.weatherwidget.data.remote.ForecastHorizonCoverage.logMessage(sourceId, shortfall),
                    "WARN",
                )
                val wakeLoop = request.reason != "forecast_loop" && request.reason != "forecast_loop_other" && request.reason != SourceRetry.REASON
                SourceRetry.onIncompleteHorizon(
                    host = sourceRetryHost(wakeLoop),
                    sourceId = sourceId,
                    previousPending = priorRetry,
                    trigger = request.reason,
                    nowMs = nowMs,
                )
            }
            return outcome
        } finally {
            if (request.userInitiated) activeUserSyncs.decrementAndGet()
        }
    }

    /** Desktop's "someone is looking", read when a sync runs: the screen is on and the user is not away. */
    private fun someoneLooking(): Boolean = ScreenStateDetector.isScreenOn() && !presence.isAway

    /**
     * [ForecastSyncOrder.Order.PAINT_FIRST]: fetch without the actuals work (recent observations only
     * when [DesktopSyncRequest.deferObservationWindow]), then the shared runner's afterFetch, load and
     * tail request for the served sources.
     */
    private suspend fun refreshPaintFirst(
        activeRepo: DesktopWeatherRepository,
        request: DesktopSyncRequest,
    ): DesktopWeatherRepository.RefreshOutcome {
        val outcome = try {
            activeRepo.refreshWithOutcome(
                userLocationChange = request.userLocationChange,
                deferObservationWindow = request.deferObservationWindow,
                reason = request.reason,
                parts = request.parts,
                horizon = request.horizon,
                userRefresh = request.userRefresh,
                deferActuals = true,
            )
        } catch (e: Exception) {
            if (e !is CancellationException) {
                val source = WeatherSource.entries.firstOrNull { it.id == activeRepo.sourceId }
                val afterFailure = source?.let {
                    com.weatherwidget.data.remote.SourceFetchTable.followUps(it, request.parts ?: com.weatherwidget.data.model.ForecastParts.BOTH)
                        .filterTo(linkedSetOf()) { f -> f.afterFailedFetch && f.deferOnPaintFirst }
                }.orEmpty()
                if (afterFailure.isNotEmpty()) {
                    targetedSync.requestTail(targetedSyncHost(activeRepo), request.servedSourceIds, afterFailure)
                }
            }
            throw e
        }
        var painted = outcome.snapshot
        targetedSync.onFetched(
            targetedSyncHost(activeRepo, paint = { painted = activeRepo.loadCached() ?: outcome.snapshot }),
            request.servedSourceIds,
            stored = true,
            deferredFollowUps = outcome.deferredFollowUps,
        )
        return outcome.copy(snapshot = painted)
    }

    private var lastResumeKickMs = 0L
    private var lastNetworkKickMs = 0L
    private var lastObservationCatchUpKickMs = 0L
    private var catchUpRefreshJob: Job? = null
    private var currentStatusResolver: CurrentStatusResolver? = null
    private val panelPublisher = PanelPublisher(
        appDataDir = appDir,
        weatherDao = weatherDao,
        forecastState = forecastState,
        dataStatusState = dataStatusState,
        configState = configState,
        resolverProvider = { currentStatusResolver },
    )
    private val uiNotifyServer = UiNotifyServer(appDir).apply { start() }

    private fun spawnUi() {
        uiProcess = runCatching { launchUiProcess() }.getOrElse { e ->
            Log.e(TAG, "Failed to launch UI process: ${e.message}", e)
            // Most likely the distributable was deleted out from under
            // this daemon (it survives on a deleted inode but can't exec
            // the missing launcher). Give the click immediate feedback —
            // the panel ⚠ only refreshes on genmon's next poll.
            notifyDesktop(
                "Weather Widget can't open",
                "App files are missing — rebuild and restart: scripts/buildStart.sh",
                urgency = "critical",
            )
            null
        }
    }

    /**
     * Starts the daemon: state-flow sync, fetch loops (if configured), watchers, then idles.
     * [reopenUi]: a predecessor that restarted for a timezone change had a UI open — bring it back.
     */
    fun start(reopenUi: Boolean = false) {
        uiNotifyServerRef = uiNotifyServer
        fetchServer.start()
        if (reopenUi) {
            Log.i(TAG, "Reopening the UI the predecessor daemon had open.")
            spawnUi()
        }

        // Sync the state flows with IPC server updates
        daemonScope.launch {
            combine(forecastState, dataStatusState, configState) { _, _, _ ->
                panelPublisher.triggerPanelRefresh()
            }.collect {}
        }

        if (currentConfig != null) {
            startFetchLoops()
        } else {
            panelPublisher.triggerPanelRefresh()
        }

        // WatchService loop
        // The OS's start time for this process (earlier than the JVM's own start stamp), so a trigger
        // written while the JVM was still booting counts as written during this run.
        val processStartMs = ProcessHandle.current().info().startInstant().map { it.toEpochMilli() }
            .orElseGet { java.lang.management.ManagementFactory.getRuntimeMXBean().startTime }
        daemonScope.launch(Dispatchers.IO) {
            // Clean up any old .quit files (except our own signature file)
            if (Files.exists(appDir)) {
                Files.list(appDir).use { paths ->
                    paths.forEach { path ->
                        val name = path.fileName.toString()
                        if (name == QUIT_TRIGGER || (name.startsWith(QUIT_PREFIX) && name != "$QUIT_PREFIX$appLaunchId")) {
                            runCatching { Files.deleteIfExists(path) }
                        }
                        // A .refresh-requested left over from a previous run would fire spuriously on
                        // the first unrelated directory event; consume it before registering the watch.
                        // One written since this process started is a real request: it stays, and is
                        // handled once the watch is registered (pendingStartupTriggers).
                        if (name == REFRESH_REQUESTED_TRIGGER &&
                            runCatching { Files.getLastModifiedTime(path).toMillis() < processStartMs }.getOrDefault(true)
                        ) {
                            runCatching { Files.deleteIfExists(path) }
                        }
                    }
                }
            }
            val watchService = FileSystems.getDefault().newWatchService()
            appDir.register(
                watchService,
                StandardWatchEventKinds.ENTRY_CREATE,
                StandardWatchEventKinds.ENTRY_MODIFY
            )

            suspend fun handleTrigger(name: String) {
                when (name) {
                    SHOW_TRIGGER -> {
                        Log.i(TAG, "WatchService: .show trigger detected.")
                        onPresenceTransition(presence.markPresent("panel"))
                        kickObservationCatchUp("genmon:click")
                        runCatching { Files.deleteIfExists(appDir.resolve(SHOW_TRIGGER)) }
                        if (uiProcess?.isAlive == true) {
                            Log.i(TAG, "UI process is already alive. Bumping UI via .ui-show...")
                            val uiShowFile = appDir.resolve(UI_SHOW_TRIGGER)
                            runCatching {
                                Files.writeString(uiShowFile, "", java.nio.charset.StandardCharsets.UTF_8)
                            }
                        } else {
                            Log.i(TAG, "UI process is not alive. Spawning a new UI process...")
                            spawnUi()
                        }
                    }
                    // Note: the daemon deliberately does NOT watch DATA_UPDATED_TRIGGER —
                    // it is the producer of that trigger (daemon → UI). Reacting to its
                    // own writes redid a full loadCached() after every fetch and, worse,
                    // overwrote the Stale status the failure paths had just set with Live.
                    REFRESH_REQUESTED_TRIGGER -> {
                        Log.i(TAG, "WatchService: .refresh-requested trigger detected. Reloading cache...")
                        runCatching { Files.deleteIfExists(appDir.resolve(REFRESH_REQUESTED_TRIGGER)) }
                        val activeRepo = repo
                        val activeConfig = currentConfig
                        if (activeRepo != null && activeConfig != null) {
                            val cached = activeRepo.loadCached()
                            if (cached != null) {
                                panelPublisher.publishForecastState(cached)
                                // The UI only touches this trigger after a *successful*
                                // refresh() (exceptions skip the notify), so a
                                // non-failed derivation is accurate here.
                                dataStatusState.value = deriveDataStatus(
                                    cachePresent = true,
                                    lastFetchMs = weatherDao.getLastSuccessfulFetch(activeConfig.displaySource, activeConfig.lat, activeConfig.lon),
                                    refreshFailed = false,
                                    failureIsOffline = false,
                                )
                            }
                        }
                    }
                    CONFIG_CHANGED_TRIGGER -> {
                        Log.i(TAG, "WatchService: .config-changed trigger detected. Reloading config...")
                        runCatching { Files.deleteIfExists(appDir.resolve(CONFIG_CHANGED_TRIGGER)) }
                        val newConfig = configStore.load()
                        if (newConfig == null) {
                            Log.w(TAG, "Config loaded was null. Stopping loops.")
                            fetchJob?.cancel()
                            launchRefreshJobs.cancel()
                            DesktopActualsPreference.publish(null)
                            currentConfig = null
                            configState.value = null
                            forecastState.value = null
                        } else {
                            val localConfig = currentConfig
                            // What the re-read changed against the config this daemon held: a writer
                            // that bypassed the UI's save path shows up here (CONFIG_LOAD_DIFF; persisted
                            // only when a field was lost). plans/261121-desktop-location-change-freshness-and-config-clobber.md
                            configLoadDiff("daemon", localConfig, newConfig)?.let { diff ->
                                if (diff.warn) {
                                    Log.w(TAG, "CONFIG_LOAD_DIFF ${diff.message}")
                                    weatherDao.log("CONFIG_LOAD_DIFF", diff.message, "WARN")
                                } else {
                                    Log.i(TAG, "CONFIG_LOAD_DIFF ${diff.message}")
                                }
                            }
                            val restartReason = daemonFetchRestartReason(localConfig, newConfig)
                            if (localConfig != null) {
                                SourceListEdit.classify(localConfig.settings.visibleSources, newConfig.settings.visibleSources)?.let { change ->
                                    weatherDao.log(
                                        SourceListEdit.LOG_TAG,
                                        SourceListEdit.logMessage("desktop", change, newConfig.settings.visibleSources),
                                        "INFO",
                                    )
                                }
                            }

                            // Publish every settings reload before any refresh decision. The
                            // resolver is process-local; updating only currentConfig left the
                            // daemon using the provider choice captured at startup.
                            DesktopActualsPreference.publish(newConfig)
                            currentConfig = newConfig
                            configState.value = newConfig

                            if (restartReason != null) {
                                Log.i(TAG, "Refresh-relevant config changed ($restartReason). Restarting fetch loops...")
                                startFetchLoops(restartReason)
                            } else {
                                Log.i(TAG, "Config changed but fetch inputs are identical. Ignoring loop restart.")
                            }
                        }
                    }
                    QUIT_TRIGGER -> {
                        Log.i(TAG, "Script or manual quit trigger detected. Exiting.")
                        quit()
                    }
                    else -> {
                        if (name.startsWith(QUIT_PREFIX)) {
                            val suffix = name.substring(QUIT_PREFIX.length)
                            if (suffix != appLaunchId) {
                                Log.i(TAG, "Newer instance detected (launchId=$suffix, mine=$appLaunchId). Exiting.")
                                quit(killUi = zoneRestartInProgress)
                            } else {
                                Log.i(TAG, "Ignored quit trigger (launchId=$suffix, mine=$appLaunchId).")
                            }
                        }
                    }
                }
            }

            // The watch only reports changes made after registration. A trigger written since this
            // process started but before that point would be lost, so handle those now.
            for (name in pendingStartupTriggers(appDir, processStartMs)) {
                Log.i(TAG, "Startup: $name was written before the watch was registered. Handling it now.")
                handleTrigger(name)
            }

            try {
                while (true) {
                    val key = watchService.take()
                    for (event in key.pollEvents()) {
                        val name = (event.context() as? Path)?.toString()
                        if (name != null) {
                            handleTrigger(name)
                        }
                    }
                    if (!key.reset()) break
                }
            } finally {
                watchService.close()
            }
        }

        // Safety net for the lossy WatchService: the `.quit-<id>` interrupt above is the fast path, but
        // Java's WatchService can drop events, leaving a superseded daemon alive (the cause of stacked
        // instances). Actively re-check on a slow timer so an older daemon still exits even if it never
        // received the file-watch event. Newest-launch-wins, same as the interrupt path.
        daemonScope.launch(Dispatchers.IO) {
            while (true) {
                delay(INSTANCE_RECHECK_INTERVAL_MS)
                if (supersededByNewerInstance(appDir, appLaunchId)) {
                    Log.i(TAG, "Instance re-check: a newer instance is active (mine=$appLaunchId). Exiting.")
                    quit(killUi = zoneRestartInProgress)
                }
            }
        }

        // Resume-from-suspend detection. The fetch loops sleep on coroutine delay() (monotonic clock,
        // frozen during suspend) so they do not fire on wake; without a kick, current temp stays stale
        // for up to the remaining interval (4–8h on battery). Two best-effort detectors race:

        // Primary (interrupt-driven): logind emits PrepareForSleep(false) on wake. If gdbus is missing or
        // the stream dies we log once and lean on the heartbeat fallback below.
        daemonScope.launch(Dispatchers.IO) {
            try {
                val proc = ProcessBuilder(
                    "gdbus", "monitor", "--system",
                    "--dest", "org.freedesktop.login1",
                    "--object-path", "/org/freedesktop/login1",
                ).redirectErrorStream(true).start()
                logindMonitor = proc
                weatherDao.log("RESUME_DETECT", "gdbus logind monitor started (pid=${proc.pid()})", "INFO")
                proc.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (isResumeSignalLine(line)) kickResumeRefresh("logind")
                    }
                }
                // Stream ending unexpectedly means the primary detector is dead; heartbeat still covers us.
                weatherDao.log("RESUME_DETECT", "gdbus logind monitor stream ended — heartbeat fallback only", "WARN")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                weatherDao.log("RESUME_DETECT", "gdbus logind monitor unavailable (${e.message}) — heartbeat fallback only", "WARN")
            }
        }

        // Primary network-restored detector: NetworkManager emits StateChanged(70)/Connectivity=4 the
        // moment connectivity returns, healing a catch-up fetch that raced the network stack and failed
        // offline (post-resume, login autostart). Best-effort like the logind monitor: if the stream dies
        // we log once and lean on the short offline retry backoff + periodic fetch loops.
        daemonScope.launch(Dispatchers.IO) {
            try {
                val proc = ProcessBuilder(
                    "gdbus", "monitor", "--system",
                    "--dest", "org.freedesktop.NetworkManager",
                    "--object-path", "/org/freedesktop/NetworkManager",
                ).redirectErrorStream(true).start()
                networkMonitor = proc
                weatherDao.log("NETWORK_DETECT", "gdbus NetworkManager monitor started (pid=${proc.pid()})", "INFO")
                proc.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (isNetworkRestoredSignalLine(line)) kickNetworkRestoredRefresh()
                    }
                }
                weatherDao.log("NETWORK_DETECT", "gdbus NetworkManager monitor stream ended — retry backoff fallback only", "WARN")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                weatherDao.log("NETWORK_DETECT", "gdbus NetworkManager monitor unavailable (${e.message}) — retry backoff fallback only", "WARN")
            }
        }

        // Screensaver wake (unblank/unlock) detector (interrupt-driven):
        daemonScope.launch(Dispatchers.IO) {
            try {
                val proc = ProcessBuilder(
                    "gdbus", "monitor", "--session",
                    "--dest", "org.freedesktop.ScreenSaver",
                    "--object-path", "/org/freedesktop/ScreenSaver",
                ).redirectErrorStream(true).start()
                screensaverMonitor = proc
                weatherDao.log("SCREEN_DETECT", "gdbus ScreenSaver monitor started (pid=${proc.pid()})", "INFO")
                proc.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (isScreenWakeSignalLine(line)) {
                            onPresenceTransition(presence.markPresent("unblank"))
                            onScreenCameOn("screensaver")
                        }
                    }
                }
                weatherDao.log("SCREEN_DETECT", "gdbus ScreenSaver monitor stream ended", "WARN")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                weatherDao.log("SCREEN_DETECT", "gdbus ScreenSaver monitor unavailable (${e.message})", "WARN")
            }
        }

        // Charger / battery detector (interrupt-driven): UPower PropertiesChanged. Percentage arrives every
        // percent, so the forecast loop is woken only when the cadence tier changes (BatteryTier.cadenceTier).
        // A machine with no battery never signals. A dead stream is covered by the 5-min charge sighting
        // below, which also wakes the loop on a tier change.
        daemonScope.launch(Dispatchers.IO) {
            try {
                val proc = ProcessBuilder(
                    "gdbus", "monitor", "--system",
                    "--dest", "org.freedesktop.UPower",
                ).redirectErrorStream(true).start()
                upowerMonitor = proc
                weatherDao.log("POWER_DETECT", "gdbus UPower monitor started (pid=${proc.pid()})", "INFO")
                var tier = PowerDetector.getPowerState().let { BatteryTier.cadenceTier(it.isCharging, it.batteryLevel) }
                var charging = PowerDetector.getPowerState().isCharging
                proc.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (!isPowerChangeSignalLine(line)) continue
                        val power = PowerDetector.getPowerState()
                        if (power.isCharging != charging) {
                            // The exact plug/unplug instant for the charge history.
                            charging = power.isCharging
                            preUnplug.observePower(charging, exact = true)
                            preUnplug.arm(trigger = "power_event")
                            // Plugged: 10-min screen-on band; unplugged: battery bands. Re-plan now.
                            wakeObservationLoop(if (charging) "plugged" else "unplugged")
                        }
                        val now = BatteryTier.cadenceTier(power.isCharging, power.batteryLevel)
                        if (now != tier) {
                            weatherDao.log("POWER_DETECT", "cadence tier $tier → $now (charging=${power.isCharging} level=${power.batteryLevel})", "INFO")
                            tier = now
                            wakeForecastLoop("power")
                        }
                    }
                }
                weatherDao.log("POWER_DETECT", "gdbus UPower monitor stream ended — forecast loop cap only", "WARN")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                weatherDao.log("POWER_DETECT", "gdbus UPower monitor unavailable (${e.message}) — forecast loop cap only", "WARN")
            }
        }

        // Charge sightings for the pre-unplug rule: bound an unplug the UPower monitor missed (at most
        // CHARGE_SIGHTING_INTERVAL_MS early), re-arm, and log the learned patterns once a day.
        daemonScope.launch(Dispatchers.IO) {
            var sightedTier: Int? = null
            while (true) {
                try {
                    val power = PowerDetector.getPowerState()
                    val tier = BatteryTier.cadenceTier(power.isCharging, power.batteryLevel)
                    // The UPower monitor's job when it is alive; this bounds a dead one to 5 min now
                    // that the forecast loop's cap is 24 h.
                    if (sightedTier != null && tier != sightedTier) wakeForecastLoop("power_sighting")
                    sightedTier = tier
                    preUnplug.observePower(power.isCharging)
                    preUnplug.arm(trigger = "tick")
                    preUnplug.dailyPatternLog()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Pre-unplug tick failed: ${e.message}")
                }
                delay(CHARGE_SIGHTING_INTERVAL_MS)
            }
        }

        // Fallback (universal): a wall-clock jump far larger than the heartbeat interval can only mean we
        // were suspended. Mirrors the time-jump heuristic in ~/bin/sys-logging.sh.
        // The same tick also polls for a system timezone change (one readlink), which the JVM never
        // picks up on its own — see SystemTimeZoneWatch.
        daemonScope.launch(Dispatchers.IO) {
            var expected = System.currentTimeMillis()
            val watchZone = SystemTimeZoneWatch.isWatchable()
            var zoneBaseline = if (watchZone) SystemTimeZoneWatch.readSystemZoneId() else null
            while (true) {
                delay(HEARTBEAT_INTERVAL_MS)
                val now = System.currentTimeMillis()
                val gapMs = now - expected
                if (isSuspendJump(HEARTBEAT_INTERVAL_MS, gapMs, SUSPEND_JUMP_SLACK_MS)) {
                    // gap in the reason distinguishes a real multi-hour suspend from a brief scheduler /
                    // GC stall that tripped the threshold (a false positive shows a small gap).
                    kickResumeRefresh("heartbeat gap=${gapMs / 1000}s")
                }
                expected = now
                if (watchZone) {
                    val current = SystemTimeZoneWatch.readSystemZoneId()
                    if (SystemTimeZoneWatch.shouldRestartForZoneChange(zoneBaseline, current, java.time.ZoneId.systemDefault())) {
                        restartForZoneChange(from = java.time.ZoneId.systemDefault().id, to = current!!)
                        // Only reached when the restart didn't happen: adopt the zone so a persistent
                        // failure logs once instead of every tick.
                        zoneBaseline = current
                    }
                }
            }
        }

        runBlocking {
            awaitCancellation()
        }
    }

    /**
     * Relaunches the app so both processes pick up the new zone. A fresh JVM rather than
     * TimeZone.setDefault: zone-derived state (memoized blend series, captured dates, formatters) lives
     * in both processes and would otherwise survive. Returns only when the successor can't be
     * spawned: stay up — a wrong zone beats no app.
     */
    private fun restartForZoneChange(from: String, to: String) {
        val uiWasOpen = uiProcess?.isAlive == true
        weatherDao.log("TIMEZONE_CHANGE", "action=restart from=$from to=$to uiWasOpen=$uiWasOpen", "INFO")
        if (isUiLauncherMissing()) {
            weatherDao.log("TIMEZONE_CHANGE", "action=restart_skipped reason=launcher_missing", "WARN")
            return
        }
        zoneRestartInProgress = true
        val successor = runCatching { launchSuccessorDaemon(reopenUi = uiWasOpen) }.getOrElse { e ->
            zoneRestartInProgress = false
            weatherDao.log("TIMEZONE_CHANGE", "action=restart_failed error=${e.message}", "WARN")
            return
        }
        // Quit only once the successor has proven it is running: its runDaemon() writes its
        // `.quit-<launchId>` token. Quitting on spawn alone left no app at all when the successor's
        // JVM died at startup.
        val deadline = System.currentTimeMillis() + SUCCESSOR_TAKEOVER_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (supersededByNewerInstance(appDir, appLaunchId)) {
                weatherDao.log("TIMEZONE_CHANGE", "action=handoff successorPid=${successor.pid()}", "INFO")
                quit(killUi = true)
            }
            if (!successor.isAlive) break
            Thread.sleep(250)
        }
        val reason = if (successor.isAlive) "takeover_timeout" else "successor_exited code=${successor.exitValue()}"
        runCatching { successor.destroy() }
        zoneRestartInProgress = false
        weatherDao.log("TIMEZONE_CHANGE", "action=restart_failed reason=$reason", "WARN")
    }

    fun quit(killUi: Boolean = true) {
        Log.i(TAG, "Quitting daemon (killUi=$killUi)...")
        // Kill UI process if running
        if (killUi) {
            uiProcess?.destroy()
        }
        // Unblock the gdbus readers (coroutine cancellation can't interrupt their blocking reads).
        runCatching { logindMonitor?.destroy() }
        runCatching { networkMonitor?.destroy() }
        runCatching { upowerMonitor?.destroy() }
        runCatching { screensaverMonitor?.destroy() }
        daemonScope.cancel()

        kotlin.concurrent.thread(isDaemon = true, name = "quit-hard-exit") {
            Thread.sleep(400)
            exitProcess(0)
        }

        runCatching { weatherService?.close() }
        uiNotifyServerRef = null
        runCatching { uiNotifyServer.close() }
        runCatching { fetchServer.close() }
        runCatching {
            val myQuitFile = appDir.resolve("$QUIT_PREFIX$appLaunchId")
            Files.deleteIfExists(myQuitFile)
        }
        exitProcess(0)
    }

    // One-shot dominant-station temperature watch (Settings → Notifications). Evaluated after every
    // successful observation pull, since that is when a new station reading actually arrives. Costs
    // one small file read when disarmed, and never propagates: an optional notification must not be
    // able to break a fetch loop.
    val dominantTempWatchStore = DominantTempWatchStore()
    val rainStartWatchStore = RainStartWatchStore()

    private fun anyWatchArmed(): Boolean =
        dominantTempWatchStore.isArmed() || rainStartWatchStore.isArmed()

    suspend fun checkRainStartWatch(
        origin: String,
        lat: Double? = null,
        lon: Double? = null,
    ) {
        if (!rainStartWatchStore.isArmed()) return
        val cfg = currentConfig ?: return
        val targetLat = lat ?: cfg.lat
        val targetLon = lon ?: cfg.lon
        try {
            com.weatherwidget.shared.notify.RainStartWatchRunner(
                DesktopRainStartWatchHost(
                    store = rainStartWatchStore,
                    weatherDao = weatherDao,
                    displaySourceId = cfg.displaySource,
                    onBannerSaved = { notifyDataUpdated() },
                ),
            ).check(targetLat, targetLon, origin)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Rain-start watch check failed ($origin): ${e.message}")
        }
    }

    fun checkDominantTempWatch(
        activeRepo: DesktopWeatherRepository,
        snapshot: ForecastSnapshot?,
        origin: String,
    ) {
        if (snapshot == null) return
        val state = dominantTempWatchStore.load()
        if (!state.armed) return
        val useCelsius = currentConfig?.settings?.useCelsius ?: return
        runCatching {
            val dominant = activeRepo.resolveDominantContribution(snapshot.raw, System.currentTimeMillis())
            when (val decision = DominantTempWatch.evaluate(state, dominant, useCelsius)) {
                is DominantTempWatchDecision.Idle -> Unit
                is DominantTempWatchDecision.Hold ->
                    weatherDao.log(DOMINANT_TEMP_WATCH_TAG, "hold reason=${decision.reason} origin=$origin", "DEBUG")
                is DominantTempWatchDecision.Capture -> {
                    dominantTempWatchStore.save(decision.state)
                    weatherDao.log(
                        DOMINANT_TEMP_WATCH_TAG,
                        "baseline station=${decision.state.baselineStationId} tempF=${decision.state.baselineTempF} origin=$origin",
                        "INFO",
                    )
                }
                is DominantTempWatchDecision.Fire -> {
                    // Disarm BEFORE notifying: notify-send is fire-and-forget and may not be
                    // installed at all, and a watch that stayed armed on a failed delivery would
                    // re-fire on every poll — the opposite of what "one time" promises.
                    dominantTempWatchStore.save(decision.state)
                    val delivery = notifyDesktop(
                        summary = decision.title,
                        body = decision.body,
                        soundResource = "/sounds/temperature_change.ogg",
                    )
                    weatherDao.log(
                        DOMINANT_TEMP_WATCH_TAG,
                        "fired body=\"${decision.body}\" origin=$origin $delivery",
                        "INFO",
                    )
                }
            }
        }.onFailure { Log.w(TAG, "Dominant-temp watch check failed ($origin): ${it.message}") }
    }

    // Shared by daemon startup, source/provider changes, and resume-from-suspend: load the cache,
    // then fetch exactly what is stale. Forecast freshness belongs to the displayed source; actual
    // temperature freshness belongs to that source's resolved provider at this location.
    // [reason] is for log provenance only.
    /** How often the displayed source's forecast comes due now ([ForecastHorizonCadence]). */
    private fun activeForecastCadenceMs(): Long {
        val (isCharging, level) = PowerDetector.getPowerState()
        return ForecastHorizonCadence.intervalMs(isCharging, level, ScreenStateDetector.isScreenOn())
    }

    suspend fun runLaunchRefresh(activeRepo: DesktopWeatherRepository, config: DesktopConfig, reason: String) {
        try {
            Log.i(TAG, "[$reason] Loading cached data...")
            val cached = activeRepo.loadCached()
            Log.i(TAG, "Cached data loaded. Null? ${cached == null}")
            if (cached != null) {
                panelPublisher.publishForecastState(cached)
                panelPublisher.triggerPanelRefresh()
                if (launchCacheNotifiesUi(reason)) {
                    notifyDataUpdated()
                } else {
                    // Source toggle / source-list edit: skip the heavy UI loadCached() reload,
                    // but still push STATUS_TICK_BYTE so the header reads the freshly committed
                    // current_status and stays locked to the panel.
                    notifyStatusUpdated()
                }
                val lastFetch = weatherDao.getLastSuccessfulFetch(config.displaySource, config.lat, config.lon)
                dataStatusState.value = DataStatus.Live(lastFetch ?: System.currentTimeMillis())
                Log.i(TAG, "DataStatus updated to Live (cached). lastFetch: $lastFetch")
            }

            val now = System.currentTimeMillis()
            val displaySource = WeatherSource.fromDisplaySource(config.displaySource)
            val actualsProvider = ActualsProviderResolver.providerIdAt(displaySource, config.lat, config.lon)
            val power = PowerDetector.getPowerState()
            val lastForecastFetch = weatherDao.getLastSuccessfulFetch(displaySource.id, config.lat, config.lon)
            val lastObservationFetch = listOfNotNull(
                weatherDao.getLastObservationFeedFetch(actualsProvider, config.lat, config.lon),
                weatherDao.getLatestObservationFetchedAt(
                    locationLat = config.lat,
                    locationLon = config.lon,
                    providerId = actualsProvider,
                ),
            ).maxOrNull()
            val forecastStaleAfterMs = launchForecastStaleAfterMs(
                reason,
                displaySource,
                isHighBattery = { ForecastHorizonCadence.isHighBattery(power.isCharging, power.batteryLevel) },
                isCharging = { power.isCharging },
            ) { activeForecastCadenceMs() }
            val observationStaleAfterMs = ViewingRefreshPolicy.actualsStaleWhileViewingMs(power.isCharging, power.batteryLevel)
            val launchRefreshAction = if (launchRefreshSkippedWhileAway(reason, presence.isAway)) {
                LaunchRefreshAction.NONE
            } else if (reason == SOURCE_LIST_EDIT_REASON) {
                sourceListEditLaunchAction(cachePresent = cached != null)
            } else if (reason == LOCATION_CHANGE_REASON) {
                locationChangeLaunchAction(
                    weatherDao,
                    config,
                    cached,
                    lastObservationFetch,
                    now,
                    observationStaleAfterMs = observationStaleAfterMs,
                )
            } else {
                determineLaunchRefreshAction(
                    cachePresent = cached != null,
                    lastObservationFetchMs = lastObservationFetch,
                    lastForecastFetchMs = lastForecastFetch,
                    nowMs = now,
                    forecastStaleAfterMs = forecastStaleAfterMs,
                    observationStaleAfterMs = observationStaleAfterMs,
                )
            }

            Log.i(
                TAG,
                "[$reason] Launch refresh action: $launchRefreshAction. source=${displaySource.id} " +
                    "actualsProvider=$actualsProvider lastForecastFetch=$lastForecastFetch " +
                    "lastObservationFetch=$lastObservationFetch observationStaleAfterMs=$observationStaleAfterMs",
            )

            weatherDao.log(
                tag = "LAUNCH_REFRESH_CHECK",
                message = "reason=$reason source=${displaySource.id} actualsProvider=$actualsProvider " +
                    "cachePresent=${cached != null} action=$launchRefreshAction " +
                    "lastForecastFetch=$lastForecastFetch forecastAgeMs=${lastForecastFetch?.let { now - it }} " +
                    "forecastStaleAfterMs=$forecastStaleAfterMs " +
                    "lastObservationFetch=$lastObservationFetch observationAgeMs=${lastObservationFetch?.let { now - it }} " +
                    "observationStaleAfterMs=$observationStaleAfterMs",
                level = "INFO"
            )

            // Paint only while this refresh's source and site are still displayed: one left running
            // past a source change stores what it fetched and leaves the screen to the new source.
            fun stillDisplayed() = launchRefreshPublishes(config, currentConfig)
            fun logDetached(outcome: String) = weatherDao.log(
                "LAUNCH_REFRESH_DETACHED",
                "reason=$reason source=${displaySource.id} outcome=$outcome published=false",
                "INFO",
            )
            launchClimateNormalsSettle(activeRepo, reason = "launch:$reason", stillDisplayed = ::stillDisplayed)
            // A source switch is a click: the popup says what it started (user, 2026-11-01).
            val announcesSwitch = reason == SOURCE_CYCLE_REASON && launchRefreshAction == LaunchRefreshAction.FULL_FORECAST
            if (announcesSwitch) notifySwitchRefresh(SwitchRefreshSignal.QUEUED)
            // A picker move: the window waits on this outcome ([DesktopLocationRefreshResult]).
            fun announceLocation(ok: Boolean) {
                if (reason == LOCATION_CHANGE_REASON) {
                    DesktopLocationRefreshResult.record(weatherDao, displaySource.id, config.lat, config.lon, launchRefreshAction, ok)
                }
            }
            if (launchRefreshAction == LaunchRefreshAction.NONE) {
                announceLocation(ok = true)
                launchHourlyBackfillIfNeeded(activeRepo, config, cached, "launch:$reason", ::stillDisplayed)
            }
            if (launchRefreshAction != LaunchRefreshAction.NONE) {
                val fetched = launchRefreshJobs.fetchOnce(LaunchRefreshJobs.key(config)) {
                    var attempt = 0
                    while (true) {
                        try {
                            var deferredEnrichments: (suspend () -> Boolean)? = null
                            val result = when (launchRefreshAction) {
                                LaunchRefreshAction.FULL_FORECAST -> {
                                    // A source switch is a click: the tail yields to it like any interaction.
                                    if (reason == SOURCE_CYCLE_REASON) lastUserInteractionMs.set(System.currentTimeMillis())
                                    Log.i(TAG, "Refreshing full forecast from network...")
                                    // A switch is targeted, a picker move a location change (its Synoptic
                                    // backoff reset), the rest watched or routine by whether anyone is looking.
                                    runForecastSync(
                                        activeRepo,
                                        DesktopSyncRequest.forLaunch(reason, displaySource.id, config.effectiveSources),
                                    ).snapshot
                                }
                                LaunchRefreshAction.OBSERVATIONS -> {
                                    Log.i(TAG, "Refreshing current observations from network...")
                                    activeRepo.refreshObservations(onEnrichmentsReady = { deferredEnrichments = it })
                                }
                                LaunchRefreshAction.NONE -> forecastState.value
                            }
                            if (!stillDisplayed()) {
                                logDetached("stored")
                                deferredEnrichments?.let {
                                    launchPostPublishEnrichments(activeRepo, "launch:$reason", stillDisplayed = { false }, runEnrichments = it)
                                }
                                break
                            }
                            panelPublisher.publishForecastState(result)
                            checkDominantTempWatch(activeRepo, result, "launch:$reason")
                            checkRainStartWatch("launch:$reason")
                            dataStatusState.value = DataStatus.Live(System.currentTimeMillis())
                            notifyDataUpdated()
                            deferredEnrichments?.let {
                                launchPostPublishEnrichments(activeRepo, "launch:$reason", stillDisplayed = ::stillDisplayed, runEnrichments = it)
                            }
                            if (launchRefreshAction == LaunchRefreshAction.OBSERVATIONS) {
                                launchHourlyBackfillIfNeeded(activeRepo, config, result, "launch:$reason", ::stillDisplayed)
                            }
                            Log.i(TAG, "[$reason] refresh successful. DataStatus updated to Live.")
                            if (announcesSwitch) announceSwitchResult(displaySource.id, ok = true)
                            announceLocation(ok = true)
                            break
                        } catch (e: CancellationException) {
                            Log.i(TAG, "Refresh cancelled.")
                            throw e
                        } catch (e: Exception) {
                            Log.e(TAG, "Refresh failed: ${e.message}")
                            e.printStackTrace()
                            val isOffline = isOfflineException(e)
                            val retryDelayMs = offlineRetryDelayMs(attempt, isOffline)
                            if (retryDelayMs != null) {
                                // Offline right after resume/login usually means the network is still
                                // coming up. Don't surface a failure yet: the UI keeps showing cached
                                // data as Live, and the NetworkManager monitor is the primary recovery.
                                weatherDao.log(
                                    "REFRESH_RETRY",
                                    "$reason fetch offline (${e.message}); retry #${attempt + 1} in ${retryDelayMs / 1000}s",
                                    "INFO"
                                )
                                delay(retryDelayMs)
                                attempt++
                                continue
                            }
                            val failReason = if (isOffline) "offline" else "source_error"
                            weatherDao.log("REFRESH_FAIL", "$reason fetch: $failReason ${e.message}", "WARN")
                            if (launchRefreshAction == LaunchRefreshAction.FULL_FORECAST) {
                                onForecastFetchFailed(displaySource.id, e, trigger = "launch:$reason", wakeLoop = true)
                            }
                            if (announcesSwitch) announceSwitchResult(displaySource.id, ok = false)
                            announceLocation(ok = false)
                            if (!stillDisplayed()) {
                                logDetached("failed")
                                break
                            }
                            val lastSuccess = weatherDao.getLastSuccessfulFetch(config.displaySource, config.lat, config.lon)
                            dataStatusState.value = deriveDataStatus(
                                cachePresent = forecastState.value != null,
                                lastFetchMs = lastSuccess,
                                refreshFailed = true,
                                failureIsOffline = isOffline,
                            )
                            notifyDataUpdated()
                            Log.i(TAG, "DataStatus updated to: ${dataStatusState.value}")
                            break
                        }
                    }
                }
                // A launch refresh for this source and site is still fetching (A→B→A): it paints when
                // done if its source is displayed by then.
                if (fetched == null) {
                    weatherDao.log("LAUNCH_REFRESH_SKIP", "reason=$reason source=${displaySource.id} skip=in_flight", "INFO")
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "[$reason] Initialization failure: ${e.message}")
            e.printStackTrace()
            dataStatusState.value = DataStatus.Error("Initialization failed: ${e.message}")
        }
    }

    // Called on resume-from-suspend (logind signal or heartbeat). Debounced so the two detectors
    // observing the same wake produce a single catch-up fetch, which starts only after the
    // [RESUME_KICK_DELAY_MS] warm-up hold-off. All outcomes write a durable
    // RESUME_DETECT row to app_logs (queryable), not just the ephemeral console Log, so a wake that
    // fired but did nothing (debounced / repo-not-ready) is still diagnosable after the fact.
    fun kickResumeRefresh(reason: String) {
        val now = System.currentTimeMillis()
        val activeRepo = repo
        val activeConfig = currentConfig
        if (activeRepo == null || activeConfig == null) {
            weatherDao.log("RESUME_DETECT", "kick ($reason) skipped: no active repo/config yet", "WARN")
            return
        }
        if (now - lastResumeKickMs < RESUME_DEBOUNCE_MS) {
            weatherDao.log("RESUME_DETECT", "kick ($reason) ignored: debounced (${now - lastResumeKickMs}ms since last kick)", "INFO")
            return
        }
        lastResumeKickMs = now
        // Someone opened the lid.
        onPresenceTransition(presence.markPresent("resume"))
        val pauseMs = RESUME_KICK_DELAY_MS + kotlin.random.Random.nextLong(RESUME_KICK_JITTER_MS)
        weatherDao.log(WakeEventLog.TAG, WakeEventLog.message("resume:$reason"), "INFO")
        weatherDao.log("RESUME_DETECT", "resume detected ($reason) — catch-up refresh in ${pauseMs}ms", "INFO")
        Log.i(TAG, "Resume detected ($reason) — catch-up refresh in ${pauseMs}ms.")
        // Immediately refresh local current_status/panel and notify the UI over ui-notify.sock so
        // its monotonic STATUS_TICK_MS clock, NOW line, and interpolated temperature advance at
        // wake instead of waiting for the network hold-off or frozen 2-minute delay.
        daemonScope.launch {
            try {
                panelPublisher.refreshCurrentStatus()
                panelPublisher.triggerPanelRefresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Immediate post-resume status refresh failed: ${e.message}")
            }
            notifyWake()
        }
        if (catchUpRefreshJob?.isActive == true) {
            weatherDao.log("RESUME_DETECT", "superseding pending catch-up job (last-wins)", "INFO")
        }
        catchUpRefreshJob?.cancel()
        catchUpRefreshJob = daemonScope.launch {
            delay(pauseMs)
            restartWithFreshClients("resume:$reason")
        }
    }

    // Called when NetworkManager reports full connectivity. Heals catch-up fetches that failed while
    // the network was down (post-resume race, login autostart, mid-day Wi-Fi drop): a failed fetch
    // never updated lastSuccessfulFetch, so runLaunchRefresh's staleness gate re-fetches exactly what
    // is still missing and no-ops when everything is fresh. Debounced separately from resume kicks
    // because Wi-Fi roams can flap the connectivity signal.
    fun kickNetworkRestoredRefresh() {
        val now = System.currentTimeMillis()
        val activeRepo = repo
        val activeConfig = currentConfig
        if (activeRepo == null || activeConfig == null) {
            weatherDao.log("NETWORK_DETECT", "kick skipped: no active repo/config yet", "WARN")
            return
        }
        if (now - lastNetworkKickMs < NETWORK_RESTORE_DEBOUNCE_MS) {
            weatherDao.log("NETWORK_DETECT", "kick ignored: debounced (${now - lastNetworkKickMs}ms since last kick)", "INFO")
            return
        }
        lastNetworkKickMs = now
        val pauseMs = NETWORK_RESTORE_KICK_DELAY_MS + kotlin.random.Random.nextLong(NETWORK_RESTORE_KICK_JITTER_MS)
        weatherDao.log(WakeEventLog.TAG, WakeEventLog.message("network:restored"), "INFO")
        weatherDao.log("NETWORK_DETECT", "connectivity restored — catch-up refresh in ${pauseMs}ms", "INFO")
        Log.i(TAG, "Network connectivity restored — catch-up refresh in ${pauseMs}ms.")
        if (catchUpRefreshJob?.isActive == true) {
            // Expected on resume: this kick supersedes the resume kick still sleeping in its
            // warm-up hold-off (last-wins), so the fetch runs as soon as NM confirms the link.
            weatherDao.log("NETWORK_DETECT", "superseding pending catch-up job (last-wins)", "INFO")
        }
        catchUpRefreshJob?.cancel()
        catchUpRefreshJob = daemonScope.launch {
            delay(pauseMs)
            restartWithFreshClients("network:restored")
        }
    }

    /**
     * Wake / link-up catch-up: rebuild the HTTP client (and the service, repo and loops that
     * capture it) before fetching, rather than reuse connections pooled before the suspend or
     * outage. Those idle sockets are reaped on the monotonic clock, which is frozen in s2idle, so
     * they come back looking fresh. Post-wake body stalls were the ~30 s in
     * performance/261004-desktop-wake-refresh-stalls-on-7day-obs-window.md.
     * [startFetchLoops] runs [runLaunchRefresh] itself. Restarting the loops costs no fetch,
     * since each opens with a full delay, and it re-arms timers that were frozen in suspend.
     */
    private fun restartWithFreshClients(reason: String) {
        weatherDao.log("WAKE_CLIENT_RESET", "reason=$reason", "INFO")
        startFetchLoops(reason)
    }

    fun kickObservationCatchUp(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastObservationCatchUpKickMs < OBSERVATION_CATCH_UP_DEBOUNCE_MS) {
            Log.d(TAG, "kickObservationCatchUp ($reason) debounced (${now - lastObservationCatchUpKickMs}ms since last kick)")
            return
        }
        val activeRepo = repo
        val activeConfig = currentConfig
        if (activeRepo == null || activeConfig == null) {
            weatherDao.log("OBSERVATION_CATCHUP", "kick ($reason) skipped: no active repo/config yet", "WARN")
            return
        }

        val power = PowerDetector.getPowerState()
        suspend fun runCatchUpFetch() {
            lastObservationCatchUpKickMs = System.currentTimeMillis()
            weatherDao.log("OBSERVATION_CATCHUP", "kick ($reason) triggered — fetching fresh observations", "INFO")
            Log.i(TAG, "kickObservationCatchUp ($reason) triggered — refreshing observations...")
            launchClimateNormalsSettle(
                activeRepo = activeRepo,
                reason = "current_temp:catchup:$reason",
                stillDisplayed = { launchRefreshPublishes(activeConfig, currentConfig) },
            )
            try {
                var deferredEnrichments: (suspend () -> Boolean)? = null
                val result = launchRefreshJobs.fetchOnce(LaunchRefreshJobs.observationKey(activeConfig)) {
                    activeRepo.refreshObservations(
                        reason = "catchup:$reason",
                        onEnrichmentsReady = { deferredEnrichments = it },
                    )
                }
                if (result == null) {
                    // The observation loop or another interaction is already fetching; it publishes.
                    weatherDao.log(OBS_FETCH_COALESCED_TAG, "caller=catchup:$reason source=${activeConfig.displaySource}", "INFO")
                    return
                }
                panelPublisher.publishForecastState(result)
                checkDominantTempWatch(activeRepo, result, "catchup:$reason")
                checkRainStartWatch("catchup:$reason")
                dataStatusState.value = DataStatus.Live(weatherDao.getLastSuccessfulFetch(activeConfig.displaySource, activeConfig.lat, activeConfig.lon) ?: System.currentTimeMillis())
                notifyDataUpdated()
                deferredEnrichments?.let {
                    launchPostPublishEnrichments(
                        activeRepo,
                        "catchup:$reason",
                        stillDisplayed = { launchRefreshPublishes(activeConfig, currentConfig) },
                        runEnrichments = it,
                    )
                }
                launchHourlyBackfillIfNeeded(
                    activeRepo,
                    activeConfig,
                    result,
                    "catchup:$reason",
                    stillDisplayed = { launchRefreshPublishes(activeConfig, currentConfig) },
                )
                Log.i(TAG, "kickObservationCatchUp ($reason) successful.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "kickObservationCatchUp ($reason) failed: ${e.message}")
                val isOffline = isOfflineException(e)
                val failReason = if (isOffline) "offline" else "source_error"
                weatherDao.log("REFRESH_FAIL", "catchup $reason: $failReason ${e.message}", "WARN")
            }
        }

        if (reason == "presence:return") {
            // Returning from away mirrors Android's screen-on catch-up (10m charging, 20m ≥ 70%, none < 70%).
            val feedId = ActualsProviderResolver.providerIdAt(
                WeatherSource.fromDisplaySource(activeConfig.displaySource),
                activeConfig.lat,
                activeConfig.lon,
            )
            val lastFetch = listOfNotNull(
                weatherDao.getLastObservationFeedFetch(feedId, activeConfig.lat, activeConfig.lon),
                weatherDao.getLatestObservationFetchedAt(activeConfig.lat, activeConfig.lon, feedId),
            ).maxOrNull() ?: 0L
            val decision = com.weatherwidget.shared.util.CurrentTempCadence.screenOnCatchUp(
                isCharging = power.isCharging,
                batteryLevel = power.batteryLevel,
                lastFetchMs = lastFetch,
                nowMs = now,
            )
            if (decision != com.weatherwidget.shared.util.CurrentTempCadence.ScreenOnCatchUp.FETCH_NOW) {
                Log.d(TAG, "kickObservationCatchUp ($reason) skipped: screenOnCatchUp=$decision battery=${power.batteryLevel} charging=${power.isCharging}")
                return
            }
            daemonScope.launch { runCatchUpFetch() }
            return
        }

        // Panel click / widget interaction: unified battery-aware rule shared with Android
        // (charging 10m, ≥ 70% 20m, 36–69% 60m, ≤ 35% none; viewed source only).
        daemonScope.launch {
            val host = DesktopViewingActualsHost(
                dao = weatherDao,
                displaySource = activeConfig.displaySource,
                latitude = activeConfig.lat,
                longitude = activeConfig.lon,
                power = power,
                requests = viewingActualsRequests,
                nowMs = now,
            ) {
                runCatchUpFetch()
            }
            ViewingActualsRefresh.run(host, reason, now)
        }
    }

    fun startFetchLoops(reason: String = STARTUP_REASON) {
        fetchJob?.cancel()
        val config = currentConfig ?: return
        val svc = DesktopWeatherService(
            config.lat, config.lon, config.displaySource, config.settings.apiKeys, weatherDao,
            nowcastStore = DesktopNowcast.store, radarNowStore = DesktopRadarNow.store,
            tafStore = DesktopTaf.store,
            personalStationWeight = config.personalStationWeight(),
        )
        val newRepo = DesktopWeatherRepository(
            svc, weatherDao, config.lat, config.lon, config.displaySource, config.personalStationWeight(),
            cloudCoverHour = { currentConfig?.settings?.cloudCoverHour ?: com.weatherwidget.shared.settings.DisplaySettings.DEFAULT_CLOUD_COVER_HOUR },
            radarNowSampler = svc.radarNowSampler,
        )

        // 1. Startup refresh, outside fetchJob: a source change leaves the previous one running
        // (launchRefreshSurvivesRestart); every other restart cancels it.
        val previousLaunch = launchRefreshJobs.start(reason) { runLaunchRefresh(newRepo, config, reason) }
        val launchJob = launchRefreshJobs.current()
        // Close the replaced client after a grace, not now: a caller still holding the old repo
        // (an observation catch-up, a non-loop refresh, a launch refresh left running past a source
        // change) would otherwise fail mid-request on "client closed" and surface a false error.
        // New work goes to the new client either way.
        weatherService?.let { old ->
            launchRefreshJobs.closeWhenDone(previousLaunch, REPLACED_CLIENT_CLOSE_GRACE_MS) { old.close() }
        }

        weatherService = svc
        repo = newRepo
        currentStatusResolver = CurrentStatusResolver(
            latitude = config.lat,
            longitude = config.lon,
            source = config.displaySource,
            resolveTemp = { raw, now -> newRepo.resolveCurrentTempInMemory(raw, now) },
            // Queued: it runs inside the status resolve that a cache reload waits on (DesktopAppLogQueue).
            logChange = { message -> DesktopAppLogQueue.log("CURRENT_STATUS_PUBLISH", message, "INFO") },
        )

        fetchJob = daemonScope.launch {
            // 3-. Presence: read the screen every minute for the away state (DesktopPresence).
            // The same tick reads radar every 5 min while an echo is about and someone is here
            // (shared RadarWatch; plans/261130-rain-now-misses-real-rain.md).
            val radarWatch = svc.radarNowSampler?.let { sampler ->
                com.weatherwidget.shared.observations.RadarWatch(sampler, log = { tag, message, level -> DesktopAppLogQueue.log(tag, message, level) })
            }
            userRadarRefresh = svc.radarNowSampler?.let { sampler ->
                com.weatherwidget.shared.observations.UserRadarRefresh(sampler, log = { tag, message, level -> DesktopAppLogQueue.log(tag, message, level) })
            }
            launch(Dispatchers.IO) {
                val tafRunner = svc.tafRefreshRunner
                if (tafRunner != null && tafRunner.isMissingAtSite(config.lat, config.lon)) {
                    val now = System.currentTimeMillis()
                    val obs = runCatching {
                        weatherDao.getObservationsInRange(
                            now - com.weatherwidget.shared.fog.ActiveFogLift.OBS_LOOKBACK_MS,
                            now + com.weatherwidget.shared.observations.RainNow.FUTURE_SKEW_MS,
                            config.lat,
                            config.lon,
                        ).filter { it.api in com.weatherwidget.shared.fog.ActiveFogLift.STATION_APIS }
                            .map { it.toReading() }
                    }.getOrElse { emptyList() }
                    val res = tafRunner.refreshIfDue(config.lat, config.lon, obs)
                    if (res.updated) {
                        val ids = res.snapshot?.reports?.joinToString(",") { it.icaoId }.orEmpty()
                        DesktopAppLogQueue.log(com.weatherwidget.shared.fog.TafRefreshRunner.LOG_TAG, "reason=startup count=${res.snapshot?.reports?.size ?: 0} ids=$ids", "INFO")
                        notifyDataUpdated()
                    }
                }
            }
            launch(Dispatchers.IO) {
                while (true) {
                    delay(DesktopPresence.CHECK_INTERVAL_MS)
                    onPresenceTransition(presence.evaluate())
                    tickRadarWatch(radarWatch, config.lat, config.lon)
                }
            }

            // 3-. Housekeeping: the hourly prune uses no network, so nothing here waits on presence.
            launch(Dispatchers.IO) {
                DesktopHousekeepingLoop.run(
                    prune = newRepo::pruneHistorySnapshotsIfDue,
                    clock = System::currentTimeMillis,
                )
            }

            // 3a. Panel/status refresh loop: re-resolve the published current_status each
            // STATUS_TICK_MS (single owner keeps the interpolation smooth), re-render the panel
            // from it, and push STATUS_TICK_BYTE to the UI *after* SQLite commit so the header
            // consumes the exact same committed row without racing on a second boundary timer.
            launch {
                while (true) {
                    delay(STATUS_TICK_MS - (System.currentTimeMillis() % STATUS_TICK_MS))
                    try {
                        panelPublisher.refreshCurrentStatus()
                        panelPublisher.triggerPanelRefresh()
                        notifyStatusUpdated()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to refresh panel/status: ${e.message}")
                    }
                }
            }

            // 3b. Temp actuals (observations) fetch loop. Each pass waits the shared interval for the
            // power and screen state *now*, counted from the last observation fetch, and a wake (screen
            // on, power change) re-plans it — a pass chosen with the monitor in standby no longer sits
            // out 60 min with the screen back on (plans/261106-screen-on-replans-observation-loop.md).
            launch {
                // A restart (every source switch or settings save) must not restart the interval: wait for
                // this restart's launch refresh, so we never fetch beside it and read any fetch it made,
                // then count from the last observation fetch. Seeding "now" pushed the fetch out 10 min per
                // toggle (plans/261106-loop-restart-keeps-observation-deadline.md). After the first pass a
                // failed or away-skipped pass still counts, so a failing fetch retries once per interval.
                val launchStartMs = System.currentTimeMillis()
                val launchDone = withTimeoutOrNull(DesktopFetchStrategy.OBSERVATION_LOOP_LAUNCH_WAIT_MS) {
                    launchJob?.join() ?: Unit
                } != null
                weatherDao.log(
                    "OBS_LOOP_START",
                    "reason=$reason endedBy=${if (launchDone) "launch_done" else "timeout"} " +
                        "waitedSec=${(System.currentTimeMillis() - launchStartMs) / 1000}",
                    "INFO",
                )
                var lastLoopPassMs = DesktopFetchStrategy.OBSERVATION_LOOP_FIRST_PASS_SEED_MS
                var wakeReason: String? = null
                while (true) {
                    val (isCharging, level) = PowerDetector.getPowerState()
                    val screenOn = ScreenStateDetector.isScreenOn()
                    val watchArmed = anyWatchArmed()
                    val intervalMinutes = DesktopFetchStrategy.getObservationRefreshDelayMs(
                        isCharging, level, screenOn, watchArmed = watchArmed,
                    )?.let { it / 60_000L }
                    val lastObsFetchMs = weatherDao.getLastSuccessfulObservationFetch(config.displaySource)
                    val planNow = System.currentTimeMillis()
                    val waitMs = DesktopFetchStrategy.observationLoopWaitMs(
                        intervalMinutes, lastObsFetchMs, lastLoopPassMs, planNow,
                    )
                    DesktopFetchSchedule.store.updateObservation(
                        nextAtMs = waitMs?.let { planNow + it },
                        paused = waitMs == null,
                        nowMs = planNow,
                    )
                    // One line per plan: the only record of why the next fetch is 10 vs 60 min away
                    // (a monitor in DPMS standby reads as screen off).
                    weatherDao.log(
                        OBS_LOOP_PLAN_TAG,
                        "screenOn=$screenOn charging=$isCharging level=$level watchArmed=$watchArmed " +
                            "intervalMin=${intervalMinutes ?: "none"} " +
                            "waitSec=${waitMs?.let { it / 1000L } ?: "none"}" +
                            (wakeReason?.let { " wake=$it" } ?: ""),
                        "INFO",
                    )
                    wakeReason = null

                    if (waitMs == null) {
                        Log.i(TAG, "Observation loop: background fetch suspended (battery $level%, screenOn=$screenOn). Re-checking in 5 min.")
                        wakeReason = withTimeoutOrNull(SUSPEND_RECHECK_INTERVAL_MS) { observationLoopWake.receive() }
                        continue
                    }

                    if (waitMs > 0L) {
                        val woke = withTimeoutOrNull(waitMs) { observationLoopWake.receive() }
                        if (woke != null) {
                            wakeReason = woke
                            continue
                        }
                    }
                    lastLoopPassMs = System.currentTimeMillis()
                    if (presence.isAway) {
                        presence.countSkippedObservation()
                        continue
                    }
                    if (catchUpRefreshJob?.isActive == true) {
                        // A wake/network-restore client reset is already scheduled to restart the
                        // loops on a fresh HttpClient momentarily; don't start a doomed fetch on
                        // the pre-suspend client only to have restartWithFreshClients cancel it.
                        weatherDao.log("OBS_LOOP_SKIP", "reason=wake_catchup_pending", "INFO")
                        delay(1_000L)
                        continue
                    }

                    // Screen on: this loop refreshes the viewed source's current temp and actuals below.
                    // The forecast only when it is due by the normal cadence — never sooner because the
                    // screen is on (ViewingRefreshPolicy). Covers a forecast loop whose timer froze in suspend.
                    var fullRefreshSuppliedObservations = false
                    if (screenOn) {
                        val lastForecast = weatherDao.getLastSuccessfulFetch(config.displaySource, config.lat, config.lon)
                        if (ViewingRefreshPolicy.forecastDue(lastForecast, activeForecastCadenceMs(), System.currentTimeMillis())) {
                            try {
                                Log.i(TAG, "Viewing: forecast due by cadence for ${config.displaySource}; refreshing now.")
                                val outcome = runForecastSync(
                                    newRepo,
                                    DesktopSyncRequest.forCadence(config.displaySource, "viewing_forecast_due"),
                                )
                                fullRefreshSuppliedObservations = outcome.suppliedObservations
                                panelPublisher.publishForecastState(outcome.snapshot)
                                notifyDataUpdated()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.i(TAG, "Viewing forecast refresh failed: ${e.message}")
                            }
                        }
                    }

                    // The 15-minute nowcast rides this tick (no timer of its own); it gates itself on
                    // Open-Meteo displayed + rain plausible (NowcastRefreshPolicy).
                    try {
                        val nowcast = newRepo.refreshNowcastIfDue(DesktopNowcast.store, config.effectiveSources, "obs_loop")
                        if (nowcast != null) {
                            panelPublisher.triggerPanelRefresh()
                            notifyDataUpdated()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.i(TAG, "Nowcast refresh failed: ${e.message}")
                    }

                    if (fullRefreshSuppliedObservations) {
                        Log.i(
                            TAG,
                            "Temp actuals loop: full refresh supplied observations; skipping redundant observations-only fetch.",
                        )
                        continue
                    }

                    val tickReason = if (isCharging) "charging_loop" else "obs_loop"
                    launchClimateNormalsSettle(
                        activeRepo = newRepo,
                        reason = "current_temp:$tickReason",
                        stillDisplayed = { launchRefreshPublishes(config, currentConfig) },
                    )
                    try {
                        Log.i(TAG, "Temp actuals loop refresh starting for ${config.displaySource} (charging=$isCharging, level=$level%)...")
                        // Charging: every visible source's feed, each once (Android's charging loop; the
                        // shared CurrentConditionsRun). On battery, the displayed source alone
                        // (CurrentTempCadence: primary only on battery).
                        var deferredEnrichments: (suspend () -> Boolean)? = null
                        val result = launchRefreshJobs.fetchOnce(LaunchRefreshJobs.observationKey(config)) {
                            if (isCharging) {
                                newRepo.refreshObservations(
                                    visibleSources = config.effectiveSources.map(WeatherSource::fromId),
                                    reason = "charging_loop",
                                    onEnrichmentsReady = { deferredEnrichments = it },
                                )
                            } else {
                                newRepo.refreshObservations(
                                    reason = "obs_loop",
                                    onEnrichmentsReady = { deferredEnrichments = it },
                                )
                            }
                        }
                        if (result == null) {
                            // A catch-up is already fetching these observations; it publishes them.
                            weatherDao.log(OBS_FETCH_COALESCED_TAG, "caller=obs_loop source=${config.displaySource}", "INFO")
                            continue
                        }
                        panelPublisher.publishForecastState(result)
                        checkDominantTempWatch(newRepo, result, "obs_loop")
                        checkRainStartWatch("obs_loop")
                        dataStatusState.value = DataStatus.Live(weatherDao.getLastSuccessfulFetch(config.displaySource, config.lat, config.lon) ?: System.currentTimeMillis())
                        notifyDataUpdated()
                        deferredEnrichments?.let {
                            launchPostPublishEnrichments(
                                newRepo,
                                tickReason,
                                stillDisplayed = { launchRefreshPublishes(config, currentConfig) },
                                runEnrichments = it,
                            )
                        }
                        launchHourlyBackfillIfNeeded(
                            newRepo,
                            config,
                            result,
                            tickReason,
                            stillDisplayed = { launchRefreshPublishes(config, currentConfig) },
                        )
                        Log.i(TAG, "Temp actuals loop refresh successful.")
                    } catch (e: CancellationException) {
                        Log.i(TAG, "Temp actuals loop refresh cancelled.")
                        throw e
                    } catch (e: Exception) {
                        Log.i(TAG, "Temp actuals loop refresh failed: ${e.message}")
                        val isOffline = isOfflineException(e)
                        val reason = if (isOffline) "offline" else "source_error"
                        weatherDao.log("REFRESH_FAIL", "temp actuals: $reason ${e.message}", "WARN")
                        val lastSuccess = weatherDao.getLastSuccessfulFetch(config.displaySource, config.lat, config.lon)
                        dataStatusState.value = deriveDataStatus(
                            cachePresent = forecastState.value != null,
                            lastFetchMs = lastSuccess,
                            refreshFailed = true,
                            failureIsOffline = isOffline,
                        )
                        notifyDataUpdated()
                    }
                }
            }

            // 3c. Forecast fetch loop. Sleeps until the earliest due time across the
            // sources (shared ForecastSchedule), capped at 24 h, and is woken sooner by a power-tier change
            // or the screen coming on. Every wake re-plans each source (ForecastHorizonCadence, one rule
            // for every source). performance/261025-every-forecast-fetch-long.md
            launch {
                // The launch refresh owns the first minutes; planning now would fetch beside it. After
                // a startup or a resume the loop plans as soon as it is done (forecastLoopWaitsForLaunch).
                // During a source-change settle, due SOURCE_RETRY rows still fire on time without opening
                // the cadence plan gate.
                val startMs = System.currentTimeMillis()
                var retriesDuringSettle = 0
                val endedBy = awaitLaunch(
                    reason,
                    launchJob,
                    wake = forecastLoopWake,
                    nextRetryAtMs = { earliestSourceRetry(config, System.currentTimeMillis())?.second },
                    onRetryDue = {
                        val (isCharging, _) = PowerDetector.getPowerState()
                        val screenOn = ScreenStateDetector.isScreenOn()
                        val dueRetries = collectDueSourceRetries(config, System.currentTimeMillis(), isCharging, screenOn, emptySet())
                        if (dueRetries.isNotEmpty()) {
                            retriesDuringSettle += dueRetries.size
                            launchRefreshJobs.launchRetry {
                                runDueSourceRetries(dueRetries, config, newRepo, wakeLoopOnFailure = true)
                            }
                        }
                    },
                )
                weatherDao.log(
                    "FORECAST_LOOP_START",
                    "reason=$reason endedBy=$endedBy waitedSec=${(System.currentTimeMillis() - startMs) / 1000} retriesDuringSettle=$retriesDuringSettle",
                    "INFO",
                )
                while (true) {
                    val (isCharging, level) = PowerDetector.getPowerState()
                    val screenOn = ScreenStateDetector.isScreenOn()
                    val activeSource = config.displaySource
                    // Other APIs on the same cadence — only those viewed in the last 8 days; the rest
                    // are fetched when the user switches to them (SourceFetchGate).
                    val nonActiveSources = DesktopSourceFetchGate.otherSources(weatherDao, config)
                    val sources = listOf(activeSource) + nonActiveSources

                    val planner = DesktopForecastPlanner(
                        weatherDao, config.lat, config.lon, PowerDetector.PowerState(isCharging, level), screenOn,
                        wakeAtMs = preUnplug.nextWake()?.atMs,
                    )

                    val planNow = System.currentTimeMillis()
                    val fetchPlan = planner.plan(sources, planNow)
                    val plans = fetchPlan.sources.associateBy { it.sourceId }
                    val due = plans.filterValues { it.parts != null }
                    if (presence.isAway) {
                        // Nobody is here: fetch nothing; the return wakes this loop (onPresenceTransition).
                        presence.countSkippedForecasts(due.size)
                        weatherDao.log(
                            "FORECAST_LOOP_SLEEP",
                            "sleepMin=${ForecastSchedule.MAX_SLEEP_MS / 60_000L} reason=AWAY due=${due.keys.joinToString(",")}",
                            "INFO",
                        )
                        val wokeBy = withTimeoutOrNull(ForecastSchedule.MAX_SLEEP_MS) { forecastLoopWake.receive() }
                        if (wokeBy != null) weatherDao.log("FORECAST_LOOP_WAKE", "reason=$wokeBy", "INFO")
                        continue
                    }
                    // Every plan is logged, `parts=none` included, as Android's sync (ForecastFetchPlan).
                    weatherDao.log(ForecastParts.PLAN_TAG, fetchPlan.line, "INFO")
                    var fetchFailed = false

                    // A due source retry fetches the displayed source in full even when its cadence is not due.
                    // Due once: consumed whether it runs or is skipped on battery with the screen off
                    // (SourceRetry.shouldFire), so a skipped or capped chain never re-fires on later wakes.
                    val dueRetries = collectDueSourceRetries(config, planNow, isCharging, screenOn, due.keys)
                    val activePlan = due[activeSource]
                    if (activePlan != null) {
                        try {
                            Log.i(TAG, "Loop forecast refresh starting for active source: $activeSource parts=${activePlan.parts} horizon=${activePlan.horizon} retry=false (charging=$isCharging, level=$level%)...")
                            val result = runForecastSync(
                                newRepo,
                                DesktopSyncRequest.forCadence(activeSource, "forecast_loop", activePlan.parts, activePlan.horizon),
                            ).snapshot
                            panelPublisher.publishForecastState(result)
                            dataStatusState.value = DataStatus.Live(System.currentTimeMillis())
                            notifyDataUpdated()
                            Log.i(TAG, "Active source forecast refresh successful.")
                        } catch (e: CancellationException) {
                            Log.i(TAG, "Loop refresh cancelled.")
                            throw e
                        } catch (e: Exception) {
                            fetchFailed = true
                            Log.i(TAG, "Active source forecast refresh failed: ${e.message}")
                            val isOffline = isOfflineException(e)
                            val reason = if (isOffline) "offline" else "source_error"
                            weatherDao.log("REFRESH_FAIL", "$reason ${e.message}", "WARN")
                            onForecastFetchFailed(activeSource, e, trigger = "forecast_loop", wakeLoop = false)
                            val lastSuccess = weatherDao.getLastSuccessfulFetch(config.displaySource, config.lat, config.lon)
                            dataStatusState.value = deriveDataStatus(
                                cachePresent = forecastState.value != null,
                                lastFetchMs = lastSuccess,
                                refreshFailed = true,
                                failureIsOffline = isOffline,
                            )
                            notifyDataUpdated()
                        }
                    }

                    for (otherSource in nonActiveSources) {
                        val plan = due[otherSource] ?: continue
                        try {
                            Log.i(TAG, "Refreshing forecast for non-active source: $otherSource parts=${plan.parts} horizon=${plan.horizon}...")
                            val otherService = DesktopWeatherService(
                                config.lat,
                                config.lon,
                                otherSource,
                                config.settings.apiKeys,
                                weatherDao,
                                nowcastStore = DesktopNowcast.store, radarNowStore = DesktopRadarNow.store,
                                tafStore = DesktopTaf.store,
                                personalStationWeight = config.personalStationWeight(),
                            )
                            val otherRepo = DesktopWeatherRepository(
                                otherService,
                                weatherDao,
                                config.lat,
                                config.lon,
                                otherSource,
                                config.personalStationWeight(),
                                cloudCoverHour = { currentConfig?.settings?.cloudCoverHour ?: com.weatherwidget.shared.settings.DisplaySettings.DEFAULT_CLOUD_COVER_HOUR },
                            )
                            runForecastSync(
                                otherRepo,
                                DesktopSyncRequest.forCadence(otherSource, "forecast_loop_other", plan.parts, plan.horizon),
                            )
                            otherService.close()
                            Log.i(TAG, "Non-active source $otherSource forecast refresh successful.")
                            notifyDataUpdated()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            fetchFailed = true
                            Log.i(TAG, "Non-active source $otherSource forecast refresh failed: ${e.message}")
                            val isOffline = isOfflineException(e)
                            val reason = if (isOffline) "offline" else "source_error"
                            weatherDao.log("REFRESH_FAIL", "forecast other $otherSource: $reason ${e.message}", "WARN")
                        }
                    }

                    // Armed retries for active (when not cadence-due) and non-displayed sources fire here.
                    if (dueRetries.isNotEmpty()) {
                        if (runDueSourceRetries(dueRetries, config, newRepo, wakeLoopOnFailure = false)) {
                            fetchFailed = true
                        }
                    }

                    // Sleep until the next due part, judged after the fetches moved their markers.
                    val sleepNow = System.currentTimeMillis()
                    val next = planner.next(sources, sleepNow)
                    val sleep = ForecastSchedule.sleep(next, sleepNow, fetchFailed)
                    // The earliest armed retry — the displayed source's or a refresh-all's failed one — wakes the
                    // loop at its time, not at the cadence.
                    val nextRetry = earliestSourceRetry(config, sleepNow)
                    val retryInMs = nextRetry?.let { it.second - sleepNow }
                    val sleepMs = SourceRetry.loopSleepMs(retryInMs, sleep.ms)
                    val forecastBySource = sources.mapNotNull { src ->
                        val cadenceAt = planner.plan(src, sleepNow).nextDue?.atMs
                        val retryAt = sourceRetryState.retryAtMs(src, sleepNow)
                        listOfNotNull(cadenceAt, retryAt).minOrNull()?.let { src to it }
                    }.toMap()
                    val nextForecastSource = if (sleepMs < sleep.ms) nextRetry?.first else sleep.next?.sourceId
                    DesktopFetchSchedule.store.updateForecast(
                        nextAtMs = sleepNow + sleepMs,
                        nextSourceId = nextForecastSource,
                        bySourceMs = forecastBySource,
                        nowMs = sleepNow,
                    )
                    weatherDao.log(
                        "FORECAST_LOOP_SLEEP",
                        if (sleepMs < sleep.ms) "sleepMin=${sleepMs / 60_000L} reason=SOURCE_RETRY next=${nextRetry?.first}" else sleep.logLine(),
                        "INFO",
                    )
                    val wokeBy = withTimeoutOrNull(sleepMs) { forecastLoopWake.receive() }
                    if (wokeBy != null) weatherDao.log("FORECAST_LOOP_WAKE", "reason=$wokeBy", "INFO")
                }
            }

            // 3d. Non-primary actuals (observations) loop — 30 min, only while charging + screen on.
            // Keeps the non-displayed sources' actual/current temp fresh for an instant toggle,
            // without paying for it on battery or while the monitor is asleep. Off-charger or
            // screen-off, non-primary actuals fall back to the slower non-active forecast loop (3c).
            launch {
                while (true) {
                    val (isCharging, _) = PowerDetector.getPowerState()
                    val delayMs = DesktopFetchStrategy.getNonPrimaryObservationDelayMs(
                        isCharging = isCharging,
                        screenOn = ScreenStateDetector.isScreenOn(),
                    )
                    if (delayMs == null) {
                        // Gated off (battery or screen off): re-check soon so non-primary actuals
                        // resume within minutes of plugging in / the screen waking, not 30 min later.
                        delay(SUSPEND_RECHECK_INTERVAL_MS)
                        continue
                    }

                    delay(delayMs)

                    val nonActiveSources = DesktopSourceFetchGate.otherSources(weatherDao, config)
                    for (otherSource in nonActiveSources) {
                        try {
                            Log.i(TAG, "Non-primary actuals refresh starting for $otherSource...")
                            val otherService = DesktopWeatherService(
                                config.lat,
                                config.lon,
                                otherSource,
                                config.settings.apiKeys,
                                weatherDao,
                                nowcastStore = DesktopNowcast.store, radarNowStore = DesktopRadarNow.store,
                                tafStore = DesktopTaf.store,
                                personalStationWeight = config.personalStationWeight(),
                            )
                            val otherRepo = DesktopWeatherRepository(
                                otherService,
                                weatherDao,
                                config.lat,
                                config.lon,
                                otherSource,
                                config.personalStationWeight(),
                                cloudCoverHour = { currentConfig?.settings?.cloudCoverHour ?: com.weatherwidget.shared.settings.DisplaySettings.DEFAULT_CLOUD_COVER_HOUR },
                            )
                            otherRepo.refreshObservations()
                            otherService.close()
                            Log.i(TAG, "Non-primary actuals refresh successful for $otherSource.")
                            notifyDataUpdated()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.i(TAG, "Non-primary actuals refresh failed for $otherSource: ${e.message}")
                            val reason = if (isOfflineException(e)) "offline" else "source_error"
                            weatherDao.log("REFRESH_FAIL", "non-primary actuals $otherSource: $reason ${e.message}", "WARN")
                        }
                    }
                }
            }
        }
    }

}

