package com.weatherwidget.shared.rainmap

import com.weatherwidget.shared.radar.ArgbImage
import com.weatherwidget.shared.radar.RadarImageDecoder
import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Instant
import javax.imageio.ImageIO

/**
 * Integration tests for shared [RainMapSession] wired to a real [RainGridRepository]
 * (Ktor MockEngine + disk cache).
 */
@Category(ShortDuration::class)
class RainMapSessionTest {
    @get:Rule val tmp = TemporaryFolder()

    private val baseTimeSec = 1_800_000_000L
    private val lat = 37.4166
    private val lon = -122.0888

    private fun jsonBody(pointCount: Int = 225, mmHour0: Float = 1.0f, mmHour1: Float = 2.0f, mmHour2: Float = 3.0f): String =
        (0 until pointCount).joinToString(",", "[", "]") {
            """{"latitude":0,"longitude":0,"hourly":{"time":[$baseTimeSec,${baseTimeSec + 3600},${baseTimeSec + 7200}],""" +
                """"precipitation":[$mmHour0,$mmHour1,$mmHour2],"precipitation_probability":[20,50,80]}}"""
        }

    @Test
    fun `initial load starts at now, playback wraps back to now, and layer switching updates state`() = runBlocking {
        val repo = RainGridRepository(
            HttpClient(MockEngine { respond(jsonBody(), HttpStatusCode.OK) }),
            tmp.root,
            nowMs = { baseTimeSec * 1000L + 1_800_000L },
        )
        val session = RainMapSession(repo, nowMs = { baseTimeSec * 1000L + 1_800_000L })

        assertTrue(session.load(lat, lon))
        val loaded = session.state.value
        assertNotNull(loaded.grid)
        assertFalse(loaded.loading)
        assertNull(loaded.error)
        assertEquals(0.5, loaded.nowPos, 1e-6)
        assertEquals(0.5, loaded.pos, 1e-6)

        // Advance past the last hour (2.0) — must wrap back to nowPos (0.5), never 0.0.
        session.seekTo(1.99)
        session.advanceTick(tickMs = 1_000L)
        assertEquals(0.5, session.state.value.pos, 1e-6)

        // Pausing holds position.
        session.togglePlay()
        assertFalse(session.state.value.playing)
        session.advanceTick(tickMs = 1_000L)
        assertEquals(0.5, session.state.value.pos, 1e-6)

        // Layer selection switches cleanly.
        session.selectLayer(RainLayer.TOTAL)
        assertEquals(RainLayer.TOTAL, session.state.value.layer)
    }

    @Test
    fun `zoom switch preserves timeline position and reverts zoom flag when detail fetch fails`() = runBlocking {
        var calls = 0
        var failDetail = false
        val repo = RainGridRepository(
            HttpClient(MockEngine {
                calls++
                if (failDetail) respond("rate limited", HttpStatusCode.TooManyRequests)
                else respond(jsonBody(), HttpStatusCode.OK)
            }),
            tmp.root,
            nowMs = { baseTimeSec * 1000L },
        )
        val session = RainMapSession(repo, nowMs = { baseTimeSec * 1000L })

        // First load (WIDE) succeeds.
        assertTrue(session.load(lat, lon))
        session.seekTo(1.4)
        assertFalse(session.state.value.detail)

        // Zoom in fails: keeps the WIDE grid on screen, records RATE_LIMITED, and reverts detail to false.
        failDetail = true
        assertFalse(session.toggleZoom(lat, lon))
        val afterFail = session.state.value
        assertNotNull("previous grid stays on screen", afterFail.grid)
        assertFalse("zoom button reverts to match displayed WIDE grid", afterFail.detail)
        assertEquals(RainLoopLoadError.Kind.RATE_LIMITED, afterFail.error?.kind)
        assertEquals(1.4, afterFail.pos, 1e-6)

        // Retry zoom in succeeds: switches to DETAIL and preserves pos = 1.4.
        failDetail = false
        assertTrue(session.toggleZoom(lat, lon))
        val afterDetail = session.state.value
        assertTrue(afterDetail.detail)
        assertNull(afterDetail.error)
        assertEquals(1.4, afterDetail.pos, 1e-6)
        assertEquals(3, calls)
    }

    @Test
    fun `initial failure sets error and subsequent retry recovers`() = runBlocking {
        var fail = true
        val repo = RainGridRepository(
            HttpClient(MockEngine {
                if (fail) respond("down", HttpStatusCode.ServiceUnavailable)
                else respond(jsonBody(), HttpStatusCode.OK)
            }),
            tmp.root,
            nowMs = { baseTimeSec * 1000L },
        )
        val session = RainMapSession(repo, nowMs = { baseTimeSec * 1000L })

        assertFalse(session.load(lat, lon))
        assertNull(session.state.value.grid)
        assertEquals(RainLoopLoadError.Kind.HTTP, session.state.value.error?.kind)
        assertEquals(503, session.state.value.error?.status)

        fail = false
        assertTrue(session.load(lat, lon))
        assertNotNull(session.state.value.grid)
        assertNull(session.state.value.error)
    }

