package com.weatherwidget.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.model.DataStatus
import com.weatherwidget.data.model.ForecastSnapshot
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.repository.SharedLocationResolver
import com.weatherwidget.desktop.theme.WeatherDarkColorScheme
import com.weatherwidget.desktop.theme.WeatherTypography
import com.weatherwidget.data.model.RecentLocation
import com.weatherwidget.shared.sourceview.SourceViewTrigger
import com.weatherwidget.shared.util.CurrentLocationSetting
import com.weatherwidget.shared.util.GraphSelector
import com.weatherwidget.shared.util.RecentLocationsHelper
import com.weatherwidget.shared.util.Log
import com.weatherwidget.widget.ViewMode
import java.time.LocalDate

private const val TAG = "Main"

@Composable
internal fun LocationPickerWindowHost(
    locationResolver: LocationResolver,
    isFirstLaunch: Boolean,
    recentLocations: List<RecentLocation> = emptyList(),
    /** The location in force before this pick; its recents entry is stamped "last used now". */
    current: CurrentLocationSetting? = null,
    icon: Painter,
    showRequestId: Int = 0,
    onClose: () -> Unit,
    onResolved: (DesktopConfig) -> Unit,
) {
    val windowState = rememberSanitizedWindowState(
        savedX = null,
        savedY = null,
        savedWidth = null,
        savedHeight = null,
        defaultWidth = 560.dp,
        defaultHeight = 680.dp,
        defaultAlignment = Alignment.Center,
    )
    Window(
        onCloseRequest = onClose,
        state = windowState,
        title = "Set Weather Location",
        icon = icon,
        onKeyEvent = { keyEvent ->
            if (keyEvent.type == KeyEventType.KeyDown && keyEvent.key == Key.Escape) {
                onClose()
                true
            } else {
                false
            }
        },
    ) {
        BringToFrontOnShow(
            window = window,
            windowState = windowState,
            showRequestId = showRequestId,
        )
        LocationPicker(
            resolver = locationResolver,
            allowAutoSelect = isFirstLaunch,
            recentLocations = recentLocations,
        ) { resolved ->
            val newRecent = RecentLocation(lat = resolved.lat, lon = resolved.lon, label = resolved.label)
            val updatedRecents = RecentLocationsHelper.addRecent(
                recentLocations, newRecent, leaving = current, nowMs = newRecent.timestamp,
            )
            onResolved(resolved.toConfig().copy(recentLocations = updatedRecents))
        }
    }
}

/**
 * Desktop counterpart of Android's `IconGalleryActivity`: Settings → "View Icon Gallery" opens the
 * grid in its own window instead of inlining it in the form.
 */
@Composable
internal fun IconGalleryWindowHost(
    icon: Painter,
    showRequestId: Int = 0,
    onClose: () -> Unit,
) {
    val windowState = rememberWindowState(
        position = WindowPosition(Alignment.Center),
        width = 520.dp,
        height = 420.dp,
    )
    Window(
        onCloseRequest = onClose,
        state = windowState,
        title = "Icon Gallery",
        icon = icon,
        onKeyEvent = { keyEvent ->
            if (keyEvent.type == KeyEventType.KeyDown && keyEvent.key == Key.Escape) {
                onClose()
                true
            } else {
                false
            }
        },
    ) {
        BringToFrontOnShow(
            window = window,
            windowState = windowState,
            showRequestId = showRequestId,
        )
        MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Comprehensive gallery of all weather icons used in the widget.",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(bottom = 12.dp),
                    )
                    IconGallery(iconSize = 56.dp, cellWidth = 110.dp)
                }
            }
        }
    }
}

