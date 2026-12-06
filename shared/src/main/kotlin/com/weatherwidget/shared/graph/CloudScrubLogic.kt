package com.weatherwidget.shared.graph

import kotlin.math.abs

/**
 * Shared nearest-point selection and readout pill placement for Cloud Cover hover/touch scrubbing.
 */
object CloudScrubLogic {
    data class PillPosition(val left: Float, val top: Float)

    /** Returns the index of the plotted curve point horizontally closest to [pointerX], or null if empty. */
    fun nearestIndex(
        pointXs: List<Float>,
        pointerX: Float,
        pointerY: Float,
        graphTop: Float,
        graphBottom: Float,
    ): Int? {
        if (pointXs.isEmpty() || pointerY !in graphTop..graphBottom) return null
        return pointXs.indices.minByOrNull { abs(pointXs[it] - pointerX) }
    }

    /** Places the scrub pill above the curve dot (flipping below if near [graphTop]), clamped horizontally. */
    fun placePill(
        pointX: Float,
        pointY: Float,
        pillWidth: Float,
        pillHeight: Float,
        containerWidth: Float,
        graphTop: Float,
        graphBottom: Float,
        verticalGapPx: Float,
        edgeMarginPx: Float,
    ): PillPosition {
        val maxLeft = (containerWidth - pillWidth - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        val left = (pointX - pillWidth / 2f).coerceIn(edgeMarginPx, maxLeft)
        val aboveY = pointY - pillHeight - verticalGapPx
        val top = if (aboveY >= graphTop) {
            aboveY
        } else {
            (pointY + verticalGapPx).coerceAtMost((graphBottom - pillHeight).coerceAtLeast(graphTop))
        }
        return PillPosition(left = left, top = top)
    }
}
