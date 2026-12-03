package com.weatherwidget.shared.observations

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * The radar colour → teardrop gradient and the hue colour families
 * (plans/261203-radar-gradient-drop-count.md). Pixels are real NOAA mosaic values stored at the
 * 37.417, −122.089 site's `radar_frames` (desktop DB, 2026-11-29 → 2026-12-03) unless noted.
 */
@Category(ShortDuration::class)
class RainNowDropsTest {
    private fun drops(r: Int, g: Int, b: Int, a: Int = 255) = RainNowDrops.ofRadar(r, g, b, a)
    private fun level(r: Int, g: Int, b: Int, a: Int = 255) = RadarNowSample.levelOf(r, g, b, a)

    @Test
    fun `hue and saturation`() {
        fun hs(r: Int, g: Int, b: Int) = RainNowDrops.hueSaturation(r, g, b)
        assertEquals(0f, hs(255, 0, 0).first, 0.01f)
        assertEquals(120f, hs(0, 255, 0).first, 0.01f)
        assertEquals(240f, hs(0, 0, 255).first, 0.01f)
        assertEquals(190f, hs(92, 181, 198).first, 0.5f)
        assertEquals(160f, hs(83, 210, 167).first, 0.5f)
        assertEquals(0.15f, hs(154, 160, 181).second, 0.01f)
        assertEquals(0f, hs(128, 128, 128).second, 0.001f)
    }

    @Test
    fun `each hue anchor draws its count`() {
        for ((hue, count) in RainNowDrops.HUE_ANCHORS) {
            // A fully saturated pixel at that hue.
            val (r, g, b) = hsvToRgb(hue)
            val got = drops(r, g, b)
            println("anchor hue=$hue rgb=$r,$g,$b drops=$got")
            assertEquals("hue $hue", count, got)
        }
        // Magenta wraps to red: heavy.
        assertEquals(RainNowDrops.HEAVY, drops(230, 0, 230))
    }

    /** 2026-12-03 frames at the site, old rule in comments: the gradient moves a few drops, not 1 ↔ 10. */
    @Test
    fun `this morning's frames draw 4, 5, 2, 1, 2, 2`() {
        val frames = listOf(
            Triple(82, 214, 162) to 4, // 04:38, old 10
            Triple(75, 214, 148) to 5, // 04:48, old 10
            Triple(90, 185, 193) to 2, // 04:58, old 1
            Triple(81, 134, 183) to 1, // 05:08, old 1
            Triple(90, 185, 193) to 2, // 05:18, old 1
            Triple(92, 181, 198) to 2, // 05:30, old 1
        )
        for ((rgb, expected) in frames) {
            val got = drops(rgb.first, rgb.second, rgb.third)
            println("2026-12-03 frame $rgb drops=$got level=${level(rgb.first, rgb.second, rgb.third)}")
            assertEquals("$rgb", expected, got)
        }
    }

    @Test
    fun `greyish pixels are the weakest echo, never heavy`() {
        // 2026-11-30: pale grey-lavender, red 154 ≥ 150 read HEAVY under the old channel rule.
        assertEquals(RainNowDrops.TRACE, drops(154, 160, 181))
        assertEquals(RainNow.Level.LIGHT, level(154, 160, 181))
        assertEquals(RainNowDrops.TRACE, drops(200, 200, 200))
        assertEquals(RainNow.Level.LIGHT, level(200, 200, 200))
    }

    @Test
    fun `colour families - blue and cyan light, teal green and yellow raining, orange and red heavy`() {
        assertEquals(RainNow.Level.LIGHT, level(86, 149, 193)) // blue
        assertEquals(RainNow.Level.LIGHT, level(92, 181, 198)) // cyan
        assertEquals(RainNow.Level.RAINING, level(83, 210, 167)) // teal
        assertEquals(RainNow.Level.RAINING, level(14, 214, 20)) // green
        assertEquals(RainNow.Level.RAINING, level(250, 240, 0)) // yellow, heavy before this plan
        assertEquals(RainNow.Level.HEAVY, level(255, 128, 0)) // orange
        assertEquals(RainNow.Level.HEAVY, level(230, 0, 0)) // red
        assertEquals(RainNow.Level.HEAVY, level(230, 0, 230)) // magenta
        assertEquals(10, drops(250, 240, 0))
        assertEquals(14, drops(230, 0, 0))
    }

