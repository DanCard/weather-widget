package com.weatherwidget.desktop

import com.weatherwidget.shared.months.MonthsSpan
import com.weatherwidget.shared.months.MonthsZoomAction
import com.weatherwidget.shared.months.MonthsZoomController
import com.weatherwidget.shared.ui.InteractiveWeatherController
import com.weatherwidget.shared.ui.InteractiveWeatherState
import com.weatherwidget.shared.ui.PopupNoticeSlot
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.draw.alpha
import com.weatherwidget.shared.util.FailureBannerStage
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import com.weatherwidget.shared.graph.FailureBannerLayout
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.weatherwidget.data.model.DataStatus
import com.weatherwidget.data.model.ForecastSnapshot
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.ZoomStage
import com.weatherwidget.shared.util.DayClickResolver
import com.weatherwidget.shared.util.DayTap
import com.weatherwidget.shared.util.Log
import com.weatherwidget.shared.util.NoHourlyChecker
import com.weatherwidget.util.NavigationUtils
import com.weatherwidget.data.remote.HourlyOnDemand
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.roundToInt
import com.weatherwidget.data.remote.SourceErrorDetails

private const val TAG = "Main"

/** Gap between the header row and the graph below it. */
private const val HEADER_GRAPH_SPACER_DP = 4

/** Today's column solid high (the current temperature, while there is one) — lets tests compare it with the header. */
internal val TodayColumnSolidHigh = SemanticsPropertyKey<Float?>("TodayColumnSolidHigh")

/** Today's column forecast delta text — lets tests compare it with the hourly graph's label. */
internal val TodayColumnForecastDelta = SemanticsPropertyKey<String?>("TodayColumnForecastDelta")

