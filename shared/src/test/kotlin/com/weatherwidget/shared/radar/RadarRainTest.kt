package com.weatherwidget.shared.radar

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * What radar saw, from stored frames (plans/261129-radar-observed-rain-history.md). Fixtures are
 * 2026-11-29 at Mountain View: radar blue `86,149,193` from 16:59Z, KSJC `RAB32E46 … P0000` in its
 * 1753Z METAR, KNUQ dry all day, WeatherAPI's model rows "Patchy rain nearby".
 */
@Category(ShortDuration::class)
class RadarRainTest {
    private val lat = 37.417
    private val lon = -122.089
    private val zone = ZoneId.of("America/Los_Angeles")

    private fun t(iso: String) = Instant.parse(iso).toEpochMilli()

    private fun frame(iso: String, rgba: IntArray, stationRain: Boolean = false) =
        RadarFrameRow(lat, lon, t(iso), rgba[0], rgba[1], rgba[2], rgba[3], stationRain, fetchedAt = t(iso))

    private val blue = intArrayOf(86, 149, 193, 255)
    private val green = intArrayOf(14, 214, 20, 255)
    private val dry = intArrayOf(0, 0, 0, 0)

    private fun reading(
        stationId: String,
        iso: String,
        condition: String,
        distanceKm: Float,
        api: String = "NWS",
        precipMm: Float? = null,
        rawMetar: String? = null,
    ) = ObservationReading(
        stationId = stationId, stationName = stationId, timestamp = t(iso), temperature = 62f,
        condition = condition, locationLat = lat, locationLon = lon, distanceKm = distanceKm,
        api = api, precipAmountMm = precipMm, rawMetar = rawMetar,
    )

    private val ksjcTrace = reading(
        "KSJC", "2026-11-29T17:53:00Z", "Mostly Cloudy", 15.9f, precipMm = 0.001f,
        rawMetar = "METAR KSJC 291753Z 13009KT 10SM SCT060 BKN075 BKN090 17/13 A2991 RMK AO2 RAB32E46 SLP128 P0000 60000 T01720133",
    )
    private val knuqDry = reading(
        "KNUQ", "2026-11-29T17:55:00Z", "Overcast", 3.8f,
        rawMetar = "METAR KNUQ 291755Z AUTO 14009KT 10SM OVC048 18/12 A2990 RMK AO2",
    )
    private val weatherApiModel = reading(
        "WEATHER_API_MAIN", "2026-11-29T18:00:00Z", "Patchy rain nearby", 0f, api = "WEATHER_API", precipMm = 0.01f,
    )

    @Test
    fun `blue alone is a light echo, confirmed blue is sprinkles, green is rain`() {
        assertEquals(RadarRain.Kind.LIGHT_ECHO, RadarRain.summarize(listOf(frame("2026-11-29T17:00:00Z", blue)))?.kind)
        assertEquals(RadarRain.Kind.SPRINKLES, RadarRain.summarize(listOf(frame("2026-11-29T17:00:00Z", blue, stationRain = true)))?.kind)
        assertEquals(
            RadarRain.Kind.RAIN,
            RadarRain.summarize(listOf(frame("2026-11-29T17:00:00Z", blue), frame("2026-11-29T17:10:00Z", green)))?.kind,
        )
        assertNull("dry frames are not 'dry', they are nothing", RadarRain.summarize(listOf(frame("2026-11-29T17:00:00Z", dry))))
    }

    @Test
    fun `wet minutes count each wet frame once`() {
        val frames = listOf(
            frame("2026-11-29T17:00:00Z", blue),
            frame("2026-11-29T17:00:00Z", blue), // a second site fragment's copy
            frame("2026-11-29T17:10:00Z", blue),
            frame("2026-11-29T17:20:00Z", dry),
        )
        assertEquals(20, RadarRain.summarize(frames)?.wetMinutes)
    }

