package com.weatherwidget.shared.graph

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.ForecastEvolutionGeometry.EvolutionPoint
import com.weatherwidget.shared.util.DailyHistoryFreeze
import com.weatherwidget.shared.util.SameDayExtremeCutoff
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * The "Forecast Comparison" graphs show forecasts only: a high fetched after the high was reached
 * (or a low after the low) is a hindcast and is removed (user, 2026-10-09: "remove them entirely").
 * Same rule as the past-day overlay ([com.weatherwidget.shared.actuals.ForecastOverlaySettle]).
 *
 * The fixed [SameDayExtremeCutoff] times always apply as well: after 16:00 the writer stores a copy
 * of the last pre-cutoff high, which would otherwise be drawn again at the later fetch time; a low
 * fetched after 06:00 is written as sent but is past the night's low, so it is trimmed as a hindcast.
 * See plans/261009-forecast-history-drops-hindcast-points.md.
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
    ): List<EvolutionPoint> = apply(
        points = rows.flatMap { row ->
            val forecastDate = LocalDate.ofEpochDay(row.dateOfPredictionMs / MS_PER_DAY)
            val daysAhead = ChronoUnit.DAYS.between(forecastDate, targetDate).toInt()
            if (daysAhead < 0) {
                emptyList()
            } else {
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
                } else null
                listOfNotNull(p1, p2)
            }
        },
        targetDate = targetDate,
        highReachedAt = highReachedAt,
        lowReachedAt = lowReachedAt,
        zone = zone,
    )

    private const val MS_PER_DAY = 24L * 60L * 60L * 1000L

    /**
     * [points] with each side nulled when fetched after its cutoff; points left with neither side
     * are dropped. [highReachedAt]/[lowReachedAt] are `daily_history.computedHighAt/LowAt` for the
     * same source and day, null when unknown (today, or no actuals).
     */
    fun apply(
        points: List<EvolutionPoint>,
        targetDate: LocalDate,
        highReachedAt: Long?,
        lowReachedAt: Long?,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<EvolutionPoint> {
        val fixedHigh = targetDate.atTime(SameDayExtremeCutoff.HIGH_CUTOFF).atZone(zone).toInstant().toEpochMilli()
        val fixedLow = targetDate.atTime(SameDayExtremeCutoff.LOW_CUTOFF).atZone(zone).toInstant().toEpochMilli()

        fun isForecast(fetchedAt: Long, fixedMs: Long, reachedAt: Long?) =
            fetchedAt < fixedMs && (reachedAt == null || fetchedAt <= reachedAt)

        return points.mapNotNull { p ->
            val high = p.highTemp.takeIf { isForecast(p.fetchedAt, fixedHigh, highReachedAt) }
            val low = p.lowTemp.takeIf { isForecast(p.fetchedAt, fixedLow, lowReachedAt) }
            val dayRain = p.dayRainChance.takeIf { DailyHistoryFreeze.dayWindowOpen(p.fetchedAt, targetDate, zone) }
            val nightRain = p.nightRainChance.takeIf { DailyHistoryFreeze.nightWindowOpen(p.fetchedAt, targetDate, zone) }
            if (high == null && low == null && dayRain == null && nightRain == null) null
            else p.copy(highTemp = high, lowTemp = low, dayRainChance = dayRain, nightRainChance = nightRain)
        }
    }
}
