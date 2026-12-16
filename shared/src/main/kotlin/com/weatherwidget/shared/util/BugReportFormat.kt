package com.weatherwidget.shared.util

import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Bug-report lines shared by the Android report and the desktop mailto body.
 *
 * Log timestamps in a report are device-local. The timezone line lets the reader line them up with
 * the email `Date:` header and with a host-side `sqlite3 ... 'localtime'` query, which silently
 * returns no rows when the host and device zones differ.
 */
object BugReportFormat {
    fun timezoneLine(now: ZonedDateTime = ZonedDateTime.now(ZoneId.systemDefault())): String {
        val offset = now.offset.id.let { if (it == "Z") "+00:00" else it }
        return "Timezone: ${now.zone.id} (UTC$offset)"
    }

    const val SUBJECT_PREFIX = "Weather widget bug report"
    private const val SUBJECT_DESCRIPTION_CHARS = 40

    const val TAG_SETTINGS_OPEN = "SETTINGS_OPEN"
    const val TAG_FULLSCREEN_OPEN = "FULLSCREEN_OPEN"
    const val TAG_HEADER_WRAP = "HEADER_WRAP"

    const val ORIGIN_WIDGET = "widget"
    const val ORIGIN_FULLSCREEN = "fullscreen"
    const val ORIGIN_COMPARISON = "comparison"
    const val ORIGIN_OBSERVATIONS = "observations"
    const val ORIGIN_MAIN = "main"
    const val ORIGIN_SOURCE_ERROR = "source_error"
    const val ORIGIN_DESKTOP = "desktop"
    const val ORIGIN_LAUNCHER = "launcher"

    /**
     * `Weather widget bug report: back button doesn't work (26111801)`, so reports are told apart in
     * the inbox. The description's first line, cut to 40 characters; prefix only when it is blank.
     */
    fun subject(description: String, version: String): String {
        val firstLine = description.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        val short = if (firstLine.length <= SUBJECT_DESCRIPTION_CHARS) {
            firstLine
        } else {
            firstLine.take(SUBJECT_DESCRIPTION_CHARS - 1).trimEnd() + "…"
        }
        return if (short.isEmpty()) "$SUBJECT_PREFIX ($version)" else "$SUBJECT_PREFIX: $short ($version)"
    }

    /**
     * Human-readable summary line naming which widget or screen led into Settings → Bug Report,
     * so multi-widget reports do not need a follow-up asking which widget was affected.
     */
    fun openedFromLine(
        origin: String?,
        widgetId: Int? = null,
        view: String? = null,
        source: String? = null,
    ): String {
        val normalized = origin?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val details = listOfNotNull(view?.takeIf { it.isNotBlank() }, source?.takeIf { it.isNotBlank() })
        if (normalized == ORIGIN_WIDGET && widgetId != null) {
            val suffix = if (details.isEmpty()) "" else " (${details.joinToString(", ")})"
            return "Opened from: Widget #$widgetId$suffix"
        }
        val label = when (normalized) {
            ORIGIN_WIDGET -> "Widget"
            ORIGIN_FULLSCREEN -> "Fullscreen"
            ORIGIN_COMPARISON -> "Forecast comparison"
            ORIGIN_OBSERVATIONS -> "Current observations"
            ORIGIN_MAIN -> "Main app"
            ORIGIN_SOURCE_ERROR -> "Source error details"
            ORIGIN_DESKTOP -> "Desktop"
            ORIGIN_LAUNCHER, null -> "Launcher / unknown"
            else -> normalized
        }
        val parts = buildList {
            if (widgetId != null) add("Widget #$widgetId")
            addAll(details)
        }
        val suffix = if (parts.isEmpty()) "" else " (${parts.joinToString(", ")})"
        return "Opened from: $label$suffix"
    }

    /** Compact [TAG_SETTINGS_OPEN] breadcrumb for `app_logs` and `--- RECENT TAPS ---`. */
    fun settingsOpenLog(
        origin: String?,
        widgetId: Int? = null,
        view: String? = null,
        source: String? = null,
    ): String = buildList {
        add("origin=${origin?.takeIf { it.isNotBlank() } ?: ORIGIN_LAUNCHER}")
        if (widgetId != null) add("widget=$widgetId")
        if (!view.isNullOrBlank()) add("view=$view")
        if (!source.isNullOrBlank()) add("source=$source")
    }.joinToString(" ")

    /** Compact [TAG_FULLSCREEN_OPEN] breadcrumb for `app_logs` and `--- RECENT TAPS ---`. */
    fun fullscreenOpenLog(
        widgetId: Int? = null,
        view: String? = null,
        source: String? = null,
    ): String = buildList {
        add("widget=${widgetId?.toString() ?: "none"}")
        if (!view.isNullOrBlank()) add("view=$view")
        if (!source.isNullOrBlank()) add("source=$source")
    }.joinToString(" ")

    /** Compact [TAG_HEADER_WRAP] diagnostic line shared by Android widgets, fullscreen, and desktop. */
    fun headerWrapLog(
        surface: String,
        widgetId: Int? = null,
        view: String? = null,
        widthDp: Int? = null,
        fontScale: Float? = null,
        issues: List<String>,
    ): String = buildList {
        add("surface=$surface")
        if (widgetId != null) add("widget=$widgetId")
        if (!view.isNullOrBlank()) add("view=$view")
        if (widthDp != null) add("widthDp=$widthDp")
        if (fontScale != null) add("fontScale=${"%.2f".format(java.util.Locale.US, fontScale)}")
        add("issues=${issues.joinToString(";").ifEmpty { "none" }}")
    }.joinToString(" ")
}
