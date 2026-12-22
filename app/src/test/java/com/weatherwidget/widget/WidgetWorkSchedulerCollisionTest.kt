package com.weatherwidget.widget

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.LongDuration
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class WidgetWorkSchedulerCollisionTest {
    @Before
    fun initializeWorkManager() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder()
                // Keep workers enqueued so the test observes collision semantics instead of
                // letting a synchronous WeatherWidgetWorker finish before the second enqueue.
                .setExecutor { _ -> }
                .setTaskExecutor(SynchronousExecutor())
                .build(),
        )
    }

    @Test
    fun `urgent refresh survives existing and delayed work`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WidgetWorkScheduler.enqueueRedundantImmediateSync(
            context,
            reason = "existing",
        )
        val delayed =
            WidgetWorkScheduler.enqueueDelayedStartupSync(
                context = context,
                reason = "startup",
                initialDelayMs = 60_000,
            )
        val urgent =
            WidgetWorkScheduler.enqueueRequiredImmediateSync(
                context = context,
                reason = "urgent",
            )
        val startupIds =
            WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(WidgetWorkScheduler.WORK_NAME_STARTUP_DELAYED)
                .get(5, TimeUnit.SECONDS)
                .map { it.id }
        val updatedOneTimeIds =
            WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(WidgetWorkScheduler.WORK_NAME_ONE_TIME)
                .get(5, TimeUnit.SECONDS)
                .map { it.id }

        assertTrue(startupIds.contains(delayed.id))
        assertTrue(updatedOneTimeIds.contains(urgent.id))
    }

    /**
     * A forced sync for one source never waits on another source's. Targeted requests used to APPEND
     * behind whatever forced sync was unfinished on [WidgetWorkScheduler.WORK_NAME_ONE_TIME]; on the
     * Fold 4 (2026-11-30) Samsung stopped that head and NWS, Silurian and OWM sat BLOCKED behind it
     * (plans/261130-tap-forecast-refresh-survives-samsung-job-stop.md). Each source now has its own
     * unique work; KEEP joins only a sync already forced for that same source.
     */
    @Test
    fun `a forced sync for one source never queues behind another source's`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        fun forced(target: String?) = WidgetWorkScheduler.enqueueForcedSync(
            context, reason = "test", policy = androidx.work.ExistingWorkPolicy.KEEP, targetSourceId = target,
            // Held so it stays pending: undelayed work runs (and fails) at once under the test driver.
            initialDelayMs = 60_000,
        )
        fun unfinished(target: String?) = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(WidgetWorkScheduler.forcedWorkName(target)).get(5, TimeUnit.SECONDS)
            .filterNot { it.state.isFinished }

        assertEquals("weather_widget_forced_OPEN_METEO", forced(WeatherSource.OPEN_METEO.id).uniqueName)
        assertEquals("weather_widget_forced_NWS", forced(WeatherSource.NWS.id).uniqueName)
        forced(WeatherSource.NWS.id)
        assertEquals(WidgetWorkScheduler.WORK_NAME_ONE_TIME, forced(null).uniqueName)

        assertEquals(listOf(WorkInfo.State.ENQUEUED), unfinished(WeatherSource.OPEN_METEO.id).map { it.state })
        assertEquals("a second NWS request joins the first", listOf(WorkInfo.State.ENQUEUED), unfinished(WeatherSource.NWS.id).map { it.state })
        assertEquals(listOf(WorkInfo.State.ENQUEUED), unfinished(null).map { it.state })
        assertEquals(setOf("forced_target:NWS"), unfinished(WeatherSource.NWS.id).single().tags.filter { it.startsWith("forced_target:") }.toSet())
    }

    /** The Fold's sequence: the Refresh button's sync, then three source taps; none of the four may be BLOCKED. */
    @Test
    fun `the Refresh button's sync and three tap retries stay independent`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WidgetWorkScheduler.enqueueForcedSync(
            context, reason = "stale_on_refresh_action_cache_first", policy = androidx.work.ExistingWorkPolicy.KEEP,
            targetSourceId = WeatherSource.WEATHER_API.id, initialDelayMs = 60_000,
        )
        val armed = listOf(WeatherSource.NWS, WeatherSource.SILURIAN, WeatherSource.OPEN_WEATHER_MAP).map {
            WidgetWorkScheduler.armTapForecastFallback(context, it.id, "stale_on_toggle_api").state
        }
        assertEquals(List(3) { com.weatherwidget.shared.util.TapForecastRefreshRun.Fallback.State.ARMED }, armed)

        val states = listOf(WeatherSource.WEATHER_API, WeatherSource.NWS, WeatherSource.SILURIAN, WeatherSource.OPEN_WEATHER_MAP)
            .associate { source ->
                source.id to WorkManager.getInstance(context)
                    .getWorkInfosForUniqueWork(WidgetWorkScheduler.forcedWorkName(source.id)).get(5, TimeUnit.SECONDS)
                    .map { it.state }
            }
        println("states=$states")
        states.forEach { (source, s) -> assertEquals("$source waits on nothing", listOf(WorkInfo.State.ENQUEUED), s) }

        assertEquals(
            "a second tap on NWS keeps its retry",
            com.weatherwidget.shared.util.TapForecastRefreshRun.Fallback.State.PENDING,
            WidgetWorkScheduler.armTapForecastFallback(context, WeatherSource.NWS.id, "stale_on_toggle_api").state,
        )
    }

    /** What the Fold's stuck head looked like: ENQUEUED again after one attempt, stopped with reason 11. */
    @Test
    fun `a waiting forced sync that was already stopped once reads as stalled`() {
        fun info(state: WorkInfo.State, attempts: Int, stopReason: Int) = WorkInfo(
            UUID.randomUUID(), state, emptySet(), androidx.work.Data.EMPTY, androidx.work.Data.EMPTY,
            attempts, 0, androidx.work.Constraints.NONE, 0L, null, Long.MAX_VALUE, stopReason,
        )
        val stalled = WidgetWorkScheduler.describeUnfinishedForced(info(WorkInfo.State.ENQUEUED, attempts = 1, stopReason = 11))
        assertEquals(com.weatherwidget.shared.util.TapForecastRefreshRun.Fallback.State.STALLED, stalled.state)
        assertTrue(stalled.detail, stalled.detail.contains("attempts=1 stopReason=11"))

        assertEquals(
            com.weatherwidget.shared.util.TapForecastRefreshRun.Fallback.State.PENDING,
            WidgetWorkScheduler.describeUnfinishedForced(info(WorkInfo.State.ENQUEUED, attempts = 0, stopReason = WorkInfo.STOP_REASON_NOT_STOPPED)).state,
        )
        assertEquals(
            "a retry waiting out its backoff is not stalled",
            com.weatherwidget.shared.util.TapForecastRefreshRun.Fallback.State.PENDING,
            WidgetWorkScheduler.describeUnfinishedForced(info(WorkInfo.State.ENQUEUED, attempts = 2, stopReason = WorkInfo.STOP_REASON_NOT_STOPPED)).state,
        )
        assertEquals(
            "running is not stalled",
            com.weatherwidget.shared.util.TapForecastRefreshRun.Fallback.State.PENDING,
            WidgetWorkScheduler.describeUnfinishedForced(info(WorkInfo.State.RUNNING, attempts = 1, stopReason = WorkInfo.STOP_REASON_NOT_STOPPED)).state,
        )
    }

    @Test
    @android.annotation.SuppressLint("RestrictedApi")
    fun `armTapForecastFallback enqueues immediate expedited CONNECTED work on API 31+ and non-expedited on API 30`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val workDb = androidx.work.impl.WorkManagerImpl.getInstance(context).workDatabase
        val workSpecDao = workDb.workSpecDao()

        val armed35 = WidgetWorkScheduler.armTapForecastFallback(
            context = context,
            sourceId = WeatherSource.TOMORROW_IO.id,
            reason = "stale_on_toggle_api",
            userRefresh = true,
            sdkInt = android.os.Build.VERSION_CODES.S,
        )
        assertEquals(com.weatherwidget.shared.util.TapForecastRefreshRun.Fallback.State.ARMED, armed35.state)

        val tmrwInfo = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(WidgetWorkScheduler.forcedWorkName(WeatherSource.TOMORROW_IO.id))
            .get(5, TimeUnit.SECONDS)
            .single()
        val tmrwSpec = requireNotNull(workSpecDao.getWorkSpec(tmrwInfo.id.toString()))
        assertEquals("immediate so SystemJobService binds before Freecess freezes", 0L, tmrwSpec.initialDelay)
        assertTrue("expedited on API 31+ to bypass Samsung job batching", tmrwSpec.expedited)
        assertEquals(
            "CONNECTED required so Android lifts blockedReasons=0x40",
            androidx.work.NetworkType.CONNECTED,
            tmrwSpec.constraints.requiredNetworkType,
        )
        val tmrwInput = WorkInput.from(tmrwSpec.input)
        assertTrue(tmrwInput.tapFallback)
        assertTrue(tmrwInput.forceRefresh)
        assertTrue(tmrwInput.userRefresh)
        assertEquals(WeatherSource.TOMORROW_IO.id, tmrwInput.targetSourceId)

        val armed30 = WidgetWorkScheduler.armTapForecastFallback(
            context = context,
            sourceId = WeatherSource.NWS.id,
            reason = "stale_on_toggle_api",
            sdkInt = android.os.Build.VERSION_CODES.R,
        )
        assertEquals(com.weatherwidget.shared.util.TapForecastRefreshRun.Fallback.State.ARMED, armed30.state)
        val nwsInfo = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(WidgetWorkScheduler.forcedWorkName(WeatherSource.NWS.id))
            .get(5, TimeUnit.SECONDS)
            .single()
        val nwsSpec = requireNotNull(workSpecDao.getWorkSpec(nwsInfo.id.toString()))
        assertEquals(0L, nwsSpec.initialDelay)
        assertEquals("pre-API-31 has no getForegroundInfo notification", false, nwsSpec.expedited)
        assertEquals(androidx.work.NetworkType.CONNECTED, nwsSpec.constraints.requiredNetworkType)
    }

    @Test
    @android.annotation.SuppressLint("RestrictedApi")
    fun `armTapForecastFallback replaces a STALLED ENQUEUED job with a fresh expedited one but never replaces RUNNING`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val workDb = androidx.work.impl.WorkManagerImpl.getInstance(context).workDatabase
        val workSpecDao = workDb.workSpecDao()

        // 1. STALLED (ENQUEUED, runAttemptCount=1, stopReason=11 — Samsung Olaf stop): replaced safely.
        WidgetWorkScheduler.armTapForecastFallback(context, WeatherSource.TOMORROW_IO.id, "first_tap")
        val stalledId = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(WidgetWorkScheduler.forcedWorkName(WeatherSource.TOMORROW_IO.id))
            .get(5, TimeUnit.SECONDS)
            .single().id
        workDb.openHelper.writableDatabase.execSQL(
            "UPDATE workspec SET run_attempt_count = 1, stop_reason = 11 WHERE id = ?",
            arrayOf(stalledId.toString()),
        )

        val onStalled = WidgetWorkScheduler.armTapForecastFallback(
            context = context,
            sourceId = WeatherSource.TOMORROW_IO.id,
            reason = "second_tap",
            sdkInt = android.os.Build.VERSION_CODES.S,
        )
        assertEquals(
            "still reports STALLED so FORCED_SYNC_STALLED is logged",
            com.weatherwidget.shared.util.TapForecastRefreshRun.Fallback.State.STALLED,
            onStalled.state,
        )
        val afterStalled = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(WidgetWorkScheduler.forcedWorkName(WeatherSource.TOMORROW_IO.id))
            .get(5, TimeUnit.SECONDS)
            .filterNot { it.state.isFinished }
        assertEquals(1, afterStalled.size)
        assertTrue("stalled work was replaced with a fresh work id", afterStalled.single().id != stalledId)
        val replacementSpec = requireNotNull(workSpecDao.getWorkSpec(afterStalled.single().id.toString()))
        assertEquals(0, replacementSpec.runAttemptCount)
        assertEquals(0L, replacementSpec.initialDelay)
        assertTrue(replacementSpec.expedited)

        // 2. RUNNING: never cancelled or replaced (AGENTS.md Rule 5).
        WidgetWorkScheduler.armTapForecastFallback(context, WeatherSource.NWS.id, "running_tap")
        val runningId = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(WidgetWorkScheduler.forcedWorkName(WeatherSource.NWS.id))
            .get(5, TimeUnit.SECONDS)
            .single().id
        workSpecDao.setState(WorkInfo.State.RUNNING, runningId.toString())

        val onRunning = WidgetWorkScheduler.armTapForecastFallback(context, WeatherSource.NWS.id, "second_nws_tap")
        assertEquals(com.weatherwidget.shared.util.TapForecastRefreshRun.Fallback.State.PENDING, onRunning.state)
        val afterRunning = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(WidgetWorkScheduler.forcedWorkName(WeatherSource.NWS.id))
            .get(5, TimeUnit.SECONDS)
            .filterNot { it.state.isFinished }
        assertEquals(listOf(runningId), afterRunning.map { it.id })
        assertEquals(WorkInfo.State.RUNNING, afterRunning.single().state)
    }

    /**
     * The backfill is the one carve-out from this class's APPEND_OR_REPLACE rule (plan 260820).
     *
     * It used to append, which makes a pending backfill a *prerequisite* of the next one: a burst
     * became a serial queue of identical 5-station, 72-hour fetches, and the actuals the user was
     * waiting on sat behind the lot. Six stacked up in five minutes on the emulator. The work is
     * idempotent and carries no callback, so a second request buys nothing.
     */
    @Test
    fun `a second observation backfill collapses into the pending one`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val older =
            WidgetWorkScheduler.enqueueRequiredObservationBackfill(
                context = context,
                latitude = 37.417,
                longitude = -122.089,
                lookbackHours = 72,
                reason = "older_window",
                initialDelayMs = 60_000,
            ).request
        val second =
            WidgetWorkScheduler.enqueueRequiredObservationBackfill(
                context = context,
                latitude = 37.417,
                longitude = -122.089,
                lookbackHours = 72,
                reason = "newer_window",
                initialDelayMs = 60_000,
            )
        assertEquals(
            "a request still inside its delay is pending, not wedged",
            WidgetWorkScheduler.BackfillEnqueueOutcome.KEPT_PENDING,
            second.outcome,
        )

        val retainedIds =
            WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(WidgetWorkScheduler.WORK_NAME_OBSERVATION_BACKFILL)
                .get(5, TimeUnit.SECONDS)
                .map { it.id }

        assertEquals("the burst must not chain", 1, retainedIds.size)
        assertTrue("the pending request is the one that survives", retainedIds.contains(older.id))
    }

    /**
     * The wedge KEEP cannot escape on its own: nothing else in the app cancels
     * [WidgetWorkScheduler.WORK_NAME_OBSERVATION_BACKFILL], so one workspec that is accepted but
     * never dispatched disables observation repair for good. Emulator 2026-09-10 — job 26816 sat
     * ready with every constraint satisfied while the NWS actuals line drew a straight
     * interpolation across an 8-hour hole.
     */
    @Test
    fun `an overdue pending backfill is replaced rather than deferred to`() {
        val nowMs = 1_000_000_000L
        val overdue =
            WidgetWorkScheduler.PendingBackfillWork(
                id = UUID.randomUUID(),
                state = WorkInfo.State.ENQUEUED,
                nextScheduleTimeMs = nowMs - WidgetWorkScheduler.BACKFILL_OVERDUE_GRACE_MS - 60_000L,
            )

        val (outcome, _) =
            WidgetWorkScheduler.decideObservationBackfillEnqueue(listOf(overdue), nowMs)

        assertEquals(WidgetWorkScheduler.BackfillEnqueueOutcome.REPLACED_OVERDUE, outcome)
    }

    @Test
    fun `a backfill still inside its grace is kept`() {
        val nowMs = 1_000_000_000L
        val waiting =
            WidgetWorkScheduler.PendingBackfillWork(
                id = UUID.randomUUID(),
                state = WorkInfo.State.ENQUEUED,
                nextScheduleTimeMs = nowMs - 60_000L,
            )

        val (outcome, _) =
            WidgetWorkScheduler.decideObservationBackfillEnqueue(listOf(waiting), nowMs)

        assertEquals(WidgetWorkScheduler.BackfillEnqueueOutcome.KEPT_PENDING, outcome)
    }

    /**
     * The fetch is idempotent, so cancelling one already talking to the network gains nothing — and
     * cancelling a running worker mid-coroutine is its own hazard.
     */
    @Test
    fun `a running backfill is never replaced however overdue it looks`() {
        val nowMs = 1_000_000_000L
        val running =
            WidgetWorkScheduler.PendingBackfillWork(
                id = UUID.randomUUID(),
                state = WorkInfo.State.RUNNING,
                nextScheduleTimeMs = nowMs - TimeUnit.HOURS.toMillis(6),
            )

        val (outcome, _) =
            WidgetWorkScheduler.decideObservationBackfillEnqueue(listOf(running), nowMs)

        assertEquals(WidgetWorkScheduler.BackfillEnqueueOutcome.KEPT_PENDING, outcome)
    }

    /** Finished work does not hold the unique name, so it must not look like a pending request. */
    @Test
    fun `finished work leaves the name free`() {
        val nowMs = 1_000_000_000L
        val done =
            WidgetWorkScheduler.PendingBackfillWork(
                id = UUID.randomUUID(),
                state = WorkInfo.State.SUCCEEDED,
                nextScheduleTimeMs = Long.MAX_VALUE,
            )

        val (outcome, _) =
            WidgetWorkScheduler.decideObservationBackfillEnqueue(listOf(done), nowMs)

        assertEquals(WidgetWorkScheduler.BackfillEnqueueOutcome.ENQUEUED, outcome)
    }

    /**
     * `Long.MAX_VALUE` is WorkManager's "not scheduled again" sentinel. Subtracting it would make an
     * unscheduled request look hours overdue and replace it on every pass.
     */
    @Test
    fun `an unscheduled pending request is not mistaken for overdue`() {
        val nowMs = 1_000_000_000L
        val unscheduled =
            WidgetWorkScheduler.PendingBackfillWork(
                id = UUID.randomUUID(),
                state = WorkInfo.State.BLOCKED,
                nextScheduleTimeMs = Long.MAX_VALUE,
            )

        val (outcome, _) =
            WidgetWorkScheduler.decideObservationBackfillEnqueue(listOf(unscheduled), nowMs)

        assertEquals(WidgetWorkScheduler.BackfillEnqueueOutcome.KEPT_PENDING, outcome)
    }

    @Test
    fun `settings refresh carries all-sources into the worker input, widget refresh does not`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = WidgetWorkScheduler.enqueueRequiredImmediateSync(
            context = context,
            reason = "settings_manual_refresh",
            userRefresh = true,
            allSources = true,
        )
        val widget = WidgetWorkScheduler.enqueueRequiredImmediateSync(
            context = context,
            reason = "widget_tap_to_refresh",
            userRefresh = true,
        )
        val settingsInput = WorkInput.from(settings.workSpec.input)
        assertTrue(settingsInput.allSources)
        assertTrue(settingsInput.userRefresh)
        assertEquals(false, WorkInput.from(widget.workSpec.input).allSources)
        assertTrue(
            "a deferred settings refresh must not fold into a widget refresh",
            WidgetWorkScheduler.deferredSignature(settings.workSpec.input) != WidgetWorkScheduler.deferredSignature(widget.workSpec.input),
        )
    }
}
