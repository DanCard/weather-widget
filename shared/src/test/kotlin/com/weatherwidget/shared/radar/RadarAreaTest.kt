package com.weatherwidget.shared.radar

import com.weatherwidget.shared.observations.RadarNowSample
import com.weatherwidget.shared.observations.RainNow
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * [RadarArea]: the site reads the strongest echo within 2 km, the area flag any echo within the
 * image (plans/261130-rain-now-misses-real-rain.md). Pixels are ≈0.95 km; the centre is (10, 10).
 */
@Category(ShortDuration::class)
class RadarAreaTest {
    private val lat = 37.417
    private val green = RadarPngTestImages.argb(55, 214, 105, 255)
    private val blue = RadarPngTestImages.argb(86, 149, 193, 255)
    private val yellow = RadarPngTestImages.argb(206, 200, 2, 255)

    private fun read(wet: Map<Pair<Int, Int>, Int>) = RadarArea.read(SmallPng.decode(RadarPngTestImages.withPixels(wet)), lat)

    private fun level(r: RadarArea.Reading) = RadarNowSample.levelOf(r.red, r.green, r.blue, r.alpha)

    @Test
    fun `dry everywhere reads dry with no echo about`() {
        val r = read(emptyMap())
        assertNull(level(r))
        assertFalse(r.areaEcho)
        assertNull(r.nearestEchoKm)
    }

    /** 2026-11-30 08:52–09:02: the site's own pixel dry, the shower's edge one pixel over. */
    @Test
    fun `a shower one pixel from the site counts at the site`() {
        val r = read(mapOf((11 to 10) to green))
        println("RadarAreaTest edge: level=${level(r)} siteEchoKm=${r.siteEchoKm} nearest=${r.nearestEchoKm}")
        assertEquals(RainNow.Level.RAINING, level(r))
        assertTrue(r.siteEchoKm!! < 1.0)
        assertTrue(r.areaEcho)
    }

    @Test
    fun `an echo past 2 km is about but not at the site`() {
        val r = read(mapOf((14 to 10) to green)) // ≈3.8 km east
        assertNull(level(r))
        assertTrue(r.areaEcho)
        assertEquals(3.8, r.nearestEchoKm!!, 0.1)
        assertNull(r.siteEchoKm)
    }

    @Test
    fun `the strongest echo within 2 km wins over a nearer weaker one`() {
        // Yellow outranks a nearer green: both are raining, but yellow draws more teardrops.
        val r = read(mapOf((10 to 10) to blue, (11 to 11) to yellow, (9 to 10) to green))
        assertEquals(RainNow.Level.RAINING, level(r))
        assertEquals(listOf(206, 200, 2), listOf(r.red, r.green, r.blue))
        val withRed = read(mapOf((11 to 11) to yellow, (9 to 10) to RadarPngTestImages.argb(230, 0, 0, 255)))
        assertEquals(RainNow.Level.HEAVY, level(withRed))
        // Among equals the nearer one.
        val tie = read(mapOf((12 to 10) to green, (10 to 11) to RadarPngTestImages.argb(14, 214, 20, 255)))
        assertEquals(listOf(14, 214, 20), listOf(tie.red, tie.green, tie.blue))
    }

    @Test
    fun `the box is ±10 km in both axes`() {
        val (south, west, north, east) = RadarArea.bbox(lat, -122.089).split(",").map(String::toDouble)
        assertEquals(20.0, (north - south) * 111.32, 0.01)
        assertEquals(20.0, (east - west) * 111.32 * Math.cos(Math.toRadians(lat)), 0.01)
    }
}
