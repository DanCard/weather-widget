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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.Instant
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end tests for [UserRadarRefresh] through Ktor MockEngine, [RadarNowSampler], an
 * in-memory [RadarNowSampler.FrameStore], and [RainNow]
 * (plans/261203-radar-refresh-live-priority-and-user-trigger.md).
 */
@Category(ShortDuration::class)
class UserRadarRefreshTest {
    private val lat = 37.417
    private val lon = -122.089
    private val green = RadarPngTestImages.argb(14, 206, 20, 255)   // RAINING, 6 drops
    private val yellow = RadarPngTestImages.argb(230, 220, 10, 255) // RAINING, 10 drops
    private val blue = RadarPngTestImages.argb(78, 126, 178, 255)   // LIGHT, 1 drop

    private class MemoryStore : RadarNowSampler.Store {
        var sample: RadarNowSample? = null
        override fun read() = sample
        override fun write(sample: RadarNowSample) { this.sample = sample }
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

    private fun mockClient(
        now: () -> Long,
        requests: MutableList<String>,
        gate: CompletableDeferred<Unit>? = null,
        status: () -> HttpStatusCode = { HttpStatusCode.OK },
        image: () -> ByteArray,
    ) = HttpClient(MockEngine) {
        engine {
            addHandler { request ->
                val kind = request.url.parameters["request"]
                requests += "$kind"
                gate?.await()
                if (status() != HttpStatusCode.OK) {
                    respond("error", status(), headersOf(HttpHeaders.ContentType, "text/plain"))
                } else if (kind == "GetCapabilities") {
                    val t = Instant.ofEpochMilli(now()).toString()
                    respond(
                        """<WMS_Capabilities><Dimension name="time" units="ISO8601">$t</Dimension></WMS_Capabilities>""",
                        HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/xml"),
                    )
                } else {
                    respond(image(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                }
            }
        }
    }

    @Test
    fun `refreshes live radar, throttles within 2 minutes, and repaints on drop-count change`() = runBlocking {
        var clock = Instant.parse("2026-12-03T23:50:00Z").toEpochMilli()
        var currentImage = RadarPngTestImages.withPixels(mapOf((10 to 10) to green))
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val store = MemoryStore()
        val frames = MemoryFrames()
        val version = StoredDataVersion()
        val logs = mutableListOf<String>()
        val changedCount = AtomicInteger(0)

        val sampler = RadarNowSampler(mockClient({ clock }, requests) { currentImage }, store, frames) { clock }
        val runner = UserRadarRefresh(sampler, log = { tag, msg, level -> logs += "$level $tag $msg" }, version = version) { clock }

        // 1. First tap fetches green (6 drops), bumps version, and notifies onChanged.
        val first = runner.run(lat, lon, "user_refresh:widget") { changedCount.incrementAndGet() }
        println("UserRadarRefreshTest first=$first requests=${requests.size} changed=${changedCount.get()}")
        assertTrue(first is UserRadarRefresh.Outcome.Refreshed && first.refresh.changed)
        assertEquals(6, store.sample?.drops())
        assertEquals(1, changedCount.get())
        assertTrue(logs.any { "RADAR_NOW reason=user_refresh:widget" in it && "drops=6" in it })

        // 2. Tap 1m59s later is throttled with zero HTTP calls.
        val reqBefore = requests.size
        clock += UserRadarRefresh.THROTTLE_MS - 1_000L
        assertFalse(runner.due(lat, lon))
        val throttled = runner.run(lat, lon, "user_refresh:widget") { changedCount.incrementAndGet() }
        assertTrue(throttled is UserRadarRefresh.Outcome.Throttled)
        assertEquals(reqBefore, requests.size)
        assertEquals(1, changedCount.get())

        // 3. Tap at 2m00s runs again; within-level drop change (6 -> 10) still fires onChanged.
        clock += 1_000L
        currentImage = RadarPngTestImages.withPixels(mapOf((10 to 10) to yellow))
        assertTrue(runner.due(lat, lon))
        val second = runner.run(lat, lon, "user_refresh:popup") { changedCount.incrementAndGet() }
        assertTrue(second is UserRadarRefresh.Outcome.Refreshed && second.refresh.changed)
        assertEquals(10, store.sample?.drops())
        assertEquals(2, changedCount.get())

        // 4. Tap 2m later with blue (1 drop) overrides older stored green frame immediately.
        clock += UserRadarRefresh.THROTTLE_MS
        currentImage = RadarPngTestImages.withPixels(mapOf((10 to 10) to blue))
        val third = runner.run(lat, lon, "user_refresh:settings") { changedCount.incrementAndGet() }
        assertTrue(third is UserRadarRefresh.Outcome.Refreshed && third.refresh.changed)
        assertEquals(1, store.sample?.drops())
        assertEquals(3, changedCount.get())
    }

    @Test
    fun `concurrent taps coalesce under single-flight guard`() = runBlocking {
        val clock = Instant.parse("2026-12-03T23:55:00Z").toEpochMilli()
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val store = MemoryStore()
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    requests += it.url.parameters["request"].orEmpty()
                    started.complete(Unit)
                    gate.await()
                    respond(RadarPngTestImages.withPixels(mapOf((10 to 10) to blue)), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                }
            }
        }
        val sampler = RadarNowSampler(client, store, frames = null) { clock }
        val runner = UserRadarRefresh(sampler, log = { _, _, _ -> }) { clock }

        val first = async { runner.run(lat, lon, "user_refresh:widget") }
        started.await()
        val second = runner.run(lat, lon, "user_refresh:widget")
        gate.complete(Unit)
        val firstOutcome = first.await()

        println("UserRadarRefreshTest concurrent: first=$firstOutcome second=$second requests=$requests")
        assertTrue(firstOutcome is UserRadarRefresh.Outcome.Refreshed)
        assertEquals(UserRadarRefresh.Outcome.InFlight, second)
        assertEquals(1, requests.size)
    }

    @Test
    fun `a failed NOAA fetch preserves previous sample and does not repaint`() = runBlocking {
        var clock = Instant.parse("2026-12-03T23:55:00Z").toEpochMilli()
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val store = MemoryStore()
        val previous = RadarNowSample(lat, lon, clock - 10 * 60_000L, 14, 206, 20, 255, areaEcho = true)
        store.sample = previous
        val changedCount = AtomicInteger(0)

        val sampler = RadarNowSampler(
            mockClient({ clock }, requests, status = { HttpStatusCode.ServiceUnavailable }) { RadarPngTestImages.withPixels(emptyMap()) },
            store,
            frames = null,
        ) { clock }
        val runner = UserRadarRefresh(sampler, log = { _, _, _ -> }) { clock }

        val outcome = runner.run(lat, lon, "user_refresh:widget") { changedCount.incrementAndGet() }
        assertTrue(outcome is UserRadarRefresh.Outcome.Refreshed && !outcome.refresh.changed)
        assertEquals(previous, store.sample)
        assertEquals(0, changedCount.get())
        assertTrue("failed check did not advance checkedAtMs, so user can retry", runner.due(lat, lon))
    }
}
