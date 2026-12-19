package com.weatherwidget.widget

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.OpenWeatherMapApi
import com.weatherwidget.data.remote.SilurianApi
import com.weatherwidget.data.remote.SourceFetchTable
import com.weatherwidget.data.remote.TomorrowIoApi
import com.weatherwidget.data.remote.WeatherApi
import com.weatherwidget.data.repository.CurrentTempRepository
import com.weatherwidget.data.repository.ForecastRepository
import com.weatherwidget.data.repository.ObservationRepository
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.shared.util.FetchPaintCoalescer
import com.weatherwidget.shared.util.TargetedForecastSyncRun
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end integration test over real Room + real [ForecastRepository] + real [FullSyncPipeline] +
 * real [TargetedForecastSyncRun] for plans/261219-streamline-tap-forecast-fetch-and-wapi-followups.md:
 *
 * 1. Four concurrent `PAINT_FIRST` tap refreshes (`TOMORROW_IO`, `OPEN_WEATHER_MAP`, `SILURIAN`,
 *    `WEATHER_API`) coalesce onto one `NET_FETCH`, defer `WEATHER_API_HISTORY` out of the pre-paint
 *    critical path, and paint widgets **once** (the 3 waiters log `SYNC_PAINT_COALESCED`).
 * 2. When `TargetedForecastSyncRun.runTail` subsequently runs, it executes the deferred
 *    `WEATHER_API_HISTORY` follow-up, stores yesterday's 24 hourly observations in Room, and lets
 *    `DailyBlendRecomputeRun` compute yesterday's `daily_history` row once.
 * 3. If the fetch owner throws before finishing paint, a coalesced waiter falls through and paints.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class FullSyncPipelineCoalescedBurstIntegrationTest {

    private val lat = 37.417
    private val lon = -122.089
    private val zone = ZoneId.systemDefault()

    private lateinit var context: Context
    private lateinit var db: WeatherDatabase
    private lateinit var stateManager: WidgetStateManager
    private lateinit var weatherApi: WeatherApi
    private lateinit var tomorrowIoApi: TomorrowIoApi
    private lateinit var openWeatherMapApi: OpenWeatherMapApi
    private lateinit var silurianApi: SilurianApi
    private lateinit var weatherRepository: WeatherRepository
    private lateinit var painter: WidgetPaintCoordinator
    private lateinit var pipeline: FullSyncPipeline

    private val paintCount = AtomicInteger(0)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            androidx.work.Configuration.Builder()
                .setExecutor { _ -> }
                .setTaskExecutor(SynchronousExecutor())
                .build(),
        )
        WeatherDatabase.setIsTesting(false)
        WidgetBackfillDeferral.policy.resetForTesting()
        WidgetTargetedSync.run.resetForTesting()
        paintCount.set(0)

        db = TestDatabase.create()
        context.getSharedPreferences(WidgetStateManager.getPrefsNameForTesting(), Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("weather_fetch_metadata", Context.MODE_PRIVATE).edit().clear().commit()
        ActiveLocationResolver.persist(context, lat, lon)

        stateManager = WidgetStateManager(context)
        stateManager.setVisibleSourcesOrder(
            listOf(
                WeatherSource.TOMORROW_IO,
                WeatherSource.OPEN_WEATHER_MAP,
                WeatherSource.SILURIAN,
                WeatherSource.WEATHER_API,
            ),
        )

        weatherApi = mockk(relaxed = true)
        tomorrowIoApi = mockk(relaxed = true)
        openWeatherMapApi = mockk(relaxed = true)
        silurianApi = mockk(relaxed = true)

        val nowMs = System.currentTimeMillis()
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val sample = RawFetch(
            daily = listOf(DailyForecast(date = today.toString(), highTemp = 62f, lowTemp = 45f, condition = "Clear")),
            hourly = listOf(HourlyForecast(dateTime = nowMs + 3_600_000L, temperature = 58f, condition = "Clear")),
        )
        coEvery { tomorrowIoApi.getForecast(any(), any(), any()) } returns sample
        coEvery { tomorrowIoApi.getFiveMinuteHistory(any(), any(), any()) } returns RawFetch()
        coEvery { openWeatherMapApi.getForecast(any(), any()) } returns sample
        coEvery { silurianApi.getForecast(any(), any(), any()) } returns sample
        coEvery { weatherApi.getForecast(any(), any()) } returns sample

        val yesterday = today.minusDays(1)
        val yesterdayStart = yesterday.atStartOfDay(zone).toInstant().toEpochMilli()
        val yesterdayHours = (0 until 24).map { h ->
            HourlyForecast(dateTime = yesterdayStart + h * 3_600_000L, temperature = 44f + (h % 14), condition = "Clear")
        }
        coEvery { weatherApi.getHistory(any(), any(), yesterday) } returns RawFetch(hourly = yesterdayHours)

        val observationRepository = ObservationRepository(
            context = context,
            observationDao = db.observationDao(),
            dailyHistoryDao = db.dailyHistoryDao(),
            appLogDao = db.appLogDao(),
            nwsApi = mockk(relaxed = true),
            hourlyForecastDao = db.hourlyForecastDao(),
        )
        val forecastRepository = ForecastRepository(
            context = context,
            forecastDao = db.forecastDao(),
            hourlyForecastDao = db.hourlyForecastDao(),
            hourlyForecastHistoryDao = db.hourlyForecastHistoryDao(),
            appLogDao = db.appLogDao(),
            nwsApi = mockk(relaxed = true),
            openMeteoApi = mockk(relaxed = true),
            weatherApi = weatherApi,
            silurianApi = silurianApi,
            widgetStateManager = stateManager,
            climateNormalDao = db.climateNormalDao(),
            observationDao = db.observationDao(),
            dailyHistoryDao = db.dailyHistoryDao(),
            observationRepository = observationRepository,
            tomorrowIoApi = tomorrowIoApi,
            openWeatherMapApi = openWeatherMapApi,
            nwsForecastMapper = mockk(relaxed = true),
        )
        weatherRepository = WeatherRepository(
            context = context,
            forecastRepository = forecastRepository,
            currentTempRepository = mockk<CurrentTempRepository>(relaxed = true),
            forecastDao = db.forecastDao(),
            appLogDao = db.appLogDao(),
            observationRepository = observationRepository,
        )

        val hourlyLoader = mockk<HourlyForecastLoader>(relaxed = true)
        every { hourlyLoader.currentDisplaySourceIds() } returns listOf(WeatherSource.WEATHER_API.id)
        every { hourlyLoader.hourlySourceIds() } returns listOf(WeatherSource.WEATHER_API.id)
        val dataBundleLoader = mockk<WidgetDataBundleLoader>(relaxed = true)
        painter = mockk(relaxed = true)
        coEvery {
            painter.updateAllWidgets(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            paintCount.incrementAndGet()
        }

        pipeline = FullSyncPipeline(
            context = context,
            weatherRepository = weatherRepository,
            widgetStateManager = stateManager,
            appLogDao = db.appLogDao(),
            gpsResampler = mockk(relaxed = true),
            hourlyForecastLoader = hourlyLoader,
            dataBundleLoader = dataBundleLoader,
            painter = painter,
            metarRefresher = mockk(relaxed = true),
        )
    }

    @After
    fun tearDown() {
        WidgetBackfillDeferral.policy.resetForTesting()
        WidgetTargetedSync.run.resetForTesting()
        WeatherDatabase.resetInstanceForTesting()
        db.close()
    }

    private fun tapInput(source: WeatherSource, requestedAtMs: Long) = WorkInput(
        uiOnlyRefresh = false,
        forceRefresh = true,
        candidateLocationRefresh = false,
        currentTempOnly = false,
        nonPrimaryCurrentTempOnly = false,
        opportunisticCurrentTemp = false,
        currentTempReason = "stale_on_toggle_api",
        targetSourceId = source.id,
        userInteraction = true,
        observationBackfillMode = false,
        backfillLat = Double.NaN,
        backfillLon = Double.NaN,
        backfillHours = 72L,
        backfillReason = "unspecified",
        requestedAtMs = requestedAtMs,
    )

    private val interactiveDevice = DeviceContext(
        batteryLevel = 80,
        isCharging = true,
        isScreenInteractive = true,
        lastFullFetchAgeSeconds = 36_000L,
    )

    @Test
    fun `four concurrent tap syncs paint once, defer WAPI history to the tail, and recompute yesterday there`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val fetchStarted = CompletableDeferred<Unit>()
        val nowMs = System.currentTimeMillis()
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val sample = RawFetch(
            daily = listOf(DailyForecast(date = today.toString(), highTemp = 62f, lowTemp = 45f, condition = "Clear")),
            hourly = listOf(HourlyForecast(dateTime = nowMs + 3_600_000L, temperature = 58f, condition = "Clear")),
        )
        coEvery { tomorrowIoApi.getForecast(any(), any(), any()) } coAnswers {
            fetchStarted.complete(Unit)
            gate.await()
            sample
        }

        // Launch tap #1 first so it owns syncMutex, then taps #2..#4 queue behind it.
        val tapTime = System.currentTimeMillis() - 1_000L
        val t1 = async(Dispatchers.IO) {
            pipeline.run(tapInput(WeatherSource.TOMORROW_IO, tapTime), interactiveDevice) { FullSyncPipeline.STOP_REASON_INLINE }
        }
        fetchStarted.await()
        val t2 = async(Dispatchers.IO) {
            pipeline.run(tapInput(WeatherSource.OPEN_WEATHER_MAP, tapTime), interactiveDevice) { FullSyncPipeline.STOP_REASON_INLINE }
        }
        val t3 = async(Dispatchers.IO) {
            pipeline.run(tapInput(WeatherSource.SILURIAN, tapTime), interactiveDevice) { FullSyncPipeline.STOP_REASON_INLINE }
        }
        val t4 = async(Dispatchers.IO) {
            pipeline.run(tapInput(WeatherSource.WEATHER_API, tapTime), interactiveDevice) { FullSyncPipeline.STOP_REASON_INLINE }
        }
        delay(50)
        gate.complete(Unit)

        val results = awaitAll(t1, t2, t3, t4)
        assertTrue("all 4 succeeded: $results", results.all { it is ListenableWorker.Result.Success })
        assertEquals("only the fetch owner painted all widgets", 1, paintCount.get())
        coVerify(exactly = 0) { weatherApi.getHistory(any(), any(), any()) }

        val logs = db.appLogDao().getRecentLogs(200)
        val coalescedPaintLogs = logs.filter { it.tag == FetchPaintCoalescer.LOG_TAG }
        println("coalescedPaintLogs=${coalescedPaintLogs.map { it.message }}")
        assertEquals("3 coalesced waiters skipped duplicate paints", 3, coalescedPaintLogs.size)
        assertTrue(coalescedPaintLogs.all { "ownerPainted=true" in it.message })

        val tailScheduled = logs.filter { it.tag == TargetedForecastSyncRun.TAG_SYNC && "stage=tail_scheduled" in it.message }
        assertTrue("deferred WAPI history carried in tail_scheduled: ${tailScheduled.map { it.message }}", tailScheduled.any { "WEATHER_API_HISTORY" in it.message })

        // Now run the deferred tail directly as WorkManager would after the settle window.
        val tailRunner = TargetedForecastSyncRun(clock = { 100_000L })
        val host = AndroidTargetedSyncHost(
            context = context,
            weatherRepository = weatherRepository,
            widgetStateManager = stateManager,
            appLogDao = db.appLogDao(),
            metarRefresher = mockk(relaxed = true),
            location = lat to lon,
        )
        val tailOutcome = tailRunner.runTail(
            host,
            setOf(WeatherSource.WEATHER_API.id),
            setOf(SourceFetchTable.FollowUp.WEATHER_API_HISTORY),
        )
        assertEquals(TargetedForecastSyncRun.TailOutcome.RAN, tailOutcome)
        coVerify(exactly = 1) { weatherApi.getHistory(any(), any(), today.minusDays(1)) }

        val yesterday = today.minusDays(1)
        val yStart = yesterday.atStartOfDay(zone).toInstant().toEpochMilli()
        val storedObs = db.observationDao().getObservationsInRange(yStart, yStart + 86_400_000L, lat, lon, setOf(WeatherSource.WEATHER_API.id))
        assertEquals("tail stored 24 WeatherAPI history hours", 24, storedObs.size)
        val yKey = yesterday.toEpochDay() * 86_400_000L
        val historyRows = db.dailyHistoryDao().getExtremesInRange(yKey, yKey, lat, lon)
        assertTrue("tail recomputed yesterday's daily_history row: $historyRows", historyRows.any { it.source == WeatherSource.WEATHER_API.id })
    }

    @Test
    fun `when the fetch owner fails before finishing paint, a coalesced waiter falls through and paints`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val fetchStarted = CompletableDeferred<Unit>()
        val nowMs = System.currentTimeMillis()
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val sample = RawFetch(
            daily = listOf(DailyForecast(date = today.toString(), highTemp = 62f, lowTemp = 45f, condition = "Clear")),
            hourly = listOf(HourlyForecast(dateTime = nowMs + 3_600_000L, temperature = 58f, condition = "Clear")),
        )
        coEvery { tomorrowIoApi.getForecast(any(), any(), any()) } coAnswers {
            fetchStarted.complete(Unit)
            gate.await()
            sample
        }
        coEvery {
            painter.updateAllWidgets(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            if (paintCount.incrementAndGet() == 1) throw RuntimeException("simulated owner paint failure")
        }

        val tapTime = System.currentTimeMillis() - 1_000L
        val owner = async(Dispatchers.IO) {
            pipeline.run(tapInput(WeatherSource.TOMORROW_IO, tapTime), interactiveDevice) { FullSyncPipeline.STOP_REASON_INLINE }
        }
        fetchStarted.await()
        val waiter = async(Dispatchers.IO) {
            pipeline.run(tapInput(WeatherSource.WEATHER_API, tapTime), interactiveDevice) { FullSyncPipeline.STOP_REASON_INLINE }
        }
        delay(50)
        gate.complete(Unit)

        val ownerRes = owner.await()
        val waiterRes = waiter.await()
        assertEquals(ListenableWorker.Result.retry(), ownerRes)
        assertEquals(ListenableWorker.Result.success(), waiterRes)
        assertEquals("waiter fell through and painted once after owner failed", 2, paintCount.get())
        val logs = db.appLogDao().getRecentLogs(100).filter { it.tag == FetchPaintCoalescer.LOG_TAG }
        assertTrue("expected ownerPainted=false log: ${logs.map { it.message }}", logs.any { "ownerPainted=false" in it.message })
    }
}