@Composable
internal fun SettingsWindowHost(
    config: DesktopConfig,
    icon: Painter,
    isRefreshing: Boolean,
    weatherDao: DesktopWeatherDao,
    locationResolver: SharedLocationResolver,
    showRequestId: Int = 0,
    onSaveConfig: (DesktopConfig, String) -> Unit,
    onClose: () -> Unit,
    onExit: () -> Unit,
    onUpdateLocation: () -> Unit,
    onTogglePreviousLocation: (RecentLocation) -> Unit = {},
    onOpenIconGallery: () -> Unit,
    onOpenUsageStats: () -> Unit,
    onRefreshData: () -> Unit,
    onViewAppLogs: () -> Unit,
    onDominantTempWatchArmed: () -> Unit = {},
    onRainStartWatchArmed: () -> Unit = {},
) {
    val latestConfig = rememberUpdatedState(config)
    var settingsDraft by remember { mutableStateOf<DesktopConfig?>(null) }
    val windowState = rememberSanitizedWindowState(
        savedX = config.settingsWindowX,
        savedY = config.settingsWindowY,
        savedWidth = config.settingsWindowWidth,
        savedHeight = config.settingsWindowHeight,
        defaultWidth = 500.dp,
        defaultHeight = 700.dp,
        defaultAlignment = Alignment.Center,
    )

    fun closeSettings() {
        flushSettingsDraft(latestConfig.value, settingsDraft) { onSaveConfig(it, "settings-close") }
        settingsDraft = null
        onClose()
    }

    LaunchedEffect(windowState.position, windowState.size) {
        kotlinx.coroutines.delay(1000)
        val current = latestConfig.value
        val position = windowState.position
        if (position is WindowPosition.Absolute) {
            val resized = current.copy(
                settingsWindowX = position.x.value,
                settingsWindowY = position.y.value,
                settingsWindowWidth = windowState.size.width.value,
                settingsWindowHeight = windowState.size.height.value,
            )
            if (resized != current) onSaveConfig(resized, "settings-window-geometry")
        }
    }

    Window(
        onCloseRequest = ::closeSettings,
        state = windowState,
        title = "Weather Settings",
        icon = icon,
        onKeyEvent = { keyEvent ->
            if (keyEvent.type == KeyEventType.KeyDown && keyEvent.key == Key.Escape) {
                closeSettings()
                true
            } else {
                false
            }
        },
    ) {
        BringToFrontOnShow(
            window = window,
            windowState = windowState,
            showRequestId = showRequestId,
        )
        SettingsWindow(
            config = config,
            onClose = ::closeSettings,
            onSave = { updated ->
                onSaveConfig(updated, "settings")
                settingsDraft = null
            },
            onDraftChanged = { draft -> settingsDraft = draft.takeIf { it != latestConfig.value } },
            onExit = onExit,
            onUpdateLocation = onUpdateLocation,
            onTogglePreviousLocation = onTogglePreviousLocation,
            onOpenIconGallery = onOpenIconGallery,
            onOpenUsageStats = onOpenUsageStats,
            isRefreshing = isRefreshing,
            onRefreshBreadcrumb = { message -> weatherDao.log("REFRESH_CLICK", message, "INFO") },
            onRefreshData = onRefreshData,
            onViewAppLogs = onViewAppLogs,
            locationResolver = locationResolver,
            onSubmitBugReport = { DesktopBugReport.buildAndOpenDraft(latestConfig.value, weatherDao) },
            onDominantTempWatchArmed = onDominantTempWatchArmed,
            onRainStartWatchArmed = onRainStartWatchArmed,
        )
    }
}

