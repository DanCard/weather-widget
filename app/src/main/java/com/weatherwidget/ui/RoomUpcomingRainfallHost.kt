package com.weatherwidget.ui

import com.weatherwidget.data.local.ForecastDao
import com.weatherwidget.data.local.HourlyForecastHistoryDao
import com.weatherwidget.data.local.toHourlyForecast
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.UpcomingRainfall
import java.time.Instant
import java.time.ZoneOffset

/** Room reads for the shared [UpcomingRainfall] runner (Forecast Comparison "Upcoming rainfall"). */
internal class RoomUpcomingRainfallHost(
    private val forecastDao: ForecastDao,
    private val hourlyHistoryDao: HourlyForecastHistoryDao,
    private val sources: List<WeatherSource>,
) : UpcomingRainfall.Host {
    override suspend fun visibleSources(): List<WeatherSource> = sources

    override suspend fun dailyForecasts(
        fromDateEpoch: Long,
        toDateEpoch: Long,
        lat: Double,
        lon: Double,
        sourceIds: List<String>,
    ): List<UpcomingRainfall.StoredDaily> {
        if (sourceIds.isEmpty()) return emptyList()
        return forecastDao.getLatestForecastsInRangeForSourcesAllSites(
            startDate = fromDateEpoch,
            endDate = toDateEpoch,
            lat = lat,
            lon = lon,
            sources = sourceIds,
        ).map { row ->
            UpcomingRainfall.StoredDaily(
                sourceId = row.source,
                date = Instant.ofEpochMilli(row.targetDate).atZone(ZoneOffset.UTC).toLocalDate(),
                precipAmountMm = row.precipAmountMm,
                isClimateNormal = row.isClimateNormal,
                lastConfirmedAt = row.lastConfirmedAt,
                fetchedAt = row.fetchedAt,
                lat = row.locationLat,
                lon = row.locationLon,
            )
        }
    }

    override suspend fun hourly(
        startMs: Long,
        endMs: Long,
        lat: Double,
        lon: Double,
        sourceIds: List<String>,
    ): List<HourlyForecast> {
        if (sourceIds.isEmpty()) return emptyList()
        return hourlyHistoryDao.getHistoryInRangeForBucketWindowForSources(
            startDateTime = startMs,
            endDateTime = endMs,
            bucketStart = Long.MIN_VALUE,
            bucketEnd = Long.MAX_VALUE,
            lat = lat,
            lon = lon,
            sources = sourceIds,
        ).map { it.toHourlyForecast() }
    }
}
