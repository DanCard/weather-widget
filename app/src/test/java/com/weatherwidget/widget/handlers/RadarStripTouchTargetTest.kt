package com.weatherwidget.widget.handlers

import com.weatherwidget.shared.graph.GraphRect
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category

/** The radar strip's tap zone (plans/261130-hourly-radar-drops-and-detail.md): on the plot's bottom, over the marks. */
@Category(ShortDuration::class)
class RadarStripTouchTargetTest {
    @Test
    fun `the zone spans the marks and ends on the plot's bottom edge`() {
        val zone = RadarStripTouchTarget.zoneDp(GraphRect(100f, 200f, 180f, 200f), plotBottomDp = 200f, contentWidthDp = 400f)
        println("RadarStripTouchTargetTest zone=$zone")
        assertEquals(GraphRect(100f, 200f - RadarStripTouchTarget.ZONE_HEIGHT_DP, 180f, 200f), zone)
    }

    @Test
    fun `one narrow mark still gets a tappable zone, kept inside the content`() {
        val single = RadarStripTouchTarget.zoneDp(GraphRect(395f, 200f, 399f, 200f), plotBottomDp = 200f, contentWidthDp = 400f)
        assertEquals(RadarStripTouchTarget.ZONE_HEIGHT_DP, single.right - single.left, 0.01f)
        assertEquals(400f, single.right, 0.01f)
    }
}