@Composable
internal fun WidgetPopup(
    config: DesktopConfig,
    forecast: ForecastSnapshot?,
    dataStatus: DataStatus,
    resolvedCurrentTemp: Float? = null,
    resolvedDeltaFromYesterday: Float? = null,
    /** The source whose fetch has ended with no rows here; see [DesktopSourceWait.NO_DATA]. */
    noDataSourceId: String? = null,
    onUpdateLocation: () -> Unit,
    onUpdateConfig: (DesktopConfig) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenCurrentObservations: (java.time.LocalDate) -> Unit,
    onOpenComparison: (viewedDate: LocalDate) -> Unit = {},
    onOpenSimLoop: () -> Unit = {},
    onOpenRadar: () -> Unit = {},
    onRegisterArrowKeyHandler: (((left: Boolean) -> Boolean)?) -> Unit = {},
    onRegisterHomeKeyHandler: ((() -> Unit)?) -> Unit = {},
    onNeedHistory: (Int) -> Unit = {},
    onNeedHourlyRefresh: (date: LocalDate, onComplete: (List<HourlyForecast>) -> Unit) -> Unit = { _, _ -> },
    onDayClickAudit: (String) -> Unit = {},
    onHourlyAudit: (tag: String, message: String) -> Unit = { _, _ -> },
    transientMessage: String? = null,
    currentTempFetchError: String? = null,
    currentTempFetchPill: DesktopFailurePill? = null,
    currentTempFetchIsWarmup: Boolean = false,
    currentTempFetchDetails: com.weatherwidget.data.remote.SourceErrorDetails.Content? = null,
    nowOverrideMs: Long? = null,
    /**
     * The window's clock, advanced each STATUS_TICK_MS with the header temperature. The hourly graph
     * draws with it, so its fetch-dot age ("7m") and NOW line move on that tick: reading the time inside
     * the graph froze both until new data arrived (7m shown at a 10 min age, 2026-11-06). Sharing the
     * header's tick adds no wakeup. [nowOverrideMs] (tests) wins.
     */
    clockMs: Long? = null,
    dataUpdateCount: Int = 0,
    onForecastDeltaPlaced: ((com.weatherwidget.shared.graph.ForecastDeltaLabel.Outcome) -> Unit)? = null,
    fetchSchedule: com.weatherwidget.shared.util.FetchScheduleSnapshot? = null,
    rainStartBanner: RainStartBanner? = null,
    onDismissRainStartBanner: () -> Unit = {},
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
      // One shared scale for header + graph so everything grows together with the window.
      // Density-independent (maxHeight and 320.dp both carry density). ~2x at a typical window.
      val uiScale = (maxHeight / 320.dp).coerceIn(1f, 3f)
      var headerHeightPx by remember { mutableStateOf(0f) }
      // Banner for a day-tap or hourly pan whose hourly data is missing: "Fetching…" while its
      // on-demand fetch runs (held until it completes), then the result if the data is still
      // missing (auto-dismissed). Hoisted above both views so hourly and daily share the single
      // bottom-center notice pill slot (PopupNoticeSlot). Keyed on the displayed source so a
      // switch drops the previous source's banner immediately (SourceBanner).
      var noHourlyMessage by remember(config.displaySource) { mutableStateOf<String?>(null) }
      var noHourlyFetching by remember(config.displaySource) { mutableStateOf(false) }
      LaunchedEffect(noHourlyMessage, noHourlyFetching) {
          if (noHourlyMessage != null && !noHourlyFetching) {
              kotlinx.coroutines.delay(NoHourlyChecker.MESSAGE_DURATION_MS)
              noHourlyMessage = null
          }
      }
      Surface(modifier = Modifier.fillMaxSize()) {
        when (dataStatus) {
            is DataStatus.Error -> CenteredMessage(dataStatus.message)
            is DataStatus.Loading -> CenteredMessage("Loading…")
            is DataStatus.FetchingLocation -> CenteredMessage("Getting weather for ${dataStatus.placeName}…")
            is DataStatus.NoData -> CenteredMessage("Tap to configure")
            is DataStatus.Live, is DataStatus.Stale -> {
                val snapshot = forecast ?: return@Surface
                // A click moves config at once; the snapshot follows when its load returns, 0.3-1.4 s
                // later. Anything drawn from the snapshot therefore uses snapshot.sourceId, never
                // config's source: the mix found no forecast, which redrew the hourly graph without
                // one and named a different station (the 2026-11-01 "aw020 66°" flash).
                val selectedSource = com.weatherwidget.data.model.WeatherSource.fromDisplaySource(config.displaySource)
                val snapshotIsSelectedSource = snapshot.sourceId == selectedSource.id
                var loadIsSlow by remember(selectedSource, snapshot.sourceId) { mutableStateOf(false) }
                LaunchedEffect(selectedSource, snapshot.sourceId) {
                    if (!snapshotIsSelectedSource) {
                        kotlinx.coroutines.delay(DesktopSourceWait.SLOW_LOAD_MS)
                        loadIsSlow = true
                    }
                }
                val sourceWait = DesktopSourceWait.resolve(
                    snapshotIsSelectedSource = snapshotIsSelectedSource,
                    loadIsSlow = loadIsSlow,
                    snapshotIsEmpty = snapshot.raw.hourly.isEmpty() && snapshot.raw.daily.isEmpty(),
                    fetchEndedEmpty = noDataSourceId == selectedSource.id,
                )
                LaunchedEffect(sourceWait, selectedSource) {
                    if (sourceWait != null) {
                        val line = "state=$sourceWait source=${selectedSource.id} snapshot=${snapshot.sourceId}"
                        Log.i(TAG, "${DesktopSourceWait.LOG_TAG} $line")
                        DesktopAppLogQueue.log(DesktopSourceWait.LOG_TAG, line, "INFO")
                    }
                }
                // Once the graph is blanked the header must not keep the old source's rain and icon
                // either, or its forecast would still sit under the new label.
                val headerSnapshot = if (sourceWait != null) {
                    ForecastSnapshot(selectedSource.id, com.weatherwidget.data.model.RawFetch(), com.weatherwidget.data.model.ResolvedView())
                } else {
                    snapshot
                }
                // One current temperature for the header and today's column: the published value,
                // else the snapshot's own (startup / preview).
                val displayCurrentTemp = resolvedCurrentTemp ?: headerSnapshot.resolved.currentTemp
                // Published by the daily branch below from the days it actually renders. The header
                // is composed before the daily surface measures itself, so this is reported upward
                // rather than recomputed here: the daily column count depends on the graph area's
                // width, and zoom-out prepends history columns that `getVisibleDateRange` knows
                // nothing about (see DesktopDailyForecastModel.build). Defaults to true so the
                // first frame shows both buttons rather than flashing one in.
                var dailyTodayInView by remember { mutableStateOf(true) }
                var dailyObservationsInView by remember { mutableStateOf(true) }
                var dailyHomeDateOffset by remember { mutableStateOf(0) }
                val toggleWeatherSource = { cycleDisplaySource(config, onUpdateConfig) }
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawWithContent {
                            drawContent()
                            if (snapshotIsSelectedSource) {
                                DesktopSourceSwitch.onFrameRendered(snapshot.sourceId)
                            }
                        }
                        .padding(start = 12.dp, top = 0.dp, end = 12.dp, bottom = 0.dp),
                ) {
                    // Measured for the daily graph's DailyTopStack: its top labels may overlap the
                    // header by a shared fraction of this height.
                    Box(modifier = Modifier.fillMaxWidth().onSizeChanged { headerHeightPx = it.height.toFloat() }) {
                        WidgetHeader(
                            config = config,
                            forecast = headerSnapshot,
                            resolvedCurrentTemp = displayCurrentTemp,
                            resolvedDeltaFromYesterday = resolvedDeltaFromYesterday,
                            onUpdateConfig = onUpdateConfig,
                            onOpenSettings = onOpenSettings,
                            onOpenCurrentObservations = onOpenCurrentObservations,
                            onOpenComparison = onOpenComparison,
                            onUpdateLocation = onUpdateLocation,
                            headerTime = LocalDateTime.now().plusHours(config.hourlyOffset.toLong()),
                            scale = uiScale,
                            todayInView = dailyTodayInView,
                            observationsInView = dailyObservationsInView,
                            homeDateOffset = dailyHomeDateOffset,
                            onRegisterHomeKeyHandler = onRegisterHomeKeyHandler,
                            dataUpdateCount = dataUpdateCount,
                        )
                    }

                    rainStartBanner?.let { banner ->
                        Spacer(Modifier.height(4.dp))
                        RainStartAlertBanner(
                            banner = banner,
                            uiScale = uiScale,
                            onDismiss = onDismissRainStartBanner,
                        )
                    }

                    Spacer(Modifier.height(HEADER_GRAPH_SPACER_DP.dp))

                    val hourlySourceIds = config.effectiveSources.toSet()
                    // The hours the hourly graph shows now (temperatureGraphHourWindow's framing):
                    // coverage is judged on these, not the whole day (NoHourlyChecker.hasHourlyForDay).
                    val currentView: () -> com.weatherwidget.shared.util.HourSpan = {
                        com.weatherwidget.shared.util.WeatherTimeUtils.hourWindow(
                            LocalDateTime.now().plusHours(config.hourlyOffset.toLong()),
                            DesktopGraphUtils.backHoursFor(config.zoomFactor).toLong(),
                            DesktopGraphUtils.forwardHoursFor(config.zoomFactor).toLong(),
                        )
                    }
                    // A day tap or a pan settling on a day Google has not covered: fetch that day
                    // under the "Fetching…" banner (HourlyOnDemand); the banner clears when its hours
                    // arrive, else says where the data ends.
                    val startHourlyFetch: (LocalDate, String) -> Unit = { date, trigger ->
                        val dayLabel = NoHourlyChecker.formatDayLabel(date)
                        noHourlyMessage = NoHourlyChecker.buildPendingMessage(dayLabel)
                        noHourlyFetching = true
                        val shownAt = System.currentTimeMillis()
                        onHourlyAudit(
                            "HOURLY_FETCH_BANNER",
                            "action=shown date=$date trigger=$trigger source=${config.displaySource}",
                        )
                        onNeedHourlyRefresh(date) { newHourly ->
                            val hasDay = NoHourlyChecker.hasHourlyForDay(newHourly, date, hourlySourceIds, DayClickResolver.dayTapView(LocalDateTime.now(), date))
                            onHourlyAudit(
                                "HOURLY_FETCH_BANNER",
                                "action=${if (hasDay) "cleared" else "no_data"} date=$date trigger=$trigger " +
                                    "source=${config.displaySource} shownMs=${System.currentTimeMillis() - shownAt} " +
                                    "rowsBySource=${newHourly.groupingBy { it.source }.eachCount()}",
                            )
                            noHourlyMessage = if (hasDay) {
                                null
                            } else {
                                NoHourlyChecker.buildResultMessage(
                                    dayLabel,
                                    false,
                                    NoHourlyChecker.lastHourlyEndLabel(newHourly, hourlySourceIds),
                                )
                            }
                            noHourlyFetching = false
                        }
                    }
                    // Nothing can be fetched for this day (the source's whole horizon is stored).
                    val showNoHourlyData: (LocalDate, List<HourlyForecast>) -> Unit = { date, hourly ->
                        noHourlyFetching = false
                        noHourlyMessage = NoHourlyChecker.buildMessage(
                            NoHourlyChecker.formatDayLabel(date),
                            NoHourlyChecker.lastHourlyEndLabel(hourly, hourlySourceIds),
                        )
                    }

                    val isHourly = config.viewMode.isHourly
                    if (sourceWait != null) {
                        Box(modifier = Modifier.fillMaxWidth().weight(1f).testTag("source_wait_surface")) {
                            CenteredMessage(sourceWait.message(selectedSource.displayName), fontSize = (12f * uiScale).sp)
                        }
                    } else if (isHourly) {
                        Box(modifier = Modifier.fillMaxWidth().weight(1f).testTag("hourly_temperature_surface")) {
                            // Shared scroll-zoom + drag-pan handlers for all three hourly graphs (delegated to :shared InteractiveWeatherController).
                            val interactiveState = config.toInteractiveState()
                            val applyInteractive: (InteractiveWeatherState) -> Unit = { next ->
                                val updated = config.withInteractiveState(next)
                                if (updated != config) onUpdateConfig(updated)
                            }
                            val handleZoomScroll: (Float, Int) -> Unit = { deltaZoom, cursorOffset ->
                                applyInteractive(InteractiveWeatherController.zoomHourly(interactiveState, deltaZoom, cursorOffset))
                            }
                            val handlePan: (Int) -> Unit = { deltaHours ->
                                applyInteractive(InteractiveWeatherController.panHourly(interactiveState, deltaHours))
                            }
                            val handleToggleZoom: (Int) -> Unit = { clickedOffset ->
                                applyInteractive(
                                    InteractiveWeatherController.toggleHourlyZoomStage(
                                        state = interactiveState,
                                        tappedOffsetHours = clickedOffset,
                                    ),
                                )
                            }
                            // ←/→ pan the hourly window by the same nav-jump the arrow buttons use.
                            SideEffect {
                                onRegisterArrowKeyHandler { left ->
                                    val next = InteractiveWeatherController.navHourly(interactiveState, if (left) -1 else 1)
                                    if (next != interactiveState) {
                                        applyInteractive(next)
                                        true
                                    } else {
                                        false
                                    }
                                }
                            }
                            // Whenever zoom or pan changes, ask for deeper history if the left edge of the
                            // visible window now reaches further back than what's cached. The offset is
                            // negative when panned into the past, so subtracting it extends the reach.
                            // The view settling on a window by ‹ ›, a drag or reopening, not a day tap:
                            // any day it shows that Google has not covered is fetched, or a future day
                            // with no hourly says where data ends, once the view has rested
                            // PAN_SETTLE_MS (a drag ends in one fetch). Keyed on the days in view, not
                            // the hourly data, so a failed fetch is not retried on every cache reload
                            // (plans/261009-hourly-pan-into-empty-day-fetches.md).
                            val panCenterMs = System.currentTimeMillis() + config.hourlyOffset * 3_600_000L
                            val panStartMs = panCenterMs - DesktopGraphUtils.backHoursFor(config.zoomFactor) * 3_600_000L
                            val panEndMs = panCenterMs + DesktopGraphUtils.forwardHoursFor(config.zoomFactor) * 3_600_000L
                            val panFirstDay = java.time.Instant.ofEpochMilli(panStartMs).atZone(ZoneId.systemDefault()).toLocalDate()
                            val panLastDay = java.time.Instant.ofEpochMilli(panEndMs).atZone(ZoneId.systemDefault()).toLocalDate()
                            val latestHourly by rememberUpdatedState(snapshot.raw.hourly)
                            // Keyed on the snapshot's source too: right after a switch the snapshot has
                            // none of the new source's rows, so the check waits for the rows it decides on.
                            LaunchedEffect(panFirstDay, panLastDay, config.displaySource, snapshot.sourceId) {
                                if (!snapshotIsSelectedSource) return@LaunchedEffect
                                kotlinx.coroutines.delay(HourlyOnDemand.PAN_SETTLE_MS)
                                if (noHourlyFetching) return@LaunchedEffect
                                val hourly = latestHourly
                                val panView = currentView()
                                val action = HourlyOnDemand.panAction(
                                    config.displaySource,
                                    panStartMs,
                                    panEndMs,
                                    ZoneId.systemDefault(),
                                    System.currentTimeMillis(),
                                    hourly.filter { it.source == null || it.source == config.displaySource },
                                    config.lat,
                                    config.lon,
                                ) { day -> NoHourlyChecker.hasHourlyForDay(hourly, day, hourlySourceIds, panView) }
                                if (action != HourlyOnDemand.PanAction.Nothing) {
                                    onHourlyAudit(
                                        "HOURLY_PAN_CHECK",
                                        "action=$action displaySource=${config.displaySource} " +
                                            "days=$panFirstDay..$panLastDay rowsTotal=${hourly.size} " +
                                            "rowsBySource=${hourly.groupingBy { it.source }.eachCount()}",
                                    )
                                }
                                when (action) {
                                    is HourlyOnDemand.PanAction.Fetch -> startHourlyFetch(action.date, "pan")
                                    is HourlyOnDemand.PanAction.NoDataMessage -> showNoHourlyData(action.date, hourly)
                                    HourlyOnDemand.PanAction.Nothing -> Unit
                                }
                            }
                            LaunchedEffect(config.zoomFactor, config.hourlyOffset) {
                                onNeedHistory(InteractiveWeatherController.earliestVisibleHoursBack(config.toInteractiveState()))
                            }
                            if (config.viewMode == ViewMode.CLOUD_COVER) {
                                CloudCoverGraph(
                                    hourly = snapshot.raw.hourly,
                                    observations = snapshot.raw.rawObservations,
                                    priorDayCloudForecast = snapshot.priorDayCloudForecast,
                                    retroCloudActual = snapshot.retroCloudActual,
                                    priorDayBandForecast = snapshot.priorDayBandForecast,
                                    retroCloudBands = snapshot.retroCloudBands,
                                    displaySourceId = snapshot.sourceId,
                                    latitude = config.lat,
                                    longitude = config.lon,
                                    modifier = Modifier.fillMaxSize(),
                                    centerOffsetHours = config.hourlyOffset,
                                    zoomFactor = config.zoomFactor,
                                    scale = uiScale,
                                    onViewModeChange = { targetView ->
                                        onUpdateConfig(config.copy(viewMode = targetView))
                                    },
                                    onToggleZoom = handleToggleZoom,
                                    onZoomScroll = handleZoomScroll,
                                    onPan = handlePan,
                                )
                            } else if (config.viewMode == ViewMode.PRECIPITATION) {
                                PrecipitationGraph(
                                    hourly = snapshot.raw.hourly,
                                    observations = snapshot.raw.rawObservations,
                                    hourlyActuals = snapshot.hourlyActuals,
                                    radarFrames = snapshot.radarFrames,
                                    displaySourceId = snapshot.sourceId,
                                    latitude = config.lat,
                                    longitude = config.lon,
                                    modifier = Modifier.fillMaxSize(),
                                    centerOffsetHours = config.hourlyOffset,
                                    zoomFactor = config.zoomFactor,
                                    scale = uiScale,
                                    onViewModeChange = { targetView ->
                                        onUpdateConfig(config.copy(viewMode = targetView))
                                    },
                                    onToggleZoom = handleToggleZoom,
                                    onZoomScroll = handleZoomScroll,
                                    onPan = handlePan,
                                    onOpenSimLoop = onOpenSimLoop,
                                    onOpenRadar = onOpenRadar,
                                    nowcastSlots = remember(snapshot.raw, snapshot.sourceId, config.lat, config.lon) {
                                        val nowMs = System.currentTimeMillis()
                                        com.weatherwidget.shared.nowcast.NowcastDisplay.bandSlots(DesktopNowcastView.series(config, snapshot.sourceId, nowMs = nowMs), nowMs)
                                    },
                                )
                            } else {
                                TemperatureGraph(
                                    hourly = snapshot.raw.hourly,
                                    currentTemp = snapshot.resolved.currentTemp,
                                    currentObservedAt = snapshot.resolved.currentObservedAt,
                                    appliedDelta = snapshot.resolved.appliedDelta,
                                    currentObservedTemp = snapshot.resolved.currentObservedTemp,
                                    forecastTempAtObservation = snapshot.resolved.forecastTempAtObservation,
                                    forecastAnchorTimeMs = snapshot.resolved.forecastAnchorTimeMs,
                                    observations = snapshot.raw.rawObservations,
                                    hourlyActuals = snapshot.hourlyActuals,
                                    displaySourceId = snapshot.sourceId,
                                    latitude = config.lat,
                                    longitude = config.lon,
                                    modifier = Modifier.fillMaxSize(),
                                    centerOffsetHours = config.hourlyOffset,
                                    zoomFactor = config.zoomFactor,
                                    scale = uiScale,
                                    personalStationWeight = config.personalStationWeight(),
                                    onViewModeChange = { targetView ->
                                        onUpdateConfig(config.copy(viewMode = targetView))
                                    },
                                    onToggleZoom = handleToggleZoom,
                                    onZoomScroll = handleZoomScroll,
                                    onPan = handlePan,
                                    useCelsius = config.settings.useCelsius,
                                    nowMs = nowOverrideMs ?: clockMs,
                                    onForecastDeltaPlaced = onForecastDeltaPlaced,
                                    fetchSchedule = fetchSchedule,
                                    liveHoverClock = nowOverrideMs == null,
                                )
                            }
                            // A view of future hours the shown source has no data for draws nothing:
                            // say so on the graph (NoHourlyChecker.emptyViewDay; Android draws the same
                            // text on its bitmap). Not while a no-hourly banner ("Fetching…" or this same
                            // news) is up: the notice follows once it clears.
                            val emptyView = currentView()
                            val emptyNotice = if (snapshotIsSelectedSource && !noHourlyFetching && noHourlyMessage == null) {
                                NoHourlyChecker.emptyViewDay(
                                    snapshot.raw.hourly, emptyView, setOf(snapshot.sourceId), LocalDateTime.now(),
                                )?.let { day ->
                                    NoHourlyChecker.buildMessage(
                                        NoHourlyChecker.formatDayLabel(day),
                                        NoHourlyChecker.lastHourlyEndLabel(snapshot.raw.hourly, setOf(snapshot.sourceId)),
                                    )
                                }
                            } else {
                                null
                            }
                            if (emptyNotice != null) {
                                LaunchedEffect(emptyNotice) {
                                    onHourlyAudit(
                                        NoHourlyChecker.EMPTY_NOTICE_TAG,
                                        NoHourlyChecker.emptyNoticeLine(snapshot.sourceId, emptyView, emptyNotice),
                                    )
                                }
                                Box(Modifier.fillMaxSize().testTag("hourly_empty_notice")) {
                                    CenteredMessage(emptyNotice, fontSize = (13f * uiScale).sp)
                                }
                            }
                            NavArrow(
                                alignment = Alignment.CenterStart,
                                enabled = config.hourlyOffset > NavigationUtils.MIN_HOURLY_OFFSET,
                                testTag = "hourly_nav_left",
                            ) {
                                val jump = DesktopGraphUtils.navJumpHours(config.zoomFactor)
                                val newOffset = (config.hourlyOffset - jump).coerceAtLeast(NavigationUtils.MIN_HOURLY_OFFSET)
                                Log.d(TAG, "HourlyNav: left jump=${-jump}h zoom=${config.zoomFactor} offset ${config.hourlyOffset}->$newOffset")
                                onUpdateConfig(config.copy(hourlyOffset = newOffset))
                            }
                            NavArrow(
                                alignment = Alignment.CenterEnd,
                                enabled = config.hourlyOffset < NavigationUtils.MAX_HOURLY_OFFSET,
                                testTag = "hourly_nav_right",
                            ) {
                                val jump = DesktopGraphUtils.navJumpHours(config.zoomFactor)
                                val newOffset = (config.hourlyOffset + jump).coerceAtMost(NavigationUtils.MAX_HOURLY_OFFSET)
                                Log.d(TAG, "HourlyNav: right jump=+${jump}h zoom=${config.zoomFactor} offset ${config.hourlyOffset}->$newOffset")
                                onUpdateConfig(config.copy(hourlyOffset = newOffset))
                            }

                            currentTempFetchError?.let { FetchFailureBanner(it, currentTempFetchPill, currentTempFetchDetails, currentTempFetchIsWarmup, uiScale, onOpenSettings) }
                        }
                    } else {
                        BoxWithConstraints(modifier = Modifier.fillMaxWidth().weight(1f).testTag("daily_forecast_surface")) {
                            val dimensions = DesktopDailyForecastModel.dimensions(
                                widthDp = maxWidth.value.roundToInt(),
                                heightDp = maxHeight.value.roundToInt(),
                            )
                            val nowMinuteBucket = (nowOverrideMs ?: System.currentTimeMillis()) / 60_000L
                            // Key on the config fields DesktopDailyForecastModel actually reads (NOT
                            // config.settings.weatherSource), so a source click does not rebuild the
                            // old snapshot's daily model before the new snapshot arrives.
                            val dailyState = remember(
                                snapshot,
                                dimensions,
                                nowMinuteBucket,
                                displayCurrentTemp,
                                config.lat,
                                config.lon,
                                config.dateOffset,
                                config.dailyExtraHistory,
                                config.settings.useCelsius,
                                config.settings.showFuturePriorForecast,
                                config.settings.todayOverlayDelta,
                                config.settings.todayOverlayDominantTemp,
                                config.settings.personalStationDiscount,
                                config.settings.cloudCoverHour,
                            ) {
                                DesktopDailyForecastModel.build(
                                    config = config,
                                    forecast = snapshot,
                                    dimensions = dimensions,
                                    now = nowOverrideMs
                                        ?.let { java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime() }
                                        ?: java.time.LocalDateTime.now(),
                                    currentTemp = displayCurrentTemp,
                                )
                            }

                            // Report today's on-screen status up to the header: it decides whether
                            // to show the current-observations button and which date the
                            // forecast-history button opens. Read off the rendered days, the only
                            // source that accounts for clamping and zoom-out history columns.
                            val todayOnScreen = dailyState.days.any { it.isToday }
                            val observationsOnScreen =
                                dailyState.days.any { it.isToday || it.daysFromToday == -1 }
                            SideEffect {
                                // The months view counts as off today, so the home button shows and
                                // brings back the daily view on today.
                                dailyTodayInView = todayOnScreen && !config.monthsView
                                dailyObservationsInView = observationsOnScreen
                                dailyHomeDateOffset = dailyState.homeDateOffset
                            }

                            // Sync both clamped values in one write so a simultaneous offset+zoom clamp
                            // doesn't clobber each other (two separate copy() calls off the same config would).
                            LaunchedEffect(dailyState.clampedDateOffset, dailyState.clampedExtraHistory) {
                                if (dailyState.clampedDateOffset != config.dateOffset ||
                                    dailyState.clampedExtraHistory != config.dailyExtraHistory) {
                                    onUpdateConfig(config.copy(
                                        dateOffset = dailyState.clampedDateOffset,
                                        dailyExtraHistory = dailyState.clampedExtraHistory,
                                    ))
                                }
                            }

                            // Snap-step horizontal drag → day offset; delegated to :shared InteractiveWeatherController.
                            val dailyInteractive = config.toInteractiveState()
                            val handleDailyPan: (Int) -> Unit = { steps ->
                                val next = InteractiveWeatherController.panDaily(
                                    state = dailyInteractive,
                                    steps = steps,
                                    canNavigateLeft = dailyState.canNavigateLeft,
                                    canNavigateRight = dailyState.canNavigateRight,
                                    clampedDateOffset = dailyState.clampedDateOffset,
                                )
                                val updated = config.withInteractiveState(next)
                                if (updated != config) onUpdateConfig(updated)
                            }
                            // Months view (line-graph zoom-out): the shared zoom rules decide; this only
                            // maps their actions onto config.
                            val monthsToday = LocalDate.now()
                            val applyMonthsAction: (MonthsZoomAction) -> Unit = { action ->
                                val next = DesktopMonthsModel.apply(action, config, monthsToday, dailyState.dimensions)
                                if (next != config) {
                                    Log.d(TAG, "MONTHS_ZOOM action=$action monthsView=${next.monthsView} span=${next.monthsSpan} end=${next.monthsEnd} dateOffset=${next.dateOffset}")
                                    onUpdateConfig(next)
                                }
                            }
                            // Scroll-wheel zoom → extra history days; clamped to model-computed bounds.
                            // Out past the densest daily view (or the end of its history) → months view.
                            val handleDailyZoom: (Int) -> Unit = { delta ->
                                when (
                                    val res = InteractiveWeatherController.zoomDaily(
                                        state = dailyInteractive,
                                        delta = delta,
                                        graphWidthDp = maxWidth.value,
                                        columns = dailyState.days.size,
                                        canZoomOut = dailyState.canZoomOut,
                                        canZoomIn = dailyState.canZoomIn,
                                        clampedExtraHistory = dailyState.clampedExtraHistory,
                                        rightEdge = dailyState.days.lastOrNull()?.date ?: monthsToday,
                                    )
                                ) {
                                    is InteractiveWeatherController.DailyZoomResult.OpenMonths -> applyMonthsAction(res.action)
                                    is InteractiveWeatherController.DailyZoomResult.Updated -> {
                                        val updated = config.withInteractiveState(res.state)
                                        if (updated != config) onUpdateConfig(updated)
                                    }
                                }
                            }
                            val dailyInput = Modifier.dailyPanZoomInput(
                                columnCount = dailyState.days.size,
                                onPanDays = handleDailyPan,
                                onZoomScroll = handleDailyZoom,
                            )
                            val monthsState = if (config.monthsView) DesktopMonthsModel.build(config, snapshot, monthsToday) else null
                            val panMonths: (Int) -> Unit = { days ->
                                monthsState?.let { st ->
                                    val next = DesktopMonthsModel.pan(config, st, days)
                                    if (next != config) onUpdateConfig(next)
                                }
                            }
                            // ←/→ step one day, gated by the same data bounds as the nav arrows.
                            SideEffect {
                                onRegisterArrowKeyHandler { left ->
                                    if (monthsState != null) {
                                        panMonths(if (left) -DesktopMonthsModel.KEY_PAN_DAYS else DesktopMonthsModel.KEY_PAN_DAYS); true
                                    } else if (left && dailyState.canNavigateLeft) {
                                        handleDailyPan(-1); true
                                    } else if (!left && dailyState.canNavigateRight) {
                                        handleDailyPan(1); true
                                    } else false
                                }
                            }

                            val handleDayClick: (LocalDate, DayClickResolver.DayTapZone) -> Unit = { clickedDate, zone ->
                                val visibleSourceIds = config.effectiveSources.toSet()
                                val clickNow = LocalDateTime.now()
                                val clickedDay = dailyState.days.find { it.date == clickedDate }
                                val routingPrecip = dayClickRoutingPrecip(
                                    config, clickedDate, dailyState.days, clickNow, snapshot.raw.hourly, snapshot.sourceId,
                                )
                                val precipProb = routingPrecip.probability
                                val targetView = DayClickResolver.resolveView(zone, clickedDay?.iconName, precipProb)
                                val newOffset = DayClickResolver.calculateHourlyOffset(clickNow, clickedDate)
                                val clickSource = when (zone) {
                                    DayClickResolver.DayTapZone.MAIN_COLUMN_UPPER -> "graph_day_upper"
                                    DayClickResolver.DayTapZone.MAIN_COLUMN -> "graph_day"
                                    DayClickResolver.DayTapZone.BOTTOM_ICON -> "graph_bottom_day"
                                }
                                onDayClickAudit(
                                    DayTap.line(
                                        clickedDate.toString(),
                                        targetView.name,
                                        newOffset,
                                        routingPrecip.auditText(),
                                        clickSource,
                                        "zone=$zone icon=${clickedDay?.iconName}",
                                    ),
                                )
                                val nextConfig = dayClickConfig(
                                    config, clickedDate, dailyState.days, zone, clickNow,
                                    snapshot.raw.hourly, snapshot.sourceId,
                                )
                                // The hours the tap opens (WIDE around noon), not the whole day (Fold 4, 2026-11-15).
                                val hasHourly = NoHourlyChecker.hasHourlyForDay(
                                    snapshot.raw.hourly, clickedDate, visibleSourceIds,
                                    DayClickResolver.dayTapView(clickNow, clickedDate),
                                )
                                // Google keeps 72 h of hourly; a later day is fetched now (HourlyOnDemand).
                                // Mid-switch the rows to judge are not here yet; the hourly view's pan
                                // check decides once they are.
                                val onDemandHours = if (snapshotIsSelectedSource) {
                                    HourlyOnDemand.hoursToCover(
                                        config.displaySource,
                                        clickedDate,
                                        ZoneId.systemDefault(),
                                        System.currentTimeMillis(),
                                        snapshot.raw.hourly.filter { it.source == null || it.source == config.displaySource },
                                        config.lat,
                                        config.lon,
                                    )
                                } else {
                                    null
                                }
                                val outcome = DayTap.outcome(onDemandHours, hasHourly)
                                // NoData stays on the daily view under its banner (DayTap); a fetch or a
                                // covered day opens the day's hourly view.
                                if (outcome != DayTap.Outcome.NoData) onUpdateConfig(nextConfig)
                                when (outcome) {
                                    is DayTap.Outcome.Fetch -> startHourlyFetch(clickedDate, "day_tap")
                                    DayTap.Outcome.NoData -> showNoHourlyData(clickedDate, snapshot.raw.hourly)
                                    DayTap.Outcome.Open -> noHourlyMessage = null
                                }
                                DayTap.noHourlyLine(outcome, clickedDate.toString(), targetView.name, hasHourly, noHourlyMessage)
                                    ?.let { onHourlyAudit(DayTap.NO_HOURLY_TAG, it) }
                            }

                            val todayBarTop = dailyState.days.firstOrNull { it.isToday }?.solidHigh
                            val todayBarSemantics = Modifier.semantics {
                                set(TodayColumnSolidHigh, todayBarTop)
                                set(TodayColumnForecastDelta, dailyState.todayOverlay?.deltaValueText)
                            }
                            if (monthsState != null) {
                                MonthsGraph(
                                    state = monthsState,
                                    useCelsius = config.settings.useCelsius,
                                    scale = uiScale,
                                    onAction = applyMonthsAction,
                                    onPanDays = panMonths,
                                    modifier = Modifier.fillMaxSize(),
                                    onSwitchSource = { id -> switchDisplaySource(config, id, onUpdateConfig) },
                                )
                            } else if (dailyState.dimensions.useGraph) {
                                DailyForecastGraph(
                                    state = dailyState,
                                    modifier = Modifier.fillMaxSize().then(dailyInput).then(todayBarSemantics),
                                    scale = uiScale,
                                    onDayClick = handleDayClick,
                                    useCelsius = config.settings.useCelsius,
                                    headerBottomPx = -with(LocalDensity.current) { HEADER_GRAPH_SPACER_DP.dp.toPx() },
                                    headerHeightPx = headerHeightPx,
                                )
                            } else {
                                DailyForecastTextMode(
                                    state = dailyState,
                                    modifier = Modifier.fillMaxSize().then(dailyInput).then(todayBarSemantics),
                                    onDayClick = handleDayClick,
                                    useCelsius = config.settings.useCelsius,
                                )
                            }

                            if (monthsState != null) {
                                NavArrow(
                                    alignment = Alignment.CenterStart,
                                    enabled = monthsState.bounds?.let { monthsState.window.start.isAfter(it.start) } == true,
                                    testTag = "months_nav_left",
                                ) { panMonths(-DesktopMonthsModel.KEY_PAN_DAYS) }
                                NavArrow(
                                    alignment = Alignment.CenterEnd,
                                    enabled = monthsState.bounds?.let { monthsState.window.end.isBefore(it.endInclusive) } == true,
                                    testTag = "months_nav_right",
                                ) { panMonths(DesktopMonthsModel.KEY_PAN_DAYS) }
                            } else {
                                NavArrow(
                                    alignment = Alignment.CenterStart,
                                    enabled = dailyState.canNavigateLeft,
                                    testTag = "daily_nav_left",
                                ) {
                                    onUpdateConfig(config.copy(dateOffset = dailyState.clampedDateOffset - 1))
                                }
                                NavArrow(
                                    alignment = Alignment.CenterEnd,
                                    enabled = dailyState.canNavigateRight,
                                    testTag = "daily_nav_right",
                                ) {
                                    onUpdateConfig(config.copy(dateOffset = dailyState.clampedDateOffset + 1))
                                }
                            }

                            // Source-wide failures, product quotas, and per-minute rate limits
                            // banner on both daily and hourly views (DesktopStatusBannerController).
                            currentTempFetchError?.let { FetchFailureBanner(it, currentTempFetchPill, currentTempFetchDetails, currentTempFetchIsWarmup, uiScale, onOpenSettings) }
                        }
                    }
                }
            }
        }
      }
      // One shared bottom-center notice pill across hourly and daily views (PopupNoticeSlot +
      // NoticePillStyle), matching Android's widget and full-screen notice pills.
      val displayedSourceId = WeatherSource.fromDisplaySource(config.displaySource).id
      val refreshNoticeText = LocalRefreshNotice.current?.textFor(RefreshNoticeSurface.POPUP, displayedSourceId)
      PopupNoticeSlot.resolve(
          noHourlyMessage = noHourlyMessage,
          transientMessage = transientMessage,
          refreshNoticeText = refreshNoticeText,
      )?.let { resolved ->
          when (resolved.source) {
              PopupNoticeSlot.Source.REFRESH ->
                  RefreshNoticePill(RefreshNoticeSurface.POPUP, Modifier.align(Alignment.BottomCenter), displayedSourceId = displayedSourceId)
              PopupNoticeSlot.Source.NO_HOURLY -> NoticePill(
                  text = resolved.text,
                  modifier = Modifier.align(Alignment.BottomCenter),
                  testTag = "no_hourly_message",
              )
              PopupNoticeSlot.Source.LOCATION_OR_HISTORY -> NoticePill(
                  text = resolved.text,
                  modifier = Modifier.align(Alignment.BottomCenter),
                  testTag = "popup_transient_notice",
              )
          }
      }
    }
}

