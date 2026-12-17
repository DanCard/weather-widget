package com.weatherwidget.shared.observations

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import kotlin.math.exp

@Category(ShortDuration::class)
class ObservationOriginTimeDecayTest {

    private fun min(m: Long): Long = m * 60_000L

    @Test
    fun `boundary values clamp at zero and hard-cut at BLEND_MAX_AGE_MS`() {
        assertEquals(1.0, ObservationOrigin.timeDecayFactor(-min(5)), 1e-12)
        assertEquals(1.0, ObservationOrigin.timeDecayFactor(0L), 1e-12)
        assertEquals(0.0, ObservationOrigin.timeDecayFactor(ObservationOrigin.BLEND_MAX_AGE_MS), 1e-12)
        assertEquals(0.0, ObservationOrigin.timeDecayFactor(ObservationOrigin.BLEND_MAX_AGE_MS + 1L), 1e-12)
        assertTrue(
            "just before BLEND_MAX_AGE_MS must still be positive",
            ObservationOrigin.timeDecayFactor(ObservationOrigin.BLEND_MAX_AGE_MS - 1L) > 0.0,
        )
    }

    @Test
    fun `gaussian curve stays flat for routine cadences and drops steeply past an hour`() {
        // Routine reporting intervals: 15m ≈ 94.6%, 30m ≈ 80.1%
        assertEquals(exp(-0.5 * (15.0 / 45.0) * (15.0 / 45.0)), ObservationOrigin.timeDecayFactor(min(15)), 1e-9)
        assertEquals(exp(-0.5 * (30.0 / 45.0) * (30.0 / 45.0)), ObservationOrigin.timeDecayFactor(min(30)), 1e-9)
        assertTrue(ObservationOrigin.timeDecayFactor(min(15)) > 0.94)
        assertTrue(ObservationOrigin.timeDecayFactor(min(30)) > 0.80)

        // One sigma (45m) = exp(-0.5) ≈ 60.65%
        assertEquals(exp(-0.5), ObservationOrigin.timeDecayFactor(min(45)), 1e-9)

        // Stalled stations: 60m ≈ 41.1%, 90m ≈ 13.5%, 105m ≈ 6.6%, 120m ≈ 2.8%
        assertEquals(exp(-0.5 * (60.0 / 45.0) * (60.0 / 45.0)), ObservationOrigin.timeDecayFactor(min(60)), 1e-9)
        assertEquals(exp(-2.0), ObservationOrigin.timeDecayFactor(min(90)), 1e-9)
        assertEquals(exp(-0.5 * (120.0 / 45.0) * (120.0 / 45.0)), ObservationOrigin.timeDecayFactor(min(120)), 1e-9)
        assertTrue("2h-old reading must drop below 3%", ObservationOrigin.timeDecayFactor(min(120)) < 0.03)
    }

    @Test
    fun `decay is strictly decreasing inside the active window`() {
        var prev = ObservationOrigin.timeDecayFactor(0L)
        for (minute in 5L..175L step 5L) {
            val next = ObservationOrigin.timeDecayFactor(min(minute))
            assertTrue("decay($minute) = $next should be < $prev", next < prev)
            prev = next
        }
        assertEquals(0.0, ObservationOrigin.timeDecayFactor(min(180)), 1e-12)
    }
}
