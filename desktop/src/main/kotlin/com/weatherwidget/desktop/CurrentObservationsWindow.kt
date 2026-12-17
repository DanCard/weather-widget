package com.weatherwidget.desktop

import com.weatherwidget.data.model.StationType
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.PointerMatcher
import androidx.compose.foundation.onClick
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.weatherwidget.shared.graph.DataScreenStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.painter.Painter
import com.weatherwidget.data.local.desktop.DesktopLogEntity
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.toReading
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.desktop.theme.WeatherDarkColorScheme
import com.weatherwidget.desktop.theme.WeatherTypography
import com.weatherwidget.shared.actuals.ActualTemperatureSeriesBuilder
import com.weatherwidget.shared.actuals.BlendTable
import com.weatherwidget.shared.actuals.BlendTableFormatter
import com.weatherwidget.shared.observations.ActualsPickerLabels
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.observations.ObservationOrigin
import com.weatherwidget.shared.observations.ObservationsTabs
import com.weatherwidget.shared.observations.SpatialOutlierWeight
import com.weatherwidget.shared.observations.ObservationSourceMatcher
import com.weatherwidget.util.StationHistoryUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import com.weatherwidget.shared.observations.StationsList
import com.weatherwidget.shared.util.Log
import java.time.format.DateTimeFormatter

/** Shared palette for the Current Observations window (pure-black "OLED" look). */
/** Parses a `#RRGGBB` / `#AARRGGBB` string (the `:shared` style constants) into a Compose [Color]. */
internal fun parseHexColor(hex: String): Color {
    val clean = hex.removePrefix("#")
    val argb = when (clean.length) {
        6 -> 0xFF000000L or clean.toLong(16)
        8 -> clean.toLong(16)
        else -> 0xFFFFFFFFL
    }
    return Color(argb.toInt())
}

/** The data-screen palette ([DataScreenStyle], shared with Android) plus Observations-only colors. */
internal object ObsStyle {
    val background = parseHexColor(DataScreenStyle.BACKGROUND)
    val cardFill = parseHexColor(DataScreenStyle.CARD_FILL)
    val cardBorder = parseHexColor(DataScreenStyle.CARD_BORDER)
    val textSecondary = parseHexColor(DataScreenStyle.TEXT_SECONDARY)
    val accent = parseHexColor(DataScreenStyle.ACCENT)
    val sourceButtonFill = parseHexColor(DataScreenStyle.SOURCE_BUTTON_FILL)
    val typeOfficial = Color(0xFF2BFF88) // bright green — distinct from the blue accent
    val typePersonal = Color(0xFFB0B0B8)
    val divider = parseHexColor(DataScreenStyle.DIVIDER)
    val timeReported = Color(0xFFE8A24E) // amber — matches the mild band of the temp gradient
    val timeFetched = accent
    val error = Color(0xFFFF3366) // readings excluded from the blend: QC-rejected or stale
}

/**
 * Which fetch-related log tags the "Fetch Logs" tab shows. Filtering happens in SQL
 * (see [DesktopWeatherDao.getRecentLogsByTags]) so the row cap counts displayed rows, not the
 * verbose current-temp tags that dominate app_logs.
 */
private enum class LogFilter(val label: String, val tags: List<String>) {
    FETCHES("Fetches", listOf("OBS_REFRESH", "REFRESH", "REFRESH_FAIL")),
    OBSERVATIONS("Observations", listOf("OBS_REFRESH", "REFRESH_FAIL")),
    ALL(
        "All activity",
        listOf("OBS_REFRESH", "REFRESH", "REFRESH_FAIL", "LAUNCH_REFRESH_CHECK", "RESUME_DETECT"),
    ),
}

/** How often the open window re-evaluates reading ages (see [nowMs] use in [ObservationList]). */
private const val AGE_TICK_MS = 60_000L

