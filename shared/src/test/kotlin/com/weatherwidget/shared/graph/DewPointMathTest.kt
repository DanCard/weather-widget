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
class DewPointMathTest {

    @Test
    fun `magnus formula matches standard saturated, mild, muggy, and dry points`() {
        // 48°F at 100% RH -> 48°F (2026-12-27 Mountain View fog)
        assertEquals(48.0f, DewPointMath.dewPointFromTempAndHumidityF(48f, 100f)!!, 0.1f)
        // 68°F (20°C) at 50% RH -> ~48.6°F (~9.26°C)
        assertEquals(48.67f, DewPointMath.dewPointFromTempAndHumidityF(68f, 50f)!!, 0.3f)
        // 86°F (30°C) at 70% RH -> ~75.1°F (~23.96°C)
        assertEquals(75.1f, DewPointMath.dewPointFromTempAndHumidityF(86f, 70f)!!, 0.3f)
        // 32°F (0°C) at 90% RH -> ~29.4°F (~-1.45°C)
        assertEquals(29.4f, DewPointMath.dewPointFromTempAndHumidityF(32f, 90f)!!, 0.3f)
    }

    @Test
    fun `magnus rejects invalid humidity and non-finite inputs`() {
        assertNull(DewPointMath.dewPointFromTempAndHumidityF(50f, 0f))
        assertNull(DewPointMath.dewPointFromTempAndHumidityF(50f, -5f))
        assertNull(DewPointMath.dewPointFromTempAndHumidityF(50f, 105f))
        assertNull(DewPointMath.dewPointFromTempAndHumidityF(Float.NaN, 80f))
        assertNull(DewPointMath.dewPointFromTempAndHumidityF(50f, Float.POSITIVE_INFINITY))
    }

    @Test
    fun `clampDewPointF clamps overshoot to temp and drops implausible values`() {
        assertEquals(48f, DewPointMath.clampDewPointF(48.4f, 48f)!!, 0.001f)
        assertEquals(45f, DewPointMath.clampDewPointF(45f, 48f)!!, 0.001f)
        assertNull(DewPointMath.clampDewPointF(null, 48f))
        assertNull(DewPointMath.clampDewPointF(-150f, 48f))
        assertNull(DewPointMath.clampDewPointF(Float.NaN, 48f))
    }

    @Test
    fun `saturation threshold is 1C (1_8F) and frost threshold is 34F`() {
        assertTrue(DewPointMath.isSaturated(48f, 48f))
        assertTrue(DewPointMath.isSaturated(48f, 46.2f)) // exact 1.0 °C spread
        assertFalse(DewPointMath.isSaturated(48f, 46.0f)) // 2.0 °F > 1.8 °F

        assertTrue(DewPointMath.isFrostRisk(34f, 33f))
        assertTrue(DewPointMath.isFrostRisk(31f, 31f))
        assertFalse(DewPointMath.isFrostRisk(35f, 35f)) // above frost threshold
        assertFalse(DewPointMath.isFrostRisk(30f, 25f)) // cold but dry
    }

    @Test
    fun `hover readout formats fahrenheit, celsius, and status notes`() {
        assertEquals("Dew 48° · Saturated", DewPointMath.formatHoverReadout(48f, 48f, useCelsius = false))
        assertEquals("Dew 9° · Saturated", DewPointMath.formatHoverReadout(48.2f, 48.2f, useCelsius = true))
        assertEquals("Dew 32° · Frost", DewPointMath.formatHoverReadout(33f, 32f, useCelsius = false))
        assertEquals("Dew 68° · Muggy", DewPointMath.formatHoverReadout(84f, 68f, useCelsius = false))
        assertEquals("Dew 42°", DewPointMath.formatHoverReadout(70f, 42f, useCelsius = false))
    }

    @Test
    fun `hover pill puts dew point first and compact am-pm clock time after`() {
        val zone = java.time.ZoneId.of("America/Los_Angeles")
        val day = java.time.LocalDate.of(2026, 12, 27)
        val at1pm = day.atTime(13, 2).atZone(zone).toInstant().toEpochMilli()
        val at130pm = day.atTime(13, 28).atZone(zone).toInstant().toEpochMilli()
        val at8am = day.atTime(8, 0).atZone(zone).toInstant().toEpochMilli()

        assertEquals(
            "Dew 55° · 1pm",
            DewPointMath.formatHoverPill(62f, 55f, at1pm, useCelsius = false, use24HourClock = false, zoneId = zone),
        )
        assertEquals(
            "Dew 55° · 1:30pm",
            DewPointMath.formatHoverPill(62f, 55f, at130pm, useCelsius = false, use24HourClock = false, zoneId = zone),
        )
        assertEquals(
            "Dew 48° · Saturated · 8am",
            DewPointMath.formatHoverPill(48f, 48f, at8am, useCelsius = false, use24HourClock = false, zoneId = zone),
        )
    }
}