/**
 * The fetch-failure banner over a graph: the widget's pill, laid out by the shared
 * [FailureBannerLayout] (wording, size, centring, stage) and only drawn here. Clicking it opens
 * [FailureDetailsCard] — the shared [SourceErrorDetails] content — as the widget's pill opens its error
 * page. [msg]'s first line keys the pill's stages. The warm-up notice (post-wake offline grace
 * window) has no pill and shows its card, [msg] alone, directly.
 */
@Composable
private fun BoxScope.FetchFailureBanner(
    msg: String,
    pill: DesktopFailurePill?,
    details: SourceErrorDetails.Content?,
    isWarmup: Boolean,
    uiScale: Float,
    onOpenSettings: () -> Unit,
) {
    // The pill shrinks at 8 s and fades at 24 s (FailureBannerStage, shared with the widget). Keyed
    // on the title so a repeat of the same failure stays quiet while a new one is shown in full.
    val bannerTitle = msg.substringBefore('\n')
    val bannerShownAtMs = remember(bannerTitle) { System.currentTimeMillis() }
    var bannerStage by remember(bannerTitle) { mutableStateOf(FailureBannerStage.FULL) }
    var showDetails by remember(bannerTitle) { mutableStateOf(false) }
    LaunchedEffect(bannerTitle, isWarmup) {
        bannerStage = FailureBannerStage.FULL
        if (isWarmup) return@LaunchedEffect
        for (boundaryMs in FailureBannerStage.STAGE_CHANGE_DELAYS_MS) {
            kotlinx.coroutines.delay(bannerShownAtMs + boundaryMs - System.currentTimeMillis())
            bannerStage = FailureBannerStage.at(System.currentTimeMillis() - bannerShownAtMs)
        }
    }
    if (isWarmup || pill == null || showDetails) {
        FailureDetailsCard(msg, details, pill?.sourceLabel.orEmpty(), isWarmup, uiScale, onClose = { showDetails = false }, onOpenSettings)
        return
    }
    BoxWithConstraints(modifier = Modifier.matchParentSize()) {
        val density = LocalDensity.current
        val textMeasurer = rememberTextMeasurer()
        val pxPerDp = density.density * uiScale
        fun style(main: Boolean, sizePx: Float) = TextStyle(
            fontSize = with(density) { sizePx.toSp() },
            fontWeight = if (main) FontWeight.Bold else FontWeight.Normal,
            letterSpacing = if (main) FailureBannerLayout.MAIN_LETTER_SPACING_EM.em else TextUnit.Unspecified,
        )
        fun measure(main: Boolean, text: String, sizePx: Float) =
            textMeasurer.measure(AnnotatedString(text), style(main, sizePx), softWrap = false, maxLines = 1)
        fun metrics(main: Boolean, sizePx: Float): Pair<Float, Float> {
            val m = measure(main, "Ag", sizePx)
            return -m.firstBaseline to (m.size.height - m.firstBaseline)
        }
        val layout = FailureBannerLayout.calculate(
            width = constraints.maxWidth.toFloat(),
            height = constraints.maxHeight.toFloat(),
            density = pxPerDp,
            sourceLabel = pill.sourceLabel,
            errorCode = pill.errorCode,
            failureTimeMs = pill.failureTimeMs,
            stage = bannerStage,
            retryAtMs = pill.retryAtMs,
            measureMain = { text, size -> measure(true, text, size).size.width.toFloat() },
            measureDetail = { text, size -> measure(false, text, size).size.width.toFloat() },
            mainMetrics = { size -> metrics(true, size) },
            detailMetrics = { size -> metrics(false, size) },
        ) ?: return@BoxWithConstraints
        val b = layout.bounds
        Box(
            modifier = Modifier
                .offset { IntOffset(b.left.roundToInt(), b.top.roundToInt()) }
                .size(with(density) { (b.right - b.left).toDp() }, with(density) { (b.bottom - b.top).toDp() })
                .clickable { showDetails = true }
                .testTag("failure_pill")
                .drawBehind {
                    val radius = CornerRadius(layout.cornerRadius)
                    drawRoundRect(Color(FailureBannerLayout.BACKGROUND_ARGB), cornerRadius = radius, alpha = layout.alpha)
                    drawRoundRect(
                        Color(FailureBannerLayout.BORDER_ARGB),
                        cornerRadius = radius,
                        style = Stroke(width = FailureBannerLayout.BORDER_WIDTH_DP * pxPerDp),
                        alpha = layout.alpha,
                    )
                    fun line(main: Boolean, text: String, sizePx: Float, baselineY: Float, argb: Int) {
                        val m = measure(main, text, sizePx)
                        drawText(
                            m,
                            color = Color(argb),
                            topLeft = Offset(layout.centerX - b.left - m.size.width / 2f, baselineY - b.top - m.firstBaseline),
                            alpha = layout.alpha,
                        )
                    }
                    line(true, layout.mainText, layout.mainTextSize, layout.mainBaselineY, FailureBannerLayout.MAIN_TEXT_ARGB)
                    val detail = layout.detailText
                    val detailSize = layout.detailTextSize
                    val detailBaseline = layout.detailBaselineY
                    if (detail != null && detailSize != null && detailBaseline != null) {
                        line(false, detail, detailSize, detailBaseline, FailureBannerLayout.DETAIL_TEXT_ARGB)
                    }
                },
        )
    }
}

