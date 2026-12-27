package com.weatherwidget.shared.util

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.fog.ActiveFogLift
import com.weatherwidget.shared.observations.RainNow
import com.weatherwidget.shared.settings.DisplaySettings
import com.weatherwidget.widget.CurrentTemperatureResolver
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.abs

/**
 * What the header row shows — icon, current temp, delta from yesterday, rain chance, source label —
 * for Android's daily and hourly headers and desktop's, from one rule. Width fitting and layout stay
 * per platform; nothing here measures text. Each platform used to pick these inputs itself, and every
 * desktop header bug was a different input fed to the same helper (an NWS station's "CLR" for the
 * icon, …): `plans/261021-header-shared-content-audit.md`. The rain % reads from now in every view
 * (`plans/261119-header-rain-constant-across-views.md`).
 */
object HeaderContent {
    const val LOG_TAG = "HEADER_CONTENT"


    /** The view whose header is drawn; the hourly views differ only in the delta rule. */
    enum class View {
        DAILY, TEMPERATURE, PRECIPITATION, CLOUD_COVER;

        val isHourly: Boolean get() = this != DAILY
    }

    /** A delta from yesterday smaller than this (°F) is noise and is not shown. */
    const val DELTA_VISIBILITY_THRESHOLD = 0.1f

    /** Today's daily row, for the icon when the displayed source has no hourly row for the hour. */
    data class DailyFallback(
        val sourceId: String,
        val nativeToken: String?,
        val condition: String?,
        val precipProbability: Int?,
    )

    data class Content(
        /** Null in an hourly view whose source has no row for this hour: no icon is drawn. */
        val iconName: String?,
        /** True when [iconName] is one of the active rain-now dot icons (`rainNow != null`). */
        val isRainingNow: Boolean = false,
        /** "62.7°", or null with no current temp. */
        val tempText: String?,
        /** "+2.9" in display units, or null when hidden. */
        val deltaText: String?,
        /** The rain chance shown, or null when hidden. */
        val precipProbability: Int?,
        /** The rain chance before the 0 % rule (Android's daily renderers read it). */
        val computedPrecipProbability: Int?,
        /** "85%", plus the nowcast in the daily view ("85% 14:15–"); null when hidden. */
        val precipText: String?,
        /** Multiplier on the platform's base rain-text size; null when hidden. */
        val precipFontScale: Float?,
        /** Bare source short name ("NWS", "Meteo", "Google") in every view and pan. */
        val sourceLabel: String,
        /** Compact header date ("Tue 8", "Wed 9") for the slot left of the action buttons. */
        val dateText: String,
        /** Active dense-fog lift tag ("Fog lift 11a") while observed dense fog is active; null otherwise. */
        val fogLiftText: String? = null,
    )

    @Suppress("LongParameterList")
    fun build(
        view: View,
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        dailyFallback: DailyFallback?,
        fallbackDailyPrecip: Int?,
        currentTemp: Float?,
        isStaleEstimate: Boolean,
        numColumns: Int,
        deltaFromYesterday: Float?,
        now: LocalDateTime,
        /** The hourly view's panned centre hour; ignored by the daily view. */
        centerTime: LocalDateTime,
        lat: Double,
        lon: Double,
        useCelsius: Boolean,
        widthDp: Int,
        /**
         * Rain falling now ([RainNow.resolve]): the icon becomes the rain-now dots in every view.
         * Required, so a header that forgets it does not compile.
         */
        rainNow: RainNow.Now?,
        /** Rows for the icon when they differ from [hourly] (Android's current-temp series). */
        iconHourly: List<HourlyForecast> = hourly,
        /**
         * The source to name, when it is not the one [displaySourceId]'s data came from: desktop's
         * label moves on the click, the rest when that source's data arrives.
         */
        labelSourceId: String = displaySourceId,
        /** Forward window (hours, clamped to [DisplaySettings.HEADER_RAIN_LOOKAHEAD]) scanned for rain %. */
        rainLookaheadHours: Int = DisplaySettings.HEADER_RAIN_LOOKAHEAD.default,
        /**
         * Rows the rain % reads, when they differ from [hourly]: Android's now-centred rows
         * ([nowRowsWindowMs]), the same ones its current temp reads, so a view's panned graph window
         * cannot change the %.
         */
        precipHourly: List<HourlyForecast> = hourly,
        zone: ZoneId = ZoneId.systemDefault(),
        /** Active dense-fog lift or upcoming dense-fog start ([ActiveFogLift.resolve]); null otherwise. */
        activeFogLift: ActiveFogLift.Lift? = null,
        /** Localized lift prefix for [fogLiftText] (Android passes `R.string.header_fog_word`, desktop passes `"Fog lift"`). */
        fogWord: String? = null,
        /** Localized upcoming-start prefix for [fogLiftText] (Android passes `R.string.source_compare_col_fog`, desktop passes `"Fog"`). */
        fogStartWord: String? = null,
        /** Live observed dense fog (`<= ¼ SM FG` at nearest fresh station): upgrades icon to `ic_weather_fog_dense` when not raining now. */
        observedDenseFog: Boolean = false,
        /** Live blended observed cloud cover (0–100 %, [com.weatherwidget.shared.actuals.MetarCloudBlender.latestObservedCloudCover]): acts as a cloudiness floor for sky/chance-rain icons. */
        observedCloudCover: Int? = null,
    ): Content {
        val precip = precipitation(precipHourly, displaySourceId, fallbackDailyPrecip, now, rainLookaheadHours)
        val precipText = precip.probability?.let { "$it%" }
        val fogLiftText = activeFogLift?.let { lift ->
            val prefix = when (lift.kind) {
                ActiveFogLift.Kind.LIFT -> fogWord
                ActiveFogLift.Kind.START -> fogStartWord
            }
            prefix?.takeIf { it.isNotBlank() }?.let {
                ActiveFogLift.formatHeaderLabel(lift, fogWord = it, fogStartWord = it, zone = zone)
            }
        }
        return Content(
            iconName = rainNowIcon(rainNow)
                ?: WeatherConditionResolver.IC_FOG_DENSE.takeIf { observedDenseFog }
                ?: iconName(view, iconHourly, displaySourceId, dailyFallback, now, lat, lon, zone, observedCloudCover),
            isRainingNow = rainNow != null,
            tempText = currentTemp?.let {
                CurrentTemperatureResolver.formatDisplayTemperature(it, numColumns, isStaleEstimate, useCelsius)
            },
            deltaText = deltaText(view, currentTemp, deltaFromYesterday, useCelsius),
            precipProbability = precip.probability,
            computedPrecipProbability = precip.computed,
            precipText = precipText,
            precipFontScale = precip.probability?.let(DailyRainLabels::headerPrecipFontScale),
            sourceLabel = sourceLabel(labelSourceId),
            dateText = HeaderFormatter.headerDate(view, now, centerTime),
            fogLiftText = fogLiftText,
        )
    }

