package com.weatherwidget.desktop

import com.weatherwidget.shared.settings.DisplaySettings
import com.weatherwidget.test.category.ShortDuration
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * Desktop settings mapping, serialization, formatting, and comparison legend for daily cloud-cover
 * measurement hour (`DisplaySettings.cloudCoverHour`). Android twin: `CloudCoverHourRoboTest`.
 */
@Category(ShortDuration::class)
class DesktopCloudCoverHourTest {
    @Test
    fun `default is noon and DesktopSettings preserves in-slider and off-slider hours`() {
        val defaults = DesktopSettings()
        assertEquals(12, defaults.cloudCoverHour)
        assertEquals(DisplaySettings.DEFAULT_CLOUD_COVER_HOUR, defaults.toDisplaySettings().cloudCoverHour)

        val custom = defaults.copy(cloudCoverHour = 22)
        val diff = custom.diffFrom(defaults)
        println("desktop cloudCoverHour diff=$diff")
        assertTrue(diff.contains("cloudCoverHour: 12 -> 22"))

        val json = Json { ignoreUnknownKeys = true }
        val decoded = json.decodeFromString<DesktopSettings>(json.encodeToString(custom))
        assertEquals(22, decoded.cloudCoverHour)
    }

    @Test
    fun `formatDesktopCloudCoverHour labels noon, midnight, and regular hours in 12h and 24h`() {
        assertEquals("12pm (noon)", formatDesktopCloudCoverHour(12, use24HourClock = false))
        assertEquals("12am (midnight)", formatDesktopCloudCoverHour(0, use24HourClock = false))
        assertEquals("3pm", formatDesktopCloudCoverHour(15, use24HourClock = false))
        assertEquals("10pm", formatDesktopCloudCoverHour(22, use24HourClock = false))
        assertTrue(formatDesktopCloudCoverHour(12, use24HourClock = true).endsWith("(noon)"))
        assertTrue(formatDesktopCloudCoverHour(0, use24HourClock = true).endsWith("(midnight)"))
    }

    @Test
    fun `DaySourceComparisonTable legend reflects noon vs configured hour`() {
        val atNoon = legendText(
            showAmount = false,
            showStar = false,
            showHeaderRain = false,
            cloudCoverHour = 12,
            use24HourClock = false,
        ).text
        assertTrue("Expected 'cloud cover at noon' in:\n$atNoon", atNoon.contains("Cloud cloud cover at noon"))

        val at3pm = legendText(
            showAmount = false,
            showStar = false,
            showHeaderRain = false,
            cloudCoverHour = 15,
            use24HourClock = false,
        ).text
        assertTrue("Expected 'cloud cover at 3pm' in:\n$at3pm", at3pm.contains("Cloud cloud cover at 3pm"))

        val at10pm = legendText(
            showAmount = false,
            showStar = false,
            showHeaderRain = false,
            cloudCoverHour = 22,
            use24HourClock = false,
        ).text
        assertTrue("Expected 'cloud cover at 10pm' in:\n$at10pm", at10pm.contains("Cloud cloud cover at 10pm"))
    }
}
