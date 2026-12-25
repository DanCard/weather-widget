package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.CurrentConditionsRun
import com.weatherwidget.shared.util.DailyHourlyConsistency
import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * End-to-end SQLite + Ktor integration coverage for two Fold 7 log-audit fixes:
 * 1. Tomorrow.io cooling-trend fetches align daily lows to each day's own `00:00..09:00` hourly
 *    minimum, persisting morning lows and emitting zero `DAILY_HOURLY_MISMATCH` rows in `app_logs`.
 * 2. Cancelling [CurrentConditionsRun] through [DesktopCurrentConditionsHost] propagates
 *    [CancellationException] without writing `CURR_FETCH_ERROR` rows to `app_logs`.
 */
@Category(ShortDuration::class)
class TomorrowIoMorningLowAndCancelIntegrationTest {

    private lateinit var tempDbPath: Path
    private lateinit var database: DesktopWeatherDatabase
    private lateinit var dao: DesktopWeatherDao
    private val lat = 37.4168
    private val lon = -122.0889

    @Before
    fun setup() {
        tempDbPath = Files.createTempFile("tomorrow-low-and-cancel-int", ".db")
        database = DesktopWeatherDatabase(tempDbPath).apply { initialize() }
        dao = DesktopWeatherDao(database)
    }

    @After
    fun teardown() {
        database.getConnection().close()
        Files.deleteIfExists(tempDbPath)
    }

