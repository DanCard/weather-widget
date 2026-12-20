package com.weatherwidget.shared.graph

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.ForecastEvolutionGeometry.EvolutionPoint
import com.weatherwidget.shared.stats.AccuracyBreakdown
import com.weatherwidget.shared.util.DailyHistoryFreeze
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * The "Forecast Comparison" graphs show honest forecasts only: temperature points fetched after
 * the symmetric solar 5-hour-prior cutoffs ([AccuracyBreakdown.highCutoffMs] = sunset − 5 h,
 * [AccuracyBreakdown.lowCutoffMs] = sunrise − 5 h; fallback 12:00 / 02:00 local) — or after the
 * extreme was reached if earlier — are dropped per side on **both past days and today**, unless no
 * usable pre-cutoff forecast was confirmed within [AccuracyBreakdown.MAX_PRIOR_AGE_MS] (8 h) of the
 * cutoff, in which case the single earliest pre-extreme post-cutoff point (`<= sunset` / `<= sunrise`,
 * capped at [highReachedAt]/[lowReachedAt] if earlier) stands in and later fetches are dropped
 * (user, 2026-12-20; plans/261220-symmetric-solar-5h-cutoffs-and-missing-prior-threshold.md).
 *
 * Day/night rain-chance points keep their existing [DailyHistoryFreeze] windows.
 */
object ForecastEvolutionCutoff {
    /** One stored forecast row for the target day, as both platforms' DAOs return it. */
    data class Row(
        val dateOfPredictionMs: Long,
        val fetchedAt: Long,
        val highTemp: Float?,
        val lowTemp: Float?,
        val sourceId: String,
        val lastConfirmedAt: Long? = null,
        val precipProbability: Int? = null,
        val daytimePrecipProbability: Int? = null,
        val nighttimePrecipProbability: Int? = null,
        val hourlyDayPrecipMax: Int? = null,
        val hourlyNightPrecipMax: Int? = null,
        val hourlyDayPrecipCombined: Int? = null,
        val hourlyNightPrecipCombined: Int? = null,
    )

    /**
     * The graph points for [targetDate]: rows predicted on or before it, then [apply]. The one
     * builder Android (`ForecastComparisonActivity`) and desktop (`ForecastComparisonWindow`) share.
     * When a forecast row was re-confirmed at [Row.lastConfirmedAt] > [Row.fetchedAt], a trailing
     * point is included so the curve and newest-fetch indicator reach the latest confirmed fetch.
     */
    fun points(
        rows: List<Row>,
        targetDate: LocalDate,
        highReachedAt: Long?,
        lowReachedAt: Long?,
        zone: ZoneId = ZoneId.systemDefault(),
        lat: Double? = null,
        lon: Double? = null,
    ): List<EvolutionPoint> {
        val eligibleRows = rows.filter { row ->
            val forecastDate = LocalDate.ofEpochDay(row.dateOfPredictionMs / MS_PER_DAY)
            ChronoUnit.DAYS.between(forecastDate, targetDate) >= 0
        }
        val baseHigh = AccuracyBreakdown.highCutoffMs(targetDate, zone, lat, lon)
        val highLimit = AccuracyBreakdown.highExtremeLimitMs(targetDate, zone, lat, lon, highReachedAt)
        val baseLow = AccuracyBreakdown.lowCutoffMs(targetDate, zone, lat, lon)
        val lowLimit = AccuracyBreakdown.lowExtremeLimitMs(targetDate, zone, lat, lon, lowReachedAt)

        val highCutoffBySource = eligibleRows.groupBy { it.sourceId }.mapValues { (_, srcRows) ->
            effectiveCutoffMs(
                rows = srcRows.filter { !(it.highTemp != null && it.lowTemp != null && it.highTemp == it.lowTemp) },
                baseCutoffMs = baseHigh,
                extremeLimitMs = highLimit,
                reachedAt = highReachedAt,
                fetchedAt = { it.fetchedAt },
                lastConfirmedAt = { it.lastConfirmedAt ?: it.fetchedAt },
                hasValue = { it.highTemp != null },
            )
        }
        val lowCutoffBySource = eligibleRows.groupBy { it.sourceId }.mapValues { (_, srcRows) ->
            effectiveCutoffMs(
                rows = srcRows.filter { !(it.highTemp != null && it.lowTemp != null && it.highTemp == it.lowTemp) },
                baseCutoffMs = baseLow,
                extremeLimitMs = lowLimit,
                reachedAt = lowReachedAt,
                fetchedAt = { it.fetchedAt },
                lastConfirmedAt = { it.lastConfirmedAt ?: it.fetchedAt },
                hasValue = { it.lowTemp != null },
            )
        }

        val expanded = eligibleRows.flatMap { row ->
            val forecastDate = LocalDate.ofEpochDay(row.dateOfPredictionMs / MS_PER_DAY)
            val daysAhead = ChronoUnit.DAYS.between(forecastDate, targetDate).toInt()
            val (dayRain, nightRain) = ForecastEvolutionGeometry.resolveRainChances(
                sourceId = row.sourceId,
                hourlyDayPrecipMax = row.hourlyDayPrecipMax,
                hourlyNightPrecipMax = row.hourlyNightPrecipMax,
                hourlyDayPrecipCombined = row.hourlyDayPrecipCombined,
                hourlyNightPrecipCombined = row.hourlyNightPrecipCombined,
                daytimePrecipProbability = row.daytimePrecipProbability,
                nighttimePrecipProbability = row.nighttimePrecipProbability,
                precipProbability = row.precipProbability,
            )
            val p1 = EvolutionPoint(
                forecastDate = forecastDate.toString(),
                fetchedAt = row.fetchedAt,
                daysAhead = daysAhead,
                highTemp = row.highTemp,
                lowTemp = row.lowTemp,
                source = WeatherSource.fromId(row.sourceId),
                dayRainChance = dayRain,
                nightRainChance = nightRain,
            )
            val p2 = if (row.lastConfirmedAt != null && row.lastConfirmedAt > row.fetchedAt) {
                EvolutionPoint(
                    forecastDate = forecastDate.toString(),
                    fetchedAt = row.lastConfirmedAt,
                    daysAhead = daysAhead,
                    highTemp = row.highTemp,
                    lowTemp = row.lowTemp,
                    source = WeatherSource.fromId(row.sourceId),
                    dayRainChance = dayRain,
                    nightRainChance = nightRain,
                )
            } else {
                null
            }
            listOfNotNull(p1, p2)
        }

        return filterPoints(
            points = expanded,
            targetDate = targetDate,
            zone = zone,
            highCutoffFor = { highCutoffBySource[it.source.id] ?: baseHigh },
            lowCutoffFor = { lowCutoffBySource[it.source.id] ?: baseLow },
        )
    }