/**
 * What a click on the pill shows: [details] (headline, summary, explanation, the provider's details
 * and the full response — the shared [SourceErrorDetails], worded as Android's error page), else
 * [msg] (the warm-up notice: first line the title). Close folds it back to the pill. There is no
 * dismissal (user, 2026-10-27): the banner stays until the failure or quota block ends, as on
 * Android. Warm-up renders informational blue, a real failure red.
 */
@Composable
private fun BoxScope.FailureDetailsCard(
    msg: String,
    details: SourceErrorDetails.Content?,
    sourceLabel: String,
    isWarmup: Boolean,
    uiScale: Float,
    onClose: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val surfaceColor = if (isWarmup) Color(0xFF1B2A3A) else Color(0xFF3E1C1C)
    val borderColor = if (isWarmup) Color(0xFF64B5F6) else Color(0xFFE57373)
    val titleColor = if (isWarmup) Color(0xFFBBDEFB) else Color(0xFFFFCDD2)
    val bodyColor = if (isWarmup) Color(0xFF90CAF9) else Color(0xFFEF9A9A)
    Surface(
        modifier = Modifier
            .align(Alignment.Center)
            .padding(12.dp)
            .widthIn(max = (560f * uiScale).dp)
            .testTag("failure_details"),
        shape = RoundedCornerShape(12.dp),
        color = surfaceColor.copy(alpha = 0.95f),
        border = androidx.compose.foundation.BorderStroke(1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 14.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            if (details == null) {
                val lines = msg.split("\n")
                Text(lines.first(), color = titleColor, fontSize = (14f * uiScale).sp, fontWeight = FontWeight.Bold)
                lines.drop(1).forEach { line ->
                    Text(line, color = bodyColor, fontSize = (12f * uiScale).sp, modifier = Modifier.padding(top = 2.dp))
                }
                return@Column
            }
            val now = System.currentTimeMillis()
            var showResponse by remember(details) { mutableStateOf(false) }
            Text(
                SourceErrorDetails.English.headline(sourceLabel, details.headline),
                color = titleColor,
                fontSize = (14f * uiScale).sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                SourceErrorDetails.English.summary(details.summary),
                color = titleColor,
                fontSize = (13f * uiScale).sp,
                modifier = Modifier.padding(top = 4.dp),
            )
            Text(
                SourceErrorDetails.English.explanation(details),
                color = bodyColor,
                fontSize = (12f * uiScale).sp,
                modifier = Modifier.padding(top = 6.dp),
            )
            androidx.compose.foundation.text.selection.SelectionContainer {
                Column(modifier = Modifier.padding(top = 8.dp)) {
                    details.rows.forEach { row ->
                        Text(
                            SourceErrorDetails.English.label(row.label),
                            color = bodyColor.copy(alpha = 0.75f),
                            fontSize = (11f * uiScale).sp,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                        Text(
                            SourceErrorDetails.English.value(row.value, now),
                            color = titleColor,
                            fontSize = (12f * uiScale).sp,
                            modifier = Modifier.testTag("failure_details_row_${row.label.name}"),
                        )
                    }
                    if (showResponse) {
                        details.rawResponse?.let { raw ->
                            Text(
                                raw,
                                color = bodyColor,
                                fontSize = (11f * uiScale).sp,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                modifier = Modifier.padding(top = 8.dp).testTag("failure_details_response"),
                            )
                        }
                    }
                }
            }
            Row(modifier = Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                @Composable
                fun action(text: String, tag: String, onClick: () -> Unit) = Text(
                    text,
                    color = titleColor,
                    fontSize = (12f * uiScale).sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.clickable(onClick = onClick).padding(vertical = 4.dp).testTag(tag),
                )
                if (details.rawResponse != null) {
                    action(
                        if (showResponse) SourceErrorDetails.English.HIDE_RESPONSE else SourceErrorDetails.English.SHOW_RESPONSE,
                        "failure_details_toggle_response",
                    ) { showResponse = !showResponse }
                }
                if (details.offerApiKeySettings) {
                    action(SourceErrorDetails.English.API_KEY_SETTINGS, "failure_details_api_keys", onOpenSettings)
                }
                action("Close", "failure_details_close", onClose)
            }
        }
    }
}

@Composable
private fun NavArrow(
    alignment: Alignment,
    enabled: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = alignment) {
        IconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.width(28.dp).fillMaxHeight().testTag(testTag),
        ) {
            Icon(
                imageVector = if (alignment == Alignment.CenterStart) {
                    Icons.AutoMirrored.Filled.KeyboardArrowLeft
                } else {
                    Icons.AutoMirrored.Filled.KeyboardArrowRight
                },
                contentDescription = null,
                tint = Color.White.copy(alpha = if (enabled) 0.75f else 0.18f),
            )
        }
    }
}




