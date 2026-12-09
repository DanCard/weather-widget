package com.weatherwidget.shared.util

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Locale

@Category(ShortDuration::class)
class HeaderFormatterTest {

    @Test
    fun `formatHeaderDate produces compact weekday and day of month`() {
        // 2026-12-08 is Tuesday; 2026-12-09 is Wednesday.
        assertEquals("Tue 8", HeaderFormatter.formatHeaderDate(LocalDate.of(2026, 12, 8), Locale.US))
        assertEquals("Wed 9", HeaderFormatter.formatHeaderDate(LocalDate.of(2026, 12, 9), Locale.US))
    }

    @Test
    fun `daily headerDate always uses today regardless of hourly centerTime`() {
        val now = LocalDateTime.of(2026, 12, 8, 23, 21)
        val panned = now.plusHours(24)
        assertEquals("Tue 8", HeaderFormatter.headerDate(HeaderContent.View.DAILY, now, panned, Locale.US))
        assertEquals("Tue 8", HeaderFormatter.headerDate(HeaderContent.View.DAILY, now, now.minusDays(3), Locale.US))
    }

    @Test
    fun `hourly headerDate follows centerTime across all hourly views`() {
        val now = LocalDateTime.of(2026, 12, 8, 23, 21)
        val tomorrow = LocalDateTime.of(2026, 12, 9, 12, 0)
        val yesterday = LocalDateTime.of(2026, 12, 7, 12, 0)
        for (view in listOf(
            HeaderContent.View.TEMPERATURE,
            HeaderContent.View.PRECIPITATION,
            HeaderContent.View.CLOUD_COVER,
        )) {
            assertEquals("$view today", "Tue 8", HeaderFormatter.headerDate(view, now, now, Locale.US))
            assertEquals("$view tomorrow", "Wed 9", HeaderFormatter.headerDate(view, now, tomorrow, Locale.US))
            assertEquals("$view yesterday", "Mon 7", HeaderFormatter.headerDate(view, now, yesterday, Locale.US))
        }
    }
}