/**
 * Runs the blend for the Blend tab.
 *
 * **Must mirror the graph's inputs exactly.** A table computed from different observations, forecasts,
 * location, source or personal-station weight than [TemperatureGraph] uses would show numbers the dot
 * never had — worse than no table at all, since the whole point is to explain the dot. The queries and
 * arguments below are deliberately the same ones [DesktopWeatherRepository] feeds the graph
 * (`getObservationsInRange` / `getHourlyWithHistory` over `MAX_BACK_HOURS`, and
 * `config.personalStationWeight()`).
 *
 * The emitted values are window-independent by construction (see `BlendWindowIndependenceTest`), so
 * this reproduces the same per-timestamp results the render path computes.
 */
private fun loadBlendTables(
    weatherDao: DesktopWeatherDao,
    config: DesktopConfig,
    source: WeatherSource,
): List<BlendTable> {
    val now = System.currentTimeMillis()
    val backMs = DesktopGraphUtils.MAX_BACK_HOURS * 3600 * 1000L
    val observations = weatherDao
        .getObservationsInRange(now - backMs, now + (2 * 3600 * 1000L), config.lat, config.lon)
        .map { it.toReading() }
    val hourly = weatherDao.getHourlyWithHistory(
        config.lat,
        config.lon,
        source.id,
        now - backMs,
        now + (168 * 3600 * 1000L),
    )

    val result = ActualTemperatureSeriesBuilder.blendObservationSeries(
        observations = observations,
        hourlyForecasts = hourly,
        displaySourceId = source.id,
        userLat = config.lat,
        userLon = config.lon,
        startMs = now - backMs,
        endMs = now + (2 * 3600 * 1000L),
        personalStationWeight = config.personalStationWeight(),
        captureBreakdowns = ObservationsTabs.BLEND_TABLE_POINTS,
    )
    return BlendTableFormatter.format(result.breakdowns, config.settings.useCelsius)
}

/**
 * The station rows the list shows for [source], newest reading per station, nearest first.
 *
 * Extracted from the composable so it is testable: the one-shot-snapshot bug this window had went
 * unnoticed partly because every transform lived inside `@Composable` code with no seam.
 *
 * **Order-dependent:** picking `first()` per station is only "newest" because
 * [DesktopWeatherDao.getRecentObservations] returns `ORDER BY timestamp DESC`. Sorting defensively
 * here keeps the result correct even if that contract changes.
 *
 * Takes [ObservationReading] rather than the DAO entity so the hourly graph's now-dot overlay
 * ([NowDotStationsPopup]) can run the *same* selection over the rows it already holds: the two
 * surfaces list the same stations by construction, not by keeping two filters in step.
 */
internal fun visibleStationRows(
    all: List<ObservationReading>,
    source: WeatherSource,
): List<ObservationReading> =
    com.weatherwidget.shared.graph.TemperatureOverlayLogic.visibleStationRows(all, source)

/**
 * The Observations tab's [StationsList] reads over the desktop DB: the raw proximity box at the active
 * location, the unscoped read, and a source's own main reading today. Android's is `RoomStationsListHost`;
 * both pass `StationsListHostContract`.
 */
internal class DesktopStationsListHost(
    private val weatherDao: DesktopWeatherDao,
    private val latitude: Double,
    private val longitude: Double,
) : StationsList.Host<ObservationReading> {
    override fun stationId(row: ObservationReading) = row.stationId
    override fun api(row: ObservationReading) = row.api
    override fun timestamp(row: ObservationReading) = row.timestamp
    override fun distanceKm(row: ObservationReading) = row.distanceKm
    override fun latitude(row: ObservationReading) = row.locationLat
    override fun longitude(row: ObservationReading) = row.locationLon
    override fun fetchedAt(row: ObservationReading) = row.fetchedAt

    override suspend fun near(sinceMs: Long, lat: Double, lon: Double) =
        weatherDao.getRecentObservationsNear(sinceMs, lat, lon).map { it.toReading() }

    override suspend fun anywhere(sinceMs: Long) = weatherDao.getRecentObservations(sinceMs).map { it.toReading() }

    /** Android's `getMainObservationsWithComputedNwsBlend` pick: today's `*_MAIN` row filed under [source]. */
    override suspend fun latestMainReading(source: WeatherSource): ObservationReading? {
        val todayStartMs = java.time.LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        return weatherDao.getObservationsInRange(todayStartMs, Long.MAX_VALUE, latitude, longitude)
            .filter { it.stationId.endsWith("_MAIN") && it.api == source.id }
            .maxByOrNull { it.timestamp }
            ?.toReading()
    }
}

