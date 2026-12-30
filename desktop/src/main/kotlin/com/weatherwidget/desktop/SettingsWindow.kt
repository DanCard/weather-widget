package com.weatherwidget.desktop

import androidx.compose.foundation.Image
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.zIndex
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.weatherwidget.data.model.RecentLocation
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.SharedLocationResolver
import com.weatherwidget.desktop.theme.AlertActionButton
import com.weatherwidget.desktop.theme.PrimaryActionButton
import com.weatherwidget.desktop.theme.PrimaryActionProminentButton
import com.weatherwidget.desktop.theme.SecondaryActionButton
import com.weatherwidget.desktop.theme.SecondaryActionDarkTextButton
import com.weatherwidget.desktop.theme.SettingsCard
import com.weatherwidget.desktop.theme.TertiaryActionButton
import com.weatherwidget.desktop.theme.WeatherDarkColorScheme
import com.weatherwidget.desktop.theme.WeatherOutlinedButton
import com.weatherwidget.desktop.theme.WeatherTypography
import com.weatherwidget.shared.graph.HourlyZoomRules
import com.weatherwidget.shared.util.ApiKeySignupUrls
import com.weatherwidget.shared.util.HelpVideoLinks
import com.weatherwidget.shared.sourceview.SourceDragRun
import com.weatherwidget.shared.util.Log
import com.weatherwidget.shared.util.PreviousLocationToggle
import com.weatherwidget.shared.settings.DisplaySettings
import com.weatherwidget.shared.settings.IntSliderSpec
import com.weatherwidget.shared.settings.Platform
import com.weatherwidget.shared.settings.SettingsSection
import com.weatherwidget.shared.util.WeatherSourceOrdering
import kotlin.math.roundToInt

/** Phase 5: default auto-save kicks in this many ms after the last edit if the window stays open. */
private const val TAG = "SettingsWindow"
private const val DEFAULT_AUTO_SAVE_DELAY_MS = 5_000L

