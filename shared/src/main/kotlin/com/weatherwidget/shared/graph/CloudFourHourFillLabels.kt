package com.weatherwidget.shared.graph

import kotlin.math.abs

/**
 * Computes non-overlapping per-hour cloud percentage labels for narrow (<= 4 hour) views.
 *
 * Shared between Android (`CloudCoverGraphRenderer`) and Desktop (`CloudCoverGraph`) so both
 * platforms apply identical bounds, padding, and nearby-label avoidance rules.
 */
object CloudFourHourFillLabels {

    data class Placement(
        val index: Int,
        val text: String,
        val box: GraphRect,
    )

    fun select(
        spanHours: Int,
        points: List<ValueLabelEngine.GraphPoint>,
        values: List<Int>,
        graphTop: Float,
        graphBottom: Float,
        widthPx: Float,
        marginPx: Float,
        padPx: Float,
        labelHeightPx: Float,
        hourWidthPx: Float,
        measureText: (String) -> Float,
        existingObstacles: List<GraphRect>,
        existingLabelCentersX: List<Float>,
    ): List<Placement> {
        if (spanHours > 4 || points.isEmpty()) return emptyList()
        val obstacles = existingObstacles.toMutableList()
        val result = mutableListOf<Placement>()

        for (i in points.indices) {
            val ptX = points[i].x
            val ptY = points[i].y
            if (existingLabelCentersX.any { abs(it - ptX) < hourWidthPx * 0.4f }) continue

            val text = "${values[i].coerceIn(0, 100)}%"
            val boxW = measureText(text)
            val left = (ptX - boxW / 2f).coerceIn(marginPx, (widthPx - boxW - marginPx).coerceAtLeast(marginPx))
            val aboveTop = ptY - labelHeightPx - padPx
            val belowTop = ptY + padPx
            val candidateTop = when {
                aboveTop >= graphTop -> aboveTop
                belowTop + labelHeightPx <= graphBottom -> belowTop
                else -> continue
            }
            val candidate = GraphRect(left, candidateTop, left + boxW, candidateTop + labelHeightPx)
            val padded = GraphRect(
                candidate.left - padPx,
                candidate.top - padPx,
                candidate.right + padPx,
                candidate.bottom + padPx,
            )
            if (obstacles.none { it.left < padded.right && it.right > padded.left && it.top < padded.bottom && it.bottom > padded.top }) {
                result.add(Placement(index = i, text = text, box = candidate))
                obstacles.add(candidate)
            }
        }
        return result
    }
}