    private const val MS_PER_DAY = 24L * 60L * 60L * 1000L

    /**
     * [points] with each side nulled when fetched after its solar 5-hour-prior cutoff (fallback
     * 12:00 high / 02:00 low) or after [highReachedAt]/[lowReachedAt] if earlier — extending to
     * the single earliest pre-extreme post-cutoff point when pre-cutoff data is missing or older
     * than [AccuracyBreakdown.MAX_PRIOR_AGE_MS] (8 h). Points left with neither temperature nor
     * rain side are dropped.
     */
    fun apply(
        points: List<EvolutionPoint>,
        targetDate: LocalDate,
        highReachedAt: Long?,
        lowReachedAt: Long?,
        zone: ZoneId = ZoneId.systemDefault(),
        lat: Double? = null,
        lon: Double? = null,
    ): List<EvolutionPoint> {
        val baseHigh = AccuracyBreakdown.highCutoffMs(targetDate, zone, lat, lon)
        val highLimit = AccuracyBreakdown.highExtremeLimitMs(targetDate, zone, lat, lon, highReachedAt)
        val baseLow = AccuracyBreakdown.lowCutoffMs(targetDate, zone, lat, lon)
        val lowLimit = AccuracyBreakdown.lowExtremeLimitMs(targetDate, zone, lat, lon, lowReachedAt)

        val highCutoffBySource = points.groupBy { it.source }.mapValues { (_, srcPoints) ->
            effectiveCutoffMs(
                rows = srcPoints.filter { !(it.highTemp != null && it.lowTemp != null && it.highTemp == it.lowTemp) },
                baseCutoffMs = baseHigh,
                extremeLimitMs = highLimit,
                reachedAt = highReachedAt,
                fetchedAt = { it.fetchedAt },
                lastConfirmedAt = { it.fetchedAt },
                hasValue = { it.highTemp != null },
            )
        }
        val lowCutoffBySource = points.groupBy { it.source }.mapValues { (_, srcPoints) ->
            effectiveCutoffMs(
                rows = srcPoints.filter { !(it.highTemp != null && it.lowTemp != null && it.highTemp == it.lowTemp) },
                baseCutoffMs = baseLow,
                extremeLimitMs = lowLimit,
                reachedAt = lowReachedAt,
                fetchedAt = { it.fetchedAt },
                lastConfirmedAt = { it.fetchedAt },
                hasValue = { it.lowTemp != null },
            )
        }

        return filterPoints(
            points = points,
            targetDate = targetDate,
            zone = zone,
            highCutoffFor = { highCutoffBySource[it.source] ?: baseHigh },
            lowCutoffFor = { lowCutoffBySource[it.source] ?: baseLow },
        )
    }

    private fun <T> effectiveCutoffMs(
        rows: List<T>,
        baseCutoffMs: Long,
        extremeLimitMs: Long,
        reachedAt: Long?,
        fetchedAt: (T) -> Long,
        lastConfirmedAt: (T) -> Long,
        hasValue: (T) -> Boolean,
    ): Long {
        val cutoffMs = reachedAt?.let { minOf(it, baseCutoffMs) } ?: baseCutoffMs
        val picked = AccuracyBreakdown.pickSide(
            usableRows = rows.filter(hasValue),
            cutoffMs = cutoffMs,
            extremeLimitMs = extremeLimitMs,
            fetchedAt = fetchedAt,
            lastConfirmedAt = lastConfirmedAt,
        )
        return if (picked != null && fetchedAt(picked) > cutoffMs) fetchedAt(picked) else cutoffMs
    }

    private fun filterPoints(
        points: List<EvolutionPoint>,
        targetDate: LocalDate,
        zone: ZoneId,
        highCutoffFor: (EvolutionPoint) -> Long,
        lowCutoffFor: (EvolutionPoint) -> Long,
    ): List<EvolutionPoint> = points.mapNotNull { p ->
        val high = p.highTemp.takeIf { p.fetchedAt <= highCutoffFor(p) }
        val low = p.lowTemp.takeIf { p.fetchedAt <= lowCutoffFor(p) }
        val dayRain = p.dayRainChance.takeIf { DailyHistoryFreeze.dayWindowOpen(p.fetchedAt, targetDate, zone) }
        val nightRain = p.nightRainChance.takeIf { DailyHistoryFreeze.nightWindowOpen(p.fetchedAt, targetDate, zone) }
        if (high == null && low == null && dayRain == null && nightRain == null) null
        else p.copy(highTemp = high, lowTemp = low, dayRainChance = dayRain, nightRainChance = nightRain)
    }
}
