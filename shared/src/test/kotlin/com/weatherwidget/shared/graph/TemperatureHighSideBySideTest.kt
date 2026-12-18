package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Verifies side-by-side placement for coincident/near-coincident peak high labels (`ACTUAL_HIGH`
 * paired with a forecast `HIGH` / `FORECAST_HIGH` / `PAST_FORECAST_HIGH`) and the shared
 * `minTopPx` header-band ceiling (`plans/261218-actual-high-side-by-side-forecast-high.md`).
 */
@Category(ShortDuration::class)
class TemperatureHighSideBySideTest {

    private class FixedMetrics(
        private val charWidth: Float = 16f,
        override val ascent: Float = -36f,
        override val descent: Float = 9f,
    ) : LabelTextMetrics {
        override fun width(text: String, isFuture: Boolean): Float = text.length * charWidth
    }

    private fun runEngine(
        hours: List<HourData>,
        widthPx: Int = 640,
        heightPx: Int = 520,
        density: Float = 1.5f,
        headerBandBottomPx: Float = 40f,
        hasHeaderOverlay: Boolean = true,
        metrics: LabelTextMetrics = FixedMetrics(),
    ): List<PlacedLabel> {
        val graphTop = if (hasHeaderOverlay) 16f * density else 2f * density
        val graphBottom = heightPx - 54f * density
        val graphHeight = graphBottom - graphTop
        val minTopPx = if (hasHeaderOverlay) headerBandBottomPx else GraphLabelArea.TOP
        val allTemps = hours.flatMap { listOfNotNull(it.temperature, it.actualTemperature) }
        val scale = TemperatureAxisScale.compute(
            temps = allTemps,
            graphHeightPx = graphHeight,
            topHeadroomPx = TemperatureAxisScale.topHeadroomPx(
                labelHeightPx = metrics.height,
                unitScalePx = density,
                graphTopPx = graphTop,
                minLabelTopPx = minTopPx,
            ),
            bottomHeadroomPx = TemperatureAxisScale.bottomHeadroomPx(
                labelHeightPx = metrics.height,
                unitScalePx = density,
            ),
        )
        val tempToY = { t: Float ->
            graphTop + graphHeight * (1f - (t - scale.minTemp) / scale.tempRange)
        }
        val minEpoch = hours.first().dateTime.toEpochSecond(ZoneOffset.UTC)
        val maxEpoch = hours.last().dateTime.toEpochSecond(ZoneOffset.UTC)
        val spanHours = ((maxEpoch - minEpoch) / 3600f).coerceAtLeast(1f)
        val hourWidth = widthPx.toFloat() / spanHours

        val originalPoints = hours.map { h ->
            val x = ((h.dateTime.toEpochSecond(ZoneOffset.UTC) - minEpoch) / 3600f) * hourWidth
            x to tempToY(h.actualTemperature ?: h.temperature)
        }
        val forecastPoints = hours.map { h ->
            val x = ((h.dateTime.toEpochSecond(ZoneOffset.UTC) - minEpoch) / 3600f) * hourWidth
            x to tempToY(h.temperature)
        }
        val effectiveActualEndIndex = hours.indexOfLast { it.actualTemperature != null }
        val actualVisiblePoints = if (effectiveActualEndIndex >= 0) originalPoints.take(effectiveActualEndIndex + 1) else emptyList()
        val fetchTime = if (effectiveActualEndIndex >= 0) hours[effectiveActualEndIndex].dateTime else null
        val observedAt = fetchTime?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli()

        return TemperatureLabelEngine.computePlacements(
            hours = hours,
            widthPx = widthPx,
            heightPx = heightPx,
            density = density,
            originalPoints = originalPoints,
            forecastPoints = forecastPoints,
            actualVisiblePoints = actualVisiblePoints,
            transitionX = null, // fully-past window, like Pixel 7 Pro widget 88
            fetchDotX = null,
            lastObservedTemp = null,
            observedAt = observedAt,
            effectiveActualEndIndex = effectiveActualEndIndex,
            fetchTime = fetchTime,
            numColumns = hours.size,
            tempToY = tempToY,
            metrics = metrics,
            useCelsius = false,
            minTopPx = minTopPx,
        )
    }

