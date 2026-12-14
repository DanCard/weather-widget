package com.weatherwidget.shared.graph

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.actuals.BlendBreakdown
import com.weatherwidget.shared.actuals.BlendContribution
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.ZoneId

@Category(ShortDuration::class)
class InteractiveOverlayLogicTest {

    @Test
    fun `GraphPopupPositioner places right when room fits and flips left near right edge`() {
        val container = GraphPopupPositioner.SizePx(400, 300)
        val popup = GraphPopupPositioner.SizePx(120, 80)

        val leftAnchor = GraphPopupPositioner.RectPx(40, 100, 60, 120)
        val rightPos = GraphPopupPositioner.calculate(leftAnchor, container, popup, gapPx = 12f)
        assertEquals(72, rightPos.x)
        assertEquals(90, rightPos.y)

        val rightAnchor = GraphPopupPositioner.RectPx(330, 100, 350, 120)
        val flippedPos = GraphPopupPositioner.calculate(rightAnchor, container, popup, gapPx = 12f)
        assertEquals(198, flippedPos.x)
    }

    @Test
    fun `TemperatureOverlayLogic arbitrates exact age hit over dot slop and supports touch slop`() {
        val dot = TemperatureOverlayLogic.DotGeometry(centerX = 100f, centerY = 100f, radius = 6f)
        val age = TemperatureOverlayLogic.AgeLabelGeometry(
            bounds = GraphRect(88f, 76f, 112f, 92f),
            observedAtMs = 1_700_000_000_000L,
        )
        // Exact hit inside age label beats dot's touch slop
        assertEquals(
            TemperatureOverlayLogic.Target.FETCH_DOT_AGE,
            TemperatureOverlayLogic.resolveTarget(dot, age, 100f, 88f, dotSlopPx = 24f, ageSlopPx = 24f, preferNearestOnOverlap = true),
        )
        // Tap slightly above/beside age label (within generous 24px touch slop) wins FETCH_DOT_AGE
        assertEquals(
            TemperatureOverlayLogic.Target.FETCH_DOT_AGE,
            TemperatureOverlayLogic.resolveTarget(dot, age, 118f, 70f, dotSlopPx = 24f, ageSlopPx = 24f, preferNearestOnOverlap = true),
        )
        // Hit closer to dot wins NOW_DOT
        assertEquals(
            TemperatureOverlayLogic.Target.NOW_DOT,
            TemperatureOverlayLogic.resolveTarget(dot, age, 115f, 105f, dotSlopPx = 24f, ageSlopPx = 24f, preferNearestOnOverlap = true),
        )
        // Outside both slops -> NONE
        assertEquals(
            TemperatureOverlayLogic.Target.NONE,
            TemperatureOverlayLogic.resolveTarget(dot, age, 200f, 200f, dotSlopPx = 24f, ageSlopPx = 24f, preferNearestOnOverlap = true),
        )
    }

    @Test
    fun `TemperatureOverlayLogic arbitrates three-way between dot, age label, and forecast delta label`() {
        val dot = TemperatureOverlayLogic.DotGeometry(centerX = 100f, centerY = 100f, radius = 6f)
        val age = TemperatureOverlayLogic.AgeLabelGeometry(
            bounds = GraphRect(88f, 76f, 112f, 92f),
            observedAtMs = 1_700_000_000_000L,
        )
        val delta = TemperatureOverlayLogic.DeltaLabelGeometry(
            bounds = GraphRect(220f, 30f, 340f, 48f),
        )
        assertEquals(
            TemperatureOverlayLogic.Target.FORECAST_DELTA,
            TemperatureOverlayLogic.resolveTarget(dot, age, 280f, 39f, delta = delta),
        )
        assertEquals(
            TemperatureOverlayLogic.Target.FORECAST_DELTA,
            TemperatureOverlayLogic.resolveTarget(dot, age, 280f, 27f, delta = delta),
        )
        assertEquals(
            TemperatureOverlayLogic.Target.NONE,
            TemperatureOverlayLogic.resolveTarget(dot, age, 280f, 20f, delta = delta),
        )
        assertEquals(
            TemperatureOverlayLogic.Target.NOW_DOT,
            TemperatureOverlayLogic.resolveTarget(dot, age, 100f, 100f, delta = delta),
        )
        assertEquals(
            TemperatureOverlayLogic.Target.FETCH_DOT_AGE,
            TemperatureOverlayLogic.resolveTarget(dot, age, 100f, 84f, delta = delta),
        )
    }

