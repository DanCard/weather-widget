package com.weatherwidget.shared.util

import com.weatherwidget.test.category.ShortDuration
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * A tap's one-source forecast refresh starts in-process at once and never waits on another source
 * (Fold 4 2026-11-30: three source taps BLOCKED behind a forced sync Samsung had stopped;
 * plans/261130-tap-forecast-refresh-survives-samsung-job-stop.md).
 */
@Category(ShortDuration::class)
class TapForecastRefreshRunTest {
    private val app = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logs: MutableList<String> = CopyOnWriteArrayList()
    private val now = AtomicLong(1_000L)
    private val runner = UserRefreshRunner(app) { tag, msg, level -> logs += "$tag|$level|$msg" }

    @After
    fun tearDown() {
        app.coroutineContext[Job]!!.cancel()
    }

    private inner class FakeHost(
        var fallback: TapForecastRefreshRun.Fallback = TapForecastRefreshRun.Fallback(TapForecastRefreshRun.Fallback.State.ARMED),
    ) : TapForecastRefreshRun.Host {
        val gates = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
        val fetched: MutableList<String> = CopyOnWriteArrayList()
        val armed: MutableList<String> = CopyOnWriteArrayList()
        val finished = CompletableDeferred<Triple<String, Boolean, Throwable?>>()
        var throwOnFetch: Exception? = null
        var throwOnArm: Exception? = null

        fun gate(sourceId: String): CompletableDeferred<Boolean> = gates.computeIfAbsent(sourceId) { CompletableDeferred() }

        override fun armFallback(sourceId: String, reason: String): TapForecastRefreshRun.Fallback {
            throwOnArm?.let { throw it }
            armed += sourceId
            return fallback
        }

        override suspend fun fetch(sourceId: String, reason: String): Boolean {
            fetched += sourceId
            throwOnFetch?.let { throw it }
            val ok = gate(sourceId).await()
            now.addAndGet(1_500L)
            return ok
        }

        override suspend fun onFinished(sourceId: String, ok: Boolean, elapsedMs: Long, error: Throwable?) {
            finished.complete(Triple(sourceId, ok, error))
        }

        override fun log(tag: String, message: String, level: String) {
            logs += "$tag|$level|$message"
        }
    }

    @Test
    fun `a tap starts its fetch at once and reports it queued`() = runBlocking<Unit> {
        val run = TapForecastRefreshRun(now::get)
        val host = FakeHost()

        val notice = run.request(host, runner, "NWS", "NWS", "stale_on_toggle_api")

        assertEquals(RefreshNotice.Queued(RefreshNotice.Kind.FORECAST, "NWS"), notice)
        assertEquals(listOf("NWS"), host.armed)
        assertTrue(run.isInFlight("NWS"))
        host.gate("NWS").complete(true)
        withTimeout(5_000) { assertEquals(Triple("NWS", true, null), host.finished.await()) }
        assertEquals(listOf("NWS"), host.fetched)
        assertFalse(run.isInFlight("NWS"))
        println("logs=$logs")
        assertTrue(logs.toString(), logs.any { it == "TAP_FORECAST_REFRESH|INFO|source=NWS reason=stale_on_toggle_api phase=start fallback=armed" })
        assertTrue(logs.toString(), logs.any { it == "TAP_FORECAST_REFRESH|INFO|source=NWS reason=stale_on_toggle_api phase=done ms=1500" })
    }

    @Test
    fun `a fetch still running for one source never holds up another source`() = runBlocking<Unit> {
        val run = TapForecastRefreshRun(now::get)
        val host = FakeHost()

        run.request(host, runner, "WEATHER_API", "WAPI", "stale_on_refresh_action")
        val second = run.request(host, runner, "NWS", "NWS", "stale_on_toggle_api")

        assertEquals(RefreshNotice.Queued(RefreshNotice.Kind.FORECAST, "NWS"), second)
        host.gate("NWS").complete(true)
        withTimeout(5_000) { assertEquals("NWS", host.finished.await().first) }
        // WEATHER_API is still fetching: NWS finished first.
        assertTrue(run.isInFlight("WEATHER_API"))
        host.gate("WEATHER_API").complete(true)
    }

    @Test
    fun `a second tap on a source being fetched says in progress and fetches nothing more`() = runBlocking<Unit> {
        val run = TapForecastRefreshRun(now::get)
        val host = FakeHost()

        run.request(host, runner, "NWS", "NWS", "stale_on_toggle_api")
        val again = run.request(host, runner, "NWS", "NWS", "stale_on_toggle_api")

        assertEquals(RefreshNotice.NotQueued(RefreshNotice.Reason.IN_PROGRESS, sourceName = "NWS"), again)
        assertEquals("one arm for one fetch", listOf("NWS"), host.armed)
        host.gate("NWS").complete(true)
        withTimeout(5_000) { host.finished.await() }
        assertEquals(listOf("NWS"), host.fetched)
        assertTrue(logs.toString(), logs.any { it.contains("phase=skip cause=in_flight") })
    }

    @Test
    fun `a stalled deferred retry is logged and the fetch runs inline anyway`() = runBlocking<Unit> {
        val run = TapForecastRefreshRun(now::get)
        val host = FakeHost(
            TapForecastRefreshRun.Fallback(TapForecastRefreshRun.Fallback.State.STALLED, "stopReason=11 attempts=1 ageMin=9"),
        )

        val notice = run.request(host, runner, "SILURIAN", "Silur", "viewing_forecast_stale")

        assertTrue(notice is RefreshNotice.Queued)
        host.gate("SILURIAN").complete(true)
        withTimeout(5_000) { assertTrue(host.finished.await().second) }
        assertTrue(
            logs.toString(),
            logs.any { it == "FORCED_SYNC_STALLED|WARN|source=SILURIAN reason=viewing_forecast_stale stopReason=11 attempts=1 ageMin=9" },
        )
        assertTrue(logs.toString(), logs.any { it.contains("source=SILURIAN") && it.contains("fallback=stalled") })
    }

