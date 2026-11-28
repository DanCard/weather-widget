package com.weatherwidget.data.repository

import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.log
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.SourceFetchTable
import com.weatherwidget.shared.nowcast.NowcastSeries

/**
 * Room side of [SourceFetchTable]: Google's stored hours on the site's exact key, as desktop's
 * `DesktopSourceFetchHost`; pinned to it by `SourceFetchTableHostContract` (`:shared` testFixtures).
 */
internal class RoomSourceFetchHost(
    override val calls: SourceFetchTable.Calls,
    private val hourlyStore: HourlyForecastStore,
    private val forecastDao: com.weatherwidget.data.local.ForecastDao,
    private val appLogDao: AppLogDao,
    private val needsHistory: suspend (latitude: Double, longitude: Double) -> Boolean,
    private val nowcast: (latitude: Double, longitude: Double, series: NowcastSeries) -> Unit,
) : SourceFetchTable.Host {
    override suspend fun storedGoogleHours(latitude: Double, longitude: Double, startMs: Long, endMs: Long) =
        hourlyStore.storedHourlyForSite(latitude, longitude, WeatherSource.GOOGLE_WEATHER.id, startMs, endMs)

    override suspend fun storedGoogleDays(latitude: Double, longitude: Double, from: java.time.LocalDate, to: java.time.LocalDate) =
        com.weatherwidget.shared.util.DailyForecastWrite.newestExactByDate(
            storedForecastsAtSite(
                forecastDao,
                com.weatherwidget.data.local.LocationMatch.quantize(latitude),
                com.weatherwidget.data.local.LocationMatch.quantize(longitude),
                WeatherSource.GOOGLE_WEATHER.id,
                from,
                to,
            ),
        ).mapValues { it.value.values }

    override suspend fun googleNeedsHistory(latitude: Double, longitude: Double, nowMs: Long) =
        needsHistory(latitude, longitude)

    override fun saveNowcast(latitude: Double, longitude: Double, series: NowcastSeries) = nowcast(latitude, longitude, series)

    override suspend fun log(tag: String, message: String, level: String) = appLogDao.log(tag, message, level)
}
