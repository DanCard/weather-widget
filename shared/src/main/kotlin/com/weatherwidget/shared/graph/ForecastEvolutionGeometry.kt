package com.weatherwidget.shared.graph

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.CombinedRainChance
import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.shared.util.HourLabelFormatter
import com.weatherwidget.shared.util.TempUtils
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Platform-agnostic geometry + data-prep for the "forecast evolution" history graph (how the
 * forecast for one target day changed across successive fetches/days-ahead).
 *
 * The Android widget draws these primitives with `android.graphics.Canvas`
 * (`ForecastEvolutionRenderer`); the desktop app draws the same primitives with Compose
 * `DrawScope` (`ForecastComparisonWindow`). Keeping bucketing, axis math, the time axis, and the
 * label formatters here guarantees the two surfaces agree.
 */
object ForecastEvolutionGeometry {
    const val SNAPSHOT_BUCKET_HOURS = 4L
    const val MILLIS_PER_HOUR = 60L * 60L * 1000L
    /** Trailing fetch window for rain-chance evolution: trims long-range 8–15 d flat/noisy tails. */
    const val RAIN_EVOLUTION_WINDOW_DAYS = 7L
    const val RAIN_EVOLUTION_WINDOW_MS = RAIN_EVOLUTION_WINDOW_DAYS * 24L * MILLIS_PER_HOUR

    private val TIME_FORMATTER = DateTimeFormatter.ofPattern("h:mm a", Locale.getDefault())
    private val DATETIME_FORMATTER = DateTimeFormatter.ofPattern("M/d h a", Locale.getDefault())

    /** Fixed 0%–100% scale for the rain-chance evolution graph (25% grid steps). */
    val RAIN_CHANCE_AXIS = AxisScale(
        niceMin = 0f,
        niceMax = 100f,
        tickInterval = 25f,
        ticks = listOf(0f, 25f, 50f, 75f, 100f),
    )

    /** A single stored forecast snapshot for the target day. */
    data class EvolutionPoint(
        val forecastDate: String,
        val fetchedAt: Long,
        val daysAhead: Int,
        val highTemp: Float?,
        val lowTemp: Float?,
        val source: WeatherSource,
        val dayRainChance: Int? = null,
        val nightRainChance: Int? = null,
    )

    /** Bucketized Day (8am–8pm) and Night (8pm–8am) rain-chance series for one target day. */
    data class RainSeries(
        val day: List<EvolutionPoint>,
        val night: List<EvolutionPoint>,
    ) {
        val hasAny: Boolean get() = day.isNotEmpty() || night.isNotEmpty()
        val allTimestamps: List<Long> get() = (day.map { it.fetchedAt } + night.map { it.fetchedAt }).sorted()
    }

    /**
     * Resolves one stored forecast row's displayed Day (8am–8pm) and Night (8pm–8am) rain
     * probabilities using the same precedence and [CombinedRainChance] rule as the daily widget
     * and "All sources" table (`DailyRainLabels.resolveLiveDayNightChance`), falling back to
     * `daytimePrecipProbability` / `precipProbability` when hourly summaries are absent (e.g.
     * far-future rows beyond hourly reach).
     */
    fun resolveRainChances(
        sourceId: String,
        hourlyDayPrecipMax: Int?,
        hourlyNightPrecipMax: Int?,
        hourlyDayPrecipCombined: Int?,
        hourlyNightPrecipCombined: Int?,
        daytimePrecipProbability: Int?,
        nighttimePrecipProbability: Int?,
        precipProbability: Int?,
    ): Pair<Int?, Int?> {
        val dayShown = CombinedRainChance.shown(sourceId, hourlyDayPrecipMax, hourlyDayPrecipCombined)
        val nightShown = CombinedRainChance.shown(sourceId, hourlyNightPrecipMax, hourlyNightPrecipCombined)
        val day = (dayShown ?: daytimePrecipProbability ?: precipProbability)?.coerceIn(0, 100)
        val night = (nightShown ?: nighttimePrecipProbability)?.coerceIn(0, 100)
        return day to night
    }

