package com.weatherwidget.desktop

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import java.util.Locale

@Category(LongDuration::class)
class OpenMeteoRainLoopWindowTest {
    @get:Rule val composeTestRule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val baseTimeSec = 1_800_000_000L
    private lateinit var origLocale: Locale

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

    @Test
    fun `pin label joins a bare house number with its street`() {
        assertEquals("860 Avery Drive", shortPlace("860, Avery Drive, Mountain View, Santa Clara County, California, 94043, United States"))
        assertEquals("Kyiv", shortPlace("Kyiv, Ukraine"))
        assertNull(shortPlace(""))
    }

    @Test
    fun `desktop rain map switches Amount, Chance, Total and reverts Zoom button when detail fetch fails`() {
        var failNext = false
        val client = HttpClient(MockEngine {
            if (failNext) respond("busy", HttpStatusCode.TooManyRequests)
            else respond(mockJson(), HttpStatusCode.OK)
        })
        val repo = RainGridRepository(client, tmp.root, RainGridSpec.WIDE, nowMs = { baseTimeSec * 1000L + 3_600_000L })
        val cfg = DesktopConfig(lat = 37.42, lon = -122.09, label = "Mountain View, California")

        composeTestRule.setContent {
            OpenMeteoRainLoopContent(config = cfg, httpClient = client, repoOverride = repo)
        }
        composeTestRule.waitForIdle()
        // Pause and snap to Now so the 35 ms playback ticker doesn't advance pos mid-assertion.
        composeTestRule.onNodeWithText("⏸ Pause").performClick()
        composeTestRule.onNodeWithText("Now").performClick()
        composeTestRule.waitForIdle()

        // Initial AMOUNT view at hour 1: rate = 5.08 mm/h (.2 in/h), chance = 60%
        composeTestRule.onNodeWithText("Here: .2 in/h · 60%").assertIsDisplayed()
        composeTestRule.onNodeWithText("in/h").assertIsDisplayed()

        // Switch to TOTAL view: cumulative at hour 1 = 2.54 + 5.08 = 7.62 mm = .3 in
        composeTestRule.onNodeWithText("Total").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Here: .3 in total · 60%").assertIsDisplayed()
        composeTestRule.onNodeWithText("in").assertIsDisplayed()

        // Zoom in fails: button reverts back to "Zoom in" instead of getting stuck on "Zoom out"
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
}
