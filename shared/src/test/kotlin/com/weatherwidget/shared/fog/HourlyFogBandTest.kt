package com.weatherwidget.shared.fog

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.observations.MetarDecoder
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

@Category(ShortDuration::class)
class HourlyFogBandTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val day = LocalDate.of(2026, 12, 15)

    private fun at(h: Int, m: Int = 0) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

    private fun metar(h: Int, m: Int, raw: String): ObservationReading {
        val decoded = MetarDecoder.decode(raw)!!
        return ObservationReading(
            stationId = "KNUQ",
            stationName = "KNUQ",
            timestamp = at(h, m),
            temperature = (decoded.bestTemperatureCelsius ?: 9f) * 9f / 5f + 32f,
            condition = "Fog",
            locationLat = 37.417,
            locationLon = -122.089,
            distanceKm = 3.8f,
            api = "NWS",
            isMetar = true,
            rawMetar = raw,
        )
    }

    private fun hour(source: String, h: Int, cond: String, visMi: Float?): HourlyForecast =
        HourlyForecast(dateTime = at(h), temperature = 50f, condition = cond, source = source, visibilityMi = visMi)

    @Test
    fun `combines past observed FOG and DENSE METARs with future displayed-source FOG and skips light mist`() {
        val obs = listOf(
            // 05:35 is 2 1/2SM BR (LIGHT mist > 1 SM) -> excluded
            metar(5, 35, "KNUQ 151335Z AUTO 00000KT 2 1/2SM BR CLR 07/07 A3013 RMK AO2"),
            // 06:35 is 1/2SM (FOG <= 1 SM) -> included for 06:00
            metar(6, 35, "KNUQ 151435Z AUTO 00000KT 1/2SM BR OVC003 09/09 A3021 RMK AO2"),
            // 07:35 + 07:55 confirmed: 07:55 is M1/4SM (DENSE, 200 m) -> included for 07:00
            metar(7, 35, "KNUQ 151535Z AUTO 00000KT 1/4SM FG OVC003 10/09 A3021 RMK AO2"),
            metar(7, 55, "KNUQ 151555Z AUTO 36006KT M1/4SM FG OVC002 09/09 A3023 RMK AO2"),
        )
        val hourly = listOf(
            // Current & future: 08:00 DENSE (0.12), 09:00 DENSE (0.06), 10:00 FOG (0.50 -> included), 11:00 clear
            hour("OPEN_METEO", 8, "Light Fog", 0.12f),
            hour("OPEN_METEO", 9, "Light Fog", 0.0621f),
            hour("OPEN_METEO", 10, "Light Fog", 0.50f),
            hour("OPEN_METEO", 11, "Overcast", 7.6f),
            // Another source's dense fog at 12:00 must never leak in
            hour("TOMORROW_IO", 12, "Fog", 0.05f),
        )
        val spans = HourlyFogBand.spans(
            hourly = hourly,
            observations = obs,
            displaySourceId = "OPEN_METEO",
            windowStartMs = at(4),
            windowEndMs = at(15),
            nowMs = at(8, 30),
            zone = zone,
        )
        assertEquals(1, spans.size)
        val span = spans.single()
        assertEquals(at(6), span.startMs) // 05:00 light mist excluded; 06:00 1/2SM FOG included
        assertEquals(at(11), span.endMs)
        assertEquals(0.0621f, span.minVisibilityMi, 0.0001f)
        assertEquals(5, span.samples.size)
    }

    @Test
    fun `active observed dense fog continues past 9am through NWS patchy fog lift hour and through now when source misses fog`() {
        // Mirrors live Mountain View Pixel 7 Pro 2026-12-15 at 09:17: KNUQ 07:55 M1/4SM & 08:55 1/4SM,
        // NWS 09:00-10:00 Patchy Fog -> 11:00 Mostly Sunny.
        val obs = listOf(
            metar(7, 55, "KNUQ 151555Z AUTO 36006KT M1/4SM FG OVC002 09/09 A3023 RMK AO2"),
            metar(8, 55, "KNUQ 151655Z AUTO VRB03KT 1/4SM FG OVC003 10/10 A3024 RMK AO2"),
        )
        val nwsHourly = listOf(
            hour("NWS", 8, "Areas Of Fog", 6f),
            hour("NWS", 9, "Patchy Fog", 6f),
            hour("NWS", 10, "Patchy Fog", 6f),
            hour("NWS", 11, "Mostly Sunny", 10f),
        )
        val nwsSpans = HourlyFogBand.spans(
            hourly = nwsHourly,
            observations = obs,
            displaySourceId = "NWS",
            windowStartMs = at(7),
            windowEndMs = at(12),
            nowMs = at(9, 17),
            zone = zone,
        )
        assertEquals(1, nwsSpans.size)
        assertEquals(at(7), nwsSpans.single().startMs)
        assertEquals(at(11), nwsSpans.single().endMs)

        // When displayed source forecasts no fog at all (Google Weather), observed dense fog still reaches Now (09:17).
        val googleHourly = listOf(
            hour("GOOGLE_WEATHER", 9, "Mostly Cloudy", 10f),
            hour("GOOGLE_WEATHER", 10, "Mostly Cloudy", 10f),
            hour("GOOGLE_WEATHER", 11, "Partly Cloudy", 10f),
        )
        val googleSpans = HourlyFogBand.spans(
            hourly = googleHourly,
            observations = obs,
            displaySourceId = "GOOGLE_WEATHER",
            windowStartMs = at(7),
            windowEndMs = at(12),
            nowMs = at(9, 17),
            zone = zone,
        )
        assertEquals(1, googleSpans.size)
        assertEquals(at(7), googleSpans.single().startMs)
        assertEquals(at(9, 17), googleSpans.single().endMs)

        // Fold 4 hysteresis: once 09:15 ticks up to 1/2SM FG, at 10:05 the active run still bridges
        // 07:00..11:00 with no hole at 09:00.
        val obsWithHalfSm = obs + metar(9, 15, "KNUQ 151715Z AUTO 00000KT 1/2SM FG OVC003 10/10 A3024 RMK AO2")
        val bridged = HourlyFogBand.spans(
            hourly = nwsHourly,
            observations = obsWithHalfSm,
            displaySourceId = "NWS",
            windowStartMs = at(7),
            windowEndMs = at(12),
            nowMs = at(10, 5),
            zone = zone,
        )
        assertEquals(1, bridged.size)
        assertEquals(at(7), bridged.single().startMs)
        assertEquals(at(11), bridged.single().endMs)
    }

    @Test
    fun `planned ovals scale both opacity and height across 1 SM, 200 m, 100 m, and 30 m`() {
        val xAt: (Long) -> Float = { ms -> ((ms - at(6)) / 3_600_000f) * 40f }
        fun combinedAlpha(ovals: List<HourlyFogBand.Oval>) =
            1f - ovals.fold(1f) { clear, o -> clear * (1f - (o.argb ushr 24) / 255f) }

        val o1mi = HourlyFogBand.plan(listOf(HourlyFogBand.Span(at(7), at(10), FogOpacity.FOG_BOUNDARY_MI)), xAt, graphBottom = 200f, graphHeight = 160f, hourWidthPx = 40f)
        val o200 = HourlyFogBand.plan(listOf(HourlyFogBand.Span(at(7), at(10), FogOpacity.FOG_200M_MI)), xAt, graphBottom = 200f, graphHeight = 160f, hourWidthPx = 40f)
        val o100 = HourlyFogBand.plan(listOf(HourlyFogBand.Span(at(7), at(10), FogOpacity.FOG_100M_MI)), xAt, graphBottom = 200f, graphHeight = 160f, hourWidthPx = 40f)
        val o30 = HourlyFogBand.plan(listOf(HourlyFogBand.Span(at(7), at(10), FogOpacity.PEASOUP_30M_MI)), xAt, graphBottom = 200f, graphHeight = 160f, hourWidthPx = 40f)

        assertEquals(0.42f, combinedAlpha(o1mi), 0.008f)
        assertEquals(0.65f, combinedAlpha(o200), 0.008f)
        assertEquals(0.78f, combinedAlpha(o100), 0.008f)
        assertEquals(0.90f, combinedAlpha(o30), 0.006f)

        // Height grows monotonically with optical density: 1 SM (10%) < 200 m (22%) < 100 m (26%) < 30 m (32%).
        assertEquals(HourlyFogBand.FOG_MIN_HEIGHT_FRACTION, HourlyFogBand.bandHeightFraction(FogOpacity.FOG_BOUNDARY_MI), 0.001f)
        assertEquals(HourlyFogBand.FOG_200M_HEIGHT_FRACTION, HourlyFogBand.bandHeightFraction(FogOpacity.FOG_200M_MI), 0.001f)
        assertEquals(HourlyFogBand.BAND_HEIGHT_FRACTION, HourlyFogBand.bandHeightFraction(FogOpacity.FOG_100M_MI), 0.001f)
        assertEquals(HourlyFogBand.PEASOUP_HEIGHT_FRACTION, HourlyFogBand.bandHeightFraction(FogOpacity.PEASOUP_30M_MI), 0.001f)
        assertTrue(200f - o1mi.first().top < 200f - o200.first().top)
        assertTrue(200f - o200.first().top < 200f - o100.first().top)
        assertTrue(200f - o100.first().top < 200f - o30.first().top)
        assertEquals(160f * HourlyFogBand.PEASOUP_HEIGHT_FRACTION, 200f - o30.first().top, 0.01f)

        val outer = o30.first()
        assertEquals(200f, (outer.top + outer.bottom) / 2f, 0.01f)
        assertEquals(xAt(at(7)), outer.left, 0.01f)
        assertEquals(xAt(at(10)), outer.right, 0.01f)
        assertTrue(o30.last().top > outer.top)
        assertTrue(o30.last().left > outer.left && o30.last().right < outer.right)
    }

    @Test
    fun `progressive tier stacking swells denser peak hour taller and richer without seams`() {
        val xAt: (Long) -> Float = { ms -> ((ms - at(6)) / 3_600_000f) * 40f }
        // 07:00 = 100 m, 08:00 = 0 m (pea-soup peak), 09:00 = 100 m.
        val span = HourlyFogBand.Span(
            startMs = at(7),
            endMs = at(10),
            minVisibilityMi = 0f,
            samples = listOf(
                HourlyFogBand.HourSample(at(7), at(8), FogOpacity.FOG_100M_MI),
                HourlyFogBand.HourSample(at(8), at(9), 0f),
                HourlyFogBand.HourSample(at(9), at(10), FogOpacity.FOG_100M_MI),
            ),
        )
        val ovals = HourlyFogBand.plan(listOf(span), xAt, graphBottom = 200f, graphHeight = 160f, hourWidthPx = 40f)
        fun alphaAtX(x: Float): Float =
            1f - ovals.filter { x in it.left..it.right }.fold(1f) { clear, o -> clear * (1f - (o.argb ushr 24) / 255f) }
        fun maxHeightAtX(x: Float): Float =
            ovals.filter { x in it.left..it.right }.maxOf { 200f - it.top }

        val shoulderX = xAt(at(7, 30))
        val peakX = xAt(at(8, 30))
        assertEquals(0.78f, alphaAtX(shoulderX), 0.01f)
        assertEquals(0.90f, alphaAtX(peakX), 0.01f)
        assertEquals(160f * HourlyFogBand.BAND_HEIGHT_FRACTION, maxHeightAtX(shoulderX), 0.05f)
        assertEquals(160f * HourlyFogBand.PEASOUP_HEIGHT_FRACTION, maxHeightAtX(peakX), 0.05f)
    }

    @Test
    fun `fresh clear METAR suppresses busted current hour, damps contiguous run, and leaves tomorrow undamped`() {
        val dec16 = LocalDate.of(2026, 12, 16)
        val dec17 = dec16.plusDays(1)
        fun t(d: LocalDate, h: Int, m: Int = 0) = d.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

        val clearObs = listOf(
            ObservationReading(
                stationId = "KNUQ", stationName = "KNUQ", timestamp = t(dec16, 6, 15),
                temperature = 37.4f, condition = "Clear", locationLat = 37.417, locationLon = -122.089,
                distanceKm = 3.8f, api = "NWS", isMetar = true,
                rawMetar = "KNUQ 161415Z AUTO 00000KT 8SM CLR 03/03 A3016 RMK AO2",
            ),
        )
        val omHourly = listOf(
            HourlyForecast(t(dec16, 6), 39.3f, "Light Fog", source = "OPEN_METEO", visibilityMi = 0.0621f),
            HourlyForecast(t(dec16, 7), 39.4f, "Light Fog", source = "OPEN_METEO", visibilityMi = 0.0621f),
            HourlyForecast(t(dec16, 8), 40.1f, "Light Fog", source = "OPEN_METEO", visibilityMi = 0.0f),
            HourlyForecast(t(dec16, 9), 41.6f, "Light Fog", source = "OPEN_METEO", visibilityMi = 0.0621f),
            HourlyForecast(t(dec16, 11), 48.3f, "Overcast", source = "OPEN_METEO", visibilityMi = 7.58f),
            // Tomorrow's independent fog event must stay at full 1.0x!
            HourlyForecast(t(dec17, 6), 40f, "Light Fog", source = "OPEN_METEO", visibilityMi = 0.0621f),
            HourlyForecast(t(dec17, 7), 41f, "Light Fog", source = "OPEN_METEO", visibilityMi = 0.0621f),
        )
        val spans = HourlyFogBand.spans(
            hourly = omHourly,
            observations = clearObs,
            displaySourceId = "OPEN_METEO",
            windowStartMs = t(dec16, 4),
            windowEndMs = t(dec17, 10),
            nowMs = t(dec16, 6, 40),
            zone = zone,
        )
        assertEquals(2, spans.size)
        val todaySpan = spans[0]
        // 06:00 suppressed under the pink now dot; damped contiguous run starts at 07:00.
        assertEquals(t(dec16, 7), todaySpan.startMs)
        assertEquals(t(dec16, 10), todaySpan.endMs)
        assertEquals(LiveFogContradiction.DENSE_CONTRADICTION_DAMPING, todaySpan.alphaScale, 0.0001f)
        assertTrue(todaySpan.samples.all { it.alphaScale == LiveFogContradiction.DENSE_CONTRADICTION_DAMPING })

        val tomorrowSpan = spans[1]
        assertEquals(t(dec17, 6), tomorrowSpan.startMs)
        assertEquals(1f, tomorrowSpan.alphaScale, 0.0001f)
    }
}
