package com.weatherwidget.shared.stats

import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.HindcastGuard
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.PriorDayForecast
import com.weatherwidget.shared.util.TempUtils
import com.weatherwidget.util.SunPositionUtils
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * Shared per-day forecast-accuracy breakdown loop and solar 5-hour-prior cutoff rules.
 *
 * The Android `AccuracyCalculator` and the desktop `DesktopAccuracyCalculator` used to carry
 * near-identical copies of this date loop (same epoch math, same forecast pick, same baseline
 * resolution, same per-day scoring). It now lives once, in `:shared`, with platform DAOs supplying
 * the raw rows. Baseline selection, temperature resolution and scoring still delegate to the
 * existing shared primitives ([ActualsBaselineResolver], [resolveBaselineTemps], [AccuracyPure]).
 *
 * Each day's forecast high and low are picked independently using symmetric solar cutoffs
 * [LEAD_TIME_HOURS] (5 h) before local sunset / sunrise, with an 8-hour missing-prior threshold
 * ([MAX_PRIOR_AGE_MS], matching [HindcastGuard.hourlyMaxPriorAgeMs]):
 * - **high:** newest valid forecast fetched at or before **5 h before local `sunset`** (`sunset − 5 h`;
 *   fallback [HIGH_CUTOFF] = 12:00 local when coordinates are absent or polar).
 * - **low:** newest valid forecast fetched at or before **5 h before local `sunrise`** (`sunrise − 5 h`;
 *   fallback [LOW_CUTOFF] = 02:00 local when coordinates are absent or polar).
 * - **Missing/stale prior fallback ([pickSide]):** if no usable pre-cutoff forecast was confirmed
 *   within [MAX_PRIOR_AGE_MS] (8 h) of the cutoff, the **earliest** usable pre-extreme forecast in
 *   `(cutoff, extremeLimit]` stands in (where `extremeLimit` is local `sunset` / `sunrise`, fallback
 *   17:00 / 07:00, capped at the settled actual extreme time if earlier); otherwise the older
 *   pre-cutoff forecast stands (up to [MAX_PICK_AGE_HOURS] = 48 h in accuracy scoring), never a
 *   post-extreme hindcast.
 *
 * See `plans/261208-temperature-accuracy-table-and-6h-prior.md`,
 * `plans/261213-solar-5h-prior-cutoffs-and-audit.md`,
 * `plans/261214-sunset-based-high-cutoff.md`, and
 * `plans/261220-symmetric-solar-5h-cutoffs-and-missing-prior-threshold.md`.
 */
object AccuracyBreakdown {

    const val MS_IN_A_DAY = 86_400_000L
    private const val MS_IN_AN_HOUR = 3_600_000L

    /** Minimum lead time before local sunset (high) and sunrise (low). */
    const val LEAD_TIME_HOURS = 5L

    /**
     * Maximum age before the 5 h cutoff (by `lastConfirmedAt`, clamped at the cutoff) before a
     * pre-cutoff forecast counts as missing/stale and yields to the earliest pre-extreme post-cutoff
     * forecast. Matches [HindcastGuard.hourlyMaxPriorAgeMs] (8 h).
     */
    const val MAX_PRIOR_AGE_MS: Long = HindcastGuard.hourlyMaxPriorAgeMs

    /** Fallback local sunset time (5:00 PM) and its 5-hour-prior cutoff (12:00 PM). */
    val TYPICAL_HIGH_TIME: LocalTime = LocalTime.of(17, 0)
    val HIGH_CUTOFF: LocalTime = TYPICAL_HIGH_TIME.minusHours(LEAD_TIME_HOURS)

    /** Fallback local sunrise time (7:00 AM) and its 5-hour-prior cutoff (2:00 AM). */
    val TYPICAL_LOW_TIME: LocalTime = LocalTime.of(7, 0)
    val LOW_CUTOFF: LocalTime = TYPICAL_LOW_TIME.minusHours(LEAD_TIME_HOURS)

