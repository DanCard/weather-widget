package com.weatherwidget.shared.graph

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

@Category(ShortDuration::class)
class DewPointLegendTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val day = LocalDate.of(2026, 12, 27)
    private fun at(h: Int) = day.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

    private fun forecastSeries(dewF: Float, tempF: Float = 50f): DewPointSeries.Series {
        val hourly = (0..12).map { h ->
            HourlyForecast(
                dateTime = at(h),
                temperature = tempF,
                condition = "Fog",
                source = "NWS",
                dewPointF = dewF,
            )
        }
        return DewPointSeries.build(
            hourly = hourly,
            observations = emptyList(),
            displaySourceId = "NWS",
            nowMs = at(0),
            windowStartMs = at(0),
            windowEndMs = at(12),
        )
    }

    @Test
    fun `hasVisibleCurve hides legend on dry days when curve clips below minTemp`() {
        val drySeries = forecastSeries(dewF = 20f, tempF = 85f)
        assertFalse(DewPointLegend.hasVisibleCurve(drySeries, at(0), at(12), minTemp = 60f, maxTemp = 95f))

        val fogSeries = forecastSeries(dewF = 48f, tempF = 50f)
        assertTrue(DewPointLegend.hasVisibleCurve(fogSeries, at(0), at(12), minTemp = 40f, maxTemp = 65f))

        assertFalse(DewPointLegend.hasVisibleCurve(DewPointSeries.Series.EMPTY, at(0), at(12), minTemp = 40f, maxTemp = 65f))
    }

    @Test
    fun `place gates by minimum plot height and omits on compact widgets`() {
        val fogSeries = forecastSeries(dewF = 48f, tempF = 50f)
        val plot = GraphRect(0f, 0f, 600f, 220f)
        val metrics = GraphEmptySpaceFinder.Metrics(width = 50f, ascent = -10f, descent = 2f)

        val compact = DewPointLegend.place(
            text = "Dew point",
            series = fogSeries,
            plotHeightDp = DewPointLegend.MIN_PLOT_HEIGHT_DP - 1f,
            windowStartMs = at(0),
            windowEndMs = at(12),
            minTemp = 40f,
            maxTemp = 65f,
            plot = plot,
            drawnBounds = emptyList(),
            curveYsAt = { listOf(180f) },
            textMetrics = metrics,
            swatchWidthPx = 10f,
            swatchGapPx = 4f,
            padPx = 4f,
        )
        assertNull("Compact plot height must suppress dew-point legend", compact)

        val tall = DewPointLegend.place(
            text = "Dew point",
            series = fogSeries,
            plotHeightDp = DewPointLegend.MIN_PLOT_HEIGHT_DP,
            windowStartMs = at(0),
            windowEndMs = at(12),
            minTemp = 40f,
            maxTemp = 65f,
            plot = plot,
            drawnBounds = emptyList(),
            curveYsAt = { listOf(180f) },
            textMetrics = metrics,
            swatchWidthPx = 10f,
            swatchGapPx = 4f,
            padPx = 4f,
        )
        assertNotNull("Tall plot height with visible curve should place legend", tall)
        assertEquals("Dew point", tall!!.text)
        assertEquals(10f, tall.swatchEndX - tall.swatchStartX, 0.01f)
        assertEquals(4f, tall.textLeftX - tall.swatchEndX, 0.01f)
        // Right-hugging preference on empty plot places box in the right half
        assertTrue("Expected right-side preference, got ${tall.box}", tall.box.left > plot.width * 0.5f)
    }

    @Test
    fun `place avoids obstacles, curves, NOW veto, and drops when plot has no clear room`() {
        val fogSeries = forecastSeries(dewF = 48f, tempF = 50f)
        val plot = GraphRect(0f, 0f, 600f, 300f)
        val metrics = GraphEmptySpaceFinder.Metrics(width = 55f, ascent = -10f, descent = 2f)
        val rightBlocker = GraphRect(300f, 0f, 600f, 300f)
        val nowVeto = GraphRect(298f, 0f, 302f, 300f)

        val placed = DewPointLegend.place(
            text = "Dew point",
            series = fogSeries,
            plotHeightDp = 300f,
            windowStartMs = at(0),
            windowEndMs = at(12),
            minTemp = 40f,
            maxTemp = 65f,
            plot = plot,
            drawnBounds = listOf(rightBlocker),
            curveYsAt = { listOf(220f) },
            textMetrics = metrics,
            swatchWidthPx = 10f,
            swatchGapPx = 4f,
            padPx = 4f,
            vetoBounds = listOf(nowVeto),
        )
        assertNotNull("Should fall back to open left half when right half is blocked", placed)
        assertFalse(placed!!.box.intersects(rightBlocker))
        assertFalse(placed.box.intersects(nowVeto))

        // Completely blocked plot omits legend rather than overlapping
        val fullBlocker = GraphRect(0f, 0f, 600f, 300f)
        val dropped = DewPointLegend.place(
            text = "Dew point",
            series = fogSeries,
            plotHeightDp = 300f,
            windowStartMs = at(0),
            windowEndMs = at(12),
            minTemp = 40f,
            maxTemp = 65f,
            plot = plot,
            drawnBounds = listOf(fullBlocker),
            curveYsAt = { listOf(220f) },
            textMetrics = metrics,
            swatchWidthPx = 10f,
            swatchGapPx = 4f,
            padPx = 4f,
        )
        assertNull("Crowded plot should omit legend cleanly", dropped)
    }
}
