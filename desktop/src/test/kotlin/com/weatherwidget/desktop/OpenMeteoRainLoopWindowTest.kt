package com.weatherwidget.desktop

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.weatherwidget.shared.rainmap.HrrrForecastRepository
import com.weatherwidget.shared.rainmap.RainGridRepository
import com.weatherwidget.shared.rainmap.RainGridSpec
import com.weatherwidget.test.category.LongDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.Locale
import javax.imageio.ImageIO

@Category(LongDuration::class)
class OpenMeteoRainLoopWindowTest {
    @get:Rule val composeTestRule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val baseTimeSec = 1_800_000_000L
    private lateinit var origLocale: Locale

    private val pngBytes: ByteArray = run {
        val img = BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, 0xFF51F051.toInt())
        ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
    }

    @Before
    fun setUp() {
        origLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After
    fun tearDown() {
        Locale.setDefault(origLocale)
    }

    private fun mockJson(pointCount: Int = 225): String =
        (0 until pointCount).joinToString(",", "[", "]") {
            """{"latitude":0,"longitude":0,"hourly":{"time":[$baseTimeSec,${baseTimeSec + 3600},${baseTimeSec + 7200}],""" +
                """"precipitation":[2.54,5.08,7.62],"precipitation_probability":[30,60,90]}}"""
        }

    private fun hrrrMetaJson(): String {
        val iso = Instant.ofEpochSecond(baseTimeSec).toString()
        return """{"model_init_utc":"$iso","forecast_minute":0.0,"model_forecast_utc":"$iso"}"""
    }

    @Test
    fun `pin label joins a bare house number with its street`() {
        assertEquals("860 Avery Drive", shortPlace("860, Avery Drive, Mountain View, Santa Clara County, California, 94043, United States"))
        assertEquals("Kyiv", shortPlace("Kyiv, Ukraine"))
        assertNull(shortPlace(""))
    }

    @Test
    fun `outside CONUS switches Amount, Chance, Total, hides HRRR toggle, and reverts Zoom on failure`() {
        var failNext = false
        val client = HttpClient(MockEngine {
            if (failNext) respond("busy", HttpStatusCode.TooManyRequests)
            else respond(mockJson(), HttpStatusCode.OK)
        })
        val repo = RainGridRepository(client, tmp.newFolder("grid_kyiv"), RainGridSpec.WIDE, nowMs = { baseTimeSec * 1000L + 3_600_000L })
        val cfg = DesktopConfig(lat = 50.45, lon = 30.52, label = "Kyiv, Ukraine")

        composeTestRule.setContent {
            OpenMeteoRainLoopContent(config = cfg, httpClient = client, repoOverride = repo)
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("⏸ Pause").performClick()
        composeTestRule.onNodeWithText("Now").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("HRRR 3km").assertDoesNotExist()
        composeTestRule.onNodeWithText("Here: .2 in/h · 60%").assertIsDisplayed()
        composeTestRule.onNodeWithText("in/h").assertIsDisplayed()

        // Switch to TOTAL view: cumulative at hour 1 = 2.54 + 5.08 = 7.62 mm = .3 in
        composeTestRule.onNodeWithText("Total").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Here: .3 in total · 60%").assertIsDisplayed()
        composeTestRule.onNodeWithText("in").assertIsDisplayed()

        // Zoom in fails: button reverts back to "Zoom in"
        failNext = true
        composeTestRule.onNodeWithText("Zoom in").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Zoom in").assertIsDisplayed()

        // Retry Zoom in succeeds: button flips to "Zoom out"
        failNext = false
        composeTestRule.onNodeWithText("Zoom in").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Zoom out").assertIsDisplayed()
    }

    @Test
    fun `inside CONUS defaults to HRRR 3 km, toggles Radar-Type, and switches to Open-Meteo`() {
        val gridClient = HttpClient(MockEngine { respond(mockJson(), HttpStatusCode.OK) })
        val hrrrClient = HttpClient(MockEngine { req ->
            if (req.url.toString().endsWith(".json")) respond(hrrrMetaJson(), HttpStatusCode.OK)
            else respond(pngBytes, HttpStatusCode.OK)
        })
        val repo = RainGridRepository(gridClient, tmp.newFolder("grid_conus"), RainGridSpec.WIDE, nowMs = { baseTimeSec * 1000L })
        val hrrrRepo = HrrrForecastRepository(hrrrClient, tmp.newFolder("hrrr_conus"), ImageIoRadarDecoder, nowMs = { baseTimeSec * 1000L })
        val cfg = DesktopConfig(lat = 37.42, lon = -122.09, label = "Mountain View, California")

        composeTestRule.setContent {
            OpenMeteoRainLoopContent(config = cfg, httpClient = gridClient, repoOverride = repo, hrrrRepoOverride = hrrrRepo)
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("⏸ Pause").performClick()
        composeTestRule.onNodeWithText("Now").performClick()
        composeTestRule.waitForIdle()

        // CONUS defaults to HRRR 3 km with Radar/Type buttons and intensity legend.
        composeTestRule.onNodeWithText("HRRR 3km").assertIsDisplayed()
        composeTestRule.onNodeWithText("Radar").assertIsDisplayed()
        composeTestRule.onNodeWithText("Type").assertIsDisplayed()
        composeTestRule.onNodeWithText(" Light ").assertIsDisplayed()
        composeTestRule.onNodeWithText("Simulated radar · now").assertIsDisplayed()

        // Switch to Type: shows Rain/Snow/Mix/Ice legend.
        composeTestRule.onNodeWithText("Type").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(" Rain ").assertIsDisplayed()
        composeTestRule.onNodeWithText(" Snow ").assertIsDisplayed()

        // Switch to Open-Meteo: shows Amount/Chance/Total.
        composeTestRule.onNodeWithText("Open-Meteo").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Amount").assertIsDisplayed()
        composeTestRule.onNodeWithText("Total").assertIsDisplayed()
    }
}