    /** The [LOG_TAG] line, both platforms: what the header shows, and the source its data came from. */
    fun logLine(dataSourceId: String, view: View, content: Content): String =
        "source=$dataSourceId view=$view icon=${content.iconName} temp=${content.tempText} " +
            "delta=${content.deltaText} precip=${content.precipText} fog=${content.fogLiftText} date=${content.dateText} label=${content.sourceLabel}"

    /** Bare short display name ("NWS", "Meteo", "Google") across every view and pan. */
    fun sourceLabel(sourceId: String): String = WeatherSource.fromId(sourceId).shortDisplayName

    /** A rain % as [build] would show it: its text and font-size multiplier. */
    data class PrecipLabel(val text: String, val fontScale: Float)

    /** 1 h back covers the current hour; +1 h past the lookahead covers end-hour interpolation. */
    const val PRECIP_RESERVE_LOOKBACK_HOURS = 1L
    const val PRECIP_RESERVE_LOOKAHEAD_HOURS = PrecipProbabilityCalculator.VISIBLE_LOOKAHEAD_HOURS + 1L

    /**
     * Epoch-ms range [precipLabels] needs across all sources. Both Android (`HeaderWidthChecker`)
     * and desktop (`DesktopWeatherRepository`) query `allSourcesHourly` over this window instead of
     * scanning weeks of history.
     */
    fun precipReserveWindowMs(
        now: LocalDateTime,
        zone: ZoneId = ZoneId.systemDefault(),
        lookaheadHours: Int = DisplaySettings.HEADER_RAIN_LOOKAHEAD.default,
    ): LongRange {
        val clampedLookahead = DisplaySettings.HEADER_RAIN_LOOKAHEAD.clamp(lookaheadHours).toLong()
        val fromMs = now.minusHours(PRECIP_RESERVE_LOOKBACK_HOURS).atZone(zone).toInstant().toEpochMilli()
        val toMs = now.plusHours(clampedLookahead + 1L).atZone(zone).toInstant().toEpochMilli()
        return fromMs..toMs
    }

    /**
     * The now-centred rows every header reads, on Android: the current-temp resolution window
     * ([CurrentTemperatureResolver.resolutionWindowMs]) stretched forward to cover the longest rain
     * lookahead ([precipReserveWindowMs] at [DisplaySettings.HEADER_RAIN_LOOKAHEAD] max). The current
     * temp cuts these back to its own window; the rain % scans forward from now. One read, so the
     * temp and the rain % come from the same rows in every view.
     */
    fun nowRowsWindowMs(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): LongRange {
        val resolution = CurrentTemperatureResolver.resolutionWindowMs(nowMs, zone)
        val nowLocal = java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDateTime()
        val rain = precipReserveWindowMs(nowLocal, zone, DisplaySettings.HEADER_RAIN_LOOKAHEAD.max)
        return minOf(resolution.first, rain.first)..maxOf(resolution.last, rain.last)
    }

