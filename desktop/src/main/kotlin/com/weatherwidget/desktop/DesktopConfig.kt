package com.weatherwidget.desktop

import com.weatherwidget.data.model.RecentLocation
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.HourlyZoomRules
import com.weatherwidget.shared.graph.ZoomStage
import com.weatherwidget.shared.settings.DisplaySettings
import com.weatherwidget.shared.util.SourceCoverage
import com.weatherwidget.shared.util.WeatherSourceOrdering
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import com.weatherwidget.shared.observations.ObservationsTabs

/**
 * The Settings-window-owned fields, nested so the settings/non-settings ownership boundary is
 * structural (one field) instead of a hand-maintained name list. Written by the Settings window;
 * every other writer must preserve [DesktopConfig.settings] verbatim.
 */
@Serializable
data class DesktopSettings(
    val weatherSource: String = "NWS",
    val visibleSources: List<String> = WeatherSourceOrdering.DEFAULT_VISIBLE_IDS,
    val apiKeys: Map<String, String> = emptyMap(),
    // Span (4..8h) of the tight NARROW zoom stage, matching Android's Settings → "Hourly Zoom".
    val narrowZoomSpanHours: Int = DisplaySettings.NARROW_ZOOM_SPAN.default,
    // Whether the click-to-cycle includes the multi-day TWO_DAY stage (48h: 42 back, 6 forward).
    // Off by default, matching Android. Gates the *cycle* only — the mouse wheel is continuous and
    // still reaches multi-day spans regardless, which is why this cannot be a render-time gate.
    val multiDayZoomEnabled: Boolean = DisplaySettings.DEFAULT_MULTI_DAY_ZOOM_ENABLED,
    // App-wide discount (0..100%) applied to personal weather stations in the actual-temperature
    // IDW blend. 0 = no discount; 100 = personal stations ignored.
    val personalStationDiscount: Int = DisplaySettings.PERSONAL_STATION_DISCOUNT.default,
    // Temporary experiment: HindcastGuard's max prior age in hours (0 = off). Android:
    // WeatherDisplayPreferences.hindcastMaxPriorAgeHours. plans/261113-no-hindcasts-unless-prior-missing.md
    val hindcastMaxPriorAgeHours: Int = DisplaySettings.HINDCAST_MAX_PRIOR_AGE.default,
    // Forward window (1..8h, default 1) scanned for the header's rain % in daily & hourly views.
    val headerRainLookaheadHours: Int = DisplaySettings.HEADER_RAIN_LOOKAHEAD.default,
    // Daily cloud-cover measurement hour (0..23, default 12 / noon; Settings slider spans 8am–8pm).
    val cloudCoverHour: Int = DisplaySettings.DEFAULT_CLOUD_COVER_HOUR,
    // Locale-derived for a legacy/first-run config, then materialized by DesktopConfigStore on
    // every save so the daemon and UI cannot derive different defaults from their environments.
    val useCelsius: Boolean = desktopDefaultUseCelsius(),
    // Daily-view large-Today-column overlay texts. All opt-in (default off).
    val todayOverlayDelta: Boolean = DisplaySettings.DEFAULT_TODAY_OVERLAY_DELTA,
    val todayOverlayDominantTemp: Boolean = DisplaySettings.DEFAULT_TODAY_OVERLAY_DOMINANT_TEMP,
    val showDailyZoomOutButton: Boolean = DisplaySettings.DEFAULT_SHOW_DAILY_ZOOM_OUT_BUTTON,
    // Future daily columns draw the forecast from 24 h ago beside their own. Off by default, matching Android.
    val showFuturePriorForecast: Boolean = DisplaySettings.DEFAULT_SHOW_FUTURE_PRIOR_FORECAST,
    // Per-source override for the feed that supplies a forecast-only source's actuals, keyed by
    // WeatherSource.id -> provider WeatherSource.id. Mirrors Android's `actuals_provider_<SOURCE>`
    // SharedPreferences keys. An ABSENT entry means "use the default"
    // (ActualsProviderResolver.DEFAULT_PROVIDER) and is deliberately not written as an explicit
    // value: storing the default would silently pin the user if the default ever moves.
    val actualsProviders: Map<String, String> = emptyMap(),
    // One-time re-enable of NWS (2026-09-29): until then a location outside NWS coverage REMOVED it
    // from visibleSources, and a lost "the app did it" flag left it off for good. Coverage is now
    // derived per location ([effectiveSources]) and never written to this list.
    val nwsReenabledMigrationDone: Boolean = false,
) {
    /** Shared cross-platform view of all display settings. */
    fun toDisplaySettings(): DisplaySettings = DisplaySettings(
        narrowZoomSpanHours = narrowZoomSpanHours,
        multiDayZoomEnabled = multiDayZoomEnabled,
        personalStationDiscount = personalStationDiscount,
        hindcastMaxPriorAgeHours = hindcastMaxPriorAgeHours,
        headerRainLookaheadHours = headerRainLookaheadHours,
        cloudCoverHour = cloudCoverHour,
        useCelsius = useCelsius,
        todayOverlayDelta = todayOverlayDelta,
        todayOverlayDominantTemp = todayOverlayDominantTemp,
        showDailyZoomOutButton = showDailyZoomOutButton,
        showFuturePriorForecast = showFuturePriorForecast,
    )

    // 0% discount -> weight 1.0 (no discount); 100% discount -> weight 0.0 (PWS ignored).
    fun personalStationWeight(): Double = toDisplaySettings().personalStationWeight()

    /**
     * `field: old -> new` for every field that differs from [other]. Empty when the two agree.
     * Exists so the logs name actual values — the reverting-setting bug was invisible precisely
     * because nothing ever logged what a save contained.
     */
    fun diffFrom(other: DesktopSettings): List<String> = buildList {
        fun add(name: String, a: Any?, b: Any?) {
            if (a != b) add("$name: $b -> $a")
        }
        add("weatherSource", weatherSource, other.weatherSource)
        add("visibleSources", visibleSources, other.visibleSources)
        add("apiKeys", apiKeys.keys.sorted(), other.apiKeys.keys.sorted())
        addAll(toDisplaySettings().diffFrom(other.toDisplaySettings()))
        add("actualsProviders", actualsProviders, other.actualsProviders)
    }
}

