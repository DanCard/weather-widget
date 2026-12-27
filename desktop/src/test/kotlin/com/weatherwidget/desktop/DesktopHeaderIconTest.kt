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

    @Test
    fun observedOvercastUpgradesMostlySunnyWhileAutoClearKeepsForecastOvercast() {
        val zone = ZoneId.systemDefault()
        val lateMorning = LocalDateTime.of(2026, 12, 27, 10, 40)
        fun epoch(h: Int, m: Int = 0) = lateMorning.withHour(h).withMinute(m).atZone(zone).toInstant().toEpochMilli()

        val overcastObs = com.weatherwidget.data.model.ObservationReading(
            stationId = "KNUQ",
            stationName = "Moffett Field",
            timestamp = epoch(10, 15),
            temperature = 48.2f,
            condition = "Fog",
            locationLat = lat,
            locationLon = lon,
            distanceKm = 3.8f,
            stationType = com.weatherwidget.data.model.StationType.OFFICIAL,
            api = "NWS",
            isMetar = true,
            rawMetar = "METAR KNUQ 271815Z AUTO 02004KT 1/2SM FG OVC003 09/09 A3028 RMK AO2",
            cloudCoverLow = 100,
            cloudBaseLowMeters = 91,
        )
        val nwsHourly = listOf(
            HourlyForecast(epoch(11), 52f, "Patchy Fog", source = "NWS", cloudCover = 40, fetchedAt = 1L, locationLat = lat, locationLon = lon),
            HourlyForecast(epoch(12), 57f, "Mostly Sunny", source = "NWS", cloudCover = 44, fetchedAt = 1L, locationLat = lat, locationLon = lon),
        )
        val overcastSnap = ForecastSnapshot(
            sourceId = "NWS",
            raw = RawFetch(hourly = nwsHourly, rawObservations = listOf(overcastObs)),
            resolved = ResolvedView(currentTemp = 49.9f, currentCondition = "Fog"),
        )
        val fogState = com.weatherwidget.shared.fog.ActiveFogLift.resolveHeaderState(
            observations = overcastSnap.raw.rawObservations,
            hourly = overcastSnap.raw.hourly,
            displaySourceId = "NWS",
            nowMs = epoch(10, 40),
            zone = zone,
        )
        val dailyContent = desktopHeaderContent(
            forecast = overcastSnap,
            displaySourceId = "NWS",
            viewMode = ViewMode.DAILY,
            currentTemp = 49.9f,
            deltaFromYesterday = -8.6f,
            now = lateMorning,
            centerTime = lateMorning,
            lat = lat,
            lon = lon,
            useCelsius = false,
            widthDp = 900,
            rainNow = null,
            activeFogLift = fogState.lift,
            observedDenseFog = fogState.observedDenseActive,
            observedCloudCover = fogState.observedCloudCover,
        )
        assertEquals(IC_CLOUDY, dailyContent.iconName)

        // AUTO CLR (0%) must not downgrade a 99% forecast overcast.
        val autoClrObs = overcastObs.copy(
            condition = "Clear",
            rawMetar = "KNUQ 271815Z AUTO 00000KT 10SM CLR 09/02 A3028 RMK AO2",
            cloudCoverLow = 0,
            cloudBaseLowMeters = null,
        )
        val cloudySnap = ForecastSnapshot(
            sourceId = "GOOGLE_WEATHER",
            raw = RawFetch(
                hourly = listOf(
                    HourlyForecast(epoch(11), 55f, "Cloudy", source = "GOOGLE_WEATHER", cloudCover = 99, fetchedAt = 1L, locationLat = lat, locationLon = lon),
                    HourlyForecast(epoch(12), 56f, "Cloudy", source = "GOOGLE_WEATHER", cloudCover = 99, fetchedAt = 1L, locationLat = lat, locationLon = lon),
                ),
                rawObservations = listOf(autoClrObs),
            ),
            resolved = ResolvedView(currentTemp = 55f, currentCondition = "Clear"),
        )
        val clrState = com.weatherwidget.shared.fog.ActiveFogLift.resolveHeaderState(
            observations = cloudySnap.raw.rawObservations,
            hourly = cloudySnap.raw.hourly,
            displaySourceId = "GOOGLE_WEATHER",
            nowMs = epoch(10, 40),
            zone = zone,
        )
        assertEquals(0, clrState.observedCloudCover)
        val cloudyContent = desktopHeaderContent(
            forecast = cloudySnap,
            displaySourceId = "GOOGLE_WEATHER",
            viewMode = ViewMode.DAILY,
            currentTemp = 55f,
            deltaFromYesterday = null,
            now = lateMorning,
            centerTime = lateMorning,
            lat = lat,
            lon = lon,
            useCelsius = false,
            widthDp = 900,
            rainNow = null,
            activeFogLift = clrState.lift,
            observedDenseFog = clrState.observedDenseActive,
            observedCloudCover = clrState.observedCloudCover,
        )
        assertEquals(IC_CLOUDY, cloudyContent.iconName)
    }
}
