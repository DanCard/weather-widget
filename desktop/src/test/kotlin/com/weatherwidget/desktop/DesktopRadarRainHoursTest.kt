package com.weatherwidget.desktop

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.shared.graph.RadarTicks
import com.weatherwidget.shared.graph.RainPeriodSelection
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.shared.radar.RadarRain
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Desktop's rain graph hours carry radar ([buildRainHours] with `ForecastSnapshot.radarFrames`), so its
 * ticks and label match Android's `RadarRainGraphRoboTest` (plans/261129-radar-observed-rain-history.md).
 */
@Category(ShortDuration::class)
class DesktopRadarRainHoursTest {
    @Test
    fun `snapshot radar frames give the same ticks and label as Android`() {
        val zone = ZoneId.systemDefault()
        val day = LocalDateTime.of(2026, 11, 29, 0, 0)
        fun ms(t: LocalDateTime) = t.atZone(zone).toInstant().toEpochMilli()
        val points = (0 until 24).map { h -> HourlyForecast(dateTime = ms(day.plusHours(h.toLong())), temperature = 60f, condition = "Cloudy", precipProbability = 20) }
        val frames = (0..4).map { m ->
            RadarFrameRow(37.417, -122.089, ms(day.withHour(9).plusMinutes(m * 10L)), 86, 149, 193, 255, stationRain = m == 0, fetchedAt = 0L)
        }

        val hours = buildRainHours(points = points, observations = emptyList(), now = ms(day.withHour(14)), radarFrames = frames)
        assertEquals(RadarRain.Kind.SPRINKLES to 50, hours[9].radar?.let { it.kind to it.wetMinutes })

        val ticks = RadarTicks.build(hours, { it * 50f }, 50f)
        println("DesktopRadarRainHoursTest ticks=$ticks")
        // One mark per frame in its own 10-min slot (plans/261130-hourly-radar-drops-and-detail.md):
        // a 50 px hour gives 8.3 px slots, wide enough for drops.
        assertEquals(5, ticks.size)
        assertEquals(listOf(450f, 458.33f, 466.67f, 475f, 483.33f), ticks.map { Math.round(it.left * 100) / 100f })
        assertTrue(ticks.all { it.shape == RadarTicks.Shape.DROP })
        // 9:00 confirmed by a station: sprinkles blue; the rest an unconfirmed light echo.
        assertEquals(listOf(RadarRain.Kind.SPRINKLES) + List(4) { RadarRain.Kind.LIGHT_ECHO }, ticks.map { it.kind })
        assertEquals(RadarTicks.DROP_SPRINKLES_DP, ticks.first().heightDp)
        // No gauge rows on desktop here, so no "Act 0": the label says what radar saw, and when.
        assertEquals(
            listOf("radar sprinkles 9:00–9:40a"),
            RainPeriodSelection.selectPeriods(hours, RainPeriodSelection.Mode.DAY_NIGHT, 50f).radar.map { it.text },
        )
    }
}