private const val TAG = "CurrentObservationsWindow"

@Composable
internal fun CurrentObservationsWindow(
    /** This window's panel/taskbar icon ([rememberWindowGlyphIcon]). */
    icon: Painter?,
    weatherDao: DesktopWeatherDao,
    config: DesktopConfig,
    showRequestId: Int = 0,
    dataUpdateCount: Int = 0,
    isRefreshing: Boolean = false,
    onRefreshData: () -> Unit = {},
    onClose: () -> Unit,
    /** [DataWindowSaves.forStations]: the window's bounds, tab and actuals picker, and the source pill's switch. */
    saves: DataWindowSaves,
) {
    val state = rememberSanitizedWindowState(
        savedX = config.obsWindowX,
        savedY = config.obsWindowY,
        savedWidth = config.obsWindowWidth,
        savedHeight = config.obsWindowHeight,
        defaultWidth = 500.dp,
        defaultHeight = 700.dp,
        defaultAlignment = Alignment.Center,
    )

    // Sync window state back to config
    LaunchedEffect(state.position, state.size) {
        val position = state.position
        val size = state.size
        if (position is WindowPosition.Absolute) {
            saves.window(
                config.copy(
                    obsWindowX = position.x.value,
                    obsWindowY = position.y.value,
                    obsWindowWidth = size.width.value,
                    obsWindowHeight = size.height.value
                )
            )
        }
    }

    val latestConfig = rememberUpdatedState(config)
    val latestSaves = rememberUpdatedState(saves)

    Window(
        onCloseRequest = onClose,
        state = state,
        title = "Current Observations",
        icon = icon,
        onPreviewKeyEvent = { keyEvent ->
            handleSourceWindowKeyEvent(
                key = keyEvent.key,
                type = keyEvent.type,
                config = latestConfig.value,
                onClose = onClose,
                onUpdateConfig = latestSaves.value.sourceSwitch,
                sourceSwitchTrigger = com.weatherwidget.shared.sourceview.SourceViewTrigger.OBSERVATIONS,
            )
        },
    ) {
        BringToFrontOnShow(
            window = window,
            windowState = state,
            showRequestId = showRequestId,
        )
        CurrentObservationsContent(
            weatherDao = weatherDao,
            config = config,
            showRequestId = showRequestId,
            dataUpdateCount = dataUpdateCount,
            isRefreshing = isRefreshing,
            onRefreshData = onRefreshData,
            onClose = onClose,
            saves = saves,
        )
    }
}

/**
 * Everything inside the Current Observations window, apart from the window itself, as
 * [SettingsWindow] is to `SettingsWindowHost`: tests render it in the test's own window, where
 * clicks land reliably (into a real [Window] they are dropped at random).
 */