    /**
     * Maximum age before the cutoff (by `lastConfirmedAt`, clamped at the cutoff) for a forecast to
     * qualify. Matches [PriorDayForecast.MAX_PICK_AGE_HOURS] so a multi-day offline gap does not
     * score a week-old forecast as a 5-hour-prior prediction.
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

    private fun hasValidCoords(lat: Double?, lon: Double?): Boolean =
        lat != null && lon != null &&
            lat.isFinite() && lon.isFinite() &&
            lat in -90.0..90.0 && lon in -180.0..180.0

    /** Solar typical daily low instant (`sunrise`) for [targetDate] at ([lat], [lon]); null if unavailable/polar. */
    fun typicalLowInstant(targetDate: LocalDate, lat: Double?, lon: Double?): Instant? {
        if (!hasValidCoords(lat, lon)) return null
        return SunPositionUtils.sunriseInstant(targetDate, lat!!, lon!!)
    }

    /**
     * Solar typical daily high anchor (`sunset`) for [targetDate] at ([lat], [lon]);
     * null if coordinates are unavailable or polar day/night prevents sunset.
     */
    fun typicalHighInstant(targetDate: LocalDate, lat: Double?, lon: Double?): Instant? {
        if (!hasValidCoords(lat, lon)) return null
        return SunPositionUtils.sunsetInstant(targetDate, lat!!, lon!!)
    }

    /** Upper pre-extreme limit for high fallbacks: local `sunset` (fallback 17:00), capped at [actualHighAt] when earlier. */
    fun highExtremeLimitMs(
        targetDate: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        lat: Double? = null,
        lon: Double? = null,
        actualHighAt: Long? = null,
    ): Long {
        val solar = typicalHighInstant(targetDate, lat, lon)?.toEpochMilli()
            ?: targetDate.atTime(TYPICAL_HIGH_TIME).atZone(zone).toInstant().toEpochMilli()
        return actualHighAt?.let { minOf(it, solar) } ?: solar
    }

    /** Upper pre-extreme limit for low fallbacks: local `sunrise` (fallback 07:00), capped at [actualLowAt] when earlier. */
    fun lowExtremeLimitMs(
        targetDate: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        lat: Double? = null,
        lon: Double? = null,
        actualLowAt: Long? = null,
    ): Long {
        val solar = typicalLowInstant(targetDate, lat, lon)?.toEpochMilli()
            ?: targetDate.atTime(TYPICAL_LOW_TIME).atZone(zone).toInstant().toEpochMilli()
        return actualLowAt?.let { minOf(it, solar) } ?: solar
    }

    /**
     * Picks one side (high or low) for [cutoffMs] with the [maxPriorAgeMs] (8 h) missing-prior
     * threshold and [extremeLimitMs] ceiling:
     * 1. newest row with `fetchedAt <= cutoffMs`, if confirmed within [maxPriorAgeMs] of [cutoffMs];
     * 2. else earliest row with `fetchedAt` in `(cutoffMs, extremeLimitMs]`;
     * 3. else the older pre-cutoff row (subject to [stalePriorMaxAgeMs] when set; never a
     *    post-extreme hindcast).
     */
    fun <T> pickSide(
        usableRows: List<T>,
        cutoffMs: Long,
        extremeLimitMs: Long,
        fetchedAt: (T) -> Long,
        lastConfirmedAt: (T) -> Long = fetchedAt,
        maxPriorAgeMs: Long = MAX_PRIOR_AGE_MS,
        stalePriorMaxAgeMs: Long? = null,
    ): T? {
        val bestPre = usableRows.filter { fetchedAt(it) <= cutoffMs }
            .maxWithOrNull(compareBy<T>(fetchedAt).thenBy(lastConfirmedAt))
        val preAgeMs = bestPre?.let {
            val confirmed = minOf(maxOf(lastConfirmedAt(it), fetchedAt(it)), cutoffMs)
            cutoffMs - confirmed
        }
        if (bestPre != null && preAgeMs != null && preAgeMs <= maxPriorAgeMs) {
            return bestPre
        }
        val earliestAfter = usableRows
            .filter { val t = fetchedAt(it); t > cutoffMs && t <= extremeLimitMs }
            .minWithOrNull(compareBy<T>(fetchedAt).thenBy(lastConfirmedAt))
        if (earliestAfter != null) return earliestAfter
        return bestPre?.takeIf {
            stalePriorMaxAgeMs == null || (preAgeMs != null && preAgeMs <= stalePriorMaxAgeMs)
        }
    }

