package com.weatherwidget.shared.stats

import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.PriorDayForecast
import com.weatherwidget.shared.util.SameDayExtremeCutoff
import com.weatherwidget.shared.util.TempUtils
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * Shared per-day forecast-accuracy breakdown loop.
 *
 * The Android `AccuracyCalculator` and the desktop `DesktopAccuracyCalculator` used to carry
 * near-identical copies of this date loop (same epoch math, same forecast pick, same baseline
 * resolution, same per-day scoring). It now lives once, in `:shared`, with platform DAOs supplying
 * the raw rows. Baseline selection, temperature resolution and scoring still delegate to the
 * existing shared primitives ([ActualsBaselineResolver], [resolveBaselineTemps], [AccuracyPure]).
 *
 * Each day's forecast high and low are picked independently from snapshots captured at least
 * [LEAD_TIME_HOURS] (6 h) before the typical extreme times on the target day:
 * - **high:** newest valid forecast fetched at or before [HIGH_CUTOFF] (09:00 local, 6 h before 15:00).
 * - **low:** newest valid forecast fetched at or before [LOW_CUTOFF] (00:00 local, 6 h before 06:00).
 *
 * See `plans/261208-temperature-accuracy-table-and-6h-prior.md`.
 */
object AccuracyBreakdown {

    const val MS_IN_A_DAY = 86_400_000L
    private const val MS_IN_AN_HOUR = 3_600_000L

    /** Minimum lead time before the typical extreme times. */
    const val LEAD_TIME_HOURS = 6L

    /** Typical local time of the daily high (3:00 PM) and its 6-hour-prior cutoff (9:00 AM). */
    val TYPICAL_HIGH_TIME: LocalTime = LocalTime.of(15, 0)
    val HIGH_CUTOFF: LocalTime = TYPICAL_HIGH_TIME.minusHours(LEAD_TIME_HOURS)

    /** Typical local time of the daily low (6:00 AM) and its 6-hour-prior cutoff (12:00 AM / midnight). */
    val TYPICAL_LOW_TIME: LocalTime = SameDayExtremeCutoff.LOW_CUTOFF
    val LOW_CUTOFF: LocalTime = TYPICAL_LOW_TIME.minusHours(LEAD_TIME_HOURS)

    /**
     * Maximum age before the cutoff (by `lastConfirmedAt`, clamped at the cutoff) for a forecast to
     * qualify. Matches [PriorDayForecast.MAX_PICK_AGE_HOURS] so a multi-day offline gap does not
     * score a week-old forecast as a 6-hour-prior prediction.
     */
    const val MAX_PICK_AGE_HOURS = PriorDayForecast.MAX_PICK_AGE_HOURS

    /** Slim forecast projection: just the columns the loop needs to match a forecast to its actual. */
    data class ForecastRow(
        val targetDate: Long,
        val dateOfPrediction: Long,
        val highTemp: Float?,
        val lowTemp: Float?,
        val fetchedAt: Long,
        val lastConfirmedAt: Long = fetchedAt,
        val isClimateNormal: Boolean = false,
    )

