package com.weatherwidget.desktop

import com.weatherwidget.data.model.StationType
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.actuals.BlendBreakdown
import com.weatherwidget.shared.actuals.BlendContribution
import com.weatherwidget.shared.graph.FetchDotLabel
import com.weatherwidget.shared.util.FetchScheduleSnapshot
import com.weatherwidget.test.category.ShortDuration
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class NowDotStationsPopupTest {

    private val targetMs = 1_780_000_000_000L

    private fun contribution(stationId: String, weightShare: Double) = BlendContribution(
        stationId = stationId,
        stationName = stationId,
        stationType = StationType.OFFICIAL,
        distanceKm = 3f,
        lastReadingMs = targetMs,
        rawTemp = 68f,
        resolvedTemp = 68f,
        sourceKind = "observed",
        ageMs = 0L,
        weight = weightShare,
        weightShare = weightShare,
    )

    private fun breakdown(vararg contributions: BlendContribution) = BlendBreakdown(
        targetMs = targetMs,
        blendedTemp = 68.4f,
        sourceKind = "observed",
        contributions = contributions.toList(),
    )

    private fun obs(
        stationId: String,
        distanceKm: Float = 1f,
        stationType: StationType = StationType.OFFICIAL,
        timestamp: Long = targetMs,
        temperature: Float = 60f,
        api: String = WeatherSource.NWS.id,
    ) = ObservationReading(
        stationId = stationId,
        stationName = stationId,
        timestamp = timestamp,
        temperature = temperature,
        condition = "Clear",
        locationLat = 37.42,
        locationLon = -122.08,
        distanceKm = distanceKm,
        stationType = stationType,
        api = api,
        fetchedAt = timestamp,
    )

    private fun target(x: Float?, y: Float?, r: Float = 4.5f) = NowDotTarget().apply {
        if (x != null && y != null) set(x, y, r)
    }

    private fun cards(
        observations: List<ObservationReading>,
        breakdowns: List<BlendBreakdown> = listOf(breakdown(contribution("KNUQ", 1.0))),
        maxRows: Int = MAX_POPUP_ROWS,
    ) = nowDotStationCards(breakdowns, observations, WeatherSource.NWS, maxRows = maxRows)

    // ---- hit test ----

    @Test
    fun `pointer inside the dot hits`() {
        val t = target(100f, 50f)
        assertTrue("dead centre", nowDotHitTest(t, Offset(100f, 50f)))
        // The painted dot is only ~4.5px; the slop is what makes it mouse-reachable at all.
        assertTrue("edge of painted dot", nowDotHitTest(t, Offset(104.5f, 50f)))
        assertTrue("within slop", nowDotHitTest(t, Offset(100f, 50f + 4.5f + NOW_DOT_HOVER_SLOP_PX - 0.5f)))
    }

    @Test
    fun `pointer outside the dot misses`() {
        val t = target(100f, 50f)
        assertFalse(nowDotHitTest(t, Offset(100f, 50f + 4.5f + NOW_DOT_HOVER_SLOP_PX + 1f)))
        assertFalse(nowDotHitTest(t, Offset(300f, 200f)))
    }

    /** Panned off-window, or nothing drawn yet: hovering empty space must never open the overlay. */
    @Test
    fun `a target with no centre never hits`() {
        assertFalse(nowDotHitTest(target(null, null), Offset(0f, 0f)))
        assertFalse(nowDotHitTest(NowDotTarget(), Offset(100f, 50f)))
    }

    // ---- cards ----

    /**
     * The overlay is the Observations tab's default view, so its rows must be the tab's rows: the
     * same [visibleStationRows] selection (newest per station, nearest first, synthetic rows out).
     * If the two ever used different filters they could list different stations for the same dot.
     */
    @Test
    fun `cards are the Observations tab's own row selection`() {
        val input = listOf(
            obs("KSJC", distanceKm = 20f),
            obs("KPAO", distanceKm = 6f, timestamp = targetMs - 60_000, temperature = 55f),
            obs("KPAO", distanceKm = 6f, timestamp = targetMs, temperature = 56f),
            obs("NWS_BLEND", distanceKm = 0f),
            obs("KNUQ", distanceKm = 4f),
        )
        val c = cards(input, maxRows = 10)!!
        assertEquals(visibleStationRows(input, WeatherSource.NWS), c.shown)
        assertEquals(listOf("KNUQ", "KPAO", "KSJC"), c.shown.map { it.stationId })
        assertEquals(56f, c.shown[1].temperature, 0.001f)
    }

    /** Personal stations are the majority near a city; the glance shows the official ones. */
    @Test
    fun `personal stations are dropped when an official station is present`() {
        val c = cards(
            listOf(
                obs("AW020", distanceKm = 2f, stationType = StationType.PERSONAL),
                obs("KNUQ", distanceKm = 4f),
                obs("LOAC1", distanceKm = 8f, stationType = StationType.PERSONAL),
                obs("KSJC", distanceKm = 16f),
            ),
            breakdowns = listOf(
                breakdown(
                    contribution("AW020", 0.1), contribution("KNUQ", 0.6),
                    contribution("LOAC1", 0.05), contribution("KSJC", 0.25),
                ),
            ),
            maxRows = 10,
        )!!
        assertTrue(c.officialOnly)
        assertEquals(listOf("KNUQ", "KSJC"), c.shown.map { it.stationId })
    }

    /** PWS-only country: showing every row beats showing nothing. */
    @Test
    fun `falls back to all stations when none is official`() {
        val c = cards(
            listOf(
                obs("AW020", distanceKm = 2f, stationType = StationType.PERSONAL),
                obs("LOAC1", distanceKm = 8f, stationType = StationType.PERSONAL),
            ),
            maxRows = 10,
        )!!
        assertFalse(c.officialOnly)
        assertEquals(listOf("AW020", "LOAC1"), c.shown.map { it.stationId })
    }

    /** The glance is the single nearest official station. */
    @Test
    fun `rows are capped to the nearest one and the remainder is reported`() {
        val many = (1..10).map { obs("K$it", distanceKm = it.toFloat()) }.shuffled()
        val c = cards(many)!!
        assertEquals(1, MAX_POPUP_ROWS)
        assertEquals(listOf("K1"), c.shown.map { it.stationId })
        assertEquals(9, c.remaining)
        assertEquals(0, cards(many.take(1))!!.remaining)
    }

    /** Nothing to say means draw nothing — not an empty frame. */
    @Test
    fun `no breakdown, no contributions or no stations yields no cards`() {
        assertNull(cards(listOf(obs("KNUQ")), breakdowns = emptyList()))
        assertNull(cards(listOf(obs("KNUQ")), breakdowns = listOf(breakdown())))
        assertNull(cards(emptyList()))
        // Only synthetic rows: nothing a card could name.
        assertNull(cards(listOf(obs("NWS_BLEND"))))
    }

    // ---- positioner ----

    private val graph = IntSize(1127, 680)
    private val popup = IntSize(500, 450)
    private fun anchor(cx: Int, cy: Int, r: Int = 10) = IntRect(cx - r, cy - r, cx + r, cy + r)

    private fun IntOffset.rect(size: IntSize) = IntRect(x, y, x + size.width, y + size.height)

    @Test
    fun `sits to the right of the dot when it fits`() {
        val a = anchor(300, 200)
        val pos = NowDotPopupPositioner.calculate(a, graph, popup)
        assertEquals(a.right + 12, pos.x)
        assertEquals(a.top - 10, pos.y)
    }

    @Test
    fun `flips to the left when the right edge would overflow`() {
        val a = anchor(800, 200)
        val pos = NowDotPopupPositioner.calculate(a, graph, popup)
        assertEquals(a.left - 12 - popup.width, pos.x)
    }

    @Test
    fun `is pulled up to stay inside the graph and never above the top`() {
        val low = NowDotPopupPositioner.calculate(anchor(300, 650), graph, popup)
        assertEquals(graph.height - popup.height, low.y)
        assertEquals(0, NowDotPopupPositioner.calculate(anchor(300, 3), graph, popup).y)
        // Taller than the graph: pin to the top rather than go negative.
        assertEquals(0, NowDotPopupPositioner.calculate(anchor(300, 400), graph, IntSize(500, 900)).y)
    }

    /**
     * At default zoom the dot sits near the centre, leaving under half the graph on either side. The
     * preferred width is capped to the roomier side so the overlay can always sit beside the dot;
     * a wide graph or an off-centre dot gets the full preferred width.
     */
    @Test
    fun `preferred width is capped to the roomier side of the dot`() {
        val centred = anchor(590, 400)
        // Left room 580 - 12 = 568 beats right room 1127 - 600 - 12 = 515.
        assertEquals(568, NowDotPopupPositioner.fitWidth(centred, graph.width, 813))
        assertEquals(400, NowDotPopupPositioner.fitWidth(centred, graph.width, 400))
        // Dot near the left edge: the right side has the room, and all of the preferred width fits.
        assertEquals(813, NowDotPopupPositioner.fitWidth(anchor(100, 400), graph.width, 813))
        // Dot near the right edge: the left side is the roomier one.
        assertEquals(1000 - 12, NowDotPopupPositioner.fitWidth(anchor(1010, 400), graph.width, 2000))
    }

    /**
     * The overlay closes when the pointer leaves the dot, so it must never be placed under the
     * pointer: a popup covering the dot would dismiss itself the moment it appeared. Measured at
     * [NowDotPopupPositioner.fitWidth], as the real layout does, it fits beside the dot everywhere.
     */
    @Test
    fun `never covers the dot`() {
        for (cx in listOf(20, 300, 563, 590, 800, 1110)) {
            for (cy in listOf(3, 200, 400, 670)) {
                val a = anchor(cx, cy)
                val size = IntSize(NowDotPopupPositioner.fitWidth(a, graph.width, 813), 450)
                val r = NowDotPopupPositioner.calculate(a, graph, size).rect(size)
                assertFalse("anchor $a inside popup $r", r.overlaps(a))
                assertTrue("popup $r inside graph", r.left >= 0 && r.right <= graph.width)
            }
        }
    }

    // ---- fetch-dot age label hit test & arbitration ----

    private fun ageTarget(rect: Rect?, observedAtMs: Long = targetMs) = FetchDotAgeTarget().apply {
        if (rect != null) set(rect, observedAtMs)
    }

    @Test
    fun `fetchDotAgeHitTest matches inside bounds and slop, misses outside or cleared`() {
        val rect = Rect(left = 80f, top = 20f, right = 120f, bottom = 36f)
        val t = ageTarget(rect)
        assertTrue("inside text bounds", fetchDotAgeHitTest(t, Offset(100f, 28f)))
        assertTrue("within slop above", fetchDotAgeHitTest(t, Offset(100f, 20f - FETCH_DOT_AGE_HOVER_SLOP_PX + 0.5f)))
        assertFalse("outside slop", fetchDotAgeHitTest(t, Offset(100f, 20f - FETCH_DOT_AGE_HOVER_SLOP_PX - 1f)))
        assertFalse("cleared target never hits", fetchDotAgeHitTest(ageTarget(null), Offset(100f, 28f)))
    }

    @Test
    fun `resolveTemperatureGraphHover arbitrates mutually exclusively between dot and age label`() {
        // Real 1x geometry: dot at y=50 (r=4.5, slop=7 -> reaches y=38.5), age label sits right above it (bottom=41.5).
        val dot = target(100f, 50f, r = 4.5f)
        val age = ageTarget(Rect(left = 84f, top = 26f, right = 116f, bottom = 41.5f))

        // Inside the exact age text bounds — even on its bottom edge where the dot's slop overlaps — wins FETCH_DOT_AGE.
        assertEquals(TemperatureGraphHover.FETCH_DOT_AGE, resolveTemperatureGraphHover(dot, age, Offset(100f, 40f)))
        // Center of the dot wins NOW_DOT.
        assertEquals(TemperatureGraphHover.NOW_DOT, resolveTemperatureGraphHover(dot, age, Offset(100f, 50f)))
        // In the narrow gap between age bottom (41.5) and dot top (45.5), dot slop wins over age slop.
        assertEquals(TemperatureGraphHover.NOW_DOT, resolveTemperatureGraphHover(dot, age, Offset(100f, 43f)))
        // Above the age label within age slop wins FETCH_DOT_AGE.
        assertEquals(TemperatureGraphHover.FETCH_DOT_AGE, resolveTemperatureGraphHover(dot, age, Offset(100f, 24f)))
        // Away from both yields NONE.
        assertEquals(TemperatureGraphHover.NONE, resolveTemperatureGraphHover(dot, age, Offset(10f, 10f)))
    }

    @Test
    fun `newestStationsAt returns nearest-first real stations at observedAtMs and skips synthetic or qcFailed`() {
        val t1015 = targetMs - 5 * 60_000L
        val t1020 = targetMs
        val rows = listOf(
            obs("NWS_BLEND", distanceKm = 0f, timestamp = t1020),
            obs("KSJC", distanceKm = 15.9f, timestamp = t1020),
            obs("KPAO", distanceKm = 6.1f, timestamp = t1020),
            obs("KNUQ", distanceKm = 3.8f, timestamp = t1015),
            obs("BAD1", distanceKm = 1.0f, timestamp = t1020).copy(qcFailed = true),
        )
        assertEquals(listOf("KPAO", "KSJC"), newestStationsAt(t1020, rows, WeatherSource.NWS))
    }

    @Test
    fun `lastObservationFetchedAtMs picks max positive fetchedAt for matching actuals provider only`() {
        val f1 = targetMs + 60_000L
        val f2 = targetMs + 180_000L
        val fOther = targetMs + 300_000L
        val rows = listOf(
            obs("KNUQ", api = WeatherSource.NWS.id).copy(fetchedAt = f1),
            obs("KSJC", api = WeatherSource.NWS.id).copy(fetchedAt = f2),
            obs("WEATHER_API_MAIN", api = WeatherSource.WEATHER_API.id).copy(fetchedAt = fOther),
        )
        assertEquals(f2, lastObservationFetchedAtMs(rows, WeatherSource.NWS))
        assertNull(lastObservationFetchedAtMs(listOf(obs("KNUQ").copy(fetchedAt = 0L)), WeatherSource.NWS))
    }

    @Test
    fun `formatFetchDotAgeExplanation formats calculation, fetched note, and station counts`() {
        val one = formatFetchDotAgeExplanation(
            FetchDotLabel.AgeDetails(
                ageMinutes = 20L,
                ageLabel = "20m",
                nowTimeText = "10:40 am",
                observedTimeText = "10:20 am",
                fetchedTimeText = "10:36 am",
                newestStations = listOf("KSJC"),
            ),
        )
        assertEquals("Observation age: 20m", one.title)
        assertEquals("System time 10:40 am \u2212 Observed 10:20 am = 20m", one.calculation)
        assertEquals("Last fetched: 10:36 am (does not affect this calculation)", one.fetchedNote)
        assertTrue(one.body.contains("dominant station (KSJC)."))

        val zero = formatFetchDotAgeExplanation(
            FetchDotLabel.AgeDetails(
                ageMinutes = 0L,
                ageLabel = "0m",
                nowTimeText = "10:40 am",
                observedTimeText = "10:40 am",
                fetchedTimeText = null,
                newestStations = emptyList(),
            ),
        )
        assertEquals("Observation age: 0m (just now)", zero.title)
        assertNull(zero.fetchedNote)
        assertTrue(zero.body.contains("latest temperature observation was recorded"))

        val two = formatFetchDotAgeExplanation(
            FetchDotLabel.AgeDetails(
                ageMinutes = 15L,
                ageLabel = "15m",
                nowTimeText = "10:50 am",
                observedTimeText = "10:35 am",
                fetchedTimeText = "10:46 am",
                newestStations = listOf("KSJC", "KNUQ"),
            ),
        )
        assertTrue(two.body.contains("from stations KSJC and KNUQ."))

        val many = formatFetchDotAgeExplanation(
            FetchDotLabel.AgeDetails(
                ageMinutes = 15L,
                ageLabel = "15m",
                nowTimeText = "10:50 am",
                observedTimeText = "10:35 am",
                fetchedTimeText = "10:46 am",
                newestStations = listOf("KSJC", "KNUQ", "KPAO", "AW020"),
            ),
        )
        assertTrue(many.body.contains("from stations KSJC, KNUQ, and 2 more."))
    }

    @Test
    fun `formatNextObservationFetchNote includes seconds`() {
        val zone = ZoneId.of("America/Los_Angeles")
        fun ms(h: Int, m: Int, s: Int) =
            LocalDateTime.of(2026, 12, 6, h, m, s).atZone(zone).toInstant().toEpochMilli()

        val now = ms(12, 40, 10)
        val schedule = FetchScheduleSnapshot(
            observationNextAtMs = ms(12, 45, 55),
            observationPaused = false,
            forecastNextAtMs = ms(19, 14, 36),
            forecastNextSourceId = "GOOGLE_WEATHER",
            forecastNextBySourceMs = mapOf(
                "WEATHER_API" to ms(20, 15, 30),
                "GOOGLE_WEATHER" to ms(19, 14, 36),
            ),
        )

        assertEquals(
            "Next observation fetch: 12:45:55 pm (in 5m 45s)",
            formatNextObservationFetchNote(schedule, now, zone, Locale.US),
        )
        assertEquals(
            "Next observation fetch: 12:45:55 pm (due now)",
            formatNextObservationFetchNote(schedule, ms(12, 46, 0), zone, Locale.US),
        )
        assertEquals(
            "Next observation fetch: paused (low battery / screen off)",
            formatNextObservationFetchNote(
                FetchScheduleSnapshot(observationNextAtMs = null, observationPaused = true),
                now,
                zone,
                Locale.US,
            ),
        )
        assertNull(formatNextObservationFetchNote(null, now, zone, Locale.US))
    }

    // ---- forecast-delta label hit test, arbitration & explanation ----

    private fun deltaTarget(rect: Rect?) = ForecastDeltaTarget().apply {
        if (rect != null) {
            set(
                rect = rect,
                deltaF = 1.19f,
                observedTempF = 55.07f,
                forecastTempF = 53.88f,
                observedAtMs = targetMs,
                forecastAnchorTimeMs = targetMs,
                accentColorArgb = 0xFF6BC5E8.toInt(),
            )
        }
    }

    @Test
    fun `forecastDeltaHitTest matches inside bounds and slop, misses outside or cleared`() {
        val rect = Rect(left = 200f, top = 20f, right = 340f, bottom = 38f)
        val t = deltaTarget(rect)
        assertTrue("inside delta bounds", forecastDeltaHitTest(t, Offset(270f, 29f)))
        assertTrue("within slop above", forecastDeltaHitTest(t, Offset(270f, 20f - FORECAST_DELTA_HOVER_SLOP_PX + 0.5f)))
        assertFalse("outside slop", forecastDeltaHitTest(t, Offset(270f, 20f - FORECAST_DELTA_HOVER_SLOP_PX - 1f)))
        assertFalse("cleared target never hits", forecastDeltaHitTest(deltaTarget(null), Offset(270f, 29f)))
    }

    @Test
    fun `resolveTemperatureGraphHover arbitrates mutually exclusively across dot, age, and forecast delta`() {
        val dot = target(100f, 50f, r = 4.5f)
        val age = ageTarget(Rect(left = 84f, top = 26f, right = 116f, bottom = 41.5f))
        val delta = deltaTarget(Rect(left = 220f, top = 20f, right = 350f, bottom = 38f))

        assertEquals(TemperatureGraphHover.FORECAST_DELTA, resolveTemperatureGraphHover(dot, age, Offset(285f, 29f), delta))
        assertEquals(TemperatureGraphHover.NOW_DOT, resolveTemperatureGraphHover(dot, age, Offset(100f, 50f), delta))
        assertEquals(TemperatureGraphHover.FETCH_DOT_AGE, resolveTemperatureGraphHover(dot, age, Offset(100f, 35f), delta))
        assertEquals(TemperatureGraphHover.NONE, resolveTemperatureGraphHover(dot, age, Offset(10f, 10f), delta))
    }

    @Test
    fun `dominantStationHitTest and resolveTemperatureGraphHover support four-way arbitration`() {
        val dot = target(100f, 50f, r = 4.5f)
        val age = ageTarget(Rect(left = 84f, top = 26f, right = 116f, bottom = 41.5f))
        val delta = deltaTarget(Rect(left = 220f, top = 20f, right = 350f, bottom = 38f))
        val dom = DominantStationTarget().apply {
            set(Rect(left = 10f, top = 80f, right = 150f, bottom = 98f), "https://www.weather.gov/wrh/timeseries?site=KNUQ")
        }

        assertTrue("inside dominant bounds", dominantStationHitTest(dom, Offset(80f, 89f)))
        assertTrue("within slop below", dominantStationHitTest(dom, Offset(80f, 98f + DOMINANT_STATION_HOVER_SLOP_PX - 0.5f)))
        assertFalse("outside slop", dominantStationHitTest(dom, Offset(80f, 98f + DOMINANT_STATION_HOVER_SLOP_PX + 1f)))
        assertEquals(
            TemperatureGraphHover.DOMINANT_STATION,
            resolveTemperatureGraphHover(dot, age, Offset(80f, 89f), delta, dom),
        )
        assertEquals(
            TemperatureGraphHover.FORECAST_DELTA,
            resolveTemperatureGraphHover(dot, age, Offset(285f, 29f), delta, dom),
        )
        assertEquals(
            TemperatureGraphHover.NOW_DOT,
            resolveTemperatureGraphHover(dot, age, Offset(100f, 50f), delta, dom),
        )

        dom.clear()
        assertFalse("cleared target never hits", dominantStationHitTest(dom, Offset(80f, 89f)))
        assertEquals(
            TemperatureGraphHover.NONE,
            resolveTemperatureGraphHover(dot, age, Offset(80f, 89f), delta, dom),
        )
    }

    @Test
    fun `formatForecastDeltaExplanation formats cross-provider, same-provider, and newest-run anchor note`() {
        val cross = formatForecastDeltaExplanation(
            com.weatherwidget.shared.graph.ForecastDeltaLabel.DeltaDetails(
                deltaLabel = "+1.2°",
                observedTempText = "55.1°",
                forecastTempText = "53.9°",
                calculationDeltaText = "+1.2°",
                observedTimeText = "9:55 am",
                forecastAnchorTimeText = null,
                forecastSourceName = "Tomorrow.io",
                actualsSourceName = "NWS",
            ),
        )
        assertEquals("Forecast delta: +1.2°", cross.title)
        assertEquals("Observed 55.1° \u2212 Forecast 53.9° = +1.2°", cross.calculation)
        assertEquals("At 9:55 am \u00b7 Tomorrow.io forecast vs NWS observations", cross.contextNote)
        assertNull(cross.anchorNote)
        assertTrue(cross.body.contains("white dashed line"))

        val same = formatForecastDeltaExplanation(
            com.weatherwidget.shared.graph.ForecastDeltaLabel.DeltaDetails(
                deltaLabel = "-0.8°",
                observedTempText = "61.2°",
                forecastTempText = "62.0°",
                calculationDeltaText = "-0.8°",
                observedTimeText = "2:15 pm",
                forecastAnchorTimeText = "5:00 pm",
                forecastSourceName = "NWS",
                actualsSourceName = "NWS",
            ),
        )
        assertEquals("At 2:15 pm \u00b7 NWS forecast vs observations", same.contextNote)
        assertEquals(
            "Forecast anchored to newer 5:00 pm run (earlier run contradicted it)",
            same.anchorNote,
        )
    }
}
