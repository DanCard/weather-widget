package com.weatherwidget.shared.util

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/** A location change is judged by the background cadence, not the look limit (user, 2026-11-28). */
@Category(ShortDuration::class)
class LocationChangeRefreshPolicyTest {
    private val hour = 3_600_000L
    private val now = 1_795_280_000_000L
    private val cadence = 10 * hour

    private fun decide(ageMs: Long?, drawable: Boolean = true, cadenceMs: Long? = cadence) =
        LocationChangeRefreshPolicy.decide(
            drawableCache = drawable,
            lastForecastFetchMs = ageMs?.let { now - it },
            nowMs = now,
            cadenceMs = cadenceMs,
        ).also { println(it.logLine("GOOGLE_WEATHER")) }

    @Test
    fun `a site fetched 86 minutes ago keeps its cache (2026-11-21 Mountain View)`() {
        assertFalse(decide(86 * 60_000L).fetchForecast)
    }

    @Test
    fun `a toggle back to a site fetched hours ago keeps its cache until the cadence`() {
        // Desktop 2026-11-25..27: switches back to Mountain View refetched Google at 4-18 h.
        assertFalse(decide(4 * hour).fetchForecast)
        assertFalse(decide(10 * hour - 1).fetchForecast)
        assertTrue(decide(10 * hour).fetchForecast)
    }

    @Test
    fun `nothing to draw or never fetched here always fetches`() {
        assertTrue(decide(60_000L, drawable = false).fetchForecast)
        assertTrue(decide(null).fetchForecast)
    }

    @Test
    fun `with no cadence scheduled only a site with nothing to draw fetches`() {
        assertFalse(decide(30 * hour, cadenceMs = null).fetchForecast)
        assertTrue(decide(30 * hour, drawable = false, cadenceMs = null).fetchForecast)
    }
}
