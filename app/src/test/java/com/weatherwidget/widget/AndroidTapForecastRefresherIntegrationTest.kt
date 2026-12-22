package com.weatherwidget.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.shared.util.RefreshNotice
import com.weatherwidget.shared.util.TapForecastRefreshRun
import com.weatherwidget.shared.util.UserRefreshRunner
import com.weatherwidget.test.category.MediumDuration
import com.weatherwidget.testutil.TestDatabase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * A tap's one-source forecast refresh through the real [AndroidTapForecastRefresher], `:shared`
 * [TapForecastRefreshRun], [UserRefreshRunner], the worker's [FullSyncPipeline] and real WorkManager
 * and Room: it fetches in this process at once, never waits on another source, and arms a WorkManager
 * retry under the source's own name (Fold 4 2026-11-30: NWS, Silurian and OWM taps BLOCKED behind a
 * WEATHER_API sync Samsung had stopped; plans/261130-tap-forecast-refresh-survives-samsung-job-stop.md).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(MediumDuration::class)
class AndroidTapForecastRefresherIntegrationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val lat = 37.4220
    private val lon = -122.0841

    private lateinit var db: WeatherDatabase
    private lateinit var appLogDao: AppLogDao
    private lateinit var weatherRepository: WeatherRepository
    private lateinit var widgetStateManager: WidgetStateManager
    private lateinit var hourlyForecastLoader: HourlyForecastLoader
    private lateinit var dataBundleLoader: WidgetDataBundleLoader
    private lateinit var painter: WidgetPaintCoordinator
    private lateinit var metarRefresher: MetarObservationRefresher
    private lateinit var scope: CoroutineScope
    private lateinit var refresher: AndroidTapForecastRefresher

    /** Per-source gates: a fetch for a gated source waits until its gate is completed. */
    private val gates = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            androidx.work.Configuration.Builder()
                // Keep the armed retries enqueued so the test can read them; none runs.
                .setExecutor { _ -> }
                .setTaskExecutor(SynchronousExecutor())
                .build(),
        )
        WeatherDatabase.setIsTesting(false)
        db = TestDatabase.create()
        appLogDao = db.appLogDao()
        ActiveLocationResolver.persist(context, lat, lon)
        WidgetTargetedSync.run.resetForTesting()
        WidgetBackfillDeferral.policy.resetForTesting()

        weatherRepository = mockk(relaxed = true)
        widgetStateManager = mockk(relaxed = true)
        hourlyForecastLoader = mockk(relaxed = true)
        dataBundleLoader = mockk(relaxed = true)
        painter = mockk(relaxed = true)
        metarRefresher = mockk(relaxed = true)

        coEvery { weatherRepository.getWeatherData(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            val target = arg<String?>(4)
            target?.let { gates[it]?.await() }
            Result.success(listOf(forecastRow(target ?: WeatherSource.NWS.id)))
        }
        every { widgetStateManager.getVisibleSourcesOrder() } returns
            listOf(WeatherSource.NWS, WeatherSource.SILURIAN, WeatherSource.OPEN_WEATHER_MAP, WeatherSource.WEATHER_API)
        every { hourlyForecastLoader.currentDisplaySourceIds() } returns listOf(WeatherSource.NWS.id)
        every { hourlyForecastLoader.hourlySourceIds() } returns listOf(WeatherSource.NWS.id)
        coEvery { hourlyForecastLoader.load(any(), any(), any(), any()) } returns emptyList<HourlyForecastEntity>()
        coEvery { dataBundleLoader.fetchForecastSnapshots(any(), any()) } returns emptyMap()

        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        refresher = AndroidTapForecastRefresher(
            context = context,
            weatherRepository = weatherRepository,
            widgetStateManager = widgetStateManager,
            appLogDao = appLogDao,
            gpsResampler = mockk(relaxed = true),
            metarObservationSource = mockk(relaxed = true),
            userRefreshRunner = UserRefreshRunner(scope) { tag, message, level -> println("runner $tag $level $message") },
            scope = scope,
        ).apply {
            pipelineForTesting = FullSyncPipeline(
                context = context,
                weatherRepository = weatherRepository,
                widgetStateManager = widgetStateManager,
                appLogDao = appLogDao,
                gpsResampler = mockk(relaxed = true),
                hourlyForecastLoader = hourlyForecastLoader,
                dataBundleLoader = dataBundleLoader,
                painter = painter,
                metarRefresher = metarRefresher,
            )
        }
    }

    @After
    fun tearDown() {
        gates.values.forEach { it.complete(Unit) }
        scope.coroutineContext[Job]!!.cancel()
        WidgetTargetedSync.run.resetForTesting()
        WidgetBackfillDeferral.policy.resetForTesting()
        db.close()
        WeatherDatabase.resetInstanceForTesting()
    }

    @Test
    fun `a tap fetches its source in-process at once and arms a retry under the source's own name`() = runBlocking<Unit> {
        val notice = refresher.request(WeatherSource.NWS.id, "stale_on_toggle_api")

        assertEquals(RefreshNotice.Queued(RefreshNotice.Kind.FORECAST, WeatherSource.NWS.shortDisplayName), notice)
        awaitLog("source=NWS reason=stale_on_toggle_api phase=done")
        coVerify(exactly = 1) { weatherRepository.getWeatherData(any(), any(), true, any(), WeatherSource.NWS.id, any(), any()) }
        val logs = tapLogs()
        println("logs=\n${logs.joinToString("\n")}")
        assertTrue(logs.joinToString("\n"), logs.any { it.startsWith("SYNC_START|") && it.contains("force=true, target=NWS") && it.endsWith("inline=true") })
        assertTrue(logs.joinToString("\n"), logs.any { it == "TAP_FORECAST_REFRESH|source=NWS reason=stale_on_toggle_api phase=start fallback=armed" })

        val retry = forcedWork(WeatherSource.NWS.id).single()
        assertEquals(WorkInfo.State.ENQUEUED, retry.state)
        assertTrue(retry.tags.toString(), "forced_target:NWS" in retry.tags)
        assertTrue("nothing joins the shared chain", oneTimeWork().none { !it.state.isFinished })
    }

    @Test
    fun `taps on three sources each fetch while an earlier source's fetch is still stuck`() = runBlocking<Unit> {
        // The Fold's sequence: WEATHER_API (never finishes here), then NWS, Silurian, OWM.
        gates[WeatherSource.WEATHER_API.id] = CompletableDeferred()
        refresher.request(WeatherSource.WEATHER_API.id, "stale_on_refresh_action_cache_first")
        awaitLog("source=WEATHER_API reason=stale_on_refresh_action_cache_first phase=start")

        for (source in listOf(WeatherSource.NWS, WeatherSource.SILURIAN, WeatherSource.OPEN_WEATHER_MAP)) {
            val notice = refresher.request(source.id, "stale_on_toggle_api")
            assertEquals(RefreshNotice.Queued(RefreshNotice.Kind.FORECAST, source.shortDisplayName), notice)
            awaitLog("source=${source.id} reason=stale_on_toggle_api phase=done")
        }

        assertTrue("WEATHER_API is still fetching", AndroidTapForecastRefresher.run.isInFlight(WeatherSource.WEATHER_API.id))
        for (source in listOf(WeatherSource.WEATHER_API, WeatherSource.NWS, WeatherSource.SILURIAN, WeatherSource.OPEN_WEATHER_MAP)) {
            val states = forcedWork(source.id).map { it.state }
            println("work ${source.id} -> $states")
            assertEquals("${source.id}'s retry waits on nothing", listOf(WorkInfo.State.ENQUEUED), states)
        }
        gates.getValue(WeatherSource.WEATHER_API.id).complete(Unit)
        awaitLog("source=WEATHER_API reason=stale_on_refresh_action_cache_first phase=done")
    }

    @Test
    fun `a second tap on a source still fetching says in progress and arms nothing more`() = runBlocking<Unit> {
        gates[WeatherSource.NWS.id] = CompletableDeferred()
        refresher.request(WeatherSource.NWS.id, "stale_on_toggle_api")
        val again = refresher.request(WeatherSource.NWS.id, "stale_on_toggle_api")

        assertEquals(RefreshNotice.NotQueued(RefreshNotice.Reason.IN_PROGRESS, sourceName = WeatherSource.NWS.shortDisplayName), again)
        gates.getValue(WeatherSource.NWS.id).complete(Unit)
        awaitLog("source=NWS reason=stale_on_toggle_api phase=done")
        assertEquals(1, forcedWork(WeatherSource.NWS.id).size)
        coVerify(exactly = 1) { weatherRepository.getWeatherData(any(), any(), true, any(), WeatherSource.NWS.id, any(), any()) }
    }

    @Test
    fun `a failed fetch is logged and leaves the armed retry in place`() = runBlocking<Unit> {
        coEvery { weatherRepository.getWeatherData(any(), any(), any(), any(), any(), any(), any()) } returns
            Result.failure(java.io.IOException("timeout"))

        refresher.request(WeatherSource.SILURIAN.id, "viewing_forecast_stale")

        awaitLog("source=SILURIAN reason=viewing_forecast_stale phase=failed")
        assertEquals(listOf(WorkInfo.State.ENQUEUED), forcedWork(WeatherSource.SILURIAN.id).map { it.state })
        assertTrue(tapLogs().any { it.startsWith("SYNC_FAILURE|") })
    }

    @Test
    fun `drops inline pipeline fetch in WeatherDatabase testing mode`() = runBlocking<Unit> {
        WeatherDatabase.setIsTesting(true)
        try {
            refresher.request(WeatherSource.NWS.id, "stale_on_refresh_action_cache_first")
            awaitLog("source=NWS reason=stale_on_refresh_action_cache_first phase=done")
            coVerify(exactly = 0) { weatherRepository.getWeatherData(any(), any(), any(), any(), any(), any(), any()) }
        } finally {
            WeatherDatabase.setIsTesting(false)
        }
    }

    @Test
    fun `back-to-back stale-source taps on the shared refresher both paint through real WidgetPaintCoordinator`() = runBlocking<Unit> {
        // Pixel 7 Pro 2026-12-22: cycling through stale sources within 30s (WAPI -> Tmrw -> Meteo)
        // ran inline fetches on the singleton AndroidTapForecastRefresher's shared WidgetPaintCoordinator.
        // The second source's paint must not be throttled after the first source painted.
        val appWidgetManager = mockk<AppWidgetManager>(relaxed = true)
        every { appWidgetManager.getAppWidgetIds(any<ComponentName>()) } returns intArrayOf(88)
        mockkStatic(AppWidgetManager::class)
        mockkObject(WidgetRenderer)
        try {
            every { AppWidgetManager.getInstance(any()) } returns appWidgetManager
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            Shadows.shadowOf(powerManager).setIsInteractive(true)
            every { widgetStateManager.getCurrentDisplaySource(88) } returns WeatherSource.OPEN_METEO
            every { widgetStateManager.getLastInteractedWidgetId() } returns 88

            val paintedSources = java.util.Collections.synchronizedList(mutableListOf<String>())
            coEvery {
                WidgetRenderer.updateWidgetWithData(
                    context = any(),
                    appWidgetManager = any(),
                    appWidgetId = eq(88),
                    weatherList = any(),
                    forecastSnapshots = any(),
                    hourlyForecasts = any(),
                    currentTemps = any(),
                    dailyActualsBySource = any(),
                    repository = any(),
                    uiOnly = eq(false),
                    partialPush = any(),
                    origin = any(),
                    paintOwed = any(),
                )
            } coAnswers {
                val rows = arg<List<com.weatherwidget.data.local.ForecastEntity>>(3)
                paintedSources.add(rows.single().source)
            }

            val realPainter = WidgetPaintCoordinator(
                context = context,
                weatherRepository = weatherRepository,
                widgetStateManager = widgetStateManager,
                appLogDao = appLogDao,
                hourlyForecastLoader = hourlyForecastLoader,
                dataBundleLoader = dataBundleLoader,
                gpsResampler = mockk(relaxed = true),
            )
            refresher.pipelineForTesting = FullSyncPipeline(
                context = context,
                weatherRepository = weatherRepository,
                widgetStateManager = widgetStateManager,
                appLogDao = appLogDao,
                gpsResampler = mockk(relaxed = true),
                hourlyForecastLoader = hourlyForecastLoader,
                dataBundleLoader = dataBundleLoader,
                painter = realPainter,
                metarRefresher = metarRefresher,
            )

            refresher.request(WeatherSource.WEATHER_API.id, "stale_on_toggle_api")
            awaitLog("source=WEATHER_API reason=stale_on_toggle_api phase=done")

            refresher.request(WeatherSource.OPEN_METEO.id, "stale_on_toggle_api")
            awaitLog("source=OPEN_METEO reason=stale_on_toggle_api phase=done")

            println("paintedSources=$paintedSources")
            assertEquals(
                "Both back-to-back inline tap refreshes must paint the widget",
                listOf(WeatherSource.WEATHER_API.id, WeatherSource.OPEN_METEO.id),
                paintedSources.toList(),
            )
        } finally {
            WidgetUpdateTracker.clearForTesting()
            unmockkObject(WidgetRenderer)
            unmockkStatic(AppWidgetManager::class)
        }
    }

    private suspend fun tapLogs(): List<String> =
        appLogDao.getRecentLogs(500).map { "${it.tag}|${it.message}" }

    private suspend fun awaitLog(fragment: String) {
        withTimeout(15_000) {
            while (tapLogs().none { it.startsWith(TapForecastRefreshRun.TAG) && it.contains(fragment) }) delay(20)
        }
    }

    private fun forcedWork(sourceId: String) =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(WidgetWorkScheduler.forcedWorkName(sourceId)).get()

    private fun oneTimeWork() =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(WidgetWorkScheduler.WORK_NAME_ONE_TIME).get()

    private fun forecastRow(sourceId: String) = com.weatherwidget.data.local.ForecastEntity(
        targetDate = System.currentTimeMillis(),
        dateOfPrediction = System.currentTimeMillis(),
        highTemp = 70f,
        lowTemp = 50f,
        condition = "Clear",
        source = sourceId,
        locationLat = lat,
        locationLon = lon,
    )
}
