package com.weatherwidget.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.graphics.painter.Painter
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.shared.actuals.ApiActualPicker
import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.desktop.theme.WeatherDarkColorScheme
import com.weatherwidget.desktop.theme.WeatherTypography
import com.weatherwidget.shared.graph.AxisScale
import com.weatherwidget.shared.graph.DataScreenStyle
import com.weatherwidget.shared.graph.DaySourceComparison
import com.weatherwidget.shared.graph.ForecastEvolutionCutoff
import com.weatherwidget.shared.sourceview.SourceViewTrigger
import java.time.ZoneId
import java.time.LocalDateTime
import java.time.Duration
import kotlinx.coroutines.delay
import com.weatherwidget.shared.graph.ForecastEvolutionGeometry
import com.weatherwidget.shared.graph.ForecastEvolutionGeometry.ErrorSample
import com.weatherwidget.shared.graph.ForecastEvolutionGeometry.EvolutionPoint
import com.weatherwidget.shared.graph.ForecastEvolutionGeometry.TimeAxis
import com.weatherwidget.shared.graph.ForecastEvolutionStyle
import com.weatherwidget.shared.graph.ForecastComparisonHeader
import com.weatherwidget.shared.graph.ForecastComparisonViewLogic
import com.weatherwidget.shared.graph.ForecastComparisonViewLogic.ButtonMode
import com.weatherwidget.shared.graph.ForecastComparisonViewLogic.GraphMode
import com.weatherwidget.shared.graph.NiceAxisScale
import com.weatherwidget.shared.graph.UpcomingRainfall
import com.weatherwidget.shared.graph.UpcomingRainfallPlacement
import com.weatherwidget.shared.util.TempUtils
import com.weatherwidget.stats.desktop.DesktopAccuracyCalculator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import com.weatherwidget.shared.stats.RainAccuracyReport
import com.weatherwidget.shared.stats.RainAccuracyRunner
import com.weatherwidget.shared.stats.TemperatureAccuracyTable
import com.weatherwidget.shared.util.Log
import com.weatherwidget.stats.desktop.DesktopRainAccuracyHost
import kotlin.math.abs
import kotlin.math.ceil

private const val MS_IN_A_DAY = 86_400_000L

/** When a History reload may blank the window. Pure so the rule is unit-tested. */
internal object ForecastComparisonReload {
    data class View(val date: LocalDate, val source: WeatherSource, val lat: Double, val lon: Double)

    /** Blank to "Loading…" only when [next] is a different view than the one on screen. */
    fun showsLoading(loaded: View?, next: View): Boolean = loaded != next
}

/** Everything the window needs for one (targetDate, source) view, computed off the UI thread. */
private data class ComparisonData(
    val points: List<EvolutionPoint>,
    val apiHigh: Float?,
    val apiLow: Float?,
    val appHigh: Float?,
    val appLow: Float?,
    val display: ForecastComparisonViewLogic.ActualsDisplay,
    /** Some "Location actual" line is drawn (past day, or today's settled low). */
    val snapshotCount: Int,
    val newestFetchAgeMs: Long?,
    val temperatureAccuracyRows: List<TemperatureAccuracyTable.Row>,
    /** The card's "Rain amount" section ([RainAccuracyTableView]); null when it failed to load. */
    val rainReport: RainAccuracyReport? = null,
    /** "All sources for <day>" (shared [DaySourceComparison]). */
    val sourceComparison: List<DaySourceComparison.Row> = emptyList(),
    /** Multi-day "Upcoming rainfall" card at the bottom (shared [UpcomingRainfall]). */
    val upcomingRainfall: UpcomingRainfall.SummaryByPeriod = UpcomingRainfall.SummaryByPeriod.EMPTY,
)

/**
 * Desktop port of Android's `ForecastComparisonActivity`: shows how the forecast for one target day
 * evolved across successive fetches (Evolution mode) and the error vs actuals (Error mode), with
 * day navigation, source cycling, an accuracy summary, and a freshness line. Graph geometry is the
 * shared [ForecastEvolutionGeometry]; drawing is Compose `DrawScope` (Android draws the same
 * geometry with `Canvas`/`Bitmap`).
 */
@Composable
internal fun ForecastComparisonWindow(
    /** This window's panel/taskbar icon ([rememberWindowGlyphIcon]). */
    icon: Painter?,
    weatherDao: DesktopWeatherDao,
    config: DesktopConfig,
    showRequestId: Int = 0,
    initialDate: LocalDate = LocalDate.now(),
    onClose: () -> Unit,
    /** [DataWindowSaves.forForecastComparison]: the window's bounds and sort, and the source pill's switch. */
    saves: DataWindowSaves = DataWindowSaves.NONE,
    /** Bumped when stored data changes (a refresh landed); the window reloads on it. */
    dataUpdateCount: Int = 0,
    isRefreshing: Boolean = false,
    /** Refetch the viewed source only; run by the caller's application scope (see [ObservationRefreshButton]). */
    onRefreshSource: (WeatherSource) -> Unit = {},
    onOpenSettings: () -> Unit = {},
) {
    val state = rememberSanitizedWindowState(
        savedX = config.historyWindowX,
        savedY = config.historyWindowY,
        savedWidth = config.historyWindowWidth,
        savedHeight = config.historyWindowHeight,
        defaultWidth = 520.dp,
        defaultHeight = 720.dp,
        defaultAlignment = Alignment.Center,
    )

    // Persist size/position back to config so the window reopens where the user left it.
    LaunchedEffect(state.position, state.size) {
        val position = state.position
        val size = state.size
        if (position is WindowPosition.Absolute) {
            saves.window(
                config.copy(
                    historyWindowX = position.x.value,
                    historyWindowY = position.y.value,
                    historyWindowWidth = size.width.value,
                    historyWindowHeight = size.height.value,
                )
            )
        }
    }

    val latestConfig = rememberUpdatedState(config)
    val latestSaves = rememberUpdatedState(saves)
    // ←/→ step the viewed day, registered by the content (which owns targetDate), as the popup does.
    var arrowKeyHandler by remember { mutableStateOf<((left: Boolean) -> Boolean)?>(null) }

    Window(
        onCloseRequest = onClose,
        state = state,
        title = "Forecast Comparison",
        icon = icon,
        onPreviewKeyEvent = { keyEvent ->
            handleSourceWindowKeyEvent(
                key = keyEvent.key,
                type = keyEvent.type,
                config = latestConfig.value,
                onClose = onClose,
                onUpdateConfig = latestSaves.value.sourceSwitch,
                sourceSwitchTrigger = SourceViewTrigger.COMPARISON,
                arrowKeyHandler = arrowKeyHandler,
            )
        },
    ) {
        BringToFrontOnShow(
            window = window,
            windowState = state,
            showRequestId = showRequestId,
        )
        ForecastComparisonContent(
            weatherDao = weatherDao,
            config = config,
            showRequestId = showRequestId,
            initialDate = initialDate,
            onClose = onClose,
            dataUpdateCount = dataUpdateCount,
            isRefreshing = isRefreshing,
            onRefreshSource = onRefreshSource,
            onOpenSettings = onOpenSettings,
            saves = saves,
            onRegisterArrowKeyHandler = { arrowKeyHandler = it },
        )
    }
}

