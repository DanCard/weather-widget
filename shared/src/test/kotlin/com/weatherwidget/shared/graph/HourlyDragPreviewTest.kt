package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class HourlyDragPreviewTest {
    @Test
    fun `preview offset stays strictly continuous across step crossing and async bitmap swap`() {
        val pxPerHour = 100f
        var stateOffset = 0
        var renderedOffset = 0
        var dragAccum = 0f

        // Drag left 95 px (still within hour 0) -> bitmap translates -95 px.
        dragAccum -= 95f
        val s1 = HourlyDragPreview.stepDrag(dragAccum, pxPerHour)
        assertEquals(0, s1.stepCount)
        assertEquals(-95f, HourlyDragPreview.previewOffsetPx(dragAccum, stateOffset, renderedOffset, pxPerHour), 0.001f)

        // Drag another 10 px (-105 px total) -> crosses 1 hour while renderedOffset is STILL 0.
        dragAccum -= 10f
        val s2 = HourlyDragPreview.stepDrag(dragAccum, pxPerHour)
        assertEquals(1, s2.stepCount)
        stateOffset += s2.stepCount
        dragAccum = s2.remainingAccumPx
        assertEquals(-5f, dragAccum, 0.001f)
        // Visual position of hour 0 in bitmap must continue smoothly to -105 px (NO snap back to -5 px!).
        assertEquals(-105f, HourlyDragPreview.previewOffsetPx(dragAccum, stateOffset, renderedOffset, pxPerHour), 0.001f)

        // Drag another 15 px (-120 px total) while async render for hour 1 is still in flight.
        dragAccum -= 15f
        val beforeSwapScreenXOfHour0 = 0f + HourlyDragPreview.previewOffsetPx(dragAccum, stateOffset, renderedOffset, pxPerHour)
        assertEquals(-120f, beforeSwapScreenXOfHour0, 0.001f)

        // Async bitmap for hour 1 lands: hour 0 is now drawn at x = -100 px inside the new bitmap.
        renderedOffset = 1
        val afterSwapPreview = HourlyDragPreview.previewOffsetPx(dragAccum, stateOffset, renderedOffset, pxPerHour)
        assertEquals(-20f, afterSwapPreview, 0.001f)
        val afterSwapScreenXOfHour0 = -100f + afterSwapPreview
        assertEquals("zero visual jump on bitmap handoff", beforeSwapScreenXOfHour0, afterSwapScreenXOfHour0, 0.001f)
    }

    @Test
    fun `finger lift while final render is in flight holds exact offset until bitmap lands`() {
        val pxPerHour = 80f
        val stateOffset = 3
        var renderedOffset = 1
        // Finger lifted: dragAccum resets to 0, but renderedOffset lags by 2 hours -> hold -160 px.
        assertEquals(-160f, HourlyDragPreview.previewOffsetPx(0f, stateOffset, renderedOffset, pxPerHour), 0.001f)
        // Final render lands -> offset cleanly returns to 0 px.
        renderedOffset = 3
        assertEquals(0f, HourlyDragPreview.previewOffsetPx(0f, stateOffset, renderedOffset, pxPerHour), 0.001f)
    }
}
