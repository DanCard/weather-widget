package com.weatherwidget.shared.fog

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.shared.observations.RainNow
import com.weatherwidget.shared.util.HeaderContent
import com.weatherwidget.shared.util.WeatherConditionResolver
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Replays 2026-12-27 ~04:15 PST Mountain View dense fog (`KNUQ 1/4SM FG 09/09`) across every
 * source to verify the shared dense-fog header icon override and precedence rules
 * (`plans/261227-dew-point-and-dense-fog-header-icon.md`).
 */
@Category(ShortDuration::class)
class HeaderDenseFogIconTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val day = LocalDate.of(2026, 12, 27)
    private val nowLocal = LocalDateTime.of(2026, 12, 27, 4, 15)
    private val nowMs = nowLocal.atZone(zone).toInstant().toEpochMilli()

    private fun at(h: Int, m: Int = 0) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

    private fun knuqObs(h: Int, m: Int, raw: String, api: String = "NWS") = ObservationReading(
        stationId = "KNUQ",
        stationName = "Moffett Field",
        timestamp = at(h, m),
        temperature = 48.2f,
        condition = "Fog",
        locationLat = 37.417,
        locationLon = -122.089,
        distanceKm = 3.8f,
        stationType = StationType.OFFICIAL,
        api = api,
        isMetar = true,
        rawMetar = raw,
    )

    private fun hourlyRow(source: String, h: Int, cond: String, visMi: Float?, cloud: Int = 90, pop: Int = 0) =
        HourlyForecast(
            dateTime = at(h),
            temperature = 48f,
            condition = cond,
            source = source,
            cloudCover = cloud,
            precipProbability = pop,
            visibilityMi = visMi,
            fetchedAt = nowMs - 60_000L,
            locationLat = 37.417,
            locationLon = -122.089,
        )

    @Test
    fun `live KNUQ dense fog upgrades header icon to IC_FOG_DENSE on NWS, OWM, Google, and Silurian`() {
        val obs = listOf(knuqObs(3, 55, "KNUQ 271155Z AUTO 00000KT 1/4SM FG OVC003 09/09 A3027 RMK AO2"))

        val cases = listOf(
            "NWS" to listOf(hourlyRow("NWS", 4, "Patchy Fog", 6.0f, 47), hourlyRow("NWS", 5, "Patchy Fog", 6.0f, 49), hourlyRow("NWS", 12, "Mostly Sunny", null, 40)),
            "OPEN_WEATHER_MAP" to listOf(hourlyRow("OPEN_WEATHER_MAP", 4, "Clouds", 0.03f, 100), hourlyRow("OPEN_WEATHER_MAP", 5, "Clouds", 0.03f, 100), hourlyRow("OPEN_WEATHER_MAP", 10, "Clouds", 3.84f, 69)),
            "GOOGLE_WEATHER" to listOf(hourlyRow("GOOGLE_WEATHER", 4, "Mostly Cloudy", 4.0f, 87), hourlyRow("GOOGLE_WEATHER", 5, "Mostly Cloudy", 7.0f, 74)),
            "SILURIAN" to listOf(hourlyRow("SILURIAN", 4, "Cloudy", null, 85), hourlyRow("SILURIAN", 5, "Partly Cloudy", null, 58)),
        )

        for ((source, hourly) in cases) {
            val fogState = ActiveFogLift.resolveHeaderState(obs, hourly, source, nowMs, zone)
            assertTrue("Expected observedDenseActive=true for $source", fogState.observedDenseActive)

            val content = HeaderContent.build(
                view = HeaderContent.View.DAILY,
                hourly = hourly,
                displaySourceId = source,
                dailyFallback = null,
                fallbackDailyPrecip = null,
                currentTemp = 48.0f,
                isStaleEstimate = false,
                numColumns = 4,
                deltaFromYesterday = -7.4f,
                now = nowLocal,
                centerTime = nowLocal,
                lat = 37.417,
                lon = -122.089,
                useCelsius = false,
                widthDp = 400,
                rainNow = null,
                zone = zone,
                activeFogLift = fogState.lift,
                fogWord = "Fog lift",
                fogStartWord = "Fog",
                observedDenseFog = fogState.observedDenseActive,
            )
            assertEquals("Expected IC_FOG_DENSE for $source", WeatherConditionResolver.IC_FOG_DENSE, content.iconName)
        }
    }

    @Test
    fun `rainNow still outranks live observed dense fog`() {
        val obs = listOf(knuqObs(3, 55, "KNUQ 271155Z AUTO 00000KT 1/4SM FG OVC003 09/09 A3027 RMK AO2"))
        val hourly = listOf(hourlyRow("NWS", 4, "Patchy Fog", 6.0f), hourlyRow("NWS", 5, "Patchy Fog", 6.0f))
        val fogState = ActiveFogLift.resolveHeaderState(obs, hourly, "NWS", nowMs, zone)
        assertTrue(fogState.observedDenseActive)

        val content = HeaderContent.build(
            view = HeaderContent.View.DAILY,
            hourly = hourly,
            displaySourceId = "NWS",
            dailyFallback = null,
            fallbackDailyPrecip = null,
            currentTemp = 48.0f,
            isStaleEstimate = false,
            numColumns = 4,
            deltaFromYesterday = null,
            now = nowLocal,
            centerTime = nowLocal,
            lat = 37.417,
            lon = -122.089,
            useCelsius = false,
            widthDp = 400,
            rainNow = RainNow.Now(RainNow.Level.LIGHT, drops = 3),
            zone = zone,
            activeFogLift = fogState.lift,
            observedDenseFog = fogState.observedDenseActive,
        )
        assertEquals(WeatherConditionResolver.rainNowIconName(3), content.iconName)
        assertTrue(content.isRainingNow)
    }

    @Test
    fun `clear saturated night does not trigger dense-fog override`() {
        val obs = listOf(knuqObs(3, 55, "KNUQ 271155Z AUTO 00000KT 10SM CLR 09/09 A3027 RMK AO2"))
        val hourly = listOf(hourlyRow("NWS", 4, "Clear", 10.0f, cloud = 0), hourlyRow("NWS", 5, "Clear", 10.0f, cloud = 0))
        val fogState = ActiveFogLift.resolveHeaderState(obs, hourly, "NWS", nowMs, zone)
        assertFalse(fogState.observedDenseActive)

        val content = HeaderContent.build(
            view = HeaderContent.View.DAILY,
            hourly = hourly,
            displaySourceId = "NWS",
            dailyFallback = null,
            fallbackDailyPrecip = null,
            currentTemp = 48.0f,
            isStaleEstimate = false,
            numColumns = 4,
            deltaFromYesterday = null,
            now = nowLocal,
            centerTime = nowLocal,
            lat = 37.417,
            lon = -122.089,
            useCelsius = false,
            widthDp = 400,
            rainNow = null,
            zone = zone,
            activeFogLift = fogState.lift,
            observedDenseFog = fogState.observedDenseActive,
        )
        assertEquals(WeatherConditionResolver.IC_NIGHT, content.iconName)
    }

    @Test
    fun `forecast visibility under quarter mile upgrades non-precip icon to IC_FOG_DENSE but preserves rain`() {
        val owmFog = listOf(
            hourlyRow("OPEN_WEATHER_MAP", 4, "Clouds", 0.03f, cloud = 100),
            hourlyRow("OPEN_WEATHER_MAP", 5, "Clouds", 0.03f, cloud = 100),
        )
        val fogContent = HeaderContent.build(
            view = HeaderContent.View.TEMPERATURE,
            hourly = owmFog,
            displaySourceId = "OPEN_WEATHER_MAP",
            dailyFallback = null,
            fallbackDailyPrecip = null,
            currentTemp = 48.0f,
            isStaleEstimate = false,
            numColumns = 4,
            deltaFromYesterday = null,
            now = nowLocal,
            centerTime = nowLocal,
            lat = 37.417,
            lon = -122.089,
            useCelsius = false,
            widthDp = 400,
            rainNow = null,
            zone = zone,
            observedDenseFog = false,
        )
        assertEquals(WeatherConditionResolver.IC_FOG_DENSE, fogContent.iconName)

        val rainLowVis = listOf(
            hourlyRow("OPEN_WEATHER_MAP", 4, "Rain", 0.20f, cloud = 100, pop = 90),
            hourlyRow("OPEN_WEATHER_MAP", 5, "Rain", 0.20f, cloud = 100, pop = 90),
        )
        val rainContent = HeaderContent.build(
            view = HeaderContent.View.TEMPERATURE,
            hourly = rainLowVis,
            displaySourceId = "OPEN_WEATHER_MAP",
            dailyFallback = null,
            fallbackDailyPrecip = null,
            currentTemp = 48.0f,
            isStaleEstimate = false,
            numColumns = 4,
            deltaFromYesterday = null,
            now = nowLocal,
            centerTime = nowLocal,
            lat = 37.417,
            lon = -122.089,
            useCelsius = false,
            widthDp = 400,
            rainNow = null,
            zone = zone,
            observedDenseFog = false,
        )
        assertTrue(WeatherConditionResolver.isPrecipitation(rainContent.iconName!!))
    }

    @Test
    fun `observed 100 percent overcast upgrades Daily Mostly Sunny to IC_CLOUDY while Hourly keeps fog`() {
        // Replays 2026-12-27 10:40 PST Mountain View: KNUQ 1/2SM FG OVC003 (100% low cloud),
        // KPAO 1SM FG OVC003, KSJC 3SM BR OVC005. Dense fog is inactive (> 1/4 SM), but live
        // observed cloud cover is 100%, so Daily view's 12:00 "Mostly Sunny" (44%) must draw
        // cloudy rather than sunny, while Hourly view's 11:00 "Patchy Fog" keeps its fog icon.
        val lateMorning = LocalDateTime.of(2026, 12, 27, 10, 40)
        val lateMorningMs = lateMorning.atZone(zone).toInstant().toEpochMilli()
        val obs = listOf(
            knuqObs(10, 15, "METAR KNUQ 271815Z AUTO 02004KT 1/2SM FG OVC003 09/09 A3028 RMK AO2")
                .copy(cloudCoverLow = 100, cloudBaseLowMeters = 91),
            knuqObs(9, 47, "KPAO 271747Z 03004KT 1SM FG OVC003 09/09 A3029")
                .copy(stationId = "KPAO", distanceKm = 6.1f, cloudCoverLow = 100, cloudBaseLowMeters = 90),
            knuqObs(9, 53, "KSJC 271753Z 00000KT 3SM BR OVC005 09/09 A3028 RMK AO2")
                .copy(stationId = "KSJC", distanceKm = 15.9f, cloudCoverLow = 100, cloudBaseLowMeters = 150),
        )
        val nwsHourly = listOf(
            hourlyRow("NWS", 10, "Patchy Fog", null, cloud = 44),
            hourlyRow("NWS", 11, "Patchy Fog", null, cloud = 40),
            hourlyRow("NWS", 12, "Mostly Sunny", null, cloud = 44),
        )
        val fogState = ActiveFogLift.resolveHeaderState(obs, nwsHourly, "NWS", lateMorningMs, zone)
        assertFalse(fogState.observedDenseActive)
        assertEquals(100, fogState.observedCloudCover)

        val dailyContent = HeaderContent.build(
            view = HeaderContent.View.DAILY,
            hourly = nwsHourly,
            displaySourceId = "NWS",
            dailyFallback = null,
            fallbackDailyPrecip = null,
            currentTemp = 49.9f,
            isStaleEstimate = false,
            numColumns = 4,
            deltaFromYesterday = -8.6f,
            now = lateMorning,
            centerTime = lateMorning,
            lat = 37.417,
            lon = -122.089,
            useCelsius = false,
            widthDp = 400,
            rainNow = null,
            zone = zone,
            activeFogLift = fogState.lift,
            fogWord = "Fog lift",
            fogStartWord = "Fog",
            observedDenseFog = fogState.observedDenseActive,
            observedCloudCover = fogState.observedCloudCover,
        )
        assertEquals(WeatherConditionResolver.IC_CLOUDY, dailyContent.iconName)

        val hourlyContent = HeaderContent.build(
            view = HeaderContent.View.CLOUD_COVER,
            hourly = nwsHourly,
            displaySourceId = "NWS",
            dailyFallback = null,
            fallbackDailyPrecip = null,
            currentTemp = 49.9f,
            isStaleEstimate = false,
            numColumns = 4,
            deltaFromYesterday = null,
            now = lateMorning,
            centerTime = lateMorning,
            lat = 37.417,
            lon = -122.089,
            useCelsius = false,
            widthDp = 400,
            rainNow = null,
            zone = zone,
            activeFogLift = fogState.lift,
            fogWord = "Fog lift",
            fogStartWord = "Fog",
            observedDenseFog = fogState.observedDenseActive,
            observedCloudCover = fogState.observedCloudCover,
        )
        assertEquals(WeatherConditionResolver.IC_FOG_LIGHT, hourlyContent.iconName)

        // Daily fallback (empty hourly) also honors observedCloudCover as a floor.
        val fallbackContent = HeaderContent.build(
            view = HeaderContent.View.DAILY,
            hourly = emptyList(),
            displaySourceId = "NWS",
            dailyFallback = HeaderContent.DailyFallback("NWS", null, "Patchy Fog then Mostly Sunny", 0),
            fallbackDailyPrecip = 0,
            currentTemp = 49.9f,
            isStaleEstimate = false,
            numColumns = 4,
            deltaFromYesterday = -8.6f,
            now = lateMorning,
            centerTime = lateMorning,
            lat = 37.417,
            lon = -122.089,
            useCelsius = false,
            widthDp = 400,
            rainNow = null,
            zone = zone,
            observedCloudCover = fogState.observedCloudCover,
        )
        assertEquals(WeatherConditionResolver.IC_CLOUDY, fallbackContent.iconName)
    }
}
