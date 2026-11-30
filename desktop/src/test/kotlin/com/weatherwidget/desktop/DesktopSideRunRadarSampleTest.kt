package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.RainNow
import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * plans/261129-rain-now-station-hourly-amount.md: the daemon's non-primary side run builds its
 * repository without naming a radar sampler (`DaemonRuntime`'s "Non-primary actuals refresh"). On
 * 2026-11-29 such runs stamped the site's freshness gate at 21:55:01–06 without sampling, so the
 * charging loop at 21:55:08 was skipped and the header kept a dry radar sample while radar was wet.
 *
 * Integration: a real [DesktopWeatherService] (Ktor MockEngine), the real desktop SQLite DAO and
 * `radar_frames` store, the shared [com.weatherwidget.shared.observations.CurrentConditionsRun], and
 * the file radar store the UI process reads.
 */
@Category(ShortDuration::class)
class DesktopSideRunRadarSampleTest {
    private lateinit var tempDbPath: Path
    private lateinit var database: DesktopWeatherDatabase
    private lateinit var dao: DesktopWeatherDao
    private lateinit var cacheDir: File

    private val lat = 37.417
    private val lon = -122.089

    @Before
    fun setup() {
        tempDbPath = Files.createTempFile("weather-side-run-radar", ".db")
        database = DesktopWeatherDatabase(tempDbPath).apply { initialize() }
        dao = DesktopWeatherDao(database)
        cacheDir = Files.createTempDirectory("radar-now").toFile()
    }

    @After
    fun teardown() {
        database.getConnection().close()
        Files.deleteIfExists(tempDbPath)
        cacheDir.deleteRecursively()
    }

    @Test
    fun `a side run's repository built without a sampler still samples radar into the UI's file`() = runBlocking {
        val frame = Instant.now().minusSeconds(120).toString()
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        val client = HttpClient(MockEngine { request ->
            val op = request.url.parameters["request"]
            asked += "${request.url.host}:${op ?: request.url.encodedPath}"
            when {
                request.url.host == "opengeo.ncep.noaa.gov" && op == "GetMap" -> respond(
                    greenPng(),
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "image/png"),
                )
                request.url.host == "opengeo.ncep.noaa.gov" && op == "GetCapabilities" -> respond(
                    """<WMS_Capabilities><Dimension name="time" default="$frame" units="ISO8601">$frame</Dimension></WMS_Capabilities>""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "text/xml"),
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        })
        val radarStore = FileRadarNowStore(File(cacheDir, "radar-now.txt"))
        val otherSource = WeatherSource.OPEN_METEO.id
        val otherService = DesktopWeatherService(
            lat, lon, otherSource,
            weatherDao = dao,
            injectedHttpClient = client,
            radarNowStore = radarStore,
        )
        // Exactly as DaemonRuntime's side run: no radarNowSampler argument.
        val otherRepo = DesktopWeatherRepository(otherService, dao, lat, lon, otherSource)

        // Open-Meteo's own fetch 404s here; the displayed feed's failure surfaces after the run.
        val outcome = runCatching { otherRepo.refreshObservations() }
        println("side run outcome=${outcome.exceptionOrNull()?.javaClass?.simpleName ?: "ok"} asked=$asked")

        val sample = radarStore.read()
        assertNotNull("the side run must write the radar sample the header reads; asked=$asked", sample)
        assertEquals(RainNow.Level.RAINING, sample!!.level())
        assertTrue("one GetMap per run: $asked", asked.count { it.endsWith("GetMap") } >= 1)
        assertEquals(
            "the frame is kept in radar_frames too",
            1,
            com.weatherwidget.data.local.desktop.DesktopRadarFrameStore(dao)
                .wetFramesInRange(lat, lon, 0L, Long.MAX_VALUE).size,
        )
    }

    /** The NWS GetMap answer: green (2026-11-15 21:12 with KNUQ -RA) over the whole read area. */
    private fun greenPng(): ByteArray {
        val size = com.weatherwidget.shared.radar.RadarArea.GRID
        val img = java.awt.image.BufferedImage(size, size, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until size) for (x in 0 until size) img.setRGB(x, y, (255 shl 24) or (14 shl 16) or (214 shl 8) or 20)
        return java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "png", it) }.toByteArray()
    }
}