    @Test
    fun `a failing fallback schedule does not stop the inline fetch`() = runBlocking<Unit> {
        val run = TapForecastRefreshRun(now::get)
        val host = FakeHost().apply { throwOnArm = IllegalStateException("WorkManager not initialized") }

        val notice = run.request(host, runner, "NWS", "NWS", "stale_on_toggle_api")

        assertTrue(notice is RefreshNotice.Queued)
        host.gate("NWS").complete(true)
        withTimeout(5_000) { assertTrue(host.finished.await().second) }
        assertTrue(
            logs.toString(),
            logs.any { it.contains("fallback=failed detail=IllegalStateException: WorkManager not initialized") },
        )
    }

    @Test
    fun `a fetch that throws is logged as failed, frees the source, and reaches onFinished`() = runBlocking<Unit> {
        val run = TapForecastRefreshRun(now::get)
        val host = FakeHost().apply { throwOnFetch = java.io.IOException("timeout") }

        run.request(host, runner, "OPEN_WEATHER_MAP", "OWM", "stale_on_toggle_api")

        val (source, ok, error) = withTimeout(5_000) { host.finished.await() }
        assertEquals("OPEN_WEATHER_MAP", source)
        assertFalse(ok)
        assertTrue(error is java.io.IOException)
        assertFalse(run.isInFlight("OPEN_WEATHER_MAP"))
        assertTrue(logs.toString(), logs.any { it.startsWith("TAP_FORECAST_REFRESH|WARN|") && it.contains("phase=failed") && it.contains("IOException: timeout") })
    }

    @Test
    fun `a fetch that returns false is a failure with no exception`() = runBlocking<Unit> {
        val run = TapForecastRefreshRun(now::get)
        val host = FakeHost()

        run.request(host, runner, "NWS", "NWS", "stale_on_toggle_api")
        host.gate("NWS").complete(false)

        val (_, ok, error) = withTimeout(5_000) { host.finished.await() }
        assertFalse(ok)
        assertEquals(null, error)
        assertTrue(logs.toString(), logs.any { it == "TAP_FORECAST_REFRESH|WARN|source=NWS reason=stale_on_toggle_api phase=failed ms=1500" })
    }

    @Test
    fun `awaitInFlight returns null when idle, suspends on active fetch, and reports outcome`() = runBlocking<Unit> {
        val run = TapForecastRefreshRun(now::get)
        val host = FakeHost()

        assertEquals(null, run.awaitInFlight("WEATHER_API"))

        val awaitingWapi = CompletableDeferred<Unit>()
        run.onAwaitInFlightForTesting = { if (it == "WEATHER_API") awaitingWapi.complete(Unit) }
        run.request(host, runner, "WEATHER_API", "WAPI", "stale_on_toggle_api")
        val awaited = async { run.awaitInFlight("WEATHER_API") }
        withTimeout(5_000) { awaitingWapi.await() }
        assertFalse("still awaiting active inline fetch", awaited.isCompleted)

        host.gate("WEATHER_API").complete(true)
        assertEquals(true, withTimeout(5_000) { awaited.await() })
        assertEquals("idle again after completion", null, run.awaitInFlight("WEATHER_API"))

        // Failure case reports false so a fallback worker retries.
        val failHost = FakeHost()
        val awaitingSilurian = CompletableDeferred<Unit>()
        run.onAwaitInFlightForTesting = { if (it == "SILURIAN") awaitingSilurian.complete(Unit) }
        run.request(failHost, runner, "SILURIAN", "Silur", "stale_on_toggle_api")
        val failAwaited = async { run.awaitInFlight("SILURIAN") }
        withTimeout(5_000) { awaitingSilurian.await() }
        assertFalse("still awaiting active inline fetch", failAwaited.isCompleted)
        failHost.gate("SILURIAN").complete(false)
        assertEquals(false, withTimeout(5_000) { failAwaited.await() })
        assertEquals(null, run.awaitInFlight("SILURIAN"))
    }

    @Test
    fun `fallback starts immediately and sees the source already in flight when armFallback runs`() = runBlocking<Unit> {
        assertEquals(0L, TapForecastRefreshRun.FALLBACK_DELAY_MS)
        val run = TapForecastRefreshRun(now::get)
        var inFlightDuringArm = false
        val gate = CompletableDeferred<Boolean>()
        val host = object : TapForecastRefreshRun.Host {
            override fun armFallback(sourceId: String, reason: String): TapForecastRefreshRun.Fallback {
                inFlightDuringArm = run.isInFlight(sourceId)
                return TapForecastRefreshRun.Fallback(TapForecastRefreshRun.Fallback.State.ARMED)
            }

            override suspend fun fetch(sourceId: String, reason: String): Boolean = gate.await()

            override fun log(tag: String, message: String, level: String) {
                logs += "$tag|$level|$message"
            }
        }

        run.request(host, runner, "TOMORROW_IO", "Tmrw", "stale_on_toggle_api")

        assertTrue("immediate fallback worker must see inFlight before armFallback returns", inFlightDuringArm)
        gate.complete(true)
        withTimeout(5_000) { run.awaitInFlight("TOMORROW_IO") }
    }
}
