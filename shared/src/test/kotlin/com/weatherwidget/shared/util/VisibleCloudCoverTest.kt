package com.weatherwidget.shared.util

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.experimental.categories.Category

/** The single resolver every cloud read in the app now goes through. */
@Category(ShortDuration::class)
class VisibleCloudCoverTest {

    @Test
    fun `opacity-weighted max of bands overrides total`() {
        // max(low=90, mid=100, high=100*0.40) = 100
        assertEquals(100, VisibleCloudCover.of(total = 40, low = 90, mid = 100, high = 100))
    }

    @Test
    fun `clear low layer under mid and high overcast preserves mid overcast`() {
        // max(low=2, mid=63, high=100*0.40) = 63
        assertEquals(63, VisibleCloudCover.of(total = 95, low = 2, mid = 63, high = 100))
        // Solid mid-level overcast (OVC110) with sparse/no low clouds still reads 100%
        assertEquals(100, VisibleCloudCover.of(total = null, low = 2, mid = 100, high = null))
        assertEquals(100, VisibleCloudCover.of(total = null, low = 75, mid = 100, high = null))
    }

    @Test
    fun `solid low stratus under clear mid and high reads 100`() {
        assertEquals(100, VisibleCloudCover.of(total = 100, low = 100, mid = 0, high = 0))
    }

    @Test
    fun `pure thin high cirrus dampens to 40 percent`() {
        assertEquals(40, VisibleCloudCover.of(total = 100, low = 0, mid = 0, high = 100))
        assertEquals(40, VisibleCloudCover.of(total = null, high = 100))
        assertEquals(20, VisibleCloudCover.of(total = 50, low = 0, mid = 0, high = 50))
    }

    @Test
    fun `opacity-weighted max of three bands without total`() {
        // max(low=19, mid=75, high=44*0.40=17.6) = 75
        assertEquals(75, VisibleCloudCover.of(total = null, low = 19, mid = 75, high = 44))
    }

    @Test
    fun `a single low or mid band keeps its full value`() {
        assertEquals(44, VisibleCloudCover.of(total = null, mid = 44))
        assertEquals(75, VisibleCloudCover.of(total = null, low = 75))
    }

    @Test
    fun `two bands take their maximum`() {
        assertEquals(80, VisibleCloudCover.of(total = null, low = 40, mid = 80))
    }

    @Test
    fun `zero bands compute to zero even if total is set`() {
        assertEquals(0, VisibleCloudCover.of(total = 100, low = 0, mid = 0, high = 0))
    }

    @Test
    fun `fallback to total when no bands are reported`() {
        assertEquals(75, VisibleCloudCover.of(total = 75))
        assertEquals(0, VisibleCloudCover.of(total = 0))
    }

    /** A missing value must never become a zero — that is a clear sky nobody observed. */
    @Test
    fun `nothing reported stays null`() {
        assertNull(VisibleCloudCover.of(total = null, low = null, mid = null, high = null))
    }

    @Test
    fun `out-of-range values are clamped`() {
        assertEquals(100, VisibleCloudCover.of(total = 140))
        assertEquals(0, VisibleCloudCover.of(total = -5))
        assertEquals(100, VisibleCloudCover.of(total = null, low = 120, mid = 110, high = 150))
    }

    @Test
    fun `the observation overload reads the same way`() {
        val row = ObservationReading(
            stationId = "KNUQ", stationName = "KNUQ", timestamp = 0L, temperature = 60f,
            condition = "Cloudy", locationLat = 37.42, locationLon = -122.08, api = "NWS",
            cloudCover = null, cloudCoverLow = 19, cloudCoverMid = 75,
        )
        // max(19, 75) = 75 (matching METAR cumulative BKN)
        assertEquals(75, with(VisibleCloudCover) { row.visibleCloudCover() })
    }
}
