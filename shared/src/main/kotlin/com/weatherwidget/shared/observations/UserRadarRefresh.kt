package com.weatherwidget.shared.observations

import com.weatherwidget.shared.util.Log
import com.weatherwidget.shared.util.StoredDataVersion
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Free, user-triggered radar refresh when the user taps Refresh anywhere (widget, popup, Settings,
 * Forecast Comparison, or a throttled Observations Refresh), even while forecasts are rate-limited
 * (plans/261203-radar-refresh-live-priority-and-user-trigger.md).
 *
 * Throttled independently of [com.weatherwidget.shared.util.UserRefreshThrottle] at [THROTTLE_MS]
 * (2 minutes — matching NOAA's ~2-minute mosaic publish cadence) counted from the site's last
 * radar check ([RadarNowSample.checkedAtMs]), with single-flight protection so rapid taps do not
 * stack concurrent NOAA requests.
 */
class UserRadarRefresh(
    private val sampler: RadarNowSampler,
    private val log: suspend (tag: String, message: String, level: String) -> Unit,
    private val version: StoredDataVersion = StoredDataVersion.process,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val inFlight = AtomicBoolean(false)

    sealed interface Outcome {
        data object InFlight : Outcome
        data class Throttled(val elapsedMs: Long) : Outcome
        data class Refreshed(val refresh: RadarNowSampler.Refresh) : Outcome
        data class Failed(val error: Exception) : Outcome
    }

    /** Whether a user tap now should query NOAA (at least [THROTTLE_MS] since the site's last check). */
    fun due(latitude: Double, longitude: Double): Boolean {
        val last = sampler.current(latitude, longitude) ?: return true
        val elapsed = nowMs() - last.checkedAtMs
        return elapsed < 0L || elapsed >= THROTTLE_MS
    }

    /**
     * Runs a radar refresh when [due] and none is already in flight. Calls [onChanged] when the
     * header's rain-now level or drop count changed. Never throws except on cancellation.
     */
    suspend fun run(
        latitude: Double,
        longitude: Double,
        reason: String,
        onChanged: suspend () -> Unit = {},
    ): Outcome {
        val last = sampler.current(latitude, longitude)
        if (last != null) {
            val elapsed = nowMs() - last.checkedAtMs
            if (elapsed in 0L until THROTTLE_MS) {
                Log.v(TAG, "reason=$reason outcome=throttled elapsedSec=${elapsed / 1000}")
                return Outcome.Throttled(elapsed)
            }
        }
        if (!inFlight.compareAndSet(false, true)) {
            Log.v(TAG, "reason=$reason outcome=in_flight")
            return Outcome.InFlight
        }
        return try {
            val refresh = sampler.refresh(latitude, longitude, reason)
            val after = refresh.after
            if (refresh.changed) {
                version.bump("radar_now level=${after?.level() ?: "none"} drops=${after?.drops() ?: 0}")
                log(
                    RadarNowSampler.TAG,
                    "reason=$reason rgba=${after?.rgbaText()} level=${after?.level() ?: "none"} was=${refresh.before ?: "none"} " +
                        "drops=${after?.drops() ?: 0} wasDrops=${refresh.beforeDrops ?: 0} fromFrame=${refresh.fromFrame}",
                    "INFO",
                )
            }
            refresh.history?.takeIf { it.noteworthy }?.let {
                log(RadarNowSampler.HISTORY_TAG, it.describe(reason), "DEBUG")
                if (it.wet > 0 || it.corroborated > 0) version.bump("radar_history wet=${it.wet} corroborated=${it.corroborated}")
            }
            if (refresh.changed) {
                onChanged()
            }
            Log.v(
                TAG,
                "reason=$reason outcome=refreshed changed=${refresh.changed} level=${after?.level() ?: "none"} drops=${after?.drops() ?: 0}",
            )
            Outcome.Refreshed(refresh)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "reason=$reason outcome=failed error=${e.javaClass.simpleName}:${e.message}")
            Outcome.Failed(e)
        } finally {
            inFlight.set(false)
        }
    }

    companion object {
        const val TAG = "RADAR_USER_REFRESH"

        /** Minimum gap between user-triggered radar reads (matches NOAA's ~2-minute frame cadence). */
        const val THROTTLE_MS = 2 * 60_000L
    }
}