/**
 * Stable desktop unit default across the daemon and its deliberately minimal-environment UI child.
 * A region-bearing measurement/locale environment wins; `C`/`C.UTF-8` has no region and is skipped
 * rather than being interpreted as an instruction to use Celsius. The JVM locale is the fallback.
 */
internal fun desktopDefaultUseCelsius(
    environment: Map<String, String> = System.getenv(),
    fallbackLocale: Locale = Locale.getDefault(),
): Boolean {
    val country = listOf("LC_MEASUREMENT", "LC_ALL", "LANG")
        .asSequence()
        .mapNotNull { environment[it] }
        .mapNotNull(::localeCountry)
        .firstOrNull()
        ?: fallbackLocale.country.takeIf { it.isNotBlank() }
    return com.weatherwidget.shared.util.UnitDefaults.defaultUseCelsius(country)
}

private fun localeCountry(raw: String): String? {
    val base = raw.substringBefore('.').substringBefore('@')
    if (base.equals("C", ignoreCase = true) || base.equals("POSIX", ignoreCase = true)) return null
    return Locale.forLanguageTag(base.replace('_', '-')).country.takeIf { it.isNotBlank() }
}

@Serializable
data class DesktopConfig(
    val lat: Double,
    val lon: Double,
    val label: String,
    val recentLocations: List<RecentLocation> = emptyList(),
    // Settings-window-owned fields, nested so a non-settings writer can preserve them as a unit.
    val settings: DesktopSettings = DesktopSettings(),
    val viewMode: ViewMode = ViewMode.DAILY,
    val windowX: Float? = null,
    val windowY: Float? = null,
    val windowWidth: Float? = null,
    val windowHeight: Float? = null,
    val dateOffset: Int = 0,
    // Daily-view scroll-wheel zoom: extra history days prepended on the left (today + future stay
    // anchored on the right). 0 = default view (~1 history day). encodeDefaults=false omits the 0.
    val dailyExtraHistory: Int = 0,
    // Months view: the line-graph zoom-out shown in place of the daily columns when true (reached by
    // scrolling out past the densest daily view). Span in months; right-edge date ISO, null = data end.
    // plans/261015-months-line-graph-app-screen-zooms-to-daily.md
    val monthsView: Boolean = false,
    val monthsSpan: Int = com.weatherwidget.shared.months.MonthsSpan.DEFAULT.months,
    val monthsEnd: String? = null,
    val hourlyOffset: Int = 0,
    // Continuous zoom: 0 = most zoomed-in (~±2h), 1 = most zoomed-out (6 days back / 1 day forward).
    // Legacy "zoomLevel" string configs are ignored on read (ignoreUnknownKeys) and reset to default.
    val zoomFactor: Float = DesktopGraphUtils.DEFAULT_ZOOM_FACTOR,
    val obsWindowX: Float? = null,
    val obsWindowY: Float? = null,
    val obsWindowWidth: Float? = null,
    val obsWindowHeight: Float? = null,
    val obsSelectedTab: Int = ObservationsTabs.OBSERVATIONS,
    // Open-Meteo rain map playback, seconds per forecast hour (`RainLoopSpeed`, clamped on read).
    val rainMapSecondsPerHour: Float = com.weatherwidget.shared.rainmap.RainLoopSpeed.DEFAULT_SECONDS,
    val historyWindowX: Float? = null,
    val historyWindowY: Float? = null,
    val historyWindowWidth: Float? = null,
    val historyWindowHeight: Float? = null,
    // Forecast Comparison "All sources" column sort, DaySourceComparison.Sort.encode() text
    // (Android: `source_compare_sort` pref). null = the default high sort.
    val sourceCompareSort: String? = null,
    // Settings window bounds, mirroring the popup/observations/history windows. Popup-owned, NOT
    // settings-owned: they are written by dragging the window, so withSettingsFrom must leave them
    // on the newer baseline or moving the Settings window while editing would rewind itself.
    val settingsWindowX: Float? = null,
    val settingsWindowY: Float? = null,
    val settingsWindowWidth: Float? = null,
    val settingsWindowHeight: Float? = null,
    // When Settings' previous-location toggle was last pressed (epoch ms); keeps the button visible
    // for PreviousLocationToggle.VISIBILITY_WINDOW_MS (plans/261126-previous-location-toggle.md).
    val locationToggleUsedAtMs: Long? = null,
) {
    fun personalStationWeight(): Double = settings.personalStationWeight()

    /**
     * Returns this config with the Settings-owned fields taken from [draft].
     *
     * `DesktopConfig` is one object serving two independent writers: the Settings window
     * ([settings]) and the popup/observations/history/location-picker windows (everything else).
     * Both write the whole object, so whoever saves last used to clobber the other's fields.
     * Nesting the settings fields under [settings] makes this a one-line structural split rather
     * than a hand-maintained name list.
     */
    fun withSettingsFrom(draft: DesktopConfig): DesktopConfig = copy(settings = draft.settings)

    /**
     * Rebases the Settings window's in-progress [draft] onto this newer persisted baseline, given
     * the [previous] baseline the draft was seeded from.
     *
     * [withSettingsFrom] keeps the draft's settings wholesale, which is right while the Settings
     * window is the only settings writer. It is not: the popup header toggles `weatherSource` and the
     * Current Observations window edits `actualsProviders` — the same fields [mergeNonSettingsSave] admits
     * from those writers. (Until 2026-09-29 the location picker also rewrote `visibleSources` and
     * `weatherSource`; `visibleSources` stays in the three-way set so a draft seeded before an
     * external edit cannot rewind it.) A draft that never touched
     * them still carries the OLD baseline's values, so a two-way rebase read the picker's NWS
     * retirement as an unsaved edit and the auto-save wrote NWS back five seconds later, tagged as
     * the user's own choice so a later move back into coverage could never restore it.
     *
     * For exactly those fields the merge is three-way: where the draft still equals [previous]
     * (no edit in flight) the new baseline wins; where the user has an edit pending, it is kept.
     * Every other settings field stays the draft's, as before.
     */
    fun rebaseSettingsDraft(previous: DesktopConfig, draft: DesktopConfig): DesktopConfig {
        val prev = previous.settings
        val new = settings
        val d = draft.settings
        fun <T> pick(prevValue: T, newValue: T, draftValue: T): T =
            if (draftValue == prevValue) newValue else draftValue
        return copy(
            settings = d.copy(
                weatherSource = pick(prev.weatherSource, new.weatherSource, d.weatherSource),
                visibleSources = pick(prev.visibleSources, new.visibleSources, d.visibleSources),
                actualsProviders = pick(prev.actualsProviders, new.actualsProviders, d.actualsProviders),
            ),
        )
    }

    /** `field: old -> new` for every settings-owned field that differs from [other]. */
    fun settingsDiffFrom(other: DesktopConfig): List<String> = settings.diffFrom(other.settings)

    /**
     * Every non-settings field that differs from [other] (the previous config), `settings` excluded
     * ([settingsDiffFrom] covers it) and `recentLocations` reduced to its size.
     *
     * Exists because a location-picker save wiped the window geometry, zoom and view mode while the
     * logs said nothing about them (2026-11-21, plans/261121-desktop-location-change-freshness-and-config-clobber.md).
     * Generic over the serialized fields so a field added later is diffed without touching this.
     */
    internal fun topLevelDiffFrom(other: DesktopConfig): List<ConfigFieldChange> {
        val now = DIFF_JSON.encodeToJsonElement(serializer(), this).jsonObject
        val before = DIFF_JSON.encodeToJsonElement(serializer(), other).jsonObject
        val defaults = DIFF_DEFAULTS
        return (now.keys + before.keys)
            .filter { it != "settings" && it != "recentLocations" }
            .sorted()
            .mapNotNull { key ->
                val newValue = now[key] ?: JsonNull
                val oldValue = before[key] ?: JsonNull
                if (newValue == oldValue) return@mapNotNull null
                ConfigFieldChange(
                    name = key,
                    old = oldValue.toString(),
                    new = newValue.toString(),
                    nulled = oldValue != JsonNull && newValue == JsonNull,
                    toDefault = newValue != JsonNull && newValue == defaults[key],
                )
            } + listOfNotNull(
                ConfigFieldChange(
                    "recentLocations.size", other.recentLocations.size.toString(), recentLocations.size.toString(),
                    nulled = recentLocations.isEmpty(),
                    toDefault = false,
                ).takeIf { recentLocations.size != other.recentLocations.size },
            )
    }
}

