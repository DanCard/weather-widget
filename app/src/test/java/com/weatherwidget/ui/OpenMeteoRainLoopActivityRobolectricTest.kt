package com.weatherwidget.ui

import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.shared.radar.ArgbImage
import com.weatherwidget.shared.radar.RadarImageDecoder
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class OpenMeteoRainLoopActivityRobolectricTest {

    private lateinit var context: Context
    private val baseTimeSec = 1_800_000_000L
    private lateinit var origLocale: Locale

    private val stubDecoder = RadarImageDecoder { bytes ->
        if (bytes.isEmpty() || bytes[0] != 0x50.toByte()) null
        else ArgbImage(2, 2, IntArray(4) { 0xFF51F051.toInt() })
    }
    private val stubPng = byteArrayOf(0x50, 0x4E, 0x47, 0x01)

    @Before
    fun setUp() {
        origLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
        context = ApplicationProvider.getApplicationContext()
        File(context.cacheDir, "rain_grid").deleteRecursively()
        File(context.cacheDir, "hrrr").deleteRecursively()
        OpenMeteoRainLoopActivity.testHrrrDisabled = false
    }

    @After
    fun tearDown() {
        OpenMeteoRainLoopActivity.testRepositoryFactory = null
        OpenMeteoRainLoopActivity.testHrrrRepositoryFactory = null
        OpenMeteoRainLoopActivity.testHrrrDisabled = false
        Locale.setDefault(origLocale)
    }

    private fun viewerIntent(lat: Double = 37.42, lon: Double = -122.09) =
        Intent(context, OpenMeteoRainLoopActivity::class.java).apply {
            putExtra(OpenMeteoRainLoopActivity.EXTRA_LAT, lat)
            putExtra(OpenMeteoRainLoopActivity.EXTRA_LON, lon)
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

    private fun waitLoaded(activity: OpenMeteoRainLoopActivity) {
        val progress = activity.findViewById<View>(R.id.progress_loading)
        val deadline = System.currentTimeMillis() + 5_000L
        do {
            shadowOf(context.mainLooper).idle()
            if (progress.visibility != View.VISIBLE) return
            Thread.sleep(10)
        } while (System.currentTimeMillis() < deadline)
        shadowOf(context.mainLooper).idle()
    }

    private fun legendTexts(activity: OpenMeteoRainLoopActivity): List<String> {
        val legend = activity.findViewById<LinearLayout>(R.id.legend)
        return (0 until legend.childCount).map { (legend.getChildAt(it) as TextView).text.toString().trim() }
    }

    @Test
    fun `outside CONUS opens directly on Open-Meteo with Amount, Chance, Total, Zoom revert, and no HRRR switcher`() {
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

        // Kyiv (outside CONUS): HRRR unavailable, source switcher stays GONE.
        ActivityScenario.launch<OpenMeteoRainLoopActivity>(viewerIntent(50.45, 30.52)).use { scenario ->
            scenario.onActivity { activity ->
                waitLoaded(activity)
                activity.findViewById<Button>(R.id.btn_play_pause).performClick()
                activity.findViewById<Button>(R.id.btn_now).performClick()
                shadowOf(context.mainLooper).idle()

                assertEquals(View.GONE, activity.findViewById<View>(R.id.source_switcher_row).visibility)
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
                waitLoaded(activity)
                assertEquals(context.getString(R.string.rain_map_zoom_in), btnZoom.text.toString())
                assertTrue(activity.findViewById<TextView>(R.id.tv_source).text.toString().contains("429"))

                // Retry Zoom in succeeds: flips button to "Zoom out".
                failNext = false
                btnZoom.performClick()
                waitLoaded(activity)
                assertEquals(context.getString(R.string.rain_map_zoom_out), btnZoom.text.toString())
            }
        }
    }

    @Test
    fun `inside CONUS defaults to HRRR 3 km, toggles Radar-Type, and switches to Open-Meteo`() {
        OpenMeteoRainLoopActivity.testRepositoryFactory = { cacheDir ->
            RainGridRepository(
                HttpClient(MockEngine { respond(mockJson(), HttpStatusCode.OK) }),
                cacheDir,
                RainGridSpec.WIDE,
                nowMs = { baseTimeSec * 1000L },
            )
        }
        OpenMeteoRainLoopActivity.testHrrrRepositoryFactory = { cacheDir ->
            HrrrForecastRepository(
                HttpClient(MockEngine { req ->
                    if (req.url.toString().endsWith(".json")) respond(hrrrMetaJson(), HttpStatusCode.OK)
                    else respond(stubPng, HttpStatusCode.OK)
                }),
                cacheDir,
                stubDecoder,
                nowMs = { baseTimeSec * 1000L },
            )
        }

        ActivityScenario.launch<OpenMeteoRainLoopActivity>(viewerIntent(37.42, -122.09)).use { scenario ->
            scenario.onActivity { activity ->
                waitLoaded(activity)
                activity.findViewById<Button>(R.id.btn_play_pause).performClick()
                activity.findViewById<Button>(R.id.btn_now).performClick()
                shadowOf(context.mainLooper).idle()

                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.source_switcher_row).visibility)
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btn_hrrr_radar).visibility)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.btn_layer_amount).visibility)
                assertTrue(activity.findViewById<TextView>(R.id.tv_source).text.toString().contains("HRRR 3 km"))
                assertEquals(listOf("Light", "Mod", "Heavy", "Severe"), legendTexts(activity))

                // Switch to Type (REFP): legend shows Rain/Snow/Mix/Ice.
                activity.findViewById<Button>(R.id.btn_hrrr_type).performClick()
                waitLoaded(activity)
                assertEquals(listOf("Rain", "Snow", "Mix", "Ice"), legendTexts(activity))

                // Switch to Open-Meteo: Amount/Chance/Total buttons appear and Open-Meteo loads.
                activity.findViewById<Button>(R.id.btn_source_open_meteo).performClick()
                waitLoaded(activity)
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btn_layer_amount).visibility)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.btn_hrrr_radar).visibility)
                assertTrue(activity.findViewById<TextView>(R.id.tv_source).text.toString().contains("Open-Meteo"))
            }
        }
    }

    @Test
    fun `HRRR initial error offers Use Open-Meteo fallback button and switches cleanly`() {
        OpenMeteoRainLoopActivity.testRepositoryFactory = { cacheDir ->
            RainGridRepository(
                HttpClient(MockEngine { respond(mockJson(), HttpStatusCode.OK) }),
                cacheDir,
                RainGridSpec.WIDE,
                nowMs = { baseTimeSec * 1000L },
            )
        }
        OpenMeteoRainLoopActivity.testHrrrRepositoryFactory = { cacheDir ->
            HrrrForecastRepository(
                HttpClient(MockEngine { respond("down", HttpStatusCode.ServiceUnavailable) }),
                cacheDir,
                stubDecoder,
                nowMs = { baseTimeSec * 1000L },
            )
        }

        ActivityScenario.launch<OpenMeteoRainLoopActivity>(viewerIntent(37.42, -122.09)).use { scenario ->
            scenario.onActivity { activity ->
                waitLoaded(activity)
                val fallbackBtn = activity.findViewById<Button>(R.id.btn_fallback_open_meteo)
                assertEquals(View.VISIBLE, fallbackBtn.visibility)
                assertTrue(activity.findViewById<TextView>(R.id.tv_source).text.toString().contains("503"))

                fallbackBtn.performClick()
                waitLoaded(activity)
                assertEquals(View.GONE, fallbackBtn.visibility)
                assertTrue(activity.findViewById<TextView>(R.id.tv_source).text.toString().contains("Open-Meteo"))
            }
        }
    }

    @Test
    fun `initial load error offers tap to retry and recovers`() {
        var fail = true
        OpenMeteoRainLoopActivity.testHrrrDisabled = true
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
                waitLoaded(activity)
                val tvSource = activity.findViewById<TextView>(R.id.tv_source)
                assertTrue("Error text mentions 503 and retry: ${tvSource.text}", tvSource.text.toString().contains("503") && tvSource.text.toString().contains("retry"))

                fail = false
                tvSource.performClick()
                waitLoaded(activity)
                assertTrue("Recovered after tap retry: ${tvSource.text}", tvSource.text.toString().contains("Open-Meteo"))
            }
        }
    }
}