@Composable
internal fun SettingsWindow(
    config: DesktopConfig,
    onClose: () -> Unit,
    onSave: (DesktopConfig) -> Unit,
    onExit: () -> Unit,
    onUpdateLocation: () -> Unit = {},
    // Settings → Location's "↔ Place" button ([DesktopLocationToggle]); the caller saves the move.
    onTogglePreviousLocation: (RecentLocation) -> Unit = {},
    nowMsProvider: () -> Long = System::currentTimeMillis,
    // Android's Settings has no Observations entry — the widget's current-temperature tap opens
    // that screen, and the desktop header's thermometer icon is the same door — so there is no
    // onOpenCurrentObservations here. The icon gallery, by contrast, IS a Settings destination on Android
    // (a button to IconGalleryActivity), mirrored here as a button to its own window.
    onOpenIconGallery: () -> Unit = {},
    // Data Usage → "Usage stats…": API calls per source in its own window (Android: UsageStatsActivity).
    onOpenUsageStats: () -> Unit = {},
    // Fire-and-forget: the caller owns both the coroutine and the progress flag. Fetching weather is
    // app-level work, not this window's, so it must NOT run on the local rememberCoroutineScope —
    // closing Settings during the ~5s fetch cancelled the scope and threw the completed result away
    // (ForgottenCoroutineScopeException), leaving the DB updated but the UI never repainted.
    onRefreshData: () -> Unit = {},
    // Driven by the caller now that the work outlives this window.
    isRefreshing: Boolean = false,
    // Diagnostic breadcrumb for the Refresh Data click path. The button can *look* like it worked —
    // "Refreshing…" flashes and clears — while leaving no REFRESH row in app_logs at all, so the
    // click and each downstream stage need their own persistent marker to tell "never clicked" from
    // "clicked but no-op" from "threw". Default no-op keeps preview/test call sites unchanged.
    onRefreshBreadcrumb: (String) -> Unit = {},
    onViewAppLogs: () -> Unit = {},
    // Phase 4 item 4: reverse-geocoded location label. Null on first-launch / preview paths so the
    // caller still sees config.label verbatim; non-null in Main.kt where the resolver is already
    // constructed for LocationPicker.
    locationResolver: SharedLocationResolver? = null,
    // Phase 4 item 5: Bug Report MVP. Main.kt wires this to a mailto: launcher; default no-op so
    // existing tests / preview paths keep working unchanged.
    onSubmitBugReport: () -> Unit = {},
    // Phase 5: auto-save delay in ms after the last edit. Tests pass a short value; production
    // uses the 5s default.
    autoSaveDelayMs: Long = DEFAULT_AUTO_SAVE_DELAY_MS,
    // Keeps the owning Window aware of the latest draft so title-bar close and Escape can flush
    // changes made less than [autoSaveDelayMs] ago.
    onDraftChanged: (DesktopConfig) -> Unit = {},
    // The one-shot dominant-station temperature watch, deliberately outside the config draft.
    watchStore: DominantTempWatchStore = DominantTempWatchStore(),
    // Called right after the watch is armed, to record the on-screen reading as its baseline.
    onDominantTempWatchArmed: () -> Unit = {},
    // The one-shot rain-starting watch, likewise stored outside the config draft.
    rainStartWatchStore: RainStartWatchStore = RainStartWatchStore(),
    // Called right after the rain-starting watch is armed, to check whether rain is already falling.
    onRainStartWatchArmed: () -> Unit = {},
    // Linux XDG login autostart manager, outside config.json (lives in ~/.config/autostart/).
    autostart: DesktopAutostart = DesktopAutostart.default(),
) {
    // NOT keyed on `config`. It used to be — `remember(config) { mutableStateOf(config) }` — which
    // made Compose discard the in-progress draft and re-seed from the baseline every time anything
    // else persisted the config. The popup saves constantly (window move/resize on a 1s debounce,
    // zoom scroll, pan, view switches, day clicks), so an edit made in the 5s before auto-save was
    // routinely wiped: the slider snapped back and the now-clean Save button became a silent no-op.
    // Un-keyed, the draft survives for the life of the window; `rebase` below keeps it current.
    var currentConfig by remember { mutableStateOf(config) }
    val scrollState = rememberScrollState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    fun updateConfig(updated: DesktopConfig) {
        val changes = updated.settingsDiffFrom(currentConfig)
        if (changes.isNotEmpty()) Log.i(TAG, "SETTINGS_EDIT ${changes.joinToString(", ")}")
        currentConfig = updated
        onDraftChanged(updated)
    }

    // `config` is the latest persisted snapshot supplied by Main — and Main is not the only writer,
    // so a new baseline usually carries a POPUP change (window bounds, zoom) rather than a settings
    // one. Rebase rather than reset: take the popup fields from the new baseline and keep the user's
    // settings edits. Without this, whoever saved last clobbered the other.
    //
    // The baseline the draft was last rebased onto. Needed because a few settings fields ARE
    // written by other windows while this one is open (the location picker retiring NWS is the
    // reported case): only a three-way comparison can tell an unsaved edit from a draft that is
    // merely older than the new baseline. See DesktopConfig.rebaseSettingsDraft.
    var previousBaseline by remember { mutableStateOf(config) }
    LaunchedEffect(config) {
        val rebased = config.rebaseSettingsDraft(previous = previousBaseline, draft = currentConfig)
        previousBaseline = config
        if (rebased != currentConfig) {
            val kept = currentConfig.settingsDiffFrom(config)
            Log.i(
                TAG,
                "SETTINGS_REBASE onto new baseline; " +
                    if (kept.isEmpty()) "no unsaved edits" else "kept unsaved ${kept.joinToString(", ")}",
            )
            currentConfig = rebased
        }
    }

    // Dirty means the SETTINGS-owned fields differ. Comparing whole configs would latch dirty
    // forever the moment the popup moved its window, and saving would then write that stale
    // geometry back over the newer one.
    val isDirty = config.withSettingsFrom(currentConfig) != config

    // Re-launch on either a new draft or a newly persisted baseline. A baseline update cancels any
    // stale timer, while a flurry of edits keeps resetting the five-second idle window.
    LaunchedEffect(currentConfig, config) {
        if (!isDirty) return@LaunchedEffect
        delay(autoSaveDelayMs)
        val merged = config.withSettingsFrom(currentConfig)
        if (merged != config) {
            Log.i(TAG, "SETTINGS_AUTOSAVE ${merged.settingsDiffFrom(config).joinToString(", ")}")
            onSave(merged)
        }
    }

    // Used by both the back arrow and the Save button so an explicit click always flushes
    // before closing, regardless of the auto-save timer.
    val saveAndClose: () -> Unit = {
        val merged = config.withSettingsFrom(currentConfig)
        if (isDirty) {
            Log.i(TAG, "SETTINGS_SAVE ${merged.settingsDiffFrom(config).joinToString(", ")}")
            onSave(merged)
        } else {
            // Previously the ONLY trace of the reverting-setting bug: the user clicks Save, nothing
            // is dirty because the draft was already wiped, and the window just closes.
            Log.i(TAG, "SETTINGS_SAVE no-op (nothing dirty)")
        }
        onClose()
    }

    MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Header
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Phase 5: back arrow flushes dirty edits before closing so users who
                        // click "back" don't lose unsaved changes.
                        IconButton(onClick = saveAndClose) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                        // The title goes back too, as on Android (SettingsActivity settings_title).
                        // Only the word is the click target; the Spacer takes the remaining width.
                        Text(
                            "Settings",
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .clickable(onClick = saveAndClose)
                                .testTag("settings_title"),
                        )
                        Spacer(modifier = Modifier.weight(1f))

                        // Phase 4 item 1: color-coded header buttons matching Android's drawable
                        // palette. Refresh Data is the primary "go" action (green); View App Logs
                        // is a secondary navigation action (blue).
                        PrimaryActionButton(
                            text = if (isRefreshing) "Refreshing…" else "Refresh Data",
                            onClick = {
                                onRefreshBreadcrumb("click received (isRefreshing=$isRefreshing)")
                                onRefreshData()
                            },
                            enabled = !isRefreshing,
                            modifier = Modifier.padding(horizontal = 4.dp).testTag("refresh_data_btn"),
                        )

                        SecondaryActionButton(
                            text = "View App Logs",
                            onClick = onViewAppLogs,
                            modifier = Modifier.padding(horizontal = 4.dp).testTag("view_app_logs_btn"),
                        )
                    }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .verticalScroll(scrollState)
                            .padding(16.dp)
                    ) {
                        // Location
                        // The label the user picked in the location picker is what this card names
                        // ("860 Avery Drive, Mountain View, CA 94043"); the reverse-geocoded city is
                        // only a stand-in for a coordinate-shaped label. It used to replace the
                        // picked label outright, so a searched address showed as "Mountain View,
                        // California" (2026-09-30).
                        // Title, line and button copy follow Android's R.string.location_title /
                        // no_location_set / set_location_button. Android appends "• Follows device" or
                        // "• Fixed"; the desktop has no location mode, so the line ends at the coordinates.
                        SettingsCard(title = SettingsSection.LOCATION.title) {
                            var friendlyName by remember(currentConfig.label, currentConfig.lat, currentConfig.lon) {
                                mutableStateOf<String?>(null)
                            }
                            val resolver = locationResolver
                            if (resolver != null && needsFriendlyName(currentConfig.label)) {
                                LaunchedEffect(currentConfig.lat, currentConfig.lon) {
                                    friendlyName = runCatching {
                                        resolver.friendlyName(currentConfig.lat, currentConfig.lon)
                                    }.getOrNull()?.takeIf { it.isNotBlank() }
                                }
                            }
                            val locationLabel = settingsLocationLine(
                                currentConfig.label, currentConfig.lat, currentConfig.lon, friendlyName,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = if (currentConfig.label.isEmpty()) locationLabel else "Widget Location: $locationLabel",
                                    style = MaterialTheme.typography.bodyLarge,
                                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                                )
                                PrimaryActionProminentButton(
                                    text = "Set Location…",
                                    onClick = onUpdateLocation,
                                    modifier = Modifier.testTag("set_location_btn"),
                                )
                            }
                            // From the persisted `config`, not the draft: the location is not a
                            // settings field, and the toggle's own save rebases this window.
                            val toggleTarget = remember(config.lat, config.lon, config.recentLocations, config.locationToggleUsedAtMs) {
                                DesktopLocationToggle.target(config, nowMsProvider())
                            }
                            if (toggleTarget != null) {
                                Spacer(Modifier.height(12.dp))
                                // Copy follows Android's R.string.toggle_previous_location.
                                SecondaryActionDarkTextButton(
                                    text = "Toggle to previous location: ${PreviousLocationToggle.shortLabel(toggleTarget.label)}",
                                    onClick = { onTogglePreviousLocation(toggleTarget) },
                                    modifier = Modifier.fillMaxWidth().testTag("previous_location_btn"),
                                )
                            }
                        }

                        // Units — matches Android's R.string.units_title.
                        SettingsCard(title = SettingsSection.UNITS.title) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "Use Celsius",
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                Switch(
                                    checked = currentConfig.settings.useCelsius,
                                    onCheckedChange = { isChecked ->
                                        updateConfig(currentConfig.copy(settings = currentConfig.settings.copy(useCelsius = isChecked)))
                                    },
                                    modifier = Modifier.testTag("use_celsius_switch")
                                )
                            }
                        }

                        // Weather Data Sources -- title matches Android's
                        // R.string.api_sources_title = "Weather Data Sources".
                        SettingsCard(title = SettingsSection.WEATHER_SOURCES.title) {
                            ApiSourcesList(
                                visibleSources = currentConfig.settings.visibleSources,
                                unavailableHere = currentConfig.settings.visibleSources.toSet() - currentConfig.effectiveSources.toSet(),
                                apiKeys = currentConfig.settings.apiKeys,
                                onChanged = { newSources ->
                                    val settings = currentConfig.settings
                                    updateConfig(
                                        currentConfig.copy(
                                            settings = settings.copy(
                                                visibleSources = newSources,
                                                weatherSource = WeatherSourceOrdering.selectionAfterChange(
                                                    newSources,
                                                    settings.weatherSource,
                                                ),
                                            ),
                                        ),
                                    )
                                },
                                onMustKeepOne = {
                                    // Phase 4 item 3: Android shows a toast; Snackbar is the
                                    // Compose equivalent.
                                    scope.launch {
                                        snackbarHostState.showSnackbar(
                                            "At least one source must remain enabled.",
                                        )
                                    }
                                },
                                onRequiresApiKey = { source ->
                                    scope.launch {
                                        snackbarHostState.showSnackbar(
                                            "${source.displayName} requires an API key before enabling.",
                                        )
                                    }
                                },
                            )
                        }

                        // Notifications — the one-shot dominant-station temperature watch.
                        //
                        // Bound to DominantTempWatchStore, NOT to the config draft: the daemon
                        // clears this flag when the notification fires, and this process does not
                        // watch config.json for external edits, so a draft-backed toggle would
                        // re-arm the spent watch on the next auto-save. See DominantTempWatchStore.
                        SettingsCard(title = SettingsSection.NOTIFICATIONS.title) {
                            DominantTempNotifyToggle(watchStore = watchStore, onArmed = onDominantTempWatchArmed)
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 8.dp),
                                color = MaterialTheme.colorScheme.outlineVariant,
                            )
                            RainStartNotifyToggle(watchStore = rainStartWatchStore, onArmed = onRainStartWatchArmed)
                        }

                        // Cloud cover measurement hour -- matches Android's R.string.cloud_cover_hour_label.
                        SettingsCard(title = SettingsSection.CLOUD_COVER_HOUR.title) {
                            CloudCoverHourSetting(
                                hour = currentConfig.settings.cloudCoverHour,
                                nowMsProvider = nowMsProvider,
                                onChanged = { newHour ->
                                    updateConfig(currentConfig.copy(settings = currentConfig.settings.copy(cloudCoverHour = newHour)))
                                },
                            )
                        }

                        // Daily View — Today Column overlay toggles (matches Android's
                        // "Daily View — Today Column" settings section). All opt-in.
                        SettingsCard(title = SettingsSection.TODAY_COLUMN.title) {
                            Text(
                                "Appears in the Today column only on windows at least 4 rows tall.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TodayOverlayToggleRow(
                                label = "Show delta from forecast",
                                checked = currentConfig.settings.todayOverlayDelta,
                                testTag = "today_overlay_delta_switch",
                            ) { updateConfig(currentConfig.copy(settings = currentConfig.settings.copy(todayOverlayDelta = it))) }
                            TodayOverlayToggleRow(
                                label = "Show dominant station temperature",
                                checked = currentConfig.settings.todayOverlayDominantTemp,
                                testTag = "today_overlay_dominant_temp_switch",
                            ) { updateConfig(currentConfig.copy(settings = currentConfig.settings.copy(todayOverlayDominantTemp = it))) }
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 4.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            )
                            TodayOverlayToggleRow(
                                label = "Show zoom-out button in header",
                                checked = currentConfig.settings.showDailyZoomOutButton,
                                testTag = "daily_zoom_out_header_switch",
                            ) { updateConfig(currentConfig.copy(settings = currentConfig.settings.copy(showDailyZoomOutButton = it))) }
                            TodayOverlayToggleRow(
                                label = "Show forecast from 24 h ago on future days",
                                checked = currentConfig.settings.showFuturePriorForecast,
                                testTag = "future_prior_forecast_switch",
                            ) { updateConfig(currentConfig.copy(settings = currentConfig.settings.copy(showFuturePriorForecast = it))) }
                        }

                        // Personal Weather Stations
                        SettingsCard(title = SettingsSection.PERSONAL_STATIONS.title) {
                            PersonalStationDiscount(
                                discountPercent = currentConfig.settings.personalStationDiscount,
                                onChanged = { newPercent ->
                                    updateConfig(currentConfig.copy(settings = currentConfig.settings.copy(personalStationDiscount = newPercent)))
                                }
                            )
                        }

                        // Phase 4 item 5: Bug Report MVP. The full Android BugReportActivity is a
                        // separate activity with a description field and diagnostic checkboxes;
                        // the desktop MVP is a single button that opens a mailto: link with basic
                        // diagnostic info. Main.kt constructs the URI (so it can pull runtime
                        // details like app version / OS); SettingsWindow just fires the callback.
                        SettingsCard(title = SettingsSection.FEEDBACK.title) {
                            Text(
                                text = "Encountered an issue or want to suggest an improvement? Submit a " +
                                    "detailed bug report with optional system diagnostics.",
                                style = WeatherTypography.bodySmall,
                                modifier = Modifier.padding(bottom = 8.dp),
                            )
                            AlertActionButton(
                                text = "Submit Bug Report",
                                onClick = onSubmitBugReport,
                                modifier = Modifier.testTag("submit_bug_report_btn"),
                            )
                        }

                        // API Keys -- after Feedback, where Android puts it (R.string.api_keys_title /
                        // _description). It used to sit directly under Weather Data Sources here.
                        SettingsCard(title = SettingsSection.API_KEYS.title) {
                            Text(
                                text = "Enter your own API keys for restricted services. Free services " +
                                    "(NWS, Open-Meteo) do not require keys.",
                                style = WeatherTypography.bodySmall,
                                modifier = Modifier.padding(bottom = 8.dp),
                            )
                            ApiKeysList(
                                apiKeys = currentConfig.settings.apiKeys,
                                onChanged = { newKeys ->
                                    updateConfig(currentConfig.copy(settings = currentConfig.settings.copy(apiKeys = newKeys)))
                                }
                            )
                        }

                        // Support Development (kept last, mirrors Android's SettingsActivity)
                        SettingsCard(title = SettingsSection.SUPPORT.title) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = "If you find this app useful, tips are appreciated but never required.",
                                    style = WeatherTypography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                TertiaryActionButton(
                                    text = "Tip Jar",
                                    onClick = { openInBrowser("https://paypal.me/DannyCarde") },
                                    modifier = Modifier.testTag("support_development_btn"),
                                )
                            }
                        }

                        // Data Usage (mirrors Android's SettingsActivity): the numbers live in the
                        // Usage stats window.
                        SettingsCard(title = SettingsSection.DATA_USAGE.title) {
                            Text(
                                text = "Network data and API calls used by this computer.",
                                style = WeatherTypography.bodySmall,
                            )
                            Spacer(Modifier.height(12.dp))
                            TertiaryActionButton(
                                text = "Usage stats…",
                                onClick = onOpenUsageStats,
                                modifier = Modifier.testTag("usage_stats_btn"),
                            )
                        }

                        // Header -- Android: R.string.header_settings_title, header_rain_lookahead_* SeekBar.
                        SettingsCard(title = SettingsSection.HEADER.title) {
                            HeaderRainLookaheadSlider(
                                hours = currentConfig.settings.headerRainLookaheadHours,
                                onChanged = { hours ->
                                    updateConfig(currentConfig.copy(settings = currentConfig.settings.copy(headerRainLookaheadHours = hours)))
                                },
                            )
                        }

                        // Desktop & Startup (desktop-only): XDG login autostart + panel bar commands.
                        SettingsCard(title = SettingsSection.DESKTOP_INTEGRATION.title) {
                            DesktopIntegrationSection(
                                autostart = autostart,
                                onCopied = { label ->
                                    scope.launch {
                                        snackbarHostState.showSnackbar("Copied $label command")
                                    }
                                },
                            )
                        }

                        // How to Use (kept last, mirrors Android): video guide + icon gallery reference.
                        SettingsCard(title = SettingsSection.HOW_TO_USE.title) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = "Watch a 2-minute walkthrough covering daily bars, hourly curves, " +
                                        "source switching, radar, and 30-day accuracy.",
                                    style = WeatherTypography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                SecondaryActionButton(
                                    text = "Watch Video Guide",
                                    onClick = { openInBrowser(HelpVideoLinks.overviewUrl(Platform.DESKTOP)) },
                                    modifier = Modifier.testTag("watch_video_guide_btn"),
                                    prominent = true,
                                )
                            }
                            Spacer(Modifier.height(12.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = "Comprehensive gallery of all weather icons used in the widget.",
                                    style = WeatherTypography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                SecondaryActionButton(
                                    text = "View Icon Gallery",
                                    onClick = onOpenIconGallery,
                                    modifier = Modifier.testTag("view_icon_gallery_btn"),
                                )
                            }
                        }
                    }

                    // Footer
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        // Exit the whole app — the only quit affordance when running without a tray
                        // (WEATHER_DESKTOP_NO_TRAY).
                        WeatherOutlinedButton(
                            text = "Exit app",
                            onClick = onExit,
                            modifier = Modifier.testTag("exit_app"),
                        )
                        PrimaryActionButton(
                            text = if (isDirty) "Save •" else "Save",
                            onClick = saveAndClose,
                            modifier = Modifier.testTag("save_settings"),
                        )
                    }
                }

                SnackbarHost(
                    hostState = snackbarHostState,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
                RefreshNoticePill(RefreshNoticeSurface.SETTINGS, Modifier.align(Alignment.BottomCenter))
            }
        }
    }
}

