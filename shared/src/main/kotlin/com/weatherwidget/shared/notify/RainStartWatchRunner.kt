package com.weatherwidget.shared.notify

import com.weatherwidget.shared.observations.RainNow

/**
 * Shared orchestration for the one-shot rain-starting alert across Android and desktop.
 *
 * Owns the fast disarmed short-circuit, arm-time priming, state evaluation, disarm-before-notify
 * invariant, and structured `RAIN_START_WATCH` logging so both platforms cannot drift.
 */
class RainStartWatchRunner(
    private val host: Host,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    interface Host {
        fun loadState(): RainStartWatchState
        fun saveState(state: RainStartWatchState)
        suspend fun resolveRainVerdict(lat: Double, lon: Double, nowMs: Long): RainNow.Verdict
        fun strings(): RainStartWatchStrings = RainStartWatchStrings()

        /**
         * Posts the notification and returns a short delivery summary for the `fired` log row
         * (e.g. `posted=true` on Android, `notify=started sound=pw-play` on desktop).
         */
        fun notifyUser(title: String, body: String): String

        /**
         * Full-decision overload so hosts that also display a rich banner (desktop) receive
         * [RainStartWatchDecision.Fire.details] and [detectedAtMs]. Defaults to [notifyUser].
         */
        fun notifyUser(decision: RainStartWatchDecision.Fire, detectedAtMs: Long): String =
            notifyUser(decision.title, decision.body)

        suspend fun log(tag: String, message: String, level: String)
    }

    /**
     * Records whether rain is already falling when the user turns the switch on. If it is, sets
     * `waitingForDry = true` so the next poll does not fire for ongoing rain.
     */
    suspend fun primeOnArm(lat: Double, lon: Double) {
        val state = host.loadState()
        if (!state.armed) return
        val now = nowMs()
        val verdict = host.resolveRainVerdict(lat, lon, now)
        val primed = RainStartWatch.primeOnArm(state, verdict) ?: return
        if (primed.state != state) {
            host.saveState(primed.state)
        }
        val status = if (primed.alreadyRaining) "already_raining" else "dry"
        host.log(LOG_TAG, "baseline $status origin=arm ${verdict.describe(now)}", "INFO")
    }

    /**
     * Evaluates the watch after new observations or radar arrive. Cost when disarmed is a single
     * [Host.loadState] read with no database or radar lookup.
     */
    suspend fun check(lat: Double, lon: Double, origin: String): RainStartWatchDecision {
        val state = host.loadState()
        if (!state.armed) return RainStartWatchDecision.Idle
        val now = nowMs()
        val verdict = host.resolveRainVerdict(lat, lon, now)
        val decision = RainStartWatch.evaluate(state, verdict, host.strings())
        when (decision) {
            is RainStartWatchDecision.Idle -> Unit
            is RainStartWatchDecision.Hold ->
                host.log(LOG_TAG, "hold reason=${decision.reason} origin=$origin ${verdict.describe(now)}", "DEBUG")
            is RainStartWatchDecision.DrySeen -> {
                host.saveState(decision.state)
                host.log(LOG_TAG, "dry_seen origin=$origin ${verdict.describe(now)}", "INFO")
            }
            is RainStartWatchDecision.Fire -> {
                // Disarm BEFORE notifying: a notification that throws or is blocked by OS
                // permission must still be one-shot so it cannot re-fire on every subsequent poll.
                host.saveState(decision.state)
                val delivery = runCatching { host.notifyUser(decision, now) }
                    .getOrElse { "error=${it.message}" }
                host.log(
                    LOG_TAG,
                    "fired level=${decision.level} body=\"${decision.body}\" origin=$origin $delivery ${verdict.describe(now)}",
                    "INFO",
                )
            }
        }
        return decision
    }

    companion object {
        const val LOG_TAG = "RAIN_START_WATCH"
    }
}
