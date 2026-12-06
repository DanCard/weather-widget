package com.weatherwidget.shared.util

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Snapshot of the background daemon's planned next fetch instants, shared across the desktop
 * daemon → UI boundary via `~/.cache/weather-widget/fetch-schedule.txt` (same atomic-file pattern
 * as [com.weatherwidget.shared.observations.RadarNowSample]).
 */
data class FetchScheduleSnapshot(
    val observationNextAtMs: Long? = null,
    val observationPaused: Boolean = false,
    val forecastNextAtMs: Long? = null,
    val forecastNextSourceId: String? = null,
    val forecastNextBySourceMs: Map<String, Long> = emptyMap(),
    val updatedAtMs: Long = 0L,
) {
    /** Exact next forecast fetch instant for [sourceId], falling back to the loop's earliest wake. */
    fun forecastNextAtFor(sourceId: String): Long? =
        forecastNextBySourceMs[sourceId] ?: forecastNextAtMs

    fun encode(): String = buildString {
        appendLine("updatedAtMs=$updatedAtMs")
        observationNextAtMs?.let { appendLine("observationNextAtMs=$it") }
        appendLine("observationPaused=$observationPaused")
        forecastNextAtMs?.let { appendLine("forecastNextAtMs=$it") }
        forecastNextSourceId?.takeIf { it.isNotBlank() }?.let { appendLine("forecastNextSourceId=$it") }
        forecastNextBySourceMs.toSortedMap().forEach { (sourceId, atMs) ->
            if (sourceId.isNotBlank() && atMs > 0L) {
                appendLine("forecastSource.$sourceId=$atMs")
            }
        }
    }

    companion object {
        private const val SOURCE_PREFIX = "forecastSource."

        fun decode(text: String): FetchScheduleSnapshot? {
            if (text.isBlank()) return null
            var observationNextAtMs: Long? = null
            var observationPaused = false
            var forecastNextAtMs: Long? = null
            var forecastNextSourceId: String? = null
            val bySource = linkedMapOf<String, Long>()
            var updatedAtMs = 0L
            var sawKnownKey = false

            text.lineSequence().forEach { rawLine ->
                val line = rawLine.trim()
                val eq = line.indexOf('=')
                if (eq <= 0) return@forEach
                val key = line.substring(0, eq)
                val value = line.substring(eq + 1)
                when {
                    key == "updatedAtMs" -> value.toLongOrNull()?.let { updatedAtMs = it; sawKnownKey = true }
                    key == "observationNextAtMs" -> value.toLongOrNull()?.takeIf { it > 0L }?.let {
                        observationNextAtMs = it
                        sawKnownKey = true
                    }
                    key == "observationPaused" -> {
                        observationPaused = value.toBooleanStrictOrNull() ?: false
                        sawKnownKey = true
                    }
                    key == "forecastNextAtMs" -> value.toLongOrNull()?.takeIf { it > 0L }?.let {
                        forecastNextAtMs = it
                        sawKnownKey = true
                    }
                    key == "forecastNextSourceId" -> if (value.isNotBlank()) {
                        forecastNextSourceId = value
                        sawKnownKey = true
                    }
                    key.startsWith(SOURCE_PREFIX) -> {
                        val sourceId = key.removePrefix(SOURCE_PREFIX)
                        val atMs = value.toLongOrNull()?.takeIf { it > 0L }
                        if (sourceId.isNotBlank() && atMs != null) {
                            bySource[sourceId] = atMs
                            sawKnownKey = true
                        }
                    }
                }
            }
            return if (sawKnownKey) {
                FetchScheduleSnapshot(
                    observationNextAtMs = observationNextAtMs,
                    observationPaused = observationPaused,
                    forecastNextAtMs = forecastNextAtMs,
                    forecastNextSourceId = forecastNextSourceId,
                    forecastNextBySourceMs = bySource,
                    updatedAtMs = updatedAtMs,
                )
            } else {
                null
            }
        }
    }
}

/**
 * Pure, locale-aware clock and countdown formatting (with seconds) for fetch schedules.
 * User-facing prose labels live at the platform boundary rather than in `:shared`.
 */
object FetchScheduleFormatter {
    fun formatClockWithSeconds(
        epochMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): String? {
        if (epochMs <= 0L) return null
        return runCatching {
            val zoned = Instant.ofEpochMilli(epochMs).atZone(zoneId)
            val clock = zoned.format(DateTimeFormatter.ofPattern("h:mm:ss", locale))
            val amPm = zoned.format(DateTimeFormatter.ofPattern("a", locale)).lowercase(locale)
            "$clock $amPm"
        }.getOrNull()
    }

    /**
     * Compact duration to a future fetch, always including seconds:
     * `"42s"`, `"9m 42s"`, `"6h 34m 26s"`, or `"0s"` when `remainingMs <= 0`.
     */
    fun formatCountdownWithSeconds(remainingMs: Long): String {
        val totalSeconds = (remainingMs / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return when {
            hours > 0L -> "${hours}h ${minutes}m ${seconds}s"
            minutes > 0L -> "${minutes}m ${seconds}s"
            else -> "${seconds}s"
        }
    }
}
