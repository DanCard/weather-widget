package com.weatherwidget.shared.graph

import com.weatherwidget.shared.radar.ObservedRainTimeline
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

@Category(ShortDuration::class)
class RainShowerLabelsTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val day = LocalDate.of(2026, 12, 31)
    private fun ts(h: Int, m: Int) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

    private val measure = object : RainShowerLabels.Measure {
        override fun width(text: String, scale: Float) = text.length * 6f * scale
        override fun ascent(scale: Float) = 10f * scale
        override fun descent(scale: Float) = 2f * scale
    }

    private fun shower(
        startH: Int,
        startM: Int,
        endH: Int,
        endM: Int,
        tier: RainIntensityScale.Tier,
        gaugeMm: Float? = null,
    ) = ObservedRainTimeline.ShowerSpan(
        startMs = ts(startH, startM),
        endMs = ts(endH, endM),
        peakTimeMs = ts(startH, startM),
        peakTier = tier,
        maxHeightFraction = 0.65f,
        radarFrames = emptyList(),
        stationSummary = gaugeMm?.let {
            ObservedRainTimeline.StationShowerSummary("KNUQ", "-RA", ts(startH, startM), ts(endH, endM), null, it, ts(endH + 1, 0))
        },
        detail = ObservedRainTimeline.ShowerDetail("Radar", null),
    )

    @Test
    fun `places non-overlapping 2-line callouts above well-spaced showers and avoids initial collisions`() {
        val showers = listOf(
            shower(8, 45, 9, 16, RainIntensityScale.Tier.HEAVY, gaugeMm = 0.508f),
            shower(12, 12, 13, 8, RainIntensityScale.Tier.MODERATE, gaugeMm = 0.254f),
        )
        val xAt: (Long) -> Float = { ms -> ((ms - ts(6, 0)) / 3_600_000f) * 80f }
        val obstacle = GraphRect(180f, 30f, 250f, 60f)

        val placed = RainShowerLabels.place(
            showers = showers,
            xAtTime = xAt,
            widthPx = 900f,
            graphTop = 20f,
            graphBottom = 320f,
            graphHeight = 300f,
            pxPerDp = 1f,
            measure = measure,
            initialCollisions = listOf(obstacle),
            zone = zone,
        )

        assertEquals(2, placed.size)
        assertTrue(placed[0].text.contains("8:45–9:16a"))
        assertTrue(placed[0].text.contains("heavy"))
        assertTrue(placed[0].text.contains(".02in"))
        assertTrue(placed[1].text.contains("12:12–1:08p"))
        assertTrue(placed[1].text.contains("mod"))
        assertTrue(placed[1].text.contains(".01in"))
        assertFalse("must not intersect obstacle", placed.any { it.bounds.intersects(obstacle) })
        assertFalse("showers must not intersect each other", placed[0].bounds.intersects(placed[1].bounds))
    }

    @Test
    fun `stronger shower wins space when two showers crowd a narrow widget`() {
        val showers = listOf(
            shower(8, 30, 8, 40, RainIntensityScale.Tier.TRACE),
            shower(8, 50, 9, 10, RainIntensityScale.Tier.HEAVY, gaugeMm = 2.54f),
        )
        val xAt: (Long) -> Float = { ms -> ((ms - ts(8, 0)) / 3_600_000f) * 60f }

        val placed = RainShowerLabels.place(
            showers = showers,
            xAtTime = xAt,
            widthPx = 120f,
            graphTop = 20f,
            graphBottom = 110f,
            graphHeight = 90f,
            pxPerDp = 1f,
            measure = measure,
            initialCollisions = emptyList(),
            zone = zone,
        )

        assertTrue("heavy shower must be placed", placed.any { it.shower.peakTier == RainIntensityScale.Tier.HEAVY })
    }

    @Test
    fun `callout matches radar frame end time and avoids colliding with taller neighboring bars`() {
        val frames = listOf(
            com.weatherwidget.shared.radar.RadarFrameRow(37.417, -122.089, ts(12, 12), 14, 206, 20, 255, true, 0L),
            com.weatherwidget.shared.radar.RadarFrameRow(37.417, -122.089, ts(13, 8), 114, 129, 172, 255, true, 0L),
        )
        // Shower endMs includes the 10-min bar width (1:18p), while radar frames end at 1:08p.
        val midday = ObservedRainTimeline.ShowerSpan(
            startMs = ts(12, 12),
            endMs = ts(13, 18),
            peakTimeMs = ts(12, 12),
            peakTier = RainIntensityScale.Tier.MODERATE,
            maxHeightFraction = 0.45f,
            radarFrames = frames,
            stationSummary = null,
            detail = ObservedRainTimeline.ShowerDetail("Radar", null),
        )
        val tallNeighborBar = ObservedRainTimeline.IntensityBar(
            startMs = ts(11, 50),
            endMs = ts(12, 5),
            heightFraction = 0.90f,
            argb = RainIntensityScale.Tier.HEAVY.argb,
            source = ObservedRainTimeline.BarSource.RADAR,
            tier = RainIntensityScale.Tier.HEAVY,
        )
        val xAt: (Long) -> Float = { ms -> ((ms - ts(11, 0)) / 3_600_000f) * 80f }
        val neighborRect = GraphRect(
            left = xAt(tallNeighborBar.startMs),
            top = 320f - RainIntensityScale.barHeightPx(tallNeighborBar.heightFraction, 300f),
            right = xAt(tallNeighborBar.endMs),
            bottom = 320f,
        )

        val placed = RainShowerLabels.place(
            showers = listOf(midday),
            xAtTime = xAt,
            widthPx = 600f,
            graphTop = 20f,
            graphBottom = 320f,
            graphHeight = 300f,
            pxPerDp = 1f,
            measure = measure,
            initialCollisions = emptyList(),
            zone = zone,
            bars = listOf(tallNeighborBar),
        )

        assertEquals(1, placed.size)
        assertTrue("callout must match radar frame end (1:08p), not bar tail (1:18p): ${placed[0].text}", placed[0].text.contains("12:12–1:08p"))
        assertFalse("callout must not overlap taller neighboring bar", placed[0].bounds.intersects(neighborRect))
    }
}