/**
 * Everything inside the Forecast Comparison window, apart from the window itself, as
 * [SettingsWindow] is to `SettingsWindowHost`: tests render it in the test's own window, where
 * clicks land reliably (into a real [Window] they are dropped at random).
 */
@Composable
internal fun ForecastComparisonContent(
    weatherDao: DesktopWeatherDao,
    config: DesktopConfig,
    showRequestId: Int = 0,
    initialDate: LocalDate = LocalDate.now(),
    onClose: () -> Unit,
    dataUpdateCount: Int = 0,
    isRefreshing: Boolean = false,
    onRefreshSource: (WeatherSource) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    /**
     * [DataWindowSaves.forForecastComparison]: a header-tap sort goes to [DataWindowSaves.window]
     * ([DesktopConfig.sourceCompareSort]); the source pill to [DataWindowSaves.sourceSwitch], the one
     * save of this window that may change the main view's source.
     */
    saves: DataWindowSaves = DataWindowSaves.NONE,
    /** Receives the ←/→ handler: left = previous day (while [ForecastComparisonHeader.canGoBack]), right = next day. */
    onRegisterArrowKeyHandler: (((left: Boolean) -> Boolean)?) -> Unit = {},
    /** Dispatcher for SQLite comparison loads (overridable in tests so teardown can drain in-flight reads). */
    ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
) {
    val visibleSources = remember(config.effectiveSources) {
        config.effectiveSources.map { WeatherSource.fromId(it) }.ifEmpty { listOf(WeatherSource.NWS) }
    }
    // Keyed on showRequestId: each fresh open re-seeds the viewed date (e.g. the hourly
    // graph's center day), while prev/next navigation within one showing is untouched.
    var targetDate by remember(showRequestId) { mutableStateOf(initialDate) }
    // ←/→ do what ‹ › do; ← past the history limit is not consumed, as the disabled ‹ does nothing.
    SideEffect {
        onRegisterArrowKeyHandler { left ->
            val next = ForecastComparisonHeader.arrowKeyDay(targetDate, left)
            if (next != null) {
                Log.v("ForecastComparison", "arrow ${if (left) "left" else "right"}: $targetDate -> $next")
                targetDate = next
            }
            next != null
        }
    }
    // No copy of the source: this window shows the main view's, so a switch in either place shows
    // in both (a stored copy went stale while the window stayed composed, 2026-11-19).
    // plans/261119-sync-data-screen-sources-with-main.md
    val source = WeatherSource.fromId(config.displaySource).takeIf { it in visibleSources }
        ?: visibleSources.first()
    var graphMode by remember { mutableStateOf(GraphMode.EVOLUTION) }
    var sourceCompareSort by remember { mutableStateOf(DaySourceComparison.Sort.decode(config.sourceCompareSort)) }
    var upcomingRainfallPeriod by remember { mutableStateOf(UpcomingRainfall.Period.decode(config.upcomingRainfallPeriod)) }
    var loading by remember { mutableStateOf(true) }
    var data by remember { mutableStateOf<ComparisonData?>(null) }

    // The view the current [data] belongs to. A reload for the SAME view (a dataUpdateCount bump,
    // e.g. the popup's source toggle landing its refresh) keeps the content on screen and swaps the
    // result in place; "Loading…" is only for a different date, source, or location.
    var loadedView by remember { mutableStateOf<ForecastComparisonReload.View?>(null) }

    // Today's high line is decided on load (2pm line, 5pm trim): reload when the next boundary passes.
    var todayBoundaryReloads by remember { mutableStateOf(0) }
    LaunchedEffect(targetDate, todayBoundaryReloads) {
        val boundary = ForecastComparisonViewLogic.nextTodayHighBoundary(targetDate, LocalDateTime.now()) ?: return@LaunchedEffect
        delay(Duration.between(LocalDateTime.now(), boundary).toMillis().coerceAtLeast(0L) + 1_000L)
        ForecastComparisonViewLogic.logTodayBoundaryReload(boundary)
        todayBoundaryReloads++
    }

    // The source list the current [data] was loaded with. Adding or removing a source in Settings
    // changes only config (a removal writes nothing, so dataUpdateCount never bumps for it): reload on
    // the list itself, in place, so "All sources" and the accuracy summary follow Settings at once.
    var loadedSources by remember { mutableStateOf<List<WeatherSource>?>(null) }

    LaunchedEffect(targetDate, source, visibleSources, config.lat, config.lon, dataUpdateCount, todayBoundaryReloads, config.settings.headerRainLookaheadHours, config.settings.cloudCoverHour) {
        val view = ForecastComparisonReload.View(targetDate, source, config.lat, config.lon)
        if (ForecastComparisonReload.showsLoading(loadedView, view)) loading = true
        loadedSources?.let { loaded ->
            if (ForecastComparisonViewLogic.sourcesChangedSinceLoad(loaded, visibleSources)) {
                ForecastComparisonViewLogic.logSourcesChangedReload(loaded, visibleSources)
            }
        }
        data = withContext(ioDispatcher) {
            loadComparison(weatherDao, config, targetDate, source, visibleSources)
        }
        loadedView = view
        loadedSources = visibleSources
        loading = false
    }

    val scrollState = rememberScrollState()
    val coroutineScope = rememberCoroutineScope()

    MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
        Surface(color = ObsStyle.background, contentColor = Color.White) {
            Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(scrollState)) {
            Header(
                targetDate = targetDate,
                source = source,
                canGoBack = ForecastComparisonHeader.canGoBack(targetDate),
                onBack = onClose,
                onPrev = { targetDate = targetDate.minusDays(1) },
                onNext = { targetDate = targetDate.plusDays(1) },
                onCycleSource = { forward ->
                    cycleDisplaySource(config, forward, SourceViewTrigger.COMPARISON, saves.sourceSwitch)
                },
                isRefreshing = isRefreshing,
                onRefresh = { onRefreshSource(source) },
                onOpenSettings = onOpenSettings,
            )
            Spacer(Modifier.height(8.dp))

            val d = data
            when {
                loading -> Text("Loading…", color = ObsStyle.textSecondary)
                d == null -> Text("No data.", color = ObsStyle.textSecondary)
                else -> Content(
                    d, graphMode, source, config.settings.useCelsius, config.settings.headerRainLookaheadHours, config.settings.cloudCoverHour, targetDate, sourceCompareSort,
                    upcomingRainfallPeriod = upcomingRainfallPeriod,
                    lat = config.lat,
                    lon = config.lon,
                    enabledSourceIds = config.settings.visibleSources,
                    onToggleMode = {
                        graphMode = if (graphMode == GraphMode.EVOLUTION) GraphMode.ERROR else GraphMode.EVOLUTION
                    },
                    onSortTap = { column ->
                        val next = sourceCompareSort.tapped(column)
                        sourceCompareSort = next
                        DaySourceComparison.logSortTap(targetDate, next, DaySourceComparison.sort(d.sourceComparison, next))
                        saves.window(config.copy(sourceCompareSort = next.encode(), upcomingRainfallPeriod = upcomingRainfallPeriod.encode()))
                    },
                    onApplyOrder = { sorted ->
                        val previousIds = config.settings.visibleSources
                        val updatedIds = DaySourceComparison.reorderedEnabledIds(previousIds, sorted)
                        if (updatedIds != previousIds) {
                            saves.sourceOrder(config.copy(settings = config.settings.copy(visibleSources = updatedIds)))
                            val reindexed = d.sourceComparison.map { row ->
                                row.copy(sourceOrder = updatedIds.indexOf(row.source.id).takeIf { it >= 0 } ?: row.sourceOrder)
                            }
                            data = d.copy(sourceComparison = reindexed)
                        }
                    },
                    onRowTap = { row ->
                        // The pill's switch, straight to the tapped row's source.
                        DaySourceComparison.rowTapTarget(row, source.id, config.effectiveSources)?.let { target ->
                            DesktopSourceSwitch.switchTo(config, target.id, SourceViewTrigger.COMPARISON, saves.sourceSwitch)
                        }
                    },
                    onUpcomingPeriodChange = { next ->
                        upcomingRainfallPeriod = next
                        UpcomingRainfall.logPeriodChange(next)
                        saves.window(config.copy(sourceCompareSort = sourceCompareSort.encode(), upcomingRainfallPeriod = next.encode()))
                    },
                    onUpcomingDayTap = { clickedDate ->
                        targetDate = clickedDate
                        coroutineScope.launch { scrollState.animateScrollTo(0) }
                    },
                )
            }
            }
            RefreshNoticePill(RefreshNoticeSurface.COMPARISON, Modifier.align(Alignment.BottomCenter))
        }
    }
    }
}

