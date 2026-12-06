package com.weatherwidget.shared.graph

import com.weatherwidget.shared.util.AgeFormatter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Platform-free formatting for the fetch-dot staleness age label, shared by the Android widget
 * (`TemperatureGraphStyle.formatAgeLabel`) and the desktop graph (`TemperatureGraph`).
 *
 * Shows the age for any non-negative value, but only when the visible window is narrow enough that
 * freshness is meaningful — so it appears in the zoomed-in view and hides in the wide view. Returns
 * null when it should not be drawn. Format: "17m", "1h 5m".
 *
 * Negative ages (clock skew) return null; the Android caller additionally logs a warning before
 * delegating here.
 */
object FetchDotLabel {
    const val AGE_LABEL_MAX_HOURS_SPAN = 12L

    /**
     * Structured, locale-formatted facts behind the fetch-dot staleness age label (`20m`).
     * User-facing prose templates live at each platform boundary (desktop English, Android
     * `strings.xml`) rather than in `:shared`.
     */
    data class AgeDetails(
        val ageMinutes: Long,
        val ageLabel: String,
        val nowTimeText: String,
        val observedTimeText: String,
        val fetchedTimeText: String?,
        val newestStations: List<String>,
    )

    fun formatAgeLabel(
        ageMinutes: Long,
        spanHours: Long,
        maxSpanHours: Long = AGE_LABEL_MAX_HOURS_SPAN,
    ): String? = AgeFormatter.formatFetchDotLabel(ageMinutes, spanHours, maxSpanHours)

    /**
     * Resolves the timing and station facts behind the fetch-dot age label (e.g. `20m` above the
     * observation dot): system clock time, observation timestamp (including seconds whenever
     * sub-minute truncation would otherwise make the minute subtraction look off by one), optional
     * last-fetched time, and distinct newest station IDs.
     *
     * Returns null when [observedAtMs] is invalid or in the future relative to [nowMs], mirroring
     * [formatAgeLabel].
     */
    fun ageDetails(
        observedAtMs: Long,
        nowMs: Long,
        newestStations: List<String> = emptyList(),
        fetchedAtMs: Long? = null,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): AgeDetails? {
        if (observedAtMs <= 0L) return null
        val ageMinutes = (nowMs - observedAtMs) / 60_000L
        val ageLabel = formatAgeLabel(ageMinutes, spanHours = 0L) ?: return null

        fun formatClock(ms: Long, pattern: String): String {
            val zoned = Instant.ofEpochMilli(ms).atZone(zoneId)
            val clock = zoned.format(DateTimeFormatter.ofPattern(pattern, locale))
            val amPm = zoned.format(DateTimeFormatter.ofPattern("a", locale)).lowercase(locale)
            return "$clock $amPm"
        }

        val times = runCatching {
            val wholeMinuteDiff = (nowMs / 60_000L) - (observedAtMs / 60_000L)
            val pattern = if (wholeMinuteDiff != ageMinutes) "h:mm:ss" else "h:mm"
            formatClock(nowMs, pattern) to formatClock(observedAtMs, pattern)
        }.getOrNull() ?: return null
        val (nowTimeText, obsTimeText) = times

        val fetchedTimeText = fetchedAtMs?.takeIf { it > 0L }?.let { ms ->
            runCatching { formatClock(ms, "h:mm") }.getOrNull()
        }

        val stations = newestStations.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return AgeDetails(
            ageMinutes = ageMinutes,
            ageLabel = ageLabel,
            nowTimeText = nowTimeText,
            observedTimeText = obsTimeText,
            fetchedTimeText = fetchedTimeText,
            newestStations = stations,
        )
    }
}