    @Test
    fun `a nearby gauge's trace confirms, but a dry gauge, a model row and a far gauge do not`() {
        assertTrue(RadarRain.stationReportsRain(ksjcTrace))
        assertFalse(RadarRain.stationReportsRain(knuqDry))
        assertFalse("provider model rows are not gauges", RadarRain.stationReportsRain(weatherApiModel))
        assertFalse(RadarRain.stationReportsRain(ksjcTrace.copy(distanceKm = 40f)))
        assertFalse(RadarRain.stationReportsRain(ksjcTrace.copy(qcFailed = true)))
    }

    @Test
    fun `frames within an hour of the report are confirmed, wet only`() {
        val frames = listOf(
            frame("2026-11-29T16:40:00Z", blue), // 73 min before: too early
            frame("2026-11-29T17:00:00Z", blue),
            frame("2026-11-29T17:10:00Z", dry),
            frame("2026-11-29T18:50:00Z", blue), // 57 min after
            frame("2026-11-29T19:00:00Z", blue), // 67 min after
        )
        val confirmed = RadarRain.corroboratedFrameTimes(frames, listOf(ksjcTrace, knuqDry, weatherApiModel))
        println("RadarRainTest confirmed=${confirmed.map { Instant.ofEpochMilli(it) }}")
        assertEquals(listOf(t("2026-11-29T17:00:00Z"), t("2026-11-29T18:50:00Z")), confirmed)
    }

    @Test
    fun `frames to read are 10 min apart and resume a full step after the newest stored`() {
        // NOAA lists a frame about every 2 min over ~2 h.
        val listed = (0..60).map { t("2026-11-29T21:14:00Z") + it * 2 * 60_000L }
        val first = RadarRain.framesToFetch(listed, newestStoredMs = null)
        println("RadarRainTest first=${first.size} ${first.map { Instant.ofEpochMilli(it) }}")
        assertEquals(listed.last(), first.last())
        assertTrue(first.zipWithNext().all { (a, b) -> b - a >= RadarRain.STEP_MS - 60_000L })
        assertTrue(first.size in 12..13)

        val newest = first.last()
        assertEquals("nothing new 4 min later", emptyList<Long>(), RadarRain.framesToFetch(listed + (newest + 4 * 60_000L), newest))
        val later = RadarRain.framesToFetch(listed + (newest + 10 * 60_000L), newest)
        assertEquals(listOf(newest + 10 * 60_000L), later)
    }

    @Test
    fun `day and night windows split at 8am and 8pm local`() {
        val frames = listOf(
            frame("2026-11-29T05:00:00Z", green), // Nov 28 21:00 PST, preceding night of the 29th
            frame("2026-11-29T17:00:00Z", blue), // Nov 29 09:00 PST, day of the 29th
            frame("2026-11-30T17:00:00Z", blue), // Nov 30 09:00 PST, day of the 30th
        )
        val sunday = RadarRain.dayNight(frames, LocalDate.of(2026, 11, 29), zone)
        assertEquals(RadarRain.Kind.LIGHT_ECHO, sunday.day?.kind)
        assertEquals(RadarRain.Kind.RAIN, sunday.night?.kind)
        val byDate = RadarRain.dayNightByDate(frames, listOf(LocalDate.of(2026, 11, 28), LocalDate.of(2026, 11, 29)), zone)
        assertEquals(setOf(LocalDate.of(2026, 11, 29)), byDate.keys)
    }

    @Test
    fun `hourly groups by local hour`() {
        val hours = RadarRain.hourly(
            listOf(frame("2026-11-29T17:00:00Z", blue), frame("2026-11-29T17:50:00Z", blue), frame("2026-11-29T18:00:00Z", dry)),
            zone,
        )
        assertEquals(mapOf(LocalDateTime.of(2026, 11, 29, 9, 0) to (RadarRain.Kind.LIGHT_ECHO to 20)), hours.mapValues { it.value.kind to it.value.wetMinutes })
    }
}
