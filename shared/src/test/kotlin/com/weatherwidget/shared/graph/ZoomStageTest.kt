package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * Pins the shared zoom-stage table consumed by both Android (discrete widget zoom) and desktop
 * (snap-the-click-to-a-stage). Covers the 3-stop cycle order (WIDE → NARROW → TWO_DAY → WIDE),
 * span math, the nearest-stage lookup, and the declaration order Android persists by ordinal.
 */
@Category(ShortDuration::class)
class ZoomStageTest {

    @Test
    fun `cycle order is always WIDE NARROW TWO_DAY and wraps`() {
        assertEquals(ZoomStage.NARROW, ZoomStage.WIDE.next())
        assertEquals(ZoomStage.TWO_DAY, ZoomStage.NARROW.next())
        assertEquals(ZoomStage.WIDE, ZoomStage.TWO_DAY.next())
    }

    @Test
    fun `total span is back plus forward`() {
        assertEquals(18L, ZoomStage.WIDE.window().totalSpanHours)
        assertEquals(HourlyZoomRules.NARROW_SPAN_HOURS.toLong(), ZoomStage.NARROW.window().totalSpanHours)
        assertEquals(48L, ZoomStage.TWO_DAY.window().totalSpanHours)
    }

    @Test
    fun `nearestByTotalSpan snaps to the closest stage`() {
        assertEquals(ZoomStage.NARROW, ZoomStage.nearestByTotalSpan(HourlyZoomRules.NARROW_SPAN_HOURS))
        assertEquals(ZoomStage.WIDE, ZoomStage.nearestByTotalSpan(12))
        assertEquals(ZoomStage.WIDE, ZoomStage.nearestByTotalSpan(24))
        assertEquals(ZoomStage.TWO_DAY, ZoomStage.nearestByTotalSpan(48))
        // Off-stage spans pick the nearest: 30 is closest to WIDE(18); 60 closest to TWO_DAY(48).
        assertEquals(ZoomStage.WIDE, ZoomStage.nearestByTotalSpan(30))
        assertEquals(ZoomStage.TWO_DAY, ZoomStage.nearestByTotalSpan(60))
        // Extremes clamp to the end stages.
        assertEquals(ZoomStage.NARROW, ZoomStage.nearestByTotalSpan(0))
        assertEquals(ZoomStage.TWO_DAY, ZoomStage.nearestByTotalSpan(1000))
    }

    @Test
    fun `default stage is WIDE`() {
        assertEquals(ZoomStage.WIDE, ZoomStage.DEFAULT)
    }

    @Test
    fun `declaration order is load-bearing for ordinal persistence`() {
        // Android stores the selected stage by ordinal; reordering would silently remap saved state.
        assertEquals(0, ZoomStage.WIDE.ordinal)
        assertEquals(1, ZoomStage.NARROW.ordinal)
        assertEquals(2, ZoomStage.TWO_DAY.ordinal)
    }

    @Test
    fun `narrow window is fixed at 4 hours symmetric`() {
        val narrow = ZoomStage.NARROW.window()
        assertEquals(2L, narrow.backHours)
        assertEquals(2L, narrow.forwardHours)
        assertEquals(4L, narrow.totalSpanHours)
        assertEquals(1, narrow.navJump)
        assertEquals(1, narrow.labelInterval)
        assertEquals(1, narrow.smoothIterations)
    }

    @Test
    fun `two day window is 36 back 12 forward`() {
        val twoDay = ZoomStage.TWO_DAY.window()
        assertEquals(36L, twoDay.backHours)
        assertEquals(12L, twoDay.forwardHours)
        assertEquals(48L, twoDay.totalSpanHours)
        assertEquals(8, twoDay.navJump)
        assertEquals(6, twoDay.labelInterval)
        assertEquals(4, twoDay.smoothIterations) // span table, like desktop at 48h (user, 2026-10-21)
    }
}