    /**
     * The rain % [build] would show for each of [sourceIds] (null where hidden), by the same rule,
     * so a header can reserve room for the widest and a source tap does not move what sits beside
     * it (user, 2026-10-26). No daily fallback: [hourly] holds every source's live rows.
     */
    fun precipLabels(
        hourly: List<HourlyForecast>,
        sourceIds: List<String>,
        now: LocalDateTime,
        rainLookaheadHours: Int = DisplaySettings.HEADER_RAIN_LOOKAHEAD.default,
    ): Map<String, PrecipLabel?> = sourceIds.associateWith { sourceId ->
        precipitation(hourly, sourceId, null, now, rainLookaheadHours).probability?.let {
            PrecipLabel(text = "$it%", fontScale = DailyRainLabels.headerPrecipFontScale(it))
        }
    }

    /**
     * The rain % [build] computes for [sourceId] (before the header hides 0 %), by the same rule; the
     * Forecast Comparison "All sources" Now column reads it so the two cannot drift
     * (plans/261120-all-sources-header-rain-column.md). No daily fallback.
     */
    fun headerRainProbability(
        hourly: List<HourlyForecast>,
        sourceId: String,
        now: LocalDateTime,
        rainLookaheadHours: Int = DisplaySettings.HEADER_RAIN_LOOKAHEAD.default,
    ): Int? = precipitation(hourly, sourceId, null, now, rainLookaheadHours).computed

    /**
     * The displayed source's coming hour (daily) or this hour (hourly views, with twilight); see
     * [HeaderConditionIcon]. With no such row the daily view draws today's daily row
     * ([DailyIconName]); an hourly view draws no icon rather than a "?" or another source's guess.
     */
    fun iconName(
        view: View,
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        dailyFallback: DailyFallback?,
        now: LocalDateTime,
        lat: Double,
        lon: Double,
        zone: ZoneId = ZoneId.systemDefault(),
        observedCloudCover: Int? = null,
    ): String? {
        val row = HeaderConditionIcon.pickRow(hourly, displaySourceId, now, preferNextHour = !view.isHourly, zone = zone)
        if (row != null) {
            return HeaderConditionIcon.iconName(
                row = row,
                now = now,
                lat = lat,
                lon = lon,
                withTwilight = view.isHourly,
                observedCloudCover = observedCloudCover,
            )
        }
        if (view.isHourly) return null
        val daily = dailyFallback ?: return WeatherConditionResolver.IC_UNKNOWN
        val resolved = DailyIconName.resolve(
            sourceId = daily.sourceId,
            nativeToken = daily.nativeToken,
            condition = daily.condition,
            precipProbability = daily.precipProbability,
            targetDate = now.toLocalDate(),
            now = now,
            latitude = lat,
            longitude = lon,
        )
        val isNight = com.weatherwidget.util.SunPositionUtils.getSunInfoOrUnknown(now, lat, lon).isNight
        return HeaderConditionIcon.applyObservedCloudFloor(resolved, observedCloudCover, isNight)
    }

    /** The rain-now teardrops for [now]'s drop count; null when it is not raining now (the forecast icon applies). */
    fun rainNowIcon(now: RainNow.Now?): String? = now?.let { WeatherConditionResolver.rainNowIconName(it.drops) }

    /** Shown in the daily and temperature headers only; the precip and cloud views have no delta. */
    fun deltaText(view: View, currentTemp: Float?, deltaFromYesterday: Float?, useCelsius: Boolean): String? {
        if (view == View.PRECIPITATION || view == View.CLOUD_COVER) return null
        if (currentTemp == null || deltaFromYesterday == null || abs(deltaFromYesterday) < DELTA_VISIBILITY_THRESHOLD) return null
        return String.format("%+.1f", if (useCelsius) deltaFromYesterday / 1.8f else deltaFromYesterday)
    }

    private data class Precip(val probability: Int?, val computed: Int?)

    /**
     * The next [rainLookaheadHours] h from now, in every view: panning or switching views never
     * changes it (user, 2026-11-19: "simpler if it stayed constant to what is shown in daily forecast
     * view"; plans/261119-header-rain-constant-across-views.md). Hidden at 0 % in every view (user,
     * 2026-11-04: the precip view's "0%" should print nothing).
     */
    private fun precipitation(
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        fallbackDailyPrecip: Int?,
        now: LocalDateTime,
        rainLookaheadHours: Int,
    ): Precip {
        val lookahead = DisplaySettings.HEADER_RAIN_LOOKAHEAD.clamp(rainLookaheadHours).toLong()
        val probability = PrecipProbabilityCalculator.maxPrecipProbabilityWithin(
            lookaheadHours = lookahead,
            hourlyForecasts = hourly,
            displaySourceId = displaySourceId,
            fallbackSourceId = WeatherSource.GENERIC_GAP.id,
            fallbackDailyProbability = fallbackDailyPrecip,
            referenceTime = now,
        )
        val shown = probability?.takeIf { it > 0 }
        return Precip(shown, probability)
    }
}
