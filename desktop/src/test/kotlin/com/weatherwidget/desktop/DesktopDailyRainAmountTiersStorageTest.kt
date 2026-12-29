package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.daily.DailyColumnBuilder
import com.weatherwidget.shared.graph.DaySourceComparison
import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.test.category.ShortDuration
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.sql.DriverManager
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

/**
 * Integration test: [DesktopWeatherRepository.refresh] → [DesktopWeatherDao] on real SQLite →
 * [DailyColumnBuilder] + [DesktopDaySourceComparisonHost].
 *
 * Verifies Google/Tomorrow.io store and display raw hourly max (never combined to 100%), while
 * the daily widget bar swaps `%` for amount strictly under the tiered
 * [DailyRainLabels.shouldShowForecastAmount] rule
 * (`plans/261229-remove-combined-rain-chance-and-amount-tiers.md`).
 */
@Category(ShortDuration::class)
class DesktopDailyRainAmountTiersStorageTest {
    private val path = Files.createTempFile("weather-rain-tiers-test", ".db")
    private val database = DesktopWeatherDatabase(path).apply { initialize() }
    private val dao = DesktopWeatherDao(database)
    private val service = mockk<WeatherApiClient>(relaxed = true)
    private val google = WeatherSource.GOOGLE_WEATHER.id
    private val lat = 37.4220
    private val lon = -122.0841
    private val hour = 3_600_000L
    private val zone = ZoneId.systemDefault()
    private val now = (System.currentTimeMillis() / hour) * hour + 10 * 60_000L
    private val today = LocalDate.now(zone)
    private val days = (0 until 10).map { today.plusDays(it.toLong()) }

    private fun at(day: LocalDate, h: Int) = day.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

    private fun download(): List<HourlyForecast> {
        val heavyDay = today.plusDays(1) // 85% with 5 x 4 mm = 20 mm (> 0.25 in) -> shows amount
        val lightDay = today.plusDays(2) // 85% with 5 x 1 mm = 5 mm (<= 0.25 in) -> keeps "85%"
        val farStorm = today.plusDays(5) // 85% beyond 72h store -> raw 85%
        return generateSequence(at(today, 0)) { it + hour }.takeWhile { it < at(today.plusDays(9), 0) }.map { ms ->
            val local = java.time.Instant.ofEpochMilli(ms).atZone(zone)
            val d = local.toLocalDate()
            val (prob, mm) = when {
                d == heavyDay && local.hour in 8..12 -> 85 to 4f
                d == lightDay && local.hour in 8..12 -> 85 to 1f
                d == farStorm && local.hour in 8..12 -> 85 to 4f
                else -> 10 to 0f
            }
            HourlyForecast(dateTime = ms, temperature = 58f, condition = "Rain", precipProbability = prob, precipAmountMm = mm)
        }.toList()
    }

    @After
    fun teardown() {
        database.getConnection().close()
        Files.deleteIfExists(path)
    }

    @Test
    fun `Google keeps raw 85 percent in desktop SQLite, All sources, and DailyColumn while daily label uses tiered amount rule`() = runTest {
        Locale.setDefault(Locale.US)
        val daily = days.map { DailyForecast(it.toString(), 60f, 50f, "Rain", precipProbability = 85) }
        coEvery { service.fetchForecast() } returns RawFetch(daily = daily, hourly = download())
        DesktopWeatherRepository(service, dao, lat, lon, google)
            .refresh(now = now, reason = "test", horizon = com.weatherwidget.data.remote.ForecastHorizonCadence.Horizon.LONG)

        val rows = dao.getDailyForecasts(lat, lon, google).associateBy { LocalDate.parse(it.date) }
        val storedHourly = dao.getHourlyForecasts(lat, lon, google, at(today, 0), at(today.plusDays(4), 0))
        val heavyDay = today.plusDays(1)
        val lightDay = today.plusDays(2)
        val farStorm = today.plusDays(5)

        val heavyCol = DailyColumnBuilder.build(
            date = heavyDay, label = "x", today = today, now = LocalDateTime.now(zone), forecast = rows.getValue(heavyDay),
            actual = null, snapshots = emptyList(), hourly = storedHourly, currentTemp = null,
            displaySourceId = google, centerLat = lat, centerLon = lon, use24HourClock = false,
        )
        assertEquals(85, heavyCol.dayPrecipProbability)
        assertEquals(DailyRainLabels.formatPrecipAmount(20f), heavyCol.dailyRainLabelText)

        val lightCol = DailyColumnBuilder.build(
            date = lightDay, label = "x", today = today, now = LocalDateTime.now(zone), forecast = rows.getValue(lightDay),
            actual = null, snapshots = emptyList(), hourly = storedHourly, currentTemp = null,
            displaySourceId = google, centerLat = lat, centerLon = lon, use24HourClock = false,
        )
        assertEquals(85, lightCol.dayPrecipProbability)
        assertEquals("85%", lightCol.dailyRainLabelText)

        // Day 5 is past the 72 h store: raw 85% from stored summary, no combined boost.
        val farCol = DailyColumnBuilder.build(
            date = farStorm, label = "x", today = today, now = LocalDateTime.now(zone), forecast = rows.getValue(farStorm),
            actual = null, snapshots = emptyList(), hourly = emptyList(), currentTemp = null,
            displaySourceId = google, centerLat = lat, centerLon = lon, use24HourClock = false,
        )
        assertEquals(85, farCol.dayPrecipProbability)
        assertEquals("85%", farCol.dailyRainLabelText)

        val compared = DaySourceComparison.load(
            host = DesktopDaySourceComparisonHost(dao, listOf(WeatherSource.GOOGLE_WEATHER)),
            date = heavyDay, lat = lat, lon = lon, now = LocalDateTime.now(zone), zone = zone,
        ).single()
        assertEquals("All sources shows raw 85%, never combined 100%", 85, compared.dayRainPercent)
        assertEquals(20f, compared.amountMm!!, 0.01f)
    }

    @Test
    fun `a v42 database still migrates cleanly to current schema`() {
        val day = today.plusDays(1).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
        DriverManager.getConnection("jdbc:sqlite:$path").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, condition, " +
                        "isClimateNormal, source, lastConfirmedAt, fetchedAt, hourlyDayPrecipMax) " +
                        "VALUES ($day, $day, $lat, $lon, 60.0, 50.0, 'Rain', 0, '$google', 1, 1, 85)",
                )
                DesktopWeatherDatabase.FORECAST_PRECIP_COMBINED_COLUMNS.forEach {
                    st.execute("ALTER TABLE forecasts DROP COLUMN $it")
                }
                st.execute("PRAGMA user_version = 42")
            }
        }

        DesktopWeatherDatabase(path).initialize()

        DriverManager.getConnection("jdbc:sqlite:$path").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA user_version").use { assertEquals(DesktopWeatherDatabase.SCHEMA_VERSION, it.getInt(1)) }
                val columns = mutableSetOf<String>()
                st.executeQuery("PRAGMA table_info(forecasts)").use { while (it.next()) columns += it.getString("name") }
                assertTrue(columns.containsAll(DesktopWeatherDatabase.FORECAST_PRECIP_COMBINED_COLUMNS))
                st.executeQuery("SELECT hourlyDayPrecipMax, hourlyDayPrecipCombined FROM forecasts").use {
                    assertTrue(it.next())
                    assertEquals(85, it.getInt(1))
                    it.getInt(2); assertTrue("old rows carry no combined chance", it.wasNull())
                }
            }
        }
    }
}
