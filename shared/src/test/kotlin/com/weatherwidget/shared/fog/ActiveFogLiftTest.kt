package com.weatherwidget.shared.fog

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.observations.MetarDecoder
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

@Category(ShortDuration::class)
class ActiveFogLiftTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val day = LocalDate.of(2026, 12, 15)

    private fun at(h: Int, m: Int = 0) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

    private fun metar(h: Int, m: Int, raw: String, station: String = "KNUQ", km: Float = 3.8f): ObservationReading {
        val decoded = MetarDecoder.decode(raw)!!
        val tempF = (decoded.bestTemperatureCelsius ?: 9f) * 9f / 5f + 32f
        return ObservationReading(
            stationId = station,
            stationName = station,
            timestamp = at(h, m),
            temperature = tempF,
            condition = "Fog",
            locationLat = 37.417,
            locationLon = -122.089,
            distanceKm = km,
            api = "NWS",
            isMetar = true,
            rawMetar = raw,
        )
    }

    private fun hour(source: String, h: Int, cond: String, visMi: Float?): HourlyForecast =
        HourlyForecast(dateTime = at(h), temperature = 50f, condition = cond, source = source, visibilityMi = visMi)

    @Test
    fun `active KNUQ M1_4SM plus Open-Meteo dense forecast returns 11a lift label`() {
        val obs = listOf(
            metar(7, 55, "KNUQ 151555Z AUTO 36006KT M1/4SM FG OVC002 09/09 A3023 RMK AO2"),
            metar(8, 15, "KNUQ 151615Z AUTO 00000KT M1/4SM FG OVC002 09/09 A3023 RMK AO2"),
        )
        // Mirrors live Mountain View Open-Meteo 2026-12-15: 08:00 momentary 0.31 mi (FOG), 09-10 DENSE, 11 clear.
        val hourly = listOf(
            hour("OPEN_METEO", 7, "Light Fog", 0.12f),
            hour("OPEN_METEO", 8, "Light Fog", 0.31f),
            hour("OPEN_METEO", 9, "Light Fog", 0.12f),
            hour("OPEN_METEO", 10, "Light Fog", 0.06f),
            hour("OPEN_METEO", 11, "Overcast", 7.58f),
        )
        val lift = ActiveFogLift.resolve(obs, hourly, "OPEN_METEO", nowMs = at(8, 33), zone = zone)
        assertNotNull(lift)
        assertEquals(at(11, 0), lift!!.clearedAtMs)
        assertEquals("Fog lift 11a", ActiveFogLift.formatHeaderLabel(lift, fogWord = "Fog lift", zone = zone, use24HourClock = false, locale = Locale.US))
        assertEquals("Fog lift 11:00", ActiveFogLift.formatHeaderLabel(lift, fogWord = "Fog lift", zone = zone, use24HourClock = true, locale = Locale.GERMANY))
    }

    @Test
    fun `strict displayed-source isolation returns null when displayed source missed dense fog`() {
        val obs = listOf(
            metar(7, 55, "KNUQ 151555Z AUTO 36006KT M1/4SM FG OVC002 09/09 A3023 RMK AO2"),
            metar(8, 15, "KNUQ 151615Z AUTO 00000KT M1/4SM FG OVC002 09/09 A3023 RMK AO2"),
        )
        val googleAndOpenMeteo = listOf(
            hour("GOOGLE_WEATHER", 8, "Mostly Cloudy", 9f),
            hour("GOOGLE_WEATHER", 9, "Mostly Cloudy", 10f),
            hour("GOOGLE_WEATHER", 11, "Partly Cloudy", 10f),
            hour("OPEN_METEO", 9, "Light Fog", 0.12f),
            hour("OPEN_METEO", 10, "Light Fog", 0.06f),
            hour("OPEN_METEO", 11, "Overcast", 7.58f),
        )
        // Displayed source is Google Weather: Open-Meteo's dense fog must never leak in.
        assertNull(ActiveFogLift.resolve(obs, googleAndOpenMeteo, "GOOGLE_WEATHER", nowMs = at(8, 33), zone = zone))
        // NWS with 6 SM "Patchy Fog" -> "Mostly Sunny" at 11a uses NWS's own clearing hour while observed dense fog is active.
        val nws = listOf(
            hour("NWS", 8, "Areas Of Fog", 6f),
            hour("NWS", 9, "Patchy Fog", 6f),
            hour("NWS", 10, "Patchy Fog", 6f),
            hour("NWS", 11, "Mostly Sunny", 10f),
        )
        val nwsLift = ActiveFogLift.resolve(obs, nws, "NWS", nowMs = at(9, 4), zone = zone)
        assertNotNull(nwsLift)
        assertEquals(at(11, 0), nwsLift!!.clearedAtMs)
    }

    @Test
    fun `quarter-mile FG qualifies as active dense fog while half-mile, cleared, stale, or expired spike returns null`() {
        val hourly = listOf(
            hour("TOMORROW_IO", 8, "Fog", 0.10f),
            hour("TOMORROW_IO", 9, "Fog", 0.10f),
            hour("TOMORROW_IO", 10, "Fog", 0.10f),
            hour("TOMORROW_IO", 11, "Cloudy", 7.6f),
        )
        // 1/4SM FG (0.25 mi) meets the NWS Dense Fog Advisory ceiling (<= 1/4 SM).
        val quarterSm = listOf(
            metar(8, 15, "KNUQ 151615Z AUTO 00000KT M1/4SM FG OVC002 09/09 A3023 RMK AO2"),
            metar(8, 55, "KNUQ 151655Z AUTO VRB03KT 1/4SM FG OVC003 10/10 A3024 RMK AO2"),
        )
        assertEquals(at(11, 0), ActiveFogLift.resolve(quarterSm, hourly, "TOMORROW_IO", nowMs = at(9, 4), zone = zone)?.clearedAtMs)

        // 1/2SM BR (0.50 mi) is not dense (> 1/4 SM) -> null.
        val halfSm = listOf(
            metar(7, 35, "KNUQ 151535Z AUTO 00000KT 1/2SM BR OVC003 10/09 A3021 RMK AO2"),
            metar(7, 55, "KNUQ 151555Z AUTO 00000KT 1/2SM BR OVC003 10/09 A3021 RMK AO2"),
        )
        assertNull(ActiveFogLift.resolve(halfSm, hourly, "TOMORROW_IO", nowMs = at(8, 10), zone = zone))

        // Cleared by a newer 10SM CLR report -> null immediately.
        val cleared = listOf(
            metar(7, 55, "KNUQ 151555Z AUTO 00000KT M1/4SM FG OVC002 09/09 A3023 RMK AO2"),
            metar(8, 15, "KNUQ 151615Z AUTO 00000KT 10SM CLR 11/09 A3023 RMK AO2"),
        )
        assertNull(ActiveFogLift.resolve(cleared, hourly, "TOMORROW_IO", nowMs = at(8, 20), zone = zone))

        // Stale (> 75 min old) -> null.
        val confirmedDense = listOf(
            metar(6, 35, "KNUQ 151435Z AUTO 00000KT M1/4SM FG OVC002 09/09 A3023 RMK AO2"),
            metar(6, 55, "KNUQ 151455Z AUTO 00000KT M1/4SM FG OVC002 09/09 A3023 RMK AO2"),
        )
        assertNull(ActiveFogLift.resolve(confirmedDense, hourly, "TOMORROW_IO", nowMs = at(8, 15), zone = zone))

        // Isolated unconfirmed spike > 45 min old -> null.
        val spike = listOf(
            metar(7, 35, "KNUQ 151535Z AUTO 00000KT 10SM CLR 09/07 A3021 RMK AO2"),
            metar(7, 55, "KNUQ 151555Z AUTO 00000KT M1/4SM HZ VV000 09/09 A3023 RMK AO2"),
        )
        assertNotNull(ActiveFogLift.resolve(spike, hourly, "TOMORROW_IO", nowMs = at(8, 30), zone = zone))
        assertNull(ActiveFogLift.resolve(spike, hourly, "TOMORROW_IO", nowMs = at(8, 45), zone = zone))
    }

    @Test
    fun `dense-fog morning hysteresis holds across half-mile FG and clears on mist or broken run`() {
        val nws = listOf(
            hour("NWS", 9, "Patchy Fog", 6f),
            hour("NWS", 10, "Patchy Fog", 6f),
            hour("NWS", 11, "Mostly Sunny", 10f),
        )
        // Mirrors Fold 4 at 09:25: 07:55 M1/4SM -> 08:55 1/4SM -> 09:15 1/2SM FG (still fog proper).
        val oscillatingDenseRun = listOf(
            metar(7, 55, "KNUQ 151555Z AUTO 36006KT M1/4SM FG OVC002 09/09 A3023 RMK AO2"),
            metar(8, 55, "KNUQ 151655Z AUTO VRB03KT 1/4SM FG OVC003 10/10 A3024 RMK AO2"),
            metar(9, 15, "KNUQ 151715Z AUTO 00000KT 1/2SM FG OVC003 10/10 A3024 RMK AO2"),
        )
        assertEquals(at(11, 0), ActiveFogLift.resolve(oscillatingDenseRun, nws, "NWS", nowMs = at(9, 25), zone = zone)?.clearedAtMs)

        // Clears immediately once visibility rises above 1 SM (2SM BR mist).
        val liftedToMist = oscillatingDenseRun +
            metar(9, 35, "KNUQ 151735Z AUTO 00000KT 2SM BR OVC004 11/10 A3024 RMK AO2")
        assertNull(ActiveFogLift.resolve(liftedToMist, nws, "NWS", nowMs = at(9, 45), zone = zone))

        // Earlier dense fog separated by a clear break does NOT activate a later 1/2SM FG patch.
        val brokenRun = listOf(
            metar(6, 55, "KNUQ 151455Z AUTO 00000KT M1/4SM FG OVC002 09/09 A3021 RMK AO2"),
            metar(7, 55, "KNUQ 151555Z AUTO 00000KT 5SM BR OVC005 10/09 A3022 RMK AO2"),
            metar(9, 15, "KNUQ 151715Z AUTO 00000KT 1/2SM FG OVC003 10/10 A3024 RMK AO2"),
        )
        assertNull(ActiveFogLift.resolve(brokenRun, nws, "NWS", nowMs = at(9, 25), zone = zone))
    }
}
