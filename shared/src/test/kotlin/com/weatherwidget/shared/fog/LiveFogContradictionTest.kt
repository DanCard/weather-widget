package com.weatherwidget.shared.fog

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.observations.MetarDecoder
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

@Category(ShortDuration::class)
class LiveFogContradictionTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val day = LocalDate.of(2026, 12, 16)

    private fun at(h: Int, m: Int = 0) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

    private fun metar(h: Int, m: Int, raw: String): ObservationReading {
        val decoded = MetarDecoder.decode(raw)!!
        return ObservationReading(
            stationId = "KNUQ",
            stationName = "KNUQ",
            timestamp = at(h, m),
            temperature = (decoded.bestTemperatureCelsius ?: 3f) * 9f / 5f + 32f,
            condition = "Clear",
            locationLat = 37.417,
            locationLon = -122.089,
            distanceKm = 3.8f,
            api = "NWS",
            isMetar = true,
            rawMetar = raw,
        )
    }

    private fun hour(source: String, h: Int, cond: String, visMi: Float): HourlyForecast =
        HourlyForecast(dateTime = at(h), temperature = 40f, condition = cond, source = source, visibilityMi = visMi)

    @Test
    fun `clear fresh METAR damps current-hour dense forecast strongly and moderate fog gently`() {
        val clearObs = listOf(metar(6, 15, "KNUQ 161415Z AUTO 00000KT 8SM CLR 03/03 A3016 RMK AO2"))

        // Open-Meteo 06:00 = 100 m (DENSE) while KNUQ is 8SM CLR -> 0.35x damping.
        val openMeteo = listOf(
            hour("OPEN_METEO", 6, "Light Fog", 0.0621f),
            hour("OPEN_METEO", 8, "Light Fog", 0.0f),
        )
        val omResult = LiveFogContradiction.evaluate(clearObs, openMeteo, "OPEN_METEO", nowMs = at(6, 40), zone = zone)
        assertEquals(LiveFogContradiction.DENSE_CONTRADICTION_DAMPING, omResult.alphaScale, 0.0001f)
        assertTrue(omResult.currentHourContradicted)
        assertTrue(omResult.observedClearNow)

        // NWS 06:00 = 0.49 mi (FOG) while KNUQ is 8SM CLR -> 0.65x damping.
        val nws = listOf(
            hour("NWS", 6, "Partly Sunny", 0.49f),
            hour("NWS", 8, "Partly Sunny", 0.24f),
        )
        val nwsResult = LiveFogContradiction.evaluate(clearObs, nws, "NWS", nowMs = at(6, 40), zone = zone)
        assertEquals(LiveFogContradiction.FOG_CONTRADICTION_DAMPING, nwsResult.alphaScale, 0.0001f)
        assertTrue(nwsResult.currentHourContradicted)
        assertTrue(nwsResult.observedClearNow)

        // Model that agrees skies are clear at 06:00 and only predicts dense fog at 08:00 -> no damping.
        val agreeing = listOf(
            hour("NWS", 6, "Clear", 8.0f),
            hour("NWS", 8, "Fog", 0.10f),
        )
        val agreeingResult = LiveFogContradiction.evaluate(clearObs, agreeing, "NWS", nowMs = at(6, 40), zone = zone)
        assertEquals(1f, agreeingResult.alphaScale, 0.0001f)
        assertFalse(agreeingResult.currentHourContradicted)
        assertTrue(agreeingResult.observedClearNow)
    }

    @Test
    fun `damping lifts immediately once station reports fog proper or when station is stale`() {
        val openMeteo = listOf(hour("OPEN_METEO", 6, "Light Fog", 0.0621f))

        // Station reports 1/2SM FG -> no damping, and reports observed fog in current hour.
        val foggyObs = listOf(metar(6, 15, "KNUQ 161415Z AUTO 00000KT 1/2SM FG OVC002 03/03 A3016 RMK AO2"))
        val foggyResult = LiveFogContradiction.evaluate(foggyObs, openMeteo, "OPEN_METEO", nowMs = at(6, 30), zone = zone)
        assertEquals(1f, foggyResult.alphaScale, 0.0001f)
        assertFalse(foggyResult.currentHourContradicted)
        assertFalse(foggyResult.observedClearNow)
        assertEquals(FogLevel.FOG, foggyResult.currentHourObservedFog?.first)

        // Stale station (> 75 min old) -> no damping.
        val staleObs = listOf(metar(4, 55, "KNUQ 161255Z AUTO 00000KT 8SM CLR 03/03 A3016 RMK AO2"))
        val staleResult = LiveFogContradiction.evaluate(staleObs, openMeteo, "OPEN_METEO", nowMs = at(6, 40), zone = zone)
        assertEquals(1f, staleResult.alphaScale, 0.0001f)
        assertFalse(staleResult.currentHourContradicted)
        assertFalse(staleResult.observedClearNow)
    }
}
