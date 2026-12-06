package com.weatherwidget.shared.util

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class ViewingRefreshPolicyTest {
    private val now = 100 * 3_600_000L
    private val cadence = 4 * 3_600_000L
    private val actualsStale = ViewingRefreshPolicy.ACTUALS_STALE_WHILE_VIEWING_MS

    @Test
    fun `screen on with a forecast 30 min old refreshes only actuals`() {
        val d = ViewingRefreshPolicy.decide(now - actualsStale - 1, now - 30 * 60_000L, cadence, now)
        assertEquals(ViewingRefreshPolicy.Decision(refreshActuals = true, refreshForecast = false), d)
    }

    @Test
    fun `screen on with a forecast past the cadence refreshes it`() {
        assertTrue(ViewingRefreshPolicy.decide(now, now - cadence, cadence, now).refreshForecast)
    }

    @Test
    fun `actuals within fifteen minutes are fresh, exactly at the threshold too`() {
        assertFalse(ViewingRefreshPolicy.decide(now - actualsStale, now, cadence, now).refreshActuals)
        assertTrue(ViewingRefreshPolicy.decide(now - actualsStale - 1, now, cadence, now).refreshActuals)
    }

    @Test
    fun `no forecast yet and a suspended cadence are not due`() {
        assertFalse(ViewingRefreshPolicy.decide(now, null, cadence, now).refreshForecast)
        assertFalse(ViewingRefreshPolicy.decide(now, now - 10 * cadence, null, now).refreshForecast)
    }

    @Test
    fun `never-fetched actuals refresh`() {
        assertTrue(ViewingRefreshPolicy.decide(null, now, cadence, now).refreshActuals)
    }

    @Test
    fun `viewing limit is 4 h for Google alone and 2 h for every other source`() {
        val hour = 3_600_000L
        for (source in com.weatherwidget.data.model.WeatherSource.entries) {
            val expected = if (source == com.weatherwidget.data.model.WeatherSource.GOOGLE_WEATHER) 4 * hour else 2 * hour
            println("viewing limit source=${source.id} tightSharedQuota=${source.tightSharedQuota} hours=${ViewingRefreshPolicy.forecastStaleWhileViewingMs(source) / hour}")
            assertEquals(source.id, expected, ViewingRefreshPolicy.forecastStaleWhileViewingMs(source))
        }
        assertEquals(2 * hour, ViewingRefreshPolicy.forecastStaleWhileViewingMs(com.weatherwidget.data.model.WeatherSource.NWS))
        assertEquals(4 * hour, ViewingRefreshPolicy.forecastStaleWhileViewingMs(com.weatherwidget.data.model.WeatherSource.GOOGLE_WEATHER))
    }

    @Test
    fun `actuals viewing threshold follows unified battery tiers`() {
        val minute = 60_000L
        assertEquals(10 * minute, ViewingRefreshPolicy.actualsStaleWhileViewingMs(isCharging = true, batteryLevel = 5))
        assertEquals(10 * minute, ViewingRefreshPolicy.actualsStaleWhileViewingMs(isCharging = true, batteryLevel = 100))

        assertEquals(20 * minute, ViewingRefreshPolicy.actualsStaleWhileViewingMs(isCharging = false, batteryLevel = 100))
        assertEquals(20 * minute, ViewingRefreshPolicy.actualsStaleWhileViewingMs(isCharging = false, batteryLevel = 70))

        assertEquals(60 * minute, ViewingRefreshPolicy.actualsStaleWhileViewingMs(isCharging = false, batteryLevel = 69))
        assertEquals(60 * minute, ViewingRefreshPolicy.actualsStaleWhileViewingMs(isCharging = false, batteryLevel = 50))
        assertEquals(60 * minute, ViewingRefreshPolicy.actualsStaleWhileViewingMs(isCharging = false, batteryLevel = 36))

        assertNull(ViewingRefreshPolicy.actualsStaleWhileViewingMs(isCharging = false, batteryLevel = 35))
        assertNull(ViewingRefreshPolicy.actualsStaleWhileViewingMs(isCharging = false, batteryLevel = 20))
        assertNull(ViewingRefreshPolicy.actualsStaleWhileViewingMs(isCharging = false, batteryLevel = 0))
    }

    @Test
    fun `decide disables actuals refresh when actualsStaleMs is null`() {
        val d = ViewingRefreshPolicy.decide(null, now, cadence, now, actualsStaleMs = null)
        assertFalse(d.refreshActuals)
        assertFalse(d.refreshForecast)
    }
}