private fun formatCoord(value: Double): String = com.weatherwidget.shared.util.formatCoord(value)

/** A label with no letters ("37.4166, -122.0889") names nothing; ask the resolver for a place instead. */
internal fun needsFriendlyName(label: String): Boolean = label.isNotBlank() && label.none { it.isLetter() }

/**
 * The Settings location line (before the "Widget Location: " prefix): the picked [label] with
 * coordinates; for a coordinate-shaped label, the resolver's [friendlyName] when it has one.
 */
internal fun settingsLocationLine(label: String, lat: Double, lon: Double, friendlyName: String?): String {
    if (label.isBlank()) return "No location set"
    val coords = "(${formatCoord(lat)}, ${formatCoord(lon)})"
    if (!needsFriendlyName(label)) return "$label $coords"
    return friendlyName?.let { "$it $coords" } ?: label
}

/**
 * The arm switch for the one-shot dominant-station temperature notification.
 *
 * Reads its state when the window composes rather than observing the file: the daemon only ever
 * clears it, and it does so at a moment the user is almost certainly not staring at this screen.
 * Reopening Settings shows the truth.
 */
@Composable
private fun DominantTempNotifyToggle(watchStore: DominantTempWatchStore, onArmed: () -> Unit) {
    var armed by remember { mutableStateOf(watchStore.isArmed()) }
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                "Notify once when the dominant station reading changes",
                style = MaterialTheme.typography.bodyLarge,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                "Sends one notification the next time the dominant station behind your primary " +
                    "source reports a different temperature, or a different station takes over — " +
                    "for example \"KNUQ 69.9°, was 68°\". Clears itself after it fires.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = armed,
            onCheckedChange = {
                armed = it
                watchStore.setArmed(it)
                Log.i(TAG, "Dominant-temp change notification ${if (it) "armed" else "cleared"}.")
                if (it) onArmed()
            },
            modifier = Modifier.testTag("notify_dominant_temp_change_switch"),
        )
    }
}