    /** Builds a 16-hour past window (12p..4a) with a sharp peak near 3p (index 12 with 15-min steps). */
    private fun buildWidget88LikeHours(
        forecastPeak: Float = 61f,
        actualPeak: Float = 60.9f,
        peakHourOffset: Int = 3,
        actualPeakMinuteShift: Long = 0L,
    ): List<HourData> {
        val start = LocalDateTime.of(2026, 12, 17, 12, 0)
        // 15-minute cadence so the peak at +3h sits at index 12 (> LEFT_EDGE_START_WINDOW = 8),
        // matching live 5–15 min observed history in widget 88.
        val steps = 16 * 4
        return (0..steps).map { step ->
            val dt = start.plusMinutes(step * 15L)
            val hoursFromPeak = (step * 15L - peakHourOffset * 60L) / 60f
            val fTemp = when {
                hoursFromPeak < 0f -> (forecastPeak - kotlin.math.abs(hoursFromPeak) * 1.2f).coerceAtLeast(43f)
                else -> (forecastPeak - hoursFromPeak * 1.8f).coerceAtLeast(43f)
            }
            val actualHoursFromPeak = (step * 15L - (peakHourOffset * 60L + actualPeakMinuteShift)) / 60f
            val aTemp = when {
                actualHoursFromPeak < 0f -> (actualPeak - kotlin.math.abs(actualHoursFromPeak) * 1.6f).coerceAtLeast(40.8f)
                else -> (actualPeak - actualHoursFromPeak * 1.9f).coerceAtLeast(40.8f)
            }
            HourData(
                dateTime = dt,
                temperature = fTemp,
                actualTemperature = aTemp,
                isActual = true,
                isObservedActual = true,
                label = if (dt.minute == 0) "${dt.hour}" else "",
                showLabel = dt.minute == 0,
            )
        }
    }

    @Test
    fun `Pixel 7 Pro widget 88 coincident 60_9 actual high sits side by side right of 61 forecast high below header`() {
        val metrics = FixedMetrics()
        val headerBandBottomPx = 40.5f // 27dp * 1.5
        val placements = runEngine(
            hours = buildWidget88LikeHours(forecastPeak = 61f, actualPeak = 60.9f),
            headerBandBottomPx = headerBandBottomPx,
            hasHeaderOverlay = true,
            metrics = metrics,
        )

        val forecastHigh = placements.find { it.role == TemperatureRole.HIGH }
        val actualHigh = placements.find { it.role == TemperatureRole.ACTUAL_HIGH }
        assertNotNull("Expected forecast HIGH (61°), got $placements", forecastHigh)
        assertNotNull("Expected ACTUAL_HIGH (60.9°), got $placements", actualHigh)

        val fHalfW = metrics.width(forecastHigh!!.text, forecastHigh.isFuture) / 2f
        val aHalfW = metrics.width(actualHigh!!.text, actualHigh.isFuture) / 2f
        val fRight = forecastHigh.x + fHalfW
        val aLeft = actualHigh.x - aHalfW
        val aTop = actualHigh.baselineY + metrics.ascent
        // Peak at +3h out of 16h on widthPx=640 -> x = 120.
        val expectedPeakX = (3f / 16f) * 640f
        val gapCenterX = (fRight + aLeft) / 2f

        assertTrue("ACTUAL_HIGH top ($aTop) must stay below headerBandBottomPx ($headerBandBottomPx)", aTop >= headerBandBottomPx - 0.5f)
        assertTrue("ACTUAL_HIGH ($aLeft) should sit to the right of forecast HIGH ($fRight)", aLeft >= fRight + 4f)
        assertTrue("Forecast HIGH should shift left of peak (${forecastHigh.x} < $expectedPeakX)", forecastHigh.x < expectedPeakX)
        assertTrue("ACTUAL_HIGH should sit right of peak (${actualHigh.x} > $expectedPeakX)", actualHigh.x > expectedPeakX)
        assertEquals("Gap between the pair should center on the peak", expectedPeakX, gapCenterX, 1f)
        assertEquals("Side-by-side highs should share baseline", forecastHigh.baselineY, actualHigh.baselineY, 0.5f)
        assertFalse("Side-by-side ACTUAL_HIGH must not draw a vertical leader line", actualHigh.drawLeaderLine)
        assertEquals("sideBySideAbove", actualHigh.reason)
    }

