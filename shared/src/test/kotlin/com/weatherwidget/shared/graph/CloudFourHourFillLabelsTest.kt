package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class CloudFourHourFillLabelsTest {

    private val points = (0..4).map { i ->
        ValueLabelEngine.GraphPoint(x = 50f + i * 100f, y = 100f)
    }
    private val values = listOf(20, 40, 60, 80, 50)

    @Test
    fun `places labels at unlabeled hours when there is room`() {
        val placed = CloudFourHourFillLabels.select(
            spanHours = 4,
            points = points,
            values = values,
            graphTop = 0f,
            graphBottom = 200f,
            widthPx = 500f,
            marginPx = 2f,
            padPx = 4f,
            labelHeightPx = 14f,
            hourWidthPx = 100f,
            measureText = { 30f },
            existingObstacles = emptyList(),
            existingLabelCentersX = emptyList(),
        )
        assertEquals(listOf(0, 1, 2, 3, 4), placed.map { it.index })
        assertEquals(listOf("20%", "40%", "60%", "80%", "50%"), placed.map { it.text })
    }

    @Test
    fun `skips hours that already have a label so no duplicates are drawn`() {
        val placed = CloudFourHourFillLabels.select(
            spanHours = 4,
            points = points,
            values = values,
            graphTop = 0f,
            graphBottom = 200f,
            widthPx = 500f,
            marginPx = 2f,
            padPx = 4f,
            labelHeightPx = 14f,
            hourWidthPx = 100f,
            measureText = { 30f },
            existingObstacles = emptyList(),
            existingLabelCentersX = listOf(150f, 350f),
        )
        assertEquals(listOf(0, 2, 4), placed.map { it.index })
    }

    @Test
    fun `skips hours where a nearby obstacle overlaps`() {
        // Obstacle covering both above and below at x=250 (index 2)
        val obstacle = GraphRect(220f, 70f, 280f, 130f)
        val placed = CloudFourHourFillLabels.select(
            spanHours = 4,
            points = points,
            values = values,
            graphTop = 0f,
            graphBottom = 200f,
            widthPx = 500f,
            marginPx = 2f,
            padPx = 4f,
            labelHeightPx = 14f,
            hourWidthPx = 100f,
            measureText = { 30f },
            existingObstacles = listOf(obstacle),
            existingLabelCentersX = emptyList(),
        )
        assertEquals(listOf(0, 1, 3, 4), placed.map { it.index })
    }

    @Test
    fun `labels an hour when a nearby other-series label is only an obstacle and does not overlap`() {
        // Mirrors the actual-curve label sitting just left of an hour, well above the forecast
        // point: it is passed as an obstacle (not a labeled-hour center) and must not block x=350.
        val actualLabel = GraphRect(320f, 20f, 350f, 34f)
        val placed = CloudFourHourFillLabels.select(
            spanHours = 4,
            points = points,
            values = values,
            graphTop = 0f,
            graphBottom = 200f,
            widthPx = 500f,
            marginPx = 2f,
            padPx = 4f,
            labelHeightPx = 14f,
            hourWidthPx = 100f,
            measureText = { 30f },
            existingObstacles = listOf(actualLabel),
            existingLabelCentersX = emptyList(),
        )
        assertTrue(3 in placed.map { it.index })
    }

    @Test
    fun `returns empty when spanHours is greater than 4`() {
        val placed = CloudFourHourFillLabels.select(
            spanHours = 6,
            points = points,
            values = values,
            graphTop = 0f,
            graphBottom = 200f,
            widthPx = 500f,
            marginPx = 2f,
            padPx = 4f,
            labelHeightPx = 14f,
            hourWidthPx = 100f,
            measureText = { 30f },
            existingObstacles = emptyList(),
            existingLabelCentersX = emptyList(),
        )
        assertTrue(placed.isEmpty())
    }
}