@Composable
internal fun CurrentObservationsContent(
    weatherDao: DesktopWeatherDao,
    config: DesktopConfig,
    showRequestId: Int = 0,
    dataUpdateCount: Int = 0,
    isRefreshing: Boolean = false,
    onRefreshData: () -> Unit = {},
    onClose: () -> Unit,
    /**
     * [DataWindowSaves.forStations]: tab and actuals-picker saves go to [DataWindowSaves.window]; the
     * source pill to [DataWindowSaves.sourceSwitch], the one save of this window that may change the
     * main view's source.
     */
    saves: DataWindowSaves,
) {
    // The main view's source, never a copy: a switch here or in the main window shows in both.
    // plans/261119-sync-data-screen-sources-with-main.md
    val currentSource = WeatherSource.valueOf(config.displaySource)
    var observations by remember { mutableStateOf<List<ObservationReading>>(emptyList()) }
    // StationsList's subtitle, as Android's: shown only when rows are stale or absent.
    var stationsSubtitle by remember { mutableStateOf<String?>(null) }
    var logs by remember { mutableStateOf<List<DesktopLogEntity>>(emptyList()) }
    var blendTables by remember { mutableStateOf<List<BlendTable>>(emptyList()) }
    var selectedTab by remember { mutableStateOf(config.obsSelectedTab) }
    val selectTab: (Int) -> Unit = { tab ->
        selectedTab = tab
        if (config.obsSelectedTab != tab) {
            saves.window(config.copy(obsSelectedTab = tab))
        }
    }
    var logFilter by remember { mutableStateOf(LogFilter.FETCHES) }
    val scope = rememberCoroutineScope()

    val loadData: ((List<ObservationReading>) -> Unit) -> Unit = { onLoaded ->
        scope.launch(Dispatchers.IO) {
            // :shared StationsList, as Android's Current Observations screen: scoped to the active
            // site, else the newest stored rows (with their age), else the source's main reading.
            val stationsHost = DesktopStationsListHost(weatherDao, config.lat, config.lon)
            val stations = StationsList.load(stationsHost, currentSource, config.lat to config.lon, System.currentTimeMillis())
            Log.d(TAG, StationsList.line(stationsHost, currentSource, stations))
            val obs = stations.rows
            val subtitle = StationsList.englishSubtitle(stations, StationsList.actualsDisplayName(currentSource))

            // Filter by tag in SQL so the cap counts fetch rows, not the verbose current-temp
            // tags (CurrentTempResolver etc.) that otherwise swamp app_logs.
            val recentLogs = weatherDao.getRecentLogsByTags(logFilter.tags, 100)

            // Only when the tab is actually showing: this re-runs the blend, which the two other
            // tabs have no use for.
            val tables = if (selectedTab == ObservationsTabs.BLEND) {
                loadBlendTables(weatherDao, config, currentSource)
            } else {
                emptyList()
            }

            withContext(Dispatchers.Main) {
                observations = obs
                stationsSubtitle = subtitle
                logs = recentLogs
                if (selectedTab == ObservationsTabs.BLEND) blendTables = tables
                onLoaded(obs)
            }
        }
    }

    // Reload on every "data changed" signal, not just on user input. dataUpdateCount is the
    // popup's consolidated counter — socket push, `.data-updated` watch, and the resume-aware
    // fallback tick all terminate in it (Main.kt) — so keying on it inherits all three paths.
    // showRequestId covers raising an ALREADY-OPEN window from the tray, which previously only
    // called toFront(); without it the user is shown the snapshot from whenever they first
    // opened the window. (A closed window drops out of composition, so reopening always reloads.)
    // selectedTab is a key so switching to Blend loads its table on first open, not on the next
    // data-changed signal.
    LaunchedEffect(currentSource, logFilter, dataUpdateCount, showRequestId, selectedTab) {
        loadData {}
    }

    // Reading ages must advance on their own: ObservationOrigin.of() is evaluated during
    // composition, so with a frozen clock a station that falls past BLEND_MAX_AGE_MS (3h) while
    // the window sits open keeps rendering as a live "(API)" contributor with a temperature —
    // even though the blend has already decayed its weight to zero. Ticking on the minute
    // boundary mirrors the popup's interpolation ticker and keeps the window idle-cheap.
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(AGE_TICK_MS - (System.currentTimeMillis() % AGE_TICK_MS))
            nowMs = System.currentTimeMillis()
        }
    }

    MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = ObsStyle.background,
            contentColor = Color.White
        ) {
            Box(Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth().padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Current Observations",
                        fontSize = 24.sp,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f).padding(start = 8.dp)
                    )

                    // Source Cycler
                    val visibleSources = config.effectiveSources.map { WeatherSource.valueOf(it) }
                    if (visibleSources.isNotEmpty()) {
                        // Switches the main view's source, counted as OBSERVATIONS (the runner records it).
                        val cycleSource = { forward: Boolean ->
                            cycleDisplaySource(
                                config,
                                forward,
                                com.weatherwidget.shared.sourceview.SourceViewTrigger.OBSERVATIONS,
                                saves.sourceSwitch,
                            )
                        }
                        SourceCycleButton(
                            currentSource.shortDisplayName,
                            onClick = { cycleSource(true) },
                            onSecondaryClick = { cycleSource(false) },
                        )
                    }

                    // Fetch Logs tag filter — a small icon that opens a menu of LogFilter sets.
                    if (selectedTab == ObservationsTabs.FETCH_LOGS) {
                        var filterMenuOpen by remember { mutableStateOf(false) }
                        Box {
                            IconButton(onClick = { filterMenuOpen = true }) {
                                Icon(Icons.Default.FilterList, contentDescription = "Filter logs")
                            }
                            DropdownMenu(
                                expanded = filterMenuOpen,
                                onDismissRequest = { filterMenuOpen = false }
                            ) {
                                LogFilter.entries.forEach { filter ->
                                    DropdownMenuItem(
                                        text = { Text(filter.label, fontSize = 18.sp) },
                                        leadingIcon = {
                                            if (filter == logFilter) {
                                                Icon(
                                                    Icons.Default.Check,
                                                    contentDescription = null,
                                                    tint = ObsStyle.accent
                                                )
                                            } else {
                                                Spacer(Modifier.width(24.dp))
                                            }
                                        },
                                        onClick = {
                                            logFilter = filter
                                            filterMenuOpen = false
                                        }
                                    )
                                }
                            }
                        }
                    }

                    ObservationRefreshButton(
                        isRefreshing = isRefreshing,
                        onRefreshData = onRefreshData,
                    )

                    IconButton(onClick = onClose) {
                        Icon(Icons.Default.Close, contentDescription = "Close")
                    }
                }

                // Content
                TabRow(
                    selectedTabIndex = selectedTab,
                    containerColor = ObsStyle.background,
                    contentColor = Color.White,
                    indicator = { tabPositions ->
                        TabRowDefaults.SecondaryIndicator(
                            Modifier.tabIndicatorOffset(tabPositions[selectedTab]),
                            color = ObsStyle.accent
                        )
                    }
                ) {
                    Tab(
                        selected = selectedTab == ObservationsTabs.BLEND,
                        onClick = { selectTab(ObservationsTabs.BLEND) },
                        selectedContentColor = ObsStyle.accent,
                        unselectedContentColor = ObsStyle.textSecondary
                    ) {
                        Text("Blend", fontSize = 18.sp, modifier = Modifier.padding(12.dp))
                    }
                    Tab(
                        selected = selectedTab == ObservationsTabs.OBSERVATIONS,
                        onClick = { selectTab(ObservationsTabs.OBSERVATIONS) },
                        selectedContentColor = ObsStyle.accent,
                        unselectedContentColor = ObsStyle.textSecondary
                    ) {
                        Text("Observations", fontSize = 18.sp, modifier = Modifier.padding(12.dp))
                    }
                    Tab(
                        selected = selectedTab == ObservationsTabs.FETCH_LOGS,
                        onClick = { selectTab(ObservationsTabs.FETCH_LOGS) },
                        selectedContentColor = ObsStyle.accent,
                        unselectedContentColor = ObsStyle.textSecondary
                    ) {
                        Text("Fetch Logs", fontSize = 18.sp, modifier = Modifier.padding(12.dp))
                    }
                }

                Box(modifier = Modifier.weight(1f)) {
                    when (selectedTab) {
                        ObservationsTabs.BLEND -> BlendTableView(blendTables)
                        ObservationsTabs.OBSERVATIONS -> Column {
                            // Only a forecast-only source gets the control. A source that ships
                            // its own observations is not offered a choice, because borrowing
                            // exists to fill an absence — regrading NWS against someone else's
                            // thermometers would be a different and much larger decision.
                            if (ActualsProviderResolver.allowsAlternativeProvider(currentSource)) {
                                ActualsSourceRow(
                                    source = currentSource,
                                    active = ActualsProviderResolver.providerIdFor(currentSource),
                                    options = ActualsProviderResolver.candidateOptions(
                                        defaultProvider = ActualsProviderResolver.defaultProviderFor(currentSource),
                                    ) { !needsKeyFromUser(it, config.settings.apiKeys) },
                                    onChoose = { chosen ->
                                        val defaultProvider = ActualsProviderResolver.defaultProviderFor(currentSource)
                                        val updatedSettings = DesktopActualsPreference.withChoice(
                                            config.settings,
                                            currentSource,
                                            // Store nothing for the default so the
                                            // preference stays absent unless the user
                                            // actively diverges.
                                            chosen.takeIf { it != defaultProvider },
                                        )
                                        DesktopActualsPreference.update(updatedSettings)
                                        saves.window(config.copy(settings = updatedSettings))
                                        val neededApi = ActualsProviderResolver.providerIdFor(currentSource)
                                        loadData { loaded ->
                                            if (loaded.none { it.api == neededApi }) {
                                                onRefreshData()
                                            }
                                        }
                                    },
                                )
                            }
                            if (stationsSubtitle != null && observations.isNotEmpty()) {
                                Text(
                                    stationsSubtitle!!,
                                    fontSize = 14.sp,
                                    color = ObsStyle.textSecondary,
                                    modifier = Modifier
                                        .padding(horizontal = 14.dp, vertical = 4.dp)
                                        .testTag("stations_subtitle"),
                                )
                            }
                            ObservationList(
                                observations = observations,
                                subtitle = stationsSubtitle,
                                useCelsius = config.settings.useCelsius,
                                nowMs = nowMs,
                                personalStationWeight = config.personalStationWeight(),
                            )
                        }
                        else -> LogList(logs)
                    }
                }
            }
            RefreshNoticePill(RefreshNoticeSurface.CURRENT_OBSERVATIONS, Modifier.align(Alignment.BottomCenter))
            }
        }
    }
}

