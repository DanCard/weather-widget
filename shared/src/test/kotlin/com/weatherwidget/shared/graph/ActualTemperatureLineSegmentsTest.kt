package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class ActualTemperatureLineSegmentsTest {
    private val hourMs = 3_600_000L

    @Test
    fun `contiguous actuals within 3 hours stay in one segment`() {
        val pts = listOf(0L, 1 * hourMs, 3 * hourMs, 6 * hourMs)
        val segments = ActualTemperatureLineSegments.split(pts, { it })
        assertEquals(1, segments.size)
        assertEquals(pts, segments.single())
    }

    @Test
    fun `gap over 3 hours splits into separate segments`() {
        val pts = listOf(0L, 1 * hourMs, 7 * hourMs, 8 * hourMs)
        val segments = ActualTemperatureLineSegments.split(pts, { it })
        assertEquals(2, segments.size)
        assertEquals(listOf(0L, 1 * hourMs), segments[0])
        assertEquals(listOf(7 * hourMs, 8 * hourMs), segments[1])
    }

    @Test
    fun `empty input returns empty list`() {
        assertTrue(ActualTemperatureLineSegments.split(emptyList<Long>(), { it }).isEmpty())
    }
}