    /**
     * Bucketized Day and Night rain-chance series, trimmed to the trailing [RAIN_EVOLUTION_WINDOW_DAYS]
     * ending at the newest rain snapshot so medium-range 8–15 d tails don't compress the recent week
     * (while still showing data when inspecting a target day >7 days in the future).
     */
    fun rainSeries(points: List<EvolutionPoint>): RainSeries {
        val dayAll = bucketize(points) { it.dayRainChance?.toFloat() }
        val nightAll = bucketize(points) { it.nightRainChance?.toFloat() }
        val latestFetchedAt = (dayAll.asSequence() + nightAll.asSequence()).maxOfOrNull { it.fetchedAt }
            ?: return RainSeries(emptyList(), emptyList())
        val cutoffMs = latestFetchedAt - RAIN_EVOLUTION_WINDOW_MS
        return RainSeries(
            day = dayAll.filter { it.fetchedAt >= cutoffMs },
            night = nightAll.filter { it.fetchedAt >= cutoffMs },
        )
    }

    data class ForecastSample(val temp: Float, val daysAhead: Int, val source: WeatherSource)

    data class ErrorSample(val error: Float, val daysAhead: Int, val fetchedAt: Long, val source: WeatherSource)

    /**
     * Collapses multiple snapshots captured within the same [SNAPSHOT_BUCKET_HOURS] window down to
     * the latest one, after dropping points missing the temperature we're plotting.
     */
    fun bucketize(
        points: List<EvolutionPoint>,
        tempFor: (EvolutionPoint) -> Float?,
    ): List<EvolutionPoint> {
        val bucketMillis = SNAPSHOT_BUCKET_HOURS * MILLIS_PER_HOUR
        return points
            .filter { it.daysAhead >= 0 && tempFor(it) != null }
            .groupBy { it.fetchedAt / bucketMillis }
            .mapNotNull { (_, bucketPoints) -> bucketPoints.maxByOrNull { it.fetchedAt } }
    }

    /** All temperatures relevant to axis scaling: forecast points plus any actual reference lines. */
    fun collectTemps(
        points: List<EvolutionPoint>,
        tempFor: (EvolutionPoint) -> Float?,
        actualValue: Float?,
        appActualValue: Float?,
    ): List<Float> {
        val temps = mutableListOf<Float>()
        points.forEach { tempFor(it)?.let { t -> temps.add(t) } }
        actualValue?.let { temps.add(it) }
        appActualValue?.let { temps.add(it) }
        return temps
    }

    fun errorSamples(
        series: List<EvolutionPoint>,
        tempFor: (EvolutionPoint) -> Float?,
        baseline: Float,
    ): List<ErrorSample> =
        series.filter { it.daysAhead >= 0 }.mapNotNull { point ->
            tempFor(point)?.let { temp ->
                ErrorSample(error = temp - baseline, daysAhead = point.daysAhead, fetchedAt = point.fetchedAt, source = point.source)
            }
        }

    /**
     * Maps fetch timestamps onto the X axis and supplies the time gridline ticks. [divisions]
     * controls label density: the axis has `divisions + 1` evenly spaced ticks. Callers scale it to
     * the available width via [tickDivisionsForWidth] so wider graphs get more time labels.
     */
    class TimeAxis(timestamps: List<Long>, divisions: Int = 4) {
        val minTime: Long = timestamps.minOrNull() ?: 0L
        val maxTime: Long = timestamps.maxOrNull() ?: 0L
        val isSingleTime: Boolean = minTime == maxTime
        val ticks: List<Long> = buildTimeTicks(minTime, maxTime, divisions)

        fun xForTime(timeMs: Long, graphLeft: Float, graphWidth: Float): Float =
            if (isSingleTime) graphLeft + graphWidth / 2f
            else graphLeft + graphWidth * (timeMs - minTime).toFloat() / (maxTime - minTime).toFloat()

        fun formatLabel(tickMs: Long): String = formatTimeLabel(tickMs, minTime, maxTime)
    }

    fun buildTimeTicks(minTime: Long, maxTime: Long, divisions: Int = 4): List<Long> {
        if (minTime == maxTime) return listOf(minTime)
        val d = divisions.coerceAtLeast(1)
        return (0..d).map { idx ->
            minTime + ((maxTime - minTime) * idx / d)
        }
    }

    /**
     * How many time-axis divisions fit a graph of [graphWidthPx], allowing ~[spacingPx] per slanted
     * label, clamped to `[2, maxDivisions]`. Defaults match the Android widget; desktop passes a
     * tighter [spacingPx] and larger [maxDivisions] for denser labels on its bigger window.
     */
    fun tickDivisionsForWidth(graphWidthPx: Float, spacingPx: Float = 78f, maxDivisions: Int = 12): Int =
        (graphWidthPx / spacingPx).roundToInt().coerceIn(2, maxDivisions)