/**
 * The navy API-source pill of the data screens (Observations, Forecast Comparison). Left-click
 * shows the next source; right-click, via [onSecondaryClick], the previous one.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SourceCycleButton(label: String, onClick: () -> Unit, onSecondaryClick: (() -> Unit)? = null) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(
            containerColor = ObsStyle.sourceButtonFill,
            contentColor = ObsStyle.accent,
        ),
        modifier = Modifier
            .padding(horizontal = 4.dp)
            .then(
                if (onSecondaryClick != null) {
                    Modifier.onClick(matcher = PointerMatcher.mouse(PointerButton.Secondary), onClick = onSecondaryClick)
                } else Modifier
            )
            .testTag("source_cycle_button"),
    ) {
        Text(label, fontSize = 18.sp)
    }
}

/** The data screens' card: [ObsStyle.cardFill], 1 dp [ObsStyle.cardBorder], 12 dp corners. */
@Composable
internal fun DataCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(DataScreenStyle.CARD_RADIUS_DP.dp),
        colors = CardDefaults.cardColors(containerColor = ObsStyle.cardFill),
        border = BorderStroke(DataScreenStyle.CARD_BORDER_DP.dp, ObsStyle.cardBorder),
        content = content,
    )
}

/**
 * Caller-owned Stations refresh control.
 *
 * The network operation must not be launched from [CurrentObservationsWindow]'s composition scope: closing
 * that window disposes the scope and cancels the fetch. Keeping this control callback-only makes the
 * ownership boundary explicit and lets [Main] run the work in its application-level UI scope.
 */
