package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

@Category(ShortDuration::class)
class FetchDotLabelTest {

    private val zone = ZoneId.of("America/Los_Angeles")

    private fun ms(hour: Int, minute: Int, second: Int = 0): Long =
        LocalDateTime.of(2026, 12, 6, hour, minute, second).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `minutes under an hour format as Nm`() {
        assertEquals("17m", FetchDotLabel.formatAgeLabel(17, spanHours = 4))
        assertEquals("0m", FetchDotLabel.formatAgeLabel(0, spanHours = 4))
    }

    @Test
    fun `whole hours omit the minutes part`() {
        assertEquals("1h", FetchDotLabel.formatAgeLabel(60, spanHours = 4))
        assertEquals("2h", FetchDotLabel.formatAgeLabel(120, spanHours = 4))
    }

    @Test
    fun `hours with remainder show both parts`() {
        assertEquals("1h 5m", FetchDotLabel.formatAgeLabel(65, spanHours = 4))
        assertEquals("3h 1m", FetchDotLabel.formatAgeLabel(181, spanHours = 4))
    }

    @Test
    fun `wide window past the max span suppresses the label`() {
        assertNull(FetchDotLabel.formatAgeLabel(17, spanHours = 13))
        assertEquals("17m", FetchDotLabel.formatAgeLabel(17, spanHours = 12)) // boundary is inclusive
    }

    @Test
    fun `negative age suppresses the label`() {
        assertNull(FetchDotLabel.formatAgeLabel(-1, spanHours = 4))
    }

    @Test
    fun `ageDetails computes clock times, fetched time, and deduplicated stations`() {
        val details = FetchDotLabel.ageDetails(
            observedAtMs = ms(10, 20),
            nowMs = ms(10, 40),
            newestStations = listOf("KSJC", " ", "KNUQ", "KSJC"),
            fetchedAtMs = ms(10, 36),
            zoneId = zone,
            locale = Locale.US,
        )!!
        assertEquals(20L, details.ageMinutes)
        assertEquals("20m", details.ageLabel)
        assertEquals("10:40 am", details.nowTimeText)
        assertEquals("10:20 am", details.observedTimeText)
        assertEquals("10:36 am", details.fetchedTimeText)
        assertEquals(listOf("KSJC", "KNUQ"), details.newestStations)
    }

    @Test
    fun `ageDetails omits fetchedTimeText when fetchedAtMs is null or non-positive`() {
        assertNull(
            FetchDotLabel.ageDetails(
                observedAtMs = ms(10, 20),
                nowMs = ms(10, 40),
                fetchedAtMs = null,
                zoneId = zone,
                locale = Locale.US,
            )!!.fetchedTimeText,
        )
        assertNull(
            FetchDotLabel.ageDetails(
                observedAtMs = ms(10, 20),
                nowMs = ms(10, 40),
                fetchedAtMs = 0L,
                zoneId = zone,
                locale = Locale.US,
            )!!.fetchedTimeText,
        )
    }

    @Test
    fun `ageDetails handles zero minutes and multi-hour ages`() {
        val zero = FetchDotLabel.ageDetails(
            observedAtMs = ms(10, 40),
            nowMs = ms(10, 40),
            zoneId = zone,
            locale = Locale.US,
        )!!
        assertEquals(0L, zero.ageMinutes)
        assertEquals("0m", zero.ageLabel)

        val hourPlus = FetchDotLabel.ageDetails(
            observedAtMs = ms(9, 35),
            nowMs = ms(10, 40),
            zoneId = zone,
            locale = Locale.US,
        )!!
        assertEquals(65L, hourPlus.ageMinutes)
        assertEquals("1h 5m", hourPlus.ageLabel)
        assertEquals("9:35 am", hourPlus.observedTimeText)
    }

    @Test
    fun `ageDetails includes seconds when sub-minute truncation differs from whole-minute subtraction`() {
        val details = FetchDotLabel.ageDetails(
            observedAtMs = ms(10, 35, 40),
            nowMs = ms(10, 47, 10),
            zoneId = zone,
            locale = Locale.US,
        )!!
        assertEquals(11L, details.ageMinutes)
        assertEquals("11m", details.ageLabel)
        assertEquals("10:47:10 am", details.nowTimeText)
        assertEquals("10:35:40 am", details.observedTimeText)
    }

    @Test
    fun `ageDetails returns null for future or non-positive timestamps`() {
        assertNull(FetchDotLabel.ageDetails(observedAtMs = ms(10, 45), nowMs = ms(10, 40), zoneId = zone, locale = Locale.US))
        assertNull(FetchDotLabel.ageDetails(observedAtMs = 0L, nowMs = ms(10, 40), zoneId = zone, locale = Locale.US))
    }