/**
 * The arm switch for the one-shot rain-starting notification. Like [DominantTempNotifyToggle], it
 * reads/writes its own file outside the config draft so Settings auto-save cannot re-arm a watch
 * the daemon already fired.
 */
@Composable
private fun RainStartNotifyToggle(watchStore: RainStartWatchStore, onArmed: () -> Unit) {
    var armed by remember { mutableStateOf(watchStore.isArmed()) }
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                "Notify once when rain starts",
                style = MaterialTheme.typography.bodyLarge,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                "Sends one notification the next time a nearby station, radar (green or stronger), " +
                    "or Tomorrow.io detects rain starting. Clears itself after it fires.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = armed,
            onCheckedChange = {
                armed = it
                watchStore.setArmed(it)
                Log.i(TAG, "Rain-start notification ${if (it) "armed" else "cleared"}.")
                if (it) onArmed()
            },
            modifier = Modifier.testTag("notify_rain_start_switch"),
        )
    }
}

@Composable
private fun TodayOverlayToggleRow(
    label: String,
    checked: Boolean,
    testTag: String,
    onChecked: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyLarge)
        Switch(
            checked = checked,
            onCheckedChange = onChecked,
            modifier = Modifier.testTag(testTag),
        )
    }
}

/**
 * Shared integer-slider row driven by [IntSliderSpec] so bounds and clamping match Android's
 * `SettingsActivity.bindSlider`.
 */