@Composable
internal fun ObservationRefreshButton(
    isRefreshing: Boolean,
    onRefreshData: () -> Unit,
) {
    IconButton(
        onClick = onRefreshData,
        enabled = !isRefreshing,
        modifier = Modifier.testTag("observations_refresh_btn"),
    ) {
        if (isRefreshing) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
            )
        } else {
            Icon(Icons.Default.Refresh, contentDescription = "Refresh")
        }
    }
}

/**
 * Names the feed supplying this source's actuals, and lets the user change it.
 *
 * Mirrors the Android row in `CurrentObservationsActivity`. Tier is shown inline rather than as a
 * section header: presenting Tomorrow.io's six-hour analysis window as equivalent to a thermometer
 * is the one thing this picker must not do. Rows that cannot serve here stay in place, disabled
 * with the reason, so the list does not reshuffle as the user travels.
 */
@Composable
internal fun ActualsSourceRow(
    source: WeatherSource,
    active: String,
    options: List<ActualsProviderResolver.Candidate>,
    onChoose: (WeatherSource) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    if (options.isEmpty()) return

    Box(modifier = Modifier.padding(start = 8.dp, top = 6.dp, bottom = 2.dp)) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = ObsStyle.sourceButtonFill,
            modifier = Modifier.clickable {
                ActualsProviderResolver.logPickerOpen(source, options)
                expanded = true
            },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Actuals source", fontSize = 15.sp, color = ObsStyle.textSecondary)
                Spacer(Modifier.width(8.dp))
                Text(
                    ActualsPickerLabels.value(active, ActualsProviderResolver.overriddenChoice(source)),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = ObsStyle.accent,
                )
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                val usable = option.unavailable == null
                DropdownMenuItem(
                    text = {
                        Text(
                            ActualsPickerLabels.row(option),
                            fontSize = 15.sp,
                            color = when {
                                !usable -> ObsStyle.textSecondary
                                option.source.id == active -> ObsStyle.accent
                                else -> Color.White
                            },
                        )
                    },
                    enabled = usable,
                    modifier = Modifier.testTag("actuals_candidate_${option.source.id}"),
                    onClick = {
                        expanded = false
                        onChoose(option.source)
                    },
                )
            }
        }
    }
}