/**
 * One changed top-level config field. [nulled] = it had a value and now has none; [toDefault] = it
 * is back at its default (normal for one field — returning to today resets `dateOffset`).
 */
internal data class ConfigFieldChange(
    val name: String,
    val old: String,
    val new: String,
    val nulled: Boolean,
    val toDefault: Boolean,
) {
    override fun toString(): String = "$name: $old -> $new"
}

/**
 * The fields a change set LOST: any nulled field, plus every reset-to-default field when
 * [WHOLE_OBJECT_RESET_MIN] or more reset at once — the signature of a writer that built the whole
 * config from defaults (the 2026-11-21 picker save reset geometry, zoom and view mode together).
 */
internal fun List<ConfigFieldChange>.lostFields(): List<ConfigFieldChange> {
    val resets = filter { it.toDefault }
    return filter { it.nulled || (it.toDefault && resets.size >= WHOLE_OBJECT_RESET_MIN) }
}

internal const val WHOLE_OBJECT_RESET_MIN = 3

private val DIFF_JSON = Json { encodeDefaults = true }
private val DIFF_DEFAULTS by lazy {
    DIFF_JSON.encodeToJsonElement(DesktopConfig.serializer(), DesktopConfig(lat = 0.0, lon = 0.0, label = "")).jsonObject
}

