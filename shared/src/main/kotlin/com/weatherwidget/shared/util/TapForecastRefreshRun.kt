package com.weatherwidget.shared.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

/**
 * A forecast refresh of one source that a tap started (a widget source toggle, a stale-source tap, a
 * desktop source refresh): the rule both platforms run.
 *
 * The fetch starts at once, in the app's own process, on the [UserRefreshRunner] — never only as a
 * scheduled job. Android used to hand it to WorkManager, chained behind whatever forced sync was
 * unfinished; on the Fold 4 (2026-11-30) Samsung stopped that head job (`stop_reason=11`), refused
 * to start the app's jobs again, and every later source tap waited BLOCKED behind it while its banner
 * said "queued" (plans/261130-tap-forecast-refresh-survives-samsung-job-stop.md).
 *
 * The platform may also arm a deferred retry ([Host.armFallback]) for when the process is frozen or
 * killed mid-fetch: Android keeps one WorkManager request per source, which skips itself once this
 * fetch has succeeded. Desktop has none.
 *
 * One fetch per source at a time: a second tap on a source being fetched says so (IN_PROGRESS)
 * instead of starting another. Different sources never wait on each other here; the repository's own
 * lock serializes the network calls.
 */
class TapForecastRefreshRun(private val clock: () -> Long) {

    /** The platform's deferred retry for one source, as [Host.armFallback] found or left it. */
    data class Fallback(val state: State, val detail: String = "") {
        enum class State(val logValue: String) {
            /** The platform has no deferred retry (desktop). */
            NONE("none"),
            /** Newly scheduled. */
            ARMED("armed"),
            /** One was already waiting for this source; it is kept. */
            PENDING("pending"),
            /** One was waiting but had been stopped by the system and not restarted ([detail] says how). */
            STALLED("stalled"),
            /** Scheduling it failed ([detail]); the inline fetch still runs. */
            FAILED("failed"),
        }
    }

    interface Host {
        fun armFallback(sourceId: String, reason: String): Fallback

        /** Fetches [sourceId] (forced) and paints. False when the fetch ran but did not succeed. */
        suspend fun fetch(sourceId: String, reason: String): Boolean

        /** After [fetch] ends either way ([error] when it threw). */
        suspend fun onFinished(sourceId: String, ok: Boolean, elapsedMs: Long, error: Throwable?) {}

        fun log(tag: String, message: String, level: String)
    }

    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    /** Deterministic test hook invoked right before suspending on an active fetch. */
    @Volatile
    var onAwaitInFlightForTesting: ((String) -> Unit)? = null

    fun isInFlight(sourceId: String): Boolean = inFlight.containsKey(sourceId)

    /**
     * If an in-process fetch for [sourceId] is currently active, suspends until it finishes and
     * returns whether it succeeded. Returns `null` when no in-process fetch is running (already
     * finished, or a fresh process after kill).
     */
    suspend fun awaitInFlight(sourceId: String): Boolean? {
        val deferred = inFlight[sourceId] ?: return null
        onAwaitInFlightForTesting?.invoke(sourceId)
        return deferred.await()
    }

    /** Starts the fetch and returns the notice for the tap; the fetch outlives the caller. */
    fun request(
        host: Host,
        runner: UserRefreshRunner,
        sourceId: String,
        sourceName: String?,
        reason: String,
    ): RefreshNotice {
        val done = CompletableDeferred<Boolean>()
        if (inFlight.putIfAbsent(sourceId, done) != null) {
            host.log(TAG, "source=$sourceId reason=$reason phase=skip cause=in_flight", "INFO")
            return RefreshNotice.NotQueued(RefreshNotice.Reason.IN_PROGRESS, sourceName = sourceName)
        }
        val fallback = try {
            host.armFallback(sourceId, reason)
        } catch (e: Exception) {
            Fallback(Fallback.State.FAILED, "${e::class.simpleName}: ${e.message}")
        }
        if (fallback.state == Fallback.State.STALLED) {
            host.log(STALLED_TAG, "source=$sourceId reason=$reason ${fallback.detail}", "WARN")
        }
        val startMs = clock()
        host.log(
            TAG,
            "source=$sourceId reason=$reason phase=start fallback=${fallback.state.logValue}" +
                fallback.detail.takeIf { it.isNotEmpty() && fallback.state == Fallback.State.FAILED }?.let { " detail=$it" }.orEmpty(),
            "INFO",
        )
        try {
            runner.start("tap_forecast:$sourceId") { runFetch(host, sourceId, reason, startMs, done) }
        } catch (e: Exception) {
            inFlight.remove(sourceId, done)
            done.complete(false)
            throw e
        }
        return RefreshNotice.Queued(RefreshNotice.Kind.FORECAST, sourceName)
    }

    private suspend fun runFetch(
        host: Host,
        sourceId: String,
        reason: String,
        startMs: Long,
        done: CompletableDeferred<Boolean>,
    ) {
        var ok = false
        var error: Throwable? = null
        try {
            ok = host.fetch(sourceId, reason)
        } catch (e: CancellationException) {
            host.log(TAG, "source=$sourceId reason=$reason phase=cancelled ms=${clock() - startMs}", "INFO")
            throw e
        } catch (e: Exception) {
            error = e
        } finally {
            inFlight.remove(sourceId, done)
            done.complete(ok)
        }
        val elapsedMs = clock() - startMs
        val outcome = when {
            ok -> "phase=done ms=$elapsedMs"
            error != null -> "phase=failed ms=$elapsedMs ${error::class.simpleName}: ${error.message}"
            else -> "phase=failed ms=$elapsedMs"
        }
        host.log(TAG, "source=$sourceId reason=$reason $outcome", if (ok) "INFO" else "WARN")
        host.onFinished(sourceId, ok, elapsedMs, error)
    }

    companion object {
        const val TAG = "TAP_FORECAST_REFRESH"

        /** A deferred retry the system stopped and never restarted (Samsung Olaf, 2026-11-30). */
        const val STALLED_TAG = "FORCED_SYNC_STALLED"

        /**
         * Zero delay: Android starts the per-source fallback immediately as an expedited
         * `NetworkType.CONNECTED` job while the tap broadcast still has the process unfrozen and
         * network-allowed. That job awaits [awaitInFlight] (zero duplicate fetch) and holds the OS
         * unfreeze + network lease after `goAsync()` releases — preventing Samsung Freecess from
         * freezing the process mid-fetch and deadlocking a delayed `CONNECTED` job on
         * `blockedReasons=c0` (Fold 7 2026-12-22,
         * `plans/261222-tap-forecast-refresh-survives-freecess.md`).
         */
        const val FALLBACK_DELAY_MS = 0L
    }
}
