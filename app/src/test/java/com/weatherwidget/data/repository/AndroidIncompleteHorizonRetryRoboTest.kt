package com.weatherwidget.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.ForecastParts
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.ForecastHorizonCoverage
import com.weatherwidget.data.remote.WeatherApi
import com.weatherwidget.shared.util.SourceRetry
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.widget.BatterySnapshot
import com.weatherwidget.widget.BatterySnapshotProvider
import com.weatherwidget.widget.DataFreshness
import com.weatherwidget.widget.ForecastFetchContext
import com.weatherwidget.widget.WidgetStateManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/**
 * Robolectric + real Room integration test verifying Android's [ForecastFetchCoordinator] detects
 * WeatherAPI's midnight-rollover lag, persists today/tomorrow with zero error state, logs
 * `FORECAST_INCOMPLETE_HORIZON`, advances `SourceRetry` (`1 -> 2`) on a repeated stale reply, and
 * clears the retry once `today+2` arrives.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class AndroidIncompleteHorizonRetryRoboTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: WeatherDatabase
    private lateinit var stateManager: WidgetStateManager
    private val weatherApi: WeatherApi = mockk()
    private val lat = 37.4166
    private val lon = -122.0889
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.of(2026, 12, 31)
    private var nowMs = today.atTime(0, 0, 12).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        db = TestDatabase.create()
        stateManager = WidgetStateManager(context)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.WEATHER_API))
        stateManager.recordSourceFetchSuccess(WeatherSource.WEATHER_API)
        mockkObject(BatterySnapshotProvider)
        every { BatterySnapshotProvider.snapshot(any()) } returns BatterySnapshot(isCharging = true, batteryLevel = 100)
        mockkObject(DataFreshness)
        every { DataFreshness.deviceFetchContext(any(), any()) } returns ForecastFetchContext(
            isCharging = true,
            isScreenInteractive = true,
            batteryLevel = 100,
            activeSourceIds = setOf(WeatherSource.WEATHER_API.id),
        )
    }

    @After
    fun tearDown() {
        unmockkObject(DataFreshness)
        unmockkObject(BatterySnapshotProvider)
        db.close()
    }

    private fun rawForDays(vararg dates: LocalDate): RawFetch = RawFetch(
        daily = dates.map { d ->
            DailyForecast(date = d.toString(), highTemp = 56f, lowTemp = 45f, condition = "Cloudy")
        },
        hourly = dates.map { d ->
            HourlyForecast(
                dateTime = d.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(),
                temperature = 52f,
                condition = "Cloudy",
            )
        },
    )

    private fun coordinator(): ForecastFetchCoordinator = ForecastFetchCoordinator(
        context = context,
        appLogDao = db.appLogDao(),
        openMeteoApi = mockk(relaxed = true),
        weatherApi = weatherApi,
        silurianApi = mockk(relaxed = true),
        widgetStateManager = stateManager,
        tomorrowIoApi = null,
        openWeatherMapApi = null,
        nwsForecastMapper = mockk(relaxed = true),
        snapshotStore = ForecastSnapshotStore(
            forecastDao = db.forecastDao(),
            appLogDao = db.appLogDao(),
            widgetStateManager = stateManager,
            gapFiller = mockk(relaxed = true),
            clock = { nowMs },
        ),
        hourlyStore = HourlyForecastStore(
            hourlyForecastDao = db.hourlyForecastDao(),
            hourlyForecastHistoryDao = db.hourlyForecastHistoryDao(),
            observationDao = db.observationDao(),
            widgetStateManager = stateManager,
            clock = { nowMs },
            appLogDao = db.appLogDao(),
            dailyHistoryDao = db.dailyHistoryDao(),
        ),
        weatherApiHistoryBackfiller = mockk(relaxed = true),
        nwsApiDailyActualsFetcher = null,
        clock = { nowMs },
    )

    @Test
    fun `stale midnight rollover arms SourceRetry without error banner, advances on repeat, and clears on full reply`() = runBlocking {
        // Fetch 1: WeatherAPI returns [Dec 30, Dec 31, Jan 1] at 00:00:12.
        coEvery { weatherApi.getForecast(any(), any(), any()) } returns rawForDays(today.minusDays(1), today, today.plusDays(1))
        val fetchCtx = ForecastFetchContext(
            isCharging = true,
            isScreenInteractive = true,
            batteryLevel = 100,
            activeSourceIds = setOf(WeatherSource.WEATHER_API.id),
        )

        coordinator().fetchFromAllApis(lat, lon, mapOf(WeatherSource.WEATHER_API to ForecastParts.BOTH), fetchCtx)

        // No failure error recorded (so UI shows no error banner), yet retry attempt 1 is armed.
        assertNull("must not record failure error code", stateManager.getSourceLastErrorCode(WeatherSource.WEATHER_API))
        val retry1 = stateManager.getSourceRetry(WeatherSource.WEATHER_API)
        assertNotNull("retry must be armed for missing today+2", retry1)
        assertEquals(1, retry1!!.attempt)
        assertEquals(SourceRetry.DELAYS_MS[0], retry1.delayMs)

        val logs1 = db.appLogDao().getLogsByTag(ForecastHorizonCoverage.LOG_TAG, 10)
        assertEquals(1, logs1.size)
        assertTrue(logs1.single().message.contains("reason=midnight_rollover"))

        // Fetch 2 (retry 1, 20 s later): still stale -> advances attempt 1 -> 2 (60 s delay).
        nowMs = retry1.atMs
        coordinator().fetchFromAllApis(lat, lon, mapOf(WeatherSource.WEATHER_API to ForecastParts.BOTH), fetchCtx)
        val retry2 = stateManager.getSourceRetry(WeatherSource.WEATHER_API)
        assertNotNull(retry2)
        assertEquals(2, retry2!!.attempt)
        assertEquals(SourceRetry.DELAYS_MS[1], retry2.delayMs)

        // Fetch 3 (retry 2, 60 s later): rolled over to [Dec 31, Jan 1, Jan 2] -> clears retry.
        nowMs = retry2.atMs
        coEvery { weatherApi.getForecast(any(), any(), any()) } returns rawForDays(today, today.plusDays(1), today.plusDays(2))
        coordinator().fetchFromAllApis(lat, lon, mapOf(WeatherSource.WEATHER_API to ForecastParts.BOTH), fetchCtx)

        assertNull("complete reply must clear armed retry", stateManager.getSourceRetry(WeatherSource.WEATHER_API))
        val rangeStart = today.minusDays(2).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
        val rangeEnd = today.plusDays(5).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
        val storedDates = db.forecastDao().getForecastsInRangeBySource(rangeStart, rangeEnd, lat, lon, WeatherSource.WEATHER_API.id)
            .map { java.time.Instant.ofEpochMilli(it.targetDate).atZone(java.time.ZoneOffset.UTC).toLocalDate() }
            .toSet()
        assertTrue("Saturday 2027-01-02 must be stored: $storedDates", today.plusDays(2) in storedDates)
    }
}
