package com.weatherwidget.widget

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.FetchMetadata
import com.weatherwidget.data.repository.MetarObservationSource
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.shared.util.TapForecastRefreshRun
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
import org.robolectric.annotation.Config

/**
 * The WorkManager retry armed beside a tap's in-process fetch ([WeatherWidgetWorker.KEY_TAP_FALLBACK]):
 * the real worker, real `FetchMetadata` success marker and a Room app log. It ends at once when the
 * source has been fetched since the tap, and runs the forced fetch when it has not
 * (plans/261130-tap-forecast-refresh-survives-samsung-job-stop.md).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class WeatherWidgetWorkerTapFallbackTest {

    private lateinit var context: Context
    private lateinit var db: WeatherDatabase
    private lateinit var repository: WeatherRepository
    private lateinit var stateManager: WidgetStateManager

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
        WeatherWidgetWorker.startupCooldownProvider = { StartupCooldown(processStartElapsedMs = 0L) }
        WidgetBackfillDeferral.policy.resetForTesting()
        WidgetTargetedSync.run.resetForTesting()
        db = TestDatabase.create()
        ActiveLocationResolver.persist(context, 37.4220, -122.0841)

        repository = mockk(relaxed = true)
        coEvery { repository.getWeatherData(any(), any(), any(), any(), any(), any(), any()) } returns Result.success(emptyList())
        stateManager = mockk(relaxed = true)
        every { stateManager.getVisibleSourcesOrder() } returns listOf(WeatherSource.NWS, WeatherSource.SILURIAN)
    }

    @After
    fun tearDown() {
        WeatherWidgetWorker.startupCooldownProvider = { com.weatherwidget.WeatherWidgetApp.startupCooldown() }
        WidgetBackfillDeferral.policy.resetForTesting()
        WidgetTargetedSync.run.resetForTesting()
        WeatherDatabase.resetInstanceForTesting()
        db.close()
    }

    private fun worker(requestedAtMs: Long): WeatherWidgetWorker {
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
                WeatherWidgetWorker(
                    appContext,
                    workerParameters,
                    repository,
                    stateManager,
                    db.appLogDao(),
                    mockk<GpsResampler>(relaxed = true),
                    mockk<MetarObservationSource>(relaxed = true),
                )
        }
        return TestListenableWorkerBuilder<WeatherWidgetWorker>(context)
            .setInputData(
                workDataOf(
                    WeatherWidgetWorker.KEY_FORCE_REFRESH to true,
                    WeatherWidgetWorker.KEY_TARGET_SOURCE to WeatherSource.SILURIAN.id,
                    WeatherWidgetWorker.KEY_CURRENT_TEMP_REASON to "stale_on_toggle_api",
                    WeatherWidgetWorker.KEY_REQUESTED_AT_MS to requestedAtMs,
                    WeatherWidgetWorker.KEY_TAP_FALLBACK to true,
                ),
            )
            .setWorkerFactory(factory)
            .build()
    }

    private suspend fun markSilurianFetched(atMs: Long) {
        // The marker is keyed by the site the worker resolves, so write it at that site.
        val (lat, lon) = ActiveLocationResolver.resolve(context, stateManager, db.forecastDao())!!
        FetchMetadata.setLastForecastSourceSuccessTime(context, WeatherSource.SILURIAN.id, lat, lon, atMs)
    }

    private suspend fun tapLogs() = db.appLogDao().getRecentLogs(200)
        .filter { it.tag == TapForecastRefreshRun.TAG }
        .map { it.message }

    @Test
    fun `the retry ends at once when the tap's own fetch already succeeded`() = runBlocking<Unit> {
        val requestedAt = System.currentTimeMillis() - 10_000L
        markSilurianFetched(requestedAt + 2_000L)

        val result = worker(requestedAt).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { repository.getWeatherData(any(), any(), any(), any(), any(), any(), any()) }
        val logs = tapLogs()
        println("tap logs=$logs")
        assertEquals(listOf("source=SILURIAN reason=stale_on_toggle_api phase=fallback_skip cause=satisfied"), logs)
    }

    @Test
    fun `the retry runs the forced fetch when the source was not fetched since the tap`() = runBlocking<Unit> {
        val requestedAt = System.currentTimeMillis() - 10_000L
        markSilurianFetched(requestedAt - 60 * 60_000L)

        worker(requestedAt).doWork()

        coVerify(exactly = 1) { repository.getWeatherData(any(), any(), true, any(), WeatherSource.SILURIAN.id, any(), any()) }
        val logs = tapLogs()
        println("tap logs=$logs")
        assertTrue(logs.toString(), logs.single().startsWith("source=SILURIAN reason=stale_on_toggle_api phase=fallback_run attempt="))
    }

    @Test
    fun `the retry awaits an active in-process tap fetch and skips when it succeeds`() = runBlocking<Unit> {
        val requestedAt = System.currentTimeMillis() - 10_000L
        markSilurianFetched(requestedAt - 60 * 60_000L)
        val gate = CompletableDeferred<Boolean>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val runner = com.weatherwidget.shared.util.UserRefreshRunner(scope) { _, _, _ -> }
        val host = object : TapForecastRefreshRun.Host {
            override fun armFallback(sourceId: String, reason: String) =
                TapForecastRefreshRun.Fallback(TapForecastRefreshRun.Fallback.State.ARMED)
            override suspend fun fetch(sourceId: String, reason: String) = gate.await()
            override fun log(tag: String, message: String, level: String) = Unit
        }
        val awaiting = CompletableDeferred<Unit>()
        AndroidTapForecastRefresher.run.onAwaitInFlightForTesting = {
            if (it == WeatherSource.SILURIAN.id) awaiting.complete(Unit)
        }
        try {
            AndroidTapForecastRefresher.run.request(host, runner, WeatherSource.SILURIAN.id, "Silur", "stale_on_toggle_api")
            val workerDeferred = async(Dispatchers.IO) { worker(requestedAt).doWork() }
            withTimeout(5_000) { awaiting.await() }
            assertTrue("fallback worker is waiting on live inline fetch", !workerDeferred.isCompleted)

            gate.complete(true)
            val result = withTimeout(5_000) { workerDeferred.await() }
            assertEquals(ListenableWorker.Result.success(), result)
            coVerify(exactly = 0) { repository.getWeatherData(any(), any(), any(), any(), any(), any(), any()) }
            val logs = tapLogs()
            println("tap logs=$logs")
            assertEquals(
                listOf("source=SILURIAN reason=stale_on_toggle_api phase=fallback_skip cause=inline_succeeded"),
                logs,
            )
        } finally {
            AndroidTapForecastRefresher.run.onAwaitInFlightForTesting = null
            gate.complete(false)
            scope.coroutineContext[Job]!!.cancel()
        }
    }

    @Test
    fun `the retry falls through and runs when the active in-process tap fetch fails`() = runBlocking<Unit> {
        val requestedAt = System.currentTimeMillis() - 10_000L
        markSilurianFetched(requestedAt - 60 * 60_000L)
        val gate = CompletableDeferred<Boolean>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val runner = com.weatherwidget.shared.util.UserRefreshRunner(scope) { _, _, _ -> }
        val host = object : TapForecastRefreshRun.Host {
            override fun armFallback(sourceId: String, reason: String) =
                TapForecastRefreshRun.Fallback(TapForecastRefreshRun.Fallback.State.ARMED)
            override suspend fun fetch(sourceId: String, reason: String) = gate.await()
            override fun log(tag: String, message: String, level: String) = Unit
        }
        val awaiting = CompletableDeferred<Unit>()
        AndroidTapForecastRefresher.run.onAwaitInFlightForTesting = {
            if (it == WeatherSource.SILURIAN.id) awaiting.complete(Unit)
        }
        try {
            AndroidTapForecastRefresher.run.request(host, runner, WeatherSource.SILURIAN.id, "Silur", "stale_on_toggle_api")
            val workerDeferred = async(Dispatchers.IO) { worker(requestedAt).doWork() }
            withTimeout(5_000) { awaiting.await() }
            gate.complete(false)

            withTimeout(5_000) { workerDeferred.await() }
            coVerify(exactly = 1) { repository.getWeatherData(any(), any(), true, any(), WeatherSource.SILURIAN.id, any(), any()) }
            val logs = tapLogs()
            println("tap logs=$logs")
            assertTrue(logs.toString(), logs.any { it.startsWith("source=SILURIAN reason=stale_on_toggle_api phase=fallback_run attempt=") })
        } finally {
            AndroidTapForecastRefresher.run.onAwaitInFlightForTesting = null
            gate.complete(false)
            scope.coroutineContext[Job]!!.cancel()
        }
    }

    @Test
    fun `the retry awaits an active in-process tap fetch even during startup cooldown`() = runBlocking<Unit> {
        // Active startup cooldown (cold process whose paint hasn't finished yet): awaiting an already
        // running inline fetch must NOT defer via SYNC_DEFERRED_STARTUP, or Freecess freezes the fetch.
        WeatherWidgetWorker.startupCooldownProvider = {
            StartupCooldown(processStartElapsedMs = android.os.SystemClock.elapsedRealtime())
        }
        val requestedAt = System.currentTimeMillis() - 1_000L
        markSilurianFetched(requestedAt - 60 * 60_000L)
        val gate = CompletableDeferred<Boolean>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val runner = com.weatherwidget.shared.util.UserRefreshRunner(scope) { _, _, _ -> }
        val host = object : TapForecastRefreshRun.Host {
            override fun armFallback(sourceId: String, reason: String) =
                TapForecastRefreshRun.Fallback(TapForecastRefreshRun.Fallback.State.ARMED)
            override suspend fun fetch(sourceId: String, reason: String) = gate.await()
            override fun log(tag: String, message: String, level: String) = Unit
        }
        val awaiting = CompletableDeferred<Unit>()
        AndroidTapForecastRefresher.run.onAwaitInFlightForTesting = {
            if (it == WeatherSource.SILURIAN.id) awaiting.complete(Unit)
        }
        try {
            AndroidTapForecastRefresher.run.request(host, runner, WeatherSource.SILURIAN.id, "Silur", "stale_on_toggle_api")
            val workerDeferred = async(Dispatchers.IO) { worker(requestedAt).doWork() }
            withTimeout(5_000) { awaiting.await() }
            assertTrue("expedited lease awaits live inline fetch during startup cooldown", !workerDeferred.isCompleted)

            gate.complete(true)
            val result = withTimeout(5_000) { workerDeferred.await() }
            assertEquals(ListenableWorker.Result.success(), result)
            val allLogs = db.appLogDao().getRecentLogs(200)
            assertTrue(
                "must not defer to startup cooldown when awaiting inline fetch: $allLogs",
                allLogs.none { it.tag == "SYNC_DEFERRED_STARTUP" },
            )
            assertEquals(
                listOf("source=SILURIAN reason=stale_on_toggle_api phase=fallback_skip cause=inline_succeeded"),
                tapLogs(),
            )
        } finally {
            AndroidTapForecastRefresher.run.onAwaitInFlightForTesting = null
            gate.complete(false)
            scope.coroutineContext[Job]!!.cancel()
        }
    }
}
