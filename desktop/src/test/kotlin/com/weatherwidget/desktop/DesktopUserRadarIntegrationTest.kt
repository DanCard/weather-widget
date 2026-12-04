package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopRadarFrameStore
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.shared.observations.RadarNowSampler
import com.weatherwidget.shared.observations.RainNow
import com.weatherwidget.shared.observations.UserRadarRefresh
import com.weatherwidget.shared.radar.RadarArea
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO

/**
 * Integration test for desktop's user-triggered radar refresh across real SQLite
 * (`DesktopWeatherDatabase` + `DesktopRadarFrameStore`), real `FileRadarNowStore`, real Unix
 * socket (`DaemonFetchServer` / `DaemonFetchClient`), Ktor `MockEngine`, and shared
 * [UserRadarRefresh] (plans/261203-radar-refresh-live-priority-and-user-trigger.md).
 */
@Category(ShortDuration::class)
class DesktopUserRadarIntegrationTest {
    private lateinit var dir: Path
    private lateinit var db: DesktopWeatherDatabase
    private lateinit var dao: DesktopWeatherDao
    private lateinit var radarFile: File
    private val daemonScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: DaemonFetchServer? = null

    private val lat = 37.417
    private val lon = -122.089

    private fun solidPng(r: Int, g: Int, b: Int, a: Int = 255): ByteArray {
        val size = RadarArea.GRID
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val argb = (a shl 24) or (r shl 16) or (g shl 8) or b
        for (y in 0 until size) for (x in 0 until size) img.setRGB(x, y, argb)
        return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
    }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory(Path.of("/tmp"), "duri")
        db = DesktopWeatherDatabase(dir.resolve("weather.db")).apply { initialize() }
        dao = DesktopWeatherDao(db)
        radarFile = File(dir.toFile(), "radar-now.txt")
    }

    @After
    fun tearDown() {
        server?.close()
        daemonScope.cancel()
        db.getConnection().close()
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `RADAR fetch request updates radar-now file, ignores stale green frame, and enforces 2-min throttle`() = runBlocking {
        var clock = Instant.parse("2026-12-03T23:52:48Z").toEpochMilli()
        val olderGreenFrameMs = Instant.parse("2026-12-03T23:44:15Z").toEpochMilli()
        val frameStore = DesktopRadarFrameStore(dao)
        frameStore.insertFrames(
            listOf(RadarFrameRow(lat, lon, olderGreenFrameMs, 14, 206, 20, 255, fetchedAt = olderGreenFrameMs)),
        )

        var currentImage = solidPng(78, 126, 178) // blue -> 1 drop (RADAR_TRACE)
        val httpHits = AtomicInteger(0)
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    httpHits.incrementAndGet()
                    if (request.url.parameters["request"] == "GetCapabilities") {
                        val times = (0 until 60).map { clock - (59 - it) * 120_000L }
                        respond(
                            """<WMS_Capabilities><Dimension name="time" units="ISO8601">""" +
                                times.joinToString(",") { Instant.ofEpochMilli(it).toString() } + "</Dimension></WMS_Capabilities>",
                            HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/xml"),
                        )
                    } else {
                        respond(currentImage, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                    }
                }
            }
        }
        val fileStore = FileRadarNowStore(radarFile)
        val sampler = RadarNowSampler(client, fileStore, frameStore) { clock }
        val notifyCount = AtomicInteger(0)
        val runner = UserRadarRefresh(sampler, log = { tag, msg, level -> dao.log(tag, msg, level) }) { clock }

        server = DaemonFetchServer(dir, daemonScope, { _, _, _ -> }) { req ->
            assertEquals(FetchRequest.Kind.RADAR, req.kind)
            val outcome = runner.run(req.lat, req.lon, req.reason) { notifyCount.incrementAndGet() }
            val changed = (outcome as? UserRadarRefresh.Outcome.Refreshed)?.refresh?.changed == true
            FetchResponse(ok = outcome !is UserRadarRefresh.Outcome.Failed, changed = changed)
        }.apply { start() }
        val socket = dir.resolve(FETCH_REQUEST_SOCKET)
        val deadline = System.currentTimeMillis() + 5_000
        while (!Files.exists(socket) && System.currentTimeMillis() < deadline) Thread.sleep(10)

        val fetchClient = DaemonFetchClient(dir)
        val req = FetchRequest(FetchRequest.Kind.RADAR, "SILURIAN", lat, lon, "settings", "user_refresh:settings")

        // 1. Live blue read beats the 8.5-min-old green row in real SQLite radar_frames.
        val r1 = fetchClient.send(req)
        println("DesktopUserRadarIntegrationTest r1=$r1 file=${radarFile.readText()} notify=${notifyCount.get()}")
        assertTrue(r1.ok && r1.changed)
        assertEquals(1, notifyCount.get())
        val stored1 = FileRadarNowStore(radarFile).read()!!
        assertEquals(1, stored1.drops())
        val verdict1 = RainNow.resolve(emptyList(), stored1, "SILURIAN", clock)
        assertEquals(RainNow.Level.RADAR_TRACE, verdict1.level)
        assertEquals(1, verdict1.drops)

        // 2. Immediate second click within 2 min is throttled (no extra HTTP calls, no UI notify).
        val hitsAfterFirst = httpHits.get()
        clock += 60_000L
        val r2 = fetchClient.send(req)
        assertTrue(r2.ok)
        assertFalse(r2.changed)
        assertEquals(hitsAfterFirst, httpHits.get())
        assertEquals(1, notifyCount.get())

        // 3. Click after 2 min fetches yellow (10 drops) and notifies UI.
        clock += 60_000L
        currentImage = solidPng(230, 220, 10)
        val r3 = fetchClient.send(req)
        assertTrue(r3.ok && r3.changed)
        assertEquals(2, notifyCount.get())
        assertEquals(10, FileRadarNowStore(radarFile).read()!!.drops())
    }
}
