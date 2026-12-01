package com.weatherwidget.shared.observations

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.shared.radar.RadarPngTestImages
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.Instant
import java.util.Collections

/**
 * The rain-now radar input end to end through a Ktor MockEngine, the sampler, an in-memory frame
 * store, [RadarWatch] and [RainNow] (plans/261130-rain-now-misses-real-rain.md): the misses of
 * 2026-11-29/30 now light the dots.
 */
@Category(ShortDuration::class)
class RadarWatchTest {
    private val lat = 37.417
    private val lon = -122.089
    private val green = RadarPngTestImages.argb(55, 214, 105, 255)

    /** NOAA lists a frame every 2 min up to [now]; each GetMap answers [image] for its time. */
    private class Mock(var now: Long, var image: (frameMs: Long?) -> ByteArray) {
        val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    val kind = request.url.parameters["request"]
                    val time = request.url.parameters["time"]
                    requests += "$kind ${time ?: "-"}"
                    if (kind == "GetCapabilities") {
                        val times = (0 until 60).map { now - (59 - it) * 120_000L }
                        respond(
                            """<WMS_Capabilities><Dimension name="time" units="ISO8601">""" +
                                times.joinToString(",") { Instant.ofEpochMilli(it).toString() } + "</Dimension></WMS_Capabilities>",
                            HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/xml"),
                        )
                    } else {
                        respond(image(time?.let { Instant.parse(it).toEpochMilli() }), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                    }
                }
            }
        }
    }

    private class MemoryFrames : RadarNowSampler.FrameStore {
        val rows = Collections.synchronizedMap(sortedMapOf<Long, RadarFrameRow>())
        override suspend fun newestFrameMs(latitude: Double, longitude: Double) = rows.keys.maxOrNull()
        override suspend fun insertFrames(rows: List<RadarFrameRow>) { rows.forEach { this.rows.putIfAbsent(it.frameTimeMs, it) } }
        override suspend fun wetFramesInRange(latitude: Double, longitude: Double, startMs: Long, endMs: Long) =
            rows.values.filter { it.frameTimeMs in startMs until endMs && it.isWet }
        override suspend fun stationReadings(latitude: Double, longitude: Double, startMs: Long, endMs: Long) = emptyList<ObservationReading>()
        override suspend fun markStationRain(latitude: Double, longitude: Double, frameTimesMs: List<Long>) = Unit
    }

    private class MemoryNow : RadarNowSampler.Store {
        var sample: RadarNowSample? = null
        override fun read() = sample
        override fun write(sample: RadarNowSample) { this.sample = sample }
    }

    private class RecordingNow : RadarNowSampler.Store {
        val writes = mutableListOf<RadarNowSample>()
        val sample: RadarNowSample? get() = writes.lastOrNull()
        override fun read() = sample
        override fun write(sample: RadarNowSample) { writes += sample }
    }

    private fun rainNow(sample: RadarNowSample?, now: Long) =
        RainNow.resolve(readings = emptyList(), radar = sample, displaySourceId = "NWS", nowMs = now).level

    /**
     * 2026-11-29 18:23: the 18:16 frame was green at the site, the "now" read landed on a later dry
     * frame, and the dots stayed off while KNUQ measured 2.8 mm that hour. The 18:16 frame is the
     * newest stored one (the next is not a full step newer yet), so it outranks the read.
     */
    @Test
    fun `a wet frame the read missed lights the dots, aging from the frame's own time`() = runBlocking {
        val now = Instant.parse("2026-11-30T02:23:30Z").toEpochMilli()
        val wetFrame = Instant.parse("2026-11-30T02:16:30Z").toEpochMilli()
        val mock = Mock(now) { RadarPngTestImages.withPixels(emptyMap()) }
        val store = MemoryNow()
        val frames = MemoryFrames()
        frames.rows[wetFrame] = RadarFrameRow(lat, lon, wetFrame, 55, 214, 105, 255, fetchedAt = wetFrame)
        val sampler = RadarNowSampler(mock.client, store, frames) { now }
        val refresh = sampler.refresh(lat, lon, "test")
        println("RadarWatchTest frame: after=${refresh.after} fromFrame=${refresh.fromFrame} history=${refresh.history?.describe("test")} stored=${frames.rows.keys}")
        assertEquals("nothing a full step newer to store", 0, refresh.history?.stored)
        assertTrue(refresh.fromFrame)
        assertEquals(RainNow.Level.RAINING, refresh.after?.level())
        assertEquals(wetFrame, refresh.after?.sampledAtMs)
        assertEquals(now, refresh.after?.checkedAtMs)
        assertEquals(RainNow.Level.RAINING, rainNow(store.sample, now))
        // It ages out as a read would: RADAR_MAX_AGE_MS after the frame, not after the read.
        assertNull(rainNow(store.sample, wetFrame + RainNow.RADAR_MAX_AGE_MS + 1))
    }

    /**
     * Fold 4, 2026-11-30 20:54 PST (04:54Z): frames 20:22 green, 20:31 green-teal, 20:42 blue, 20:51
     * dry, and the read dry. The strongest-frame rule promoted 20:31 and the dots stayed on in the dry
     * (plans/261130-rain-now-stale-frame-outranks-dry.md). The newest frame is dry: the shower passed.
     */
    @Test
    fun `a newer dry frame ends the shower - an older wet frame does not outrank a dry read`() = runBlocking {
        val now = Instant.parse("2026-12-01T04:54:18Z").toEpochMilli()
        val site = 10 to 10
        val byFrame = mapOf(
            Instant.parse("2026-12-01T04:24:18Z").toEpochMilli() to RadarPngTestImages.argb(34, 214, 63, 255),
            Instant.parse("2026-12-01T04:34:18Z").toEpochMilli() to RadarPngTestImages.argb(83, 210, 167, 255),
            Instant.parse("2026-12-01T04:44:18Z").toEpochMilli() to RadarPngTestImages.argb(73, 99, 161, 255),
        )
        val mock = Mock(now) { t ->
            val pixel = t?.let { time -> byFrame.entries.firstOrNull { kotlin.math.abs(it.key - time) < 60_000L }?.value }
            RadarPngTestImages.withPixels(if (pixel != null) mapOf(site to pixel) else emptyMap())
        }
        val store = RecordingNow()
        val frames = MemoryFrames()
        val refresh = RadarNowSampler(mock.client, store, frames) { now }.refresh(lat, lon, "radar_watch")
        println(
            "RadarWatchTest passed: after=${refresh.after} fromFrame=${refresh.fromFrame} " +
                "frames=${frames.rows.values.map { "${Instant.ofEpochMilli(it.frameTimeMs)}=${it.rgbaText()}" }} writes=${store.writes}",
        )
        assertEquals("three wet frames stored", 3, frames.rows.values.count { it.isWet })
        assertTrue("newest stored frame is dry", frames.rows.values.maxBy { it.frameTimeMs }.isWet.not())
        assertFalse(refresh.fromFrame)
        assertNull(refresh.after?.level())
        assertNull(rainNow(store.sample, now))
        assertEquals("the read is stored once, never a frame first", 1, store.writes.size)
    }

    /** One write per refresh: a render between two writes flashed off then on (Fold 4, 20:54:23). */
    @Test
    fun `a promoted frame is the only write - the dry read never reaches the store`() = runBlocking {
        val now = Instant.parse("2026-11-30T02:23:30Z").toEpochMilli()
        val wetFrame = Instant.parse("2026-11-30T02:16:30Z").toEpochMilli()
        val mock = Mock(now) { RadarPngTestImages.withPixels(emptyMap()) }
        val store = RecordingNow()
        val frames = MemoryFrames()
        frames.rows[wetFrame] = RadarFrameRow(lat, lon, wetFrame, 55, 214, 105, 255, fetchedAt = wetFrame)
        RadarNowSampler(mock.client, store, frames) { now }.refresh(lat, lon, "test")
        println("RadarWatchTest single write: writes=${store.writes}")
        assertEquals(listOf(wetFrame), store.writes.map { it.sampledAtMs })
    }

    /** 2026-11-30 08:52–09:02: the site's own pixel dry, green one pixel over; the old read saw nothing. */
    @Test
    fun `a shower at the edge of the site's pixel lights the dots`() = runBlocking {
        val now = Instant.parse("2026-11-30T16:56:16Z").toEpochMilli()
        val mock = Mock(now) { RadarPngTestImages.withPixels(mapOf((11 to 10) to green)) }
        val store = MemoryNow()
        RadarNowSampler(mock.client, store, MemoryFrames()) { now }.refresh(lat, lon, "test")
        println("RadarWatchTest edge: stored=${store.sample}")
        assertEquals(RainNow.Level.RAINING, rainNow(store.sample, now))
        assertTrue(store.sample!!.areaEcho)
    }

    @Test
    fun `the watch reads every 5 minutes only while the screen is on and an echo is about`() = runBlocking {
        var clock = Instant.parse("2026-11-30T16:46:00Z").toEpochMilli()
        // An echo 5 km away: about, not at the site.
        var image = RadarPngTestImages.withPixels(mapOf((15 to 10) to green))
        val mock = Mock(clock) { image }
        val store = MemoryNow()
        val version = StoredDataVersion()
        val logs = mutableListOf<String>()
        val sampler = RadarNowSampler(mock.client, store, MemoryFrames()) { clock }
        val watch = RadarWatch(sampler, log = { tag, message, level -> logs += "$level $tag $message" }, version = version) { clock }

        // No read yet: nothing says rain is about.
        assertFalse(watch.due(lat, lon, screenOn = true))
        sampler.refresh(lat, lon, "charging_loop")
        assertTrue(store.sample!!.areaEcho)
        assertNull(rainNow(store.sample, clock))

        clock += 4 * 60_000L; mock.now = clock
        assertFalse("4 min after a read", watch.due(lat, lon, screenOn = true))
        clock += 60_000L; mock.now = clock
        assertFalse("screen off", watch.due(lat, lon, screenOn = false))
        assertTrue("5 min, screen on, echo about", watch.due(lat, lon, screenOn = true))

        // The shower arrives: the tick reads it, logs the change and bumps the version.
        image = RadarPngTestImages.withPixels(mapOf((10 to 10) to green))
        val before = version.current()
        val refresh = watch.tick(lat, lon, screenOn = true)
        println("RadarWatchTest tick: after=${refresh?.after} logs=$logs requests=${mock.requests.size}")
        assertNotNull(refresh)
        assertEquals(RainNow.Level.RAINING, rainNow(store.sample, clock))
        assertTrue(version.current() != before)
        assertTrue(logs.toString(), logs.any { it.startsWith("INFO RADAR_NOW reason=radar_watch") && "level=RAINING was=none" in it })
        assertNull("just read", watch.tick(lat, lon, screenOn = true))

        // Clear skies: the next read stops the watch.
        clock += 5 * 60_000L; mock.now = clock
        image = RadarPngTestImages.withPixels(emptyMap())
        // The wet frame just read still counts for RADAR_MAX_AGE_MS; past that the read is dry.
        clock += RainNow.RADAR_MAX_AGE_MS; mock.now = clock
        watch.tick(lat, lon, screenOn = true)
        assertFalse(store.sample!!.areaEcho)
        clock += 10 * 60_000L
        assertFalse("no echo about: back to the regular runs", watch.due(lat, lon, screenOn = true))
    }
}
