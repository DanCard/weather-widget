package com.weatherwidget.shared.util

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class SourceToggleRefreshPolicyTest {
    private val hour = 3_600_000L

    @Test
    fun `at high battery or on a charger a toggle to a free source refreshes past two hours`() {
        assertEquals(2 * hour, SourceToggleRefreshPolicy.staleMs(isHighBattery = true, WeatherSource.NWS))
    }

    @Test
    fun `at low battery a toggle refreshes past four hours`() {
        assertEquals(4 * hour, SourceToggleRefreshPolicy.staleMs(isHighBattery = false, WeatherSource.NWS))
        assertEquals(4 * hour, SourceToggleRefreshPolicy.staleMs(isHighBattery = false, WeatherSource.GOOGLE_WEATHER))
    }

    @Test
    fun `a toggle to Google refreshes past four hours even at high battery or charging, other sources two off charger and one charging`() {
        assertEquals(4 * hour, SourceToggleRefreshPolicy.staleMs(isHighBattery = true, WeatherSource.GOOGLE_WEATHER))
        assertEquals(4 * hour, SourceToggleRefreshPolicy.staleMs(isHighBattery = true, WeatherSource.GOOGLE_WEATHER, isCharging = true))
        assertEquals(2 * hour, SourceToggleRefreshPolicy.staleMs(isHighBattery = true, WeatherSource.SILURIAN))
        assertEquals(1 * hour, SourceToggleRefreshPolicy.staleMs(isHighBattery = true, WeatherSource.SILURIAN, isCharging = true))
        assertEquals(1 * hour, SourceToggleRefreshPolicy.staleMs(isHighBattery = true, WeatherSource.NWS, isCharging = true))
    }
}
