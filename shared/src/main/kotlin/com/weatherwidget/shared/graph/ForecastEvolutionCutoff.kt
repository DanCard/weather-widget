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
 * the solar 5-hour-prior cutoffs ([AccuracyBreakdown.highCutoffMs] = sunset − 2 h − 5 h,
 * [AccuracyBreakdown.lowCutoffMs] = sunrise − 5 h; fallback 10:00 / 02:00 local) — or after the
 * extreme was reached if earlier — are dropped per side on **both past days and today** (user,
 * 2026-12-10, 2026-12-13 & 2026-12-14; plans/261214-sunset-based-high-cutoff.md).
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
        lat = lat,
        lon = lon,
    )

    private const val MS_PER_DAY = 24L * 60L * 60L * 1000L

    /**
     * [points] with each side nulled when fetched after its solar 5-hour-prior cutoff (or fallback
     * 10:00 high / 02:00 low) or after [highReachedAt]/[lowReachedAt] if earlier; points left with
     * neither temperature nor rain side are dropped.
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
        val fixedHigh = AccuracyBreakdown.highCutoffMs(targetDate, zone, lat, lon)
        val fixedLow = AccuracyBreakdown.lowCutoffMs(targetDate, zone, lat, lon)

        fun isForecast(fetchedAt: Long, fixedMs: Long, reachedAt: Long?) =
            fetchedAt <= fixedMs && (reachedAt == null || fetchedAt <= reachedAt)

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