    @Test
    fun `valueSideGapPx clears wide age labels and falls back to baseSideGapPx when narrow or absent`() {
        assertEquals(
            4f,
            FetchDotLabel.valueSideGapPx(baseSideGapPx = 4f, dotRadiusPx = 3f, ageLabelWidthPx = null, clearancePx = 1f),
            0.001f,
        )
        assertEquals(
            4f,
            FetchDotLabel.valueSideGapPx(baseSideGapPx = 4f, dotRadiusPx = 3f, ageLabelWidthPx = 10f, clearancePx = 1f),
            0.001f,
        )
        // ageWidth=30 -> half=15, minus dotRadius=3 + clearance=1 => 13 > baseSideGap=4
        assertEquals(
            13f,
            FetchDotLabel.valueSideGapPx(baseSideGapPx = 4f, dotRadiusPx = 3f, ageLabelWidthPx = 30f, clearancePx = 1f),
            0.001f,
        )
    }

    @Test
    fun `placeAgeLabel places unobstructed label above the dot by default`() {
        val placement = FetchDotLabel.placeAgeLabel(
            centerX = 200f,
            dotY = 120f,
            dotRadius = 4f,
            padding = 4f,
            labelWidth = 36f,
            ascent = -16f,
            descent = 4f,
            bottomLimit = 260f,
        )
        assertTrue(placement.placeAbove)
        assertEquals(0, placement.displacementSteps)
        assertFalse(placement.drawLeaderLine)
        assertEquals(120f - 4f - 4f - 4f, placement.baselineY, 0.001f)
        assertEquals(182f, placement.bounds.left, 0.001f)
        assertEquals(218f, placement.bounds.right, 0.001f)
        assertTrue("Expected age bounds above dotY", placement.bounds.bottom < 120f)
    }

    @Test
    fun `placeAgeLabel flips below when above clips topLimit`() {
        val placement = FetchDotLabel.placeAgeLabel(
            centerX = 200f,
            dotY = 14f,
            dotRadius = 4f,
            padding = 4f,
            labelWidth = 36f,
            ascent = -16f,
            descent = 4f,
            bottomLimit = 260f,
        )
        assertFalse(placement.placeAbove)
        assertEquals(0, placement.displacementSteps)
        assertTrue("Expected age bounds below dotY", placement.bounds.top > 14f)
        assertTrue("Expected age bounds inside bottomLimit", placement.bounds.bottom <= 260f)
    }

    @Test
    fun `placeAgeLabel flips below when an obstacle blocks above`() {
        // Obstacle occupies the exact above slot around x=200, y=92..112.
        val obstacleAbove = GraphRect(175f, 88f, 225f, 114f)
        val placement = FetchDotLabel.placeAgeLabel(
            centerX = 200f,
            dotY = 120f,
            dotRadius = 4f,
            padding = 4f,
            labelWidth = 36f,
            ascent = -16f,
            descent = 4f,
            bottomLimit = 260f,
            existingBounds = listOf(obstacleAbove),
        )
        assertFalse(placement.placeAbove)
        assertEquals(0, placement.displacementSteps)
        assertTrue("Expected flipped bounds below dotY", placement.bounds.top > 120f)
    }

    @Test
    fun `placeAgeLabel bumps upward with leader line when above collides and below clips bottom`() {
        // Dot sits near bottomLimit=200 so below clips; obstacle sits just above the dot.
        val obstacleAbove = GraphRect(175f, 155f, 225f, 178f)
        val placement = FetchDotLabel.placeAgeLabel(
            centerX = 200f,
            dotY = 190f,
            dotRadius = 4f,
            padding = 4f,
            labelWidth = 36f,
            ascent = -16f,
            descent = 4f,
            bottomLimit = 200f,
            existingBounds = listOf(obstacleAbove),
            bumpStepPx = 6f,
        )
        assertTrue(placement.placeAbove)
        assertTrue("Expected upward displacement steps > 2", placement.displacementSteps > FetchDotLabel.DEFAULT_LEADER_LINE_MIN_STEPS)
        assertTrue(placement.drawLeaderLine)
        assertTrue("Expected bumped box to clear obstacle above", placement.bounds.bottom <= obstacleAbove.top)
        assertTrue("Expected bumped box to stay inside topLimit", placement.bounds.top >= GraphLabelArea.TOP)
    }

    @Test
    fun `placeAgeLabel supports Compose top-left convention with ascent=-height and descent=0`() {
        val placement = FetchDotLabel.placeAgeLabel(
            centerX = 150f,
            dotY = 100f,
            dotRadius = 4.5f,
            padding = 4f,
            labelWidth = 28f,
            ascent = -14f,
            descent = 0f,
            bottomLimit = 240f,
        )
        assertTrue(placement.placeAbove)
        assertEquals(100f - 4.5f - 4f - 14f, placement.bounds.top, 0.001f)
        assertEquals(100f - 4.5f - 4f, placement.bounds.bottom, 0.001f)
    }

