package com.weatherwidget.shared.observations

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.shared.util.StoredDataVersion
import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.Instant
import java.util.Collections

/**
 * [RadarNowSampler.fillHistory] through a Ktor MockEngine: GetCapabilities lists NOAA's ~2 h of
 * frames, each GetFeatureInfo answers for its `time=`, and a station report confirms (plans/261129-radar-observed-rain-history.md).
 */
@Category(ShortDuration::class)
class RadarHistoryFillTest {
    private val lat = 37.417
    private val lon = -122.089
    private val now = Instant.parse("2026-11-29T19:00:00Z").toEpochMilli()

    /** NOAA's listing: a frame every 2 min from 17:00Z to 19:00Z. */
    private val listed = (0..60).map { now - 2 * 3_600_000L + it * 120_000L }

    private fun caps(times: List<Long>) =
        """<WMS_Capabilities><Layer><Dimension name="time" default="current" units="ISO8601">""" +
            times.joinToString(",") { Instant.ofEpochMilli(it).toString() } + "</Dimension></Layer></WMS_Capabilities>"

    private fun pixel(r: Int, g: Int, b: Int, a: Int) =
        """{"type":"FeatureCollection","features":[{"type":"Feature","id":"","geometry":null,"properties":{"RED_BAND":$r,"GREEN_BAND":$g,"BLUE_BAND":$b,"ALPHA_BAND":$a}}]}"""

    /** Today's blue at the site from 17:00Z to 17:40Z, dry otherwise. */
    private fun answerFor(time: String?): String {
        val t = time?.let { Instant.parse(it).toEpochMilli() } ?: now
        val wet = t in Instant.parse("2026-11-29T17:00:00Z").toEpochMilli()..Instant.parse("2026-11-29T17:40:00Z").toEpochMilli()
        return if (wet) pixel(86, 149, 193, 255) else pixel(0, 0, 0, 0)
    }

