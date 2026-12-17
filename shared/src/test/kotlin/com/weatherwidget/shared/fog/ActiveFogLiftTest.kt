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

    private fun hour(
        source: String,
        h: Int,
        cond: String,
        visMi: Float?,
        cloudCover: Int? = null,
        cloudCoverLow: Int? = null,
    ): HourlyForecast =
        HourlyForecast(
            dateTime = at(h),
            temperature = 50f,
            condition = cond,
            source = source,
            cloudCover = cloudCover,
            cloudCoverLow = cloudCoverLow,
            visibilityMi = visMi,
        )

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
        assertEquals(ActiveFogLift.Kind.LIFT, lift!!.kind)
        assertEquals(at(11, 0), lift.timeMs)
        assertEquals("Fog lift 11a", ActiveFogLift.formatHeaderLabel(lift, fogWord = "Fog lift", fogStartWord = "Fog", zone = zone, use24HourClock = false, locale = Locale.US))
        assertEquals("Fog lift 11:00", ActiveFogLift.formatHeaderLabel(lift, fogWord = "Fog lift", fogStartWord = "Fog", zone = zone, use24HourClock = true, locale = Locale.GERMANY))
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
        assertEquals(ActiveFogLift.Kind.LIFT, nwsLift!!.kind)
        assertEquals(at(11, 0), nwsLift.timeMs)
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
        assertEquals(at(11, 0), ActiveFogLift.resolve(quarterSm, hourly, "TOMORROW_IO", nowMs = at(9, 4), zone = zone)?.timeMs)

        // 1/2SM BR (0.50 mi) is not dense (> 1/4 SM) -> activeObservedDenseRun stays null (HourlyFogBand gate),
        // while Priority 3 still surfaces the daytime fog lift time in the header.
        val halfSm = listOf(
            metar(7, 35, "KNUQ 151535Z AUTO 00000KT 1/2SM BR OVC003 10/09 A3021 RMK AO2"),
            metar(7, 55, "KNUQ 151555Z AUTO 00000KT 1/2SM BR OVC003 10/09 A3021 RMK AO2"),
        )
        assertNull(ActiveFogLift.activeObservedDenseRun(halfSm, "TOMORROW_IO", nowMs = at(8, 10)))
        assertEquals(at(11, 0), ActiveFogLift.resolve(halfSm, hourly, "TOMORROW_IO", nowMs = at(8, 10), zone = zone)?.timeMs)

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
        assertEquals(at(11, 0), ActiveFogLift.resolve(oscillatingDenseRun, nws, "NWS", nowMs = at(9, 25), zone = zone)?.timeMs)

        // Dense-fog run clears immediately once visibility rises above 1 SM (2SM BR mist), while
        // Priority 3 keeps showing the lift time while OVC004 low stratus + mist remains active.
        val liftedToMist = oscillatingDenseRun +
            metar(9, 35, "KNUQ 151735Z AUTO 00000KT 2SM BR OVC004 11/10 A3024 RMK AO2")
        assertNull(ActiveFogLift.activeObservedDenseRun(liftedToMist, "NWS", nowMs = at(9, 45)))
        assertEquals(at(11, 0), ActiveFogLift.resolve(liftedToMist, nws, "NWS", nowMs = at(9, 45), zone = zone)?.timeMs)

        // Mist under clear skies (no low ceiling) returns null.
        val clearSkyMist = oscillatingDenseRun +
            metar(9, 35, "KNUQ 151735Z AUTO 00000KT 5SM BR CLR 11/10 A3024 RMK AO2")
        assertNull(ActiveFogLift.resolve(clearSkyMist, nws, "NWS", nowMs = at(9, 45), zone = zone))

        // Earlier dense fog separated by a clear break does NOT keep dense-run hysteresis active.
        val brokenRun = listOf(
            metar(6, 55, "KNUQ 151455Z AUTO 00000KT M1/4SM FG OVC002 09/09 A3021 RMK AO2"),
            metar(7, 55, "KNUQ 151555Z AUTO 00000KT 5SM BR OVC005 10/09 A3022 RMK AO2"),
            metar(9, 15, "KNUQ 151715Z AUTO 00000KT 1/2SM FG OVC003 10/10 A3024 RMK AO2"),
        )
        assertNull(ActiveFogLift.activeObservedDenseRun(brokenRun, "NWS", nowMs = at(9, 25)))
    }

    @Test
    fun `upcoming dense fog shows Fog 8a before 8am and stops at 8am`() {
        // Mirrors live Mountain View 2026-12-16: KNUQ 8SM CLR, NWS FOG 03-07 then DENSE (0.24 mi) at 08:00.
        val clearObs = listOf(
            metar(5, 55, "KNUQ 161355Z AUTO 00000KT 8SM CLR 03/03 A3016 RMK AO2"),
        )
        val nws = listOf(
            hour("NWS", 3, "Mostly Clear", 0.54f),
            hour("NWS", 4, "Mostly Clear", 0.29f),
            hour("NWS", 5, "Mostly Clear", 0.48f),
            hour("NWS", 6, "Partly Sunny", 0.49f),
            hour("NWS", 7, "Patchy Fog", 0.72f),
            hour("NWS", 8, "Partly Sunny", 0.24f),
            hour("NWS", 9, "Partly Sunny", 0.50f),
            hour("NWS", 10, "Partly Sunny", 2.01f),
        )
        val at616 = ActiveFogLift.resolve(clearObs, nws, "NWS", nowMs = at(6, 16), zone = zone)
        assertNotNull(at616)
        assertEquals(ActiveFogLift.Kind.START, at616!!.kind)
        assertEquals(at(8, 0), at616.timeMs)
        assertEquals("Fog 8a", ActiveFogLift.formatHeaderLabel(at616, fogWord = "Fog lift", fogStartWord = "Fog", zone = zone, use24HourClock = false, locale = Locale.US))
        assertEquals("Fog 08:00", ActiveFogLift.formatHeaderLabel(at616, fogWord = "Fog lift", fogStartWord = "Fog", zone = zone, use24HourClock = true, locale = Locale.GERMANY))

        // Still active at 7:59 AM, then stops right at 8:00 AM.
        assertEquals(at(8, 0), ActiveFogLift.resolve(clearObs, nws, "NWS", nowMs = at(7, 59), zone = zone)?.timeMs)
        assertNull(ActiveFogLift.resolve(clearObs, nws, "NWS", nowMs = at(8, 0), zone = zone))
        assertNull(ActiveFogLift.resolve(clearObs, nws, "NWS", nowMs = at(8, 15), zone = zone))

        // Strict displayed-source isolation: Google Weather sees nothing from NWS's 8 AM dense hour.
        val googleAndNws = nws + listOf(
            hour("GOOGLE_WEATHER", 6, "Mostly Cloudy", 8f),
            hour("GOOGLE_WEATHER", 7, "Cloudy", 8f),
            hour("GOOGLE_WEATHER", 8, "Mostly Cloudy", 9f),
        )
        assertNull(ActiveFogLift.resolve(clearObs, googleAndNws, "GOOGLE_WEATHER", nowMs = at(6, 16), zone = zone))
    }

    @Test
    fun `upcoming dense fog stops at start of multi-hour block and respects 6h lookahead and dense-only gate`() {
        val clearObs = listOf(
            metar(5, 55, "KNUQ 161355Z AUTO 00000KT 8SM CLR 03/03 A3016 RMK AO2"),
        )
        // Multi-hour dense block (08:00 + 09:00): must stop at 08:00 rather than flipping to "Fog 9a".
        val multiHourDense = listOf(
            hour("NWS", 6, "Cloudy", 5f),
            hour("NWS", 7, "Cloudy", 5f),
            hour("NWS", 8, "Fog", 0.15f),
            hour("NWS", 9, "Fog", 0.15f),
            hour("NWS", 10, "Cloudy", 5f),
        )
        assertEquals(at(8, 0), ActiveFogLift.resolve(clearObs, multiHourDense, "NWS", nowMs = at(7, 30), zone = zone)?.timeMs)
        assertNull(ActiveFogLift.resolve(clearObs, multiHourDense, "NWS", nowMs = at(8, 0), zone = zone))
        assertNull(ActiveFogLift.resolve(clearObs, multiHourDense, "NWS", nowMs = at(8, 30), zone = zone))

        // Beyond 6h lookahead (01:30 for 08:00 = 7h ahead from 01:00) -> null; at 02:00 (6h ahead) -> Fog 8a.
        assertNull(ActiveFogLift.resolve(clearObs, multiHourDense, "NWS", nowMs = at(1, 30), zone = zone))
        assertEquals(at(8, 0), ActiveFogLift.resolve(clearObs, multiHourDense, "NWS", nowMs = at(2, 0), zone = zone)?.timeMs)

        // Mid-run momentary dip (07:00 DENSE -> 08:00 0.31 mi FOG -> 09:00 DENSE) must NOT emit "Fog 9a" at 08:20.
        val dippedRun = listOf(
            hour("OPEN_METEO", 7, "Light Fog", 0.12f),
            hour("OPEN_METEO", 8, "Light Fog", 0.31f),
            hour("OPEN_METEO", 9, "Light Fog", 0.12f),
            hour("OPEN_METEO", 10, "Overcast", 7.5f),
        )
        assertNull(ActiveFogLift.resolve(clearObs, dippedRun, "OPEN_METEO", nowMs = at(8, 20), zone = zone))

        // Non-dense fog (0.40 mi) never triggers upcoming header tag.
        val moderateOnly = listOf(
            hour("NWS", 6, "Cloudy", 5f),
            hour("NWS", 8, "Fog", 0.40f),
            hour("NWS", 9, "Cloudy", 5f),
        )
        assertNull(ActiveFogLift.resolve(clearObs, moderateOnly, "NWS", nowMs = at(6, 15), zone = zone))

        // Observed dense fog active + displayed source missed current fog (only dense later at 11:00):
        // must return null rather than falling through to START while dense fog is already outside.
        val activeObs = listOf(
            metar(7, 35, "KNUQ 151535Z AUTO 00000KT M1/4SM FG OVC002 09/09 A3023 RMK AO2"),
            metar(7, 55, "KNUQ 151555Z AUTO 00000KT M1/4SM FG OVC002 09/09 A3023 RMK AO2"),
        )
        val lateOnly = listOf(
            hour("NWS", 8, "Cloudy", 8f),
            hour("NWS", 9, "Cloudy", 8f),
            hour("NWS", 10, "Cloudy", 8f),
            hour("NWS", 11, "Fog", 0.12f),
            hour("NWS", 12, "Cloudy", 8f),
        )
        assertNull(ActiveFogLift.resolve(activeObs, lateOnly, "NWS", nowMs = at(8, 10), zone = zone))
    }

    @Test
    fun `dec 17 active low stratus plus KPAO BR shows low-cloud lift time per source`() {
        val obs = listOf(
            metar(9, 35, "KNUQ 151735Z AUTO 00000KT 8SM OVC005 10/08 A3029 RMK AO2", station = "KNUQ", km = 3.8f),
            metar(9, 47, "KPAO 151747Z 00000KT 5SM BR BKN008 09/08 A3030", station = "KPAO", km = 6.1f),
            metar(9, 55, "KNUQ 151755Z AUTO 00000KT 7SM OVC004 10/08 A3029 RMK AO2", station = "KNUQ", km = 3.8f),
        )
        val openMeteo = listOf(
            hour("OPEN_METEO", 10, "Partly Cloudy", 7.6f, cloudCover = 60, cloudCoverLow = 60),
            hour("OPEN_METEO", 11, "Partly Cloudy", 7.7f, cloudCover = 77, cloudCoverLow = 77),
            hour("OPEN_METEO", 12, "Partly Cloudy", 9.3f, cloudCover = 60, cloudCoverLow = 60),
            hour("OPEN_METEO", 13, "Clear", 11.6f, cloudCover = 16, cloudCoverLow = 16),
        )
        val omLift = ActiveFogLift.resolve(obs, openMeteo, "OPEN_METEO", nowMs = at(10, 5), zone = zone)
        assertNotNull(omLift)
        assertEquals(ActiveFogLift.Kind.LIFT, omLift!!.kind)
        assertEquals(at(13, 0), omLift.timeMs)
        assertEquals("Fog lift 1p", ActiveFogLift.formatHeaderLabel(omLift, fogWord = "Fog lift", fogStartWord = "Fog", zone = zone, use24HourClock = false, locale = Locale.US))

        val tomorrowIo = listOf(
            hour("TOMORROW_IO", 10, "Mostly Cloudy", 7.6f, cloudCover = 67),
            hour("TOMORROW_IO", 11, "Cloudy", 7.8f, cloudCover = 85),
            hour("TOMORROW_IO", 12, "Partly Cloudy", 9.4f, cloudCover = 61),
            hour("TOMORROW_IO", 13, "Mostly Clear", 9.9f, cloudCover = 15),
        )
        assertEquals(at(13, 0), ActiveFogLift.resolve(obs, tomorrowIo, "TOMORROW_IO", nowMs = at(10, 5), zone = zone)?.timeMs)

        // Strict source isolation: NWS says Sunny (15% cloud) at 10 AM -> returns null.
        val nwsClear = listOf(
            hour("NWS", 10, "Sunny", 7.9f, cloudCover = 15),
            hour("NWS", 11, "Sunny", 10f, cloudCover = 22),
            hour("NWS", 12, "Sunny", 10f, cloudCover = 19),
        )
        assertNull(ActiveFogLift.resolve(obs, nwsClear + openMeteo, "NWS", nowMs = at(10, 5), zone = zone))
    }

    @Test
    fun `low-stratus lift guards reject nighttime, all-day overcast, rain, and clear-local dec 16`() {
        val stratusObs = listOf(
            metar(9, 35, "KNUQ 151735Z AUTO 00000KT 8SM OVC005 10/08 A3029 RMK AO2"),
            metar(9, 55, "KNUQ 151755Z AUTO 00000KT 7SM OVC004 10/08 A3029 RMK AO2"),
        )
        // All-day overcast through sunset -> null.
        val allDayOvercast = (10..18).map { h ->
            hour("OPEN_METEO", h, "Overcast", 8f, cloudCover = 95, cloudCoverLow = 95)
        }
        assertNull(ActiveFogLift.resolve(stratusObs, allDayOvercast, "OPEN_METEO", nowMs = at(10, 5), zone = zone))

        // Nighttime (22:00) stratus does not announce a lift time.
        val nightObs = listOf(
            metar(21, 35, "KNUQ 160535Z AUTO 00000KT 8SM OVC005 10/08 A3029 RMK AO2"),
            metar(21, 55, "KNUQ 160555Z AUTO 00000KT 7SM OVC004 10/08 A3029 RMK AO2"),
        )
        val nightHourly = listOf(
            hour("OPEN_METEO", 22, "Overcast", 8f, cloudCover = 90, cloudCoverLow = 90),
            hour("OPEN_METEO", 23, "Clear", 10f, cloudCover = 10, cloudCoverLow = 10),
        )
        assertNull(ActiveFogLift.resolve(nightObs, nightHourly, "OPEN_METEO", nowMs = at(22, 5), zone = zone))

        // Rainy low ceiling (-RA OVC004) -> null.
        val rainyObs = listOf(
            metar(9, 35, "KNUQ 151735Z AUTO 18008KT 5SM -RA OVC004 10/09 A2995 RMK AO2"),
            metar(9, 55, "KNUQ 151755Z AUTO 18008KT 5SM -RA OVC004 10/09 A2995 RMK AO2"),
        )
        val clearingHourly = listOf(
            hour("OPEN_METEO", 10, "Overcast", 8f, cloudCover = 85, cloudCoverLow = 85),
            hour("OPEN_METEO", 12, "Clear", 10f, cloudCover = 20, cloudCoverLow = 20),
        )
        assertNull(ActiveFogLift.resolve(rainyObs, clearingHourly, "OPEN_METEO", nowMs = at(10, 5), zone = zone))

        // Dec 16 clear local KNUQ + foggy KPAO -> null.
        val dec16Obs = listOf(
            metar(9, 47, "KPAO 151747Z 23004KT 1/8SM FG BKN002 06/06 A3021", station = "KPAO", km = 6.1f),
            metar(9, 55, "KNUQ 151755Z AUTO 00000KT 8SM CLR 10/07 A3022 RMK AO2", station = "KNUQ", km = 3.8f),
        )
        assertNull(ActiveFogLift.resolve(dec16Obs, clearingHourly, "OPEN_METEO", nowMs = at(10, 5), zone = zone))
    }

    @Test
    fun `NWS falls back to nearby TAF when hourly misses stratus while non-NWS sources stay strictly isolated`() {
        val obs = listOf(
            metar(9, 35, "KNUQ 151735Z AUTO 00000KT 8SM OVC005 10/08 A3029 RMK AO2", station = "KNUQ", km = 3.8f),
            metar(9, 47, "KPAO 151747Z 00000KT 5SM BR BKN008 09/08 A3030", station = "KPAO", km = 6.1f),
            metar(9, 55, "KNUQ 151755Z AUTO 00000KT 7SM OVC004 10/08 A3029 RMK AO2", station = "KNUQ", km = 3.8f),
        )
        val ksjcTaf = TafSnapshot(
            latitude = 37.417,
            longitude = -122.089,
            fetchedAtMs = at(10, 0),
            reports = listOf(
                TafReport(
                    icaoId = "KSJC",
                    latitude = 37.35938,
                    longitude = -121.92444,
                    issuedAtMs = at(9, 50),
                    validFromMs = at(10, 0),
                    validToMs = at(10, 0) + 86_400_000L,
                    periods = listOf(
                        TafPeriod(at(10, 0), at(12, 0), null, 10f, null, 600),
                        TafPeriod(at(12, 0), at(22, 0), "FM", 10f, null, null),
                    ),
                ),
            ),
        )
        val nwsClear = listOf(
            hour("NWS", 10, "Sunny", 8f, cloudCover = 15),
            hour("NWS", 11, "Sunny", 10f, cloudCover = 20),
        )
        val nwsLift = ActiveFogLift.resolve(obs, nwsClear, "NWS", nowMs = at(10, 5), zone = zone, tafSnapshot = ksjcTaf)
        assertNotNull(nwsLift)
        assertEquals(at(12, 0), nwsLift!!.timeMs)
        assertEquals("KSJC", nwsLift.stationId)

        // When NWS's own hourly forecast already tracks the clearing (11a), hourly wins over TAF (12p).
        val nwsOvercast = listOf(
            hour("NWS", 10, "Overcast", 8f, cloudCover = 85),
            hour("NWS", 11, "Mostly Sunny", 10f, cloudCover = 20),
        )
        assertEquals(at(11, 0), ActiveFogLift.resolve(obs, nwsOvercast, "NWS", nowMs = at(10, 5), zone = zone, tafSnapshot = ksjcTaf)?.timeMs)

        // Non-NWS sources stay strictly isolated from NWS TAFs.
        val googleClear = listOf(
            hour("GOOGLE_WEATHER", 10, "Partly Cloudy", 10f, cloudCover = 47),
            hour("GOOGLE_WEATHER", 11, "Partly Cloudy", 10f, cloudCover = 47),
        )
        assertNull(ActiveFogLift.resolve(obs, googleClear, "GOOGLE_WEATHER", nowMs = at(10, 5), zone = zone, tafSnapshot = ksjcTaf))

        val openMeteo = listOf(
            hour("OPEN_METEO", 10, "Partly Cloudy", 7.6f, cloudCover = 60, cloudCoverLow = 60),
            hour("OPEN_METEO", 11, "Partly Cloudy", 7.7f, cloudCover = 77, cloudCoverLow = 77),
            hour("OPEN_METEO", 12, "Partly Cloudy", 9.3f, cloudCover = 60, cloudCoverLow = 60),
            hour("OPEN_METEO", 13, "Clear", 11.6f, cloudCover = 16, cloudCoverLow = 16),
        )
        assertEquals(at(13, 0), ActiveFogLift.resolve(obs, openMeteo, "OPEN_METEO", nowMs = at(10, 5), zone = zone, tafSnapshot = ksjcTaf)?.timeMs)
    }
}