@Composable
private fun DailyForecastTextMode(
    state: DesktopDailyViewState,
    modifier: Modifier = Modifier,
    onDayClick: (LocalDate, DayClickResolver.DayTapZone) -> Unit = { _, _ -> },
    useCelsius: Boolean,
) {
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        state.days.forEach { day ->
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .testTag("day_tab_${day.date}")
                    .clickable {
                        onDayClick(day.date, DayClickResolver.DayTapZone.MAIN_COLUMN)
                    }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = day.label,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = (MaterialTheme.typography.labelSmall.fontSize.value * 1.3f).sp),
                    color = if (day.isToday) Color.Yellow else Color.White.copy(alpha = 0.62f),
                    maxLines = 1,
                )
                // Shared with Android's 1-row widget (DailyColumnBuilder.textHigh / textLow).
                val high = com.weatherwidget.shared.daily.DailyColumnBuilder.textHigh(day)
                val low = com.weatherwidget.shared.daily.DailyColumnBuilder.textLow(day)
                // A future provider forecast prints whole degrees, as Android's text mode (shared DailyColumn).
                val wholeDegrees = day.printsWholeDegrees
                Text(
                    text = com.weatherwidget.shared.util.TempUtils.formatDayTemp(high, useCelsius, day.printsWholeHighDegrees) ?: "--",
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = (MaterialTheme.typography.titleMedium.fontSize.value * 1.3f).sp),
                    color = Color.White,
                    maxLines = 1,
                )
                if (state.dimensions.cols >= 2) {
                    Text(
                        text = com.weatherwidget.shared.util.TempUtils.formatDayTemp(low, useCelsius, wholeDegrees) ?: "--",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = (MaterialTheme.typography.labelSmall.fontSize.value * 1.3f).sp),
                        color = Color.White.copy(alpha = 0.62f),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}



