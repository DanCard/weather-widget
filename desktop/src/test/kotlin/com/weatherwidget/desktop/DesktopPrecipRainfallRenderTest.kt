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
import com.weatherwidget.data.local.desktop.DesktopRadarFrameStore
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.shared.nowcast.NowcastSlot
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.test.category.LongDuration
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files

/**
 * Integration test: real SQLite `DesktopRadarFrameStore` + `ObservationReading`s + future hourly
 * `precipAmountMm` & `NowcastSlot`s rendered through desktop's rainfall-first [PrecipitationGraph].
 */
@Category(LongDuration::class)
class DesktopPrecipRainfallRenderTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private val tempDbPath = Files.createTempFile("weather-precip-rainfall-test", ".db")
    private val database = DesktopWeatherDatabase(tempDbPath).apply { initialize() }
    private val dao = DesktopWeatherDao(database)
    private val radarStore = DesktopRadarFrameStore(dao)

    @After
    fun teardown() {
        database.getConnection().close()
        Files.deleteIfExists(tempDbPath)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `renders past radar bars, orange KNUQ rail, future forecast bars, and 2-line hover card`() {
        val hourMs = 3_600_000L
        val now = System.currentTimeMillis()
        val topOfHour = now - (now % hourMs)
        val lat = 37.417
        val lon = -122.089

        val framesToSave = listOf(
            -160 to Triple(96, 116, 167),  // trace
            -150 to Triple(14, 206, 20),   // mod green peak
            -140 to Triple(62, 214, 119),  // lt-mod
            -130 to Triple(114, 129, 172), // trace taper
        ).map { (min, c) ->
            val t = now + min * 60_000L
            RadarFrameRow(lat, lon, t - t % 60_000L, c.first, c.second, c.third, 255, stationRain = true, fetchedAt = now)
        }
        runBlocking { radarStore.insertFrames(framesToSave) }
        val loadedFrames = dao.getWetRadarFrames(lat, lon, now - 6 * hourMs, now + 1)

        val obs = listOf(
            ObservationReading(
                stationId = "KNUQ",
                stationName = "Moffett Field",
                timestamp = now - 145 * 60_000L,
                temperature = 52f,
                condition = "Light Rain",
                locationLat = lat,
                locationLon = lon,
                distanceKm = 3.8f,
                stationType = StationType.OFFICIAL,
                api = "NWS",
                rawMetar = "METAR KNUQ 312035Z AUTO 00000KT 4SM -RA HZ SCT026 14/07 A2979 RMK AO2",
            ),
            ObservationReading(
                stationId = "KNUQ",
                stationName = "Moffett Field",
                timestamp = now - 125 * 60_000L,
                temperature = 52f,
                condition = "Light Rain",
                locationLat = lat,
                locationLon = lon,
                distanceKm = 3.8f,
                stationType = StationType.OFFICIAL,
                api = "NWS",
                rawMetar = "METAR KNUQ 312055Z AUTO 24004KT 4SM -RA HZ SCT026 12/08 A2979 RMK AO2",
            ),
            ObservationReading(
                stationId = "KNUQ",
                stationName = "Moffett Field",
                timestamp = now - 105 * 60_000L,
                temperature = 53f,
                condition = "Partly Cloudy",
                locationLat = lat,
                locationLon = lon,
                distanceKm = 3.8f,
                stationType = StationType.OFFICIAL,
                api = "NWS",
                precipAmountMm = 0.254f,
                rawMetar = "KNUQ 312115Z AUTO VRB03KT 10SM FEW047 12/09 A2979 RMK AO2 P0001",
            ),
        )

        val hourly = (-8..10).map { h ->
            HourlyForecast(
                dateTime = topOfHour + h * hourMs,
                temperature = 55f,
                condition = if (h in 1..4) "Rain" else "Cloudy",
                precipProbability = if (h in 1..4) 75 else 20,
                precipAmountMm = if (h in 1..4) 2.2f else 0f,
            )
        }
        val nowcast = listOf(NowcastSlot(now, 0.4f))

        composeTestRule.setContent {
            Box(Modifier.requiredSize(960.dp, 420.dp)) {
                PrecipitationGraph(
                    hourly = hourly,
                    observations = obs,
                    radarFrames = loadedFrames,
                    nowcastSlots = nowcast,
                    modifier = Modifier.requiredSize(960.dp, 420.dp),
                )
            }
        }
        composeTestRule.waitForIdle()
        val img = composeTestRule.onRoot().captureToImage().toAwtImage()

        // Verify radar green peak bars and orange KNUQ rail pixels are rendered.
        var greenCount = 0
        var orangeCount = 0
        var hoverX = 0
        var hoverY = 0
        for (y in 0 until img.height) {
            for (x in 0 until img.width) {
                val p = img.getRGB(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (g > 170 && r < 90 && b < 130) {
                    greenCount++
                    hoverX = x
                    hoverY = y
                }
                if (r > 220 && g in 130..185 && b < 60) {
                    orangeCount++
                }
            }
        }
        println("DesktopPrecipRainfallRenderTest green=$greenCount orange=$orangeCount hover=($hoverX,$hoverY)")
        assertTrue("radar moderate-green bars must be drawn: $greenCount", greenCount > 100)
        assertTrue("orange KNUQ station rail / gauge / callout must be drawn: $orangeCount", orangeCount > 30)

        // Hover in the UPPER zone above the green peak bar -> lightweight rain-probability scrub pill,
        // NOT the large 2-line radar detail card.
        val upperY = img.height * 0.28f
        composeTestRule.onRoot().performMouseInput {
            enter(Offset(hoverX.toFloat(), upperY))
            moveTo(Offset(hoverX.toFloat(), upperY))
        }
        composeTestRule.waitForIdle()
        val upperHovered = composeTestRule.onRoot().captureToImage().toAwtImage()
        var upperDiffPixels = 0
        for (y in 0 until img.height) for (x in 0 until img.width) {
            if (upperHovered.getRGB(x, y) != img.getRGB(x, y)) upperDiffPixels++
        }
        println("DesktopPrecipRainfallRenderTest upper hover=($hoverX,$upperY) diffPixels=$upperDiffPixels")
        assertTrue("hovering upper zone must draw compact rain-probability scrub readout", upperDiffPixels > 80)

        // Hover over the LOWER ~28% zone of the green peak bar -> 2-line radar detail card renders
        // (larger footprint than the compact upper scrub pill).
        composeTestRule.onRoot().performMouseInput {
            moveTo(Offset(hoverX.toFloat(), hoverY.toFloat()))
        }
        composeTestRule.waitForIdle()
        val hovered = composeTestRule.onRoot().captureToImage().toAwtImage()
        var diffPixels = 0
        for (y in 0 until img.height) for (x in 0 until img.width) {
            if (hovered.getRGB(x, y) != img.getRGB(x, y)) diffPixels++
        }
        println("DesktopPrecipRainfallRenderTest lower shower hover=($hoverX,$hoverY) diffPixels=$diffPixels")
        assertTrue("hovering lower zone of shower bar must draw 2-line detail card", diffPixels > 400)
        assertTrue("lower 2-line shower card should be richer than upper scrub pill ($diffPixels vs $upperDiffPixels)", diffPixels > upperDiffPixels)

        // Hover over a future hourly forecast bar (right half, near bottom) -> forecast hover card renders.
        composeTestRule.onRoot().performMouseInput {
            moveTo(Offset(img.width * 0.65f, img.height * 0.78f))
        }
        composeTestRule.waitForIdle()
        val futureHovered = composeTestRule.onRoot().captureToImage().toAwtImage()
        var futureDiffPixels = 0
        for (y in 0 until img.height) for (x in 0 until img.width) {
            if (futureHovered.getRGB(x, y) != img.getRGB(x, y)) futureDiffPixels++
        }
        println("DesktopPrecipRainfallRenderTest future hover diffPixels=$futureDiffPixels")
        assertTrue("hovering future forecast bar must draw 2-line forecast detail card", futureDiffPixels > 300)

        // Hover over the standalone KNUQ gauge dot (now - 105m, outside the shower ending at now - 120m).
        var gaugeDotX = 0
        var gaugeDotY = 0
        val scanMinY = (img.height * 0.70f).toInt()
        val scanMaxY = (img.height * 0.96f).toInt()
        for (y in scanMinY until scanMaxY) {
            for (x in hoverX + 20 until (img.width * 0.55f).toInt()) {
                val p = img.getRGB(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (r > 235 && g in 160..200 && b in 45..85) {
                    gaugeDotX = x
                    gaugeDotY = y
                }
            }
        }
        assertTrue("found standalone KNUQ gauge dot to hover", gaugeDotX > 0)
        composeTestRule.onRoot().performMouseInput {
            moveTo(Offset(gaugeDotX.toFloat(), gaugeDotY.toFloat()))
        }
        composeTestRule.waitForIdle()
        val gaugeHovered = composeTestRule.onRoot().captureToImage().toAwtImage()
        var gaugeDiffPixels = 0
        for (y in 0 until img.height) for (x in 0 until img.width) {
            if (gaugeHovered.getRGB(x, y) != img.getRGB(x, y)) gaugeDiffPixels++
        }
        println("DesktopPrecipRainfallRenderTest gauge hover=($gaugeDotX,$gaugeDotY) diffPixels=$gaugeDiffPixels")
        assertTrue("hovering standalone gauge dot must draw 2-line gauge detail card", gaugeDiffPixels > 300)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `narrow window wraps long shower hover card and keeps edge margins clear`() {
        val hourMs = 3_600_000L
        val now = System.currentTimeMillis()
        val topOfHour = now - (now % hourMs)
        val lat = 37.417
        val lon = -122.089

        val frames = listOf(
            -180 to Triple(96, 116, 167),
            -170 to Triple(94, 173, 207),
            -160 to Triple(14, 206, 20),
            -150 to Triple(62, 214, 119),
            -140 to Triple(255, 226, 0),
            -130 to Triple(67, 94, 159),
            -120 to Triple(114, 129, 172),
        ).map { (min, c) ->
            val t = now + min * 60_000L
            RadarFrameRow(lat, lon, t - t % 60_000L, c.first, c.second, c.third, 255, stationRain = true, fetchedAt = now)
        }
        val hourly = (-6..6).map { h ->
            HourlyForecast(dateTime = topOfHour + h * hourMs, temperature = 55f, condition = "Rain", precipProbability = 60, precipAmountMm = 1.0f)
        }

        composeTestRule.setContent {
            Box(Modifier.requiredSize(340.dp, 320.dp)) {
                PrecipitationGraph(
                    hourly = hourly,
                    observations = emptyList(),
                    radarFrames = frames,
                    modifier = Modifier.requiredSize(340.dp, 320.dp),
                )
            }
        }
        composeTestRule.waitForIdle()
        val baseline = composeTestRule.onRoot().captureToImage().toAwtImage()

        // Find any green radar pixel and hover it.
        var hx = 0
        var hy = 0
        for (y in 0 until baseline.height) for (x in 0 until baseline.width) {
            val p = baseline.getRGB(x, y)
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            if (g > 170 && r < 90 && b < 130) {
                hx = x
                hy = y
            }
        }
        assertTrue("found green bar to hover", hx > 0)

        composeTestRule.onRoot().performMouseInput {
            enter(Offset(hx.toFloat(), hy.toFloat()))
            moveTo(Offset(hx.toFloat(), hy.toFloat()))
        }
        composeTestRule.waitForIdle()
        val hovered = composeTestRule.onRoot().captureToImage().toAwtImage()

        var minDiffX = Int.MAX_VALUE
        var maxDiffX = -1
        var minDiffY = Int.MAX_VALUE
        var maxDiffY = -1
        for (y in 0 until baseline.height) for (x in 0 until baseline.width) {
            if (hovered.getRGB(x, y) != baseline.getRGB(x, y)) {
                if (x < minDiffX) minDiffX = x
                if (x > maxDiffX) maxDiffX = x
                if (y < minDiffY) minDiffY = y
                if (y > maxDiffY) maxDiffY = y
            }
        }
        val boxHeight = maxDiffY - minDiffY
        println("Narrow hover card bounds x=$minDiffX..$maxDiffX (w=${baseline.width}) y=$minDiffY..$maxDiffY (h=$boxHeight)")
        assertTrue("hover card must stay strictly inside left edge margin: minDiffX=$minDiffX", minDiffX >= 3)
        assertTrue("hover card must stay strictly inside right edge margin: maxDiffX=$maxDiffX vs ${baseline.width}", maxDiffX <= baseline.width - 4)
        assertTrue("wrapped multi-line hover card should be taller than a single line (h=$boxHeight)", boxHeight >= 30)
    }
}
