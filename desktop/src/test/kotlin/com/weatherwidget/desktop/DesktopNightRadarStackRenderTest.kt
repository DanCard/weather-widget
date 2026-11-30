package com.weatherwidget.desktop

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.weatherwidget.data.model.DailyForecastSnapshot
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.shared.daily.DailyColumnBuilder
import com.weatherwidget.shared.radar.RadarRain
import com.weatherwidget.shared.util.Log
import com.weatherwidget.test.category.LongDuration
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The desktop daily graph drawing the shared radar stacks (user, 2026-11-30;
 * plans/261130-daily-radar-label-above-chance.md): shared DailyColumnBuilder → DailyForecastGraph →
 * shared DailyRainLabelLayout. A night radar word goes under its % when there is room (else logged as skipped); the day's
 * "rain radar" sits over the chance and peak hour. Saves a screenshot for a look at the real rendering.
 */
@Category(LongDuration::class)
class DesktopNightRadarStackRenderTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private val lines = java.util.Collections.synchronizedList(mutableListOf<String>())

    @After
    fun restoreLog() = Log.resetToDefault()

    @Test
    fun `night radar word goes under the night chance or is skipped`() {
        Log.install { _, tag, msg, _ -> if (tag == "DailyRainLabelLayout") lines += msg }
        val zone = ZoneId.systemDefault()
        val today = LocalDate.of(2026, 11, 30)
        val lat = 37.417
        val lon = -122.089
        val radarNight = RadarRain.DayNight(day = null, night = RadarRain.Summary(RadarRain.Kind.RAIN, 30))
        val radarDay = RadarRain.DayNight(day = RadarRain.Summary(RadarRain.Kind.RAIN, 30), night = null)
        val days = (-2..1).map { offset ->
            val date = today.plusDays(offset.toLong())
            val at = { h: Int -> date.atTime(h, 0).atZone(zone).toInstant().toEpochMilli() }
            val actual = if (offset < 0) DailyHistory(
                date = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), source = "NWS",
                locationLat = lat, locationLon = lon, computedHighTemp = 66f + offset, computedLowTemp = 52f,
                condition = "Cloudy", updatedAt = at(23), precipAmountMm = 0f, precipDayMm = 0f, precipNightMm = 0f,
                forecastDayPrecipChance = 60, forecastDayPrecipPeakAt = at(15), forecastNightPrecipChance = 40,
            ) else null
            val snapshot = DailyForecastSnapshot(
                date = date.toString(), highTemp = 64f, lowTemp = 51f, condition = "Rain", fetchedAt = at(0) - 3_600_000L,
                daytimePrecipProbability = 60, nighttimePrecipProbability = 40,
            )
            DailyColumnBuilder.build(
                date = date, label = date.dayOfWeek.name.take(3), today = today, now = today.atTime(10, 0),
                forecast = null, actual = actual, snapshots = listOf(snapshot), hourly = emptyList(), currentTemp = null,
                displaySourceId = "NWS", centerLat = lat, centerLon = lon, use24HourClock = false,
                radar = when (offset) { -2 -> radarNight; -1 -> radarDay; else -> null },
            )
        }
        println("DesktopNightRadarStackRenderTest columns: " + days.joinToString { "${it.date} day=${it.dailyRainLabelText}/${it.dailyRainRadarLabelText} night=${it.nightRainLabelText}/${it.nightRainRadarLabelText}" })
        val state = DesktopDailyViewState(
            dimensions = DesktopDailyForecastModel.dimensions(500, 500), days = days,
            canNavigateLeft = false, canNavigateRight = false, skipYesterday = false, clampedDateOffset = 0,
            clampedExtraHistory = 0, canZoomOut = false, canZoomIn = false, largeTodayOverlayEnabled = false, todayOverlay = null,
        )
        composeTestRule.setContent {
            DailyForecastGraph(state, Modifier.size(500.dp, 500.dp), scale = 1.5f, useCelsius = false)
        }
        composeTestRule.waitForIdle()
        val shot = java.io.File("build/test-screens/night_radar_stack.png").apply { parentFile.mkdirs() }
        javax.imageio.ImageIO.write(composeTestRule.onRoot().captureToImage().toAwtImage(), "png", shot)
        println("DesktopNightRadarStackRenderTest screenshot: ${shot.absolutePath}")
        val night = lines.filter { it.startsWith("nightRainLabel position") && "date=${today.minusDays(2)}" in it }
        val day = lines.filter { it.startsWith("dayRainLabel placement") && "date=${today.minusDays(1)}" in it }
        night.lastOrNull()?.let(::println)
        day.lastOrNull()?.let(::println)
        val skipped = lines.filter { it.startsWith("nightRadarWord skipped") }
        skipped.forEach(::println)
        // The word shows under the % or is logged as skipped for want of room; never neither.
        assertTrue(
            night.joinToString("\n"),
            night.any { "text=\"40%\"" in it && ("radarBelow=\"rain\"@" in it || skipped.any { s -> "date=${today.minusDays(2)}" in s }) },
        )
        assertTrue(day.joinToString("\n"), day.any { "text=\"60%\"" in it && "radar=\"rain radar\"@" in it })
    }
}