    fun highCutoffMs(targetDate: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Long =
        targetDate.atTime(HIGH_CUTOFF).atZone(zone).toInstant().toEpochMilli()

    fun lowCutoffMs(targetDate: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Long =
        targetDate.atTime(LOW_CUTOFF).atZone(zone).toInstant().toEpochMilli()

    /**
     * One day's scored result, including which row supplied the "actual" (baseline provenance).
     * Provenance is surfaced per-row so the UI can disclose a borrowed baseline or a blend fallback.
     */
    data class DailyResult(
        val date: String,
        // °F at the stored precision; display rounds (AccuracyPure.DailyAccuracy).
        val computedHighTemp: Float,
        val computedLowTemp: Float,
        val forecastHigh: Float,
        val forecastLow: Float,
        val source: String,
        val highError: Float,
        val lowError: Float,
        val baselineSourceId: String? = null,
        val baselineStationId: String? = null,
        val baselineFellBackToBlend: Boolean = false,
    ) {
        /** The core fields as a pure scoring entry (provenance dropped). */
        fun toPureDailyAccuracy(): AccuracyPure.DailyAccuracy = AccuracyPure.DailyAccuracy(
            date = date,
            computedHighTemp = computedHighTemp,
            computedLowTemp = computedLowTemp,
            forecastHigh = forecastHigh,
            forecastLow = forecastLow,
            source = source,
            highError = highError,
            lowError = lowError,
        )
    }

    /**
     * Computes the per-day breakdown over [startDate]..[endDate] (inclusive).
     *
     * @param allExtremes every source's daily_history rows in the window.
     * @param forecasts the graded source's forecast rows in the window.
     * @param gradedSource the source whose forecast is being scored.
     * @param orderedVisibleSources the user's enabled sources, primary first (used to break
     *   baseline ties and to pick a borrowed baseline when [gradedSource] has no native actuals).
     */
    fun compute(
        startDate: LocalDate,
        endDate: LocalDate,
        allExtremes: List<DailyHistory>,
        forecasts: List<ForecastRow>,
        gradedSource: WeatherSource,
        orderedVisibleSources: List<WeatherSource>,
        baselineField: AccuracyBaselineField,
        lat: Double,
        lon: Double,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<DailyResult> {
        val result = mutableListOf<DailyResult>()
        var current = startDate
        while (!current.isAfter(endDate)) {
            val targetDate = current
            current = current.plusDays(1)

            val targetEpoch = targetDate.toEpochDay() * MS_IN_A_DAY
            val dayForecasts = forecasts.filter {
                it.targetDate == targetEpoch &&
                    !it.isClimateNormal &&
                    !(it.highTemp != null && it.lowTemp != null && it.highTemp == it.lowTemp)
            }
            val forecastHigh = pickBeforeCutoff(dayForecasts, highCutoffMs(targetDate, zone)) { it.highTemp }
                ?: continue
            val forecastLow = pickBeforeCutoff(dayForecasts, lowCutoffMs(targetDate, zone)) { it.lowTemp }
                ?: continue

            val rowsForDate = allExtremes.filter { it.date == targetEpoch }
            val baselineSource = ActualsBaselineResolver.resolveBaselineSource(
                gradedSource = gradedSource,
                orderedVisibleSources = orderedVisibleSources,
                // Forecast-only rows (null computed*) carry no observations — they must never
                // serve as an accuracy baseline.
                hasRowForDate = { candidate ->
                    rowsForDate.any { it.source == candidate.id && it.hasActuals }
                },
            ) ?: continue // no trustworthy actual for this day — exclude it rather than guess

            val baselineRow = rowsForDate
                .filter { it.source == baselineSource.id }
                .minByOrNull { TempUtils.distanceSq(it.locationLat, it.locationLon, lat, lon) }
                ?: continue
            val baselineHigh = baselineRow.computedHighTemp ?: continue
            val baselineLow = baselineRow.computedLowTemp ?: continue

            val temps = resolveBaselineTemps(
                field = baselineField,
                computedHigh = baselineHigh,
                computedLow = baselineLow,
                apiHigh = baselineRow.apiHighTemp,
                apiLow = baselineRow.apiLowTemp,
            )

            val entry = AccuracyPure.buildDailyAccuracy(
                date = targetDate.toString(),
                computedHighTemp = temps.high,
                computedLowTemp = temps.low,
                forecastHigh = forecastHigh,
                forecastLow = forecastLow,
                source = gradedSource.displayName,
            ) ?: continue

            result.add(
                DailyResult(
                    date = entry.date,
                    computedHighTemp = entry.computedHighTemp,
                    computedLowTemp = entry.computedLowTemp,
                    forecastHigh = entry.forecastHigh,
                    forecastLow = entry.forecastLow,
                    source = entry.source,
                    highError = entry.highError,
                    lowError = entry.lowError,
                    baselineSourceId = baselineSource.id.takeIf { it != gradedSource.id },
                    baselineStationId = baselineRow.apiStationId
                        ?.takeIf { baselineField == AccuracyBaselineField.NATIVE_ACTUAL && !temps.fellBackToBlend },
                    baselineFellBackToBlend = temps.fellBackToBlend,
                ),
            )
        }
        return result.sortedBy { it.date }
    }

    /**
     * Picks the newest forecast fetched at or before [cutoffMs] carrying a non-null side value,
     * provided it was last confirmed within [MAX_PICK_AGE_HOURS] of [cutoffMs].
     */
    private fun pickBeforeCutoff(
        dayForecasts: List<ForecastRow>,
        cutoffMs: Long,
        valueOf: (ForecastRow) -> Float?,
    ): Float? {
        val maxAgeMs = MAX_PICK_AGE_HOURS * MS_IN_AN_HOUR
        return dayForecasts
            .asSequence()
            .filter { valueOf(it) != null && it.fetchedAt <= cutoffMs }
            .filter { cutoffMs - minOf(maxOf(it.lastConfirmedAt, it.fetchedAt), cutoffMs) <= maxAgeMs }
            .maxByOrNull { it.fetchedAt }
            ?.let(valueOf)
    }
}