    private fun samplePng(): ByteArray {
        val img = BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, 0xFF22C55E.toInt())
        return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
    }

    private val imageDecoder = RadarImageDecoder { bytes ->
        val img = runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull() ?: return@RadarImageDecoder null
        val px = IntArray(img.width * img.height)
        img.getRGB(0, 0, img.width, img.height, px, 0, img.width)
        ArgbImage(img.width, img.height, px)
    }

    @Test
    fun `CONUS defaults to HRRR, supports Radar-Type and zoom revert, and switches seamlessly to Open-Meteo`() = runBlocking {
        val runInitIso = Instant.ofEpochSecond(baseTimeSec).toString()
        val metaJson = """{"model_init_utc":"$runInitIso","forecast_minute":0.0,"model_forecast_utc":"$runInitIso"}"""
        val png = samplePng()
        var failHrrr = false

        val gridRepo = RainGridRepository(
            HttpClient(MockEngine { respond(jsonBody(), HttpStatusCode.OK) }),
            tmp.newFolder("grid"),
            nowMs = { baseTimeSec * 1000L },
        )
        val hrrrRepo = HrrrForecastRepository(
            HttpClient(MockEngine { req ->
                val u = req.url.toString()
                when {
                    failHrrr -> respond("err", HttpStatusCode.ServiceUnavailable)
                    u.endsWith(".json") -> respond(metaJson, HttpStatusCode.OK)
                    else -> respond(png, HttpStatusCode.OK)
                }
            }),
            tmp.newFolder("hrrr"),
            imageDecoder,
            nowMs = { baseTimeSec * 1000L },
        )
        val session = RainMapSession(repo = gridRepo, hrrrRepo = hrrrRepo, nowMs = { baseTimeSec * 1000L })

        // CONUS defaults to HRRR 3 km.
        assertTrue(session.load(lat, lon))
        assertEquals(RainMapSource.HRRR, session.state.value.source)
        assertTrue(session.state.value.hrrrAvailable)
        assertNotNull(session.state.value.hrrrLoop)
        assertEquals(HrrrProduct.RADAR, session.state.value.hrrrProduct)

        // Advance to +2h and switch to PRECIP_TYPE — preserves timeline frame.
        session.seekTo(2.0)
        assertTrue(session.selectHrrrProduct(lat, lon, HrrrProduct.PRECIP_TYPE))
        assertEquals(HrrrProduct.PRECIP_TYPE, session.state.value.hrrrProduct)
        assertEquals(2.0, session.state.value.pos, 1e-6)

        // Failed zoom toggle on HRRR reverts detail back to false and keeps map visible.
        failHrrr = true
        assertFalse(session.toggleZoom(lat, lon))
        assertFalse(session.state.value.detail)
        assertNotNull(session.state.value.hrrrLoop)
        assertEquals(RainLoopLoadError.Kind.HTTP, session.state.value.error?.kind)

        // Switch to Open-Meteo succeeds and clears error.
        failHrrr = false
        assertTrue(session.selectSource(lat, lon, RainMapSource.OPEN_METEO))
        assertEquals(RainMapSource.OPEN_METEO, session.state.value.source)
        assertNotNull(session.state.value.grid)
        assertNull(session.state.value.error)

        // Switch back to HRRR succeeds cleanly.
        assertTrue(session.selectSource(lat, lon, RainMapSource.HRRR))
        assertEquals(RainMapSource.HRRR, session.state.value.source)
    }

    @Test
    fun `outside CONUS defaults to Open-Meteo with hrrrAvailable false`() = runBlocking {
        val gridRepo = RainGridRepository(
            HttpClient(MockEngine { respond(jsonBody(), HttpStatusCode.OK) }),
            tmp.newFolder("grid_kyiv"),
            nowMs = { baseTimeSec * 1000L },
        )
        val hrrrRepo = HrrrForecastRepository(
            HttpClient(MockEngine { error("HRRR must never be called outside CONUS") }),
            tmp.newFolder("hrrr_kyiv"),
            imageDecoder,
            nowMs = { baseTimeSec * 1000L },
        )
        val session = RainMapSession(repo = gridRepo, hrrrRepo = hrrrRepo, nowMs = { baseTimeSec * 1000L })

        assertTrue(session.load(50.45, 30.52)) // Kyiv
        assertEquals(RainMapSource.OPEN_METEO, session.state.value.source)
        assertFalse(session.state.value.hrrrAvailable)
        assertNotNull(session.state.value.grid)
    }
}