    @Test
    fun `no echo below half alpha`() {
        assertNull(drops(14, 214, 20, 0))
        assertNull(drops(14, 214, 20, RadarNowSample.ECHO_MIN_ALPHA - 1))
        assertNull(level(14, 214, 20, 0))
    }

    /**
     * Every distinct colour stored at the site (desktop `radar_frames`, alpha ≥ 128, 2026-11-29 →
     * 12-03): blue and cyan keep their light family and green keeps raining, so the daily radar
     * labels' kinds do not move; no colour reads heavy; and drops never fall as the hue warms.
     */
    @Test
    fun `replay of every stored site colour`() {
        val stored = listOf(
            Triple(81, 134, 183), Triple(73, 99, 161), Triple(77, 101, 162), Triple(83, 210, 167),
            Triple(55, 214, 105), Triple(67, 94, 159), Triple(72, 110, 169), Triple(75, 118, 173),
            Triple(84, 206, 171), Triple(90, 185, 193), Triple(91, 165, 202), Triple(92, 181, 198),
            Triple(93, 113, 166), Triple(94, 173, 207), Triple(96, 116, 167), Triple(128, 140, 176),
            Triple(154, 160, 181), Triple(34, 214, 63), Triple(70, 102, 164), Triple(75, 214, 148),
            Triple(80, 104, 163), Triple(82, 214, 162), Triple(83, 106, 164), Triple(86, 108, 164),
            Triple(86, 202, 176),
        )
        for ((r, g, b) in stored) {
            val (hue, sat) = RainNowDrops.hueSaturation(r, g, b)
            val newLevel = level(r, g, b)
            val oldLevel = oldLevelOf(r, g, b)
            println("replay $r,$g,$b hue=${"%.0f".format(hue)} sat=${"%.2f".format(sat)} old=$oldLevel new=$newLevel drops=${drops(r, g, b)}")
            assertNotEquals("$r,$g,$b reads heavy", RainNow.Level.HEAVY, newLevel)
            // Only the old rule's greyish false-heavy may change family.
            if (oldLevel != RainNow.Level.HEAVY) assertEquals("$r,$g,$b family", oldLevel, newLevel)
        }
        // Warmer hue, never fewer drops.
        val byHue = stored.filter { (r, g, b) -> RainNowDrops.hueSaturation(r, g, b).second >= RainNowDrops.MIN_SATURATION }
            .sortedByDescending { (r, g, b) -> RainNowDrops.hueSaturation(r, g, b).first }
            .map { (r, g, b) -> drops(r, g, b)!! }
        assertTrue("drops rise as hue warms: $byHue", byHue.zipWithNext().all { (a, b) -> b >= a })
    }

    /** The channel rule this plan replaced, kept here to show which stored colours change family. */
    private fun oldLevelOf(red: Int, green: Int, blue: Int): RainNow.Level = when {
        red >= 150 -> RainNow.Level.HEAVY
        blue >= green && blue >= red -> RainNow.Level.LIGHT
        else -> RainNow.Level.RAINING
    }

    private fun hsvToRgb(hue: Float): Triple<Int, Int, Int> {
        val x = 1 - kotlin.math.abs((hue / 60f) % 2 - 1)
        val (r, g, b) = when ((hue / 60f).toInt()) {
            0 -> Triple(1f, x, 0f)
            1 -> Triple(x, 1f, 0f)
            2 -> Triple(0f, 1f, x)
            3 -> Triple(0f, x, 1f)
            4 -> Triple(x, 0f, 1f)
            else -> Triple(1f, 0f, x)
        }
        return Triple((r * 255).toInt(), (g * 255).toInt(), (b * 255).toInt())
    }
}
