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
}