    private fun client(requests: MutableList<String>, listing: () -> List<Long>) = HttpClient(MockEngine) {
        engine {
            addHandler { request ->
                val kind = request.url.parameters["request"]
                requests += "$kind ${request.url.parameters["time"] ?: "-"}"
                if (kind == "GetCapabilities") {
                    respond(caps(listing()), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/xml"))
                } else {
                    respond(answerFor(request.url.parameters["time"]), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
        }
    }

    private class MemoryFrames(val readings: List<ObservationReading>) : RadarNowSampler.FrameStore {
        val rows = Collections.synchronizedMap(sortedMapOf<Long, RadarFrameRow>())
        override suspend fun newestFrameMs(latitude: Double, longitude: Double) = rows.keys.maxOrNull()
        override suspend fun insertFrames(rows: List<RadarFrameRow>) { rows.forEach { this.rows.putIfAbsent(it.frameTimeMs, it) } }
        override suspend fun wetFramesInRange(latitude: Double, longitude: Double, startMs: Long, endMs: Long) =
            rows.values.filter { it.frameTimeMs in startMs until endMs && it.isWet }
        override suspend fun stationReadings(latitude: Double, longitude: Double, startMs: Long, endMs: Long) =
            readings.filter { it.timestamp in startMs until endMs }
        override suspend fun markStationRain(latitude: Double, longitude: Double, frameTimesMs: List<Long>) {
            frameTimesMs.forEach { t -> rows[t]?.let { rows[t] = it.copy(stationRain = true) } }
        }
    }

    private val ksjcTrace = ObservationReading(
        stationId = "KSJC", stationName = "KSJC", timestamp = Instant.parse("2026-11-29T17:53:00Z").toEpochMilli(),
        temperature = 62f, condition = "Mostly Cloudy", locationLat = lat, locationLon = lon, distanceKm = 15.9f,
        api = WeatherSource.NWS.id, precipAmountMm = 0.001f,
        rawMetar = "METAR KSJC 291753Z 13009KT 10SM SCT060 BKN075 BKN090 17/13 A2991 RMK AO2 RAB32E46 SLP128 P0000 60000 T01720133",
    )

    private class MemoryNow : RadarNowSampler.Store {
        var sample: RadarNowSample? = null
        override fun read() = sample
        override fun write(sample: RadarNowSample) { this.sample = sample }
    }

    @Test
    fun `fills two hours at 10-min steps, confirms with a station, then reads only new frames`() = runBlocking {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        var listing = listed
        val frames = MemoryFrames(listOf(ksjcTrace))
        var clock = now
        val sampler = RadarNowSampler(client(requests) { listing }, MemoryNow(), frames) { clock }

        val first = sampler.fillHistory(lat, lon, "test")!!
        println("RadarHistoryFillTest first=${first.describe("test")} requests=${requests.size}")
        assertEquals(61, first.available)
        assertTrue("one per 10 min over 2 h: ${first.stored}", first.stored in 12..13)
        assertEquals(5, first.wet) // 17:00, 17:10, 17:20, 17:30, 17:40
        assertEquals("all five sit within an hour of KSJC's 17:53Z trace", 5, first.corroborated)
        assertTrue(frames.rows.values.filter { it.isWet }.all { it.stationRain })
        assertTrue(requests.all { it.startsWith("GetCapabilities") || it != "GetFeatureInfo -" })

        // Ten minutes later NOAA lists five more frames: only the one a full step on is read.
        requests.clear()
        listing = listed + (1..5).map { listed.last() + it * 120_000L }
        clock = now + 10 * 60_000L
        val second = sampler.fillHistory(lat, lon, "test")!!
        println("RadarHistoryFillTest second=${second.describe("test")} requests=$requests")
        assertEquals(1, second.stored)
        assertEquals(listOf("GetCapabilities -", "GetFeatureInfo ${Instant.ofEpochMilli(listing.last())}"), requests.toList())
    }

    @Test
    fun `outside NWS coverage or without a store nothing is fetched`() = runBlocking {
        val requests = mutableListOf<String>()
        assertEquals(null, RadarNowSampler(client(requests) { listed }, MemoryNow(), MemoryFrames(emptyList())) { now }.fillHistory(51.5, -0.12, "test"))
        assertEquals(null, RadarNowSampler(client(requests) { listed }, MemoryNow(), frames = null) { now }.fillHistory(lat, lon, "test"))
        assertEquals(emptyList<String>(), requests)
    }

    @Test
    fun `a current-conditions run logs wet history and bumps the version`() = runBlocking {
        val version = StoredDataVersion()
        val logs = mutableListOf<String>()
        val host = object : CurrentConditionsRun.Host {
            override fun visibleSources() = listOf(WeatherSource.NWS)
            override fun displayedSourceIds() = setOf(WeatherSource.NWS.id)
            override fun lastRunMs(latitude: Double, longitude: Double) = 0L
            override fun setLastRunMs(latitude: Double, longitude: Double, ms: Long) {}
            override fun lastAttemptMs(feedId: String) = 0L
            override fun markAttempt(feedId: String, ms: Long) {}
            override suspend fun fetch(feed: WeatherSource, latitude: Double, longitude: Double): CurrentConditionsRun.Reading? = null
            override fun recordSuccess(feed: WeatherSource) {}
            override fun recordFailure(feed: WeatherSource, error: Exception) {}
            override suspend fun log(tag: String, message: String, level: String) { logs += "$level $tag $message" }
        }
        val sampler = RadarNowSampler(client(mutableListOf()) { listed }, MemoryNow(), MemoryFrames(listOf(ksjcTrace))) { now }
        val before = version.current()
        CurrentConditionsRun(host, sampler, version) { now }.run(lat, lon, source = null, reason = "test", force = true)
        println("RadarHistoryFillTest logs=${logs.filter { "RADAR" in it }}")
        assertTrue(logs.any { it.startsWith("DEBUG RADAR_HISTORY reason=test") && "wet=5" in it })
        assertTrue(version.current() != before)
    }
}