@Composable
private fun IntSliderSetting(
    description: String,
    spec: IntSliderSpec,
    value: Int,
    valueLabel: String,
    sliderTestTag: String,
    onChanged: (Int) -> Unit,
    valueTestTag: String? = null,
    minLabel: String? = null,
    maxLabel: String? = null,
    discrete: Boolean = true,
) {
    val clamped = spec.clamp(value)
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            valueLabel,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Bold,
            modifier = if (valueTestTag != null) Modifier.testTag(valueTestTag) else Modifier,
        )
        Slider(
            value = clamped.toFloat(),
            onValueChange = { onChanged(spec.clamp(it.roundToInt())) },
            valueRange = spec.composeRange,
            steps = if (discrete) spec.composeSteps else 0,
            modifier = Modifier.fillMaxWidth().testTag(sliderTestTag),
        )
        if (minLabel != null && maxLabel != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(minLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(maxLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Daily cloud-cover measurement hour (slider 8am–8pm, button sets any 0..23 current hour); Android: `setupCloudCoverHour`. */
@Composable
private fun CloudCoverHourSetting(
    hour: Int,
    nowMsProvider: () -> Long,
    onChanged: (Int) -> Unit,
) {
    val use24h = com.weatherwidget.shared.util.DailyRainLabels.localeUses24HourClock()
    val clamped = DisplaySettings.clampCloudCoverHour(hour)
    val approxNow = DisplaySettings.approximateCurrentHour(
        java.time.Instant.ofEpochMilli(nowMsProvider()).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime(),
    )
    Column(modifier = Modifier.fillMaxWidth()) {
        IntSliderSetting(
            description = "Hour of the day used to measure cloud cover for daily bars, icons, and the source comparison table. Default is noon.",
            spec = DisplaySettings.CLOUD_COVER_HOUR_SLIDER,
            value = clamped,
            valueLabel = formatDesktopCloudCoverHour(clamped, use24h),
            sliderTestTag = "cloud_cover_hour_slider",
            valueTestTag = "cloud_cover_hour_value",
            onChanged = onChanged,
            minLabel = com.weatherwidget.shared.util.DailyRainLabels.formatPeakHour(DisplaySettings.CLOUD_COVER_HOUR_SLIDER.min, use24h),
            maxLabel = com.weatherwidget.shared.util.DailyRainLabels.formatPeakHour(DisplaySettings.CLOUD_COVER_HOUR_SLIDER.max, use24h),
        )
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SecondaryActionButton(
                text = "Set to current hour (${com.weatherwidget.shared.util.DailyRainLabels.formatPeakHour(approxNow, use24h)})",
                onClick = {
                    val targetHour = DisplaySettings.approximateCurrentHour(
                        java.time.Instant.ofEpochMilli(nowMsProvider()).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime(),
                    )
                    onChanged(targetHour)
                },
                modifier = Modifier.weight(1f).testTag("cloud_cover_hour_current_btn"),
            )
            WeatherOutlinedButton(
                text = "Set to default (noon)",
                onClick = { onChanged(DisplaySettings.DEFAULT_CLOUD_COVER_HOUR) },
                modifier = Modifier.weight(1f).testTag("cloud_cover_hour_default_btn"),
            )
        }
    }
}

internal fun formatDesktopCloudCoverHour(
    hour: Int,
    use24HourClock: Boolean = com.weatherwidget.shared.util.DailyRainLabels.localeUses24HourClock(),
): String {
    val clamped = DisplaySettings.clampCloudCoverHour(hour)
    val formatted = com.weatherwidget.shared.util.DailyRainLabels.formatPeakHour(clamped, use24HourClock)
    return when (clamped) {
        12 -> "$formatted (noon)"
        0 -> "$formatted (midnight)"
        else -> formatted
    }
}

/** Forward rain lookahead (1–8h) for daily and hourly headers; Android: `setupHeaderRainLookahead`. */
@Composable
private fun HeaderRainLookaheadSlider(
    hours: Int,
    onChanged: (Int) -> Unit,
) {
    val clamped = DisplaySettings.HEADER_RAIN_LOOKAHEAD.clamp(hours)
    IntSliderSetting(
        description = "How far ahead the rain chance in the widget header looks, in both daily and hourly views.",
        spec = DisplaySettings.HEADER_RAIN_LOOKAHEAD,
        value = clamped,
        valueLabel = if (clamped == 1) "Next 1 hour" else "Next $clamped hours",
        sliderTestTag = "header_rain_lookahead_slider",
        valueTestTag = "header_rain_lookahead_value",
        onChanged = onChanged,
        minLabel = "1 hour",
        maxLabel = "${DisplaySettings.HEADER_RAIN_LOOKAHEAD.max} hours",
    )
}

@Composable
private fun PersonalStationDiscount(
    discountPercent: Int,
    onChanged: (Int) -> Unit
) {
    IntSliderSetting(
        description = "Personal (backyard) stations often over-read in the sun. Discount how much they count " +
            "toward the measured temperature. 0% = no discount; 100% = ignored.",
        spec = DisplaySettings.PERSONAL_STATION_DISCOUNT,
        value = discountPercent,
        valueLabel = com.weatherwidget.shared.util.formatPersonalStationDiscount(discountPercent),
        sliderTestTag = "personal_station_discount_slider",
        onChanged = onChanged,
        minLabel = "0% · no discount",
        maxLabel = "100% · ignored",
        discrete = false,
    )
}

/**
 * Phase 4 item 3: rewritten to use [WeatherSourceOrdering] (the `:shared` helper) instead of
 * duplicating the toggle/move logic. Adds the three Android affordances the old desktop list was
 * missing: hidden-source dimming, click-on-text toggles the checkbox, and a Snackbar-driven
 * "must keep at least one source" message (Android's `R.string.must_keep_one_source`).
 */
/**
 * True when enabling [source] would leave it with no key at all: it needs one, the user has not
 * entered one, and this build did not bake one ([DesktopApiKeys.DEFAULTS], from
 * `local.properties`; empty on public builds). Mirrors `BuiltInApiKeys.hasEffectiveKey` on Android
 * and the fallback `DesktopWeatherService` actually fetches with, so Settings never demands a key
 * the fetch path already has — nor lets a source through that the fetch path cannot serve.
 */
internal fun needsKeyFromUser(source: WeatherSource, userKeys: Map<String, String>): Boolean =
    source.requiresApiKey &&
        userKeys[source.id].isNullOrBlank() &&
        DesktopApiKeys.DEFAULTS[source.id].isNullOrBlank()

/**
 * Weather Data Sources in two groups, matching Android: **In rotation** (the enabled list in stored
 * order; ≡ or the row text drags, ✕ removes) and **Available** (+ or a row click adds). The drag moves rows in a
 * local copy and calls [onChanged] once, on release — one config write per drag.
 * plans/261015-settings-sources-drag-reorder-and-two-groups.md.
 */
@Composable
private fun ApiSourcesList(
    visibleSources: List<String>,
    // Enabled, but unable to serve the current location (NWS outside the US): stays in rotation, noted.
    unavailableHere: Set<String> = emptySet(),
    apiKeys: Map<String, String> = emptyMap(),
    onChanged: (List<String>) -> Unit,
    onMustKeepOne: () -> Unit,
    onRequiresApiKey: (WeatherSource) -> Unit = {},
) {
    val enabled = remember(visibleSources) { WeatherSourceOrdering.sanitizeVisibleIds(visibleSources) }
    val available = remember(visibleSources) { WeatherSourceOrdering.available(visibleSources) }
    // The drag's working copy, present only during a drag. The holder is deliberately unkeyed: a row's
    // pointerInput(id) coroutine outlives list changes, so a keyed one strands it on a dead copy.
    var dragOrder by remember { mutableStateOf<List<String>?>(null) }
    val order = dragOrder ?: enabled
    var draggingId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val rowHeights = remember { mutableStateMapOf<String, Int>() }
    val currentEnabled by rememberUpdatedState(enabled)
    val currentOnChanged by rememberUpdatedState(onChanged)
    val dragRun = remember {
        SourceDragRun(
            platform = "desktop",
            host = DesktopSourceDragHost { currentOnChanged(it) },
        )
    }
    val rowSpacing = 4.dp
    val rowSpacingPx = with(LocalDensity.current) { rowSpacing.toPx() }

    fun add(source: WeatherSource) {
        if (needsKeyFromUser(source, apiKeys)) {
            onRequiresApiKey(source)
            return
        }
        WeatherSourceOrdering.toggle(visibleSources, source, makeVisible = true)?.let(onChanged)
    }

    fun remove(source: WeatherSource) {
        // Refused when it would empty the list: say so, change nothing.
        val newList = WeatherSourceOrdering.toggle(visibleSources, source, makeVisible = false)
        if (newList == null) onMustKeepOne() else onChanged(newList)
    }

    fun endDrag() {
        val dropped = dragOrder ?: return
        draggingId = null
        dragOffset = 0f
        dragOrder = null
        dragRun.finish(dropped)
    }

    fun Modifier.dragsRow(id: String): Modifier = pointerHoverIcon(PointerIcon.Hand).pointerInput(id) {
        detectDragGestures(
            onDragStart = {
                draggingId = id
                dragOffset = 0f
                dragOrder = currentEnabled
                dragRun.start(id, currentEnabled)
            },
            onDrag = { change, amount ->
                change.consume()
                dragOffset += amount.y
                val working = dragOrder ?: return@detectDragGestures
                // Swap with a neighbour once the row is past half of it.
                val at = working.indexOf(id)
                val below = working.getOrNull(at + 1)
                val above = working.getOrNull(at - 1)
                if (below != null) {
                    val step = (rowHeights[below] ?: 0) + rowSpacingPx
                    if (dragOffset > step / 2) {
                        dragOrder = WeatherSourceOrdering.move(working, at, at + 1)
                        dragOffset -= step
                        return@detectDragGestures
                    }
                }
                if (above != null) {
                    val step = (rowHeights[above] ?: 0) + rowSpacingPx
                    if (dragOffset < -step / 2) {
                        dragOrder = WeatherSourceOrdering.move(working, at, at - 1)
                        dragOffset += step
                    }
                }
            },
            onDragEnd = { endDrag() },
            onDragCancel = { endDrag() },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(rowSpacing)) {
        SourceGroupHeader("In rotation")
        order.forEachIndexed { index, id ->
            // Keyed by source, not position: a swap mid-drag must move this composition (and the
            // handle's live pointerInput) with the row, or the gesture is cancelled at the first swap.
            key(id) {
                val source = WeatherSource.fromId(id)
                val dragging = id == draggingId
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("source_row_$id")
                        .onSizeChanged { rowHeights[id] = it.height }
                        .zIndex(if (dragging) 1f else 0f)
                        .graphicsLayer { translationY = if (dragging) dragOffset else 0f }
                        .background(
                            if (dragging) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent,
                            RoundedCornerShape(8.dp),
                        )
                        // A handle you can only drag is out of reach for a keyboard or screen reader:
                        // the same moves, one slot at a time.
                        .semantics {
                            customActions = buildList {
                                if (index > 0) {
                                    add(CustomAccessibilityAction("Move up") { onChanged(WeatherSourceOrdering.move(enabled, index, index - 1)); true })
                                }
                                if (index < order.size - 1) {
                                    add(CustomAccessibilityAction("Move down") { onChanged(WeatherSourceOrdering.move(enabled, index, index + 1)); true })
                                }
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Default.DragHandle,
                        contentDescription = "Drag to reorder",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .testTag("source_drag_$id")
                            .dragsRow(id)
                            .padding(12.dp),
                    )
                    SourceText(
                        source,
                        unavailable = id in unavailableHere,
                        modifier = Modifier.weight(1f).testTag("source_text_$id").dragsRow(id),
                    )
                    IconButton(
                        onClick = { remove(source) },
                        modifier = Modifier.testTag("source_remove_$id"),
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "Remove ${source.displayName}",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (available.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            SourceGroupHeader("Available")
            available.forEach { source ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("source_row_${source.id}")
                        .clickable { add(source) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = { add(source) },
                        modifier = Modifier.testTag("source_add_${source.id}"),
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Add ${source.displayName}")
                    }
                    SourceText(source, unavailable = false, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun SourceGroupHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SourceText(source: WeatherSource, unavailable: Boolean, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(source.displayName, style = MaterialTheme.typography.bodyLarge)
        Text(
            source.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (unavailable) {
            Text(
                "Not available at this location",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("source_unavailable_${source.id}"),
            )
        }
    }
}

/**
 * Phase 4 item 2: each row gains a "Get key…" button (TertiaryActionButton — navy, matching
 * Android's rounded_button_navy.xml) that opens the source's signup page in the default browser.
 * URLs come from `WeatherSource.signupUrl` in `:shared` so both platforms stay in sync.
 */
@Composable
private fun ApiKeysList(
    apiKeys: Map<String, String>,
    onChanged: (Map<String, String>) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ApiKeySignupUrls.sourcesRequiringKeys.forEach { source ->
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        source.displayName,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    TertiaryActionButton(
                        text = "Get key…",
                        onClick = { openInBrowser(source.signupUrl) },
                        modifier = Modifier.testTag("get_key_${source.id}"),
                    )
                }
                Spacer(Modifier.height(4.dp))
                var text by remember(source.id) { mutableStateOf(apiKeys[source.id] ?: "") }
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        val newKeys = apiKeys.toMutableMap()
                        if (it.isBlank()) newKeys.remove(source.id) else newKeys[source.id] = it
                        onChanged(newKeys)
                    },
                    label = { Text("${source.displayName} API key") },
                    modifier = Modifier.fillMaxWidth().testTag("api_key_${source.id}"),
                    singleLine = true,
                )
            }
        }
    }
}

/**
 * The icon grid, shown in its own window (see `IconGalleryWindowHost`) — the desktop counterpart of
 * Android's `IconGalleryActivity`. [iconSize] is larger there than the 32 dp it had when this sat
 * inline in the Settings form.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun IconGallery(iconSize: Dp = 32.dp, cellWidth: Dp = 80.dp) {
    val icons = listOf(
        "drawable/ic_weather_clear.xml" to "Clear",
        "drawable/ic_weather_mostly_clear.xml" to "Mostly Clear",
        "drawable/ic_weather_partly_cloudy.xml" to "Partly Cloudy",
        "drawable/ic_weather_mostly_cloudy.xml" to "Mostly Cloudy",
        "drawable/ic_weather_cloudy.xml" to "Cloudy",
        "drawable/ic_weather_night.xml" to "Night",
        "drawable/ic_weather_rain.xml" to "Rain",
        "drawable/ic_weather_rain_now_1.xml" to "Radar Echo Now",
        "drawable/ic_weather_rain_now_4.xml" to "Light Rain Now",
        "drawable/ic_weather_rain_now_10.xml" to "Raining Now",
        "drawable/ic_weather_rain_now_14.xml" to "Heavy Rain Now",
        "drawable/ic_weather_storm.xml" to "Storm",
        "drawable/ic_weather_snow.xml" to "Snow",
        "drawable/ic_weather_fog.xml" to "Fog",
    )

    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        icons.forEach { (res, name) ->
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.width(cellWidth)
            ) {
                androidx.compose.foundation.Image(
                    painter = painterResource(res),
                    contentDescription = name,
                    modifier = Modifier.size(iconSize)
                )
                Text(name, style = MaterialTheme.typography.labelSmall, maxLines = 1)
            }
        }
    }
}

private data class PanelCommandPreset(
    val label: String,
    val formatArg: String?,
)

private val PANEL_COMMAND_PRESETS = listOf(
    PanelCommandPreset("XFCE Genmon", null),
    PanelCommandPreset("Waybar", "waybar"),
    PanelCommandPreset("Polybar", "polybar"),
    PanelCommandPreset("Plain / KDE", "plain"),
    PanelCommandPreset("JSON", "json"),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DesktopIntegrationSection(
    autostart: DesktopAutostart,
    onCopied: (String) -> Unit,
) {
    var autostartState by remember(autostart) { mutableStateOf(autostart.readState()) }
    var autostartError by remember(autostart) { mutableStateOf<String?>(null) }
    val clipboard = LocalClipboardManager.current
    val helperBin = remember { DesktopAutostart.resolvePanelHelperCommand() }
    var selectedPreset by remember { mutableStateOf(PANEL_COMMAND_PRESETS.first()) }
    val commandText = remember(helperBin, selectedPreset) {
        if (selectedPreset.formatArg == null) helperBin else "$helperBin --format ${selectedPreset.formatArg}"
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Start on login",
                style = MaterialTheme.typography.bodyLarge,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = when {
                    autostartState.enabled -> "Starts Weather Widget automatically via ~/.config/autostart."
                    autostartState.canEnable -> "Launches Weather Widget automatically when you sign in."
                    else -> "Available when running the installed package (.deb, AppImage, or distributable)."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            autostartError?.let { err ->
                Spacer(Modifier.height(4.dp))
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = autostartState.enabled,
            enabled = autostartState.enabled || autostartState.canEnable,
            onCheckedChange = { checked ->
                autostart.setEnabled(checked)
                    .onSuccess { updated ->
                        autostartState = updated
                        autostartError = null
                    }
                    .onFailure { err ->
                        autostartError = err.message ?: "Could not update login autostart"
                    }
            },
            modifier = Modifier.testTag("autostart_switch"),
        )
    }

    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = Color.White.copy(alpha = 0.08f))

    Text(
        text = "Panel bar readout",
        style = MaterialTheme.typography.bodyLarge,
    )
    Spacer(Modifier.height(2.dp))
    Text(
        text = "Reads the daemon's cached temperature over a Unix socket (<1 ms, no JVM startup). " +
            "Use `$helperBin --show` as the panel click command to open the popup.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(8.dp))
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        PANEL_COMMAND_PRESETS.forEach { preset ->
            FilterChip(
                selected = preset == selectedPreset,
                onClick = { selectedPreset = preset },
                label = { Text(preset.label, style = MaterialTheme.typography.labelMedium) },
            )
        }
    }
    Spacer(Modifier.height(8.dp))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.3f), RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = commandText,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f).testTag("panel_command_text"),
        )
        Spacer(Modifier.width(8.dp))
        TertiaryActionButton(
            text = "Copy",
            onClick = {
                clipboard.setText(AnnotatedString(commandText))
                onCopied(selectedPreset.label)
            },
            modifier = Modifier.testTag("copy_panel_cmd_btn"),
        )
    }
}