/**
 * The `CONFIG_LOAD_DIFF` line for a config re-read from disk against the one held before, or null
 * when nothing changed. The daemon is the only reader that re-reads, so this is where a writer that
 * bypassed the UI's save path (another process, a hand edit, a torn write) shows up. [warn] when
 * any field was lost.
 */
internal data class ConfigLoadDiff(val message: String, val warn: Boolean)

internal fun configLoadDiff(reader: String, previous: DesktopConfig?, loaded: DesktopConfig): ConfigLoadDiff? {
    if (previous == null) return null
    val top = loaded.topLevelDiffFrom(previous)
    val settings = loaded.settingsDiffFrom(previous)
    if (top.isEmpty() && settings.isEmpty()) return null
    val lost = top.lostFields()
    val message = buildString {
        append("reader=$reader")
        if (lost.isNotEmpty()) append(" lost=${lost.joinToString(",") { it.name }}")
        if (top.isNotEmpty()) append(" fields: ${top.joinToString(", ")}")
        if (settings.isNotEmpty()) append(" settings: ${settings.joinToString(", ")}")
    }
    return ConfigLoadDiff(message, warn = lost.isNotEmpty())
}

/**
 * Merges a save from a non-settings writer onto the latest persisted config.
 *
 * `DesktopConfig` is written whole by several windows, and the popup / observations / history
 * windows compute their updates from their own `config` snapshot — which can lag the persisted
 * config — while the location picker builds a config with *default* settings fields. Saving any of
 * those verbatim clobbers settings-owned fields (the reported "Hourly Zoom reverted to 6h" bug).
 *
 * This keeps every non-settings field from [draft] (popup geometry/zoom/pan/view mode, obs/history
 * window bounds, lat/lon/label) while taking every settings field from [persisted].
 * [allowWeatherSourceChange] re-admits the one settings field other writers legitimately change:
 * the popup header toggles the active source, and the location picker chooses a per-region default
 * (NWS for the US, Open-Meteo elsewhere).
 * [allowActualsProvidersChange] allows the Current Observations window to change per-source actuals choices.
 */
