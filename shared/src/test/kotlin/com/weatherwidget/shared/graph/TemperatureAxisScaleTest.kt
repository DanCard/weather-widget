package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class TemperatureAxisScaleTest {

    private fun yAt(temp: Float, graphTop: Float, graphHeight: Float, range: TemperatureAxisScale.Range): Float =
        graphTop + graphHeight * (1f - (temp - range.minTemp) / range.tempRange)

    @Test
    fun `24h and zoomed-in 4h curves map extremes to exact pixel headroom on tall Fold-4 canvas`() {
        val graphTop = 2f
        val graphHeight = 750f
        val topHeadroom = TemperatureAxisScale.topHeadroomPx(labelHeightPx = 28f, unitScalePx = 1f)
        val bottomHeadroom = TemperatureAxisScale.bottomHeadroomPx(labelHeightPx = 28f, unitScalePx = 1f)

        // 24h view (39°..62°)
        val dayRange = TemperatureAxisScale.compute(
            temps = listOf(39f, 48f, 62f),
            graphHeightPx = graphHeight,
            topHeadroomPx = topHeadroom,
            bottomHeadroomPx = bottomHeadroom,
        )
        assertEquals(graphTop + topHeadroom, yAt(62f, graphTop, graphHeight, dayRange), 0.05f)
        assertEquals(graphTop + graphHeight - bottomHeadroom, yAt(39f, graphTop, graphHeight, dayRange), 0.05f)

        // Zoomed-in 4h view (54°..60.1°, rawRange = 6.1° > MIN_SPAN_DEGREES) stretches identically
        val narrowRange = TemperatureAxisScale.compute(
            temps = listOf(54f, 58f, 60.1f),
            graphHeightPx = graphHeight,
            topHeadroomPx = topHeadroom,
            bottomHeadroomPx = bottomHeadroom,
        )
        assertEquals(graphTop + topHeadroom, yAt(60.1f, graphTop, graphHeight, narrowRange), 0.05f)
        assertEquals(graphTop + graphHeight - bottomHeadroom, yAt(54f, graphTop, graphHeight, narrowRange), 0.05f)

        val usedFraction = (yAt(54f, graphTop, graphHeight, narrowRange) - yAt(60.1f, graphTop, graphHeight, narrowRange)) / graphHeight
        assertTrue("Expected >90% vertical utilization on 750dp canvas, got $usedFraction", usedFraction > 0.90f)
    }

    @Test
    fun `nearly-flat series expands symmetrically to MIN_SPAN_DEGREES to avoid exaggerating noise`() {
        val graphTop = 2f
        val graphHeight = 500f
        val topHeadroom = 24f
        val bottomHeadroom = 24f

        val range = TemperatureAxisScale.compute(
            temps = listOf(59.0f, 60.0f), // rawRange = 1.0° < 4.0°
            graphHeightPx = graphHeight,
            topHeadroomPx = topHeadroom,
            bottomHeadroomPx = bottomHeadroom,
        )
        // Expanded span is 57.5°..61.5° (4.0°); 61.5° hits topHeadroom and 57.5° hits bottomHeadroom.
        assertEquals(graphTop + topHeadroom, yAt(61.5f, graphTop, graphHeight, range), 0.05f)
        assertEquals(graphTop + graphHeight - bottomHeadroom, yAt(57.5f, graphTop, graphHeight, range), 0.05f)
        // Actual 59..60° occupies 25% of inner height centered vertically.
        val midY = (yAt(59f, graphTop, graphHeight, range) + yAt(60f, graphTop, graphHeight, range)) / 2f
        assertEquals(graphTop + graphHeight / 2f, midY, 0.5f)
    }

    @Test
    fun `ultra-short canvas caps top headroom and uses compact bottom clearance so trough labels flip cleanly`() {
        val graphTop = 16f
        val graphHeight = 100f
        val range = TemperatureAxisScale.compute(
            temps = listOf(40f, 70f),
            graphHeightPx = graphHeight,
            topHeadroomPx = 40f, // > 22px cap
            bottomHeadroomPx = 40f, // > 22px cap -> compact bottom clearance
        )
        val expectedTopCap = graphHeight * TemperatureAxisScale.MAX_HEADROOM_FRACTION
        val expectedBottomCompact = graphHeight * TemperatureAxisScale.COMPACT_BOTTOM_FRACTION
        assertEquals(graphTop + expectedTopCap, yAt(70f, graphTop, graphHeight, range), 0.05f)
        assertEquals(graphTop + graphHeight - expectedBottomCompact, yAt(40f, graphTop, graphHeight, range), 0.05f)
    }

    @Test
    fun `empty or non-finite temperatures fall back cleanly`() {
        val range = TemperatureAxisScale.compute(
            temps = listOf(Float.NaN, Float.POSITIVE_INFINITY),
            graphHeightPx = 400f,
            topHeadroomPx = 24f,
            bottomHeadroomPx = 24f,
        )
        assertTrue(range.minTemp < TemperatureAxisScale.DEFAULT_FALLBACK_MIN_TEMP)
        assertTrue(range.maxTemp > TemperatureAxisScale.DEFAULT_FALLBACK_MAX_TEMP)
        assertTrue(range.tempRange > 100f)
    }

    @Test
    fun `visibleSeriesTemps excludes off-screen lookback extremes and interpolates edge crossings`() {
        // Off-screen 30° freeze at t=0 should NOT pull down a window [1000, 2000] spanning 55°..60°.
        val samples = listOf(
            0L to 30f,
            800L to 50f,
            1200L to 58f, // crossing t=1000 interpolates to 54f
            1600L to 60f,
            2400L to 40f, // crossing t=2000 interpolates to 50f
        )
        val visible = TemperatureAxisScale.visibleSeriesTemps(samples, windowStartMs = 1000L, windowEndMs = 2000L)
        assertEquals(listOf(54f, 58f, 60f, 50f), visible)
    }

    @Test
    fun `topHeadroomPx subtracts graphTopPx so home-screen widget top padding is not double-counted`() {
        val labelHeight = 28f
        val widgetTop = 16f
        val headroom = TemperatureAxisScale.topHeadroomPx(labelHeightPx = labelHeight, unitScalePx = 1f, graphTopPx = widgetTop)
        val range = TemperatureAxisScale.compute(
            temps = listOf(52f, 91f),
            graphHeightPx = 236f,
            topHeadroomPx = headroom,
            bottomHeadroomPx = TemperatureAxisScale.bottomHeadroomPx(labelHeight, 1f),
        )
        // Peak lands at labelHeight + 5dp from canvas top (33dp), not 16dp + 33dp (49dp).
        assertEquals(33f, yAt(91f, widgetTop, 236f, range), 0.1f)
    }

    @Test
    fun `topHeadroomPx with minLabelTopPx clears overlaying widget header on Fold-4`() {
        // Reproduces Fold-4 widget 392: 566x398px bitmap, unitScalePx=0.855, graphTop=13.7px,
        // graphHeight=338.1px, labelHeight=25.1px, headerBandBottomPx=26.7px.
        val unitScale = 0.855f
        val graphTop = 16f * unitScale
        val graphHeight = 338.1f
        val labelHeight = 25.1f
        val headerBottom = 26.7f
        val topHeadroom = TemperatureAxisScale.topHeadroomPx(
            labelHeightPx = labelHeight,
            unitScalePx = unitScale,
            graphTopPx = graphTop,
            minLabelTopPx = headerBottom,
        )
        val bottomHeadroom = TemperatureAxisScale.bottomHeadroomPx(labelHeight, unitScale)
        val range = TemperatureAxisScale.compute(
            temps = listOf(58f, 62f, 63.94f),
            graphHeightPx = graphHeight,
            topHeadroomPx = topHeadroom,
            bottomHeadroomPx = bottomHeadroom,
        )
        val peakY = yAt(63.94f, graphTop, graphHeight, range)
        val labelTop = peakY - GraphLabelPlacementUtils.TEMP_PREFERRED_ABOVE_GAP_DP * unitScale - labelHeight
        assertEquals(
            headerBottom + TemperatureAxisScale.TOP_EXTRA_BREATHING_DP * unitScale,
            labelTop,
            0.1f,
        )
        assertTrue("Peak label top ($labelTop) must clear headerBottom ($headerBottom)", labelTop > headerBottom)
    }

    @Test
    fun `stacked footer uses larger negative bottom padding than inline footer without going negative`() {
        val labelHeight = 25.1f
        val unitScale = 0.855f
        val inlineHeadroom = TemperatureAxisScale.bottomHeadroomPx(labelHeight, unitScale, stackedFooter = false)
        val stackedHeadroom = TemperatureAxisScale.bottomHeadroomPx(labelHeight, unitScale, stackedFooter = true)
        assertTrue("Inline negative padding trims headroom below raw labelHeight", inlineHeadroom < labelHeight)
        assertTrue("Stacked negative padding trims headroom further than inline ($stackedHeadroom < $inlineHeadroom)", stackedHeadroom < inlineHeadroom)
        assertTrue("Stacked headroom stays positive on standard label metrics", stackedHeadroom > 0f)
        // Tiny/degenerate label height clamps safely at 0f in both modes.
        assertEquals(0f, TemperatureAxisScale.bottomHeadroomPx(labelHeightPx = 2f, unitScalePx = 1f, stackedFooter = false), 0.001f)
        assertEquals(0f, TemperatureAxisScale.bottomHeadroomPx(labelHeightPx = 2f, unitScalePx = 1f, stackedFooter = true), 0.001f)
    }
}
