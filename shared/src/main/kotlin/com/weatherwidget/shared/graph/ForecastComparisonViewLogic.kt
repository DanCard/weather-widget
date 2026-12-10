package com.weatherwidget.shared.graph

import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.DailyDayValueResolver
import com.weatherwidget.shared.util.Log
import com.weatherwidget.shared.util.TempUtils
import com.weatherwidget.shared.util.TodayLowSettle
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Source-agnostic view-state logic for the forecast-history screen, shared between Android
 * (`ForecastComparisonActivity`) and desktop (`ForecastComparisonWindow`). Pure functions only — no DB,
 * no platform types — so both UIs make the same decisions about which graph mode and button label
 * to show and how to look up actuals.
 */
object ForecastComparisonViewLogic {
    private const val TAG = "ForecastComparisonViewLogic"

    const val MAX_HISTORY_DAYS_BACK = 395L // 13 months

    /**
     * Local hour from which today's high line is drawn (user, 2026-11-30: "red bar draws after 2 pm and
     * changes if the temperature rises"). Only this screen: the widget's today label keeps
     * [DailyDayValueResolver.ACTUAL_HIGH_CUTOFF_HOUR]. Until that later hour the line is the high so far
     * and trims no forecast points. plans/261130-comparison-today-high-line-from-2pm.md
     */
    const val TODAY_HIGH_LINE_HOUR = 14

    enum class GraphMode { EVOLUTION, ERROR }

    enum class ButtonMode { EVOLUTION, ERROR, TEMPERATURE }

    enum class ActualLookupMode { NONE, SOURCE_SPECIFIC, ANY_SOURCE }

    /** Whether the mode button should launch hourly temperature view rather than toggle graph mode. */
    fun shouldLaunchTemperature(hasDate: Boolean, showTemperatureButton: Boolean): Boolean =
        hasDate && showTemperatureButton

    /** Show the hourly button when viewing today/future without actuals. */
    fun shouldShowTemperatureButton(
        date: LocalDate?,
        hasActualValues: Boolean,
        today: LocalDate = LocalDate.now(),
    ): Boolean = date != null && !date.isBefore(today) && !hasActualValues

    fun resolveButtonMode(showTemperatureButton: Boolean, graphMode: GraphMode): ButtonMode =
        if (showTemperatureButton) ButtonMode.TEMPERATURE
        else if (graphMode == GraphMode.EVOLUTION) ButtonMode.EVOLUTION
        else ButtonMode.ERROR

    /**
     * Resolves the graph-mode button for both platforms: [ButtonMode.EVOLUTION] / [ButtonMode.ERROR]
     * on past days, or [ButtonMode.TEMPERATURE] on today/future without actuals. Desktop has no
     * hourly-launch action on this button, so it hides the button on [ButtonMode.TEMPERATURE].
     */
    fun graphModeButton(
        date: LocalDate?,
        hasApiActuals: Boolean,
        graphMode: GraphMode,
        today: LocalDate = LocalDate.now(),
    ): ButtonMode = resolveButtonMode(shouldShowTemperatureButton(date, hasApiActuals, today), graphMode)

    /** Effective graph mode for [buttonMode]: Error only when the button is in Error mode. */
    fun effectiveGraphMode(buttonMode: ButtonMode): GraphMode =
        if (buttonMode == ButtonMode.ERROR) GraphMode.ERROR else GraphMode.EVOLUTION

    /** Whether to show the today cutoff warning banner above the evolution graphs (today only). */
    fun shouldShowTodayCutoffWarning(
        date: LocalDate,
        today: LocalDate = LocalDate.now(),
    ): Boolean = date == today

    /** Show the rain-chance evolution card only in Evolution mode (not temperature Error mode) and
     * only when at least one snapshot has a resolved day or night rain probability.
     */
    fun shouldShowRainEvolution(isErrorMode: Boolean, hasRainPoints: Boolean): Boolean =
        !isErrorMode && hasRainPoints

    fun resolveActualLookupMode(
        date: LocalDate,
        requestedSource: WeatherSource?,
        today: LocalDate = LocalDate.now(),
    ): ActualLookupMode =
        if (!date.isBefore(today)) {
            ActualLookupMode.NONE
        } else if (requestedSource != null) {
            ActualLookupMode.SOURCE_SPECIFIC
        } else {
            ActualLookupMode.ANY_SOURCE
        }

