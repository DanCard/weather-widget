package com.weatherwidget.shared.graph

/**
 * Shared tiny `— Dew point` legend for tall / fullscreen Hourly Temperature graphs on Android and
 * desktop (`plans/261227-hourly-dew-point-legend.md`).
 *
 * Shown only when:
 * 1. The plot height meets [MIN_PLOT_HEIGHT_DP] (hides on compact 1–2 row home-screen widgets and
 *    shrunken desktop windows; shows on tall 3+/4-row widgets, Android fullscreen, and normal/tall
 *    desktop windows).
 * 2. At least part of [DewPointSeries.Series] is visible inside `[minTemp, maxTemp]` within
 *    `[windowStartMs, windowEndMs]` (keeps dry days clean when the curve is clipped below the axis).
 * 3. [GraphEmptySpaceFinder] finds an unobstructed slot (lowest priority — placed after every other
 *    annotation so it never displaces temperature, NOW, delta, station, or borrowed-actuals labels).
 */
object DewPointLegend {
    /** Minimum plot height (dp) to show the legend (tall widgets, fullscreen, normal desktop). */
    const val MIN_PLOT_HEIGHT_DP: Float = 180f

    /** Quiet tiny text size (sp), matching the small tier of [DominantStationLabel]. */
    const val FONT_SIZE_SP: Float = 9f

    /** Short muted-teal swatch line immediately left of the text. */
    const val SWATCH_WIDTH_DP: Float = 10f
    const val SWATCH_GAP_DP: Float = 4f
    const val SWATCH_STROKE_DP: Float = 1.5f

    /** Minimum clearance padding (dp) around the combined swatch + text box. */
    const val PAD_DP: Float = 4f

    /** Alpha over [DewPointSeries.LINE_ARGB] (`#4DD0E1`). */
    const val ALPHA: Float = 0.80f

    /**
     * Right-hugging first, mirroring [DominantStationLabel.X_FRACTIONS] so the pink station label
     * stays top-left and the teal dew-point legend balances in open space on the right (falling
     * back to left / interior anchors when the right side is occupied).
     */
    val X_FRACTIONS: List<Float> = listOf(0.92f, 0.78f, 0.08f, 0.22f, 0.65f, 0.35f, 0.50f)

    data class Placement(
        val text: String,
        val box: GraphRect,
        val swatchStartX: Float,
        val swatchEndX: Float,
        val swatchY: Float,
        val textLeftX: Float,
        val textBaselineY: Float,
        val textTopY: Float,
    )

    /**
     * Returns true when [series] has at least one drawn segment within `[windowStartMs, windowEndMs]`
     * whose dew-point value enters `[minTemp, maxTemp]`.
     */
    fun hasVisibleCurve(
        series: DewPointSeries.Series,
        windowStartMs: Long,
        windowEndMs: Long,
        minTemp: Float,
        maxTemp: Float,
    ): Boolean {
        if (series.isEmpty || windowEndMs <= windowStartMs || maxTemp <= minTemp) return false
        return segmentGroupVisible(series.observedSegments, windowStartMs, windowEndMs, minTemp, maxTemp) ||
            segmentGroupVisible(series.forecastSegments, windowStartMs, windowEndMs, minTemp, maxTemp)
    }

    private fun segmentGroupVisible(
        segments: List<List<DewPointSeries.Point>>,
        windowStartMs: Long,
        windowEndMs: Long,
        minTemp: Float,
        maxTemp: Float,
    ): Boolean {
        for (seg in segments) {
            if (seg.size < 2) continue
            for (i in 0 until seg.size - 1) {
                val a = seg[i]
                val b = seg[i + 1]
                if (b.timeMs < windowStartMs || a.timeMs > windowEndMs) continue
                val span = (b.timeMs - a.timeMs).coerceAtLeast(1L).toFloat()
                val t0 = ((maxOf(a.timeMs, windowStartMs) - a.timeMs) / span).coerceIn(0f, 1f)
                val t1 = ((minOf(b.timeMs, windowEndMs) - a.timeMs) / span).coerceIn(0f, 1f)
                val y0 = a.dewPointF + (b.dewPointF - a.dewPointF) * t0
                val y1 = a.dewPointF + (b.dewPointF - a.dewPointF) * t1
                val segMin = minOf(y0, y1)
                val segMax = maxOf(y0, y1)
                if (segMax >= minTemp && segMin <= maxTemp) return true
            }
        }
        return false
    }

    /**
     * Computes a collision-free [Placement] for the `— Dew point` legend, or null when gated out
     * (compact plot height, empty/clipped-off dew-point curve, blank text, or no unobstructed room).
     */
    fun place(
        text: String,
        series: DewPointSeries.Series,
        plotHeightDp: Float,
        windowStartMs: Long,
        windowEndMs: Long,
        minTemp: Float,
        maxTemp: Float,
        plot: GraphRect,
        drawnBounds: List<GraphRect>,
        curveYsAt: (Float) -> List<Float>,
        textMetrics: GraphEmptySpaceFinder.Metrics,
        swatchWidthPx: Float,
        swatchGapPx: Float,
        padPx: Float,
        vetoBounds: List<GraphRect> = emptyList(),
    ): Placement? {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return null
        if (!plotHeightDp.isFinite() || plotHeightDp < MIN_PLOT_HEIGHT_DP) return null
        if (!hasVisibleCurve(series, windowStartMs, windowEndMs, minTemp, maxTemp)) return null
        if (textMetrics.width <= 0f || textMetrics.height <= 0f) return null

        val combinedMetrics = GraphEmptySpaceFinder.Metrics(
            width = swatchWidthPx + swatchGapPx + textMetrics.width,
            ascent = textMetrics.ascent,
            descent = textMetrics.descent,
        )
        val slot = GraphEmptySpaceFinder.find(
            plot = plot,
            drawnBounds = drawnBounds,
            curveYsAt = curveYsAt,
            metrics = combinedMetrics,
            padPx = padPx,
            xFractions = X_FRACTIONS,
            vetoBounds = vetoBounds,
        ) ?: return null

        val swatchStartX = slot.box.left
        val swatchEndX = swatchStartX + swatchWidthPx
        val swatchY = (slot.box.top + slot.box.bottom) / 2f
        val textLeftX = swatchEndX + swatchGapPx
        return Placement(
            text = cleanText,
            box = slot.box,
            swatchStartX = swatchStartX,
            swatchEndX = swatchEndX,
            swatchY = swatchY,
            textLeftX = textLeftX,
            textBaselineY = slot.baselineY,
            textTopY = slot.box.top,
        )
    }
}
