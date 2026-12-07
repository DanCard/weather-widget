package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.util.Locale

@Category(ShortDuration::class)
class DailyDateSubLabelTest {

    @Test
    fun `height gate keeps compact widgets single-row and enables tall layouts`() {
        assertFalse(DailyDateSubLabel.shouldShow(93f))
        assertFalse(DailyDateSubLabel.shouldShow(228.5f))
        assertFalse(DailyDateSubLabel.shouldShow(276f))
        assertFalse(DailyDateSubLabel.shouldShow(313f))
        assertFalse(DailyDateSubLabel.shouldShow(341f))
        assertFalse(DailyDateSubLabel.shouldShow(369.9f))

        assertTrue(DailyDateSubLabel.shouldShow(370f))
        assertTrue(DailyDateSubLabel.shouldShow(392f))
        assertTrue(DailyDateSubLabel.shouldShow(465f))
        assertTrue(DailyDateSubLabel.shouldShow(770f))
    }

    @Test
    fun `format prints day number normally and short month on the 1st`() {
        assertEquals("6", DailyDateSubLabel.format(LocalDate.of(2026, 12, 6), locale = Locale.US))
        assertEquals("31", DailyDateSubLabel.format(LocalDate.of(2026, 12, 31), locale = Locale.US))
        assertEquals("Jan 1", DailyDateSubLabel.format(LocalDate.of(2027, 1, 1), locale = Locale.US))
        assertEquals("May 1", DailyDateSubLabel.format(LocalDate.of(2026, 5, 1), locale = Locale.US))
        assertEquals(
            "1",
            DailyDateSubLabel.format(LocalDate.of(2027, 1, 1), showMonthOnFirst = false, locale = Locale.US),
        )
    }

    @Test
    fun `formatFitting keeps month on 1st when wide enough and falls back to 1 when tight`() {
        val jan1 = LocalDate.of(2027, 1, 1)
        val dec14 = LocalDate.of(2026, 12, 14)

        assertEquals(
            "Jan 1",
            DailyDateSubLabel.formatFitting(jan1, maxWidthPx = 60f, measureWidth = { it.length * 10f }, locale = Locale.US),
        )
        assertEquals(
            "1",
            DailyDateSubLabel.formatFitting(jan1, maxWidthPx = 40f, measureWidth = { it.length * 10f }, locale = Locale.US),
        )
        assertEquals(
            "14",
            DailyDateSubLabel.formatFitting(dec14, maxWidthPx = 10f, measureWidth = { it.length * 10f }, locale = Locale.US),
        )
    }
}
