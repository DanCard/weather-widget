package com.weatherwidget.shared.util

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

@Category(ShortDuration::class)
class FetchScheduleSnapshotTest {

    private val zone = ZoneId.of("America/Los_Angeles")

    private fun ms(hour: Int, minute: Int, second: Int): Long =
        LocalDateTime.of(2026, 12, 6, hour, minute, second).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `encode and decode round-trip full snapshot including per-source map`() {
        val original = FetchScheduleSnapshot(
            observationNextAtMs = ms(12, 45, 55),
            observationPaused = false,
            forecastNextAtMs = ms(19, 19, 57),
            forecastNextSourceId = "GOOGLE_WEATHER",
            forecastNextBySourceMs = mapOf(
                "NWS" to ms(20, 10, 5),
                "WEATHER_API" to ms(21, 0, 12),
                "GOOGLE_WEATHER" to ms(19, 19, 57),
            ),
            updatedAtMs = ms(12, 35, 56),
        )
        val decoded = FetchScheduleSnapshot.decode(original.encode())
        assertEquals(original, decoded)
        assertEquals(ms(21, 0, 12), decoded!!.forecastNextAtFor("WEATHER_API"))
        assertEquals(ms(19, 19, 57), decoded.forecastNextAtFor("UNKNOWN_FALLBACK"))
    }

    @Test
    fun `decode handles paused observation state and rejects blank or garbage input`() {
        val paused = FetchScheduleSnapshot(
            observationNextAtMs = null,
            observationPaused = true,
            updatedAtMs = ms(12, 40, 0),
        )
        assertEquals(paused, FetchScheduleSnapshot.decode(paused.encode()))
        assertNull(FetchScheduleSnapshot.decode(""))
        assertNull(FetchScheduleSnapshot.decode("not_a_valid_line"))
    }

    @Test
    fun `formatClockWithSeconds formats lowercased am pm with seconds`() {
        assertEquals("12:45:55 pm", FetchScheduleFormatter.formatClockWithSeconds(ms(12, 45, 55), zone, Locale.US))
        assertEquals("9:05:03 am", FetchScheduleFormatter.formatClockWithSeconds(ms(9, 5, 3), zone, Locale.US))
        assertNull(FetchScheduleFormatter.formatClockWithSeconds(0L, zone, Locale.US))
    }

    @Test
    fun `formatCountdownWithSeconds always includes seconds across ranges`() {
        assertEquals("0s", FetchScheduleFormatter.formatCountdownWithSeconds(-5_000L))
        assertEquals("0s", FetchScheduleFormatter.formatCountdownWithSeconds(0L))
        assertEquals("42s", FetchScheduleFormatter.formatCountdownWithSeconds(42_900L))
        assertEquals("9m 0s", FetchScheduleFormatter.formatCountdownWithSeconds(9 * 60_000L))
        assertEquals("9m 42s", FetchScheduleFormatter.formatCountdownWithSeconds((9 * 60 + 42) * 1000L))
        assertEquals("6h 34m 26s", FetchScheduleFormatter.formatCountdownWithSeconds((6 * 3600 + 34 * 60 + 26) * 1000L))
    }
}