    fun formatTimeLabel(timestampMillis: Long, minTime: Long, maxTime: Long): String {
        val zone = ZoneId.systemDefault()
        val instant = Instant.ofEpochMilli(timestampMillis)
        val minDate = Instant.ofEpochMilli(minTime).atZone(zone).toLocalDate()
        val maxDate = Instant.ofEpochMilli(maxTime).atZone(zone).toLocalDate()
        val formatter = if (minDate == maxDate) TIME_FORMATTER else DATETIME_FORMATTER
        return formatter.format(instant.atZone(zone))
    }

    fun formatAxisLabel(value: Float, useCelsius: Boolean): String {
        val displayVal = TempUtils.display(value, useCelsius)
        val rounded = displayVal.roundToInt()
        return if (abs(displayVal - rounded) < 0.01f) "${rounded}°"
        else String.format("%.1f°", displayVal)
    }

    fun formatErrorLabel(value: Float, useCelsius: Boolean): String {
        val displayVal = TempUtils.displayDelta(value, useCelsius)
        val rounded = displayVal.roundToInt()
        val roundedStr = if (abs(displayVal - rounded) < 0.01f) "${abs(rounded)}"
        else String.format("%.1f", abs(displayVal))
        return when {
            displayVal > 0.05f -> "+${roundedStr}°"
            displayVal < -0.05f -> "-${roundedStr}°"
            else -> "0°"
        }
    }

    fun formatTempLabel(value: Float, useCelsius: Boolean): String = TempUtils.formatTemp(value, useCelsius) ?: ""

    fun formatPercentLabel(value: Float): String = "${value.roundToInt()}%"

    /**
     * Legend label for the Day (8am–8pm) rain-chance evolution curve on [targetDate]:
     * e.g. `"Day (Fri 8a–8p)"` or `"Day (Fri 08:00–20:00)"`.
     */
    fun rainDayLegendLabel(
        targetDate: LocalDate,
        dayLabel: String = "Day",
        use24HourClock: Boolean = DailyRainLabels.localeUses24HourClock(),
        locale: Locale = Locale.getDefault(),
    ): String {
        val dow = targetDate.dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
        val start = compactHourLabel(DayNightHours.DAY_START_HOUR, use24HourClock, locale)
        val end = compactHourLabel(DayNightHours.DAY_END_HOUR, use24HourClock, locale)
        return "$dayLabel ($dow $start–$end)"
    }

    /**
     * Legend label for the Night (`(targetDate - 1) 8pm → targetDate 8am`) rain-chance evolution
     * curve on [targetDate]: e.g. `"Night (Thu 8p–Fri 8a)"` or `"Night (Thu 20:00–Fri 08:00)"`.
     */
    fun rainNightLegendLabel(
        targetDate: LocalDate,
        nightLabel: String = "Night",
        use24HourClock: Boolean = DailyRainLabels.localeUses24HourClock(),
        locale: Locale = Locale.getDefault(),
    ): String {
        val prevDow = targetDate.minusDays(1).dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
        val dow = targetDate.dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
        val start = compactHourLabel(DayNightHours.DAY_END_HOUR, use24HourClock, locale)
        val end = compactHourLabel(DayNightHours.DAY_START_HOUR, use24HourClock, locale)
        return "$nightLabel ($prevDow $start–$dow $end)"
    }

    /**
     * Explicit night span for the "All sources" Night legend on [targetDate]:
     * e.g. `"Thu 8pm–Fri 8am"` or `"Thu 20:00–Fri 08:00"`.
     */
    fun nightWindowSpanLabel(
        targetDate: LocalDate,
        use24HourClock: Boolean = DailyRainLabels.localeUses24HourClock(),
        locale: Locale = Locale.getDefault(),
    ): String {
        val prevDow = targetDate.minusDays(1).dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
        val dow = targetDate.dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
        val start = DailyRainLabels.formatPeakHour(DayNightHours.DAY_END_HOUR, use24HourClock, locale)
        val end = DailyRainLabels.formatPeakHour(DayNightHours.DAY_START_HOUR, use24HourClock, locale)
        return "$prevDow $start–$dow $end"
    }

    private fun compactHourLabel(hour: Int, use24HourClock: Boolean, locale: Locale): String =
        if (use24HourClock) DailyRainLabels.formatPeakHour(hour, use24HourClock = true, locale = locale)
        else HourLabelFormatter.hourLabel(hour)
}
