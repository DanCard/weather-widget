package com.weatherwidget.shared.observations

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.actuals.TomorrowIoActuals
import com.weatherwidget.shared.observations.RainNow.Level
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.experimental.categories.Category
import com.weatherwidget.test.category.ShortDuration
import java.time.LocalDateTime
import java.time.ZoneId

/** plans/261115-header-rain-now-dots.md: station, radar and Tomorrow.io inputs to the header's rain-now dots. */
@Category(ShortDuration::class)
class RainNowTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private fun ms(h: Int, m: Int) = LocalDateTime.of(2026, 11, 15, h, m).atZone(zone).toInstant().toEpochMilli()
    private val now = ms(21, 0)

    private fun metar(
        station: String,
        at: Long,
        raw: String?,
        km: Float = 3.8f,
        condition: String = "",
        api: String = WeatherSource.NWS.id,
        type: StationType = StationType.OFFICIAL,
        qcFailed: Boolean = false,
        precipMm: Float? = null,
    ) = ObservationReading(
        stationId = station, stationName = station, timestamp = at, temperature = 55f, condition = condition,
        locationLat = 37.417, locationLon = -122.089, distanceKm = km, stationType = type, api = api,
        rawMetar = raw, isMetar = raw != null, qcFailed = qcFailed, precipAmountMm = precipMm,
    )

    private fun tomorrow(at: Long, condition: String) = ObservationReading(
        stationId = TomorrowIoActuals.FIVE_MINUTE_HISTORY_STATION_ID, stationName = "Tomorrow.io", timestamp = at,
        temperature = 55f, condition = condition, locationLat = 37.417, locationLon = -122.089, distanceKm = 0f,
        // Stored exactly like this on 2026-11-15: official, 0 km — the trap the station rule must avoid.
        stationType = StationType.OFFICIAL, api = WeatherSource.TOMORROW_IO.id,
    )

    private fun radar(at: Long, r: Int, g: Int, b: Int, a: Int = 255) = RadarNowSample(37.417, -122.089, at, r, g, b, a)

    private fun level(readings: List<ObservationReading>, radar: RadarNowSample? = null, source: String = "NWS", at: Long = now) =
        RainNow.resolve(readings, radar, source, at).level.also {
            println("RainNow ${RainNow.resolve(readings, radar, source, at).describe(at)}")
        }

    private fun knuq(wx: String) = "KNUQ 160455Z AUTO 33004KT 2SM $wx OVC008 12/12 A3008 RMK AO2"

    @Test
    fun `METAR groups classify by the strongest rain`() {
        fun lvl(wx: String) = RainNow.metarLevel(MetarDecoder.decode(knuq(wx))!!.presentWeather)
        // Intensity decides (plans/261203-light-rain-teardrops.md): light rain is the light level.
        assertEquals(Level.LIGHT, lvl("-RA"))
        assertEquals(Level.LIGHT, lvl("-RA BR"))
        assertEquals(Level.LIGHT, lvl("-SHRA"))
        assertEquals(Level.RAINING, lvl("RA"))
        assertEquals(Level.RAINING, lvl("SHRA"))
        assertEquals(Level.LIGHT, lvl("-RA DZ"))
        assertEquals(Level.RAINING, lvl("RA -DZ"))
        assertEquals(Level.HEAVY, lvl("+RA"))
        assertEquals(Level.HEAVY, lvl("-TSRA"))
        assertEquals(Level.HEAVY, lvl("TSRA"))
        assertEquals(Level.LIGHT, lvl("-DZ"))
        assertEquals(Level.RAINING, lvl("RA DZ"))
        assertEquals(Level.RAINING, lvl("UP"))
        assertEquals(Level.LIGHT, lvl("-FZRA"))
        assertEquals(Level.RAINING, lvl("FZRA"))
        assertNull(lvl("VCSH"))
        assertNull(lvl("-SN"))
        assertNull(lvl("BR"))
        // AO2 with no weather group measured dry.
        assertNull(RainNow.metarLevel(MetarDecoder.decode("KNUQ 160055Z AUTO 13005KT 9SM BKN033 17/12 A3001 RMK AO2")!!.presentWeather))
    }

    @Test
    fun `condition words read when a row has no METAR`() {
        assertEquals(Level.LIGHT, RainNow.conditionLevel("Light Rain and Fog/Mist"))
        assertEquals(Level.LIGHT, RainNow.conditionLevel("Light Rain Showers"))
        assertEquals(Level.RAINING, RainNow.conditionLevel("Rain"))
        assertEquals(Level.RAINING, RainNow.conditionLevel("Rain Showers"))
        assertEquals(Level.HEAVY, RainNow.conditionLevel("Heavy Rain"))
        assertEquals(Level.LIGHT, RainNow.conditionLevel(" Drizzle"))
        assertNull(RainNow.conditionLevel("Showers in Vicinity"))
        assertNull(RainNow.conditionLevel("Light Snow"))
        assertNull(RainNow.conditionLevel("Cloudy"))
    }

    @Test
    fun `the raw METAR beats the condition text`() {
        // KPAO 17:57 on 2026-11-15: condition " Rain", METAR VCSH.
        val kpao = metar("KPAO", now - 10 * 60_000, "KPAO 160157Z 31008KT 10SM VCSH BKN030 15/11 A3001", condition = " Rain")
        assertNull(level(listOf(kpao)))
    }

    @Test
    fun `a blank row is skipped so the older report still decides`() {
        val rain = metar("KNUQ", now - 40 * 60_000, knuq("-RA"))
        val blank = metar("KNUQ", now - 20 * 60_000, raw = null, condition = "")
        assertEquals(Level.LIGHT, level(listOf(rain, blank)))
    }

    @Test
    fun `stale, distant, personal and QC-failed rows say nothing`() {
        assertNull(level(listOf(metar("KNUQ", now - 76 * 60_000, knuq("-RA")))))
        assertNull(level(listOf(metar("KSFO", now - 5 * 60_000, knuq("-RA"), km = 26f))))
        assertNull(level(listOf(metar("AW020", now - 5 * 60_000, null, km = 2.2f, condition = "Rain", type = StationType.PERSONAL))))
        assertNull(level(listOf(metar("KNUQ", now - 5 * 60_000, knuq("-RA"), qcFailed = true))))
    }

    @Test
    fun `the nearest station decides - KNUQ dry beats KSJC raining`() {
        val knuqDry = metar("KNUQ", now - 5 * 60_000, "KNUQ 160455Z AUTO 33004KT 10SM OVC008 12/11 A3008 RMK AO2")
        val ksjcRain = metar("KSJC", now - 5 * 60_000, "KSJC 160453Z 33004KT 3SM RA BR OVC008 12/12 A3008", km = 16f)
        assertNull(level(listOf(knuqDry, ksjcRain)))
    }

    @Test
    fun `a Tomorrow io row is not a station - it counts only while Tomorrow io is displayed`() {
        val knuqDry = metar("KNUQ", now - 5 * 60_000, "KNUQ 160455Z AUTO 33004KT 10SM OVC008 12/11 A3008 RMK AO2")
        val t = tomorrow(now - 5 * 60_000, "Rain")
        assertNull(level(listOf(t)))
        assertNull(level(listOf(knuqDry, t)))
        assertEquals(Level.RAINING, level(listOf(knuqDry, t), source = WeatherSource.TOMORROW_IO.id))
        assertEquals(Level.LIGHT, level(listOf(tomorrow(now - 5 * 60_000, "Drizzle")), source = WeatherSource.TOMORROW_IO.id))
        assertNull(level(listOf(tomorrow(now - 31 * 60_000, "Rain")), source = WeatherSource.TOMORROW_IO.id))
    }

    @Test
    fun `radar colour family sets the level and a stale sample says nothing`() {
        // Blue alone is a trace (one teardrop); the sample's own colour level stays LIGHT.
        assertEquals(Level.RADAR_TRACE, level(emptyList(), radar(now - 60_000, 86, 149, 193)))
        assertEquals(Level.LIGHT, radar(now - 60_000, 86, 149, 193).level())
        assertEquals(Level.RAINING, level(emptyList(), radar(now - 60_000, 14, 214, 20)))
        assertEquals(Level.HEAVY, level(emptyList(), radar(now - 60_000, 230, 0, 0)))
        // Yellow is raining, not heavy (plans/261203-radar-gradient-drop-count.md).
        assertEquals(Level.RAINING, level(emptyList(), radar(now - 60_000, 250, 240, 0)))
        assertNull(level(emptyList(), radar(now - 60_000, 0, 0, 0, 0)))
        // 25 min: the 20-min battery run interval plus slack, so radar-only dots do not blink between runs.
        assertEquals(Level.RAINING, level(emptyList(), radar(now - 24 * 60_000, 14, 214, 20)))
        assertNull(level(emptyList(), radar(now - 26 * 60_000, 14, 214, 20)))
    }

    @Test
    fun `the strongest input wins`() {
        val light = metar("KNUQ", now - 5 * 60_000, knuq("-RA"))
        val rain = metar("KNUQ", now - 5 * 60_000, knuq("RA"))
        assertEquals(Level.HEAVY, level(listOf(light), radar(now - 60_000, 230, 0, 0)))
        assertEquals(Level.RAINING, level(listOf(light), radar(now - 60_000, 14, 214, 20)))
        assertEquals(Level.LIGHT, level(listOf(light), radar(now - 60_000, 86, 149, 193)))
        assertEquals(Level.RAINING, level(listOf(rain), radar(now - 60_000, 86, 149, 193)))
    }

    @Test
    fun `radar blue alone is a trace, and any station or Tomorrow io light rain outranks it`() {
        val blue = radar(now - 60_000, 73, 99, 161)
        val drizzle = metar("KNUQ", now - 5 * 60_000, knuq("-DZ"))
        val measured = metar("KNUQ", now - 5 * 60_000, "KNUQ 160455Z AUTO 00000KT 10SM BKN060 15/12 A2974 RMK AO2 P0002")
        assertEquals(Level.RADAR_TRACE, level(emptyList(), blue))
        assertEquals(Level.LIGHT, level(listOf(drizzle), blue))
        assertEquals(Level.LIGHT, level(listOf(measured), blue))
        assertEquals(
            Level.LIGHT,
            level(listOf(tomorrow(now - 5 * 60_000, "Drizzle")), blue, source = WeatherSource.TOMORROW_IO.id),
        )
        // The verdict keeps the radar's own colour level for the RAIN_NOW log.
        val verdict = RainNow.resolve(emptyList(), blue, "NWS", now)
        assertEquals(Level.LIGHT, verdict.radar)
        assertEquals(Level.RADAR_TRACE, verdict.level)
    }

    /**
     * 2026-11-30 18:43 at the site: radar `73,99,161` 1 km away, KNUQ 18:35 `BKN060 BKN110` dry
     * (plans/261130-rain-now-radar-trace-drop.md).
     */
    @Test
    fun `2026-11-30 replay - virga-like blue with a dry KNUQ is a trace, not light rain`() {
        val t = LocalDateTime.of(2026, 11, 30, 18, 44).atZone(zone).toInstant().toEpochMilli()
        val knuq = metar("KNUQ", t - 9 * 60_000, "KNUQ 010235Z AUTO 00000KT 10SM BKN060 BKN110 15/12 A2974 RMK AO2")
        val verdict = RainNow.resolve(listOf(knuq), radar(t - 60_000, 73, 99, 161), "NWS", t)
        println("RainNow 2026-11-30 ${verdict.describe(t)}")
        assertNull(verdict.station)
        assertEquals(Level.RADAR_TRACE, verdict.level)
    }

    /** 2026-11-15 at the 37.417, −122.089 site: KNUQ 3.8 km, KPAO 4.4 km, radar per the plan's evidence. */
    @Test
    fun `tonight's replay`() {
        val rows = listOf(
            metar("KNUQ", ms(16, 55), "KNUQ 160055Z AUTO 13005KT 9SM BKN033 BKN040 OVC060 17/12 A3001 RMK AO2"),
            metar("KPAO", ms(16, 47), "KPAO 160047Z 13006KT 10SM VCSH BKN030 16/12 A3001", km = 4.4f),
            metar("KNUQ", ms(17, 15), "KNUQ 160115Z AUTO 14006KT 10SM BKN030 16/12 A3002 RMK AO2"),
            metar("KNUQ", ms(17, 35), "KNUQ 160135Z AUTO 32007KT 9SM BKN029 OVC034 16/12 A3002 RMK AO2"),
            metar("KNUQ", ms(17, 55), "KNUQ 160155Z AUTO 32007G17KT 7SM -RA FEW005 BKN029 OVC034 14/12 A3003 RMK AO2"),
            metar("KNUQ", ms(18, 15), "KNUQ 160215Z AUTO 31008G15KT 2 1/2SM -RA BR BKN005 OVC034 13/12 A3004 RMK AO2"),
            tomorrow(ms(17, 15), "Cloudy"),
            tomorrow(ms(17, 25), "Rain"),
            tomorrow(ms(17, 55), "Rain"),
        )
        fun at(h: Int, m: Int, radar: RadarNowSample? = null, source: String = "NWS") =
            level(rows.filter { it.timestamp <= ms(h, m) }, radar, source, ms(h, m))

        assertNull(at(16, 56))
        assertEquals(Level.RADAR_TRACE, at(17, 5, radar(ms(17, 4), 86, 149, 193)))
        assertNull(at(17, 26))
        assertEquals(Level.RAINING, at(17, 26, source = WeatherSource.TOMORROW_IO.id))
        // KNUQ -RA: light rain is the light level until green radar raises it.
        assertEquals(Level.LIGHT, at(17, 56))
        assertEquals(Level.LIGHT, at(18, 16))
        assertEquals(Level.RAINING, at(18, 16, radar(ms(18, 10), 14, 214, 20)))
    }

    /**
     * 2026-12-03 05:11 at the site: KNUQ 04:55 `-RA` with blue radar `81,134,183` drew the 10-dot icon
     * (plans/261203-light-rain-teardrops.md). Light rain is the light level.
     */
    @Test
    fun `2026-12-03 replay - KNUQ light rain with blue radar is the light level`() {
        val t = LocalDateTime.of(2026, 12, 3, 5, 11).atZone(zone).toInstant().toEpochMilli()
        val knuq = metar("KNUQ", t - 16 * 60_000, "KNUQ 031255Z AUTO 00000KT 8SM -RA BKN024 OVC031 12/10 A2995 RMK AO2")
        val verdict = RainNow.resolve(listOf(knuq), radar(t, 81, 134, 183), "NWS", t)
        println("RainNow 2026-12-03 ${verdict.describe(t)}")
        assertEquals(Level.LIGHT, verdict.station)
        assertEquals(Level.LIGHT, verdict.level)
    }

    private fun drops(readings: List<ObservationReading>, radar: RadarNowSample? = null, source: String = "NWS", at: Long = now) =
        RainNow.resolve(readings, radar, source, at).also { println("RainNow ${it.describe(at)}") }.drops

    /** plans/261203-radar-gradient-drop-count.md: fixed counts for stations and Tomorrow.io, the gradient for radar, the most wins. */
    @Test
    fun `stations and Tomorrow io take fixed counts, radar the gradient, and the most drops win`() {
        fun station(wx: String) = metar("KNUQ", now - 5 * 60_000, knuq(wx))
        assertEquals(3, drops(listOf(station("-DZ"))))
        assertEquals(4, drops(listOf(station("-RA"))))
        assertEquals(10, drops(listOf(station("RA"))))
        assertEquals(14, drops(listOf(station("+RA"))))
        val measured = metar("KNUQ", now - 5 * 60_000, "KNUQ 160455Z AUTO 00000KT 10SM BKN060 15/12 A2974 RMK AO2 P0002")
        assertEquals(3, drops(listOf(measured)))
        assertEquals(10, drops(listOf(tomorrow(now - 5 * 60_000, "Rain")), source = WeatherSource.TOMORROW_IO.id))
        assertEquals(3, drops(listOf(tomorrow(now - 5 * 60_000, "Drizzle")), source = WeatherSource.TOMORROW_IO.id))
        assertNull(drops(emptyList()))
        // Station -RA with teal radar agree on 4; yellow radar outranks with 10; cyan radar adds nothing.
        assertEquals(4, drops(listOf(station("-RA")), radar(now - 60_000, 83, 210, 167)))
        assertEquals(10, drops(listOf(station("-RA")), radar(now - 60_000, 250, 240, 0)))
        assertEquals(4, drops(listOf(station("-RA")), radar(now - 60_000, 92, 181, 198)))
        // Level and drops travel together as Now; dry is null.
        assertEquals(RainNow.Now(Level.LIGHT, 4), RainNow.resolve(listOf(station("-RA")), null, "NWS", now).now)
        assertNull(RainNow.resolve(emptyList(), null, "NWS", now).now)
    }

    /**
     * 2026-12-03 05:29–05:31: KNUQ 05:15 dry; the Fold and Pixel read teal `83,210,167` (old rule: 10
     * teardrops), the desktop cyan `92,181,198` (old rule: 1). Now 4 and 2.
     */
    @Test
    fun `2026-12-03 replay - teal and cyan radar draw 4 and 2 teardrops, not 10 and 1`() {
        val t = LocalDateTime.of(2026, 12, 3, 5, 31).atZone(zone).toInstant().toEpochMilli()
        val knuq = metar("KNUQ", t - 16 * 60_000, "KNUQ 031315Z AUTO 00000KT 9SM BKN025 OVC029 12/10 A2996 RMK AO2")
        assertEquals(RainNow.Now(Level.RAINING, 4), RainNow.resolve(listOf(knuq), radar(t - 60_000, 83, 210, 167), "NWS", t).now)
        assertEquals(RainNow.Now(Level.RADAR_TRACE, 2), RainNow.resolve(listOf(knuq), radar(t - 60_000, 92, 181, 198), "NWS", t).now)
    }

    // plans/261129-rain-now-station-hourly-amount.md: a measured last-hour amount without rain falling.
    private fun ms29(h: Int, m: Int) = LocalDateTime.of(2026, 11, 29, h, m).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `a measured hourly amount without rain falling reads light - from the P group or the stored amount`() {
        val raw = "KNUQ 300355Z AUTO 00000KT 10SM FEW013 SCT029 BKN039 17/16 A2982 RMK AO2 P0002"
        assertEquals(Level.LIGHT, RainNow.stationLevel(metar("KNUQ", now, raw)))
        assertEquals(Level.LIGHT, RainNow.stationLevel(metar("KNUQ", now, raw, precipMm = 0.5f)))
        // An NWS API row without METAR text: its precipitationLastHour.
        assertEquals(Level.LIGHT, RainNow.stationLevel(metar("KSJC", now, null, condition = "Mostly Cloudy", precipMm = 0.3f)))
    }

    @Test
    fun `a trace or no amount says nothing, and rain falling beats the amount`() {
        val trace = "KSJC 300453Z 14003KT 10SM FEW012 SCT022 SCT040 17/16 A2983 RMK AO2 RAB06E35 SLP099 P0000 T01720161"
        assertNull(RainNow.stationLevel(metar("KSJC", now, trace)))
        assertNull(RainNow.stationLevel(metar("KSJC", now, trace, precipMm = 0.001f)))
        assertNull(RainNow.stationLevel(metar("KNUQ", now, "KNUQ 300415Z AUTO 00000KT 10SM FEW023 16/16 A2982 RMK AO2")))
        val heavy = "KNUQ 300255Z AUTO 00000KT 2SM +RA BR OVC030 17/16 A2981 RMK AO2 P0011"
        assertEquals(Level.HEAVY, RainNow.stationLevel(metar("KNUQ", now, heavy, precipMm = 2.8f)))
    }

    /** 2026-11-29 KNUQ as stored on the desktop; radar was dry at the site 19:56–21:37. */
    @Test
    fun `2026-11-29 replay - the hourly amount lights the dots until the next report says none`() {
        val rows = listOf(
            metar("KNUQ", ms29(19, 35), "KNUQ 300335Z AUTO 34004KT 10SM FEW013 SCT022 BKN028 17/16 A2982 RMK AO2"),
            metar("KNUQ", ms29(19, 55), "KNUQ 300355Z AUTO 00000KT 10SM FEW013 SCT029 BKN039 17/16 A2982 RMK AO2 P0002", precipMm = 0.5f),
            metar("KNUQ", ms29(20, 15), "KNUQ 300415Z AUTO 00000KT 10SM FEW023 SCT031 BKN042 16/16 A2982 RMK AO2"),
            metar("KNUQ", ms29(20, 35), "KNUQ 300435Z AUTO 00000KT 5SM -RA BR FEW009 SCT022 BKN033 16/16 A2982 RMK AO2"),
            metar("KNUQ", ms29(20, 55), "KNUQ 300455Z AUTO 00000KT 10SM SCT021 BKN033 OVC055 16/16 A2982 RMK AO2 P0001", precipMm = 0.3f),
            metar("KNUQ", ms29(21, 15), "KNUQ 300515Z AUTO 00000KT 10SM SCT013 BKN031 OVC040 16/16 A2982 RMK AO2"),
            metar("KSJC", ms29(20, 53), "KSJC 300453Z 14003KT 10SM FEW012 SCT022 SCT040 17/16 A2983 RMK AO2 RAB06E35 SLP099 P0000 T01720161", km = 15.9f),
        )
        val dry = radar(0, 0, 0, 0, 0)
        fun at(h: Int, m: Int) = level(rows.filter { it.timestamp <= ms29(h, m) }, dry.copy(sampledAtMs = ms29(h, m)), at = ms29(h, m))

        assertNull(at(19, 50))
        assertEquals(Level.LIGHT, at(20, 5))
        assertNull(at(20, 20))
        assertEquals(Level.LIGHT, at(20, 40))
        assertEquals(Level.LIGHT, at(21, 0))
        assertNull(at(21, 20))
    }

    /**
     * 2026-12-30 afternoon Mountain View replay: KNUQ's clogged funnel dripped `P0001` every hour
     * under dry 10SM skies (12:55–16:55), falsely triggering 3-teardrop header icons. Gauge-only
     * `Pxxxx` is suppressed when the station's gauge is suspect, while active `-RA` present weather
     * from the same station's optical sensor still lights the teardrops.
     */
    @Test
    fun `clogged-funnel dry P0001 drips do not trigger rain-now dots, while active -RA still does`() {
        val dec30 = java.time.LocalDate.of(2026, 12, 30)
        fun t(h: Int, m: Int) = LocalDateTime.of(dec30, java.time.LocalTime.of(h, m)).atZone(zone).toInstant().toEpochMilli()
        val dryDrips = (12..16).map { h ->
            metar(
                "KNUQ", t(h, 55),
                "KNUQ 30${"%02d".format(h)}55Z AUTO 25007KT 10SM SCT027 14/11 A2971 RMK AO2 P0001",
                precipMm = 0.254f,
            )
        }
        val dryRadar = radar(t(17, 0), 255, 255, 255, 0)
        val dryVerdict = RainNow.resolve(dryDrips, dryRadar, "NWS", t(17, 5), zone)
        println("clogged-funnel dry drip: ${dryVerdict.describe(t(17, 5))}")
        assertNull(dryVerdict.station)
        assertNull(dryVerdict.level)

        // Active -RA from the same station's optical sensor still triggers LIGHT / 4 drops.
        val activeRain = dryDrips + metar(
            "KNUQ", t(17, 15),
            "KNUQ 310115Z AUTO 25007KT 3SM -RA BR OVC020 13/12 A2970 RMK AO2",
        )
        val wetVerdict = RainNow.resolve(activeRain, dryRadar, "NWS", t(17, 20), zone)
        println("clogged-funnel active -RA: ${wetVerdict.describe(t(17, 20))}")
        assertEquals(Level.LIGHT, wetVerdict.station)
        assertEquals(4, wetVerdict.drops)
    }
}