@Composable
internal fun RainStartAlertBanner(
    banner: RainStartBanner,
    uiScale: Float,
    onDismiss: () -> Unit,
    zoneId: java.time.ZoneId = java.time.ZoneId.systemDefault(),
) {
    val scale = uiScale.coerceIn(1f, 1.4f)
    val timeText = remember(banner.detectedAtMs, zoneId) {
        java.time.Instant.ofEpochMilli(banner.detectedAtMs)
            .atZone(zoneId)
            .format(java.time.format.DateTimeFormatter.ofPattern("h:mm a"))
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("rain_start_banner"),
        shape = RoundedCornerShape(8.dp),
        color = Color(0xFF14314D),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF4FC3F7).copy(alpha = 0.7f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Default.WaterDrop,
                contentDescription = null,
                tint = Color(0xFF4FC3F7),
                modifier = Modifier.size((16 * scale).dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${banner.title} · ${banner.body} ($timeText)",
                    color = Color.White,
                    fontSize = (11.5f * scale).sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                if (banner.details.isNotBlank()) {
                    Text(
                        text = banner.details,
                        color = Color(0xFFCFE8FF),
                        fontSize = (10.5f * scale).sp,
                        maxLines = 2,
                    )
                }
            }
            TextButton(
                onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier
                    .heightIn(min = 24.dp)
                    .testTag("rain_start_banner_dismiss"),
            ) {
                Text(
                    text = "Dismiss",
                    color = Color(0xFF81D4FA),
                    fontSize = (11f * scale).sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun CenteredMessage(text: String, fontSize: androidx.compose.ui.unit.TextUnit = androidx.compose.ui.unit.TextUnit.Unspecified) {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, style = MaterialTheme.typography.bodyMedium, fontSize = fontSize)
    }
}

internal fun DesktopConfig.toInteractiveState(): InteractiveWeatherState =
    InteractiveWeatherState(
        viewMode = viewMode,
        monthsView = monthsView,
        monthsSpan = MonthsSpan.fromMonths(monthsSpan),
        monthsEnd = monthsEnd?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
        dateOffset = dateOffset,
        dailyExtraHistory = dailyExtraHistory,
        hourlyOffset = hourlyOffset,
        zoomFactor = zoomFactor,
    )

internal fun DesktopConfig.withInteractiveState(state: InteractiveWeatherState): DesktopConfig =
    copy(
        viewMode = state.viewMode,
        monthsView = state.monthsView,
        monthsSpan = state.monthsSpan.months,
        monthsEnd = state.monthsEnd?.toString(),
        dateOffset = state.dateOffset,
        dailyExtraHistory = state.dailyExtraHistory,
        hourlyOffset = state.hourlyOffset,
        zoomFactor = state.zoomFactor,
    )
