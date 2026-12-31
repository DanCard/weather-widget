package com.weatherwidget.shared.graph

import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class RainIntensityScaleTest {
    private fun frame(r: Int, g: Int, b: Int, a: Int = 255) =
        RadarFrameRow(37.417, -122.089, 1_800_000_000_000L, r, g, b, a, fetchedAt = 0L)

    @Test
    fun `drops height mapping is strictly monotonic across 1 to 14`() {
        assertEquals(0f, RainIntensityScale.fromDrops(0), 0.001f)
        val heights = (1..14).map { RainIntensityScale.fromDrops(it) }
        heights.zipWithNext().forEach { (a, b) ->
            assertTrue("expected strictly increasing heights: $a < $b", a < b)
        }
        assertEquals(1f, heights.last(), 0.001f)
    }

    @Test
    fun `mm per hour mapping keeps light rain visible beside heavy rain`() {
        assertEquals(0f, RainIntensityScale.fromMmPerHour(0f), 0.001f)
        assertEquals(0f, RainIntensityScale.fromMmPerHour(0.02f), 0.001f)
        val trace = RainIntensityScale.fromMmPerHour(0.2f)
        val light = RainIntensityScale.fromMmPerHour(0.8f)
        val mod = RainIntensityScale.fromMmPerHour(4.0f)
        val heavy = RainIntensityScale.fromMmPerHour(12.0f)
        assertTrue("trace ($trace) must still be visible", trace >= 0.14f)
        assertTrue("monotonic: $trace < $light < $mod < $heavy", trace < light && light < mod && mod < heavy)
        assertTrue("heavy ($heavy) nears full scale", heavy >= 0.90f)
    }

    @Test
    fun `real Dec 31 NOAA radar colors map to expected 5-tier gradient`() {
        assertNull(RainIntensityScale.tierOfRadar(frame(255, 255, 255, 0)))
        assertEquals(RainIntensityScale.Tier.TRACE, RainIntensityScale.tierOfRadar(frame(96, 116, 167)))
        assertEquals(RainIntensityScale.Tier.LIGHT, RainIntensityScale.tierOfRadar(frame(94, 173, 207)))
        assertEquals(RainIntensityScale.Tier.LIGHT_MOD, RainIntensityScale.tierOfRadar(frame(62, 214, 119)))
        assertEquals(RainIntensityScale.Tier.MODERATE, RainIntensityScale.tierOfRadar(frame(14, 206, 20)))
        assertEquals(RainIntensityScale.Tier.HEAVY, RainIntensityScale.tierOfRadar(frame(255, 226, 0)))
    }

    @Test
    fun `discrete station and Tomorrow drops map plain Rain to moderate rather than heavy`() {
        assertEquals(RainIntensityScale.Tier.LIGHT, RainIntensityScale.tierForDiscreteDrops(com.weatherwidget.shared.observations.RainNowDrops.DRIZZLE))
        assertEquals(RainIntensityScale.Tier.LIGHT, RainIntensityScale.tierForDiscreteDrops(com.weatherwidget.shared.observations.RainNowDrops.LIGHT_RAIN))
        assertEquals(RainIntensityScale.Tier.MODERATE, RainIntensityScale.tierForDiscreteDrops(com.weatherwidget.shared.observations.RainNowDrops.RAIN))
        assertEquals(RainIntensityScale.Tier.HEAVY, RainIntensityScale.tierForDiscreteDrops(com.weatherwidget.shared.observations.RainNowDrops.HEAVY))
        assertTrue(
            RainIntensityScale.fromDiscreteDrops(com.weatherwidget.shared.observations.RainNowDrops.RAIN) <
                RainIntensityScale.fromDiscreteDrops(com.weatherwidget.shared.observations.RainNowDrops.HEAVY),
        )
    }
}