@Composable
internal fun PopupWindowHost(
    config: DesktopConfig,
    forecast: ForecastSnapshot?,
    dataStatus: DataStatus,
    resolvedCurrentTemp: Float?,
    resolvedDeltaFromYesterday: Float?,
    noDataSourceId: String?,
    /** The window's STATUS_TICK_MS clock, the one the header temperature follows; see WidgetPopup. */
    clockMs: Long?,
    dataUpdateCount: Int = 0,
    showRequestId: Int,
    icon: Painter,
    onClose: () -> Unit,
    onUpdateLocation: () -> Unit,
    onUpdateConfig: (DesktopConfig) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenCurrentObservations: (java.time.LocalDate) -> Unit,
    onOpenComparison: (LocalDate) -> Unit,
    onOpenSimLoop: () -> Unit = {},
    onOpenRadar: () -> Unit = {},
    onNeedHistory: (Int) -> Unit,
    onNeedHourlyRefresh: (LocalDate, (List<HourlyForecast>) -> Unit) -> Unit,
    onDayClickAudit: (String) -> Unit,
    onHourlyAudit: (tag: String, message: String) -> Unit,
    transientMessage: String?,
    currentTempFetchError: String?,
    currentTempFetchPill: DesktopFailurePill?,
    currentTempFetchIsWarmup: Boolean,
    currentTempFetchDetails: com.weatherwidget.data.remote.SourceErrorDetails.Content?,
    rainStartBanner: RainStartBanner? = null,
    onDismissRainStartBanner: () -> Unit = {},
    onWindowGainedFocus: () -> Unit = {},
) {
    val latestConfig = rememberUpdatedState(config)
    var arrowKeyHandler by remember { mutableStateOf<((left: Boolean) -> Boolean)?>(null) }
    // Plain holder, not state: the header re-registers on every composition.
    val homeKeyHandler = remember { java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null) }
    val windowState = rememberSanitizedWindowState(
        savedX = config.windowX,
        savedY = config.windowY,
        savedWidth = config.windowWidth,
        savedHeight = config.windowHeight,
        defaultWidth = 380.dp,
        defaultHeight = 320.dp,
        defaultAlignment = Alignment.TopEnd,
        onResolved = { line ->
            Log.i(TAG, "WINDOW_GEOMETRY $line")
            DesktopAppLogQueue.log("WINDOW_GEOMETRY", line)
        },
    )

    LaunchedEffect(windowState.position, windowState.size) {
        kotlinx.coroutines.delay(1000)
        val current = latestConfig.value
        val position = windowState.position
        if (position is WindowPosition.Absolute) {
            if (current.windowX != position.x.value || current.windowY != position.y.value) {
                // Where the window settled (window manager placement or a drag), as it is saved.
                val line = "save ${current.windowX},${current.windowY} -> ${position.x.value},${position.y.value} " +
                    "size=${windowState.size.width.value}x${windowState.size.height.value}"
                Log.i(TAG, "WINDOW_GEOMETRY $line")
                DesktopAppLogQueue.log("WINDOW_GEOMETRY", line)
            }
            val resized = current.copy(
                windowX = position.x.value,
                windowY = position.y.value,
                windowWidth = windowState.size.width.value,
                windowHeight = windowState.size.height.value,
            )
            if (resized != current) onUpdateConfig(resized)
        }
    }

    Window(
        onCloseRequest = onClose,
        state = windowState,
        title = "Weather Widget",
        icon = icon,
        onPreviewKeyEvent = { keyEvent ->
            handlePopupPreviewKeyEvent(keyEvent.key, keyEvent.type, latestConfig.value, onUpdateConfig)
        },
        onKeyEvent = { keyEvent ->
            handlePopupKeyEvent(
                key = keyEvent.key,
                type = keyEvent.type,
                config = latestConfig.value,
                onClose = onClose,
                onUpdateConfig = onUpdateConfig,
                arrowKeyHandler = arrowKeyHandler,
                homeKeyHandler = homeKeyHandler.get(),
            )
        },
    ) {
        LaunchedEffect(Unit) { Log.i(TAG, "Window composed/visible now") }
        LaunchedEffect(showRequestId) {
            Log.i(TAG, "Window show request received: showRequestId=$showRequestId")
        }
        BringToFrontOnShow(
            window = window,
            windowState = windowState,
            showRequestId = showRequestId,
        )
        val latestOnWindowGainedFocus = rememberUpdatedState(onWindowGainedFocus)
        DisposableEffect(window) {
            var hadFocusLoss = false
            val listener = object : java.awt.event.WindowFocusListener {
                override fun windowGainedFocus(e: java.awt.event.WindowEvent?) {
                    if (hadFocusLoss) {
                        latestOnWindowGainedFocus.value()
                    }
                }

                override fun windowLostFocus(e: java.awt.event.WindowEvent?) {
                    hadFocusLoss = true
                }
            }
            window.addWindowFocusListener(listener)
            onDispose { window.removeWindowFocusListener(listener) }
        }
        Box(Modifier.fillMaxSize().observeTimedRepaintInteractions()) {
            WidgetPopup(
                config = config,
                forecast = forecast,
                dataStatus = dataStatus,
                resolvedCurrentTemp = resolvedCurrentTemp,
                resolvedDeltaFromYesterday = resolvedDeltaFromYesterday,
                noDataSourceId = noDataSourceId,
                clockMs = clockMs,
                dataUpdateCount = dataUpdateCount,
                onUpdateLocation = onUpdateLocation,
                onUpdateConfig = onUpdateConfig,
                onOpenSettings = onOpenSettings,
                onOpenCurrentObservations = onOpenCurrentObservations,
                onOpenComparison = onOpenComparison,
                onOpenSimLoop = onOpenSimLoop,
                onOpenRadar = onOpenRadar,
                onRegisterArrowKeyHandler = { arrowKeyHandler = it },
                onRegisterHomeKeyHandler = { homeKeyHandler.set(it) },
                onNeedHistory = onNeedHistory,
                onNeedHourlyRefresh = onNeedHourlyRefresh,
                onDayClickAudit = onDayClickAudit,
                onHourlyAudit = onHourlyAudit,
                transientMessage = transientMessage,
                currentTempFetchError = currentTempFetchError,
                currentTempFetchPill = currentTempFetchPill,
                currentTempFetchIsWarmup = currentTempFetchIsWarmup,
                currentTempFetchDetails = currentTempFetchDetails,
                rainStartBanner = rainStartBanner,
                onDismissRainStartBanner = onDismissRainStartBanner,
            )
        }
    }
}

