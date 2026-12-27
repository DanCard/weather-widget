package com.weatherwidget.ui

import com.weatherwidget.data.local.DailyHistoryDao
import com.weatherwidget.data.local.ForecastDao
import com.weatherwidget.data.local.HourlyForecastHistoryDao
import com.weatherwidget.data.local.ObservationDao
import com.weatherwidget.data.local.toDailyForecast
import com.weatherwidget.data.local.toDailyForecastSnapshot
import com.weatherwidget.data.local.toDailyHistory
import com.weatherwidget.data.local.toHourlyForecast
import com.weatherwidget.data.local.toReading
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.DaySourceComparison
import java.time.Instant
import java.time.ZoneOffset

/** Room reads for the shared [DaySourceComparison] runner (Forecast Comparison "All sources"). */
internal class RoomDaySourceComparisonHost(
    private val forecastDao: ForecastDao,
    private val dailyHistoryDao: DailyHistoryDao,
    private val hourlyHistoryDao: HourlyForecastHistoryDao,
    private val observationDao: ObservationDao,
    private val sources: List<WeatherSource>,
) : DaySourceComparison.Host {
    override suspend fun visibleSources(): List<WeatherSource> = sources

    override suspend fun forecastRows(targetDateEpoch: Long, lat: Double, lon: Double): List<DaySourceComparison.StoredRow> {
        val date = Instant.ofEpochMilli(targetDateEpoch).atZone(ZoneOffset.UTC).toLocalDate()
        return forecastDao.getForecastEvolution(targetDateEpoch, lat, lon).map {
            DaySourceComparison.StoredRow(it.toDailyForecast(date), it.toDailyForecastSnapshot(date), it.locationLat, it.locationLon)
        }
    }

    override suspend fun dailyHistory(targetDateEpoch: Long, lat: Double, lon: Double): List<DailyHistory> =
        dailyHistoryDao.getExtremesInRange(targetDateEpoch, targetDateEpoch, lat, lon).map { it.toDailyHistory() }

    // Every fetch's raw box rows on purpose: the shared runner stitches them per source (started hours
    // keep their pre-hour forecast, as the header) and picks the nearest site, the same rule desktop's
    // rows go through (HourlyProximityQueryAllowlistTest entry).
    override suspend fun hourly(startMs: Long, endMs: Long, lat: Double, lon: Double, sourceIds: List<String>): List<HourlyForecast> =
        hourlyHistoryDao.getHistoryInRangeForBucketWindowForSources(
            startDateTime = startMs, endDateTime = endMs + 1, bucketStart = Long.MIN_VALUE, bucketEnd = Long.MAX_VALUE,
            lat = lat, lon = lon, sources = sourceIds,
        ).map { it.toHourlyForecast() }

    override suspend fun recentObservations(startMs: Long, endMs: Long, lat: Double, lon: Double): List<ObservationReading> =
        observationDao.getObservationsInRange(startMs, endMs, lat, lon, apis = null).map { it.toReading() }
}
