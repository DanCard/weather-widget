package com.weatherwidget.desktop

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files

@Category(ShortDuration::class)
class DesktopFetchScheduleTest {

    @Test
    fun `updateObservation and updateForecast preserve each other's fields on disk`() {
        val dir = Files.createTempDirectory("fetch-schedule-test").toFile()
        try {
            val store = FileFetchScheduleStore(dir.resolve("fetch-schedule.txt"))
            assertNull(store.read())

            store.updateObservation(nextAtMs = 1_780_000_600_000L, paused = false, nowMs = 1_780_000_000_000L)
            store.updateForecast(
                nextAtMs = 1_780_020_000_000L,
                nextSourceId = "NWS",
                bySourceMs = mapOf("NWS" to 1_780_020_000_000L, "WEATHER_API" to 1_780_025_000_000L),
                nowMs = 1_780_000_010_000L,
            )

            val afterBoth = store.read()
            assertNotNull(afterBoth)
            assertEquals(1_780_000_600_000L, afterBoth!!.observationNextAtMs)
            assertFalse(afterBoth.observationPaused)
            assertEquals(1_780_020_000_000L, afterBoth.forecastNextAtMs)
            assertEquals("NWS", afterBoth.forecastNextSourceId)
            assertEquals(1_780_025_000_000L, afterBoth.forecastNextAtFor("WEATHER_API"))

            // Updating observation to paused must not wipe out the forecast schedule.
            store.updateObservation(nextAtMs = null, paused = true, nowMs = 1_780_000_020_000L)
            val afterPause = store.read()!!
            assertNull(afterPause.observationNextAtMs)
            assertTrue(afterPause.observationPaused)
            assertEquals(1_780_020_000_000L, afterPause.forecastNextAtMs)
            assertEquals(1_780_025_000_000L, afterPause.forecastNextAtFor("WEATHER_API"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
