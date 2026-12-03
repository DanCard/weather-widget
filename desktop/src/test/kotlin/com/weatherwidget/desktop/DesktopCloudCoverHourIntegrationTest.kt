package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.ForecastHorizonCadence
import com.weatherwidget.shared.actuals.DailyHistoryRun
import com.weatherwidget.shared.graph.DaySourceComparison
import com.weatherwidget.test.category.ShortDuration
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId

/**
 * End-to-end Desktop SQLite integration test for configurable daily cloud-cover measurement hour:
 * [DesktopWeatherRepository] ([DesktopForecastPersistHost] + [DesktopDailyHistoryHost]) +
 * [DesktopDaySourceComparisonHost] + [DaySourceComparison] + [DesktopDailyForecastModel].
 * Android twin: `CloudCoverHourPersistenceIntegrationTest`.
 */
@Category(ShortDuration::class)
class DesktopCloudCoverHourIntegrationTest {
    private val tempDbPath = Files.createTempFile("weather-cloud-hour-integration", ".db")
    private val database = DesktopWeatherDatabase(tempDbPath).apply { initialize() }
    private val dao = DesktopWeatherDao(database)
    private val service = mockk<WeatherApiClient>(relaxed = true)

    private val lat = 37.417
    private val lon = -122.089
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.now(zone)
    private val yesterday = today.minusDays(1)
    private val farDay = today.plusDays(11) // past the 8-day hourly trim
    private val dayMs = 86_400_000L

    private fun at(day: LocalDate, h: Int) = day.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

    /** Distinct cloud cover per hour: 9am=15%, noon=25%, 3pm=85%, 10pm=60%, others=40%. */
    private fun cloudForHour(h: Int): Int = when (h) {
        9 -> 15
        12 -> 25
        15 -> 85
        22 -> 60
        else -> 40
    }

    private fun buildDayHours(day: LocalDate, source: String, fetchedAt: Long): List<HourlyForecast> =
        (0..23).map { h ->
            HourlyForecast(
                dateTime = at(day, h),
                temperature = 65f,
                condition = "Partly Cloudy",
                precipProbability = 5,
                cloudCover = cloudForHour(h),
                source = source,
                fetchedAt = fetchedAt,
                locationLat = lat,
                locationLon = lon,
            )
        }

    @After
    fun tearDown() {
        database.getConnection().close()
        Files.deleteIfExists(tempDbPath)
    }

    @Test
    fun `persists, freezes, and renders cloud cover at configured hour and switches live hours immediately`() = runTest {
        val source = WeatherSource.OPEN_METEO
        val nowMs = at(today, 10) + 15 * 60_000L
        var configuredHour = 15 // 3pm

        // Seed yesterday's hourly + existing daily_history rows for yesterday and today.
        dao.upsertHourlyForecasts(lat, lon, source.id, buildDayHours(yesterday, source.id, fetchedAt = at(yesterday, 0) - 3_600_000L))
        dao.upsertDailyHistory(
            listOf(
                DailyHistory(
                    date = yesterday.toEpochDay() * dayMs,
                    source = source.id,
                    locationLat = lat,
                    locationLon = lon,
                    computedHighTemp = 70f,
                    computedLowTemp = 50f,
                    condition = "Partly Cloudy",
                    updatedAt = nowMs,
                ),
                DailyHistory(
                    date = today.toEpochDay() * dayMs,
                    source = source.id,
                    locationLat = lat,
                    locationLon = lon,
                    computedHighTemp = 68f,
                    computedLowTemp = 52f,
                    condition = "Partly Cloudy",
                    updatedAt = nowMs,
                ),
            ),
        )

        val allDays = (0L..11L).map { today.plusDays(it) }
        val payloadHourly = allDays.flatMap { buildDayHours(it, source.id, fetchedAt = nowMs) }
        val payloadDaily = allDays.map { DailyForecast(it.toString(), 72f, 52f, "Partly Cloudy", precipProbability = 10) }
        coEvery { service.fetchForecast() } returns RawFetch(daily = payloadDaily, hourly = payloadHourly)

        val repo = DesktopWeatherRepository(
            weatherService = service,
            weatherDao = dao,
            latitude = lat,
            longitude = lon,
            weatherSource = source.id,
            cloudCoverHour = { configuredHour },
        )
        repo.refresh(now = nowMs, reason = "test", horizon = ForecastHorizonCadence.Horizon.LONG)

        // 1. Far day (>8d, beyond 8-day hourly store) stored 3pm (85%) in forecasts.noonCloudPercent.
        val farRow = dao.getDailyForecasts(lat, lon, source.id).firstOrNull { LocalDate.parse(it.date) == farDay }
        assertNotNull("far-day forecast row must exist", farRow)
        assertEquals("far-day forecasts.noonCloudPercent stores 3pm (85%)", 85, farRow!!.noonCloudPercent)

        // 2. DailyHistoryRun freezes 3pm (85%) into daily_history.noonCloudPercent.
        DailyHistoryRun(DesktopDailyHistoryHost(dao) { configuredHour }, zoneId = { zone })
            .snapshotDisplayedRainChance(lat, lon, nowMs)
        val todayHistory = dao.getExtremesInRange(today.toEpochDay() * dayMs, today.toEpochDay() * dayMs, lat, lon)
            .first { it.source == source.id }
        assertEquals("daily_history.noonCloudPercent freezes 3pm (85%)", 85, todayHistory.noonCloudPercent)

        // 3. DesktopDailyForecastModel + DaySourceComparison read 3pm (85%).
        val snapshot = requireNotNull(repo.loadCached(now = nowMs))
        val dims = DesktopDailyForecastModel.dimensions(widthDp = 420, heightDp = 240)
        fun modelRatios(hour: Int): Map<LocalDate, Float?> = DesktopDailyForecastModel.build(
            config = DesktopConfig(
                lat = lat,
                lon = lon,
                label = "Test",
                dateOffset = -1,
                settings = DesktopSettings(weatherSource = source.id, cloudCoverHour = hour),
            ),
            forecast = snapshot,
            dimensions = dims,
            now = today.atTime(10, 15),
            currentTemp = 64f,
        ).days.associate { it.date to it.cloudCoverRatio }

        val at3pm = modelRatios(15)
        println("Desktop integration 3pm ratios=$at3pm")
        assertEquals(0.85f, at3pm[yesterday])
        assertEquals(0.85f, at3pm[today])
        assertEquals(0.85f, at3pm[today.plusDays(1)])

        // 4. Changing setting to 9am (9) updates yesterday/today/tomorrow immediately without re-fetching.
        val at9am = modelRatios(9)
        println("Desktop integration 9am ratios=$at9am")
        assertEquals(0.15f, at9am[yesterday])
        assertEquals(0.15f, at9am[today])
        assertEquals(0.15f, at9am[today.plusDays(1)])

        // 5. DaySourceComparison reflects both 3pm and off-slider 10pm (22).
        val compareHost = DesktopDaySourceComparisonHost(dao, listOf(source), emptyMap())
        val compare3pm = DaySourceComparison.load(compareHost, today, lat, lon, today.atTime(10, 15), zone, cloudCoverHour = 15).single()
        assertEquals(85, compare3pm.noonCloudPercent)

        val compare10pm = DaySourceComparison.load(compareHost, today, lat, lon, today.atTime(10, 15), zone, cloudCoverHour = 22).single()
        assertEquals(60, compare10pm.noonCloudPercent)
    }
}
