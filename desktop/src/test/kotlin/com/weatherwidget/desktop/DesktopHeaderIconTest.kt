package com.weatherwidget.desktop

import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.ForecastSnapshot
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.data.model.ResolvedView
import com.weatherwidget.shared.util.WeatherConditionResolver.IC_CLOUDY
import com.weatherwidget.shared.util.WeatherConditionResolver.IC_RAIN
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The desktop header draws the displayed source's hour, not the nearest station's text: KNUQ's AUTO
 * "CLR" under a 99 % overcast drew a sun (2026-10-21).
 */
@Category(ShortDuration::class)
class DesktopHeaderIconTest {
    private val now = LocalDateTime.of(2026, 10, 21, 10, 3)
    private val lat = 37.42
    private val lon = -122.08

    private fun hour(h: Int, condition: String, cloud: Int) = HourlyForecast(
        dateTime = now.withHour(h).withMinute(0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
        temperature = 62f,
        condition = condition,
        cloudCover = cloud,
        source = "GOOGLE_WEATHER",
        fetchedAt = 1L,
        locationLat = lat,
        locationLon = lon,
    )

    private fun content(snapshot: ForecastSnapshot, viewMode: ViewMode = ViewMode.DAILY, centerTime: LocalDateTime = now) =
        desktopHeaderContent(
            forecast = snapshot,
            displaySourceId = "GOOGLE_WEATHER",
            viewMode = viewMode,
            currentTemp = 62.7f,
            deltaFromYesterday = 2.9f,
            now = now,
            centerTime = centerTime,
            lat = lat,
            lon = lon,
            useCelsius = false,
            widthDp = 900,
            rainNow = null,
        )

    @Test
    fun precipAndCloudViewsHaveNoDelta() {
        val s = snapshot(listOf(hour(10, "Cloudy", 99)))
        assertEquals("+2.9", content(s).deltaText)
        assertEquals("+2.9", content(s, ViewMode.TEMPERATURE).deltaText)
        assertNull(content(s, ViewMode.PRECIPITATION).deltaText)
        assertNull(content(s, ViewMode.CLOUD_COVER).deltaText)
    }

    @Test
    fun hourlyViewPannedToAnotherDayNamesItInDateTextNotSourceLabel() {
        val s = snapshot(listOf(hour(10, "Cloudy", 99)))
        val onToday = content(s, ViewMode.TEMPERATURE)
        val panned = content(s, ViewMode.TEMPERATURE, centerTime = now.plusDays(1))
        assertEquals("Google", onToday.sourceLabel)
        assertEquals("Google", panned.sourceLabel)
        assertEquals(com.weatherwidget.shared.util.HeaderFormatter.formatHeaderDate(now.toLocalDate()), onToday.dateText)
        assertEquals(com.weatherwidget.shared.util.HeaderFormatter.formatHeaderDate(now.plusDays(1).toLocalDate()), panned.dateText)
    }

    private fun snapshot(hourly: List<HourlyForecast>, dailyCondition: String = "Sunny") = ForecastSnapshot(
        sourceId = "NWS",
        raw = RawFetch(
            hourly = hourly,
            daily = listOf(DailyForecast(date = now.toLocalDate().toString(), highTemp = 67f, lowTemp = 58f, condition = dailyCondition)),
        ),
        resolved = ResolvedView(currentTemp = 62f, currentCondition = "Clear"),
    )

    @Test
    fun overcastHourBeatsStationClear() {
        val content = content(snapshot(listOf(hour(10, "Cloudy", 99), hour(11, "Cloudy", 99))))
        assertEquals(IC_CLOUDY, content.iconName)
    }

    @Test
    fun noHourlyFallsBackToTodaysDailyCondition() {
        assertEquals(IC_RAIN, content(snapshot(emptyList(), dailyCondition = "Rain")).iconName)
    }

    @Test
    fun upcomingDenseFogShowsFog8aAndStopsAt8amOnDesktopHeader() {
        val zone = ZoneId.systemDefault()
        val morning = LocalDateTime.of(2026, 12, 16, 6, 16)
        fun nwsHour(h: Int, visMi: Float, cond: String) = HourlyForecast(
            dateTime = morning.withHour(h).withMinute(0).atZone(zone).toInstant().toEpochMilli(),
            temperature = 40f,
            condition = cond,
            cloudCover = 60,
            source = "NWS",
            fetchedAt = 1L,
            locationLat = lat,
            locationLon = lon,
            visibilityMi = visMi,
        )
        val snap = ForecastSnapshot(
            sourceId = "NWS",
            raw = RawFetch(
                hourly = listOf(
                    nwsHour(6, 0.49f, "Partly Sunny"),
                    nwsHour(7, 0.72f, "Patchy Fog"),
                    nwsHour(8, 0.24f, "Partly Sunny"),
                    nwsHour(9, 0.50f, "Partly Sunny"),
                    nwsHour(10, 2.01f, "Partly Sunny"),
                ),
                daily = listOf(DailyForecast(date = morning.toLocalDate().toString(), highTemp = 61f, lowTemp = 39f, condition = "Patchy Fog then Mostly Sunny", source = "NWS")),
            ),
            resolved = ResolvedView(currentTemp = 37.3f, currentCondition = "Clear"),
        )
        fun headerAt(time: LocalDateTime): com.weatherwidget.shared.util.HeaderContent.Content {
            val epochMs = time.atZone(zone).toInstant().toEpochMilli()
            val fog = com.weatherwidget.shared.fog.ActiveFogLift.resolve(
                observations = snap.raw.rawObservations,
                hourly = snap.raw.hourly,
                displaySourceId = "NWS",
                nowMs = epochMs,
                zone = zone,
            )
            return desktopHeaderContent(
                forecast = snap,
                displaySourceId = "NWS",
                viewMode = ViewMode.DAILY,
                currentTemp = 37.3f,
                deltaFromYesterday = -10.8f,
                now = time,
                centerTime = time,
                lat = lat,
                lon = lon,
                useCelsius = false,
                widthDp = 900,
                rainNow = null,
                activeFogLift = fog,
            )
        }

        val expected8a = "Fog " + com.weatherwidget.shared.fog.ActiveFogLift.formatCompactTime(
            morning.withHour(8).withMinute(0).atZone(zone).toInstant().toEpochMilli(),
            zone = zone,
        )
        assertEquals(expected8a, headerAt(morning).fogLiftText)
        assertEquals(expected8a, headerAt(morning.withHour(7).withMinute(59)).fogLiftText)
        assertNull(headerAt(morning.withHour(8).withMinute(0)).fogLiftText)
    }
}
