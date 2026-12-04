package com.weatherwidget.ui

import android.content.Context
import android.content.Intent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.shared.rainmap.RainGridRepository
import com.weatherwidget.shared.rainmap.RainGridSpec
import com.weatherwidget.test.category.LongDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class OpenMeteoRainLoopActivityRobolectricTest {

    private lateinit var context: Context
    private val baseTimeSec = 1_800_000_000L
    private lateinit var origLocale: Locale

    @Before
    fun setUp() {
        origLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
        context = ApplicationProvider.getApplicationContext()
        File(context.cacheDir, "rain_grid").deleteRecursively()
    }

    @After
    fun tearDown() {
        OpenMeteoRainLoopActivity.testRepositoryFactory = null
        Locale.setDefault(origLocale)
    }

    private fun viewerIntent() = Intent(context, OpenMeteoRainLoopActivity::class.java).apply {
        putExtra(OpenMeteoRainLoopActivity.EXTRA_LAT, 37.42)
        putExtra(OpenMeteoRainLoopActivity.EXTRA_LON, -122.09)
    }

    private fun mockJson(pointCount: Int = 225): String =
        (0 until pointCount).joinToString(",", "[", "]") {
            """{"latitude":0,"longitude":0,"hourly":{"time":[$baseTimeSec,${baseTimeSec + 3600},${baseTimeSec + 7200}],""" +
                """"precipitation":[2.54,5.08,7.62],"precipitation_probability":[30,60,90]}}"""
        }

    private fun legendTexts(activity: OpenMeteoRainLoopActivity): List<String> {
        val legend = activity.findViewById<LinearLayout>(R.id.legend)
        return (0 until legend.childCount).map { (legend.getChildAt(it) as TextView).text.toString().trim() }
    }

    @Test
    fun `loads Open-Meteo grid and switches across Amount, Chance, Total, and Zoom with revert on failure`() {
        var failNext = false
        OpenMeteoRainLoopActivity.testRepositoryFactory = { cacheDir ->
            RainGridRepository(
                HttpClient(MockEngine {
                    if (failNext) respond("busy", HttpStatusCode.TooManyRequests)
                    else respond(mockJson(), HttpStatusCode.OK)
                }),
                cacheDir,
                RainGridSpec.WIDE,
                nowMs = { baseTimeSec * 1000L + 3_600_000L },
            )
        }

        ActivityScenario.launch<OpenMeteoRainLoopActivity>(viewerIntent()).use { scenario ->
            scenario.onActivity { activity ->
                shadowOf(context.mainLooper).idle()
                activity.findViewById<Button>(R.id.btn_play_pause).performClick()
                activity.findViewById<Button>(R.id.btn_now).performClick()
                shadowOf(context.mainLooper).idle()

                // Initial AMOUNT view at hour 1: rate = 5.08 mm/h (0.2 in/h), chance = 60%.
                assertTrue(activity.findViewById<TextView>(R.id.tv_source).text.toString().contains("Open-Meteo"))
                val hereAmount = activity.findViewById<TextView>(R.id.tv_here).text.toString()
                assertTrue("Amount readout shows rate and chance: $hereAmount", hereAmount.contains("in/h") && hereAmount.contains("60%"))
                assertEquals("in/h", legendTexts(activity).last())

                // Switch to CHANCE: legend shows %, no trailing unit.
                activity.findViewById<Button>(R.id.btn_layer_chance).performClick()
                shadowOf(context.mainLooper).idle()
                assertTrue("Chance legend ends in %", legendTexts(activity).last().endsWith("%"))

                // Switch to TOTAL: cumulative at hour 1 = 2.54 + 5.08 = 7.62 mm (0.3 in), legend unit = in.
                activity.findViewById<Button>(R.id.btn_layer_total).performClick()
                shadowOf(context.mainLooper).idle()
                val hereTotal = activity.findViewById<TextView>(R.id.tv_here).text.toString()
                assertTrue("Total readout shows total in: $hereTotal", hereTotal.contains(".3 in") && hereTotal.contains("total") && hereTotal.contains("60%"))
                assertEquals("in", legendTexts(activity).last())

                // Zoom in fails: keeps map visible and reverts Zoom button back to "Zoom in".
                failNext = true
                val btnZoom = activity.findViewById<Button>(R.id.btn_zoom)
                assertEquals(context.getString(R.string.rain_map_zoom_in), btnZoom.text.toString())
                btnZoom.performClick()
                shadowOf(context.mainLooper).idle()
                assertEquals(context.getString(R.string.rain_map_zoom_in), btnZoom.text.toString())
                assertTrue(activity.findViewById<TextView>(R.id.tv_source).text.toString().contains("429"))

                // Retry Zoom in succeeds: flips button to "Zoom out".
                failNext = false
                btnZoom.performClick()
                shadowOf(context.mainLooper).idle()
                assertEquals(context.getString(R.string.rain_map_zoom_out), btnZoom.text.toString())
            }
        }
    }

    @Test
    fun `initial load error offers tap to retry and recovers`() {
        var fail = true
        OpenMeteoRainLoopActivity.testRepositoryFactory = { cacheDir ->
            RainGridRepository(
                HttpClient(MockEngine {
                    if (fail) respond("down", HttpStatusCode.ServiceUnavailable)
                    else respond(mockJson(), HttpStatusCode.OK)
                }),
                cacheDir,
                RainGridSpec.WIDE,
                nowMs = { baseTimeSec * 1000L },
            )
        }

        ActivityScenario.launch<OpenMeteoRainLoopActivity>(viewerIntent()).use { scenario ->
            scenario.onActivity { activity ->
                shadowOf(context.mainLooper).idle()
                val tvSource = activity.findViewById<TextView>(R.id.tv_source)
                assertTrue("Error text mentions 503 and retry: ${tvSource.text}", tvSource.text.toString().contains("503") && tvSource.text.toString().contains("retry"))

                fail = false
                tvSource.performClick()
                shadowOf(context.mainLooper).idle()
                assertTrue("Recovered after tap retry: ${tvSource.text}", tvSource.text.toString().contains("Open-Meteo"))
            }
        }
    }
}