@Composable
private fun ObservationList(
    observations: List<ObservationReading>,
    subtitle: String?,
    useCelsius: Boolean,
    nowMs: Long,
    personalStationWeight: Double = 1.0,
) {
    val outlierStatuses = remember(observations, nowMs, personalStationWeight) {
        SpatialOutlierWeight.classifyLatestRows(
            rows = observations,
            nowMs = nowMs,
            personalStationWeight = personalStationWeight,
            stationIdOf = { it.stationId },
            temperatureOf = { it.temperature },
            timestampOf = { it.timestamp },
            qcFailedOf = { it.qcFailed },
            stationTypeOf = { it.stationType },
        )
    }
    LazyColumn(modifier = Modifier.fillMaxSize().padding(6.dp)) {
        items(observations) { obs ->
            ObservationCard(
                obs = obs,
                useCelsius = useCelsius,
                nowMs = nowMs,
                outlierStatus = outlierStatuses[obs.stationId] ?: SpatialOutlierWeight.Status.NORMAL,
            )
        }

        if (observations.isEmpty()) {
            item {
                Box(modifier = Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        subtitle ?: "No recent observations found",
                        fontSize = 18.sp,
                        color = ObsStyle.textSecondary,
                        modifier = Modifier.testTag("stations_subtitle"),
                    )
                }
            }
        }
    }
}

/**
 * One station's card: the Observations tab's row, and the body of the hourly graph's now-dot hover
 * overlay ([NowDotStationsPopup]). One composable for both so the overlay is literally the tab's
 * default view, not a re-drawing of it that drifts when the tab changes.
 *
 * [fontScale] multiplies every text size (the tab passes 1); [showRawMetar] and [clickable] are the
 * two things the overlay drops — the raw report is inspection detail ~80 monospace characters wide,
 * and an overlay that closes when the pointer leaves the dot has nothing that can be clicked.
 * [compact] tightens the horizontal padding and lets the card wrap its width to the content for the
 * overlay's narrow column.
 */
