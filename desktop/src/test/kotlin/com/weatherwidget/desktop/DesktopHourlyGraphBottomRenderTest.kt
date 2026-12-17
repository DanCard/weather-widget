package com.weatherwidget.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.graph.HourlyGraphDefaults
import com.weatherwidget.test.category.LongDuration
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import java.awt.image.BufferedImage
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Pixel-level regression tests verifying that desktop hourly graphs (Temperature fill + cloud-cover
 * overlay, and Cloud Cover graph baseline) extend all the way down to `HourlyFooter.graphBottom`
 * right above the stacked footer icons, instead of cutting off early at the legacy hardcoded
 * `size.height - 44f * scale` or oversized `8f * scale` gap.
 */
@Category(LongDuration::class)
class DesktopHourlyGraphBottomRenderTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val bgColor = Color(0xFF2A2A2E)

    private fun rgbLiftOverBackground(img: BufferedImage, x: Int, y: Int): Int {
        val rgb = img.getRGB(x, y)
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        return (r - 42) + (g - 42) + (b - 46)
    }

    /** Highest y (closest to canvas bottom) where the shaded plot area is still drawn at [x]. */
    private fun shadedBottomY(img: BufferedImage, x: Int, searchTopY: Int, searchBottomY: Int, minLift: Int = 10): Int {
        var lastShaded = -1
        for (y in searchTopY..searchBottomY) {
            if (rgbLiftOverBackground(img, x, y) >= minLift) {
                lastShaded = y
            }
        }
        return lastShaded
    }

    /** Topmost y of the yellow sunny footer icons across the bottom 160 px of the canvas. */
    private fun footerIconTopY(img: BufferedImage): Int {
        val startY = (img.height - 160).coerceAtLeast(0)
        for (y in startY until img.height) {
            for (x in 0 until img.width) {
                val rgb = img.getRGB(x, y)
                val r = (rgb shr 16) and 0xFF
                val g = (rgb shr 8) and 0xFF
                val b = rgb and 0xFF
                if (r > 200 && g > 170 && b < 80) return y
            }
        }
        return -1
    }

    /** Topmost y of any footer icon/label pixel strictly below [afterY] around [centerX]. */
    private fun footerContentTopY(img: BufferedImage, centerX: Int, afterY: Int): Int {
        val startY = (afterY + 1).coerceIn(0, img.height - 1)
        val xStart = (centerX - 30).coerceAtLeast(0)
        val xEnd = (centerX + 30).coerceAtMost(img.width - 1)
        for (y in startY until img.height) {
            for (x in xStart..xEnd) {
                if (rgbLiftOverBackground(img, x, y) >= 35) return y
            }
        }
        return -1
    }

    private fun middayWindowNowMs(): Long {
        val zone = ZoneId.systemDefault()
        return LocalDateTime.of(2026, 12, 17, 12, 0).atZone(zone).toInstant().toEpochMilli()
    }

    @Test
    fun `tall temperature graph cloud overlay extends down to stacked footer`() {
        val nowMs = middayWindowNowMs()
        val hourMs = 3_600_000L
        val hourly = (-4..6).map { offset ->
            HourlyForecast(
                dateTime = nowMs + offset * hourMs,
                temperature = 56f + offset * 0.8f,
                condition = "Clear",
                cloudCover = 100,
                source = "NWS",
            )
        }
        val obs = listOf(
            ObservationReading(
                stationId = "KNUQ",
                stationName = "Moffett Field",
                timestamp = nowMs - 30 * 60_000L,
                temperature = 53.5f,
                condition = "Clear",
                locationLat = 37.42,
                locationLon = -122.09,
                distanceKm = 2.0f,
                api = "NWS",
            ),
            ObservationReading(
                stationId = "KNUQ",
                stationName = "Moffett Field",
                timestamp = nowMs - 2 * hourMs,
                temperature = 52.0f,
                condition = "Clear",
                locationLat = 37.42,
                locationLon = -122.09,
                distanceKm = 2.0f,
                api = "NWS",
            ),
        )
        val canvasWidth = 900
        val canvasHeight = 720
        val scale = 2.25f

        composeTestRule.setContent {
            Box(Modifier.requiredSize(canvasWidth.dp, canvasHeight.dp).background(bgColor)) {
                TemperatureGraph(
                    hourly = hourly,
                    currentTemp = 53.5f,
                    currentObservedAt = nowMs - 30 * 60_000L,
                    appliedDelta = -3.0f,
                    currentObservedTemp = 53.5f,
                    forecastTempAtObservation = 56.5f,
                    observations = obs,
                    displaySourceId = "NWS",
                    latitude = 37.42,
                    longitude = -122.09,
                    modifier = Modifier.requiredSize(canvasWidth.dp, canvasHeight.dp),
                    zoomFactor = 0f,
                    scale = scale,
                    useCelsius = false,
                    nowMs = nowMs,
                    liveHoverClock = false,
                )
            }
        }
        composeTestRule.waitForIdle()

        val img = composeTestRule.onRoot().captureToImage().toAwtImage()
        val iconTopY = footerIconTopY(img)
        assertTrue("Expected stacked sunny footer icons near canvas bottom, got iconTopY=$iconTopY", iconTopY in (img.height - 100) until img.height)

        // Probe well clear of footer icons (which sit at 0%, 25%, 50%, 75%, 100%):
        // x=120 is left of fetch dot (cloud overlay only); x=750 is right of fetch dot (cloud overlay + curve fill).
        val searchTop = img.height / 2
        val searchBottom = iconTopY - 1
        val cloudBottomY = shadedBottomY(img, x = 120, searchTopY = searchTop, searchBottomY = searchBottom)
        val fillBottomY = shadedBottomY(img, x = 750, searchTopY = searchTop, searchBottomY = searchBottom)

        val legacyCutoffY = (img.height - 44f * scale).toInt()
        val maxExpectedGapPx = (HourlyGraphDefaults.FOOTER_STACKED_TOP_GAP_DP * scale + 6f).toInt()

        assertTrue(
            "Cloud overlay bottom ($cloudBottomY) must extend past legacy 44*scale cutoff ($legacyCutoffY) " +
                "to within ${maxExpectedGapPx}px of footer icon top ($iconTopY)",
            cloudBottomY > legacyCutoffY && (iconTopY - cloudBottomY) <= maxExpectedGapPx,
        )
        assertTrue(
            "Temperature fill bottom ($fillBottomY) must extend past legacy 44*scale cutoff ($legacyCutoffY) " +
                "to within ${maxExpectedGapPx}px of footer icon top ($iconTopY)",
            fillBottomY > legacyCutoffY && (iconTopY - fillBottomY) <= maxExpectedGapPx,
        )
    }

    @Test
    fun `tall temperature graph curve fill alone extends past legacy cutoff`() {
        val nowMs = middayWindowNowMs()
        val hourMs = 3_600_000L
        // cloudCover = 0 so only drawFill() tints the pixels right of the fetch dot.
        val hourly = (-4..6).map { offset ->
            HourlyForecast(
                dateTime = nowMs + offset * hourMs,
                temperature = 56f + offset * 0.8f,
                condition = "Clear",
                cloudCover = 0,
                source = "NWS",
            )
        }
        val obs = listOf(
            ObservationReading(
                stationId = "KNUQ",
                stationName = "Moffett Field",
                timestamp = nowMs - 30 * 60_000L,
                temperature = 53.5f,
                condition = "Clear",
                locationLat = 37.42,
                locationLon = -122.09,
                distanceKm = 2.0f,
                api = "NWS",
            ),
        )
        val canvasWidth = 900
        val canvasHeight = 720
        val scale = 2.25f

        composeTestRule.setContent {
            Box(Modifier.requiredSize(canvasWidth.dp, canvasHeight.dp).background(bgColor)) {
                TemperatureGraph(
                    hourly = hourly,
                    currentTemp = 53.5f,
                    currentObservedAt = nowMs - 30 * 60_000L,
                    appliedDelta = -3.0f,
                    currentObservedTemp = 53.5f,
                    forecastTempAtObservation = 56.5f,
                    observations = obs,
                    displaySourceId = "NWS",
                    latitude = 37.42,
                    longitude = -122.09,
                    modifier = Modifier.requiredSize(canvasWidth.dp, canvasHeight.dp),
                    zoomFactor = 0f,
                    scale = scale,
                    useCelsius = false,
                    nowMs = nowMs,
                    liveHoverClock = false,
                )
            }
        }
        composeTestRule.waitForIdle()

        val img = composeTestRule.onRoot().captureToImage().toAwtImage()
        val iconTopY = footerIconTopY(img)
        // drawFill fades to alpha=0 at graphBottom, so near the bottom edge the RGB lift is small (~3..9);
        // with legacy h - 44*scale = 621, pixels below 621 had zero lift.
        val legacyCutoffY = (img.height - 44f * scale).toInt()
        val fillBottomY = shadedBottomY(img, x = 750, searchTopY = img.height / 2, searchBottomY = iconTopY - 1, minLift = 3)
        assertTrue(
            "Temperature curve fill alone ($fillBottomY) must extend well past legacy 44*scale cutoff ($legacyCutoffY) toward iconTopY=$iconTopY",
            fillBottomY > legacyCutoffY + 25,
        )
    }

    @Test
    fun `tall cloud cover graph baseline extends down to stacked footer`() {
        val nowMs = System.currentTimeMillis()
        val hourMs = 3_600_000L
        val zone = ZoneId.systemDefault()
        val topOfHour = Instant.ofEpochMilli(nowMs).atZone(zone).withMinute(0).withSecond(0).withNano(0).toInstant().toEpochMilli()
        // 0% cloud cover places the dashed forecast curve directly along yAt(0f) == graphBottom.
        val hourly = (-6..12).map { offset ->
            HourlyForecast(
                dateTime = topOfHour + offset * hourMs,
                temperature = 62f,
                condition = "Clear",
                cloudCover = 0,
                source = "NWS",
            )
        }
        val canvasWidth = 900
        val canvasHeight = 720
        val scale = 2.25f

        composeTestRule.setContent {
            Box(Modifier.requiredSize(canvasWidth.dp, canvasHeight.dp).background(bgColor)) {
                CloudCoverGraph(
                    hourly = hourly,
                    displaySourceId = "NWS",
                    latitude = 37.42,
                    longitude = -122.09,
                    modifier = Modifier.requiredSize(canvasWidth.dp, canvasHeight.dp),
                    zoomFactor = 0f,
                    scale = scale,
                )
            }
        }
        composeTestRule.waitForIdle()

        val img = composeTestRule.onRoot().captureToImage().toAwtImage()
        // Scan a dashed-curve band between the 1st and 2nd ticks (x=100..220) to find the 0% curve baseline y.
        var baselineBottomY = -1
        for (x in 100..220) {
            val y = shadedBottomY(img, x = x, searchTopY = img.height - 150, searchBottomY = img.height - 45, minLift = 40)
            if (y > baselineBottomY) baselineBottomY = y
        }
        val footerTopY = footerContentTopY(img, centerX = canvasWidth / 2, afterY = baselineBottomY)
        val legacyGapPx = (8f * scale).toInt()
        val maxExpectedGapPx = (HourlyGraphDefaults.FOOTER_STACKED_TOP_GAP_DP * scale + 6f).toInt()

        assertTrue(
            "Expected CloudCoverGraph 0% baseline ($baselineBottomY) and stacked footer ($footerTopY) to be found",
            baselineBottomY > 0 && footerTopY > baselineBottomY,
        )
        assertTrue(
            "CloudCoverGraph 0% baseline ($baselineBottomY) should sit within ${maxExpectedGapPx}px of stacked footer ($footerTopY), " +
                "tighter than legacy 8*scale gap (${legacyGapPx}px)",
            (footerTopY - baselineBottomY) <= maxExpectedGapPx && (footerTopY - baselineBottomY) < legacyGapPx,
        )
    }
}
