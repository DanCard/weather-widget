package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.shared.util.ForecastSyncOrder
import com.weatherwidget.shared.util.ForecastSyncOrder.Order
import com.weatherwidget.shared.util.ForecastSyncOrder.SyncTrigger
import com.weatherwidget.shared.util.TargetedForecastSyncRun
import com.weatherwidget.shared.util.TargetedForecastSyncRun.TailState
import com.weatherwidget.test.category.ShortDuration
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.nio.file.Path

/**
 * Desktop's side of `:shared` [ForecastSyncOrder] (plans/261128-shared-forecast-sync-order.md): what each
 * daemon fetch path classifies itself as, and the paint-first catch-up through the real repository,
 * SQLite, [DesktopTargetedSyncHost] and [DesktopPostSyncTail]. Replaces the desktop-only
 * publish → inline 7-day window → publish order and its `ObservationWindowRetry`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Category(ShortDuration::class)
class DesktopForecastSyncOrderTest {

    private lateinit var tempDbPath: Path
    private lateinit var database: DesktopWeatherDatabase
    private lateinit var dao: DesktopWeatherDao
    private val weatherService = mockk<WeatherApiClient>(relaxed = true)

    private val lat = 37.4220
    private val lon = -122.0841
    private val now = (System.currentTimeMillis() / 3600_000L) * 3600_000L

    @Before
    fun setup() {
        tempDbPath = Files.createTempFile("weather-sync-order-test", ".db")
        database = DesktopWeatherDatabase(tempDbPath).apply { initialize() }
        dao = DesktopWeatherDao(database)
        coEvery { weatherService.fetchForecast() } returns RawFetch(hourly = listOf(HourlyForecast(now, 72f, "Clear")))
        coEvery { weatherService.fetchObservationsOnly(any(), any()) } returns RawFetch()
    }

    @After
    fun teardown() {
        database.getConnection().close()
        Files.deleteIfExists(tempDbPath)
        Files.deleteIfExists(DesktopMetarReconcileBootStore.markerFor(tempDbPath))
    }

    private fun request(observationWindow: Boolean = false, userLocationChange: Boolean = false) = FetchRequest(
        kind = FetchRequest.Kind.FORECAST,
        sourceId = "NWS",
        lat = lat,
        lon = lon,
        origin = "test",
        reason = "test",
        userRefresh = true,
        observationWindow = observationWindow,
        userLocationChange = userLocationChange,
    )

    @Test
    fun `launch refreshes all paint first - switch is targeted, a picker move is a location change, the rest catch up`() {
        val cases = mapOf(
            SOURCE_CYCLE_REASON to SyncTrigger.USER_TARGETED,
            LOCATION_CHANGE_REASON to SyncTrigger.USER_LOCATION_CHANGE,
            STARTUP_REASON to SyncTrigger.CATCH_UP,
            "resume" to SyncTrigger.CATCH_UP,
            "network" to SyncTrigger.CATCH_UP,
            "actuals_provider_change" to SyncTrigger.CATCH_UP,
        )
        cases.forEach { (reason, expected) ->
            val trigger = launchSyncTrigger(reason, "NWS")
            println("launch reason=$reason -> ${ForecastSyncOrder.line(trigger, reason)}")
            assertEquals(reason, expected, trigger)
            assertEquals(reason, Order.PAINT_FIRST, ForecastSyncOrder.of(trigger))
        }
    }

    @Test
    fun `fetch requests - one source paints first, Settings refresh data is inline like Android`() {
        assertEquals(SyncTrigger.USER_TARGETED, fetchRequestSyncTrigger(request()))
        assertEquals(SyncTrigger.USER_ALL_SOURCES, fetchRequestSyncTrigger(request(observationWindow = true)))
        assertEquals(Order.INLINE, ForecastSyncOrder.of(fetchRequestSyncTrigger(request(observationWindow = true))))
        assertEquals(SyncTrigger.USER_LOCATION_CHANGE, fetchRequestSyncTrigger(request(userLocationChange = true)))
        assertEquals(SyncTrigger.USER_TARGETED, sourceRetrySyncTrigger("OPEN_METEO"))
    }

    @Test
    fun `a catch-up publishes before the NWS history fill, which the tail runs for every visible source`() = runTest {
        val repo = DesktopWeatherRepository(weatherService, dao, lat, lon, "NWS", currentTimeMillis = { now })
        val events = mutableListOf<String>()
        val tailScope = TestScope(StandardTestDispatcher(testScheduler))
        val tailRuns = mutableListOf<Set<String>>()
        val tail = DesktopPostSyncTail(tailScope) { ids -> tailRuns += ids }
        val host = DesktopTargetedSyncHost(
            repo = repo,
            weatherDao = dao,
            tail = tail,
            visibleSources = { setOf("NWS", "OPEN_METEO") },
            userSyncActive = { false },
            publish = { events += "republish" },
            paint = { events += "paint" },
        )
        val trigger = launchSyncTrigger("resume", "NWS")
        assertEquals(Order.PAINT_FIRST, ForecastSyncOrder.of(trigger))

        // What DaemonRuntime.refreshPaintFirst runs for a launch catch-up.
        repo.refreshWithOutcome(now, deferObservationWindow = true, reason = "launch:resume", deferActuals = true)
        TargetedForecastSyncRun(clock = { now }, wallClock = { now }).onFetched(host, setOf("NWS", "OPEN_METEO"), stored = true)
        println("fast path events=$events tail=${tail.state()}")

        assertEquals(listOf("paint"), events)
        coVerify(exactly = 0) { weatherService.nwsObservationStations() }
        assertEquals(TailState.PENDING, tail.state())
        tailScope.advanceTimeBy(TargetedForecastSyncRun.TAIL_DELAY_MS + 1)
        tailScope.runCurrent()
        assertEquals(listOf(setOf("NWS", "OPEN_METEO")), tailRuns)

        // The tail does the history fill the old inline window did.
        TargetedForecastSyncRun(clock = { now + TargetedForecastSyncRun.TAIL_DELAY_MS }, wallClock = { now })
            .runTail(host, setOf("NWS", "OPEN_METEO"))
        val run = dao.getLatestLogByTagAndMessagePrefix(TargetedForecastSyncRun.TAG_RUN, "sources=")!!
        println("tail run: ${run.message}")
        assertTrue(run.message, "NWS" in run.message && "OPEN_METEO" in run.message)
        coVerify(atLeast = 1) { weatherService.nwsObservationStations() }
    }
}