    /**
     * The "Location actual" lines (daily_history computed blend) for one day, and the extreme times
     * [ForecastEvolutionCutoff.points] uses to drop hindcasts.
     */
    data class LocationActuals(
        val high: Float?,
        val low: Float?,
        val highReachedAt: Long?,
        val lowReachedAt: Long?,
    ) {
        /** Show the "Location actual" legend entry: something is drawn. */
        val hasAny: Boolean get() = high != null || low != null

        companion object {
            val NONE = LocationActuals(null, null, null, null)
        }
    }

    /** Whether [locationActuals] needs today's hourly forecast (for the low's settle look-ahead). */
    fun needsTodayHourly(date: LocalDate, today: LocalDate = LocalDate.now()): Boolean = date == today

    /** One `daily_history` row for the viewed day, as both platforms' DAOs return it. */
    data class LocationActualRow(
        val sourceId: String,
        val locationLat: Double,
        val locationLon: Double,
        val high: Float?,
        val low: Float?,
        val highAt: Long?,
        val lowAt: Long?,
    )

    /**
     * Past day: the source's row, both extremes, final. Future: nothing.
     *
     * Today, the source's row supplies each side once it settles, so its line appears when the
     * widget's today column stops printing the forecast (user, 2026-10-13 and 2026-10-31):
     * - **Low:** once [TodayLowSettle] settles it.
     * - **High:** from [TODAY_HIGH_LINE_HOUR] (2pm), the stored high so far, so the line rises with it.
     *
     * A settled extreme's time is final, so it also drops later hindcasts, as on a past day. The high
     * counts as settled only from [DailyDayValueResolver.isHighSettled] (5pm): before that a later
     * forecast may still be right about a higher high, so [LocationActuals.highReachedAt] stays null.
     *
     * Another source's row is never used: rows far behind belong to inactive sources, and this
     * screen only shows visible ones. See plans/261031-history-of-forecasts-today-high-line.md.
     *
     * [rows] are the day's rows at or near the location; they are collapsed to the nearest site
     * here. [todayHourly] is the source's (plus `GENERIC_GAP`) hourly forecast for
     * today; empty otherwise.
     */
    fun <T> locationActuals(
        date: LocalDate,
        now: LocalDateTime,
        zone: ZoneId,
        lat: Double,
        lon: Double,
        sourceId: String?,
        rows: List<LocationActualRow>,
        todayHourly: List<T>,
        epochMs: (T) -> Long,
        temperature: (T) -> Float,
    ): LocationActuals {
        val today = now.toLocalDate()
        if (date.isAfter(today)) return LocationActuals.NONE

        val site = LocationMatch.selectNearestSite(rows, lat, lon, { it.locationLat }, { it.locationLon })
        val own = site.filter { it.sourceId == sourceId }
            .minByOrNull { TempUtils.distanceSq(it.locationLat, it.locationLon, lat, lon) }
        if (date.isBefore(today)) return LocationActuals(own?.high, own?.low, own?.highAt, own?.lowAt)

        val highRow = own?.takeIf { it.high != null && now.hour >= TODAY_HIGH_LINE_HOUR }
        val highTrims = DailyDayValueResolver.isHighSettled(now.hour)
        val lowRow = own?.takeIf {
            it.low != null && TodayLowSettle.decide(now, lat, lon, zone, it.low, todayHourly, epochMs, temperature).settled
        }
        logTodayOnChange(today, sourceId, highRow, lowRow, highTrims)
        return LocationActuals(highRow?.high, lowRow?.low, highRow?.highAt?.takeIf { highTrims }, lowRow?.lowAt)
    }

    /**
     * Today's next local time at which [locationActuals]' high decision changes — [TODAY_HIGH_LINE_HOUR]
     * (line appears), then [DailyDayValueResolver.ACTUAL_HIGH_CUTOFF_HOUR] (trimming starts) — or null
     * when neither is still ahead or [date] isn't today. The screen reloads then: it decides only on load.
     */
    fun nextTodayHighBoundary(date: LocalDate, now: LocalDateTime): LocalDateTime? {
        if (date != now.toLocalDate()) return null
        return listOf(TODAY_HIGH_LINE_HOUR, DailyDayValueResolver.ACTUAL_HIGH_CUTOFF_HOUR)
            .map { date.atTime(it, 0) }
            .firstOrNull { it.isAfter(now) }
    }

    /** Both platforms, when a screen reloads at [nextTodayHighBoundary]'s time. */
    fun logTodayBoundaryReload(boundary: LocalDateTime) {
        Log.i(TAG, "HISTORY_TODAY_BOUNDARY_RELOAD at=${boundary.toLocalTime()}")
    }

