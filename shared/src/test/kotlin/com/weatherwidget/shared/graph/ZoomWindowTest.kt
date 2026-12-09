package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * Pins the shared [ZoomStage] windows (4h NARROW, 18h WIDE, 48h TWO_DAY) and [HourlyZoomRules]
 * span tables consumed by both Android and Desktop.
 */
@Category(ShortDuration::class)
class ZoomWindowTest {

    @Test
    fun `every stage reads the same span table desktop's continuous zoom does`() {
        for (stage in ZoomStage.entries) {
            val window = stage.window()
            val span = window.totalSpanHours.toInt()
            assertEquals(stage, window.stage)
            assertEquals(HourlyZoomRules.labelIntervalForSpan(span), window.labelInterval)
            assertEquals(HourlyZoomRules.smoothIterationsForSpan(span), window.smoothIterations)
            assertEquals(HourlyZoomRules.navJumpHours(span), window.navJump)
        }
    }

    @Test
    fun `narrow, wide, and two day windows match expected spans`() {
        val narrow = ZoomStage.NARROW.window()
        assertEquals(2L, narrow.backHours)
        assertEquals(2L, narrow.forwardHours)
        assertEquals(4L, narrow.totalSpanHours)
        assertEquals(1, narrow.navJump)
        assertEquals(1, narrow.labelInterval)
        assertEquals(1, narrow.smoothIterations)

        val wide = ZoomStage.WIDE.window()
        assertEquals(9L, wide.backHours)
        assertEquals(9L, wide.forwardHours)
        assertEquals(18L, wide.totalSpanHours)
        assertEquals(3, wide.navJump)
        assertEquals(4, wide.labelInterval)
        assertEquals(3, wide.smoothIterations)

        val twoDay = ZoomStage.TWO_DAY.window()
        assertEquals(36L, twoDay.backHours)
        assertEquals(12L, twoDay.forwardHours)
        assertEquals(48L, twoDay.totalSpanHours)
        assertEquals(8, twoDay.navJump)
        assertEquals(6, twoDay.labelInterval)
        assertEquals(4, twoDay.smoothIterations)
    }

    @Test
    fun `nav jump is a sixth of a span with a 1-hour floor`() {
        assertEquals(1, HourlyZoomRules.navJumpHours(4))
        assertEquals(1, HourlyZoomRules.navJumpHours(8))
        assertEquals(1, HourlyZoomRules.navJumpHours(9))
        assertEquals(3, HourlyZoomRules.navJumpHours(18))
        assertEquals(4, HourlyZoomRules.navJumpHours(24))
        assertEquals(8, HourlyZoomRules.navJumpHours(48))
    }

    @Test
    fun `narrow widgets thin footer labels appropriately`() {
        assertEquals(1, HourlyZoomRules.narrowWidgetLabelInterval(4))
        assertEquals(1, HourlyZoomRules.narrowWidgetLabelInterval(5))
        assertEquals(2, HourlyZoomRules.narrowWidgetLabelInterval(6))
        assertEquals(2, HourlyZoomRules.narrowWidgetLabelInterval(8))
        assertEquals(1, HourlyZoomRules.footerLabelInterval(ZoomStage.NARROW.window(), narrowWidget = true))
        assertEquals(
            HourlyGraphDefaults.NARROW_WIDE_LABEL_INTERVAL,
            HourlyZoomRules.footerLabelInterval(ZoomStage.WIDE.window(), narrowWidget = true),
        )
    }

    @Test
    fun `nav jump never returns zero`() {
        for (span in 0..3) {
            assertEquals("span=$span", 1, HourlyZoomRules.navJumpHours(span))
        }
    }

    @Test
    fun `compact toString keeps zoom logs one token`() {
        assertEquals("NARROW(-2/+2 jump=1)", ZoomStage.NARROW.window().toString())
        assertEquals("WIDE(-9/+9 jump=3)", ZoomStage.WIDE.window().toString())
    }

    @Test
    fun `date footer mode turns on at exactly 48 hours`() {
        assertFalse(HourlyZoomRules.isDateMode(47L))
        assertTrue(HourlyZoomRules.isDateMode(48L))
        assertTrue(HourlyZoomRules.isDateMode(49L))
    }
}