/**
 * `[←] [‹] date [›] … [source] [⟳] [⚙]` — the Android header's order (`activity_forecast_comparison.xml`),
 * with its rules from [ForecastComparisonHeader]; styled like the Current Observations window. ← closes the
 * window, as Android's back finishes the screen.
 */
@Composable
private fun Header(
    targetDate: LocalDate,
    source: WeatherSource,
    canGoBack: Boolean,
    onBack: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onCycleSource: (forward: Boolean) -> Unit,
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            IconButton(onClick = onPrev, enabled = canGoBack, modifier = Modifier.testTag("prev_day_button")) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Previous day")
            }
            Text(ForecastComparisonHeader.dateLabel(targetDate), fontSize = 18.sp, fontWeight = FontWeight.Bold)
            IconButton(onClick = onNext) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Next day")
            }
            Spacer(Modifier.weight(1f))
            SourceCycleButton(
                source.shortDisplayName,
                onClick = { onCycleSource(true) },
                onSecondaryClick = { onCycleSource(false) },
            )
            ObservationRefreshButton(isRefreshing = isRefreshing, onRefreshData = onRefresh)
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Default.Settings, contentDescription = "Settings")
            }
        }
        Text(
            "Forecast Comparison",
            fontSize = 20.sp,
            color = ObsStyle.textSecondary,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

@Composable
private fun Content(
    d: ComparisonData,
    graphMode: GraphMode,
    source: WeatherSource,
    useCelsius: Boolean,
    rainLookaheadHours: Int,
    cloudCoverHour: Int,
    targetDate: LocalDate,
    sourceCompareSort: DaySourceComparison.Sort,
    upcomingRainfallPeriod: UpcomingRainfall.Period = UpcomingRainfall.Period.DEFAULT,
    lat: Double? = null,
    lon: Double? = null,
    enabledSourceIds: List<String>,
    onToggleMode: () -> Unit,
    onSortTap: (DaySourceComparison.SortColumn) -> Unit,
    onApplyOrder: (List<DaySourceComparison.Row>) -> Unit,
    onRowTap: (DaySourceComparison.Row) -> Unit = {},
    onUpcomingPeriodChange: (UpcomingRainfall.Period) -> Unit = {},
    onUpcomingDayTap: (LocalDate) -> Unit = {},
) {
    val textMeasurer = rememberTextMeasurer()
    val buttonMode = ForecastComparisonViewLogic.graphModeButton(
        date = targetDate,
        hasApiActuals = d.apiHigh != null && d.apiLow != null,
        graphMode = graphMode,
    )
    val isError = ForecastComparisonViewLogic.effectiveGraphMode(buttonMode) == GraphMode.ERROR
    val hasPoints = d.points.isNotEmpty()
    val hasTempPoints = d.points.any { it.highTemp != null || it.lowTemp != null }
    val rainSeries = ForecastEvolutionGeometry.rainSeries(d.points)
    val showRainCard = hasPoints &&
        !(isError && !d.display.errorGraphAvailable) &&
        ForecastComparisonViewLogic.shouldShowRainEvolution(isError, rainSeries.hasAny)
    val rainPlacement = UpcomingRainfallPlacement.decide(d.upcomingRainfall, LocalDate.now())

    @Composable
    fun RainCardsAt(slot: UpcomingRainfallPlacement.Slot, spacerBefore: Boolean = false, spacerAfter: Boolean = true) {
        if (rainPlacement.slot != slot) return
        val hasUpcoming = !d.upcomingRainfall.isEmpty
        if (!hasUpcoming && !showRainCard) return
        if (spacerBefore) Spacer(Modifier.height(12.dp))
        @Composable
        fun Upcoming() {
            if (hasUpcoming) {
                UpcomingRainfallCard(
                    summary = d.upcomingRainfall,
                    period = upcomingRainfallPeriod,
                    onPeriodChange = onUpcomingPeriodChange,
                    selectedDate = targetDate,
                    onDayClick = onUpcomingDayTap,
                )
            }
        }
        @Composable
        fun RainEvo() {
            if (showRainCard) {
                RainEvolutionGraphCard(rainSeries = rainSeries, targetDate = targetDate, textMeasurer = textMeasurer)
            }
        }
        if (rainPlacement.rainEvolutionBelowUpcoming) {
            Upcoming()
            if (hasUpcoming && showRainCard) Spacer(Modifier.height(12.dp))
            RainEvo()
        } else {
            RainEvo()
            if (hasUpcoming && showRainCard) Spacer(Modifier.height(12.dp))
            Upcoming()
        }
        if (spacerAfter) Spacer(Modifier.height(12.dp))
    }

    if (d.sourceComparison.isNotEmpty()) {
        val sortedRows = DaySourceComparison.sort(d.sourceComparison, sourceCompareSort)
        DaySourceComparisonTable(
            targetDate,
            d.sourceComparison,
            source,
            useCelsius,
            System.currentTimeMillis(),
            sourceCompareSort,
            onSortTap,
            canApplyOrder = DaySourceComparison.canApplyOrder(enabledSourceIds, sortedRows),
            onApplyOrder = onApplyOrder,
            onRowTap = onRowTap,
            rainLookaheadHours = rainLookaheadHours,
            cloudCoverHour = cloudCoverHour,
        )
        Spacer(Modifier.height(12.dp))
    }

    RainCardsAt(UpcomingRainfallPlacement.Slot.BELOW_ALL_SOURCES)

    TodayCutoffWarningBanner(targetDate = targetDate, lat = lat, lon = lon)

    // Legend + past-day Evolution/Error toggle right above the graphs they control (mirrors Android's summary_card).
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            Legend(source, d.display)
        }
        if (buttonMode != ButtonMode.TEMPERATURE) {
            Button(
                onClick = onToggleMode,
                shape = RoundedCornerShape(DataScreenStyle.CARD_RADIUS_DP.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = ObsStyle.sourceButtonFill,
                    contentColor = ObsStyle.accent,
                ),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.heightIn(min = 30.dp).testTag("graph_mode_button"),
            ) {
                Text(
                    if (buttonMode == ButtonMode.EVOLUTION) "Mode: Evolution" else "Mode: Error",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
    Spacer(Modifier.height(8.dp))

    if (!hasPoints) {
        Text("No forecast snapshots for ${source.displayName} on this day.", color = ObsStyle.textSecondary, fontSize = 13.sp)
        Spacer(Modifier.height(12.dp))
    } else if (isError && !d.display.errorGraphAvailable) {
        Text("Error view needs actuals — pick a past day.", color = ObsStyle.textSecondary, fontSize = 13.sp)
        Spacer(Modifier.height(12.dp))
    } else if (hasTempPoints) {
        Box(Modifier.testTag("high_evolution_card")) {
            GraphCard(if (isError) "High forecast error" else "High forecast evolution") {
                EvolutionGraph(d.points, d.apiHigh, d.appHigh, isHigh = true, isError = isError, textMeasurer = textMeasurer, useCelsius = useCelsius)
            }
        }
        Spacer(Modifier.height(12.dp))
        Box(Modifier.testTag("low_evolution_card")) {
            GraphCard(if (isError) "Low forecast error" else "Low forecast evolution") {
                EvolutionGraph(d.points, d.apiLow, d.appLow, isHigh = false, isError = isError, textMeasurer = textMeasurer, useCelsius = useCelsius)
            }
        }
        Spacer(Modifier.height(12.dp))
    }

    RainCardsAt(UpcomingRainfallPlacement.Slot.BELOW_TEMP_EVOLUTION)

    if (d.display.showFooterCard) {
        DataCard(Modifier.fillMaxWidth().testTag("actuals_footer_card")) {
            Column(Modifier.padding(12.dp)) {
                d.display.apiFooter?.let { api ->
                    Text("${source.displayName} actual: ${fmt(api.high, useCelsius)} / ${fmt(api.low, useCelsius)}",
                        color = parseHexColor(ForecastEvolutionStyle.API_ACTUAL_COLOR), fontSize = 13.sp)
                }
                d.display.locationFooter?.let { location ->
                    Text("Location actual: ${fmt(location.high, useCelsius)} / ${fmt(location.low, useCelsius)}",
                        color = parseHexColor(ForecastEvolutionStyle.APP_ACTUAL_COLOR), fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }

    // Freshness line.
    val freshness = buildString {
        append("${d.snapshotCount} snapshot${if (d.snapshotCount == 1) "" else "s"}")
        d.newestFetchAgeMs?.let { append(" · newest ${formatAge(it)} ago") }
    }
    Text(freshness, color = ObsStyle.textSecondary, fontSize = 11.sp, modifier = Modifier.testTag("snapshot_freshness_text"))
    Spacer(Modifier.height(12.dp))

    RainCardsAt(UpcomingRainfallPlacement.Slot.ABOVE_ACCURACY)

    Text("Accuracy (last 30 days)", fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.testTag("accuracy_section_title"))
    Spacer(Modifier.height(4.dp))
    Text("Temperature", fontWeight = FontWeight.Bold, fontSize = 15.sp)
    Spacer(Modifier.height(4.dp))
    TemperatureAccuracyTableView(
        rows = d.temperatureAccuracyRows,
        viewedSource = source,
        useCelsius = useCelsius,
        lat = lat,
        lon = lon,
    )
    d.rainReport?.let { rain ->
        Spacer(Modifier.height(10.dp))
        Text("Rain amount", fontWeight = FontWeight.Bold, fontSize = 15.sp)
        Spacer(Modifier.height(4.dp))
        RainAccuracyTableView(
            report = rain,
            viewedDate = targetDate,
            today = LocalDate.now(),
            viewedSource = source,
        )
    }

    RainCardsAt(UpcomingRainfallPlacement.Slot.AT_BOTTOM, spacerBefore = true, spacerAfter = false)
}

@Composable
private fun GraphCard(title: String, content: @Composable () -> Unit) {
    // The data-screen card (DataScreenStyle), the same fill Android's graph cards use.
    DataCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(8.dp)) {
            Text(title, fontSize = 12.sp, color = ObsStyle.textSecondary)
            Spacer(Modifier.height(4.dp))
            content()
        }
    }
}

@Composable
private fun RainEvolutionGraphCard(
    rainSeries: ForecastEvolutionGeometry.RainSeries,
    targetDate: LocalDate,
    textMeasurer: TextMeasurer,
) {
    val dayColor = parseHexColor(ForecastEvolutionStyle.RAIN_DAY_COLOR)
    val nightColor = parseHexColor(ForecastEvolutionStyle.RAIN_NIGHT_COLOR)
    DataCard(Modifier.fillMaxWidth().testTag("rain_evolution_card")) {
        Column(Modifier.padding(8.dp)) {
            Text(
                "Rain chance evolution (${ForecastEvolutionGeometry.RAIN_EVOLUTION_WINDOW_DAYS}d)",
                fontSize = 12.sp,
                color = ObsStyle.textSecondary,
            )
            Spacer(Modifier.height(2.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (rainSeries.day.isNotEmpty()) {
                    LegendLine(dayColor, ForecastEvolutionGeometry.rainDayLegendLabel(targetDate), dashed = false)
                }
                if (rainSeries.night.isNotEmpty()) {
                    LegendLine(nightColor, ForecastEvolutionGeometry.rainNightLegendLabel(targetDate), dashed = true)
                }
            }
            Spacer(Modifier.height(4.dp))
            Canvas(Modifier.fillMaxWidth().height(200.dp).testTag("rain_evolution_graph")) {
                drawRainEvolution(rainSeries, textMeasurer)
            }
        }
    }
}

@Composable
private fun LegendLine(color: Color, label: String, dashed: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.width(14.dp).height(6.dp)) {
            val y = size.height / 2f
            drawLine(
                color = color,
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = 2.5.dp.toPx(),
                pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 2.dp.toPx()), 0f) else null,
            )
        }
        Spacer(Modifier.width(4.dp))
        Text(label, fontSize = 11.sp, color = color)
    }
}

@Composable
internal fun TodayCutoffWarningBanner(
    targetDate: LocalDate,
    today: LocalDate = LocalDate.now(),
    use24HourClock: Boolean = com.weatherwidget.shared.util.DailyRainLabels.localeUses24HourClock(),
    lat: Double? = null,
    lon: Double? = null,
) {
    if (!ForecastComparisonViewLogic.shouldShowTodayCutoffWarning(targetDate, today)) return
    val (highCutoffLabel, lowCutoffLabel) = com.weatherwidget.shared.stats.TemperatureAccuracyTable.cutoffTimeLabels(
        use24HourClock = use24HourClock,
        date = targetDate,
        lat = lat,
        lon = lon,
    )
    DataCard(Modifier.fillMaxWidth()) {
        Text(
            "Forecast temperatures may not match the Today bar because updates near the typical extreme hours (after $highCutoffLabel high / $lowCutoffLabel low) are ignored.",
            color = parseHexColor(DataScreenStyle.WARNING_TEXT),
            fontSize = 12.sp,
            modifier = Modifier.padding(10.dp).testTag("today_cutoff_warning"),
        )
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun Legend(source: WeatherSource, display: ForecastComparisonViewLogic.ActualsDisplay) {
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        // One forecast color for every API; the dot is labeled with the selected source.
        LegendDot(
            parseHexColor(ForecastEvolutionStyle.FORECAST_COLOR),
            source.shortDisplayName,
            fontSizeSp = ForecastEvolutionStyle.SOURCE_LEGEND_TEXT_SIZE_SP,
        )
        if (display.showApiActualLegend) {
            LegendDot(parseHexColor(ForecastEvolutionStyle.API_ACTUAL_COLOR), "API actual")
        }
        if (display.showLocationActualLegend) {
            LegendDot(parseHexColor(ForecastEvolutionStyle.APP_ACTUAL_COLOR), "Location actual")
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String, fontSizeSp: Float = 11f) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(10.dp)) { drawCircle(color) }
        Spacer(Modifier.width(4.dp))
        Text(label, fontSize = fontSizeSp.sp, color = ObsStyle.textSecondary, modifier = Modifier.testTag("legend_source_$label"))
    }
}

@Composable
private fun EvolutionGraph(
    points: List<EvolutionPoint>,
    actual: Float?,
    appActual: Float?,
    isHigh: Boolean,
    isError: Boolean,
    textMeasurer: TextMeasurer,
    useCelsius: Boolean,
) {
    Canvas(Modifier.fillMaxWidth().height(200.dp)) {
        if (isError) drawError(points, actual, appActual, isHigh, textMeasurer, useCelsius)
        else drawEvolution(points, actual, appActual, isHigh, textMeasurer, useCelsius)
    }
}

// ---------------------------------------------------------------------------------------------
// Drawing (Compose DrawScope mirror of ForecastEvolutionRenderer)
// ---------------------------------------------------------------------------------------------

private class Layout(val left: Float, val right: Float, val top: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
}

private fun DrawScope.layout(): Layout = Layout(
    left = ForecastEvolutionStyle.PADDING_LEFT_DP.dp.toPx(),
    right = size.width - ForecastEvolutionStyle.PADDING_RIGHT_DP.dp.toPx(),
    top = ForecastEvolutionStyle.PADDING_TOP_DP.dp.toPx(),
    bottom = size.height - ForecastEvolutionStyle.PADDING_BOTTOM_DP.dp.toPx(),
)

private fun DrawScope.drawEvolution(
    points: List<EvolutionPoint>,
    actual: Float?,
    appActual: Float?,
    isHigh: Boolean,
    tm: TextMeasurer,
    useCelsius: Boolean,
) {
    val tempFor = { p: EvolutionPoint -> if (isHigh) p.highTemp else p.lowTemp }
    // One forecast series in one color (the view shows a single API at a time).
    val series = ForecastEvolutionGeometry.bucketize(points, tempFor)
    if (series.isEmpty()) return
    val allTemps = ForecastEvolutionGeometry.collectTemps(series, tempFor, actual, appActual)
    if (allTemps.isEmpty()) return

    val axis = NiceAxisScale.compute(allTemps.minOrNull() ?: 0f, allTemps.maxOrNull() ?: 100f)
    val l = layout()
    val timeAxis = TimeAxis(series.map { it.fetchedAt }, ForecastEvolutionGeometry.tickDivisionsForWidth(l.width, spacingPx = 46f, maxDivisions = 20))

    drawGridAndAxes(l, axis, timeAxis, tm, isError = false, useCelsius = useCelsius)
    drawSeriesCurve(series.mapNotNull { p -> tempFor(p)?.let { it to p.fetchedAt } }, axis, timeAxis, l, parseHexColor(ForecastEvolutionStyle.FORECAST_COLOR))
    drawActualLine(l, axis, actual, parseHexColor(ForecastEvolutionStyle.API_ACTUAL_COLOR), dashed = true,
        "API actual: ${actual?.let { fmt(it, useCelsius) } ?: ""}", tm)
    drawActualLine(l, axis, appActual, parseHexColor(ForecastEvolutionStyle.APP_ACTUAL_COLOR), dashed = false,
        "Location actual: ${appActual?.let { fmt(it, useCelsius) } ?: ""}", tm)
}

private fun DrawScope.drawError(
    points: List<EvolutionPoint>,
    actual: Float?,
    appActual: Float?,
    isHigh: Boolean,
    tm: TextMeasurer,
    useCelsius: Boolean,
) {
    val baseline = appActual ?: actual ?: return
    val tempFor = { p: EvolutionPoint -> if (isHigh) p.highTemp else p.lowTemp }
    val series = ForecastEvolutionGeometry.bucketize(points, tempFor)
    if (series.isEmpty()) return
    val errors = ForecastEvolutionGeometry.errorSamples(series, tempFor, baseline)
    if (errors.isEmpty()) return

    val yBound = maxOf(3f, ceil(errors.maxOf { abs(it.error) }) + 1f)
    val axis = NiceAxisScale.computeSymmetric(yBound, minRange = 6f)
    val l = layout()
    val timeAxis = TimeAxis(errors.map { it.fetchedAt }, ForecastEvolutionGeometry.tickDivisionsForWidth(l.width, spacingPx = 46f, maxDivisions = 20))

    drawGridAndAxes(l, axis, timeAxis, tm, isError = true, useCelsius = useCelsius)

    val zeroY = axis.valueToY(0f, l.top, l.height)
    drawLine(parseHexColor(ForecastEvolutionStyle.APP_ACTUAL_COLOR), Offset(l.left, zeroY), Offset(l.right, zeroY),
        strokeWidth = ForecastEvolutionStyle.ZERO_LINE_STROKE_DP.dp.toPx(), pathEffect = dash())
    label(tm, "Location actual", l.right + gap(), zeroY, parseHexColor(ForecastEvolutionStyle.APP_ACTUAL_COLOR), leftAligned = true)

    if (actual != null && appActual != null) {
        val apiBias = actual - appActual
        if (abs(apiBias) > 0.01f) {
            val apiY = axis.valueToY(apiBias, l.top, l.height)
            drawLine(parseHexColor(ForecastEvolutionStyle.API_ACTUAL_COLOR), Offset(l.left, apiY), Offset(l.right, apiY),
                strokeWidth = ForecastEvolutionStyle.API_ACTUAL_STROKE_DP.dp.toPx(), pathEffect = dash())
            label(tm, "API actual", l.right + gap(), apiY, parseHexColor(ForecastEvolutionStyle.API_ACTUAL_COLOR), leftAligned = true)
        }
    }

    // Single error series in one color, whatever the API.
    drawErrorCurve(errors, axis, timeAxis, l, parseHexColor(ForecastEvolutionStyle.FORECAST_COLOR))
}

private fun DrawScope.drawRainEvolution(
    rainSeries: ForecastEvolutionGeometry.RainSeries,
    tm: TextMeasurer,
) {
    if (!rainSeries.hasAny) return
    val axis = ForecastEvolutionGeometry.RAIN_CHANCE_AXIS
    val l = layout()
    val timeAxis = TimeAxis(
        rainSeries.allTimestamps,
        ForecastEvolutionGeometry.tickDivisionsForWidth(l.width, spacingPx = 46f, maxDivisions = 20),
    )

    drawGridAndAxes(l, axis, timeAxis, tm) { ForecastEvolutionGeometry.formatPercentLabel(it) }

    val dayColor = parseHexColor(ForecastEvolutionStyle.RAIN_DAY_COLOR)
    val nightColor = parseHexColor(ForecastEvolutionStyle.RAIN_NIGHT_COLOR)
    // Draw Night beneath Day so Day stays primary where both sit on the same value (e.g. 0%).
    drawSeriesCurve(
        rainSeries.night.mapNotNull { p -> p.nightRainChance?.let { it.toFloat() to p.fetchedAt } },
        axis, timeAxis, l, nightColor, dashed = true,
    )
    drawSeriesCurve(
        rainSeries.day.mapNotNull { p -> p.dayRainChance?.let { it.toFloat() to p.fetchedAt } },
        axis, timeAxis, l, dayColor, dashed = false,
    )

    if (timeAxis.isSingleTime) {
        val singleDay = rainSeries.day.singleOrNull()?.dayRainChance
        val singleNight = rainSeries.night.singleOrNull()?.nightRainChance
        val centerX = timeAxis.xForTime(timeAxis.minTime, l.left, l.width)
        singleDay?.let { pct ->
            val y = axis.valueToY(pct.toFloat(), l.top, l.height)
            val labelY = if (pct >= 88) y + 14.dp.toPx() else y - 10.dp.toPx()
            labelCentered(tm, ForecastEvolutionGeometry.formatPercentLabel(pct.toFloat()), centerX, labelY, dayColor)
        }
        singleNight?.let { pct ->
            if (singleDay == null || abs(pct - singleDay) >= 12) {
                val y = axis.valueToY(pct.toFloat(), l.top, l.height)
                val labelY = if (pct >= 88) y + 14.dp.toPx() else y - 10.dp.toPx()
                labelCentered(tm, ForecastEvolutionGeometry.formatPercentLabel(pct.toFloat()), centerX, labelY, nightColor)
            }
        }
    }
}

private fun DrawScope.drawGridAndAxes(l: Layout, axis: AxisScale, timeAxis: TimeAxis, tm: TextMeasurer, isError: Boolean, useCelsius: Boolean) =
    drawGridAndAxes(l, axis, timeAxis, tm) { tick ->
        if (isError) ForecastEvolutionGeometry.formatErrorLabel(tick, useCelsius)
        else ForecastEvolutionGeometry.formatAxisLabel(tick, useCelsius)
    }

private fun DrawScope.drawGridAndAxes(
    l: Layout,
    axis: AxisScale,
    timeAxis: TimeAxis,
    tm: TextMeasurer,
    yLabelFormatter: (Float) -> String,
) {
    val grid = parseHexColor(ForecastEvolutionStyle.GRID_COLOR)
    val labelColor = parseHexColor(ForecastEvolutionStyle.LABEL_COLOR)
    for (tick in axis.ticks) {
        val y = axis.valueToY(tick, l.top, l.height)
        drawLine(grid, Offset(l.left, y), Offset(l.right, y), strokeWidth = ForecastEvolutionStyle.GRID_STROKE_DP.dp.toPx())
        label(tm, yLabelFormatter(tick), l.left - gap(), y, labelColor, leftAligned = false)
    }
    val labelBaseline = l.bottom + (ForecastEvolutionStyle.LABEL_GAP_DP + 8f).dp.toPx()
    for (tick in timeAxis.ticks) {
        val x = timeAxis.xForTime(tick, l.left, l.width)
        drawLine(grid, Offset(x, l.top), Offset(x, l.bottom), strokeWidth = ForecastEvolutionStyle.GRID_STROKE_DP.dp.toPx())
        labelSlanted(tm, timeAxis.formatLabel(tick), x, labelBaseline, labelColor)
    }
}

private fun DrawScope.drawSeriesCurve(
    points: List<Pair<Float, Long>>,
    axis: AxisScale,
    timeAxis: TimeAxis,
    l: Layout,
    color: Color,
    dashed: Boolean = false,
) {
    if (points.isEmpty()) return
    val sorted = points.sortedBy { it.second }
    val coords = sorted.map { (value, t) -> Offset(timeAxis.xForTime(t, l.left, l.width), axis.valueToY(value, l.top, l.height)) }
    drawSmoothPath(coords, color, ForecastEvolutionStyle.CURVE_STROKE_DP.dp.toPx(), if (dashed) dash() else null)
    val r = ForecastEvolutionStyle.DATA_POINT_RADIUS_DP.dp.toPx()
    coords.forEach { drawCircle(color, radius = r, center = it) }
}

private fun DrawScope.drawErrorCurve(series: List<ErrorSample>, axis: AxisScale, timeAxis: TimeAxis, l: Layout, color: Color) {
    if (series.isEmpty()) return
    val sorted = series.sortedBy { it.fetchedAt }
    val coords = sorted.map { Offset(timeAxis.xForTime(it.fetchedAt, l.left, l.width), axis.valueToY(it.error, l.top, l.height)) }
    drawSmoothPath(coords, color, ForecastEvolutionStyle.CURVE_STROKE_DP.dp.toPx())
    val r = ForecastEvolutionStyle.DATA_POINT_RADIUS_DP.dp.toPx()
    coords.forEach { drawCircle(color, radius = r, center = it) }
}

/** Quadratic-bezier smoothing matching the Android renderer (control point at the midpoint X). */
private fun DrawScope.drawSmoothPath(coords: List<Offset>, color: Color, stroke: Float, pathEffect: PathEffect? = null) {
    if (coords.isEmpty()) return
    val path = Path()
    var last = coords.first()
    path.moveTo(last.x, last.y)
    for (i in 1 until coords.size) {
        val p = coords[i]
        val controlX = (last.x + p.x) / 2f
        path.quadraticTo(controlX, last.y, p.x, p.y)
        last = p
    }
    drawPath(path, color, style = Stroke(width = stroke, pathEffect = pathEffect))
}

private fun DrawScope.drawActualLine(l: Layout, axis: AxisScale, value: Float?, color: Color, dashed: Boolean, text: String, tm: TextMeasurer) {
    if (value == null) return
    val y = axis.valueToY(value, l.top, l.height)
    val stroke = if (dashed) ForecastEvolutionStyle.API_ACTUAL_STROKE_DP.dp.toPx() else ForecastEvolutionStyle.APP_ACTUAL_STROKE_DP.dp.toPx()
    drawLine(color, Offset(l.left, y), Offset(l.right, y), strokeWidth = stroke, pathEffect = if (dashed) dash() else null)
    label(tm, text, l.right + gap(), y, color, leftAligned = true)
}

private fun DrawScope.dash() = PathEffect.dashPathEffect(
    floatArrayOf(ForecastEvolutionStyle.DASH_ON_DP.dp.toPx(), ForecastEvolutionStyle.DASH_OFF_DP.dp.toPx()), 0f,
)

private fun DrawScope.gap() = ForecastEvolutionStyle.LABEL_GAP_DP.dp.toPx()

/** Draws a label vertically centered on [yCenter]; left- or right-anchored at [x]. */
private fun DrawScope.label(tm: TextMeasurer, text: String, x: Float, yCenter: Float, color: Color, leftAligned: Boolean) {
    if (text.isBlank()) return
    val layout = tm.measure(text, TextStyle(color = color, fontSize = 11.sp))
    val topLeftX = if (leftAligned) x else x - layout.size.width
    drawText(layout, topLeft = Offset(topLeftX, yCenter - layout.size.height / 2f))
}

/** Draws a bold label centered on ([xCenter], [yCenter]). */
private fun DrawScope.labelCentered(tm: TextMeasurer, text: String, xCenter: Float, yCenter: Float, color: Color) {
    if (text.isBlank()) return
    val layout = tm.measure(text, TextStyle(color = color, fontSize = 11.sp, fontWeight = FontWeight.Bold))
    drawText(layout, topLeft = Offset(xCenter - layout.size.width / 2f, yCenter - layout.size.height / 2f))
}

/** Draws a slanted x-axis time label, right-anchored at the tick [x] with its baseline at [baseline]. */
private fun DrawScope.labelSlanted(tm: TextMeasurer, text: String, x: Float, baseline: Float, color: Color) {
    if (text.isBlank()) return
    val layout = tm.measure(text, TextStyle(color = color, fontSize = 11.sp))
    rotate(ForecastEvolutionStyle.X_LABEL_SLANT_DEG, pivot = Offset(x, baseline)) {
        drawText(layout, topLeft = Offset(x - layout.size.width, baseline - layout.size.height))
    }
}

// ---------------------------------------------------------------------------------------------
// Data loading
// ---------------------------------------------------------------------------------------------

private suspend fun loadComparison(
    dao: DesktopWeatherDao,
    config: DesktopConfig,
    targetDate: LocalDate,
    source: WeatherSource,
    visibleSources: List<WeatherSource>,
): ComparisonData {
    val lat = config.lat
    val lon = config.lon
    val targetEpoch = targetDate.toEpochDay() * MS_IN_A_DAY
    val isPast = targetDate.isBefore(LocalDate.now())

    val rows = dao.getForecastEvolution(targetEpoch, lat, lon).filter { it.source == source.id }
    val zone = ZoneId.systemDefault()
    val needsTodayHourly = ForecastComparisonViewLogic.needsTodayHourly(targetDate)
    val historyRows =
        if (isPast || needsTodayHourly) dao.getExtremesInRange(targetEpoch, targetEpoch, lat, lon) else emptyList()
    val todayHourly = if (needsTodayHourly) {
        val start = targetDate.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = targetDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        // The proximity box spans every cached site; collapse to one so a stale GPS fragment's
        // hours never drive the settle look-ahead (Android: GraphDataLoader.unifyToNearestSite).
        // A row without coordinates cannot be placed, so it never competes for "nearest".
        val located = (
            dao.getHourlyForecasts(lat, lon, source.id, start, end) +
                dao.getHourlyForecasts(lat, lon, WeatherSource.GENERIC_GAP.id, start, end)
            ).filter { it.locationLat != null && it.locationLon != null }
        LocationMatch.selectNearestSite(located, lat, lon, { it.locationLat ?: lat }, { it.locationLon ?: lon })
    } else {
        emptyList()
    }
    // Past day: both extremes; today: each extreme once settled (shared with Android).
    val locationActuals = ForecastComparisonViewLogic.locationActuals(
        date = targetDate,
        now = LocalDateTime.now(zone),
        zone = zone,
        lat = lat,
        lon = lon,
        sourceId = source.id,
        rows = historyRows.map {
            ForecastComparisonViewLogic.LocationActualRow(
                it.source, it.locationLat, it.locationLon,
                it.computedHighTemp, it.computedLowTemp, it.computedHighAt, it.computedLowAt,
            )
        },
        todayHourly = todayHourly,
        epochMs = { it.dateTime },
        temperature = { it.temperature },
    )
    // Drop temperature points fetched after the solar 5-hour-prior cutoffs (sunset − 5 h
    // high / sunrise − 5 h low) — or after the extreme was reached if earlier (extending to
    // the earliest pre-extreme post-cutoff fetch when pre-cutoff data is missing or > 8 h
    // stale; today's high only trims on highReachedAt once settled at 5pm).
    val points = ForecastEvolutionCutoff.points(
        rows = rows.map {
            ForecastEvolutionCutoff.Row(
                dateOfPredictionMs = it.dateOfPrediction,
                fetchedAt = it.fetchedAt,
                highTemp = it.highTemp,
                lowTemp = it.lowTemp,
                sourceId = it.source,
                lastConfirmedAt = it.lastConfirmedAt,
                precipProbability = it.precipProbability,
                daytimePrecipProbability = it.daytimePrecipProbability,
                nighttimePrecipProbability = it.nighttimePrecipProbability,
                hourlyDayPrecipMax = it.hourlyDayPrecipMax,
                hourlyNightPrecipMax = it.hourlyNightPrecipMax,
                hourlyDayPrecipCombined = it.hourlyDayPrecipCombined,
                hourlyNightPrecipCombined = it.hourlyNightPrecipCombined,
            )
        },
        targetDate = targetDate,
        highReachedAt = locationActuals.highReachedAt,
        lowReachedAt = locationActuals.lowReachedAt,
        lat = lat,
        lon = lon,
    )
    // `points` is already filtered to the single selected source (line above) and drawn as one
    // forecast series in one color.

    // API actuals: past days only.
    var apiHigh: Float? = null
    var apiLow: Float? = null
    if (isPast) {
        // Same nearest-fragment-with-a-complete-pair rule Android uses. A bare `find` took whatever
        // row the DAO happened to return first, so two same-site fragments holding different
        // actuals resolved arbitrarily — and differently from Android for the same date.
        val apiRow = ApiActualPicker.pickNearestComplete(
            rows = historyRows,
            lat = lat,
            lon = lon,
            sourceId = source.id,
            source = { it.source },
            locationLat = { it.locationLat },
            locationLon = { it.locationLon },
            apiHigh = { it.apiHighTemp },
            apiLow = { it.apiLowTemp },
        )
        apiHigh = apiRow?.apiHighTemp
        apiLow = apiRow?.apiLowTemp
    }

    val newestFetch = points.maxByOrNull { it.fetchedAt }?.fetchedAt
    val newestAge = newestFetch?.let { System.currentTimeMillis() - it }

    val calc = DesktopAccuracyCalculator(dao, orderedVisibleSources = visibleSources)
    val statsBySource = visibleSources.associateWith { calc.calculateAccuracy(it.id, lat, lon, days = 30) }
    val temperatureAccuracyRows = visibleSources
        .filter { it != WeatherSource.GENERIC_GAP }
        .map { TemperatureAccuracyTable.Row(it, statsBySource[it]) }

    // Rain is graded separately so a failure there never blanks the temperature section.
    val rainReport = try {
        RainAccuracyRunner(DesktopRainAccuracyHost(dao)).run(visibleSources, lat, lon, days = 30, zone = zone)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e("ForecastComparisonWindow", "Error loading rain accuracy", e)
        null
    }

    val sourceComparison = DaySourceComparison.load(
        host = DesktopDaySourceComparisonHost(dao, visibleSources),
        date = targetDate,
        lat = lat,
        lon = lon,
        now = LocalDateTime.now(zone),
        zone = zone,
        rainLookaheadHours = config.settings.headerRainLookaheadHours,
        cloudCoverHour = config.settings.cloudCoverHour,
    )

    val upcomingRainfall = try {
        UpcomingRainfall.loadAll(
            host = DesktopUpcomingRainfallHost(dao, visibleSources),
            lat = lat,
            lon = lon,
            zone = zone,
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e("ForecastComparisonWindow", "Error loading upcoming rainfall", e)
        UpcomingRainfall.SummaryByPeriod.EMPTY
    }

    return ComparisonData(
        points = points,
        apiHigh = apiHigh, apiLow = apiLow,
        appHigh = locationActuals.high, appLow = locationActuals.low,
        display = ForecastComparisonViewLogic.actualsDisplay(isPast, apiHigh, apiLow, locationActuals),
        snapshotCount = points.size,
        newestFetchAgeMs = newestAge,
        temperatureAccuracyRows = temperatureAccuracyRows,
        rainReport = rainReport,
        sourceComparison = sourceComparison,
        upcomingRainfall = upcomingRainfall,
    )
}

// ---------------------------------------------------------------------------------------------
// Small helpers
// ---------------------------------------------------------------------------------------------

private fun fmt(v: Float, useCelsius: Boolean): String = ForecastEvolutionGeometry.formatTempLabel(v, useCelsius)

private fun formatAge(durationMs: Long): String =
    com.weatherwidget.shared.util.AgeFormatter.formatDuration(durationMs)