    @Test
    fun `TemperatureOverlayLogic arbitrates four-way with clickable NWS dominant station label`() {
        val dot = TemperatureOverlayLogic.DotGeometry(centerX = 100f, centerY = 100f, radius = 6f)
        val age = TemperatureOverlayLogic.AgeLabelGeometry(
            bounds = GraphRect(88f, 76f, 112f, 92f),
            observedAtMs = 1_700_000_000_000L,
        )
        val delta = TemperatureOverlayLogic.DeltaLabelGeometry(
            bounds = GraphRect(220f, 30f, 340f, 48f),
        )
        val dominant = TemperatureOverlayLogic.DominantStationLabelGeometry(
            bounds = GraphRect(10f, 120f, 160f, 140f),
            historyUrl = "https://www.weather.gov/wrh/timeseries?site=KNUQ",
        )

        // Exact hit inside dominant station box wins
        assertEquals(
            TemperatureOverlayLogic.Target.DOMINANT_STATION,
            TemperatureOverlayLogic.resolveTarget(dot, age, 85f, 130f, delta = delta, dominantStation = dominant),
        )
        // Mouse slop hit just below dominant station box wins
        assertEquals(
            TemperatureOverlayLogic.Target.DOMINANT_STATION,
            TemperatureOverlayLogic.resolveTarget(dot, age, 85f, 143f, delta = delta, dominantStation = dominant),
        )
        // Outside mouse slop misses
        assertEquals(
            TemperatureOverlayLogic.Target.NONE,
            TemperatureOverlayLogic.resolveTarget(dot, age, 85f, 148f, delta = delta, dominantStation = dominant),
        )
        // Null dominant station (non-NWS actuals) falls through to NONE
        assertEquals(
            TemperatureOverlayLogic.Target.NONE,
            TemperatureOverlayLogic.resolveTarget(dot, age, 85f, 130f, delta = delta, dominantStation = null),
        )
        // Touch overlap near the left edge of a wide dominant label picks DOMINANT_STATION over a nearby dot
        val closeDot = TemperatureOverlayLogic.DotGeometry(centerX = 20f, centerY = 160f, radius = 6f)
        assertEquals(
            TemperatureOverlayLogic.Target.DOMINANT_STATION,
            TemperatureOverlayLogic.resolveTarget(
                dot = closeDot,
                age = null,
                x = 18f,
                y = 146f,
                dotSlopPx = 24f,
                preferNearestOnOverlap = true,
                dominantStation = dominant,
                dominantStationSlopPx = 16f,
            ),
        )
    }

    @Test
    fun `TemperatureOverlayLogic selects official stations first and falls back to personal when none exist`() {
        val nowMs = 1_700_000_000_000L
        val contrib = BlendContribution(
            stationId = "KNUQ",
            stationName = "Moffett Field",
            stationType = StationType.OFFICIAL,
            distanceKm = 3.5f,
            lastReadingMs = nowMs,
            rawTemp = 65f,
            resolvedTemp = 65f,
            sourceKind = "observed",
            ageMs = 5 * 60_000L,
            weight = 1.0,
            weightShare = 0.8,
            isSynthetic = false,
        )
        val breakdown = BlendBreakdown(nowMs, 65f, "blend", listOf(contrib))
        val pws = ObservationReading(
            stationId = "PWS1",
            stationName = "Backyard",
            temperature = 68f,
            condition = "Clear",
            timestamp = nowMs,
            fetchedAt = nowMs,
            locationLat = 37.42,
            locationLon = -122.08,
            distanceKm = 1.0f,
            stationType = StationType.PERSONAL,
            api = "NWS",
        )
        val official = ObservationReading(
            stationId = "KNUQ",
            stationName = "Moffett Field",
            temperature = 65f,
            condition = "Clear",
            timestamp = nowMs,
            fetchedAt = nowMs,
            locationLat = 37.42,
            locationLon = -122.08,
            distanceKm = 3.5f,
            stationType = StationType.OFFICIAL,
            api = "NWS",
        )

        val both = TemperatureOverlayLogic.selectNowDotStations(listOf(breakdown), listOf(pws, official), WeatherSource.NWS)
        assertNotNull(both)
        assertTrue(both!!.officialOnly)
        assertEquals(listOf("KNUQ"), both.shown.map { it.stationId })

        val pwsOnly = TemperatureOverlayLogic.selectNowDotStations(listOf(breakdown), listOf(pws), WeatherSource.NWS)
        assertNotNull(pwsOnly)
        assertFalse(pwsOnly!!.officialOnly)
        assertEquals(listOf("PWS1"), pwsOnly.shown.map { it.stationId })
    }

    @Test
    fun `CloudScrubLogic picks nearest point inside plot and clamps pill inside bounds`() {
        val xs = listOf(10f, 60f, 110f, 160f)
        assertEquals(2, CloudScrubLogic.nearestIndex(xs, 98f, 100f, graphTop = 20f, graphBottom = 200f))
        assertNull(CloudScrubLogic.nearestIndex(xs, 98f, 10f, graphTop = 20f, graphBottom = 200f))

        // Near top edge -> flips below point
        val flipped = CloudScrubLogic.placePill(
            pointX = 10f,
            pointY = 25f,
            pillWidth = 80f,
            pillHeight = 24f,
            containerWidth = 200f,
            graphTop = 20f,
            graphBottom = 200f,
            verticalGapPx = 8f,
            edgeMarginPx = 4f,
        )
        assertEquals(4f, flipped.left, 0.01f)
        assertEquals(33f, flipped.top, 0.01f)
    }

    @Test
    fun `RadarStripHitTest resolves shower text inside strip and ignores taps above strip`() {
        val frame = RadarFrameRow(
            locationLat = 37.4,
            locationLon = -122.0,
            frameTimeMs = 1_700_000_000_000L,
            red = 0,
            green = 200,
            blue = 0,
            alpha = 220,
            stationRain = false,
            fetchedAt = 1_700_000_000_000L,
        )
        val tick = RadarTicks.Tick(
            left = 40f,
            right = 60f,
            heightDp = 12f,
            argb = 0xFF00C800L,
            shape = RadarTicks.Shape.DROP,
            kind = com.weatherwidget.shared.radar.RadarRain.Kind.RAIN,
            frame = frame,
        )
        val hit = RadarStripHitTest.detailAt(
            marks = listOf(tick),
            xPx = 50f,
            yPx = 190f,
            stripTop = 170f,
            stripBottom = 200f,
            slopPx = 8f,
            zone = ZoneId.of("America/Los_Angeles"),
        )
        assertNotNull(hit)
        assertNull(
            RadarStripHitTest.detailAt(
                marks = listOf(tick),
                xPx = 50f,
                yPx = 100f,
                stripTop = 170f,
                stripBottom = 200f,
                slopPx = 8f,
            ),
        )
    }
}
