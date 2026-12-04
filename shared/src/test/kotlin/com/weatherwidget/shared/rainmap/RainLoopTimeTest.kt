package com.weatherwidget.shared.rainmap

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

@Category(ShortDuration::class)
class RainLoopTimeTest {

    @Test
    fun `formatUtcToLocal formats correctly in specific timezone`() {
        val formatted = RainLoopTime.formatUtcToLocal(
            "2026-10-20T17:00:00Z",
            zoneId = ZoneId.of("America/Los_Angeles"),
            locale = Locale.US,
            use24HourClock = false,
        )
        assertEquals("Tue, Oct 20, 10:00 AM", formatted.replace('\u202f', ' '))
    }

    @Test
    fun `formatEpochMsToLocal matches formatUtcToLocal and handles blank or invalid strings`() {
        val la = ZoneId.of("America/Los_Angeles")
        val iso = "2026-10-20T17:00:00Z"
        assertEquals(
            RainLoopTime.formatUtcToLocal(iso, la, Locale.US, use24HourClock = false),
            RainLoopTime.formatEpochMsToLocal(Instant.parse(iso).toEpochMilli(), la, Locale.US, use24HourClock = false),
        )
        assertEquals("--", RainLoopTime.formatUtcToLocal(null))
        assertEquals("--", RainLoopTime.formatUtcToLocal("  "))
        assertEquals("not-a-timestamp", RainLoopTime.formatUtcToLocal("not-a-timestamp"))
    }

    @Test
    fun `formatShortClock respects 12h and 24h flags`() {
        val la = ZoneId.of("America/Los_Angeles")
        val ms = Instant.parse("2026-10-21T03:05:00Z").toEpochMilli() // 8:05 PM PDT
        assertEquals("20:05", RainLoopTime.formatShortClock(ms, la, Locale.US, use24HourClock = true))
        assertEquals("8:05 PM", RainLoopTime.formatShortClock(ms, la, Locale.US, use24HourClock = false).replace('\u202f', ' '))
    }

    @Test
    fun `every app locale gets its own order, no year, no zone, and the requested clock`() {
        val tags = listOf("en-US", "de", "es", "fr", "it", "pt", "pl", "ru", "uk", "tr", "in", "vi", "ja", "ko", "zh-CN", "th", "hi", "bn", "ar", "ur")
        val la = ZoneId.of("America/Los_Angeles")
        for (tag in tags) {
            val locale = Locale.forLanguageTag(tag)
            val h24 = RainLoopTime.formatUtcToLocal("2026-10-21T03:00:00Z", la, locale, use24HourClock = true)
            val h12 = RainLoopTime.formatUtcToLocal("2026-10-21T03:00:00Z", la, locale, use24HourClock = false)
            assertTrue("$tag has no year: $h24", "2026" !in h24)
            assertTrue("$tag has no zone: $h24", "GMT" !in h24 && "PDT" !in h24)
            assertTrue("$tag 24h shows 20:00: $h24", "20:00" in h24 || "20.00" in h24)
            assertTrue("$tag 12h shows 8:00: $h12", "8:00" in h12 && "20:00" !in h12)
            assertTrue("$tag day of month: $h24", "20" in h24)
            assertTrue("$tag no year suffix: $h24", "г." !in h24 && "р." !in h24)
        }
    }
}