    @Test
    fun `Desktop and Fullscreen with minTopPx 0 places coincident 60_9 side by side instead of dropping it`() {
        val metrics = FixedMetrics()
        val placements = runEngine(
            hours = buildWidget88LikeHours(forecastPeak = 61f, actualPeak = 60.9f),
            headerBandBottomPx = 0f,
            hasHeaderOverlay = false,
            metrics = metrics,
        )

        val forecastHigh = placements.find { it.role == TemperatureRole.HIGH }
        val actualHigh = placements.find { it.role == TemperatureRole.ACTUAL_HIGH }
        assertNotNull("Expected forecast HIGH (61°), got $placements", forecastHigh)
        assertNotNull("ACTUAL_HIGH (60.9°) should be placed side-by-side rather than dropped", actualHigh)

        val aTop = actualHigh!!.baselineY + metrics.ascent
        assertTrue("ACTUAL_HIGH top ($aTop) must stay on screen (>= 0)", aTop >= 0f)
        assertEquals("sideBySideAbove", actualHigh.reason)
        assertFalse(actualHigh.drawLeaderLine)
    }

    @Test
    fun `peak near right edge slides actual high to the left side of forecast high`() {
        val metrics = FixedMetrics()
        val placements = runEngine(
            hours = buildWidget88LikeHours(forecastPeak = 61f, actualPeak = 60.9f, peakHourOffset = 14),
            headerBandBottomPx = 40.5f,
            hasHeaderOverlay = true,
            metrics = metrics,
        )

        val forecastHigh = placements.find { it.role == TemperatureRole.HIGH }!!
        val actualHigh = placements.find { it.role == TemperatureRole.ACTUAL_HIGH }!!
        val fLeft = forecastHigh.x - metrics.width(forecastHigh.text, forecastHigh.isFuture) / 2f
        val aRight = actualHigh.x + metrics.width(actualHigh.text, actualHigh.isFuture) / 2f

        assertTrue("ACTUAL_HIGH right ($aRight) should sit left of forecast HIGH left ($fLeft)", aRight <= fLeft - 4f)
        assertEquals("sideBySideAbove", actualHigh.reason)
    }

    @Test
    fun `offset peaks preserve chronological left-to-right order when both sides have room`() {
        val metrics = FixedMetrics()
        // Peak near center (hour 8 of 16), with actual peak 30 min BEFORE forecast peak -> actual sits LEFT.
        val actualFirst = runEngine(
            hours = buildWidget88LikeHours(forecastPeak = 61f, actualPeak = 60.9f, peakHourOffset = 8, actualPeakMinuteShift = -30L),
            headerBandBottomPx = 40.5f,
            hasHeaderOverlay = true,
            metrics = metrics,
        )
        val f1 = actualFirst.find { it.role == TemperatureRole.HIGH }!!
        val a1 = actualFirst.find { it.role == TemperatureRole.ACTUAL_HIGH }!!
        assertTrue("Earlier actual peak (${a1.x}) should sit left of later forecast peak (${f1.x})", a1.x < f1.x)
        assertEquals("sideBySideAbove", a1.reason)

        // Actual peak 30 min AFTER forecast peak -> actual sits RIGHT.
        val actualSecond = runEngine(
            hours = buildWidget88LikeHours(forecastPeak = 61f, actualPeak = 60.9f, peakHourOffset = 8, actualPeakMinuteShift = +30L),
            headerBandBottomPx = 40.5f,
            hasHeaderOverlay = true,
            metrics = metrics,
        )
        val f2 = actualSecond.find { it.role == TemperatureRole.HIGH }!!
        val a2 = actualSecond.find { it.role == TemperatureRole.ACTUAL_HIGH }!!
        assertTrue("Later actual peak (${a2.x}) should sit right of earlier forecast peak (${f2.x})", a2.x > f2.x)
        assertEquals("sideBySideAbove", a2.reason)
    }