    @Test
    fun `placeAgeLabel flips below when falling actualCurve crosses above candidate`() {
        // Steeply falling actual curve approaches (200, 140) from above (smaller y).
        val fallingActual = listOf(140f to 60f, 185f to 85f, 200f to 140f)
        val placement = FetchDotLabel.placeAgeLabel(
            centerX = 200f,
            dotY = 140f,
            dotRadius = 4.5f,
            padding = 4f,
            labelWidth = 36f,
            ascent = -16f,
            descent = 4f,
            bottomLimit = 260f,
            actualCurve = fallingActual,
            curvePadPx = 2f,
        )
        assertFalse("Falling actual curve through above slot should flip age label below", placement.placeAbove)
        assertEquals(0, placement.displacementSteps)
        assertFalse(placement.drawLeaderLine)
        assertTrue("Expected age bounds below dotY", placement.bounds.top > 140f)
    }

    @Test
    fun `placeAgeLabel stays above when rising actualCurve crosses below candidate`() {
        // Steeply rising actual curve approaches (200, 140) from below (larger y).
        val risingActual = listOf(140f to 220f, 185f to 195f, 200f to 140f)
        val placement = FetchDotLabel.placeAgeLabel(
            centerX = 200f,
            dotY = 140f,
            dotRadius = 4.5f,
            padding = 4f,
            labelWidth = 36f,
            ascent = -16f,
            descent = 4f,
            bottomLimit = 260f,
            actualCurve = risingActual,
            curvePadPx = 2f,
        )
        assertTrue("Rising actual curve through below slot should keep age label above", placement.placeAbove)
        assertTrue("Expected age bounds above dotY", placement.bounds.bottom < 140f)
    }

    @Test
    fun `placeAgeLabel stays above when actualCurve approaches flat at dotY`() {
        val flatActual = listOf(100f to 140f, 180f to 140f, 200f to 140f)
        val placement = FetchDotLabel.placeAgeLabel(
            centerX = 200f,
            dotY = 140f,
            dotRadius = 4.5f,
            padding = 4f,
            labelWidth = 36f,
            ascent = -16f,
            descent = 4f,
            bottomLimit = 260f,
            actualCurve = flatActual,
            curvePadPx = 2f,
        )
        assertTrue("Flat actual curve at dotY should not false-trigger above collision", placement.placeAbove)
    }

    @Test
    fun `placeAgeLabel prefers avoiding actualCurve over otherCurves when both sides hit a curve`() {
        val fallingActual = listOf(180f to 80f, 200f to 140f)
        val forecastBelow = listOf(150f to 160f, 250f to 160f)
        val placement = FetchDotLabel.placeAgeLabel(
            centerX = 200f,
            dotY = 140f,
            dotRadius = 4.5f,
            padding = 4f,
            labelWidth = 36f,
            ascent = -16f,
            descent = 4f,
            bottomLimit = 260f,
            actualCurve = fallingActual,
            otherCurves = listOf(forecastBelow),
            curvePadPx = 2f,
        )
        assertFalse(
            "Avoiding solid same-color actual curve should outrank avoiding dashed forecast curve",
            placement.placeAbove,
        )
    }

    @Test
    fun `placeAgeLabel flips below when actualCurve is clear and otherCurves crosses above`() {
        val flatActual = listOf(100f to 140f, 200f to 140f)
        val forecastAbove = listOf(150f to 120f, 250f to 120f)
        val placement = FetchDotLabel.placeAgeLabel(
            centerX = 200f,
            dotY = 140f,
            dotRadius = 4.5f,
            padding = 4f,
            labelWidth = 36f,
            ascent = -16f,
            descent = 4f,
            bottomLimit = 260f,
            actualCurve = flatActual,
            otherCurves = listOf(forecastAbove),
            curvePadPx = 2f,
        )
        assertFalse("Forecast curve through above slot should flip age label below", placement.placeAbove)
    }

    @Test
    fun `placeAgeLabel prioritizes obstacle avoidance over actualCurve avoidance`() {
        val fallingActual = listOf(180f to 80f, 200f to 140f)
        // Obstacle occupies the below slot right under dotY=140.
        val obstacleBelow = GraphRect(175f, 148f, 225f, 172f)
        val placement = FetchDotLabel.placeAgeLabel(
            centerX = 200f,
            dotY = 140f,
            dotRadius = 4.5f,
            padding = 4f,
            labelWidth = 36f,
            ascent = -16f,
            descent = 4f,
            bottomLimit = 260f,
            existingBounds = listOf(obstacleBelow),
            actualCurve = fallingActual,
            curvePadPx = 2f,
        )
        assertTrue(
            "Text obstacle below must outrank actual curve above so labels never overlap text",
            placement.placeAbove,
        )
    }
}
