package com.weatherwidget.widget

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.repository.MetarObservationSource
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.shared.observations.HourlyBackfillGate
import com.weatherwidget.widget.handlers.observationBackfillSiteKey
import com.weatherwidget.shared.observations.NwsGapFillRun
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Real worker + real [WidgetStateManager] + test WorkManager + [HourlyBackfillGate]: the cooldown
 * runs from a backfill that STARTED its fetch. A request dropped before it ran is asked again; an
 * attempt that throws still cools down, so a crashing backfill is not re-requested on every repaint.
 * See plans/261009-observation-backfill-cooldown-starts-when-it-runs.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class ObservationBackfillAttemptIntegrationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: WeatherDatabase
    private lateinit var stateManager: WidgetStateManager
    private val lat = 37.4166
    private val lon = -122.0889
    private val siteKey get() = observationBackfillSiteKey(lat, lon)
    private val requestKey = "NWS_HOURLY_HISTORY_37.417_-122.089"
    private val cooldownMs = 30 * 60_000L

    @Before
    fun setup() {
        WeatherDatabase.setIsTesting(false)
        db = Room.inMemoryDatabaseBuilder(context, WeatherDatabase::class.java).allowMainThreadQueries().build()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build(),
        )
        stateManager = WidgetStateManager(context)
        // Long past any startup cooldown, so the worker runs the backfill handler.
        WeatherWidgetWorker.startupCooldownProvider = { StartupCooldown(processStartElapsedMs = -3_600_000L) }
        // The repaint gate is process-wide: a tap another class recorded moments earlier made the worker
        // defer the backfill ("busy_at_start") and return success (2026-12-01, Long work stealing).
        com.weatherwidget.widget.WidgetTimedRepaintGate.gate.resetForTesting()
    }

    @After
    fun teardown() {
        WeatherWidgetWorker.startupCooldownProvider = { com.weatherwidget.WeatherWidgetApp.startupCooldown() }
        db.close()
    }

    private fun gate() = runBlocking {
        HourlyBackfillGate.decide(
            nowMs = stateManager.fetchStateNowMs(),
            cooldownMs = cooldownMs,
            requestedAtMs = stateManager.missingActualsRequestedAtMs(7, requestKey),
            attemptedAtMs = stateManager.observationBackfillAttemptedAtMs(siteKey),
            attemptTracked = true,
            isPending = { WidgetWorkScheduler.hasUnfinishedObservationBackfill(context) },
        )
    }

    private fun backfillWorker(repository: WeatherRepository, daily: Boolean = false): WeatherWidgetWorker {
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
                WeatherWidgetWorker(
                    appContext, workerParameters, repository, stateManager, db.appLogDao(),
                    mockk<GpsResampler>(relaxed = true), mockk<MetarObservationSource>(relaxed = true),
                )
        }
        val input = Data.Builder()
            .putBoolean(WeatherWidgetWorker.KEY_OBSERVATION_BACKFILL_ONLY, true)
            .putDouble(WeatherWidgetWorker.KEY_BACKFILL_LAT, lat)
            .putDouble(WeatherWidgetWorker.KEY_BACKFILL_LON, lon)
            .putLong(WeatherWidgetWorker.KEY_OBSERVATION_BACKFILL_HOURS, 72L)
            .putString(WeatherWidgetWorker.KEY_OBSERVATION_BACKFILL_REASON, "test_gap")
            .putBoolean(WeatherWidgetWorker.KEY_OBSERVATION_BACKFILL_DAILY, daily)
            .build()
        return TestListenableWorkerBuilder<WeatherWidgetWorker>(context).setInputData(input).setWorkerFactory(factory).build()
    }

    /** Emulator 2026-10-09: the request was consumed by a test process and never reached the fetch. */
    @Test
    fun `a request that never ran is asked again`() {
        stateManager.markMissingActualsRefreshRequested(7, requestKey)

        val decision = gate()

        assertTrue(decision.reason, decision.request)
        assertTrue(decision.reason, decision.reason.startsWith("dropped"))
    }

    @Test
    fun `a backfill that throws still stamps its attempt and cools down`() = runBlocking {
        stateManager.markMissingActualsRefreshRequested(7, requestKey)
        val repository = mockk<WeatherRepository>(relaxed = true)
        coEvery { repository.backfillRecentNwsObservations(any(), any(), any()) } throws IllegalStateException("boom")

        val result = backfillWorker(repository).doWork()

        assertEquals(ListenableWorker.Result.failure(), result)
        assertTrue("attempt stamped before the fetch", stateManager.observationBackfillAttemptedAtMs(siteKey) > 0L)
        val decision = gate()
        assertFalse("a crashed attempt must not be re-requested: ${decision.reason}", decision.request)
        assertTrue(decision.reason, decision.reason.startsWith("cooldown"))
    }

    /**
     * Emulator 2026-10-09 18:14:06: the request came due in a cold process and the startup cooldown
     * re-queued it into the deferred lane, finishing the original as SUCCEEDED. The gate read that as
     * dropped and a second backfill ran 4 s after the first. A deferred backfill is pending work.
     */
    @Test
    fun `a backfill parked by the startup cooldown is pending, not dropped, and is not enqueued twice`() = runBlocking {
        stateManager.markMissingActualsRefreshRequested(7, requestKey)
        val backfillInput = Data.Builder()
            .putBoolean(WeatherWidgetWorker.KEY_OBSERVATION_BACKFILL_ONLY, true)
            .putDouble(WeatherWidgetWorker.KEY_BACKFILL_LAT, lat)
            .putDouble(WeatherWidgetWorker.KEY_BACKFILL_LON, lon)
            .build()
        WidgetWorkScheduler.enqueueStartupDeferred(context, backfillInput, delayMs = 15_000L, excludeId = java.util.UUID.randomUUID())

        val decision = gate()
        assertFalse("deferred replay must count as pending: ${decision.reason}", decision.request)
        assertTrue(decision.reason, decision.reason.startsWith("pending"))

        val enqueue = WidgetWorkScheduler.enqueueRequiredObservationBackfill(
            context, lat, lon, lookbackHours = 72L, reason = "test_gap", initialDelayMs = 15_000L,
        )
        assertEquals("startup_deferred", enqueue.detail)
        val ownLane = androidx.work.WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(WidgetWorkScheduler.WORK_NAME_OBSERVATION_BACKFILL).get()
        assertTrue("no second backfill in its own lane: $ownLane", ownLane.none { !it.state.isFinished })
    }

    /** Desktop 2026-10-27: a Refresh on fresh data ran no fill, so a missed overnight hole stayed. */
    @Test
    fun `a daily gap fill runs the daily pass, not the recent one, and leaves the recent cooldown alone`() = runBlocking {
        val repository = mockk<WeatherRepository>(relaxed = true)
        coEvery { repository.backfillNwsObservationsIfNeeded(lat, lon, any(), "test_gap") } returns
            NwsGapFillRun.Result(needed = emptySet(), remaining = emptySet(), stationsTried = 0, rows = 0, unreachable = false)

        val result = backfillWorker(repository, daily = true).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 1) { repository.backfillNwsObservationsIfNeeded(lat, lon, any(), "test_gap") }
        coVerify(exactly = 0) { repository.backfillRecentNwsObservations(any(), any(), any()) }
        assertEquals("the recent pass's cooldown is not stamped", 0L, stateManager.observationBackfillAttemptedAtMs(siteKey))
    }

    @Test
    fun `a parked daily gap fill neither coalesces with a parked recent backfill nor reads as one`() = runBlocking {
        stateManager.markMissingActualsRefreshRequested(7, requestKey)
        val daily = Data.Builder()
            .putBoolean(WeatherWidgetWorker.KEY_OBSERVATION_BACKFILL_ONLY, true)
            .putBoolean(WeatherWidgetWorker.KEY_OBSERVATION_BACKFILL_DAILY, true)
            .putDouble(WeatherWidgetWorker.KEY_BACKFILL_LAT, lat)
            .putDouble(WeatherWidgetWorker.KEY_BACKFILL_LON, lon)
            .build()
        val recent = Data.Builder()
            .putBoolean(WeatherWidgetWorker.KEY_OBSERVATION_BACKFILL_ONLY, true)
            .putDouble(WeatherWidgetWorker.KEY_BACKFILL_LAT, lat)
            .putDouble(WeatherWidgetWorker.KEY_BACKFILL_LON, lon)
            .build()

        val (dailyOutcome, _) = WidgetWorkScheduler.enqueueStartupDeferred(context, daily, 15_000L, java.util.UUID.randomUUID())
        assertTrue("a parked daily fill is not a pending recent repair", gate().request)
        val (recentOutcome, _) = WidgetWorkScheduler.enqueueStartupDeferred(context, recent, 15_000L, java.util.UUID.randomUUID())

        assertEquals(WidgetWorkScheduler.DeferredEnqueueOutcome.ENQUEUED, dailyOutcome)
        assertEquals(WidgetWorkScheduler.DeferredEnqueueOutcome.ENQUEUED, recentOutcome)
    }

    /**
     * Emulator 2026-12-20: an instrumented test enqueued a delayed observation backfill under
     * testing mode on the production unique name, making the real widget's post-install check see
     * `reason=pending` until `SYNC_SKIP_TEST_ENQUEUED` dropped the test job. Test mode must use
     * `testScopedWorkName` so it never occupies the real app's queue.
     */
    @Test
    fun `test-mode observation backfill uses its own unique lane and never blocks real backfill`() = runBlocking {
        try {
            WeatherDatabase.setIsTesting(true)
            WidgetWorkScheduler.enqueueRequiredObservationBackfill(
                context, 37.422, -122.084, lookbackHours = 72L, reason = "test_widget", initialDelayMs = 20_000L,
            )
            WeatherDatabase.setIsTesting(false)

            assertFalse(
                "real app must not see test-mode backfill as pending",
                WidgetWorkScheduler.hasUnfinishedObservationBackfill(context),
            )
            val real = WidgetWorkScheduler.enqueueRequiredObservationBackfill(
                context, lat, lon, lookbackHours = 27L, reason = "real_widget", initialDelayMs = 15_000L,
            )
            assertEquals(WidgetWorkScheduler.BackfillEnqueueOutcome.ENQUEUED, real.outcome)
        } finally {
            WeatherDatabase.setIsTesting(false)
        }
    }
}