    @Test
    fun `side by side avoids a rising forecast curve on the preferred side and picks the open side`() {
        // Direct placer test: forecast HIGH sits at x=300, y=50..95; forecast curve rises into
        // y=60 on the right (x=340..460), while the left side (x=140..260) is open sky.
        val widthPx = 640
        val heightPx = 400
        val ascent = -36f
        val descent = 9f
        val forecastHighBox = GraphRect(276f, 50f, 324f, 95f)
        val metas = mutableListOf(
            PlacedLabelMeta(forecastHighBox, isValleyBelow = false, role = TemperatureRole.HIGH, temperature = 61f),
        )
        val results = mutableListOf<PlacedLabel>()
        val geometry = ResolvedLabelGeometry(
            index = 10, role = TemperatureRole.ACTUAL_HIGH, rawTemperature = 60.9f, displayTemperature = 60.9f,
            label = "60.9°", isFuture = false, isValley = false, isEssential = true,
            sx = 300f, sy = 98f, textWidth = 80f, clampedX = 300f,
        )
        val candidate = TempLabelCandidate(
            index = 10, role = TemperatureRole.ACTUAL_HIGH, labelTemps = List(20) { 60.9f },
            rawTemperature = 60.9f, forceForecastSeries = false,
        )
        ActualExtremePlacers.place(
            placeAbove = true,
            widthPx = widthPx,
            heightPx = heightPx,
            density = 1f,
            actualVisiblePoints = listOf(100f to 200f, 300f to 98f, 350f to 160f),
            forecastPoints = listOf(100f to 200f, 300f to 96f, 380f to 60f, 500f to 55f),
            candidate = candidate,
            geometry = geometry,
            labelAscent = ascent,
            labelDescent = descent,
            drawnLabelMetas = metas,
            drawnIconBounds = emptyList(),
            reservedHardBounds = emptyList(),
            idx = 10,
            temps = List(20) { 60.9f },
            resultPlacements = results,
            minTopPx = 40f,
        )

        val placed = results.singleOrNull()
        assertNotNull("Expected side-by-side placement on the open left side", placed)
        assertTrue("Should avoid rising forecast on right and pick left (x=${placed!!.x})", placed.x + 40f <= forecastHighBox.left)
        assertEquals("sideBySideAbove", placed.reason)
    }

    @Test
    fun `vertical stack above blocker is rejected when it would enter header band and both sides are blocked`() {
        val widthPx = 220 // Narrow enough that neither side of a centered blocker fits an 80px label.
        val heightPx = 400
        val ascent = -36f
        val descent = 9f
        val forecastHighBox = GraphRect(80f, 45f, 140f, 90f)
        val metas = mutableListOf(
            PlacedLabelMeta(forecastHighBox, isValleyBelow = false, role = TemperatureRole.HIGH, temperature = 61f),
        )
        val results = mutableListOf<PlacedLabel>()
        val geometry = ResolvedLabelGeometry(
            index = 5, role = TemperatureRole.ACTUAL_HIGH, rawTemperature = 60.9f, displayTemperature = 60.9f,
            label = "60.9°", isFuture = false, isValley = false, isEssential = true,
            sx = 110f, sy = 92f, textWidth = 80f, clampedX = 110f,
        )
        val candidate = TempLabelCandidate(
            index = 5, role = TemperatureRole.ACTUAL_HIGH, labelTemps = List(10) { 60.9f },
            rawTemperature = 60.9f, forceForecastSeries = false,
        )
        ActualExtremePlacers.place(
            placeAbove = true,
            widthPx = widthPx,
            heightPx = heightPx,
            density = 1f,
            actualVisiblePoints = listOf(20f to 160f, 110f to 92f, 200f to 160f),
            forecastPoints = listOf(20f to 160f, 110f to 91f, 200f to 160f),
            candidate = candidate,
            geometry = geometry,
            labelAscent = ascent,
            labelDescent = descent,
            drawnLabelMetas = metas,
            drawnIconBounds = emptyList(),
            reservedHardBounds = emptyList(),
            idx = 5,
            temps = List(10) { 60.9f },
            resultPlacements = results,
            minTopPx = 40f,
        )

        assertNull("Must drop rather than climb above minTopPx into the header band", results.singleOrNull())
    }

    @Test
    fun `warmer actual high with sharp-peak forecast high never stacks forecast high into header`() {
        val metrics = FixedMetrics()
        val headerBandBottomPx = 40.5f
        // Actual peak (61.2°) is slightly warmer than forecast peak (61°), so ACTUAL_HIGH places first.
        val placements = runEngine(
            hours = buildWidget88LikeHours(forecastPeak = 61f, actualPeak = 61.2f),
            headerBandBottomPx = headerBandBottomPx,
            hasHeaderOverlay = true,
            metrics = metrics,
        )

        val forecastHigh = placements.find { it.role == TemperatureRole.HIGH }
        val actualHigh = placements.find { it.role == TemperatureRole.ACTUAL_HIGH }
        assertNotNull("Expected ACTUAL_HIGH (61.2°)", actualHigh)
        assertNotNull("Expected forecast HIGH (61°)", forecastHigh)

        val fTop = forecastHigh!!.baselineY + metrics.ascent
        val aTop = actualHigh!!.baselineY + metrics.ascent
        assertTrue("Forecast HIGH top ($fTop) must stay below headerBandBottomPx ($headerBandBottomPx)", fTop >= headerBandBottomPx - 0.5f)
        assertTrue("ACTUAL_HIGH top ($aTop) must stay below headerBandBottomPx ($headerBandBottomPx)", aTop >= headerBandBottomPx - 0.5f)
    }
}
