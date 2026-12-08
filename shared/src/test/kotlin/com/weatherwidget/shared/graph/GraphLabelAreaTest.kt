package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category

/** `plans/261027-shared-graph-label-top-limit.md`: one label area. */
@Category(ShortDuration::class)
class GraphLabelAreaTest {

    @Test
    fun `the label area starts at the canvas top, not the plot top`() {
        assertEquals(GraphRect(0f, 0f, 511f, 412f), GraphLabelArea.rect(511f, 412f))
    }

    @Test
    fun `headerBandBottomPx scales row center plus half tallest item into bitmap px`() {
        // Fold-4 unfolded: center=15dp, 24dp icon * 1.35x = 32.4dp -> 31.2dp * 0.855354 px/dp = 26.687px
        val bottomPx = GraphLabelArea.headerBandBottomPx(
            rowCenterDp = 15f,
            tallestItemDp = 24f * 1.35f,
            unitScalePx = 2.625f * 0.32585f,
        )
        assertEquals(31.2f * 2.625f * 0.32585f, bottomPx, 0.01f)
    }

    @Test
    fun `contextRect starts below headerBandBottomPx and clamps to TOP when zero`() {
        assertEquals(GraphRect(0f, 26.7f, 566f, 351.8f), GraphLabelArea.contextRect(566f, 351.8f, 26.7f))
        assertEquals(GraphRect(0f, 0f, 566f, 351.8f), GraphLabelArea.contextRect(566f, 351.8f, -5f))
    }
}
