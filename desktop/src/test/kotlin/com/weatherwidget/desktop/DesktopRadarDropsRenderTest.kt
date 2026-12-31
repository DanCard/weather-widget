package com.weatherwidget.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.unit.dp
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.test.category.LongDuration
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import java.awt.image.BufferedImage

/**
 * The desktop hourly rain graph draws radar as drops at their frames' times, ticks when zoomed out,
 * and shows the shower's detail on hover (plans/261130-hourly-radar-drops-and-detail.md). Replays the
 * shape of 2026-11-30's morning relative to now; saves screenshots for a look.
 */
@Category(LongDuration::class)
class DesktopRadarDropsRenderTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private val hourMs = 3_600_000L
    private val now = System.currentTimeMillis()
    private val topOfHour = now - (now % hourMs)
    private val day = (-30..18).map { HourlyForecast(dateTime = topOfHour + it * hourMs, temperature = 60f, condition = "Cloudy", precipProbability = 30) }

    /** 6:34 blue, 6:54 green, 7:04–7:23 blue, 8:53 green, shifted to end 30 min ago. */
    private val frames = listOf(-139 to Triple(70, 102, 164), -119 to Triple(83, 210, 167), -109 to Triple(94, 173, 207),
        -100 to Triple(83, 106, 164), -90 to Triple(91, 165, 202), -30 to Triple(55, 214, 105)).map { (min, c) ->
        val t = now + min * 60_000L
        RadarFrameRow(37.417, -122.089, t - t % 60_000L, c.first, c.second, c.third, 255, fetchedAt = 0L)
    }

    private fun render(zoom: Float) {
        composeTestRule.setContent {
            Box(Modifier.requiredSize(900.dp, 400.dp)) {
                PrecipitationGraph(hourly = day, radarFrames = frames, modifier = Modifier.requiredSize(900.dp, 400.dp), zoomFactor = zoom)
            }
        }
        composeTestRule.waitForIdle()
    }

    private fun shot(name: String): BufferedImage {
        val img = composeTestRule.onRoot().captureToImage().toAwtImage()
        val file = java.io.File("build/test-screens/$name.png").apply { parentFile.mkdirs() }
        javax.imageio.ImageIO.write(img, "png", file)
        println("DesktopRadarDropsRenderTest screenshot: ${file.absolutePath}")
        return img
    }

    /** Pixels of the radar green ramp (`LIGHT_MOD` 0x46D668 / `MODERATE` 0x14C81E) — the 6:54 and 8:53 rain bars. */
    private fun greenPixels(img: BufferedImage) = (0 until img.height).flatMap { y ->
        (0 until img.width).filter { x ->
            val p = img.getRGB(x, y)
            val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
            g > 160 && r in 10..100 && b in 10..130
        }.map { it to y }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `drops at their times, ticks zoomed out, detail on hover`() {
        render(com.weatherwidget.desktop.DesktopGraphUtils.DEFAULT_ZOOM_FACTOR)
        val wide = shot("radar_drops_default_zoom")
        val green = greenPixels(wide)
        println("DesktopRadarDropsRenderTest green pixels=${green.size} xs=${green.map { it.first }.distinct().sorted()}")
        assertTrue("the rain drops are drawn", green.size >= 10)
        // Two rain frames 89 min apart: two separate clusters of green.
        val xs = green.map { it.first }.distinct().sorted()
        assertTrue("two drops apart: $xs", xs.last() - xs.first() > 40)

        // Hover the later drop: the detail box appears above the strip.
        val (hx, hy) = green.filter { it.first >= xs.last() - 3 }.maxBy { it.second }
        composeTestRule.onRoot().performMouseInput {
            enter(Offset(hx.toFloat(), hy.toFloat() - 30f))
            moveTo(Offset(hx.toFloat(), hy.toFloat() - 2f))
        }
        composeTestRule.waitForIdle()
        val hovered = shot("radar_drops_hover")
        var changedAbove = 0
        for (y in 0 until hy) for (x in maxOf(0, hx - 250) until minOf(wide.width, hx + 250)) {
            if (hovered.getRGB(x, y) != wide.getRGB(x, y)) changedAbove++
        }
        println("DesktopRadarDropsRenderTest hover changed pixels above=$changedAbove")
        assertTrue("hover draws the detail above the strip", changedAbove > 200)

        render(0.9f)
        val zoomedOut = shot("radar_ticks_zoomed_out")
        println("DesktopRadarDropsRenderTest zoomed-out green pixels=${greenPixels(zoomedOut).size}")
        assertTrue("zoomed out the marks are still drawn (as ticks)", greenPixels(zoomedOut).isNotEmpty())
    }
}
