package com.weatherwidget.shared.util

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class SourceBannerTest {
    @Test
    fun `a source-neutral banner shows under any source`() {
        assertTrue(SourceBanner.showsUnder(null, "NWS"))
        assertTrue(SourceBanner.showsUnder(null, "SILURIAN"))
    }

    @Test
    fun `a source's banner shows only under that source`() {
        assertTrue(SourceBanner.showsUnder("WEATHER_API", "WEATHER_API"))
        assertFalse("WeatherAPI's no-hourly banner must not ride over NWS", SourceBanner.showsUnder("WEATHER_API", "NWS"))
    }

    @Test
    fun `hidden line names owner, displayed source and text`() {
        assertEquals(
            "owner=SILURIAN displayed=NWS text=\"Silur refreshed\"",
            SourceBanner.hiddenLine("SILURIAN", "NWS", "Silur refreshed"),
        )
    }
}