internal fun mergeNonSettingsSave(
    persisted: DesktopConfig,
    draft: DesktopConfig,
    allowWeatherSourceChange: Boolean,
    allowActualsProvidersChange: Boolean = false,
    allowVisibleSourcesChange: Boolean = false,
): DesktopConfig {
    var settings = persisted.settings
    if (allowWeatherSourceChange) {
        settings = settings.copy(weatherSource = draft.settings.weatherSource)
    }
    if (allowActualsProvidersChange) {
        settings = settings.copy(actualsProviders = draft.settings.actualsProviders)
    }
    if (allowVisibleSourcesChange) {
        settings = settings.copy(visibleSources = draft.settings.visibleSources)
    }
    return draft.copy(settings = settings)
}

/** Pure result of applying one source-tagged whole-config save to the latest state. */
internal data class DesktopConfigSaveResolution(
    val config: DesktopConfig,
    val settingsChanges: List<String>,
    val mergedAwaySettings: List<String>,
    val zoomFactorBeforeResnap: Float?,
    /** Non-settings fields this save changes against the persisted config ([DesktopConfig.topLevelDiffFrom]). */
    val topLevelChanges: List<ConfigFieldChange> = emptyList(),
)

/**
 * Resolves the source-specific save policy without performing disk, daemon, or logging effects.
 * Keeping this here makes [DesktopConfig] the single owner of whole-object writer reconciliation.
 */
internal fun resolveDesktopConfigSave(
    persisted: DesktopConfig?,
    draft: DesktopConfig,
    source: String,
): DesktopConfigSaveResolution {
    var effective = if (persisted != null && source in DesktopLocationChangeFeedback.LOCATION_SOURCES) {
        // The picker builds a whole config from defaults (`ResolvedLocation.toConfig()`); only the
        // location is its to change. Taking the rest of its draft wiped the window geometry, zoom and
        // view mode on every move (2026-11-21, plans/261121-desktop-location-change-freshness-and-config-clobber.md).
        // The Settings toggle is held to the same fields, plus its own "last pressed" stamp.
        persisted.copy(
            lat = draft.lat,
            lon = draft.lon,
            label = draft.label,
            recentLocations = draft.recentLocations,
            locationToggleUsedAtMs = draft.locationToggleUsedAtMs ?: persisted.locationToggleUsedAtMs,
        )
    } else if (persisted != null && source !in SETTINGS_SAVE_SOURCES) {
        mergeNonSettingsSave(
            persisted = persisted,
            draft = draft,
            // Not the location picker: a location never rewrites the user's selected source. One
            // that cannot serve the new site is replaced at read time ([displaySource]) and comes
            // back when the location does.
            allowWeatherSourceChange = source == "popup" || source in ConfigSaveSource.SOURCE_SWITCHES,
            allowActualsProvidersChange = source == ConfigSaveSource.CURRENT_OBSERVATIONS_WINDOW || source == "observations",
            allowVisibleSourcesChange = source == ConfigSaveSource.COMPARISON_SOURCE_ORDER,
        )
    } else {
        draft
    }
    val beforeResnap = effective
    if (persisted != null) effective = resnapNarrowZoomAfterSpanChange(persisted, effective)

    return DesktopConfigSaveResolution(
        config = effective,
        settingsChanges = persisted?.let(effective::settingsDiffFrom).orEmpty(),
        mergedAwaySettings = draft.settingsDiffFrom(effective),
        zoomFactorBeforeResnap = beforeResnap.zoomFactor.takeIf { it != effective.zoomFactor },
        topLevelChanges = persisted?.let(effective::topLevelDiffFrom).orEmpty(),
    )
}

/**
 * The effects of one config save, in the order a user action needs them: [save] config.json, then
 * [signalDaemon] (`.config-changed`), and only then hand the app_logs breadcrumbs ([logRows], message to
 * level) to [logExecutor]. An insert ahead of the save waited out the 5 s busy timeout behind another
 * process's write lock on the UI thread, and the daemon never heard of the switch until it ended
 * (2026-10-29, plans/261029-shared-source-switch-runner.md).
 */
internal fun commitDesktopConfigSave(
    save: () -> Unit,
    signalDaemon: () -> Unit,
    logRows: List<Pair<String, String>>,
    logExecutor: java.util.concurrent.Executor,
    log: (message: String, level: String) -> Unit,
) {
    save()
    signalDaemon()
    if (logRows.isNotEmpty()) logExecutor.execute { logRows.forEach { (message, level) -> log(message, level) } }
}