private fun Key.toSharedShortcutKey(): com.weatherwidget.shared.util.WidgetKeyShortcuts.Key? = when (this) {
    Key.Escape -> com.weatherwidget.shared.util.WidgetKeyShortcuts.Key.ESCAPE
    Key.Spacebar -> com.weatherwidget.shared.util.WidgetKeyShortcuts.Key.SPACE
    Key.T -> com.weatherwidget.shared.util.WidgetKeyShortcuts.Key.T
    Key.C -> com.weatherwidget.shared.util.WidgetKeyShortcuts.Key.C
    Key.R -> com.weatherwidget.shared.util.WidgetKeyShortcuts.Key.R
    Key.MoveHome -> com.weatherwidget.shared.util.WidgetKeyShortcuts.Key.HOME
    Key.DirectionLeft -> com.weatherwidget.shared.util.WidgetKeyShortcuts.Key.LEFT
    Key.DirectionRight -> com.weatherwidget.shared.util.WidgetKeyShortcuts.Key.RIGHT
    Key.DirectionUp -> com.weatherwidget.shared.util.WidgetKeyShortcuts.Key.UP
    Key.DirectionDown -> com.weatherwidget.shared.util.WidgetKeyShortcuts.Key.DOWN
    else -> null
}

/**
 * Main popup view keys, taken before focused content sees them: Space cycles the view
 * ([GraphSelector.nextWithDaily]); `t`/`c`/`r` jump to temperature/cloud/rain ([GraphSelector.forKey]),
 * via shared [com.weatherwidget.shared.util.WidgetKeyShortcuts].
 * Preview, because a focused header button would otherwise take Space as a click; the popup has no
 * text field (the location picker is its own window).
 */
internal fun handlePopupPreviewKeyEvent(
    key: Key,
    type: KeyEventType,
    config: DesktopConfig,
    onUpdateConfig: (DesktopConfig) -> Unit,
): Boolean {
    val action = com.weatherwidget.shared.util.WidgetKeyShortcuts.resolveMain(
        key = key.toSharedShortcutKey(),
        currentView = config.viewMode,
    ) as? com.weatherwidget.shared.util.WidgetKeyShortcuts.MainAction.SetView ?: return false
    // KeyUp too, so a focused button never sees the release half of the press.
    if (type != KeyEventType.KeyDown) return true
    com.weatherwidget.shared.util.WidgetKeyShortcuts.logViewSwitch(TAG, action.keyName, config.viewMode, action.mode)
    if (action.mode != config.viewMode) onUpdateConfig(config.copy(viewMode = action.mode))
    return true
}

internal fun handlePopupKeyEvent(
    key: Key,
    type: KeyEventType,
    config: DesktopConfig,
    onClose: () -> Unit,
    onUpdateConfig: (DesktopConfig) -> Unit,
    arrowKeyHandler: ((left: Boolean) -> Boolean)?,
    /** The home button's action, registered by the header; the Home key does the same. */
    homeKeyHandler: (() -> Unit)? = null,
): Boolean {
    val sharedKey = key.toSharedShortcutKey()
    if (sharedKey == com.weatherwidget.shared.util.WidgetKeyShortcuts.Key.HOME && homeKeyHandler != null) {
        if (type == KeyEventType.KeyDown) {
            com.weatherwidget.shared.util.WidgetKeyShortcuts.logHomeKey(TAG, config.viewMode, config.dateOffset, config.displaySource)
            homeKeyHandler()
        }
        return true
    }
    return handleSourceWindowKeyEvent(
        key = key,
        type = type,
        config = config,
        onClose = onClose,
        onUpdateConfig = onUpdateConfig,
        sourceSwitchTrigger = SourceViewTrigger.TOGGLE,
        arrowKeyHandler = arrowKeyHandler,
    )
}

/**
 * Shared key handler for desktop windows that expose a weather-API source switcher (the main
 * popup, Forecast Comparison, and Current Observations): Escape closes, Down/Up cycle the
 * displayed API forward/backward using [sourceSwitchTrigger], and Left/Right delegate to
 * [arrowKeyHandler] when provided.
 */
internal fun handleSourceWindowKeyEvent(
    key: Key,
    type: KeyEventType,
    config: DesktopConfig,
    onClose: () -> Unit,
    onUpdateConfig: (DesktopConfig) -> Unit,
    sourceSwitchTrigger: SourceViewTrigger,
    arrowKeyHandler: ((left: Boolean) -> Boolean)? = null,
): Boolean {
    if (type != KeyEventType.KeyDown) return false
    val action = com.weatherwidget.shared.util.WidgetKeyShortcuts.resolveSourceWindow(
        key = key.toSharedShortcutKey(),
        allowHorizontal = arrowKeyHandler != null,
    ) ?: return false
    return when (action) {
        com.weatherwidget.shared.util.WidgetKeyShortcuts.SourceWindowAction.Close -> {
            onClose()
            true
        }
        is com.weatherwidget.shared.util.WidgetKeyShortcuts.SourceWindowAction.StepHorizontal ->
            arrowKeyHandler?.invoke(action.left) ?: false
        is com.weatherwidget.shared.util.WidgetKeyShortcuts.SourceWindowAction.CycleSource -> {
            cycleDisplaySource(
                config,
                forward = action.forward,
                trigger = sourceSwitchTrigger,
                onUpdateConfig = onUpdateConfig,
            )
            true
        }
    }
}
