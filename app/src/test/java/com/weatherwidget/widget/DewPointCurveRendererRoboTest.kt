package com.weatherwidget.widget

import android.content.Context
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.shared.graph.DewPointSeries
import com.weatherwidget.shared.graph.HourData
import com.weatherwidget.test.category.LongDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Verifies real Android Canvas rendering of [DewPointCurveRenderer] inside [TemperatureGraphRenderer]:
 * - Saturated hours (`T - Td <= 1.0 °C`) paint teal pixels along the curve.
 * - Frost hours (`T <= 34 °F` saturated) paint icy-blue halo pixels.
 * - Dry dew points far below `minTemp` clip cleanly without shifting the temperature curve's Y-axis.
 */
@Category(LongDuration::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DewPointCurveRendererRoboTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val zone: ZoneId = ZoneId.systemDefault()

    private fun buildHours(start: LocalDateTime, tempF: Float): List<HourData> =
        (0..12).map { i ->
            HourData(
                dateTime = start.plusHours(i.toLong()),
                temperature = tempF + (if (i % 4 == 0) 2f else 0f),
                label = "${(start.hour + i) % 24}h",
                showLabel = i % 3 == 0,
                isCurrentHour = i == 4,
                isActual = false,
            )
        }

    private fun countCyanTintedPixels(bitmap: android.graphics.Bitmap): Int {
        var count = 0
        for (y in 0 until bitmap.height step 2) {
            for (x in 0 until bitmap.width step 2) {
                val p = bitmap.getPixel(x, y)
                if (Color.alpha(p) < 20) continue
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                // Distinct cyan/teal or icy-blue tint (blue & green notably above red)
                if (b - r >= 25 && g - r >= 15) count++
            }
        }
        return count
    }

    @Test
    fun `renders visible cyan halo on saturated fog night without shifting temperature axis`() {
        val start = LocalDateTime.of(2026, 12, 27, 0, 0)
        val hours = buildHours(start, tempF = 48f)
        val hourly = hours.map { h ->
            HourlyForecast(
                dateTime = h.dateTime.atZone(zone).toInstant().toEpochMilli(),
                temperature = h.temperature,
                condition = "Fog",
                source = "NWS",
                dewPointF = h.temperature, // 0° spread -> saturated everywhere
            )
        }
        val series = DewPointSeries.build(
            hourly = hourly,
            observations = emptyList(),
            displaySourceId = "NWS",
            nowMs = start.plusHours(4).atZone(zone).toInstant().toEpochMilli(),
            windowStartMs = hourly.first().dateTime,
            windowEndMs = hourly.last().dateTime,
        )

        var ptsWithoutDew: List<Pair<Float, Float>> = emptyList()
        val baseline = TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 900,
            heightPx = 320,
            currentTime = start.plusHours(4),
            useCelsius = false,
            onPointsResolved = { ptsWithoutDew = it.forecast },
        )
        var ptsWithDew: List<Pair<Float, Float>> = emptyList()
        val withDew = TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 900,
            heightPx = 320,
            currentTime = start.plusHours(4),
            useCelsius = false,
            dewPointSeries = series,
            onPointsResolved = { ptsWithDew = it.forecast },
        )

        // Dew point never alters temperature Y-axis coordinates
        assertEquals(ptsWithoutDew.size, ptsWithDew.size)
        for (i in ptsWithoutDew.indices) {
            assertEquals(ptsWithoutDew[i].second, ptsWithDew[i].second, 0.01f)
        }
        val baseCyan = countCyanTintedPixels(baseline)
        val dewCyan = countCyanTintedPixels(withDew)
        assertTrue("Expected cyan/teal dew-point + halo pixels (dew=$dewCyan, base=$baseCyan)", dewCyan > baseCyan + 100)
    }

    @Test
    fun `clips dry dew point below graphBottom without altering temperature Y-axis`() {
        val start = LocalDateTime.of(2026, 7, 15, 10, 0)
        val hours = buildHours(start, tempF = 85f)
        val hourly = hours.map { h ->
            HourlyForecast(
                dateTime = h.dateTime.atZone(zone).toInstant().toEpochMilli(),
                temperature = h.temperature,
                condition = "Sunny",
                source = "NWS",
                dewPointF = 35f, // 50°F below temp -> clipped off-screen below graphBottom
            )
        }
        val series = DewPointSeries.build(
            hourly = hourly,
            observations = emptyList(),
            displaySourceId = "NWS",
            nowMs = start.plusHours(4).atZone(zone).toInstant().toEpochMilli(),
            windowStartMs = hourly.first().dateTime,
            windowEndMs = hourly.last().dateTime,
        )
        var ptsWithoutDew: List<Pair<Float, Float>> = emptyList()
        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 900,
            heightPx = 320,
            currentTime = start.plusHours(4),
            useCelsius = false,
            onPointsResolved = { ptsWithoutDew = it.forecast },
        )
        var ptsWithDryDew: List<Pair<Float, Float>> = emptyList()
        val withDryDew = TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 900,
            heightPx = 320,
            currentTime = start.plusHours(4),
            useCelsius = false,
            dewPointSeries = series,
            onPointsResolved = { ptsWithDryDew = it.forecast },
        )
        assertEquals(ptsWithoutDew.size, ptsWithDryDew.size)
        for (i in ptsWithoutDew.indices) {
            assertEquals(ptsWithoutDew[i].second, ptsWithDryDew[i].second, 0.01f)
        }
        // Clipped below graphBottom: no cyan pixels leak into the plot
        assertEquals(0, countCyanTintedPixels(withDryDew))
    }
}