/** Persists a pending Settings draft without rewinding newer popup-owned fields. */
internal fun flushSettingsDraft(
    persistedConfig: DesktopConfig?,
    draft: DesktopConfig?,
    onSave: (DesktopConfig) -> Unit,
) {
    if (draft == null) return
    if (persistedConfig == null) {
        onSave(draft)
        return
    }
    val merged = persistedConfig.withSettingsFrom(draft)
    if (merged != persistedConfig) onSave(merged)
}

/** Re-snaps an active NARROW zoom when its configured span changes. */
internal fun resnapNarrowZoomAfterSpanChange(prev: DesktopConfig, next: DesktopConfig): DesktopConfig {
    if (prev.settings.narrowZoomSpanHours == next.settings.narrowZoomSpanHours) return next
    val currentStage = ZoomStage.nearestByTotalSpan(
        DesktopGraphUtils.totalSpanHoursFor(prev.zoomFactor),
        prev.settings.narrowZoomSpanHours,
    )
    if (currentStage != ZoomStage.NARROW) return next
    val newFactor = DesktopGraphUtils.zoomFactorForStage(ZoomStage.NARROW, next.settings.narrowZoomSpanHours)
    return if (newFactor == next.zoomFactor) next else next.copy(zoomFactor = newFactor)
}

private val SETTINGS_SAVE_SOURCES = setOf("settings", "settings-close")

/**
 * Save labels for a data window's source-pill switch (plans/261119-sync-data-screen-sources-with-main.md).
 * They are the only saves from those windows that may change `weatherSource`: the windows' other
 * saves (bounds, sort, actuals picker) carry a config snapshot that can lag the persisted one, and
 * must never put an old source back. Until 2026-11-19 the pills saved under the window labels, so
 * [mergeNonSettingsSave] dropped the switch ("merged-away-stale-settings weatherSource").
 */
internal object ConfigSaveSource {
    /** The Forecast Comparison window's own saves (bounds, sort): never the source or API order. */
    const val COMPARISON_WINDOW = "history-window"
    const val COMPARISON_SOURCE_SWITCH = "history-source-switch"
    /** Forecast Comparison's "Set API order" button: updates `visibleSources` only. */
    const val COMPARISON_SOURCE_ORDER = "history-source-order"
    /** The Current Observations window's own saves (bounds, tab, actuals picker): never the source. */
    const val CURRENT_OBSERVATIONS_WINDOW = "observations-window"
    const val CURRENT_OBSERVATIONS_SOURCE_SWITCH = "observations-source-switch"
    val SOURCE_SWITCHES = setOf(COMPARISON_SOURCE_SWITCH, CURRENT_OBSERVATIONS_SOURCE_SWITCH)
}

/**
 * A data window's save channels, each already labelled for [resolveDesktopConfigSave]: [window]
 * for the window's own fields, [sourceSwitch] for its source pill, and [sourceOrder] for Forecast
 * Comparison's "Set API order" button. Built once by [forForecastComparison] /
 * [forStations] for both the app and the tests, and handed down whole, so no layer between
 * `DesktopUiApplication` and the pill can pair a callback with the wrong label (2026-11-19: the pill
 * was wired to the window's label and every switch was merged away).
 */
internal class DataWindowSaves(
    val window: (DesktopConfig) -> Unit,
    val sourceSwitch: (DesktopConfig) -> Unit,
    val sourceOrder: (DesktopConfig) -> Unit = {},
) {
    companion object {
        /** Saves nothing: previews and tests that do not save. */
        val NONE = DataWindowSaves({}, {}, {})

        /** Forecast Comparison; [save] is `saveConfigAndNotify(config, label)`. */
        fun forForecastComparison(save: (DesktopConfig, String) -> Unit) = DataWindowSaves(
            window = { save(it, ConfigSaveSource.COMPARISON_WINDOW) },
            sourceSwitch = { save(it, ConfigSaveSource.COMPARISON_SOURCE_SWITCH) },
            sourceOrder = { save(it, ConfigSaveSource.COMPARISON_SOURCE_ORDER) },
        )

        /** Stations; [save] is `saveConfigAndNotify(config, label)`. */
        fun forStations(save: (DesktopConfig, String) -> Unit) = DataWindowSaves(
            window = { save(it, ConfigSaveSource.CURRENT_OBSERVATIONS_WINDOW) },
            sourceSwitch = { save(it, ConfigSaveSource.CURRENT_OBSERVATIONS_SOURCE_SWITCH) },
        )
    }
}

