package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopSourceRetryState
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.ForecastHorizonCadence.Horizon
import com.weatherwidget.data.remote.ForecastHorizonCoverage
import com.weatherwidget.shared.util.SourceRetry
import com.weatherwidget.test.category.ShortDuration
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId

/**
 * Real SQLite integration test for WeatherAPI's midnight-rollover lag on desktop:
 * a fetch 12 s after local midnight returning `[yesterday, today, tomorrow]` persists today &
 * tomorrow cleanly, reports [ForecastHorizonCoverage.Shortfall], arms [SourceRetry] without being
 * clobbered by same-millisecond `REFRESH` ordering, advances `attempt` on a second stale retry, and
 * heals + clears the retry once the rolled-over `[today, today+1, today+2]` arrives.
 */
@Category(ShortDuration::class)
class DesktopIncompleteHorizonRetryIntegrationTest {
    private val tempDbPath = Files.createTempFile("weather-incomplete-horizon-test", ".db")
    private val database = DesktopWeatherDatabase(tempDbPath).apply { initialize() }
    private val dao = DesktopWeatherDao(database)
    private val retryState = DesktopSourceRetryState(dao)
    private val service = mockk<WeatherApiClient>(relaxed = true)
    private val lat = 37.4166
    private val lon = -122.0889
    private val source = WeatherSource.WEATHER_API.id
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.of(2026, 12, 31)
    private val midnightPlus12s = today.atTime(0, 0, 12).atZone(zone).toInstant().toEpochMilli()

    @After
    fun teardown() {
        database.getConnection().close()
        Files.deleteIfExists(tempDbPath)
    }

    private fun rawForDays(vararg dates: LocalDate): RawFetch {
        val daily = dates.map { d ->
            DailyForecast(date = d.toString(), highTemp = 56f, lowTemp = 45f, condition = "Cloudy")
        }
        val hourly = dates.map { d ->
            HourlyForecast(
                dateTime = d.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(),
                temperature = 52f,
                condition = "Cloudy",
            )
        }
        return RawFetch(daily = daily, hourly = hourly)
    }

    @Test
    fun `midnight rollover shortfall arms retry across same-ms REFRESH, advances on repeat, and clears on rolled-over reply`() = runBlocking {
        var wakes = 0
        val retryHost = DesktopSourceRetryHost(dao, charging = { true }, screenOn = { true }) { wakes++ }
        val repo = DesktopWeatherRepository(service, dao, lat, lon, source, currentTimeMillis = { midnightPlus12s })

        // Fetch 1 at 00:00:12: WeatherAPI returns [Dec 30, Dec 31, Jan 1] (missing Jan 2 / Saturday).
        coEvery { service.fetchForecast() } returns rawForDays(today.minusDays(1), today, today.plusDays(1))
        val prior1 = retryState.pending(source)
        val outcome1 = repo.refreshWithOutcome(now = midnightPlus12s, reason = "source_change", horizon = Horizon.LONG)

        val shortfall1 = outcome1.horizonShortfall
        assertNotNull("must detect missing today+2", shortfall1)
        assertEquals(ForecastHorizonCoverage.REASON_MIDNIGHT_ROLLOVER, shortfall1!!.reason)
        assertEquals(today.plusDays(2), shortfall1.expectedMaxDate)

        // Persist check: today & tomorrow stored cleanly, yesterday dropped, Saturday still absent.
        assertEquals(
            setOf(today.toString(), today.plusDays(1).toString()),
            dao.getDailyForecasts(lat, lon, source).map { it.date }.toSet(),
        )

        // Arm retry immediately after REFRESH (potentially same ms): row-id comparison keeps it active.
        dao.log(ForecastHorizonCoverage.LOG_TAG, ForecastHorizonCoverage.logMessage(source, shortfall1), "WARN")
        val retryAt1 = SourceRetry.onIncompleteHorizon(retryHost, source, prior1, "source_change", midnightPlus12s)
        assertNotNull(retryAt1)
        assertEquals(1, wakes)
        assertEquals(1, retryState.pending(source)?.attempt)
        assertEquals(SourceRetry.DELAYS_MS[0], retryState.pending(source)?.delayMs)

        // Retry 1 fires 20 s later, still stale -> advances attempt 1 -> 2 (60 s delay).
        val retry2Now = retryAt1!!
        val prior2 = retryState.pending(source)
        retryState.consume(source)
        val outcome2 = repo.refreshWithOutcome(now = retry2Now, reason = SourceRetry.REASON, horizon = Horizon.LONG)
        assertNotNull(outcome2.horizonShortfall)
        val retryAt2 = SourceRetry.onIncompleteHorizon(retryHost, source, prior2, SourceRetry.REASON, retry2Now)
        assertNotNull(retryAt2)
        assertEquals(2, retryState.pending(source)?.attempt)
        assertEquals(SourceRetry.DELAYS_MS[1], retryState.pending(source)?.delayMs)

        // Retry 2 fires 60 s later: WeatherAPI has rolled over to [Dec 31, Jan 1, Jan 2].
        val retry3Now = retryAt2!!
        retryState.consume(source)
        coEvery { service.fetchForecast() } returns rawForDays(today, today.plusDays(1), today.plusDays(2))
        val outcome3 = repo.refreshWithOutcome(now = retry3Now, reason = SourceRetry.REASON, horizon = Horizon.LONG)
        assertNull("rolled-over 3-day reply must have no shortfall", outcome3.horizonShortfall)

        // Saturday is now stored, and the new REFRESH row clears the pending retry.
        val storedDates = dao.getDailyForecasts(lat, lon, source).map { it.date }.toSet()
        assertTrue("Saturday 2027-01-02 must now be stored: $storedDates", today.plusDays(2).toString() in storedDates)
        assertNull("successful complete fetch clears pending retry", retryState.pending(source))
    }
}
