package com.weatherwidget.desktop

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.shared.graph.RadarTicks
import com.weatherwidget.shared.graph.RainPeriodSelection
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.shared.radar.RadarRain
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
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
        assertEquals(1, ticks.size)
        assertEquals(450f, ticks.single().left)
        // No gauge rows on desktop here, so no "Act 0": the label says only what radar saw.
        assertEquals(
            listOf("radar sprinkles"),
            RainPeriodSelection.selectPeriods(hours, RainPeriodSelection.Mode.DAY_NIGHT, 50f).radar.map { it.text },
        )
    }
}
