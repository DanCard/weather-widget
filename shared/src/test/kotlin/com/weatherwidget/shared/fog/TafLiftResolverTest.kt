package com.weatherwidget.shared.fog

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.remote.AviationWeatherApi
import com.weatherwidget.data.remote.FetchOutcome
import com.weatherwidget.shared.observations.MetarDecoder
import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * Unit and Ktor-MockEngine integration tests for Aviation TAF parsing, caching, cadence, and
 * fog/low-stratus lift resolution (`plans/261217-aviation-taf-fog-lift.md`).
 */
@Category(ShortDuration::class)
class TafLiftResolverTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val dec17 = LocalDate.of(2026, 12, 17)
    private val lat = 37.4166014
    private val lon = -122.0888722
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun at(h: Int, m: Int = 0): Long = dec17.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

    /** Captured live `aviationweather.gov/api/data/taf` JSON for Mountain View on 2026-12-17 10:20 PST. */
    private val dec17LiveJson = """
        [
          {
            "icaoId": "KLVK",
            "lat": 37.69309,
            "lon": -121.81489,
            "issueTime": "2026-12-17T17:50:00.000Z",
            "validTimeFrom": ${at(10, 0) / 1000},
            "validTimeTo": ${at(10, 0) / 1000 + 86400},
            "rawTAF": "TAF KLVK 171750Z 1718/1818 33004KT P6SM FEW250 FM172300 07005KT P6SM FEW250",
            "fcsts": [
              {"timeFrom": ${at(10, 0) / 1000}, "timeTo": ${at(15, 0) / 1000}, "fcstChange": null, "visib": "6+", "vertVis": null, "wxString": null, "clouds": [{"cover": "FEW", "base": 25000}]}
            ]
          },
          {
            "icaoId": "KSJC",
            "lat": 37.35938,
            "lon": -121.92444,
            "issueTime": "2026-12-17T17:50:00.000Z",
            "validTimeFrom": ${at(10, 0) / 1000},
            "validTimeTo": ${at(10, 0) / 1000 + 86400},
            "rawTAF": "TAF KSJC 171750Z 1718/1818 VRB03KT P6SM BKN006 BKN030 FM172000 33003KT P6SM SCT020 FM180600 15005KT P6SM FEW010",
            "fcsts": [
              {"timeFrom": ${at(10, 0) / 1000}, "timeTo": ${at(12, 0) / 1000}, "fcstChange": null, "visib": "6+", "vertVis": null, "wxString": null, "clouds": [{"cover": "BKN", "base": 600}, {"cover": "BKN", "base": 3000}]},
              {"timeFrom": ${at(12, 0) / 1000}, "timeTo": ${at(22, 0) / 1000}, "fcstChange": "FM", "visib": "6+", "vertVis": null, "wxString": null, "clouds": [{"cover": "SCT", "base": 2000}]}
            ]
          },
          {
            "icaoId": "KSFO",
            "lat": 37.61961,
            "lon": -122.36561,
            "issueTime": "2026-12-17T17:50:00.000Z",
            "validTimeFrom": ${at(10, 0) / 1000},
            "validTimeTo": ${at(10, 0) / 1000 + 86400},
            "rawTAF": "TAF KSFO 171750Z 1718/1824 12005KT P6SM FEW005 OVC009 FM171900 03003KT P6SM FEW009 BKN015 FM172030 01004KT P6SM FEW010",
            "fcsts": [
              {"timeFrom": ${at(10, 0) / 1000}, "timeTo": ${at(11, 0) / 1000}, "fcstChange": null, "visib": "6+", "vertVis": null, "wxString": null, "clouds": [{"cover": "FEW", "base": 500}, {"cover": "OVC", "base": 900}]},
              {"timeFrom": ${at(11, 0) / 1000}, "timeTo": ${at(12, 30) / 1000}, "fcstChange": "FM", "visib": "6+", "vertVis": null, "wxString": null, "clouds": [{"cover": "FEW", "base": 900}, {"cover": "BKN", "base": 1500}]},
              {"timeFrom": ${at(12, 30) / 1000}, "timeTo": ${at(18, 0) / 1000}, "fcstChange": "FM", "visib": "6+", "vertVis": null, "wxString": null, "clouds": [{"cover": "FEW", "base": 1000}]}
            ]
          }
        ]
    """.trimIndent()

    @Test
    fun `parseTafs decodes live Bay Area JSON and visibility formats cleanly`() {
        val outcome = AviationWeatherApi.parseTafs(json, dec17LiveJson)
        assertTrue(outcome is FetchOutcome.Success)
        val reports = (outcome as FetchOutcome.Success).value
        assertEquals(3, reports.size)

        val ksjc = reports.single { it.icaoId == "KSJC" }
        assertEquals(2, ksjc.periods.size)
        assertEquals(600, ksjc.periods[0].ceilingFeet)
        assertEquals(10f, ksjc.periods[0].visibilityMi!!, 0f)
        assertNull(ksjc.periods[1].ceilingFeet) // SCT020 has no ceiling
        assertEquals("FM", ksjc.periods[1].changeType)

        // Visibility edge formats.
        assertEquals(10f, AviationWeatherApi.parseTafVisibilityMi(JsonPrimitive("6+"))!!, 0f)
        assertEquals(0.5f, AviationWeatherApi.parseTafVisibilityMi(JsonPrimitive("1/2"))!!, 0.001f)
        assertEquals(1.5f, AviationWeatherApi.parseTafVisibilityMi(JsonPrimitive("1 1/2"))!!, 0.001f)
        assertEquals(0.25f, AviationWeatherApi.parseTafVisibilityMi(JsonPrimitive(0.25))!!, 0.001f)

        // Snapshot encode/decode round-trip and site check.
        val snap = TafSnapshot(lat, lon, at(10, 15), reports)
        assertEquals(snap, TafSnapshot.decode(snap.encode()))
        assertNotNull(TafSnapshot.atSite(snap, lat, lon))
        assertNull(TafSnapshot.atSite(snap, 33.645, -111.911))
    }

    @Test
    fun `dec 17 live Bay Area TAF picks nearest corroborating KSJC at 12p and respects TEMPO and BECMG`() {
        val reports = (AviationWeatherApi.parseTafs(json, dec17LiveJson) as FetchOutcome.Success).value
        val snap = TafSnapshot(lat, lon, at(10, 15), reports)

        val res = TafLiftResolver.resolveLift(
            snapshot = snap,
            lat = lat,
            lon = lon,
            nowMs = at(10, 20),
            zone = zone,
            lookaheadHours = ActiveFogLift.STRATUS_LOOKAHEAD_HOURS,
            requireDaylight = true,
        )
        assertNotNull(res)
        assertEquals("KSJC", res!!.icaoId)
        assertEquals(at(12, 0), res.timeMs)

        // Newly issued 17:50Z TAF valid from 18:00Z (10:00 AM) also works at 9:55 AM via lead grace.
        val at955 = TafLiftResolver.resolveLift(
            snapshot = snap.copy(fetchedAtMs = at(9, 52)),
            lat = lat,
            lon = lon,
            nowMs = at(9, 55),
            zone = zone,
            lookaheadHours = ActiveFogLift.STRATUS_LOOKAHEAD_HOURS,
            requireDaylight = true,
        )
        assertEquals(at(12, 0), at955?.timeMs)

        // TEMPO clear does NOT prematurely claim clearing; BECMG uses timeToMs.
        val tempoAndBecmg = TafReport(
            icaoId = "KSJC",
            latitude = 37.35938,
            longitude = -121.92444,
            issuedAtMs = at(9, 50),
            validFromMs = at(10, 0),
            validToMs = at(10, 0) + 86_400_000L,
            periods = listOf(
                TafPeriod(at(10, 0), at(12, 0), null, 2f, "BR", 500),
                TafPeriod(at(10, 0), at(11, 0), "TEMPO", 10f, null, null),
                TafPeriod(at(11, 0), at(13, 0), "BECMG", 10f, null, null),
            ),
        )
        val becmgRes = TafLiftResolver.resolveLift(
            snapshot = TafSnapshot(lat, lon, at(10, 5), listOf(tempoAndBecmg)),
            lat = lat,
            lon = lon,
            nowMs = at(10, 15),
            zone = zone,
            lookaheadHours = ActiveFogLift.STRATUS_LOOKAHEAD_HOURS,
            requireDaylight = true,
        )
        assertEquals(at(13, 0), becmgRes?.timeMs)
    }

    @Test
    fun `TafLiftResolver enforces distance, staleness, daylight, rain, and nearest-corroborating-airport guards`() {
        val ksjcAllDayLow = TafReport(
            icaoId = "KSJC",
            latitude = 37.35938,
            longitude = -121.92444,
            issuedAtMs = at(9, 50),
            validFromMs = at(10, 0),
            validToMs = at(10, 0) + 86_400_000L,
            periods = listOf(
                TafPeriod(at(10, 0), at(18, 0), null, 6f, null, 600),
            ),
        )
        val ksfoClears = (AviationWeatherApi.parseTafs(json, dec17LiveJson) as FetchOutcome.Success)
            .value.single { it.icaoId == "KSFO" }

        // Nearest corroborating KSJC stays low all day -> must NOT jump to farther KSFO.
        assertNull(
            TafLiftResolver.resolveLift(
                TafSnapshot(lat, lon, at(10, 5), listOf(ksjcAllDayLow, ksfoClears)),
                lat, lon, at(10, 20), zone, ActiveFogLift.STRATUS_LOOKAHEAD_HOURS, requireDaylight = true,
            ),
        )

        // If KSJC is clear (FEW250) while KSFO (32.8 km <= 35 km) corroborates low stratus, KSFO is used.
        val ksjcClear = ksjcAllDayLow.copy(periods = listOf(TafPeriod(at(10, 0), at(18, 0), null, 10f, null, null)))
        val ksfoFallback = TafLiftResolver.resolveLift(
            TafSnapshot(lat, lon, at(10, 5), listOf(ksjcClear, ksfoClears)),
            lat, lon, at(10, 20), zone, ActiveFogLift.STRATUS_LOOKAHEAD_HOURS, requireDaylight = true,
        )
        assertEquals("KSFO", ksfoFallback?.icaoId)
        assertEquals(at(12, 30), ksfoFallback?.timeMs)

        // Airport beyond 35 km (KLVK at ~39 km) is ignored even if foggy.
        val farAirport = ksfoClears.copy(icaoId = "KLVK", latitude = 37.69309, longitude = -121.81489)
        assertNull(
            TafLiftResolver.resolveLift(
                TafSnapshot(lat, lon, at(10, 5), listOf(farAirport)),
                lat, lon, at(10, 20), zone, ActiveFogLift.STRATUS_LOOKAHEAD_HOURS, requireDaylight = true,
            ),
        )

        // Stale snapshot (> 6 h old) returns null.
        assertNull(
            TafLiftResolver.resolveLift(
                TafSnapshot(lat, lon, at(3, 0), listOf(ksfoClears)),
                lat, lon, at(10, 20), zone, ActiveFogLift.STRATUS_LOOKAHEAD_HOURS, requireDaylight = true,
            ),
        )

        // Rainy low ceiling (-RA BKN006) does not corroborate fog.
        val rainyKsjc = ksjcAllDayLow.copy(
            periods = listOf(
                TafPeriod(at(10, 0), at(12, 0), null, 3f, "-RA BR", 600),
                TafPeriod(at(12, 0), at(18, 0), "FM", 10f, null, null),
            ),
        )
        assertNull(
            TafLiftResolver.resolveLift(
                TafSnapshot(lat, lon, at(10, 5), listOf(rainyKsjc)),
                lat, lon, at(10, 20), zone, ActiveFogLift.STRATUS_LOOKAHEAD_HOURS, requireDaylight = true,
            ),
        )
    }

    @Test
    fun `end to end Ktor MockEngine TafRefreshRunner fetches, paces, backs off, and feeds ActiveFogLift`() = runBlocking {
        var now = at(10, 20)
        var calls = 0
        var failNext = false
        val engine = MockEngine {
            calls++
            if (failNext) {
                respond("502 Bad Gateway", HttpStatusCode.BadGateway)
            } else {
                respond(dec17LiveJson, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        val api = AviationWeatherApi(HttpClient(engine), json)
        var stored: TafSnapshot? = null
        val store = object : TafStore {
            override fun read(): TafSnapshot? = stored
            override fun write(snapshot: TafSnapshot) { stored = snapshot }
        }
        val runner = TafRefreshRunner(api, store, clock = { now })

        fun metar(h: Int, m: Int, raw: String, station: String, km: Float): ObservationReading {
            val d = MetarDecoder.decode(raw)!!
            return ObservationReading(
                stationId = station, stationName = station, timestamp = at(h, m),
                temperature = (d.bestTemperatureCelsius ?: 10f) * 9f / 5f + 32f,
                condition = "", locationLat = lat, locationLon = lon, distanceKm = km,
                api = "NWS", isMetar = true, rawMetar = raw,
            )
        }

        val activeObs = listOf(
            metar(9, 35, "KNUQ 171735Z AUTO 00000KT 8SM OVC005 10/08 A3029 RMK AO2", "KNUQ", 3.8f),
            metar(9, 47, "KPAO 171747Z 00000KT 5SM BR BKN008 09/08 A3030", "KPAO", 6.1f),
            metar(9, 55, "KNUQ 171755Z AUTO 00000KT 7SM OVC004 10/08 A3029 RMK AO2", "KNUQ", 3.8f),
        )

        // First call fetches live TAFs and writes store.
        val first = runner.refreshIfDue(lat, lon, activeObs)
        assertTrue(first.updated)
        assertEquals(1, calls)
        assertNotNull(stored)

        // End-to-end ActiveFogLift for NWS with clear hourly forecast falls back to KSJC TAF -> "Fog lift 12p".
        val nwsClearHourly = listOf(
            HourlyForecast(at(10, 0), 54f, "Sunny", source = "NWS", cloudCover = 15, visibilityMi = 8f),
            HourlyForecast(at(11, 0), 56f, "Sunny", source = "NWS", cloudCover = 22, visibilityMi = 10f),
        )
        val lift = ActiveFogLift.resolve(activeObs, nwsClearHourly, "NWS", nowMs = now, zone = zone, tafSnapshot = store.read())
        assertNotNull(lift)
        assertEquals("KSJC", lift!!.stationId)
        assertEquals(at(12, 0), lift.timeMs)
        assertEquals("Fog lift 12p", ActiveFogLift.formatHeaderLabel(lift, fogWord = "Fog lift", fogStartWord = "Fog", zone = zone, use24HourClock = false, locale = Locale.US))

        // Within 45 min active window: no second HTTP call.
        now += 30 * 60_000L
        assertFalse(runner.refreshIfDue(lat, lon, activeObs).updated)
        assertEquals(1, calls)

        // Past 45 min while still active (with fresh obs): refreshes again, and failure backs off 15 min.
        now += 20 * 60_000L // +50 min from initial fetch
        failNext = true
        val freshActiveObs = activeObs.map { it.copy(timestamp = now - 5 * 60_000L) }
        assertFalse(runner.refreshIfDue(lat, lon, freshActiveObs).updated)
        assertEquals(2, calls)
        assertNotNull("failed fetch preserves previous snapshot", store.read())

        // Backoff suppresses retry 5 min later.
        now += 5 * 60_000L
        failNext = false
        assertFalse(runner.refreshIfDue(lat, lon, freshActiveObs).updated)
        assertEquals(2, calls)

        // After 15 min backoff expires, retry succeeds.
        now += 11 * 60_000L
        assertTrue(runner.refreshIfDue(lat, lon, freshActiveObs).updated)
        assertEquals(3, calls)

        // When clear (idle), does not refetch after 60 min (waits 3 h).
        now += 60 * 60_000L
        assertFalse(runner.refreshIfDue(lat, lon, emptyList()).updated)
        assertEquals(3, calls)
    }
}
