package com.weatherwidget.shared.rainmap

import com.weatherwidget.data.remote.ApiUsageClassifier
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import javax.imageio.ImageIO

/**
 * Integration tests for [HrrrForecastRepository] (Ktor MockEngine + disk cache + real PNG decode),
 * [HrrrCoverage], HRRR formatting, and [ApiUsageClassifier].
 */
@Category(ShortDuration::class)
class HrrrForecastRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private val runInitIso = "2026-12-04T17:00:00Z"
    private val runInitMs = Instant.parse(runInitIso).toEpochMilli()
    private val metaJson = """{"model_init_utc":"$runInitIso","forecast_minute":0.0,"model_forecast_utc":"$runInitIso"}"""

    private val pngBytes: ByteArray = run {
        val img = BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, 0xFF51F051.toInt())
        ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
    }

    private val decoder = RadarImageDecoder { bytes ->
        val img = runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull() ?: return@RadarImageDecoder null
        val pixels = IntArray(img.width * img.height)
        img.getRGB(0, 0, img.width, img.height, pixels, 0, img.width)
        ArgbImage(img.width, img.height, pixels)
    }

    @Test
    fun `coverage includes CONUS cities and excludes Alaska, Hawaii, and Europe`() {
        assertTrue(HrrrCoverage.contains(37.4166, -122.0888)) // Mountain View
        assertTrue(HrrrCoverage.contains(47.6062, -122.3321)) // Seattle
        assertTrue(HrrrCoverage.contains(40.7128, -74.0060)) // NYC
        assertTrue(HrrrCoverage.contains(25.7617, -80.1918)) // Miami

        assertFalse(HrrrCoverage.contains(50.4501, 30.5234)) // Kyiv
        assertFalse(HrrrCoverage.contains(51.5074, -0.1278)) // London
        assertFalse(HrrrCoverage.contains(61.2181, -149.9003)) // Anchorage
        assertFalse(HrrrCoverage.contains(21.3069, -157.8583)) // Honolulu
    }

    @Test
    fun `loads HRRR metadata and EPSG 4326 GetMap frames, caches on disk, and skips past hours`() = runBlocking {
        val urls = mutableListOf<String>()
        // 2 hours into the run → skips lead 0 and 60 min (past > 30 min), keeps 120..1080 (17 frames).
        val now = runInitMs + 2 * 3_600_000L
        val client = HttpClient(MockEngine { req ->
            val u = req.url.toString()
            synchronized(urls) { urls.add(u) }
            if (u.endsWith(".json")) respond(metaJson, HttpStatusCode.OK)
            else respond(pngBytes, HttpStatusCode.OK)
        })
        val repo = HrrrForecastRepository(client, tmp.root, decoder, nowMs = { now })

        val loop = repo.load(37.42, -122.09, HrrrProduct.RADAR, detail = false).getOrThrow()
        assertEquals(runInitMs, loop.runInitMs)
        assertEquals(17, loop.frames.size)
        assertEquals(120, loop.frames.first().leadMinutes)
        assertEquals(1080, loop.frames.last().leadMinutes)

        val mapUrls = urls.filter { "GetMap" in it }
        assertEquals(17, mapUrls.size)
        val sample = mapUrls.first()
        assertTrue("WMS 1.1.1 SRS=EPSG:4326: $sample", "SRS=EPSG:4326" in sample && "refd.cgi" in sample)
        // Verify lon,lat order (minLon is negative ~ -132, minLat is positive ~ 29).
        val bbox = Regex("BBOX=([^&]+)").find(sample)!!.groupValues[1].replace("%2C", ",").split(",").map { it.toDouble() }
        assertTrue("minLon < maxLon < 0: $bbox", bbox[0] < bbox[2] && bbox[2] < 0.0)
        assertTrue("0 < minLat < maxLat: $bbox", bbox[1] > 0.0 && bbox[1] < bbox[3])

        // Reopen within TTL: served 100% from disk cache (0 additional HTTP requests).
        val beforeReopen = urls.size
        val cached = repo.load(37.42, -122.09, HrrrProduct.RADAR, detail = false).getOrThrow()
        assertEquals(beforeReopen, urls.size)
        assertEquals(17, cached.frames.size)
    }

    @Test
    fun `corrupt metadata or PNG bytes are never cached and retry recovers`() = runBlocking {
        var corrupt = true
        val client = HttpClient(MockEngine { req ->
            val u = req.url.toString()
            if (corrupt) {
                respond("<html>bad</html>", HttpStatusCode.OK)
            } else if (u.endsWith(".json")) {
                respond(metaJson, HttpStatusCode.OK)
            } else {
                respond(pngBytes, HttpStatusCode.OK)
            }
        })
        val repo = HrrrForecastRepository(client, tmp.root, decoder, nowMs = { runInitMs })

        val fail = repo.load(37.42, -122.09, HrrrProduct.PRECIP_TYPE, detail = true)
        assertTrue(fail.isFailure)
        assertEquals(RainLoopLoadError.Kind.BAD_DATA, RainLoopLoadError.of(fail.exceptionOrNull()!!, HrrrForecastRepository.HOST).kind)

        corrupt = false
        val recovered = repo.load(37.42, -122.09, HrrrProduct.PRECIP_TYPE, detail = true).getOrThrow()
        assertEquals(19, recovered.frames.size)
        assertEquals(HrrrProduct.PRECIP_TYPE, recovered.product)
    }

    @Test
    fun `partial frame failures still play remaining frames and all-fail surfaces error`() = runBlocking {
        var failAll = false
        val client = HttpClient(MockEngine { req ->
            val u = req.url.toString()
            when {
                u.endsWith(".json") -> respond(metaJson, HttpStatusCode.OK)
                failAll -> respond("not png", HttpStatusCode.OK)
                "refd_0060" in u -> respond("err", HttpStatusCode.ServiceUnavailable)
                else -> respond(pngBytes, HttpStatusCode.OK)
            }
        })
        val repo = HrrrForecastRepository(client, tmp.root, decoder, nowMs = { runInitMs })
        val partial = repo.load(37.42, -122.09).getOrThrow()
        assertEquals(18, partial.frames.size)

        // Fresh dir where every PNG is undecodable → BAD_DATA failure.
        val repoFail = HrrrForecastRepository(client, tmp.newFolder("all_fail"), decoder, nowMs = { runInitMs })
        failAll = true
        val failed = repoFail.load(37.42, -122.09)
        assertTrue(failed.isFailure)
        assertEquals(RainLoopLoadError.Kind.BAD_DATA, RainLoopLoadError.of(failed.exceptionOrNull()!!, HrrrForecastRepository.HOST).kind)
    }

    @Test
    fun `HRRR readout, legends, and API usage classification are consistent`() {
        val frame0 = HrrrFrame(0, runInitMs, ArgbImage(1, 1, intArrayOf(0)))
        val frame4 = HrrrFrame(240, runInitMs + 4 * 3_600_000L, ArgbImage(1, 1, intArrayOf(0)))
        val loop = HrrrLoop(HrrrProduct.RADAR, com.weatherwidget.shared.radar.RadarBox.around(37.42, -122.09), runInitMs, listOf(frame0, frame4), runInitMs)

        val r0 = RainMapFormatting.hrrrReadout(loop, 0, ZoneId.of("America/Los_Angeles"), Locale.US, use24HourClock = false)
        assertEquals(0, r0.leadHours)
        assertEquals("Simulated radar · now", RainMapFormatting.englishHrrrHereText(r0))

        val r4 = RainMapFormatting.hrrrReadout(loop, 1, ZoneId.of("America/Los_Angeles"), Locale.US, use24HourClock = false)
        assertEquals(4, r4.leadHours)
        assertEquals("Simulated radar · +4 h", RainMapFormatting.englishHrrrHereText(r4))

        assertEquals(4, RainMapFormatting.hrrrLegend(HrrrProduct.RADAR).size)
        assertEquals(4, RainMapFormatting.hrrrLegend(HrrrProduct.PRECIP_TYPE).size)

        assertEquals(
            ApiUsageClassifier.Key(ApiUsageClassifier.IEM_HRRR, "hrrr/meta"),
            ApiUsageClassifier.classify("mesonet.agron.iastate.edu", "/data/gis/images/4326/hrrr/refd_0000.json", ""),
        )
        assertEquals(
            ApiUsageClassifier.Key(ApiUsageClassifier.IEM_HRRR, "hrrr/frame"),
            ApiUsageClassifier.classify("mesonet.agron.iastate.edu", "/cgi-bin/wms/hrrr/refd.cgi", "SERVICE=WMS&REQUEST=GetMap"),
        )
    }
}
