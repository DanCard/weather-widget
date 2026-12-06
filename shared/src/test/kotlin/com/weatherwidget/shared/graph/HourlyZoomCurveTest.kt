package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class HourlyZoomCurveTest {

    @Test
    fun `endpoints hit configured min and max bounds`() {
        assertEquals(HourlyZoomCurve.MIN_BACK_HOURS, HourlyZoomCurve.backHoursFor(0f))
        assertEquals(HourlyZoomCurve.MIN_FORWARD_HOURS, HourlyZoomCurve.forwardHoursFor(0f))
        assertEquals(HourlyZoomCurve.MAX_BACK_HOURS, HourlyZoomCurve.backHoursFor(1f))
        assertEquals(HourlyZoomCurve.MAX_FORWARD_HOURS, HourlyZoomCurve.forwardHoursFor(1f))
    }

    @Test
    fun `curve is monotone non-decreasing across 0 to 1`() {
        var prevBack = 0
        var prevFwd = 0
        for (i in 0..100) {
            val z = i / 100f
            val b = HourlyZoomCurve.backHoursFor(z)
            val f = HourlyZoomCurve.forwardHoursFor(z)
            assertTrue("back decreased at z=$z: $prevBack -> $b", b >= prevBack)
            assertTrue("forward decreased at z=$z: $prevFwd -> $f", f >= prevFwd)
            prevBack = b
            prevFwd = f
        }
    }

    @Test
    fun `zoomFactorForStage reproduces exact stage spans for WIDE, TWO_DAY, and every NARROW setting`() {
        for (span in HourlyZoomRules.MIN_NARROW_SPAN_HOURS..HourlyZoomRules.MAX_NARROW_SPAN_HOURS) {
            val z = HourlyZoomCurve.zoomFactorForStage(ZoomStage.NARROW, span)
            assertEquals("NARROW span=$span", span, HourlyZoomCurve.totalSpanHoursFor(z))
        }
        val wideZ = HourlyZoomCurve.zoomFactorForStage(ZoomStage.WIDE)
        assertEquals(ZoomStage.WIDE.window().totalSpanHours.toInt(), HourlyZoomCurve.totalSpanHoursFor(wideZ))

        val twoDayZ = HourlyZoomCurve.zoomFactorForStage(ZoomStage.TWO_DAY)
        assertEquals(ZoomStage.TWO_DAY.window().totalSpanHours.toInt(), HourlyZoomCurve.totalSpanHoursFor(twoDayZ))
    }

    @Test
    fun `windowFor builds matching ZoomWindow for arbitrary continuous factor`() {
        val z = HourlyZoomCurve.dayViewZoomFactor
        val win = HourlyZoomCurve.windowFor(z)
        assertEquals(HourlyZoomCurve.DAY_VIEW_SPAN_HOURS.toLong(), win.totalSpanHours)
        assertEquals(HourlyZoomCurve.navJumpHours(z), win.navJump)
    }
}
