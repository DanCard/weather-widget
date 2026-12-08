package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Locale

@Category(ShortDuration::class)
class HourlyDayLabelPlacerTest {

    private val metrics = HourlyDayLabelPlacer.FontMetrics(ascent = -16f, descent = 4f)
    private val widthFn: (String, Boolean) -> Float = { text, _ -> text.length * 10f }

    @Test
    fun `places left and right endpoints at top of plot when unobstructed`() {
        val start = LocalDateTime.of(2026, 12, 8, 13, 0) // Tue
        val end = LocalDateTime.of(2026, 12, 9, 13, 0) // Wed
        val placements = HourlyDayLabelPlacer.computePlacements(
            firstDateTime = start,
            lastDateTime = end,
            currentTime = start.plusHours(1),
            widthPx = 566f,
            graphTop = 14f,
            graphBottom = 352f,
            measureText = widthFn,
            metricsFor = { metrics },
            obstacles = emptyList(),
            locale = Locale.US,
        )

        assertEquals(2, placements.size)
        val left = placements[0]
        val right = placements[1]
        assertEquals(HourlyDayLabelPlacer.Side.LEFT, left.side)
        assertEquals("Tue", left.text)
        assertTrue(left.isToday)
        assertEquals("TOP", left.placement)
        assertEquals(14f, left.bounds.top, 0.01f)
        assertEquals(15f, left.x, 0.01f)

        assertEquals(HourlyDayLabelPlacer.Side.RIGHT, right.side)
        assertEquals("Wed", right.text)
        assertFalse(right.isToday)
        assertEquals("TOP", right.placement)
        assertEquals(14f, right.bounds.top, 0.01f)
        assertEquals(551f, right.x, 0.01f)
    }

    @Test
    fun `clears overlaying header band when headerBandBottomPx exceeds graphTop`() {
        val day = LocalDate.of(2026, 12, 8)
        val headerBottom = 27f
        val placements = HourlyDayLabelPlacer.computePlacements(
            leftDate = day,
            rightDate = day,
            leftText = "Tue",
            rightText = "Tue",
            today = day,
            widthPx = 566f,
            graphTop = 13.7f,
            graphBottom = 351.8f,
            headerBandBottomPx = headerBottom,
            measureText = widthFn,
            metricsFor = { metrics },
            obstacles = emptyList(),
        )

        placements.forEach { p ->
            assertTrue("Expected ${p.side} top (${p.bounds.top}) >= headerBottom ($headerBottom)", p.bounds.top >= headerBottom)
            assertEquals("TOP", p.placement)
        }
    }

    @Test
    fun `steps below top obstacle and falls back strictly above graphBottom never into footer`() {
        val day = LocalDate.of(2026, 12, 8)
        val headerBottom = 27f
        val graphBottom = 350f
        // Block the entire left edge from top to bottom; block only the top of the right edge.
        val obstacles = listOf(
            GraphRect(0f, 0f, 60f, 400f),
            GraphRect(520f, 20f, 566f, 60f),
        )
        val placements = HourlyDayLabelPlacer.computePlacements(
            leftDate = day,
            rightDate = day,
            leftText = "Tue",
            rightText = "Tue",
            today = day,
            widthPx = 566f,
            graphTop = 14f,
            graphBottom = graphBottom,
            headerBandBottomPx = headerBottom,
            measureText = widthFn,
            metricsFor = { metrics },
            obstacles = obstacles,
        )

        val left = placements.first { it.side == HourlyDayLabelPlacer.Side.LEFT }
        val right = placements.first { it.side == HourlyDayLabelPlacer.Side.RIGHT }
        assertEquals("BOTTOM_FALLBACK", left.placement)
        assertTrue(
            "Fallback day label bottom (${left.bounds.bottom}) must stay <= graphBottom ($graphBottom)",
            left.bounds.bottom <= graphBottom + 0.01f,
        )
        assertTrue(
            "Right day label (${right.bounds}) must step past the top obstacle (bottom=60)",
            right.bounds.top >= 60f,
        )
        assertTrue(
            "Right day label (${right.bounds}) must stay inside plot bottom ($graphBottom)",
            right.bounds.bottom <= graphBottom + 0.01f,
        )
    }

    @Test
    fun `obstaclePadPx keeps desktop cushion clear of existing labels`() {
        val day = LocalDate.of(2026, 12, 8)
        val topObstacle = GraphRect(0f, 0f, 60f, 22f)
        val placements = HourlyDayLabelPlacer.computePlacements(
            leftDate = day,
            rightDate = day,
            leftText = "Tue",
            rightText = "Tue",
            today = day,
            widthPx = 600f,
            graphTop = 2f,
            graphBottom = 300f,
            measureText = widthFn,
            metricsFor = { HourlyDayLabelPlacer.FontMetrics(ascent = -20f, descent = 0f) },
            obstacles = listOf(topObstacle),
            obstaclePadPx = 4f,
        )
        val left = placements.first { it.side == HourlyDayLabelPlacer.Side.LEFT }
        assertTrue(
            "Expected left label top (${left.bounds.top}) to clear obstacle bottom (22) + pad (4) = 26",
            left.bounds.top >= 26f,
        )
    }
}
