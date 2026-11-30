package com.weatherwidget.shared.daily

import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.DailyForecastSnapshot
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.shared.radar.RadarRain
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The shared daily column (Android widget and desktop) with radar: a past day no gauge measured rain
 * on reads what radar saw, flagged so both platforms draw it in the radar colour, with no forecast
 * peak hour above it (plans/261129-radar-observed-rain-history.md). 2026-11-29: NWS showed "68%".
 */
@Category(ShortDuration::class)
class DailyColumnRadarTest {
    private val zone = ZoneId.systemDefault()
    private val sunday = LocalDate.of(2026, 11, 29)
    private val monday = sunday.plusDays(1)
    private val lat = 37.417
    private val lon = -122.089

    private fun at(date: LocalDate, h: Int) = date.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

    /** KNUQ measured 0 all day. */
    private val actual = DailyHistory(
        date = sunday.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), source = "NWS",
        locationLat = lat, locationLon = lon, computedHighTemp = 69.5f, computedLowTemp = 52.2f,
        condition = "Cloudy", updatedAt = at(sunday, 23), precipAmountMm = 0f, precipDayMm = 0f, precipNightMm = 0f,
        forecastDayPrecipChance = 68, forecastDayPrecipPeakAt = at(sunday, 17),
    )

    private val snapshot = DailyForecastSnapshot(
        date = sunday.toString(), highTemp = 68f, lowTemp = 52f, condition = "Rain", fetchedAt = at(sunday, 0) - 3_600_000L,
        daytimePrecipProbability = 68, nighttimePrecipProbability = 40,
    )

    private fun frame(date: LocalDate, h: Int, m: Int, stationRain: Boolean) =
        RadarFrameRow(lat, lon, at(date, h) + m * 60_000L, 86, 149, 193, 255, stationRain, fetchedAt = 0L)

    private fun column(radar: RadarRain.DayNight?) = DailyColumnBuilder.build(
        date = sunday, label = "Sun", today = monday, now = monday.atTime(10, 0), forecast = null,
        actual = actual, snapshots = listOf(snapshot), hourly = emptyList(), currentTemp = null,
        displaySourceId = "NWS", centerLat = lat, centerLon = lon, use24HourClock = false, radar = radar,
    )

    @Test
    fun `radar replaces the forecast chance on a past day, flagged, with no peak hour`() {
        val frames = listOf(frame(sunday, 9, 0, stationRain = true), frame(sunday, 10, 0, stationRain = false))
        val with = column(RadarRain.dayNight(frames, sunday, zone))
        println("DailyColumnRadarTest day=${with.dailyRainLabelText} radar=${with.dailyRainLabelIsRadar} peak=${with.dailyRainPeakLabelText}")
        assertEquals("sprinkles", with.dailyRainLabelText)
        assertTrue(with.dailyRainLabelIsRadar)
        assertNull(with.dailyRainPeakLabelText)

        val without = column(null)
        println("DailyColumnRadarTest without day=${without.dailyRainLabelText} peak=${without.dailyRainPeakLabelText}")
        assertEquals("68%", without.dailyRainLabelText)
        assertFalse(without.dailyRainLabelIsRadar)
    }

    @Test
    fun `night radar after 8pm labels the night, unconfirmed as a light echo`() {
        val night = column(RadarRain.dayNight(listOf(frame(sunday, 22, 0, stationRain = false)), sunday, zone))
        assertEquals("light echo", night.nightRainLabelText)
        assertTrue(night.nightRainLabelIsRadar)
        assertFalse(night.dailyRainLabelIsRadar)
    }

    /**
     * 2026-11-29 desktop: radar rain 7:16–7:46pm in the day window, KNUQ's 7:55pm `RA … P0011` filed
     * in the night (precipDayMm 0, precipNightMm 2.8). One shower: the day keeps its chance, never
     * "rain (radar)" beside a measured night.
     */
    @Test
    fun `day radar near 8pm yields to rain the gauge filed in the night`() {
        val wet = listOf(19 to 16, 19 to 26, 19 to 36, 19 to 46).map { (h, m) ->
            RadarFrameRow(lat, lon, at(sunday, h) + m * 60_000L, 34, 214, 63, 255, true, fetchedAt = 0L)
        }
        val measuredNight = actual.copy(precipNightMm = 2.8f, precipAmountMm = 2.8f)
        val c = DailyColumnBuilder.build(
            date = sunday, label = "Sun", today = monday, now = monday.atTime(10, 0), forecast = null,
            actual = measuredNight, snapshots = listOf(snapshot), hourly = emptyList(), currentTemp = null,
            displaySourceId = "NWS", centerLat = lat, centerLon = lon, use24HourClock = false,
            radar = RadarRain.dayNight(wet, sunday, zone),
        )
        println("DailyColumnRadarTest split day=${c.dailyRainLabelText} radar=${c.dailyRainLabelIsRadar} night=${c.nightRainLabelText}")
        assertEquals("68%", c.dailyRainLabelText)
        assertFalse(c.dailyRainLabelIsRadar)
        // Earlier radar the same day (no gauge neighbour) would still show.
        val morning = RadarRain.dayNight(listOf(RadarFrameRow(lat, lon, at(sunday, 9), 34, 214, 63, 255, fetchedAt = 0L)), sunday, zone)
        assertEquals(RadarRain.Kind.RAIN, morning.yieldingToGauges(0f, 2.8f).day?.kind)
    }
}