    @Test
    fun `Tomorrow_io fetch persists morning-aligned lows and logs zero DAILY_HOURLY_MISMATCH rows`() = runTest {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val day1 = today.plusDays(1)
        val day2 = today.plusDays(2)
        val day3 = today.plusDays(3)
        val nowHour = Instant.now().truncatedTo(ChronoUnit.HOURS)

        fun hourJson(date: LocalDate, hour: Int, temp: Float): String {
            val zdt = date.atTime(hour, 0).atZone(zone)
            return """{"startTime":"${zdt.toOffsetDateTime()}","values":{"temperature":$temp,"weatherCode":1000,"cloudCover":10}}"""
        }

        // Cooling trend mirroring Fold 7 2026-12-19:
        // - day1 morning min = 45.3 (at 02:00), but day1's 06:00..06:00 provider min = 42.1 (day2 03:00)
        // - day2 morning min = 42.0 (at 08:00), but day2's 06:00..06:00 provider min = 38.4 (day3 05:00)
        val hours = buildList {
            for (h in 0..23) {
                add(hourJson(today, h, if (h == 6) 46.0f else 55.0f))
            }
            for (h in 0..23) {
                val temp = when (h) {
                    2 -> 45.3f
                    14 -> 59.4f
                    else -> 49.0f
                }
                add(hourJson(day1, h, temp))
            }
            for (h in 0..23) {
                val temp = when (h) {
                    3 -> 42.1f
                    8 -> 42.0f
                    14 -> 51.2f
                    else -> 46.5f
                }
                add(hourJson(day2, h, temp))
            }
            for (h in 0..12) {
                val temp = when (h) {
                    5 -> 38.4f
                    7 -> 37.0f
                    else -> 42.0f
                }
                add(hourJson(day3, h, temp))
            }
        }

        fun dayJson(date: LocalDate, high: Float, providerMin: Float): String {
            val zdt = date.atTime(6, 0).atZone(zone)
            return """{"startTime":"${zdt.toOffsetDateTime()}","values":{"temperatureMax":$high,"temperatureMin":$providerMin,"weatherCode":1000}}"""
        }

        val forecastPayload = """
            {
              "data": {
                "timelines": [
                  {
                    "timestep": "1d",
                    "intervals": [
                      ${dayJson(today, 59.5f, 45.3f)},
                      ${dayJson(day1, 59.4f, 42.1f)},
                      ${dayJson(day2, 51.2f, 38.4f)},
                      ${dayJson(day3, 50.5f, 37.0f)}
                    ]
                  },
                  {
                    "timestep": "1h",
                    "intervals": [${hours.joinToString(",")}]
                  }
                ]
              }
            }
        """.trimIndent()
        val fiveMinPayload = """
            {"data":{"timelines":[{"timestep":"5m","intervals":[
                {"startTime":"${nowHour.minus(5, ChronoUnit.MINUTES)}","values":{"temperature":54.0,"weatherCode":1000,"cloudCover":10}}
            ]}]}}
        """.trimIndent()

        val engine = MockEngine { request ->
            val timesteps = request.url.parameters.getAll("timesteps").orEmpty()
            respond(
                content = if (timesteps == listOf("5m")) fiveMinPayload else forecastPayload,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val service = DesktopWeatherService(
            latitude = lat,
            longitude = lon,
            weatherSource = WeatherSource.TOMORROW_IO.id,
            apiKeys = mapOf(WeatherSource.TOMORROW_IO.id to "test-key"),
            injectedHttpClient = HttpClient(engine),
        )
        val repository = DesktopWeatherRepository(service, dao, lat, lon, WeatherSource.TOMORROW_IO.id)

        try {
            repository.refresh()

            val storedDaily = dao.getDailyForecasts(lat, lon, WeatherSource.TOMORROW_IO.id)
                .associateBy { LocalDate.parse(it.date) }
            assertEquals(45.3f, storedDaily[day1]!!.lowTemp!!, 0.01f)
            assertEquals(42.0f, storedDaily[day2]!!.lowTemp!!, 0.01f)
            assertEquals(37.0f, storedDaily[day3]!!.lowTemp!!, 0.01f)

            val mismatchLogs = dao.getRecentLogsByTags(listOf(DailyHourlyConsistency.LOG_TAG), 50)
            assertTrue("Expected zero DAILY_HOURLY_MISMATCH rows, got $mismatchLogs", mismatchLogs.isEmpty())
        } finally {
            service.close()
        }
    }

    @Test
    fun `Tomorrow_io cold-front day persists full calendar-day high and evening low with zero mismatches`() = runTest {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val coldFrontDay = today.plusDays(1)
        val partialLastDay = today.plusDays(2)
        val nowHour = Instant.now().truncatedTo(ChronoUnit.HOURS)

        fun hourJson(date: LocalDate, hour: Int, temp: Float): String {
            val zdt = date.atTime(hour, 0).atZone(zone)
            return """{"startTime":"${zdt.toOffsetDateTime()}","values":{"temperature":$temp,"weatherCode":1001,"cloudCover":80}}"""
        }

        // Fold 7 2026-12-25 Sat Dec 26 shape: warm plateau 00:00..09:00 (04:00 peak 56.77, 07:00
        // morning min 56.12, 09:00 06..23 peak 56.44), then cold front dropping to 46.63 at 23:00.
        val hours = buildList {
            for (h in 0..23) add(hourJson(today, h, if (h == 6) 49.1f else 56.0f))
            for (h in 0..23) {
                val temp = when (h) {
                    4 -> 56.77f
                    7 -> 56.12f
                    9 -> 56.44f
                    23 -> 46.63f
                    else -> if (h < 10) 56.3f else 55.5f - (h - 10) * 0.65f
                }
                add(hourJson(coldFrontDay, h, temp))
            }
            for (h in 0..12) {
                add(hourJson(partialLastDay, h, if (h == 7) 39.09f else 43.0f))
            }
        }

        fun dayJson(date: LocalDate, high: Float, providerMin: Float): String {
            val zdt = date.atTime(6, 0).atZone(zone)
            return """{"startTime":"${zdt.toOffsetDateTime()}","values":{"temperatureMax":$high,"temperatureMin":$providerMin,"weatherCode":4001}}"""
        }

        val forecastPayload = """
            {
              "data": {
                "timelines": [
                  {
                    "timestep": "1d",
                    "intervals": [
                      ${dayJson(today, 60.2f, 49.1f)},
                      ${dayJson(coldFrontDay, 56.44f, 40.39f)},
                      ${dayJson(partialLastDay, 59.07f, 38.0f)}
                    ]
                  },
                  {
                    "timestep": "1h",
                    "intervals": [${hours.joinToString(",")}]
                  }
                ]
              }
            }
        """.trimIndent()
        val fiveMinPayload = """
            {"data":{"timelines":[{"timestep":"5m","intervals":[
                {"startTime":"${nowHour.minus(5, ChronoUnit.MINUTES)}","values":{"temperature":53.5,"weatherCode":1001,"cloudCover":50}}
            ]}]}}
        """.trimIndent()

        val engine = MockEngine { request ->
            val timesteps = request.url.parameters.getAll("timesteps").orEmpty()
            respond(
                content = if (timesteps == listOf("5m")) fiveMinPayload else forecastPayload,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val service = DesktopWeatherService(
            latitude = lat,
            longitude = lon,
            weatherSource = WeatherSource.TOMORROW_IO.id,
            apiKeys = mapOf(WeatherSource.TOMORROW_IO.id to "test-key"),
            injectedHttpClient = HttpClient(engine),
        )
        val repository = DesktopWeatherRepository(service, dao, lat, lon, WeatherSource.TOMORROW_IO.id)

        try {
            repository.refresh()

            val storedDaily = dao.getDailyForecasts(lat, lon, WeatherSource.TOMORROW_IO.id)
                .associateBy { LocalDate.parse(it.date) }
            assertEquals(56.77f, storedDaily[coldFrontDay]!!.highTemp!!, 0.01f)
            assertEquals(46.63f, storedDaily[coldFrontDay]!!.lowTemp!!, 0.01f)
            // Partial last day falls back to morningLow for low while keeping 1d high.
            assertEquals(59.07f, storedDaily[partialLastDay]!!.highTemp!!, 0.01f)
            assertEquals(39.09f, storedDaily[partialLastDay]!!.lowTemp!!, 0.01f)

            val mismatchLogs = dao.getRecentLogsByTags(listOf(DailyHourlyConsistency.LOG_TAG), 50)
            assertTrue("Expected zero DAILY_HOURLY_MISMATCH rows, got $mismatchLogs", mismatchLogs.isEmpty())
        } finally {
            service.close()
        }
    }

    @Test
    fun `cancelling CurrentConditionsRun through DesktopCurrentConditionsHost logs no CURR_FETCH_ERROR`() = runTest {
        val host = DesktopCurrentConditionsHost(
            visibleSources = listOf(WeatherSource.NWS),
            displayedSourceIds = setOf(WeatherSource.NWS.id),
            memory = DesktopCurrentConditionsMemory(),
            weatherDao = dao,
            fetch = { throw CancellationException("Job was cancelled") },
            recordFailure = { _, _ -> },
        )
        val runner = CurrentConditionsRun(host = host, radarNow = null)

        try {
            runner.run(lat, lon, source = null, reason = "charging_loop", force = true)
            fail("Expected CancellationException to be rethrown")
        } catch (_: CancellationException) {
            // Expected
        }

        val errorLogs = dao.getRecentLogsByTags(listOf("CURR_FETCH_ERROR"), 50)
        assertTrue("Expected zero CURR_FETCH_ERROR rows on cancellation, got $errorLogs", errorLogs.isEmpty())
    }
}
