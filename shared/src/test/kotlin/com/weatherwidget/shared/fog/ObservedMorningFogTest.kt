package com.weatherwidget.shared.fog

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.observations.MetarDecoder
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

/**
 * Observed fog from real METARs (plans/261111-daily-bar-morning-fog.md). The fixtures are the reports
 * stored on 2026-11-09 and 2026-11-11 for KNUQ (Moffett, 2–4 km), KPAO and KSFO.
 */
@Category(ShortDuration::class)
class ObservedMorningFogTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val nov11 = LocalDate.of(2026, 11, 11)
    private val nov9 = LocalDate.of(2026, 11, 9)

    private fun at(day: LocalDate, h: Int, m: Int) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

    /** Read long after the day: only confirmed fog reports count, none is still active. */
    private fun settled(day: LocalDate) = day.plusDays(1).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    private fun metar(
        station: String,
        day: LocalDate,
        h: Int,
        m: Int,
        raw: String,
        km: Float = 3.8f,
    ): ObservationReading {
        val report = MetarDecoder.decode(raw)!!
        val tempF = report.bestTemperatureCelsius!! * 9f / 5f + 32f
        return ObservationReading(
            stationId = station, stationName = station, timestamp = at(day, h, m), temperature = tempF,
            condition = "", locationLat = 37.4, locationLon = -122.0, distanceKm = km, api = "NWS",
            isMetar = true, rawMetar = raw,
        )
    }

    // --- decoder ---

    @Test
    fun `decoder reads visibility, present weather and wind`() {
        val knuq = MetarDecoder.decode("METAR KNUQ 111315Z AUTO 00000KT 3SM BR SCT002 BKN007 11/10 A3008 RMK AO2")!!
        assertEquals(3f, knuq.visibilityStatuteMiles!!, 0f)
        assertEquals(listOf("BR"), knuq.presentWeather)
        assertEquals(0, knuq.windSpeedKt)

        val ksfo = MetarDecoder.decode("SPECI KSFO 111410Z 21005KT 1/4SM R28R/2000V2400FT FG VV002 13/12 A3008 RMK AO2 T01280122 \$")!!
        assertEquals(0.25f, ksfo.visibilityStatuteMiles!!, 0f)
        assertEquals(listOf("FG"), ksfo.presentWeather)
        assertEquals(5, ksfo.windSpeedKt)
        assertEquals(12.8f, ksfo.bestTemperatureCelsius!!, 0.01f)
        assertEquals(12.2f, ksfo.bestDewpointCelsius!!, 0.01f)

        val below = MetarDecoder.decode("METAR KNUQ 091355Z AUTO 00000KT M1/4SM FG OVC002 12/11 A3009 RMK AO2")!!
        assertEquals(0.125f, below.visibilityStatuteMiles!!, 0f)

        val mixed = MetarDecoder.decode("SPECI KSFO 111348Z 18005KT 1 1/2SM R28R/3500VP6000FT BR OVC002 13/13 A3008 RMK AO2 VIS NW 3/4")!!
        assertEquals(1.5f, mixed.visibilityStatuteMiles!!, 0f)

        val gust = MetarDecoder.decode("METAR KSJC 111853Z VRB04G15KT 10SM CLR 20/09 A3007")!!
        assertEquals(4, gust.windSpeedKt)
        assertEquals(10f, gust.visibilityStatuteMiles!!, 0f)
        assertTrue(gust.presentWeather.isEmpty())
    }

    // --- the two station rules ---

    @Test
    fun `station flag counts at any visibility`() {
        val mist6 = MetarDecoder.decode("METAR KNUQ 111335Z AUTO 00000KT 6SM BR BKN002 BKN007 11/10 A3008 RMK AO2")!!
        assertEquals(FogLevel.LIGHT, ObservedMorningFog.metarFog(mist6)!!.first)
        val dense = MetarDecoder.decode("METAR KNUQ 091355Z AUTO 00000KT M1/4SM FG OVC002 12/11 A3009 RMK AO2")!!
        assertEquals(FogLevel.DENSE, ObservedMorningFog.metarFog(dense)!!.first)
        val fog = MetarDecoder.decode("SPECI KSFO 111410Z 21005KT 1/4SM FG VV002 13/12 A3008 RMK AO2 T01280122")!!
        assertEquals(FogLevel.FOG, ObservedMorningFog.metarFog(fog)!!.first)
        // KPAO 06:47: fog visibility, sky obscured, but no FG written.
        val kpao = MetarDecoder.decode("KPAO 111447Z 00000KT 1/16SM VV001 12/12 A3019")!!
        assertEquals(FogLevel.DENSE, ObservedMorningFog.metarFog(kpao)!!.first)
        // Heavy rain cutting visibility is not fog.
        val rain = MetarDecoder.decode("METAR KSFO 141656Z 18020KT 1/2SM +RA OVC008 13/12 A2990")!!
        assertNull(ObservedMorningFog.metarFog(rain))
        // KNUQ 06:55: mist at 3/4 SM with overcast at 200 ft is fog.
        val knuq = MetarDecoder.decode("METAR KNUQ 111455Z AUTO 00000KT 3/4SM BR OVC002 10/10 A3009 RMK AO2")!!
        assertEquals(FogLevel.FOG, ObservedMorningFog.metarFog(knuq)!!.first)
    }

    @Test
    fun `saturation counts only with calm wind and a sign of condensation`() {
        // 06:15, the user saw heavy fog: 10/10, calm, 7 SM with cloud at 200 ft, no BR.
        val condensing = MetarDecoder.decode("METAR KNUQ 111415Z AUTO 00000KT 7SM FEW002 FEW006 10/10 A3008 RMK AO2")!!
        assertEquals(FogLevel.HINT, ObservedMorningFog.metarFog(condensing)!!.first)
        // 00:15, a clear night: saturated and calm, but 10 SM and no cloud (side-agent note, user 2026-11-11).
        val clearNight = MetarDecoder.decode("METAR KNUQ 110815Z AUTO 00000KT 10SM CLR 13/13 A3013 RMK AO2")!!
        assertNull(ObservedMorningFog.metarFog(clearNight))
        // 01:15: saturated, 10 SM, cloud at 3,800 ft — still no condensation at the ground.
        val highCloud = MetarDecoder.decode("METAR KNUQ 110915Z AUTO 00000KT 10SM FEW038 12/12 A3013 RMK AO2")!!
        assertNull(ObservedMorningFog.metarFog(highCloud))
        // Precise tenths that differ: KSJC 10.6/8.9 is not saturated though both round near.
        val sjc = MetarDecoder.decode("SPECI KSJC 111431Z 00000KT 7SM FEW003 11/09 A3008 RMK AO2 T01060089")!!
        assertNull(ObservedMorningFog.metarFog(sjc))
        // Wind mixes it away.
        val windy = MetarDecoder.decode("METAR KNUQ 111415Z AUTO 31012KT 7SM FEW002 10/10 A3008 RMK AO2")!!
        assertNull(ObservedMorningFog.metarFog(windy))
    }

    // --- whole mornings ---

    @Test
    fun `nov 9 KNUQ dense fog ends between the last mist and the first clear report`() {
        val day = nov9
        val readings = listOf(
            metar("KNUQ", day, 4, 55, "METAR KNUQ 091255Z AUTO 00000KT 10SM CLR 11/09 A3009 RMK AO2"),
            metar("KNUQ", day, 5, 35, "METAR KNUQ 091335Z AUTO 00000KT 3SM BR OVC004 12/11 A3009 RMK AO2"),
            metar("KNUQ", day, 5, 55, "METAR KNUQ 091355Z AUTO 00000KT M1/4SM FG OVC002 12/11 A3009 RMK AO2"),
            metar("KNUQ", day, 8, 35, "METAR KNUQ 091635Z AUTO 00000KT 1/2SM BR OVC003 13/13 A3013 RMK AO2"),
            metar("KNUQ", day, 9, 15, "METAR KNUQ 091715Z AUTO 00000KT 1/4SM FG OVC003 13/13 A3013 RMK AO2"),
            metar("KNUQ", day, 9, 35, "METAR KNUQ 091735Z AUTO 00000KT 2 1/2SM BR OVC003 13/13 A3013 RMK AO2"),
            metar("KNUQ", day, 9, 55, "METAR KNUQ 091755Z AUTO 00000KT 5SM BR BKN004 14/14 A3013 RMK AO2"),
            // 20 minutes after the last mist: saturated and calm with cloud at 400 ft — a hint, which must
            // not prolong a morning of real fog (user: "Fog only lasted till around 10 am").
            metar("KNUQ", day, 10, 15, "METAR KNUQ 091815Z AUTO 00000KT 8SM FEW004 15/15 A3012 RMK AO2"),
            metar("KNUQ", day, 10, 35, "METAR KNUQ 091835Z AUTO 00000KT 10SM CLR 17/13 A3012 RMK AO2"),
            // Farther KPAO still foggy after 10: KNUQ reported that hour and is nearer, so it stands.
            metar("KPAO", day, 10, 18, "KPAO 091818Z 00000KT 5SM FG SKC 14/14 A3013", km = 6f),
        )
        val fog = ObservedMorningFog.forDate(readings, day, zone, settled(day))!!
        println("nov9 fog=$fog")
        assertEquals(FogLevel.DENSE, fog.level)
        assertEquals(0.125f, fog.visibilityMi!!, 0f)
        // The fog proper ended at 09:15 (¼ SM FG, 13 °C); 09:35's 2½ SM mist (13 °C) is the first report
        // below it, so the top is 55.4 °F. Trailing mist set it to 58.1 °F (midway 09:55 / 10:15) — half
        // the bar for a few hours of fog (plans/261111-fog-height-dense-top-bottom-weighted.md). Before
        // that, the hint at 10:15 carried it to 10:35's 62.6 °F.
        assertEquals(55.4f, fog.topTempF!!, 0.01f)
        // Fog to 09:15, well after sunrise: full size.
        assertFalse(fog.predawn)

        // The same station with only its 05:55 fog: gone before the ~06:40 sunrise, so petite.
        val dawnOnly = readings.filter { it.timestamp <= at(day, 5, 55) } +
            metar("KNUQ", day, 6, 55, "METAR KNUQ 091455Z AUTO 00000KT 10SM CLR 12/09 A3009 RMK AO2")
        val dawnFog = ObservedMorningFog.forDate(dawnOnly, day, zone, settled(day))!!
        println("nov9 dawn-only fog=$dawnFog")
        assertEquals(FogLevel.DENSE, dawnFog.level)
        assertTrue(dawnFog.predawn)
    }

    @Test
    fun `mist-only morning is measured by its mist, and mist before the fog does not matter`() {
        val day = nov9
        val mistOnly = listOf(
            metar("KNUQ", day, 5, 35, "METAR KNUQ 091335Z AUTO 00000KT 3SM BR OVC004 12/11 A3009 RMK AO2"),
            metar("KNUQ", day, 9, 35, "METAR KNUQ 091735Z AUTO 00000KT 2 1/2SM BR OVC003 13/13 A3013 RMK AO2"),
            metar("KNUQ", day, 9, 55, "METAR KNUQ 091755Z AUTO 00000KT 5SM BR BKN004 14/14 A3013 RMK AO2"),
            metar("KNUQ", day, 10, 35, "METAR KNUQ 091835Z AUTO 00000KT 10SM CLR 17/13 A3012 RMK AO2"),
        )
        val mist = ObservedMorningFog.forDate(mistOnly, day, zone, settled(day))!!
        println("mist-only fog=$mist")
        assertEquals(FogLevel.LIGHT, mist.level)
        // Midway 09:55 mist (14 °C = 57.2 °F) and 10:35 clear (17 °C = 62.6 °F): mist is all there was.
        assertEquals(59.9f, mist.topTempF!!, 0.01f)

        // Mist then fog: the fog's end sets the top, and the mist still sets nothing above it.
        val mistThenFog = mistOnly.take(1) + listOf(
            metar("KNUQ", day, 6, 55, "METAR KNUQ 091455Z AUTO 00000KT M1/4SM FG OVC002 12/11 A3009 RMK AO2"),
        ) + mistOnly.drop(1)
        val fog = ObservedMorningFog.forDate(mistThenFog, day, zone, settled(day))!!
        println("mist-then-fog fog=$fog")
        assertEquals(FogLevel.DENSE, fog.level)
        assertEquals(0.125f, fog.visibilityMi!!, 0f)
        // Midway 06:55 FG (12 °C) and 09:35 mist (13 °C) = 54.5 °F.
        assertEquals(54.5f, fog.topTempF!!, 0.01f)
    }

    @Test
    fun `nov 11 KNUQ mist plus saturation, nothing on the clear night hours`() {
        val day = nov11
        val readings = listOf(
            metar("KNUQ", day, 0, 15, "METAR KNUQ 110815Z AUTO 00000KT 10SM CLR 13/13 A3013 RMK AO2"),
            metar("KNUQ", day, 1, 15, "METAR KNUQ 110915Z AUTO 00000KT 10SM FEW038 12/12 A3013 RMK AO2"),
            metar("KNUQ", day, 4, 55, "METAR KNUQ 111255Z AUTO 26003KT 9SM CLR 11/10 A3008 RMK AO2"),
            metar("KNUQ", day, 5, 15, "METAR KNUQ 111315Z AUTO 00000KT 3SM BR SCT002 BKN007 11/10 A3008 RMK AO2"),
            metar("KNUQ", day, 5, 35, "METAR KNUQ 111335Z AUTO 00000KT 6SM BR BKN002 BKN007 11/10 A3008 RMK AO2"),
            metar("KNUQ", day, 6, 15, "METAR KNUQ 111415Z AUTO 00000KT 7SM FEW002 FEW006 10/10 A3008 RMK AO2"),
            metar("KNUQ", day, 6, 35, "METAR KNUQ 111435Z AUTO 00000KT 6SM BR SCT002 10/10 A3008 RMK AO2"),
        )
        // Read live at 06:40: 06:35's mist follows a hint, not fog, so it counts only while it is active.
        val fog = ObservedMorningFog.forDate(readings, day, zone, at(day, 6, 40))!!
        println("nov11 fog=$fog")
        assertEquals(FogLevel.LIGHT, fog.level)
        assertEquals(3f, fog.visibilityMi!!, 0f)
        // Still foggy at the latest report: the top is its temperature (10 °C).
        assertEquals(50f, fog.topTempF!!, 0.01f)

        // The clear night alone is not fog.
        assertEquals(MorningFog.NONE, ObservedMorningFog.forDate(readings.take(2), day, zone, settled(day)))
    }

    @Test
    fun `saturation alone is a hint, and rows that cannot speak to fog are skipped`() {
        val day = nov11
        val hint = ObservedMorningFog.forDate(
            listOf(
                metar("KNUQ", day, 6, 15, "METAR KNUQ 111415Z AUTO 00000KT 7SM FEW002 FEW006 10/10 A3008 RMK AO2"),
                metar("KNUQ", day, 7, 15, "METAR KNUQ 111515Z AUTO 00000KT 10SM CLR 12/10 A3008 RMK AO2"),
            ),
            day, zone, settled(day),
        )!!
        assertEquals(FogLevel.HINT, hint.level)
        assertEquals(0f, FogOpacity.alpha(hint), 0f) // a hint draws nothing (user 2026-11-30)

        // A conditionless personal station 1 km away does not displace KNUQ, and alone says nothing.
        val cwop = ObservationReading(
            stationId = "AW020", stationName = "AW020", timestamp = at(day, 5, 20), temperature = 51f,
            condition = "", locationLat = 37.4, locationLon = -122.0, distanceKm = 1f, api = "NWS",
        )
        assertNull(ObservedMorningFog.forDate(listOf(cwop), day, zone, settled(day)))
        val withKnuq = ObservedMorningFog.forDate(
            listOf(cwop, metar("KNUQ", day, 5, 15, "METAR KNUQ 111315Z AUTO 00000KT 3SM BR SCT002 BKN007 11/10 A3008 RMK AO2")),
            // 5 minutes after KNUQ's lone mist: still its latest report, so it counts.
            day, zone, at(day, 5, 20),
        )
        assertNotNull(withKnuq)
        assertTrue(withKnuq!!.isFoggy)
    }

    @Test
    fun `model analysis rows read their words`() {
        val day = nov11
        fun row(h: Int, condition: String) = ObservationReading(
            stationId = "TOMORROW_IO_5M_HISTORY", stationName = "", timestamp = at(day, h, 0), temperature = 53f + h * 0.2f,
            condition = condition, locationLat = 37.4, locationLon = -122.0, api = "TOMORROW_IO",
        )
        val fog = ObservedMorningFog.forDate(listOf(row(2, "Fog"), row(5, "Fog"), row(6, "Partly Cloudy")), day, zone, settled(day))!!
        assertEquals(FogLevel.FOG, fog.level)
        assertEquals(0.5f, fog.visibilityMi!!, 0f) // stand-in for the word
        assertEquals(((53f + 5 * 0.2f) + (53f + 6 * 0.2f)) / 2f, fog.topTempF!!, 0.01f)
        assertFalse(ObservedMorningFog.forDate(listOf(row(3, "Haze")), day, zone, settled(day))!!.isFoggy)
    }

    // --- an isolated report counts only while active (plans/261116-isolated-fog-report-counts-only-while-active.md) ---

    private val nov16 = LocalDate.of(2026, 11, 16)

    /** KNUQ, KPAO and KSJC on 2026-11-16 from 09:15, as stored; KNUQ 10:55 is the lone ¼ SM report. */
    private fun nov16Readings(): List<ObservationReading> {
        val day = nov16
        return listOf(
            metar("KNUQ", day, 9, 15, "KNUQ 161715Z AUTO 14004KT 7SM SCT007 BKN047 OVC055 13/12 A3012 RMK AO2"),
            metar("KNUQ", day, 9, 35, "KNUQ 161735Z AUTO 16003KT 6SM BR FEW007 SCT039 OVC070 13/12 A3012 RMK AO2"),
            metar("KNUQ", day, 9, 55, "KNUQ 161755Z AUTO 14003KT 7SM SCT007 BKN065 OVC095 13/12 A3012 RMK AO2"),
            metar("KNUQ", day, 10, 15, "KNUQ 161815Z AUTO 12004KT 8SM FEW007 FEW038 SCT095 13/12 A3012 RMK AO2"),
            metar("KNUQ", day, 10, 35, "KNUQ 161835Z AUTO 15006KT 8SM FEW044 14/12 A3012 RMK AO2"),
            metar("KPAO", day, 10, 47, "KPAO 161847Z 12008KT 10SM SCT015 BKN110 14/12 A3013", km = 6.1f),
            metar("KSJC", day, 10, 53, "KSJC 161853Z 16007KT 10SM FEW008 SCT040 SCT070 13/11 A3012 RMK AO2", km = 15.9f),
            metar("KNUQ", day, 10, 55, "KNUQ 161855Z AUTO 20003KT M1/4SM HZ VV000 15/12 A3012 RMK AO2"),
            metar("KNUQ", day, 11, 15, "KNUQ 161915Z AUTO 14004KT 10SM CLR 14/11 A3011 RMK AO2"),
        )
    }

    private fun spikeKeys(readings: List<ObservationReading>, nowMs: Long) =
        ObservedMorningFog.spikes(readings, nowMs).map { it.stationId to it.timestamp }.sortedBy { it.second }

    @Test
    fun `nov 16 lone KNUQ quarter-mile report draws dense fog only while it is active`() {
        val day = nov16
        val upTo1055 = nov16Readings().filter { it.timestamp <= at(day, 10, 55) }

        // 11:00: 10:55 is KNUQ's latest report, 5 minutes old — it counts (M1/4SM + VV000 refines to 30 m while active).
        val live = ObservedMorningFog.forDate(upTo1055, day, zone, at(day, 11, 0))!!
        println("nov16 live 11:00 fog=$live spikes=${spikeKeys(upTo1055, at(day, 11, 0))}")
        assertEquals(FogLevel.DENSE, live.level)
        assertEquals(ObservedMorningFog.VV000_VISIBILITY_MI, live.visibilityMi!!, 0f)

        // 11:15's 10 SM CLR arrives: the report is neither active nor confirmed, so it is gone. So is
        // 09:35's 6 SM BR between 7 SM reports.
        val all = nov16Readings()
        val after = ObservedMorningFog.forDate(all, day, zone, at(day, 11, 16))!!
        println("nov16 after 11:15 fog=$after spikes=${spikeKeys(all, at(day, 11, 16))}")
        assertFalse(after.isFoggy)
        assertEquals(listOf("KNUQ" to at(day, 9, 35), "KNUQ" to at(day, 10, 55)), spikeKeys(all, at(day, 11, 16)))

        // No new report, but 45 minutes have passed: expired. At 44 minutes it still counts.
        val expired = ObservedMorningFog.forDate(upTo1055, day, zone, at(day, 11, 40))!!
        println("nov16 expired 11:40 fog=$expired")
        assertFalse(expired.isFoggy)
        assertEquals(FogLevel.DENSE, ObservedMorningFog.forDate(upTo1055, day, zone, at(day, 11, 39))!!.level)
    }

    @Test
    fun `a dropped spike sets neither the level nor the top of real fog`() {
        val day = nov9
        val readings = listOf(
            metar("KNUQ", day, 5, 35, "METAR KNUQ 091335Z AUTO 00000KT 3SM BR OVC004 12/11 A3009 RMK AO2"),
            metar("KNUQ", day, 5, 55, "METAR KNUQ 091355Z AUTO 00000KT 2SM BR OVC002 12/11 A3009 RMK AO2"),
            metar("KNUQ", day, 6, 15, "METAR KNUQ 091415Z AUTO 00000KT 10SM CLR 13/10 A3009 RMK AO2"),
            // The 11-16 spike's report on this morning: it would raise the mist to dense and the top to 58 °F.
            metar("KNUQ", day, 10, 55, "KNUQ 091855Z AUTO 20003KT M1/4SM HZ VV000 15/12 A3012 RMK AO2"),
            metar("KNUQ", day, 11, 15, "KNUQ 091915Z AUTO 14004KT 10SM CLR 14/11 A3011 RMK AO2"),
        )
        val fog = ObservedMorningFog.forDate(readings, day, zone, settled(day))!!
        println("mist plus spike fog=$fog")
        assertEquals(FogLevel.LIGHT, fog.level)
        assertEquals(2f, fog.visibilityMi!!, 0f)
        // Midway 05:55 mist (12 °C = 53.6 °F) and 06:15 clear (13 °C = 55.4 °F).
        assertEquals(54.5f, fog.topTempF!!, 0.01f)
    }

    @Test
    fun `fog onset shows at once and stays once the next report confirms it`() {
        val day = nov11
        val first = listOf(
            metar("KPAO", day, 5, 47, "KPAO 111347Z 00000KT 10SM CLR 12/12 A3019", km = 6.1f),
            metar("KPAO", day, 6, 47, "KPAO 111447Z 00000KT 1/16SM VV001 12/12 A3019", km = 6.1f),
        )
        // 06:50: the lone first report is active.
        assertEquals(FogLevel.DENSE, ObservedMorningFog.forDate(first, day, zone, at(day, 6, 50))!!.level)
        // 07:47 confirms it; read the next day it still counts.
        val confirmed = first + metar("KPAO", day, 7, 47, "KPAO 111547Z 00000KT 1/8SM FG VV001 12/11 A3019", km = 6.1f)
        val fog = ObservedMorningFog.forDate(confirmed, day, zone, settled(day))!!
        println("onset confirmed fog=$fog")
        assertEquals(FogLevel.DENSE, fog.level)
        assertEquals(0.0625f, fog.visibilityMi!!, 0f)
        assertTrue(ObservedMorningFog.spikes(confirmed, settled(day)).isEmpty())
    }

    @Test
    fun `a duplicate row of a lone report does not confirm it`() {
        val day = nov16
        val spike = metar("KNUQ", day, 10, 55, "KNUQ 161855Z AUTO 20003KT M1/4SM HZ VV000 15/12 A3012 RMK AO2")
        val readings = listOf(
            metar("KNUQ", day, 10, 35, "KNUQ 161835Z AUTO 15006KT 8SM FEW044 14/12 A3012 RMK AO2"),
            spike,
            spike.copy(stationName = "Moffett"),
            metar("KNUQ", day, 11, 15, "KNUQ 161915Z AUTO 14004KT 10SM CLR 14/11 A3011 RMK AO2"),
        )
        assertFalse(ObservedMorningFog.forDate(readings, day, zone, settled(day))!!.isFoggy)
    }

    @Test
    fun `M1_4SM with VV001 and VV000 refines automated floor into 100 m and 30 m tiers`() {
        val day = LocalDate.of(2026, 12, 15)

        // Today's real KNUQ report: M1/4SM FG OVC002 stays at 200 m (0.125 mi).
        val ovc200 = listOf(
            metar("KNUQ", day, 7, 35, "KNUQ 151535Z AUTO 00000KT 1/4SM FG OVC003 10/09 A3021 RMK AO2"),
            metar("KNUQ", day, 7, 55, "KNUQ 151555Z AUTO 36006KT M1/4SM FG OVC002 09/09 A3023 RMK AO2"),
        )
        val fog200 = ObservedMorningFog.forDate(ovc200, day, zone, settled(day))!!
        assertEquals(FogLevel.DENSE, fog200.level)
        assertEquals(0.125f, fog200.visibilityMi!!, 0f)

        // M1/4SM + VV001 (100 ft obscured sky) refines to 100 m tier.
        val vv100 = listOf(
            metar("KNUQ", day, 7, 35, "KNUQ 151535Z AUTO 00000KT 1/4SM FG OVC002 09/09 A3021 RMK AO2"),
            metar("KNUQ", day, 7, 55, "KNUQ 151555Z AUTO 00000KT M1/4SM FG VV001 09/09 A3023 RMK AO2"),
        )
        val fog100 = ObservedMorningFog.forDate(vv100, day, zone, settled(day))!!
        assertEquals(FogLevel.DENSE, fog100.level)
        assertEquals(ObservedMorningFog.VV001_VISIBILITY_MI, fog100.visibilityMi!!, 0f)

        // M1/4SM + VV000 (0 ft obscured sky, confirmed by neighbor) refines to 30 m pea-soup tier.
        val vv30 = listOf(
            metar("KNUQ", day, 7, 35, "KNUQ 151535Z AUTO 00000KT M1/4SM FG VV001 09/09 A3021 RMK AO2"),
            metar("KNUQ", day, 7, 55, "KNUQ 151555Z AUTO 00000KT M1/4SM FG VV000 09/09 A3023 RMK AO2"),
        )
        val fog30 = ObservedMorningFog.forDate(vv30, day, zone, settled(day))!!
        assertEquals(FogLevel.DENSE, fog30.level)
        assertEquals(ObservedMorningFog.VV000_VISIBILITY_MI, fog30.visibilityMi!!, 0f)

        // M1/4SM + VV002 (200 ft) stays at 200 m; non-floor 1/4SM + VV001 keeps measured 0.25 mi; staffed 0SM passes through.
        val vv002 = MetarDecoder.decode("KNUQ 151555Z AUTO 00000KT M1/4SM FG VV002 09/09 A3023 RMK AO2")!!
        assertEquals(0.125f, ObservedMorningFog.metarFog(vv002)!!.second!!, 0f)
        val exactQuarterVv = MetarDecoder.decode("KSJC 151553Z 00000KT 1/4SM FG VV001 08/08 A3022 RMK AO2")!!
        assertEquals(0.25f, ObservedMorningFog.metarFog(exactQuarterVv)!!.second!!, 0f)
        val zeroSm = MetarDecoder.decode("KPAO 151530Z 00000KT 0SM FG VV000 09/09 A3022")!!
        assertEquals(0f, ObservedMorningFog.metarFog(zeroSm)!!.second!!, 0f)
    }

    // --- low-overcast + nearby-station corroboration (plans/261217-low-overcast-fog-corroboration-and-lift.md) ---

    @Test
    fun `dec 17 KNUQ low overcast corroborated by KPAO 5SM BR keeps light fog active and clears on break`() {
        val day = LocalDate.of(2026, 12, 17)
        val ongoing = listOf(
            metar("KNUQ", day, 7, 55, "KNUQ 171555Z AUTO 00000KT 7SM BKN007 OVC013 07/06 A3030 RMK AO2"),
            metar("KPAO", day, 7, 47, "KPAO 171547Z 00000KT 5SM BR BKN007 07/06 A3030", km = 6.1f),
            metar("KNUQ", day, 8, 15, "KNUQ 171615Z AUTO 00000KT 7SM OVC007 07/07 A3029 RMK AO2"),
            metar("KNUQ", day, 8, 35, "KNUQ 171635Z AUTO 00000KT 8SM OVC006 08/07 A3029 RMK AO2"),
            metar("KPAO", day, 8, 47, "KPAO 171647Z 00000KT 5SM BR OVC006 08/07 A3030", km = 6.1f),
            metar("KNUQ", day, 8, 55, "KNUQ 171655Z AUTO 00000KT 9SM OVC005 08/07 A3030 RMK AO2"),
            metar("KNUQ", day, 9, 35, "KNUQ 171735Z AUTO 00000KT 8SM OVC005 10/08 A3029 RMK AO2"),
            metar("KPAO", day, 9, 47, "KPAO 171747Z 00000KT 5SM BR BKN008 09/08 A3030", km = 6.1f),
            metar("KNUQ", day, 9, 55, "KNUQ 171755Z AUTO 00000KT 7SM OVC004 10/08 A3029 RMK AO2"),
        )
        val live = ObservedMorningFog.forDate(ongoing, day, zone, at(day, 10, 5))!!
        println("dec17 ongoing fog=$live")
        assertEquals(FogLevel.LIGHT, live.level)
        assertEquals(5f, live.visibilityMi!!, 0.01f)
        assertEquals(50f, live.topTempF!!, 0.01f)
        assertFalse(live.predawn)
        assertNull(live.clearedAtMs)

        // Once KNUQ breaks out to SCT020 at 12:15 (13 C = 55.4 F), fog records burn-off temp and clear time.
        val withClear = ongoing + metar("KNUQ", day, 12, 15, "KNUQ 172015Z AUTO 00000KT 10SM SCT020 13/08 A3026 RMK AO2")
        val cleared = ObservedMorningFog.forDate(withClear, day, zone, at(day, 12, 20))!!
        println("dec17 cleared fog=$cleared")
        assertEquals(FogLevel.LIGHT, cleared.level)
        assertEquals(at(day, 12, 15), cleared.clearedAtMs)
        assertEquals(52.7f, cleared.topTempF!!, 0.01f) // midway 50.0 F (09:55) and 55.4 F (12:15)
    }

    @Test
    fun `nearby dense fog under local low overcast is strictly capped at LIGHT mist`() {
        val day = LocalDate.of(2026, 12, 17)
        val readings = listOf(
            metar("KNUQ", day, 7, 55, "KNUQ 171555Z AUTO 00000KT 8SM OVC006 07/06 A3029 RMK AO2"),
            metar("KNUQ", day, 8, 15, "KNUQ 171615Z AUTO 00000KT 8SM OVC006 08/07 A3029 RMK AO2"),
            metar("KNUQ", day, 8, 35, "KNUQ 171635Z AUTO 00000KT 8SM OVC006 08/07 A3029 RMK AO2"),
            metar("KPAO", day, 7, 47, "KPAO 171547Z 00000KT 1/4SM FG OVC001 07/07 A3030", km = 6.1f),
            metar("KPAO", day, 8, 47, "KPAO 171647Z 00000KT 1/8SM FG OVC001 08/08 A3030", km = 6.1f),
        )
        val fog = ObservedMorningFog.forDate(readings, day, zone, settled(day))!!
        println("capped corroborated fog=$fog alpha=${FogOpacity.alpha(fog)}")
        assertEquals(FogLevel.LIGHT, fog.level)
        assertEquals(ObservedMorningFog.CORROBORATED_MIN_VIS_MI, fog.visibilityMi!!, 0f)
        assertTrue("must stay in soft mist opacity tier (< 0.40)", FogOpacity.alpha(fog) < FogOpacity.FOG_MIN_ALPHA)
    }

    @Test
    fun `dec 16 clear KNUQ does not corroborate KPAO dense fog, and distant or spike or rainy stations are ignored`() {
        val dec16 = LocalDate.of(2026, 12, 16)
        // Dec 16 real scenario: KNUQ CLR/FEW004/SCT004 while KPAO had 1/8SM FG -> no corroboration.
        val dec16Obs = listOf(
            metar("KNUQ", dec16, 8, 35, "KNUQ 161635Z AUTO 00000KT 8SM CLR 06/05 A3021 RMK AO2"),
            metar("KPAO", dec16, 8, 24, "KPAO 161624Z 23004KT 1SM FG BKN002 04/04 A3021", km = 6.1f),
            metar("KNUQ", dec16, 8, 55, "KNUQ 161655Z AUTO 00000KT 9SM SCT004 07/06 A3021 RMK AO2"),
            metar("KNUQ", dec16, 9, 35, "KNUQ 161735Z AUTO 00000KT 7SM FEW005 09/07 A3022 RMK AO2"),
            metar("KPAO", dec16, 9, 47, "KPAO 161747Z 23004KT 1/8SM FG BKN002 06/06 A3021", km = 6.1f),
            metar("KNUQ", dec16, 9, 55, "KNUQ 161755Z AUTO 00000KT 8SM CLR 10/07 A3022 RMK AO2"),
        )
        assertEquals(MorningFog.NONE, ObservedMorningFog.forDate(dec16Obs, dec16, zone, settled(dec16)))

        // Distant station (> 10 km, KSJC at 15.9 km) does not corroborate KNUQ OVC006.
        val distant = listOf(
            metar("KNUQ", dec16, 7, 55, "KNUQ 161555Z AUTO 00000KT 8SM OVC006 07/06 A3029 RMK AO2"),
            metar("KNUQ", dec16, 8, 35, "KNUQ 161635Z AUTO 00000KT 8SM OVC006 08/07 A3029 RMK AO2"),
            metar("KSJC", dec16, 7, 53, "KSJC 161553Z 00000KT 1/2SM FG OVC002 08/08 A3029", km = 15.9f),
            metar("KSJC", dec16, 8, 53, "KSJC 161653Z 00000KT 1/2SM FG OVC002 08/08 A3029", km = 15.9f),
        )
        assertEquals(MorningFog.NONE, ObservedMorningFog.forDate(distant, dec16, zone, settled(dec16)))

        // Expired isolated KPAO spike between clear KPAO reports does not corroborate KNUQ OVC006.
        val spikeNearby = listOf(
            metar("KNUQ", dec16, 7, 55, "KNUQ 161555Z AUTO 00000KT 8SM OVC006 07/06 A3029 RMK AO2"),
            metar("KNUQ", dec16, 8, 35, "KNUQ 161635Z AUTO 00000KT 8SM OVC006 08/07 A3029 RMK AO2"),
            metar("KNUQ", dec16, 9, 35, "KNUQ 161735Z AUTO 00000KT 8SM OVC006 09/07 A3029 RMK AO2"),
            metar("KPAO", dec16, 7, 47, "KPAO 161547Z 00000KT 10SM SKC 07/06 A3029", km = 6.1f),
            metar("KPAO", dec16, 8, 47, "KPAO 161647Z 00000KT 5SM BR OVC006 08/07 A3029", km = 6.1f),
            metar("KPAO", dec16, 9, 47, "KPAO 161747Z 00000KT 10SM SKC 09/07 A3029", km = 6.1f),
        )
        assertEquals(MorningFog.NONE, ObservedMorningFog.forDate(spikeNearby, dec16, zone, settled(dec16)))

        // Precipitating local low ceiling (-RA OVC004) never triggers fog fallback.
        val rainy = listOf(
            metar("KNUQ", dec16, 8, 15, "KNUQ 161615Z AUTO 18008KT 5SM -RA OVC004 10/09 A2995 RMK AO2"),
            metar("KNUQ", dec16, 8, 35, "KNUQ 161635Z AUTO 18008KT 5SM -RA OVC004 10/09 A2995 RMK AO2"),
            metar("KPAO", dec16, 8, 47, "KPAO 161647Z 18008KT 3SM -RA BR OVC004 10/09 A2995", km = 6.1f),
        )
        assertEquals(MorningFog.NONE, ObservedMorningFog.forDate(rainy, dec16, zone, settled(dec16)))
    }

    @Test
    fun `single-station very-low ceiling fallback requires confirmed OVC005 or lower with reduced visibility`() {
        val day = LocalDate.of(2026, 12, 17)
        // Confirmed 7-8SM OVC005/OVC004 with no KPAO present -> LIGHT mist (3..6 SM).
        val confirmed = listOf(
            metar("KNUQ", day, 9, 15, "KNUQ 171715Z AUTO 00000KT 8SM OVC005 09/07 A3030 RMK AO2"),
            metar("KNUQ", day, 9, 35, "KNUQ 171735Z AUTO 00000KT 7SM OVC004 10/08 A3029 RMK AO2"),
        )
        val fog = ObservedMorningFog.forDate(confirmed, day, zone, settled(day))!!
        assertEquals(FogLevel.LIGHT, fog.level)
        assertTrue("vis should be in 3..6 SM mist tier: ${fog.visibilityMi}", fog.visibilityMi!! in 3f..6f)

        // Lone unconfirmed 20-min blip between CLR reports is dropped once settled.
        val loneBlip = listOf(
            metar("KNUQ", day, 8, 55, "KNUQ 171655Z AUTO 00000KT 10SM CLR 08/06 A3030 RMK AO2"),
            metar("KNUQ", day, 9, 15, "KNUQ 171715Z AUTO 00000KT 8SM OVC005 09/07 A3030 RMK AO2"),
            metar("KNUQ", day, 9, 35, "KNUQ 171735Z AUTO 00000KT 10SM CLR 10/06 A3029 RMK AO2"),
        )
        assertEquals(MorningFog.NONE, ObservedMorningFog.forDate(loneBlip, day, zone, settled(day)))

        // 10SM OVC005 (full 10 SM visibility, no nearby BR) does not trigger Path B.
        val fullVis = listOf(
            metar("KNUQ", day, 9, 15, "KNUQ 171715Z AUTO 00000KT 10SM OVC005 09/07 A3030 RMK AO2"),
            metar("KNUQ", day, 9, 35, "KNUQ 171735Z AUTO 00000KT 10SM OVC005 10/07 A3029 RMK AO2"),
        )
        assertEquals(MorningFog.NONE, ObservedMorningFog.forDate(fullVis, day, zone, settled(day)))
    }

    @Test
    fun `trailing corroborated light mist does not raise earlier direct fog proper burn-off height`() {
        val day = LocalDate.of(2026, 12, 17)
        val readings = listOf(
            metar("KNUQ", day, 6, 35, "KNUQ 171435Z AUTO 00000KT 1/2SM FG OVC002 06/06 A3029 RMK AO2"),
            metar("KNUQ", day, 6, 55, "KNUQ 171455Z AUTO 00000KT 1/2SM FG OVC002 06/06 A3029 RMK AO2"),
            // Lifted to 8SM OVC005 at 10 C (50 F) while KPAO still has 5SM BR.
            metar("KNUQ", day, 8, 55, "KNUQ 171655Z AUTO 00000KT 8SM OVC005 10/08 A3030 RMK AO2"),
            metar("KPAO", day, 8, 47, "KPAO 171647Z 00000KT 5SM BR OVC006 09/08 A3030", km = 6.1f),
            metar("KNUQ", day, 10, 55, "KNUQ 171855Z AUTO 00000KT 10SM CLR 14/08 A3029 RMK AO2"),
        )
        val fog = ObservedMorningFog.forDate(readings, day, zone, settled(day))!!
        assertEquals(FogLevel.FOG, fog.level)
        // Midway 06:55 FG (6 C = 42.8 F) and 08:55 corroborated LIGHT (10 C = 50.0 F) = 46.4 F.
        assertEquals(46.4f, fog.topTempF!!, 0.01f)
    }
}
