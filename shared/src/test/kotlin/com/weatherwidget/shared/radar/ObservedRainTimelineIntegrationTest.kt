package com.weatherwidget.shared.radar

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.shared.actuals.TomorrowIoActuals
import com.weatherwidget.shared.graph.RadarStripHitTest
import com.weatherwidget.shared.graph.RainIntensityScale
import com.weatherwidget.shared.nowcast.NowcastSlot
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

/**
 * Replays real Dec 31, 2026 Mountain View radar frames + KNUQ/KPAO METARs + Tomorrow.io 5m gap-fill
 * through [ObservedRainTimeline] and verifies:
 * - exact 12:12–1:08p ramp (`trace → mod → lt-mod → trace`) and KNUQ `-RA 12:35–12:55p (dry 1:15p) · .01in (hr → 1:55p)`
 * - stronger nearby station highlight (`KPAO +TSRA`) on the 8:40–9:20a storm
 * - virga / uncorroborated echo reads `KNUQ dry`
 * - Tomorrow.io 5-min gap-fill fills radar sleep gaps without overriding live radar coverage
 * - future Nowcast & hourly forecast bars share [RainIntensityScale] without double-stacking.
 */
@Category(ShortDuration::class)
class ObservedRainTimelineIntegrationTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val day = LocalDate.of(2026, 12, 31)
    private fun ts(h: Int, m: Int) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

    private fun radar(h: Int, m: Int, r: Int, g: Int, b: Int, a: Int = 255) =
        RadarFrameRow(37.417, -122.089, ts(h, m), r, g, b, a, stationRain = a > 0, fetchedAt = ts(15, 0))

    private fun metarObs(
        st: String,
        distKm: Float,
        h: Int,
        m: Int,
        cond: String,
        metar: String,
        pmm: Float? = null,
    ) = ObservationReading(
        stationId = st,
        stationName = st,
        timestamp = ts(h, m),
        temperature = 52f,
        condition = cond,
        locationLat = 37.417,
        locationLon = -122.089,
        distanceKm = distKm,
        stationType = StationType.OFFICIAL,
        api = "NWS",
        precipAmountMm = pmm,
        rawMetar = metar,
    )

    @Test
    fun `midday shower produces full 2-line radar ramp and KNUQ ground-truth detail`() {
        val frames = listOf(
            radar(12, 12, 96, 116, 167),   // trace
            radar(12, 21, 14, 206, 20),    // mod green (peak)
            radar(12, 31, 62, 214, 119),   // lt-mod green
            radar(12, 43, 67, 94, 159),    // trace
            radar(12, 53, 114, 129, 172),  // trace
            radar(13, 8, 124, 137, 175),   // trace
        )
        val obs = listOf(
            metarObs("KNUQ", 3.8f, 12, 15, "Partly Cloudy", "KNUQ 312015Z AUTO 00000KT 10SM FEW038 14/06 A2979 RMK AO2"),
            metarObs("KNUQ", 3.8f, 12, 35, "Light Rain, Haze", "METAR KNUQ 312035Z AUTO 00000KT 4SM -RA HZ SCT026 14/07 A2979 RMK AO2"),
            metarObs("KNUQ", 3.8f, 12, 55, "Light Rain and Haze", "METAR KNUQ 312055Z AUTO 24004KT 4SM -RA HZ SCT026 12/08 A2979 RMK AO2"),
            metarObs("KNUQ", 3.8f, 13, 15, "Partly Cloudy", "KNUQ 312115Z AUTO VRB03KT 10SM FEW047 12/09 A2979 RMK AO2"),
            metarObs("KNUQ", 3.8f, 13, 55, "Clear", "KNUQ 312155Z AUTO 12005KT 10SM CLR 13/09 A2979 RMK AO2 P0001", pmm = 0.254f),
        )

        val timeline = ObservedRainTimeline.buildPast(frames, obs, ts(11, 0), ts(15, 0), ts(15, 0), zone)

        assertEquals(6, timeline.bars.size)
        assertEquals(1, timeline.stationRails.size)
        assertEquals(ts(12, 35), timeline.stationRails.single().startMs)
        assertEquals(ts(12, 55), timeline.stationRails.single().endMs)
        assertEquals(1, timeline.gaugeMarkers.size)
        assertEquals(ts(13, 55), timeline.gaugeMarkers.single().timestampMs)

        val shower = timeline.showers.single()
        assertEquals(RainIntensityScale.Tier.MODERATE, shower.peakTier)
        assertEquals(ts(12, 21), shower.peakTimeMs)
        println("Midday radarLine:   ${shower.detail.radarLine}")
        println("Midday stationLine: ${shower.detail.stationLine}")

        assertEquals(
            "Radar 12:12–1:08p (peak 12:21p mod) · 12:12p trace · 12:21p mod · 12:31p lt-mod · 12:43–1:08p trace",
            shower.detail.radarLine,
        )
        assertEquals(
            "KNUQ -RA 12:35–12:55p (dry 1:15p) · .01in (hr → 1:55p)",
            shower.detail.stationLine,
        )

        // Hit-testing over the shower returns the same 2-line detail.
        val xAt: (Long) -> Float = { ms -> ((ms - ts(11, 0)) / 3_600_000f) * 200f }
        val hit = RadarStripHitTest.showerDetailAt(timeline.showers, xAt, xAt(ts(12, 25)), 150f, 40f, 300f, 8f)
        assertEquals(shower.detail, hit)

        // Hit-testing over the standalone 1:55p KNUQ gauge dot returns the gauge tip explanation.
        val gaugeHit = RadarStripHitTest.detailAtRain(
            showers = timeline.showers,
            future = ObservedRainTimeline.FutureBars(emptyList(), emptyList()),
            xAtTime = xAt,
            xPx = xAt(ts(13, 55)),
            yPx = 296f,
            hitTop = 40f,
            graphBottom = 300f,
            graphHeight = 260f,
            slopPx = 8f,
            zone = zone,
            gaugeMarkers = timeline.gaugeMarkers,
        )
        assertNotNull(gaugeHit)
        assertEquals("KNUQ rain gauge · 1:55p", gaugeHit!!.radarLine)
        assertEquals(".01in measured (12:55–1:55p)", gaugeHit.stationLine)
    }

    @Test
    fun `morning heavy burst highlights stronger nearby KPAO thunderstorm alongside KNUQ`() {
        val frames = listOf(
            radar(8, 45, 41, 214, 77),
            radar(8, 56, 21, 214, 34),
            radar(9, 5, 255, 226, 0),
            radar(9, 16, 34, 214, 63),
        )
        val obs = listOf(
            metarObs("KNUQ", 3.8f, 8, 55, "Light Rain, Mist", "METAR KNUQ 311655Z AUTO 28008KT 4SM -RA BR BKN027 12/11 A2979 RMK AO2"),
            metarObs("KNUQ", 3.8f, 9, 15, "Light Rain, Mist", "METAR KNUQ 311715Z AUTO 24004KT 4SM -RA BR SCT027 11/10 A2979 RMK AO2"),
            metarObs("KNUQ", 3.8f, 9, 35, "Cloudy", "KNUQ 311735Z AUTO 23004KT 10SM FEW042 OVC050 11/10 A2980 RMK AO2"),
            metarObs("KPAO", 6.1f, 8, 58, "Heavy Rain, Heavy Thunderstorm & Rain", "SPECI KPAO 311658Z 18004KT 2SM +RA BKN030 OVC060 11/11 A2979 +TSRA"),
            metarObs("KPAO", 6.1f, 9, 15, "Light Rain, Heavy Thunderstorm & Rain", "KPAO 311715Z 18006KT 5SM -RA BKN030 OVC060 11/10 A2979 +TSRA"),
        )

        val timeline = ObservedRainTimeline.buildPast(frames, obs, ts(8, 0), ts(10, 0), ts(15, 0), zone)
        val shower = timeline.showers.single()
        println("Morning stationLine: ${shower.detail.stationLine}")
        assertEquals(RainIntensityScale.Tier.HEAVY, shower.peakTier)
        assertTrue(shower.detail.stationLine!!.contains("KNUQ -RA 8:55–9:15a (dry 9:35a)"))
        assertTrue(shower.detail.stationLine.contains("KPAO +RA 8:58–9:15a"))
    }

    @Test
    fun `uncorroborated light echo reports station dry and Tomorrow 5m fills radar gaps without overriding live radar`() {
        val frames = listOf(
            radar(7, 45, 96, 116, 167), // trace echo with no station rain
        )
        val obs = listOf(
            metarObs("KNUQ", 3.8f, 7, 55, "Overcast", "KNUQ 311555Z AUTO 14006KT 10SM OVC070 11/11 A2975 RMK AO2"),
            // Tomorrow.io 5m during radar sleep gap at 06:30 -> gap-filled; at 07:45 -> covered by radar, not duplicated.
            ObservationReading(
                stationId = TomorrowIoActuals.FIVE_MINUTE_HISTORY_STATION_ID,
                stationName = "Tmrw 5m",
                timestamp = ts(6, 30),
                temperature = 51f,
                condition = "Rain",
                locationLat = 37.417,
                locationLon = -122.089,
                api = "TOMORROW_IO",
            ),
            ObservationReading(
                stationId = TomorrowIoActuals.FIVE_MINUTE_HISTORY_STATION_ID,
                stationName = "Tmrw 5m",
                timestamp = ts(7, 45),
                temperature = 51f,
                condition = "Rain",
                locationLat = 37.417,
                locationLon = -122.089,
                api = "TOMORROW_IO",
            ),
        )

        val timeline = ObservedRainTimeline.buildPast(frames, obs, ts(6, 0), ts(9, 0), ts(15, 0), zone)
        assertEquals(2, timeline.bars.size)
        assertEquals(ObservedRainTimeline.BarSource.TOMORROW_GAP, timeline.bars[0].source)
        assertEquals(
            "Tomorrow.io plain Rain (code 4001) must map to moderate, not heavy",
            RainIntensityScale.Tier.MODERATE,
            timeline.bars[0].tier,
        )
        assertEquals(ObservedRainTimeline.BarSource.RADAR, timeline.bars[1].source)

        val radarShower = timeline.showers.last()
        assertNotNull(radarShower.detail.stationLine)
        assertTrue("virga echo must note KNUQ dry: ${radarShower.detail.stationLine}", radarShower.detail.stationLine!!.startsWith("KNUQ dry"))
    }

    @Test
    fun `future nowcast and hourly forecast bars share scale without overlapping nowcast window`() {
        val nowMs = ts(15, 0)
        val nowcast = listOf(
            NowcastSlot(ts(15, 0), 0.5f), // 2.0 mm/hr
            NowcastSlot(ts(15, 15), 1.0f), // 4.0 mm/hr
        )
        val hourly = listOf(
            HourlyForecast(dateTime = ts(15, 0), temperature = 55f, condition = "Rain", precipProbability = 65, precipAmountMm = 3.0f),
            HourlyForecast(dateTime = ts(16, 0), temperature = 54f, condition = "Rain", precipProbability = 50, precipAmountMm = 1.5f),
            HourlyForecast(dateTime = ts(17, 0), temperature = 53f, condition = "Cloudy", precipProbability = 15, precipAmountMm = 0f),
        )

        val future = ObservedRainTimeline.buildFuture(hourly, nowcast, nowMs, ts(19, 0))
        assertEquals(2, future.nowcastBars.size)
        assertTrue(future.nowcastBars[1].heightFraction > future.nowcastBars[0].heightFraction)
        // First hourly bar is clipped past nowcast end (15:30..16:00); 17:00 (0 mm) omitted.
        assertEquals(2, future.forecastBars.size)
        assertEquals(ts(15, 30), future.forecastBars[0].startMs)
        assertEquals(ts(16, 0), future.forecastBars[0].endMs)
        assertEquals(ts(16, 0), future.forecastBars[1].startMs)
        assertNull(future.forecastBars.firstOrNull { it.startMs == ts(17, 0) })

        // Hover/tap hit-test over future forecast and nowcast bars returns self-explanatory 2-line detail.
        val xAt: (Long) -> Float = { ms -> ((ms - ts(14, 0)) / 3_600_000f) * 200f }
        val nowcastDetail = RadarStripHitTest.detailAtRain(
            showers = emptyList(),
            future = future,
            xAtTime = xAt,
            xPx = xAt(ts(15, 20)),
            yPx = 260f,
            hitTop = 40f,
            graphBottom = 300f,
            graphHeight = 260f,
            slopPx = 8f,
            zone = zone,
        )
        assertNotNull(nowcastDetail)
        assertTrue(nowcastDetail!!.isForecast)
        assertTrue("nowcast line1: ${nowcastDetail.radarLine}", nowcastDetail.radarLine.startsWith("Nowcast 3:15–3:30p"))
        assertTrue("nowcast line2: ${nowcastDetail.stationLine}", nowcastDetail.stationLine!!.contains("15-min slot"))

        val forecastDetail = RadarStripHitTest.detailAtRain(
            showers = emptyList(),
            future = future,
            xAtTime = xAt,
            xPx = xAt(ts(16, 30)),
            yPx = 270f,
            hitTop = 40f,
            graphBottom = 300f,
            graphHeight = 260f,
            slopPx = 8f,
            zone = zone,
        )
        assertNotNull(forecastDetail)
        assertTrue(forecastDetail!!.isForecast)
        assertTrue("forecast line1: ${forecastDetail.radarLine}", forecastDetail.radarLine.startsWith("Forecast 4:00–5:00p"))
        assertTrue("forecast line1 multi-hour total: ${forecastDetail.radarLine}", forecastDetail.radarLine.contains("total"))
        assertEquals("Rain chance 50%", forecastDetail.stationLine)
    }

    @Test
    fun `wrapText splits long radar detail on separator boundaries and clamps box inside window margins`() {
        val longLine = "Radar 12:12–1:08p (peak 12:21p mod) · 12:12p trace · 12:21p mod · 12:31p lt-mod · 12:43–1:08p trace"
        val measure: (String) -> Float = { it.length * 6f }
        val maxW = 320f // ~53 chars
        val lines = RadarStripHitTest.wrapText(longLine, maxW, measure)
        assertTrue("expected multi-line wrap, got $lines", lines.size >= 2)
        lines.forEach { line ->
            assertTrue("wrapped line '${line}' (${measure(line)}px) exceeded maxW=$maxW", measure(line) <= maxW)
        }
        assertTrue("keeps timestamp+tier segments intact: $lines", lines.any { it.contains("12:43–1:08p trace") })

        // Narrow width falls back cleanly to word wrapping.
        val narrowLines = RadarStripHitTest.wrapText(longLine, 140f, measure)
        assertTrue("narrow wrap should produce >= 4 lines, got $narrowLines", narrowLines.size >= 4)
        narrowLines.forEach { line ->
            assertTrue("narrow line '$line' exceeded 140px", measure(line) <= 140f)
        }

        // Clamped placement keeps edgeMarginPx clear on both left and right edges.
        val (leftAtRightEdge, _) = RadarStripHitTest.placeDetailBox(
            pointerX = 395f, boxWidth = 200f, boxHeight = 40f,
            containerWidth = 400f, stripTop = 200f, gapAboveStripPx = 4f, edgeMarginPx = 6f,
        )
        assertEquals(194f, leftAtRightEdge, 0.01f)
        val (leftAtLeftEdge, _) = RadarStripHitTest.placeDetailBox(
            pointerX = 5f, boxWidth = 200f, boxHeight = 40f,
            containerWidth = 400f, stripTop = 200f, gapAboveStripPx = 4f, edgeMarginPx = 6f,
        )
        assertEquals(6f, leftAtLeftEdge, 0.01f)
    }

    @Test
    fun `long oscillating storm condenses radar ramp to start peak end instead of listing every flip`() {
        val frames = buildList {
            // 14 contiguous 10-min frames alternating trace/light/lt-mod/mod (10+ tier flips > MAX_RAMP_SEGMENTS).
            val sequence = listOf(
                Triple(96, 116, 167), // 6:00a trace
                Triple(88, 194, 185), // 6:10a light
                Triple(62, 214, 119), // 6:20a lt-mod
                Triple(88, 194, 185), // 6:30a light
                Triple(14, 214, 20),  // 6:40a mod (peak)
                Triple(62, 214, 119), // 6:50a lt-mod
                Triple(88, 194, 185), // 7:00a light
                Triple(62, 214, 119), // 7:10a lt-mod
                Triple(88, 194, 185), // 7:20a light
                Triple(62, 214, 119), // 7:30a lt-mod
                Triple(88, 194, 185), // 7:40a light
                Triple(96, 116, 167), // 7:50a trace
            )
            sequence.forEachIndexed { i, (r, g, b) ->
                add(radar(6 + (i * 10) / 60, (i * 10) % 60, r, g, b))
            }
        }
        val past = ObservedRainTimeline.buildPast(
            radarFrames = frames,
            observations = emptyList(),
            windowStartMs = ts(5, 0),
            windowEndMs = ts(9, 0),
            nowMs = ts(9, 0),
            zone = zone,
        )
        assertEquals(1, past.showers.size)
        val line = past.showers.single().detail.radarLine
        assertTrue("condensed radar line uses arrow summary: $line", line.contains(" → "))
        assertTrue("condensed radar line stays concise (< 100 chars): len=${line.length} '$line'", line.length < 100)
        assertTrue("includes start, peak, and end tiers: $line", line.contains("6:00a trace") && line.contains("6:40a mod") && line.contains("7:50a trace"))
    }
}
