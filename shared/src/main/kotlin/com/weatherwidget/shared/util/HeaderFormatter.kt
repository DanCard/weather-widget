package com.weatherwidget.shared.util

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Formats the widget header's date/day-of-week label (e.g. "Tue 8", "Wed 9") for both platforms
 * and all views (Daily and Hourly).
 *
 * Pure Kotlin; both Android and desktop headers reach it through [HeaderContent].
 */
object HeaderFormatter {
    /** Compact weekday + day-of-month format used in the header date slot ("Tue 8", "Wed 9"). */
    fun formatHeaderDate(
        date: LocalDate,
        locale: Locale = Locale.getDefault(),
    ): String = date.format(DateTimeFormatter.ofPattern("EEE d", locale))

    /**
     * The date shown in the header's centered date slot (to the left of the action buttons):
     * - [HeaderContent.View.DAILY]: always [now]'s local date (unaffected by a saved hourly pan).
     * - Hourly views ([HeaderContent.View.TEMPERATURE], [HeaderContent.View.PRECIPITATION],
     *   [HeaderContent.View.CLOUD_COVER]): [centerTime]'s local date (today when unpanned, the
     *   panned day when viewing another day).
     */
    fun headerDate(
        view: HeaderContent.View,
        now: LocalDateTime,
        centerTime: LocalDateTime,
        locale: Locale = Locale.getDefault(),
    ): String {
        val date = if (view.isHourly) centerTime.toLocalDate() else now.toLocalDate()
        return formatHeaderDate(date, locale)
    }
}
