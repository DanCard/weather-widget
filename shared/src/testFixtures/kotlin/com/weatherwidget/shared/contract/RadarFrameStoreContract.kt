package com.weatherwidget.shared.contract

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.observations.RadarNowSample
import com.weatherwidget.shared.observations.RadarNowSampler
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.shared.radar.RadarRain
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * What [RadarNowSampler.FrameStore] means on Android's Room store and desktop's SQLite store, driven by
 * the real [RadarNowSampler.fillHistory] over a Ktor MockEngine (plans/261129-radar-observed-rain-history.md).
 * Fixtures are 2026-11-29 at Mountain View: radar blue 17:00–17:40Z, KSJC's `RAB32E46 … P0000` at 17:53Z.
 */
abstract class RadarFrameStoreContract {
    /** A fresh, empty database each call; its frame store. */
    protected abstract fun open(): RadarNowSampler.FrameStore

    /** Stores one observation row at [ObservationReading.locationLat]/[ObservationReading.locationLon]. */
    protected abstract suspend fun seedObservation(reading: ObservationReading)

    /** The platform's prune of `radar_frames` (its HistoryPruneRun host). */
    protected abstract suspend fun pruneRadarFramesOlderThan(cutoffMs: Long)

    private lateinit var store: RadarNowSampler.FrameStore

    // The device fix, as stored by a real run; frames are keyed by its quantized site.
    private val lat = 37.4166014
    private val lon = -122.0888722
    private val now = Instant.parse("2026-11-29T19:00:00Z").toEpochMilli()
    private val listed = (0..60).map { now - 2 * 3_600_000L + it * 120_000L }

    @Before
    fun openDatabase() {
        store = open()
    }

    private fun client() = HttpClient(MockEngine) {
        engine {
            addHandler { request ->
                if (request.url.parameters["request"] == "GetCapabilities") {
                    val dims = listed.joinToString(",") { Instant.ofEpochMilli(it).toString() }
                    respond("""<WMS_Capabilities><Dimension name="time">$dims</Dimension></WMS_Capabilities>""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/xml"))
                } else {
                    val t = request.url.parameters["time"]?.let { Instant.parse(it).toEpochMilli() } ?: now
                    val wet = t in Instant.parse("2026-11-29T17:00:00Z").toEpochMilli()..Instant.parse("2026-11-29T17:40:00Z").toEpochMilli()
                    val (r, g, b, a) = if (wet) listOf(86, 149, 193, 255) else listOf(0, 0, 0, 0)
                    // The NWS GetMap answer: that colour over the whole read area (RadarArea).
                    respond(png(r, g, b, a), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                }
            }
        }
    }

    private object NoNow : RadarNowSampler.Store {
        override fun read(): RadarNowSample? = null
        override fun write(sample: RadarNowSample) {}
    }

    private fun sampler() = RadarNowSampler(client(), NoNow, store) { now }

    private fun ksjc(stationRain: Boolean) = ObservationReading(
        stationId = "KSJC", stationName = "KSJC", timestamp = Instant.parse("2026-11-29T17:53:00Z").toEpochMilli(),
        temperature = 62f, condition = "Mostly Cloudy", locationLat = lat, locationLon = lon, distanceKm = 15.9f,
        api = "NWS", precipAmountMm = if (stationRain) 0.001f else null, fetchedAt = now,
        rawMetar = if (stationRain) {
            "METAR KSJC 291753Z 13009KT 10SM SCT060 BKN075 BKN090 17/13 A2991 RMK AO2 RAB32E46 SLP128 P0000 60000 T01720133"
        } else {
            "METAR KSJC 291753Z 13009KT 10SM SCT060 BKN075 BKN090 17/13 A2991 RMK AO2 SLP128 T01720133"
        },
    )

    @Test
    fun `a fill stores 10-min frames, reads back only wet ones, and a stored station trace confirms them`() = runBlocking {
        seedObservation(ksjc(stationRain = true))

        val result = sampler().fillHistory(lat, lon, "contract")!!
        println("RadarFrameStoreContract fill=${result.describe("contract")}")
        assertEquals(13, result.stored)
        assertEquals(5, result.corroborated)

        assertEquals(now, store.newestFrameMs(lat, lon))
        val wet = store.wetFramesInRange(lat, lon, now - 3 * 3_600_000L, now + 1)
        assertEquals(5, wet.size)
        assertTrue("every wet frame is confirmed: $wet", wet.all { it.stationRain })
        val day = RadarRain.dayNight(wet, java.time.LocalDate.of(2026, 11, 29), ZoneId.of("America/Los_Angeles")).day
        assertEquals(RadarRain.Kind.SPRINKLES to 50, day?.let { it.kind to it.wetMinutes })
    }

    @Test
    fun `without a station report the echo stays light, and a re-fill keeps stored frames`() = runBlocking {
        seedObservation(ksjc(stationRain = false))
        sampler().fillHistory(lat, lon, "contract")
        val again = sampler().fillHistory(lat, lon, "contract")!!
        assertEquals("nothing a full step newer", 0, again.stored)

        val wet = store.wetFramesInRange(lat, lon, 0L, Long.MAX_VALUE)
        assertEquals(5, wet.size)
        assertEquals(RadarRain.Kind.LIGHT_ECHO, RadarRain.summarize(wet)?.kind)

        // A re-insert of the same frame keeps the stored one (a frame is read once).
        store.insertFrames(listOf(wet.first().copy(red = 14, green = 214, blue = 20)))
        assertEquals(wet.first().rgbaText(), store.wetFramesInRange(lat, lon, 0L, Long.MAX_VALUE).first().rgbaText())
    }

    @Test
    fun `frames are read at the site's jittered fixes, never 1 km away`() = runBlocking {
        store.insertFrames(listOf(RadarFrameRow(37.417, -122.089, now, 86, 149, 193, 255, fetchedAt = now)))
        assertEquals(1, store.wetFramesInRange(37.4168434, -122.0891, 0L, Long.MAX_VALUE).size)
        assertEquals(0, store.wetFramesInRange(37.426, -122.089, 0L, Long.MAX_VALUE).size)
        assertEquals(null, store.newestFrameMs(37.426, -122.089))
    }

    @Test
    fun `marking confirms only the named frames, and the prune deletes by frame time`() = runBlocking {
        val rows = (0..2).map { RadarFrameRow(37.417, -122.089, now - it * 600_000L, 86, 149, 193, 255, fetchedAt = now) }
        store.insertFrames(rows)
        store.markStationRain(37.417, -122.089, listOf(now))
        assertEquals(listOf(false, false, true), store.wetFramesInRange(lat, lon, 0L, Long.MAX_VALUE).map { it.stationRain })

        pruneRadarFramesOlderThan(now - 600_000L)
        assertEquals(listOf(now - 600_000L, now), store.wetFramesInRange(lat, lon, 0L, Long.MAX_VALUE).map { it.frameTimeMs })
    }

    private fun png(r: Int, g: Int, b: Int, a: Int): ByteArray {
        val size = com.weatherwidget.shared.radar.RadarArea.GRID
        val img = java.awt.image.BufferedImage(size, size, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until size) for (x in 0 until size) img.setRGB(x, y, (a shl 24) or (r shl 16) or (g shl 8) or b)
        return java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "png", it) }.toByteArray()
    }
}