    @Volatile private var lastTodayLog: String? = null

    /** One line per change of decision: the screen reloads often and would otherwise repeat it. */
    private fun logTodayOnChange(
        today: LocalDate,
        sourceId: String?,
        highRow: LocationActualRow?,
        lowRow: LocationActualRow?,
        highTrims: Boolean,
    ) {
        val line = "HISTORY_TODAY_ACTUALS date=$today source=$sourceId high=${highRow?.high} " +
            "highAt=${highRow?.highAt} trim=$highTrims low=${lowRow?.low} lowAt=${lowRow?.lowAt}"
        if (line == lastTodayLog) return
        lastTodayLog = line
        Log.i(TAG, line)
    }

    /** One high/low pair for the footer card. */
    data class ActualPair(val high: Float, val low: Float)

    /** Which actuals UI the screen shows. One decision for Android and desktop. */
    data class ActualsDisplay(
        val showApiActualLegend: Boolean,
        val showLocationActualLegend: Boolean,
        /** Null hides the row. Past days only: today's values appear as graph labels. */
        val apiFooter: ActualPair?,
        val locationFooter: ActualPair?,
        /** The error graph compares a finished day, so today never qualifies, even after 5pm. */
        val errorGraphAvailable: Boolean,
    ) {
        val showFooterCard: Boolean get() = apiFooter != null || locationFooter != null
    }

    fun actualsDisplay(
        isPast: Boolean,
        apiHigh: Float?,
        apiLow: Float?,
        locationActuals: LocationActuals,
    ): ActualsDisplay {
        fun pair(high: Float?, low: Float?) = if (isPast && high != null && low != null) ActualPair(high, low) else null
        val apiFooter = pair(apiHigh, apiLow)
        val locationFooter = pair(locationActuals.high, locationActuals.low)
        return ActualsDisplay(
            showApiActualLegend = isPast,
            showLocationActualLegend = isPast || locationActuals.hasAny,
            apiFooter = apiFooter,
            locationFooter = locationFooter,
            errorGraphAvailable = apiFooter != null || locationFooter != null,
        )
    }

    fun normalizeSource(rawSource: String?): WeatherSource? =
        WeatherSource.fromDisplaySourceOrNull(rawSource)

    /**
     * Whether the screen must reload because Settings added, removed or reordered sources since its
     * last load. A removed source writes nothing, so the stored-data reloads never fire for it, and an
     * added one fires only once its first fetch lands. Null [loaded] = no load yet (the screen runs its own).
     */
    fun sourcesChangedSinceLoad(loaded: List<WeatherSource>?, current: List<WeatherSource>): Boolean =
        loaded != null && loaded != current

    /** The source to keep viewing once the enabled list is [visible]: [current] while still enabled, else the first. */
    fun sourceForList(current: WeatherSource?, visible: List<WeatherSource>): WeatherSource? =
        current?.takeIf { it in visible } ?: visible.firstOrNull()

    /** Both platforms, one sparse line when [sourcesChangedSinceLoad] reloads the screen. */
    fun logSourcesChangedReload(loaded: List<WeatherSource>, current: List<WeatherSource>) {
        Log.i(
            TAG,
            "HISTORY_SOURCES_CHANGED_RELOAD from=${loaded.joinToString(",") { it.id }} " +
                "to=${current.joinToString(",") { it.id }}",
        )
    }

    /**
     * Format a directional bias for the accuracy summary (warmer actual → forecast ran "low").
     *
     * @param formatSuffix called with the formatted bias value (e.g. "1.2°") and whether the
     *   forecast ran low; returns the full suffix string. Defaults to English " (1.2° low)".
     *   Android callers pass a lambda that resolves `R.string.bias_low_suffix` /
     *   `R.string.bias_high_suffix` for localization.
     */
    fun formatBias(
        bias: Double,
        useCelsius: Boolean,
        formatSuffix: (biasValue: String, isLow: Boolean) -> String =
            { v, low -> " ($v ${if (low) "low" else "high"})" },
    ): String {
        val displayBias = TempUtils.displayDelta(bias, useCelsius)
        val absBias = kotlin.math.abs(displayBias)
        val threshold = TempUtils.displayDelta(0.5, useCelsius)
        if (absBias < threshold) return ""
        val biasValue = "%.1f°".format(absBias)
        return formatSuffix(biasValue, displayBias > 0)
    }
}
