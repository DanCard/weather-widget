package com.weatherwidget.shared.daily

/**
 * Decides when a [PriorBarDiag.LOG_TAG] (`DAILY_PRIOR_BARS`) line is worth persisting to `app_logs`:
 * the first daily render for a key (`widget-<id>|source` on Android, `desktop|source` on desktop) in
 * this process, then only when its structural [PriorBarDiag.signature] changes (a missing bar
 * appears, a dashed bar turns solid, the setting flips, or midnight rolls the columns).
 *
 * Mirrors [com.weatherwidget.shared.util.HeaderFitChangeLog] so 2-minute widget repaints and
 * Compose recompositions never flood `app_logs`, while state transitions survive logcat rollover
 * and reach 72 h bug reports (`BugReportLogs.KEY_EVENT_TAGS`).
 */
class PriorBarChangeLog {
    private val last = HashMap<String, String>()

    /** True when [signature] differs from the last one recorded for [key] (or none was). */
    @Synchronized
    fun shouldPersist(key: String, signature: String): Boolean {
        if (last[key] == signature) return false
        last[key] = signature
        return true
    }

    @Synchronized
    fun clear() {
        last.clear()
    }
}