/** Enabled sources usable at this config's location ([SourceCoverage]); fetches, displays and cycles read this. */
val DesktopConfig.effectiveSources: List<String>
    get() = SourceCoverage.effectiveSources(settings.visibleSources, lat, lon)

/**
 * The source to show: the stored choice when it can serve this location, else the first usable one.
 * The stored `weatherSource` is never rewritten for coverage, so NWS chosen in Mountain View shows
 * Open-Meteo in Warsaw and NWS again back home.
 */
val DesktopConfig.displaySource: String
    get() {
        val usable = effectiveSources
        return settings.weatherSource.takeIf { it in usable } ?: usable.first()
    }

/** See [DesktopSettings.nwsReenabledMigrationDone]. Puts NWS back in front, once. */
internal fun DesktopSettings.withNwsReenabledOnce(): DesktopSettings {
    if (nwsReenabledMigrationDone) return this
    val ids = if (WeatherSource.NWS.id in visibleSources) visibleSources else listOf(WeatherSource.NWS.id) + visibleSources
    return copy(visibleSources = ids, nwsReenabledMigrationDone = true)
}

/**
 * Heals a persisted config whose `zoomFactor` was left at an old NARROW-stage factor when
 * `narrowZoomSpanHours` changed (the pre-resnap bug). The graph renders its window purely from
 * `zoomFactor`, so `narrowZoomSpanHours = 6` with a factor that renders 4 h showed a 4 h view.
 *
 * Precise by design: it only fires when the stored factor is *exactly* the NARROW factor for the
 * span it renders (4..8 h) — i.e. the user clicked into NARROW and the setting was changed out from
 * under it. Continuous wheel positions (arbitrary floats near the narrow band) are left untouched,
 * so a user who deliberately zoomed to, say, 7 h is not yanked to the configured span on restart.
 * The 4..8 span factors are exactly the values `zoomFactorForStage(NARROW, s)` produces for each
 * setting, so exact `Float` equality against a freshly computed factor is stable across the JSON
 * round-trip (shortest-round-trip float encoding).
 */
internal fun repairStaleNarrowZoomFactor(config: DesktopConfig): DesktopConfig {
    val configured = config.settings.narrowZoomSpanHours
    val renderedTotal = DesktopGraphUtils.totalSpanHoursFor(config.zoomFactor)
    if (renderedTotal !in HourlyZoomRules.MIN_NARROW_SPAN_HOURS..HourlyZoomRules.MAX_NARROW_SPAN_HOURS) {
        return config
    }
    if (renderedTotal == configured) return config
    // Only a factor that IS the NARROW factor for its rendered span is a stale click-to-NARROW
    // value; anything else is a continuous zoom position we must not disturb.
    if (config.zoomFactor != DesktopGraphUtils.zoomFactorForStage(ZoomStage.NARROW, renderedTotal)) {
        return config
    }
    return config.copy(
        zoomFactor = DesktopGraphUtils.zoomFactorForStage(ZoomStage.NARROW, configured),
    )
}

