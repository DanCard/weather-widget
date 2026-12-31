package com.weatherwidget.desktop

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.weatherwidget.shared.actuals.TodayColumnOverlayContent
import com.weatherwidget.shared.daily.DailyColumn
import com.weatherwidget.shared.util.Log
import com.weatherwidget.test.category.LongDuration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate

/**
 * Verifies desktop parity for plans/261230-night-rain-label-avoids-today-overlay.md:
 * Today's large overlay ("+1.3 fcst" / "59°") is drawn before night rain labels and contributes
 * its ink row bands to Today's night-label obstacles, so the overnight rain label between Today
 * and Tomorrow (".49in") routes around "+1.3 fcst" rather than overlapping it or splitting Today's
 * BELOW stack.
 */
@Category(LongDuration::class)
class DesktopNightRainTodayOverlayRenderTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private val rainLines = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val overlayLines = java.util.Collections.synchronizedList(mutableListOf<String>())

    @After
    fun restoreLog() = Log.resetToDefault()

    private data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        fun intersects(o: Box): Boolean =
            left < o.right && o.left < right && top < o.bottom && o.top < bottom
    }

    @Test
    fun `overnight rain labels adjacent to Today avoid Today overlay`() {
        Log.install { _, tag, msg, _ ->
            when (tag) {
                "DailyRainLabelLayout" -> rainLines += msg
                "DailyForecastGraph" -> if (msg.startsWith("todayOverlay ")) overlayLines += msg
            }
        }
        val today = LocalDate.of(2026, 12, 30)
        data class Spec(
            val high: Float,
            val low: Float,
            val icon: String,
            val dayRain: String? = null,
            val peak: String? = null,
            val nightRain: String? = null,
            val nightMeasuredMm: Float? = null,
        )
        val specs = listOf(
            Spec(57.1f, 45.0f, "ic_weather_rain", dayRain = ".012in", nightRain = ".13in"),
            Spec(60.4f, 44.9f, "ic_weather_rain", dayRain = ".093in", peak = "1pm"),
            Spec(56.8f, 46.6f, "ic_weather_rain", dayRain = ".034in", peak = "10am", nightRain = ".059in"),
            Spec(60.6f, 49.0f, "ic_weather_rain", dayRain = ".32in", peak = "4pm", nightRain = ".081in", nightMeasuredMm = 2.06f),
            Spec(56f, 47.0f, "ic_weather_rain", dayRain = "65%", peak = "8am", nightRain = ".49in"),
            Spec(50f, 46.0f, "ic_weather_rain", dayRain = ".47in", peak = "10am", nightRain = "30%"),
            Spec(57f, 49.0f, "ic_weather_partly_cloudy", nightRain = "14%"),
            Spec(57f, 49.0f, "ic_weather_rain", dayRain = ".74in", peak = "8am", nightRain = ".11in"),
            Spec(58.3f, 46.0f, "ic_weather_cloudy", nightRain = "30%"),
            Spec(58.3f, 43.9f, "ic_weather_clear"),
        )
        val days = specs.mapIndexed { i, s ->
            val date = today.minusDays(3).plusDays(i.toLong())
            val isToday = date == today
            val isPast = date.isBefore(today)
            DailyColumn(
                date = date,
                label = if (isToday) "Today" else date.dayOfWeek.name.take(3).lowercase().replaceFirstChar { it.uppercase() },
                forecast = null,
                actual = null,
                snapshot = null,
                solidHigh = s.high,
                solidLow = s.low,
                forecastHigh = s.high,
                forecastLow = s.low,
                barTopHigh = s.high,
                ghostHigh = null,
                snapshotHigh = null,
                snapshotLow = null,
                iconCondition = null,
                iconName = s.icon,
                snapshotIconName = null,
                isToday = isToday,
                isPast = isPast,
                solidIsForecastFallback = false,
                isClimateNormal = false,
                cloudCoverRatio = null,
                dayPrecipProbability = if (s.dayRain != null) 100 else null,
                nightPrecipProbability = if (s.nightRain != null) 100 else null,
                dailyRainLabelText = s.dayRain,
                dailyRainPeakLabelText = s.peak,
                nightRainLabelText = s.nightRain,
                nightRainMeasuredMm = s.nightMeasuredMm,
                daysFromToday = i - 3,
                lowSettled = true,
            )
        }
        val state = DesktopDailyViewState(
            dimensions = DesktopDailyForecastModel.dimensions(520, 290),
            days = days,
            canNavigateLeft = false,
            canNavigateRight = false,
            skipYesterday = false,
            clampedDateOffset = 0,
            clampedExtraHistory = 0,
            canZoomOut = false,
            canZoomIn = false,
            largeTodayOverlayEnabled = true,
            todayOverlay = TodayColumnOverlayContent(
                deltaValueText = "+1.3",
                deltaCaptionText = "fcst",
                dominantTempText = "59°",
                observedAt = 0L,
                dominantContribution = null,
            ),
        )

        composeTestRule.setContent {
            DailyForecastGraph(state, Modifier.size(520.dp, 290.dp), scale = 1.25f, useCelsius = false)
        }
        composeTestRule.waitForIdle()
        val image = composeTestRule.onRoot().captureToImage().toAwtImage()
        val shot = java.io.File("build/test-screens/night_rain_today_overlay.png").apply { parentFile.mkdirs() }
        javax.imageio.ImageIO.write(image, "png", shot)
        println("DesktopNightRainTodayOverlayRenderTest screenshot: ${shot.absolutePath}")

        val overlayRegex = Regex("""key=(\S+) zone=(\S+) .*bounds=([\d.eE+-]+),([\d.eE+-]+),([\d.eE+-]+),([\d.eE+-]+)""")
        val inkRegex = Regex("""ink=\(([\d.eE+-]+),([\d.eE+-]+),([\d.eE+-]+),([\d.eE+-]+)\)""")
        val belowPrefRegex = Regex("""belowPreferredDp=([\d.eE+-]+)""")

        val overlayByKey = overlayLines.mapNotNull { line ->
            overlayRegex.find(line)?.let { m ->
                m.groupValues[1] to (m.groupValues[2] to Box(
                    m.groupValues[3].toFloat(),
                    m.groupValues[4].toFloat(),
                    m.groupValues[5].toFloat(),
                    m.groupValues[6].toFloat(),
                ))
            }
        }.toMap()
        val delta = overlayByKey["delta"]
        val dominant = overlayByKey["dominant_temp_age"]
        assertNotNull("delta overlay must be drawn; logs=$overlayLines", delta)
        assertNotNull("dominant_temp_age overlay must be drawn; logs=$overlayLines", dominant)
        println("DesktopNightRainTodayOverlayRenderTest delta=$delta dominant=$dominant")
        assertEquals("BELOW", delta!!.first)
        assertEquals("BELOW", dominant!!.first)
        assertTrue(
            "Today BELOW stack must stay contiguous, got gap=${dominant.second.top - delta.second.bottom}",
            dominant.second.top - delta.second.bottom <= 5f,
        )

        val tonightLine = rainLines.lastOrNull { it.startsWith("nightRainLabel position") && "date=${today.plusDays(1)}" in it }
        val lastNightLine = rainLines.lastOrNull { it.startsWith("nightRainLabel position") && "date=$today" in it }
        assertNotNull("tonight rain label must be placed; logs=$rainLines", tonightLine)
        assertNotNull("lastNight rain label must be placed; logs=$rainLines", lastNightLine)
        println("DesktopNightRainTodayOverlayRenderTest tonight=$tonightLine")
        println("DesktopNightRainTodayOverlayRenderTest lastNight=$lastNightLine")

        assertTrue("tonight .49in must be clear: $tonightLine", "clear=true" in tonightLine!!)
        assertTrue("lastNight .081in must be clear: $lastNightLine", "clear=true" in lastNightLine!!)
        val tonightMove = requireNotNull(belowPrefRegex.find(tonightLine)).groupValues[1].toFloat()
        assertTrue(
            "tonight .49in should move off preferred row to clear +1.3 fcst (got belowPreferredDp=$tonightMove)",
            kotlin.math.abs(tonightMove) >= 1f,
        )

        fun parseInk(line: String): Box {
            val m = requireNotNull(inkRegex.find(line)) { "Missing ink=(...) in $line" }
            return Box(
                m.groupValues[1].toFloat(),
                m.groupValues[2].toFloat(),
                m.groupValues[3].toFloat(),
                m.groupValues[4].toFloat(),
            )
        }
        val tonightInk = parseInk(tonightLine)
        val lastNightInk = parseInk(lastNightLine)

        // Check actual rendered pixels: white overlay glyphs ("+1.3 fcst", "59°") must not overlap
        // the placed night rain labels' ink boxes (even where the outer ascent line box above
        // smaller "fcst" text is empty air).
        fun whitePixelsInIntersection(ink: Box, overlay: Box): Int {
            val left = kotlin.math.ceil(maxOf(ink.left, overlay.left)).toInt().coerceAtLeast(0)
            val right = kotlin.math.floor(minOf(ink.right, overlay.right)).toInt().coerceAtMost(image.width)
            val top = kotlin.math.ceil(maxOf(ink.top, overlay.top)).toInt().coerceAtLeast(0)
            val bottom = kotlin.math.floor(minOf(ink.bottom, overlay.bottom)).toInt().coerceAtMost(image.height)
            var count = 0
            for (y in top until bottom) for (x in left until right) {
                val argb = image.getRGB(x, y)
                val a = (argb ushr 24) and 0xFF
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                if (a > 128 && r > 200 && g > 200 && b > 200) count++
            }
            return count
        }

        assertEquals(
            "tonight .49in ink $tonightInk must not overlap +1.3 fcst pixels",
            0,
            whitePixelsInIntersection(tonightInk, delta.second),
        )
        assertEquals(
            "tonight .49in ink $tonightInk must not overlap 59° pixels",
            0,
            whitePixelsInIntersection(tonightInk, dominant.second),
        )
        assertEquals(
            "lastNight .081in ink $lastNightInk must not overlap +1.3 fcst pixels",
            0,
            whitePixelsInIntersection(lastNightInk, delta.second),
        )
        assertEquals(
            "lastNight .081in ink $lastNightInk must not overlap 59° pixels",
            0,
            whitePixelsInIntersection(lastNightInk, dominant.second),
        )
    }
}
