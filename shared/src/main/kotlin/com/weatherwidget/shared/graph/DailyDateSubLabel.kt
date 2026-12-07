package com.weatherwidget.shared.graph

import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

/**
 * Shared policy, formatting, and styling for the optional day-of-month sub-row drawn beneath the
 * weekday names on tall daily views (Android widgets, Android fullscreen, and desktop).
 *
 * Keeps compact 1–3 row widgets and default-sized desktop windows single-row so their vertical
 * temperature bar range stays untouched, while tall canvases (>= [MIN_CANVAS_HEIGHT_DP]) show the
 * day number ("6", "7", …, "14") — and "Jan 1" on the 1st of a month when column width allows.
 */
object DailyDateSubLabel {
    /**
     * Minimum logical canvas height (dp) to add the day-of-month sub-row.
     *
     * Above compact 1–2 row phone widgets (~93–230dp), desktop's default 320dp window (~276dp
     * canvas), and Fold 4's 3-row cover (313dp) and inner (341dp) widgets; below tall foldable
     * widgets (emulator 392dp, Fold 4 inner 4-row 465dp), Android fullscreen (~650–800dp), and
     * tall desktop windows.
     */
    const val MIN_CANVAS_HEIGHT_DP = 370f

    /** Font size of the date sub-row relative to the resolved weekday label size. */
    const val TEXT_SIZE_SCALE = 0.72f

    /** Vertical gap (dp) between the weekday row and the date sub-row so they read as one pair. */
    const val ROW_GAP_DP = 2f

    /** Muted gray for regular-day date numbers (softer than the weekday's 0xFFAAAAAA). */
    const val COLOR_REGULAR_ARGB = 0xFF888888.toInt()

    /** Alpha applied to the platform's Today weekday color for Today's date number. */
    const val TODAY_ALPHA = 0.80f
    const val TODAY_ALPHA_255 = 204

    /** True when a daily canvas of [canvasHeightDp] logical dp should draw the date sub-row. */
    fun shouldShow(canvasHeightDp: Float): Boolean = canvasHeightDp >= MIN_CANVAS_HEIGHT_DP

    /**
     * Formats [date] for the sub-row: day-of-month ("7", "14"), or short month + "1" ("Jan 1") on
     * the first day of a month when [showMonthOnFirst] is true.
     */
    fun format(
        date: LocalDate,
        showMonthOnFirst: Boolean = true,
        locale: Locale = Locale.getDefault(),
    ): String {
        if (showMonthOnFirst && date.dayOfMonth == 1) {
            val month = date.month.getDisplayName(TextStyle.SHORT, locale)
            return "$month 1"
        }
        return date.dayOfMonth.toString()
    }

    /**
     * Formats [date] with a width-safe fallback: uses "Jan 1" on the 1st of a month when its
     * measured width fits [maxWidthPx], otherwise falls back to plain "1" so narrow columns never
     * collide with neighbours.
     */
    fun formatFitting(
        date: LocalDate,
        maxWidthPx: Float,
        locale: Locale = Locale.getDefault(),
        measureWidth: (String) -> Float,
    ): String {
        val preferred = format(date, showMonthOnFirst = true, locale = locale)
        if (date.dayOfMonth != 1 || measureWidth(preferred) <= maxWidthPx) return preferred
        return date.dayOfMonth.toString()
    }
}
