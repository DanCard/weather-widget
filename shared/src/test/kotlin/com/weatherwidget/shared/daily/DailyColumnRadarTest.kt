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

    /**
     * 2026-11-30 desktop: "rain (radar)" replaced the day's chance and its peak hour, "not helpful".
     * Radar now rides above them; the chance stays the main label (plans/261130-daily-radar-label-above-chance.md).
     */
    @Test
    fun `radar sits above the chance and its peak hour on a past day`() {
        val frames = listOf(frame(sunday, 9, 0, stationRain = true), frame(sunday, 10, 0, stationRain = false))
        val with = column(RadarRain.dayNight(frames, sunday, zone))
        println("DailyColumnRadarTest day=${with.dailyRainLabelText} radar=${with.dailyRainLabelIsRadar} radarLine=${with.dailyRainRadarLabelText} peak=${with.dailyRainPeakLabelText}")
        assertEquals("68%", with.dailyRainLabelText)
        assertFalse(with.dailyRainLabelIsRadar)
        assertEquals("sprinkles", with.dailyRainRadarLabelText)
        assertEquals("5pm", with.dailyRainPeakLabelText)

        val without = column(null)
        println("DailyColumnRadarTest without day=${without.dailyRainLabelText} peak=${without.dailyRainPeakLabelText}")
        assertEquals("68%", without.dailyRainLabelText)
        assertNull(without.dailyRainRadarLabelText)
        assertEquals(with.dailyRainPeakLabelText, without.dailyRainPeakLabelText)
    }

    @Test
    fun `radar is the main label, without a peak hour, when there is no chance to show`() {
        val dry = DailyColumnBuilder.build(
            date = sunday, label = "Sun", today = monday, now = monday.atTime(10, 0), forecast = null,
            actual = actual.copy(forecastDayPrecipChance = null, forecastDayPrecipPeakAt = null),
            snapshots = listOf(snapshot.copy(daytimePrecipProbability = 0)), hourly = emptyList(), currentTemp = null,
            displaySourceId = "NWS", centerLat = lat, centerLon = lon, use24HourClock = false,
            radar = RadarRain.DayNight(day = RadarRain.Summary(RadarRain.Kind.RAIN, 30), night = null),
        )
        println("DailyColumnRadarTest dry day=${dry.dailyRainLabelText} radar=${dry.dailyRainLabelIsRadar} radarLine=${dry.dailyRainRadarLabelText} peak=${dry.dailyRainPeakLabelText}")
        assertEquals("rain radar", dry.dailyRainLabelText)
        assertTrue(dry.dailyRainLabelIsRadar)
        assertNull(dry.dailyRainRadarLabelText)
        assertNull(dry.dailyRainPeakLabelText)
    }

    /** 2026-11-30: the night keeps its % with radar's word tiny above it, "rain" for green echoes. */
    @Test
    fun `night radar after 8pm rides above the night chance, unconfirmed as a light echo`() {
        val night = column(RadarRain.dayNight(listOf(frame(sunday, 22, 0, stationRain = false)), sunday, zone))
        println("DailyColumnRadarTest night=${night.nightRainLabelText} radar=${night.nightRainLabelIsRadar} radarLine=${night.nightRainRadarLabelText}")
        assertEquals("40%", night.nightRainLabelText)
        assertFalse(night.nightRainLabelIsRadar)
        assertEquals("light echo", night.nightRainRadarLabelText)
        assertFalse(night.dailyRainLabelIsRadar)

        val rain = column(RadarRain.DayNight(day = null, night = RadarRain.Summary(RadarRain.Kind.RAIN, 20)))
        assertEquals("40%", rain.nightRainLabelText)
        assertEquals("rain", rain.nightRainRadarLabelText)

        // No night chance to show: radar is the night label itself.
        val dry = DailyColumnBuilder.build(
            date = sunday, label = "Sun", today = monday, now = monday.atTime(10, 0), forecast = null,
            actual = actual, snapshots = listOf(snapshot.copy(nighttimePrecipProbability = 0)), hourly = emptyList(),
            currentTemp = null, displaySourceId = "NWS", centerLat = lat, centerLon = lon, use24HourClock = false,
            radar = RadarRain.DayNight(day = null, night = RadarRain.Summary(RadarRain.Kind.RAIN, 20)),
        )
        assertEquals("rain radar", dry.nightRainLabelText)
        assertTrue(dry.nightRainLabelIsRadar)
        assertNull(dry.nightRainRadarLabelText)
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

    /**
     * 2026-11-30 desktop: builder → shared layout runner. The stack reads, bottom up, "68%" at full
     * size, the peak hour, then "rain radar" in the radar colour sized by weighted intensity + count
     * (independent of the 68% chance).
     */
    @Test
    fun `chance, peak hour and rain radar stack bottom up through the shared layout`() {
        val summary = RadarRain.Summary(RadarRain.Kind.RAIN, 30)
        val col = column(RadarRain.DayNight(day = summary, night = null))
        assertEquals(summary.weightedScore(), col.dailyRainRadarScore)
        val host = com.weatherwidget.shared.graph.DailyRainLabelLayout.Host { text, _, fontScale ->
            com.weatherwidget.shared.graph.DailyRainLabelLayout.TextSize(text.length * 10f * fontScale, 14f * fontScale, 11f * fontScale)
        }
        val labels = com.weatherwidget.shared.graph.DailyRainLabelLayout.layoutDay(
            host,
            com.weatherwidget.shared.graph.DailyRainLabelLayout.DayInput(
                date = sunday.toString(), rainText = col.dailyRainLabelText!!, peakText = col.dailyRainPeakLabelText,
                probability = col.dayPrecipProbability, isPast = true, daysFromToday = -1, centerX = 50f,
                highLabelTop = 200f, snapshotBarTop = null, rawHighLabelTop = 200f, ceiling = 0f, pxPerDp = 1f,
                radar = col.dailyRainLabelIsRadar, radarText = col.dailyRainRadarLabelText,
                radarScore = col.dailyRainRadarScore,
            ),
            "test",
        )!!
        val peak = labels.peak!!
        val radar = labels.radar!!
        println("DailyColumnRadarTest stack rain=${labels.rain.text}@${labels.rain.top} peak=${peak.text}@${peak.top} radar=${radar.text}@${radar.top} scale=${radar.fontScale} score=${col.dailyRainRadarScore} rawTop=${labels.rawTop}")
        assertEquals("68%", labels.rain.text)
        assertFalse(labels.rain.radar)
        assertEquals("rain radar", radar.text)
        assertTrue(radar.radar)
        assertTrue(peak.top < labels.rain.top)
        assertTrue(radar.bottom <= peak.top + 3f)
        assertTrue(radar.top < peak.top)
        assertEquals(com.weatherwidget.shared.util.DailyRainLabels.radarFontScale(col.dailyRainRadarScore), radar.fontScale, 1e-4f)
        assertTrue(labels.rawTop <= radar.top)
    }
}
