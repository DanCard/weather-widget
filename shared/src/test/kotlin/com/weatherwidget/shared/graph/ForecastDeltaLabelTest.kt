package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class ForecastDeltaLabelTest {

    // A flat curve sitting near the bottom of the plot, leaving the top band empty.
    private val lowCurve: (Float) -> List<Float> = { listOf(180f) }
    private val metrics = ForecastDeltaLabel.Metrics(width = 120f, ascent = -10f, descent = 4f) // height 14
    private val plot = GraphRect(0f, 0f, 400f, 200f)

    private fun hiddenReason(
        delta: Float? = 1f,
        fetchDotX: Float? = 100f,
        currentTemp: Float? = 60f,
        hourCount: Int = 5,
        spanHours: Long = 8,
    ) = ForecastDeltaLabel.hiddenReason(delta, fetchDotX, 400f, currentTemp, hourCount, spanHours, useCelsius = false)

    @Test
    fun `hiddenReason reports the first rule that applies, in order`() {
        assertEquals("no_delta", hiddenReason(delta = null, fetchDotX = null, currentTemp = null))
        assertEquals("fetch_dot_offscreen", hiddenReason(fetchDotX = null, currentTemp = null))
        assertEquals("fetch_dot_offscreen", hiddenReason(fetchDotX = -1f))
        assertEquals("fetch_dot_offscreen", hiddenReason(fetchDotX = 401f))
        assertEquals("no_current_temp", hiddenReason(currentTemp = null, hourCount = 1))
        assertEquals("too_few_hours", hiddenReason(hourCount = 1, delta = 0f))
        assertEquals("zero_delta", hiddenReason(delta = 0.04f, spanHours = 72))
        assertEquals("span_too_wide", hiddenReason(spanHours = 72))
        assertNull(hiddenReason())
        assertNull(hiddenReason(spanHours = 25))
    }

    @Test
    fun `format is signed with one decimal`() {
        assertEquals("+0.4 from forecast", ForecastDeltaLabel.format(0.4f, useCelsius = false))
        assertEquals("-1.2 from forecast", ForecastDeltaLabel.format(-1.2f, useCelsius = false))
        assertEquals("+0.0 from forecast", ForecastDeltaLabel.format(0f, useCelsius = false))
        assertEquals("+0.0 from forecast", ForecastDeltaLabel.format(-0.04f, useCelsius = false)) // rounds to 0, no "-0.0"
        assertEquals("+5.0 from forecast", ForecastDeltaLabel.format(4.96f, useCelsius = false))
    }

    @Test
    fun `compact daily rows reuse signed value and abbreviate forecast`() {
        assertEquals("-1.2", ForecastDeltaLabel.formatValue(-1.2f, useCelsius = false))
        assertEquals("fcst", ForecastDeltaLabel.COMPACT_CAPTION)
    }

    @Test
    fun `caption is drawn 30 percent smaller than the value`() {
        assertEquals(0.7f, ForecastDeltaLabel.SUFFIX_FONT_SCALE, 0.0001f)
    }

    @Test
    fun `segments split the label into value and caption runs`() {
        assertEquals(
            ForecastDeltaLabel.Segments(value = "-0.2", suffix = ForecastDeltaLabel.SUFFIX),
            ForecastDeltaLabel.segments(-0.234f, useCelsius = false),
        )
        // Android passes the localized suffix through; the split must preserve it verbatim.
        assertEquals(
            ForecastDeltaLabel.Segments(value = "+1.2", suffix = " gegenüber der Prognose"),
            ForecastDeltaLabel.segments(1.2f, useCelsius = false, suffix = " gegenüber der Prognose"),
        )
        // Celsius scales the value without the -32 offset, exactly like formatValue.
        assertEquals("+0.2", ForecastDeltaLabel.segments(0.4f, useCelsius = true).value)
    }

    @Test
    fun `color uses neutral white so cold mornings do not clash with dew-point curve`() {
        assertEquals(
            com.weatherwidget.shared.util.WeatherColors.FORECAST_NEUTRAL,
            ForecastDeltaLabel.colorArgb(47f),
        )
        assertEquals(
            com.weatherwidget.shared.util.WeatherColors.FORECAST_NEUTRAL,
            ForecastDeltaLabel.colorArgb(72f),
        )
    }

    @Test
    fun `places into the empty band clear of the curve`() {
        val p = ForecastDeltaLabel.place(
            delta = 0.4f, currentTemp = 72f, spanHours = 6,
            plot = plot, drawnBounds = emptyList(), curveYsAt = lowCurve, metrics = metrics, padPx = 4f, useCelsius = false,
        )
        assertNotNull(p)
        // The box must clear the low-sitting curve (curve at y=180; box stays above it).
        assertTrue(p!!.box.bottom < 180f)
        assertTrue(p.box.top >= plot.top)
        // baseline is below the box top by |ascent|.
        assertEquals(p.box.top + 10f, p.baselineY, 0.001f)
    }

    @Test
    fun `shows in the 24h view, suppressed only past the day-span max`() {
        // 24h view (span 24) shows; the 3-day view (span 72) is suppressed.
        assertNotNull(
            ForecastDeltaLabel.place(
                delta = 0.4f, currentTemp = 72f, spanHours = 24,
                plot = plot, drawnBounds = emptyList(), curveYsAt = lowCurve, metrics = metrics, padPx = 4f, useCelsius = false,
            ),
        )
        assertNull(
            ForecastDeltaLabel.place(
                delta = 0.4f, currentTemp = 72f, spanHours = 72,
                plot = plot, drawnBounds = emptyList(), curveYsAt = lowCurve, metrics = metrics, padPx = 4f, useCelsius = false,
            ),
        )
        // boundary is inclusive.
        assertNotNull(
            ForecastDeltaLabel.place(
                delta = 0.4f, currentTemp = 72f, spanHours = ForecastDeltaLabel.DELTA_LABEL_MAX_HOURS_SPAN,
                plot = plot, drawnBounds = emptyList(), curveYsAt = lowCurve, metrics = metrics, padPx = 4f, useCelsius = false,
            ),
        )
        assertNull(
            ForecastDeltaLabel.place(
                delta = 0.4f, currentTemp = 72f, spanHours = ForecastDeltaLabel.DELTA_LABEL_MAX_HOURS_SPAN + 1,
                plot = plot, drawnBounds = emptyList(), curveYsAt = lowCurve, metrics = metrics, padPx = 4f, useCelsius = false,
            ),
        )
    }

    @Test
    fun `suppressed when delta is null`() {
        assertNull(
            ForecastDeltaLabel.place(
                delta = null, currentTemp = 72f, spanHours = 6,
                plot = plot, drawnBounds = emptyList(), curveYsAt = lowCurve, metrics = metrics, padPx = 4f, useCelsius = false,
            ),
        )
    }

    @Test
    fun `isZero detects deltas that format to zero`() {
        assertTrue(ForecastDeltaLabel.isZero(0f, useCelsius = false))
        assertTrue(ForecastDeltaLabel.isZero(-0.04f, useCelsius = false)) // rounds to 0, no "-0.0"
        assertTrue(ForecastDeltaLabel.isZero(0.04f, useCelsius = false))
        assertFalse(ForecastDeltaLabel.isZero(0.1f, useCelsius = false))
        // 0.04°F = 0.022°C: still zero after the scale-only conversion.
        assertTrue(ForecastDeltaLabel.isZero(0.04f, useCelsius = true))
    }

    @Test
    fun `suppressed when delta rounds to zero`() {
        val zeroDeltas = listOf(0f, 0.04f, -0.04f)
        for (delta in zeroDeltas) {
            assertNull(
                ForecastDeltaLabel.place(
                    delta = delta, currentTemp = 72f, spanHours = 6,
                    plot = plot, drawnBounds = emptyList(), curveYsAt = lowCurve, metrics = metrics, padPx = 4f, useCelsius = false,
                ),
            )
        }
        // A non-zero delta in the same window still places.
        assertNotNull(
            ForecastDeltaLabel.place(
                delta = 0.1f, currentTemp = 72f, spanHours = 6,
                plot = plot, drawnBounds = emptyList(), curveYsAt = lowCurve, metrics = metrics, padPx = 4f, useCelsius = false,
            ),
        )
    }

    @Test
    fun `avoids overlapping an existing label`() {
        // Block the central upper band; the engine must place somewhere not intersecting it.
        val blocker = GraphRect(100f, 0f, 300f, 120f)
        val p = ForecastDeltaLabel.place(
            delta = 0.4f, currentTemp = 72f, spanHours = 6,
            plot = plot, drawnBounds = listOf(blocker), curveYsAt = lowCurve, metrics = metrics, padPx = 4f, useCelsius = false,
        )
        assertNotNull(p)
        assertTrue(!p!!.box.intersects(blocker))
    }

    @Test
    fun `null when the plot is too short to fit the label with padding`() {
        // Plot height 20 < label height (14) + 2*pad (8): no vertical room for any candidate box.
        val p = ForecastDeltaLabel.place(
            delta = 0.4f, currentTemp = 72f, spanHours = 6,
            plot = GraphRect(0f, 0f, 400f, 20f), drawnBounds = emptyList(),
            curveYsAt = { emptyList() }, metrics = metrics, padPx = 4f, useCelsius = false,
        )
        assertNull(p)
    }

    private fun placeWithFallback(
        metricsForScale: (Float) -> ForecastDeltaLabel.Metrics,
    ) = ForecastDeltaLabel.placeWithFontFallback(
        delta = 0.4f,
        currentTemp = 72f,
        spanHours = 6,
        plot = plot,
        drawnBounds = emptyList(),
        curveYsAt = lowCurve,
        metricsForScale = metricsForScale,
        padPx = 4f,
        useCelsius = false,
    )

    @Test
    fun `font fallback keeps full size when it fits`() {
        assertEquals(1.0f, placeWithFallback { metrics }?.fontScale)
    }

    @Test
    fun `font fallback shrinks to 80 percent when full size does not fit`() {
        val result = placeWithFallback { scale ->
            if (scale == 1.0f) metrics.copy(width = 10_000f) else metrics
        }
        assertEquals(0.8f, result?.fontScale)
    }

    @Test
    fun `font fallback shrinks to 60 percent when 80 percent does not fit`() {
        val result = placeWithFallback { scale ->
            if (scale > 0.6f) metrics.copy(width = 10_000f) else metrics
        }
        assertEquals(0.6f, result?.fontScale)
    }

    @Test
    fun `font fallback returns null when no scale fits`() {
        assertNull(placeWithFallback { metrics.copy(width = 10_000f) })
    }

    @Test
    fun `deltaDetails formats exact 1-decimal math in F and C`() {
        val zone = java.time.ZoneId.of("America/Los_Angeles")
        val obsAt = java.time.LocalDateTime.of(2026, 12, 9, 9, 55).atZone(zone).toInstant().toEpochMilli()

        val f = ForecastDeltaLabel.deltaDetails(
            deltaF = 1.19f,
            observedTempF = 55.07f,
            forecastTempF = 53.88f,
            observedAtMs = obsAt,
            forecastSourceName = "Tomorrow.io",
            actualsSourceName = "NWS",
            useCelsius = false,
            zoneId = zone,
            locale = java.util.Locale.US,
        )!!
        assertEquals("+1.2°", f.deltaLabel)
        assertEquals("55.1°", f.observedTempText)
        assertEquals("53.9°", f.forecastTempText)
        assertEquals("+1.2°", f.calculationDeltaText)
        assertEquals("9:55 am", f.observedTimeText)
        assertNull(f.forecastAnchorTimeText)
        assertEquals("Tomorrow.io", f.forecastSourceName)
        assertEquals("NWS", f.actualsSourceName)

        // Celsius: 68.0°F = 20.0°C, 66.2°F = 19.0°C, delta = +1.8°F = +1.0°C (no -32 offset).
        val c = ForecastDeltaLabel.deltaDetails(
            deltaF = 1.8f,
            observedTempF = 68.0f,
            forecastTempF = 66.2f,
            observedAtMs = obsAt,
            forecastSourceName = "NWS",
            actualsSourceName = "NWS",
            useCelsius = true,
            zoneId = zone,
            locale = java.util.Locale.US,
        )!!
        assertEquals("+1.0°", c.deltaLabel)
        assertEquals("20.0°", c.observedTempText)
        assertEquals("19.0°", c.forecastTempText)
        assertEquals("+1.0°", c.calculationDeltaText)
    }

    @Test
    fun `deltaDetails switches calculation to 2 decimals when 1-decimal rounding would disagree`() {
        val zone = java.time.ZoneId.of("America/Los_Angeles")
        val obsAt = java.time.LocalDateTime.of(2026, 12, 9, 9, 55).atZone(zone).toInstant().toEpochMilli()
        val anchorAt = java.time.LocalDateTime.of(2026, 12, 9, 17, 0).atZone(zone).toInstant().toEpochMilli()

        // 55.04 -> 55.0, 53.86 -> 53.9, 55.0 - 53.9 = 1.1 != 1.2 (from 1.18) -> use 2 decimals in calculation.
        val details = ForecastDeltaLabel.deltaDetails(
            deltaF = 1.18f,
            observedTempF = 55.04f,
            forecastTempF = 53.86f,
            observedAtMs = obsAt,
            forecastSourceName = "OpenWeatherMap",
            actualsSourceName = "NWS",
            useCelsius = false,
            forecastAnchorTimeMs = anchorAt,
            zoneId = zone,
            locale = java.util.Locale.US,
        )!!
        assertEquals("+1.2°", details.deltaLabel)
        assertEquals("55.04°", details.observedTempText)
        assertEquals("53.86°", details.forecastTempText)
        assertEquals("+1.18°", details.calculationDeltaText)
        assertEquals("5:00 pm", details.forecastAnchorTimeText)

        assertNull(
            ForecastDeltaLabel.deltaDetails(
                deltaF = Float.NaN,
                observedTempF = 55f,
                forecastTempF = 54f,
                observedAtMs = obsAt,
                forecastSourceName = "NWS",
                actualsSourceName = "NWS",
                useCelsius = false,
            ),
        )
    }
}
