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
 * Desktop's side of `:shared` [ForecastSyncOrder] (plans/261128-uniform-forecast-sync.md): what each
 * daemon fetch path tells [DaemonRuntime.runForecastSync] ([DesktopSyncRequest]), looking or not, and a
 * watched resume through the real repository,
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

    private val effective = listOf("NWS", "OPEN_METEO")

    private fun order(request: DesktopSyncRequest, looking: Boolean) = ForecastSyncOrder.of(request.trigger(looking))

    @Test
    fun `launch - a switch is targeted and a picker move a location change either way, the rest watched only while looking`() {
        val switch = DesktopSyncRequest.forLaunch(SOURCE_CYCLE_REASON, "NWS", effective)
        val move = DesktopSyncRequest.forLaunch(LOCATION_CHANGE_REASON, "NWS", effective)
        for (looking in listOf(true, false)) {
            assertEquals(SyncTrigger.USER_TARGETED, switch.trigger(looking))
            assertEquals(SyncTrigger.USER_LOCATION_CHANGE, move.trigger(looking))
        }
        assertEquals(setOf("NWS"), switch.servedSourceIds)
        assertEquals(effective.toSet(), move.servedSourceIds)
        for (reason in listOf(STARTUP_REASON, "resume", "network", "actuals_provider_change")) {
            val launch = DesktopSyncRequest.forLaunch(reason, "NWS", effective)
            println("launch reason=$reason looking -> ${ForecastSyncOrder.line(launch.trigger(true), launch.reason)}")
            assertEquals(reason, SyncTrigger.WATCHED, launch.trigger(someoneLooking = true))
            assertEquals(reason, SyncTrigger.ROUTINE, launch.trigger(someoneLooking = false))
            assertEquals(effective.toSet(), launch.servedSourceIds)
        }
    }

    @Test
    fun `cadence fetches paint first only while someone is looking - the uniform rule`() {
        val loop = DesktopSyncRequest.forCadence("NWS", "forecast_loop")
        assertEquals(Order.PAINT_FIRST, order(loop, looking = true))
        assertEquals(Order.INLINE, order(loop, looking = false))
        assertEquals(false, loop.userInitiated)
    }

    @Test
    fun `fetch requests and retries - one source paints first, Settings is inline even while looking`() {
        val one = DesktopSyncRequest.forFetchRequest(request(), effective)
        assertEquals(SyncTrigger.USER_TARGETED, one.trigger(false))
        assertEquals(setOf("NWS"), one.servedSourceIds)
        val settings = DesktopSyncRequest.forFetchRequest(request(observationWindow = true), effective)
        assertEquals(SyncTrigger.USER_ALL_SOURCES, settings.trigger(true))
        assertEquals(Order.INLINE, order(settings, looking = true))
        assertTrue(settings.fillObservationHistory)
        val other = DesktopSyncRequest.forSettingsOtherSource("OPEN_METEO", "settings", userRefresh = true)
        assertEquals(Order.INLINE, order(other, looking = true))
        assertEquals(false, other.fillObservationHistory)
        assertEquals(SyncTrigger.USER_LOCATION_CHANGE, DesktopSyncRequest.forFetchRequest(request(userLocationChange = true), effective).trigger(false))
        assertEquals(SyncTrigger.USER_TARGETED, DesktopSyncRequest.forSourceRetry("OPEN_METEO", "source_retry").trigger(false))
    }

    @Test
    fun `a watched resume publishes before the NWS history fill, which the tail runs for every visible source`() = runTest {
        val repo = DesktopWeatherRepository(weatherService, dao, lat, lon, "NWS", currentTimeMillis = { now })
        val events = mutableListOf<String>()
        val tailScope = TestScope(StandardTestDispatcher(testScheduler))
        val tailRuns = mutableListOf<Set<String>>()
        val tail = DesktopPostSyncTail(tailScope) { ids, _ -> tailRuns += ids }
        val host = DesktopTargetedSyncHost(
            repo = repo,
            weatherDao = dao,
            tail = tail,
            visibleSources = { setOf("NWS", "OPEN_METEO") },
            userSyncActive = { false },
            publish = { events += "republish" },
            paint = { events += "paint" },
        )
        assertEquals(Order.PAINT_FIRST, order(DesktopSyncRequest.forLaunch("resume", "NWS", effective), looking = true))

        // What DaemonRuntime.runForecastSync runs for a watched resume (refreshPaintFirst).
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