class DesktopConfigStore(
    private val configPath: Path = defaultConfigPath(),
    private val json: Json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    },
    private val missingUnitDefault: () -> Boolean = { desktopDefaultUseCelsius() },
) {
    fun load(): DesktopConfig? {
        if (!configPath.exists()) return null
        return runCatching {
            val text = configPath.readText()
            val migrated = migrateLegacyHourlyViewMode(migrateFlatSettingsToNested(text))
            val migratedRoot = json.parseToJsonElement(migrated).jsonObject
            val unitWasExplicit = migratedRoot["settings"]?.jsonObject
                ?.containsKey("useCelsius") == true
            val decodedRaw = json.decodeFromString<DesktopConfig>(migrated)
            val decoded = if (unitWasExplicit) {
                decodedRaw
            } else {
                decodedRaw.copy(settings = decodedRaw.settings.copy(useCelsius = missingUnitDefault()))
            }
            // OWM is no longer pinned last on every load (user's call 2026-10-06): enabling appends
            // it, and the user may move it. See WeatherSourceOrdering.withEnabled.
            var normalizedVisible = WeatherSourceOrdering.sanitizeVisibleIds(decoded.settings.visibleSources)
            val healed = decoded.settings.copy(visibleSources = normalizedVisible).withNwsReenabledOnce()
            normalizedVisible = healed.visibleSources
            val normalizedSource = decoded.settings.weatherSource.takeIf { it in normalizedVisible }
                ?: normalizedVisible.first()
            var normalized = decoded.copy(
                settings = healed.copy(weatherSource = normalizedSource),
            )
            // Heal configs written before the save-time re-snap existed: a stale NARROW factor
            // makes the view render the wrong number of hours for the configured span.
            normalized = repairStaleNarrowZoomFactor(normalized)
            // Re-save when the values changed OR the format was migrated flat → nested, so the
            // file converges to the nested schema instead of re-migrating on every launch.
            if (normalized != decoded || migrated != text || !unitWasExplicit) {
                // load() is a writer too; name it, so a config change with no CONFIG_SAVE is traceable.
                com.weatherwidget.shared.util.Log.i(
                    "DesktopConfigStore",
                    "CONFIG_LOAD_RESAVE normalized=${normalized != decoded} migrated=${migrated != text} " +
                        "unitMaterialized=${!unitWasExplicit}",
                )
                save(normalized)
            }
            normalized
        }.onFailure { e ->
            // A null here reads as "no config": the daemon stops its loops and a fresh UI opens the
            // first-launch picker, whose save starts from defaults. Never silent.
            com.weatherwidget.shared.util.Log.e("DesktopConfigStore", "CONFIG_LOAD_FAIL path=$configPath", e)
        }.getOrNull()
    }

    fun save(config: DesktopConfig) {
        val normalizedVisible = WeatherSourceOrdering.sanitizeVisibleIds(config.settings.visibleSources)
        val normalized = config.copy(
            settings = config.settings.copy(
                weatherSource = config.settings.weatherSource.takeIf { it in normalizedVisible }
                    ?: normalizedVisible.first(),
                visibleSources = normalizedVisible,
            ),
        )
        configPath.parent?.createDirectories()
        // `Json.encodeDefaults=false` is useful for the rest of this human-edited file, but unit
        // choice is process-shared state, not a safe default: the daemon and UI can have different
        // locales. Always materialize this one field so both processes decode the same boolean.
        val encoded = json.encodeToJsonElement(DesktopConfig.serializer(), normalized).jsonObject
        val encodedSettings = encoded["settings"]?.jsonObject
        val explicitSettings = buildJsonObject {
            encodedSettings?.forEach { (key, value) -> put(key, value) }
            put("useCelsius", normalized.settings.useCelsius)
        }
        val explicitConfig = buildJsonObject {
            encoded.forEach { (key, value) -> if (key != "settings") put(key, value) }
            put("settings", explicitSettings)
        }
        configPath.writeText(json.encodeToString(JsonElement.serializer(), explicitConfig))
    }

    /**
     * One-time migration: configs written before Phase 6 stored the settings fields FLAT alongside
     * the other fields. Nest them under `settings` so [DesktopConfig] can decode them. Returns the
     * original text unchanged when it is already nested or has no flat settings keys.
     */
    private fun migrateFlatSettingsToNested(text: String): String {
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return text
        if (root.containsKey("settings")) return text
        val settingsKeys = setOf(
            "weatherSource", "visibleSources", "apiKeys", "narrowZoomSpanHours",
            "multiDayZoomEnabled", "personalStationDiscount", "useCelsius",
            "todayOverlayDelta", "todayOverlayDominantTemp",
        )
        val flatKeys = settingsKeys.filter { root.containsKey(it) }
        if (flatKeys.isEmpty()) return text
        val settings = buildJsonObject {
            flatKeys.forEach { key -> root[key]?.let { put(key, it) } }
        }
        val migrated = buildJsonObject {
            root.forEach { (key, value) -> if (key !in settingsKeys) put(key, value) }
            put("settings", settings)
        }
        return json.encodeToString(JsonElement.serializer(), migrated)
    }

    /**
     * Legacy desktop configs serialized the hourly-temperature graph as `viewMode: "HOURLY"`. The
     * shared [ViewMode] enum renamed that member to `TEMPERATURE`; rewrite the value before decode
     * so old configs neither fail deserialization (unknown enum value) nor load a stale member.
     */
    private fun migrateLegacyHourlyViewMode(text: String): String =
        text.replace(Regex("\"viewMode\"\\s*:\\s*\"HOURLY\""), "\"viewMode\": \"TEMPERATURE\"")

    companion object {
        fun defaultConfigPath(): Path {
            val configHome = System.getenv("XDG_CONFIG_HOME")
                ?.takeIf { it.isNotBlank() }
                ?: "${System.getProperty("user.home")}/.config"
            return Path.of(configHome, "weather-widget", "config.json")
        }
    }
}