@Composable
internal fun ObservationCard(
    obs: ObservationReading,
    useCelsius: Boolean,
    nowMs: Long,
    fontScale: Float = 1f,
    showRawMetar: Boolean = true,
    clickable: Boolean = true,
    compact: Boolean = false,
    outlierStatus: SpatialOutlierWeight.Status = SpatialOutlierWeight.Status.NORMAL,
) {
    val timeFormatter = remember { DateTimeFormatter.ofPattern("h:mm a").withZone(ZoneId.systemDefault()) }
    // NWS stations link to their public time-series history page; other sources have none.
    val historyUrl = if (clickable) StationHistoryUrl.forStation(obs.api, obs.stationId) else null
    val origin = ObservationOrigin.of(
        timestampMs = obs.timestamp,
        qcFailed = obs.qcFailed,
        isWebFallback = obs.isWebFallback,
        nowMs = nowMs,
        outlierStatus = outlierStatus,
    )
    // QC-rejected and stale readings are both absent from the blend, so neither shows a value.
    val excludedFromBlend = origin == ObservationOrigin.Kind.QC_FAILED ||
        origin == ObservationOrigin.Kind.STALE
    DataCard(
        // No pointer-input modifier at all when there is nothing to open: the hover overlay's cards
        // must not be hit-testable, or they would take the pointer from the graph beneath them.
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)
            .then(
                if (historyUrl != null) Modifier.clickable { openInBrowser(historyUrl) } else Modifier,
            ),
    ) {
        val hPad = if (compact) 4.dp else 10.dp
        Column(modifier = Modifier.padding(horizontal = hPad, vertical = if (compact) 4.dp else 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // weight(1f) pushes the temperature to the card's right edge. In the overlay the
                // column wraps to its widest line (IntrinsicSize.Max), so the slack this absorbs is
                // only the difference between this card and the widest — the temperatures line up
                // on the right without a slab of empty space.
                Text(
                    obs.stationName,
                    fontSize = (21f * fontScale).sp,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (obs.condition.isNotBlank()) {
                    Text(
                        obs.condition,
                        fontSize = (17f * fontScale).sp,
                        color = ObsStyle.textSecondary,
                        modifier = Modifier.padding(horizontal = hPad)
                    )
                }
                val tempModifier = if (compact) Modifier.padding(start = hPad) else Modifier
                if (excludedFromBlend) {
                    Text(
                        "—",
                        fontSize = (32f * fontScale).sp,
                        fontWeight = FontWeight.Bold,
                        color = ObsStyle.textSecondary,
                        modifier = tempModifier,
                    )
                } else {
                    val displayTemp = if (useCelsius) com.weatherwidget.shared.util.TempUtils.fahrenheitToCelsius(obs.temperature) else obs.temperature
                    val tempColor = when (origin) {
                        ObservationOrigin.Kind.OUTLIER -> ObsStyle.error
                        ObservationOrigin.Kind.SUSPECT -> ObsStyle.timeReported
                        else -> trayTempToColor(obs.temperature)
                    }
                    Text(
                        String.format("%.1f°", displayTemp),
                        fontSize = (32f * fontScale).sp,
                        fontWeight = FontWeight.Bold,
                        color = tempColor,
                        modifier = tempModifier,
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val distanceStr = if (obs.distanceKm > 0) String.format("%.1f mi", obs.distanceKm * 0.621371f) else "Local"
                val originStr = when (origin) {
                    ObservationOrigin.Kind.QC_FAILED -> "failed QC check"
                    ObservationOrigin.Kind.STALE -> "Stale"
                    ObservationOrigin.Kind.OUTLIER -> "Outlier"
                    ObservationOrigin.Kind.SUSPECT -> "Suspect"
                    ObservationOrigin.Kind.WEB -> "Web"
                    ObservationOrigin.Kind.API -> "API"
                }
                Text("${obs.stationId} • $distanceStr • ", fontSize = (18f * fontScale).sp, color = ObsStyle.textSecondary)
                Text(
                    "${obs.stationType.name} ($originStr)",
                    fontSize = (16f * fontScale).sp,
                    fontWeight = FontWeight.Bold,
                    color = when {
                        excludedFromBlend || origin == ObservationOrigin.Kind.OUTLIER -> ObsStyle.error
                        origin == ObservationOrigin.Kind.SUSPECT -> ObsStyle.timeReported
                        obs.stationType == StationType.OFFICIAL -> ObsStyle.typeOfficial
                        else -> ObsStyle.typePersonal
                    }
                )
            }
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = ObsStyle.textSecondary)) { append("Reported ") }
                    withStyle(SpanStyle(color = ObsStyle.timeReported, fontSize = (32f * fontScale).sp)) {
                        append(timeFormatter.format(Instant.ofEpochMilli(obs.timestamp)))
                    }
                    withStyle(SpanStyle(color = ObsStyle.textSecondary)) { append(" • Fetched ") }
                    withStyle(SpanStyle(color = ObsStyle.timeFetched, fontSize = (32f * fontScale).sp)) {
                        append(timeFormatter.format(Instant.ofEpochMilli(obs.fetchedAt)))
                    }
                },
                fontSize = (18f * fontScale).sp
            )
            val rawMetar = obs.rawMetar
            if (showRawMetar && !rawMetar.isNullOrBlank()) {
                Text(
                    rawMetar,
                    fontSize = (13f * fontScale).sp,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    color = ObsStyle.textSecondary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}