    fun highCutoffMs(
        targetDate: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        lat: Double? = null,
        lon: Double? = null,
    ): Long {
        val typical = typicalHighInstant(targetDate, lat, lon)
        return typical?.minusSeconds(LEAD_TIME_HOURS * 3_600L)?.toEpochMilli()
            ?: targetDate.atTime(HIGH_CUTOFF).atZone(zone).toInstant().toEpochMilli()
    }

    fun lowCutoffMs(
        targetDate: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        lat: Double? = null,
        lon: Double? = null,
    ): Long {
        val typical = typicalLowInstant(targetDate, lat, lon)
        return typical?.minusSeconds(LEAD_TIME_HOURS * 3_600L)?.toEpochMilli()
            ?: targetDate.atTime(LOW_CUTOFF).atZone(zone).toInstant().toEpochMilli()
    }

    /** Local clock time of [highCutoffMs] for [targetDate] at ([lat], [lon]), rounded to whole minutes. */
    fun highCutoffLocalTime(
        targetDate: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        lat: Double? = null,
        lon: Double? = null,
    ): LocalTime = roundedLocalTime(highCutoffMs(targetDate, zone, lat, lon), zone)

    /** Local clock time of [lowCutoffMs] for [targetDate] at ([lat], [lon]), rounded to whole minutes. */
    fun lowCutoffLocalTime(
        targetDate: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        lat: Double? = null,
        lon: Double? = null,
    ): LocalTime = roundedLocalTime(lowCutoffMs(targetDate, zone, lat, lon), zone)

    private fun roundedLocalTime(epochMs: Long, zone: ZoneId): LocalTime {
        val roundedMs = ((epochMs + 30_000L) / 60_000L) * 60_000L
        return Instant.ofEpochMilli(roundedMs).atZone(zone).toLocalTime()
    }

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

            val dayForecasts = forecasts.filter {
                it.targetDate == targetEpoch &&
                    !it.isClimateNormal &&
                    !(it.highTemp != null && it.lowTemp != null && it.highTemp == it.lowTemp)
            }
            val baseHighCutoff = highCutoffMs(targetDate, zone, lat, lon)
            val highCutoff = baselineRow.computedHighAt?.let { minOf(it, baseHighCutoff) } ?: baseHighCutoff
            val highLimit = highExtremeLimitMs(targetDate, zone, lat, lon, baselineRow.computedHighAt)
            val forecastHigh = pickSide(
                usableRows = dayForecasts.filter { it.highTemp != null },
                cutoffMs = highCutoff,
                extremeLimitMs = highLimit,
                fetchedAt = { it.fetchedAt },
                lastConfirmedAt = { it.lastConfirmedAt },
                stalePriorMaxAgeMs = MAX_PICK_AGE_HOURS * MS_IN_AN_HOUR,
            )?.highTemp ?: continue

            val baseLowCutoff = lowCutoffMs(targetDate, zone, lat, lon)
            val lowCutoff = baselineRow.computedLowAt?.let { minOf(it, baseLowCutoff) } ?: baseLowCutoff
            val lowLimit = lowExtremeLimitMs(targetDate, zone, lat, lon, baselineRow.computedLowAt)
            val forecastLow = pickSide(
                usableRows = dayForecasts.filter { it.lowTemp != null },
                cutoffMs = lowCutoff,
                extremeLimitMs = lowLimit,
                fetchedAt = { it.fetchedAt },
                lastConfirmedAt = { it.lastConfirmedAt },
                stalePriorMaxAgeMs = MAX_PICK_AGE_HOURS * MS_IN_AN_HOUR,
            )?.lowTemp ?: continue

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
}
