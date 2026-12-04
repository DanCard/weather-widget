package com.weatherwidget.shared.observations

import com.weatherwidget.shared.util.StoredDataVersion

/**
 * Reads radar every [INTERVAL_MS] while rain is about: the screen is on and the last read saw an
 * echo within [com.weatherwidget.shared.radar.RadarArea.AREA_HALF_KM] (user, 2026-11-30, option D in
 * plans/261130-rain-now-misses-real-rain.md). The regular runs read every 10 min on a charger and 20
 * on battery, so a shower shorter than that went unseen (2026-11-30 09:01:57 wet frame between the
 * 08:56 and 09:06 runs). Radar only: no current-conditions feeds, no new schedule. Each platform
 * calls [tick] from a screen-on tick it already has (desktop's 60-s presence loop, Android's UI
 * tick); this owns whether a tick reads.
 */
class RadarWatch(
    private val sampler: RadarNowSampler,
    private val log: suspend (tag: String, message: String, level: String) -> Unit,
    private val version: StoredDataVersion = StoredDataVersion.process,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    /**
     * [due] without the site: false when no stored read could make a tick read, so a platform can
     * skip resolving its location on every screen-on tick.
     */
    fun mayBeDue(screenOn: Boolean): Boolean {
        if (!screenOn) return false
        val last = sampler.latest() ?: return false
        return last.areaEcho && nowMs() - last.checkedAtMs >= INTERVAL_MS
    }

    /** Whether a tick now would read: screen on, an echo about, and [INTERVAL_MS] since the last read. */
    fun due(latitude: Double, longitude: Double, screenOn: Boolean): Boolean {
        if (!screenOn) return false
        val last = sampler.current(latitude, longitude) ?: return false
        return last.areaEcho && nowMs() - last.checkedAtMs >= INTERVAL_MS
    }

    /** Reads when [due]; returns the refresh, or null when not due. Never throws except on cancellation. */
    suspend fun tick(latitude: Double, longitude: Double, screenOn: Boolean): RadarNowSampler.Refresh? {
        if (!due(latitude, longitude, screenOn)) return null
        val refresh = sampler.refresh(latitude, longitude, REASON)
        val after = refresh.after
        if (refresh.changed) {
            version.bump("radar_now level=${after?.level() ?: "none"} drops=${after?.drops() ?: 0}")
            log(
                RadarNowSampler.TAG,
                "reason=$REASON rgba=${after?.rgbaText()} level=${after?.level() ?: "none"} was=${refresh.before ?: "none"} " +
                    "drops=${after?.drops() ?: 0} wasDrops=${refresh.beforeDrops ?: 0} fromFrame=${refresh.fromFrame}",
                "INFO",
            )
        }
        refresh.history?.takeIf { it.noteworthy }?.let {
            log(RadarNowSampler.HISTORY_TAG, it.describe(REASON), "DEBUG")
            if (it.wet > 0 || it.corroborated > 0) version.bump("radar_history wet=${it.wet} corroborated=${it.corroborated}")
        }
        return refresh
    }

    companion object {
        /** Between reads while an echo is within the area. */
        const val INTERVAL_MS = 5 * 60_000L
        const val REASON = "radar_watch"
    }
}
