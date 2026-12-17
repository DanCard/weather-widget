package com.weatherwidget.shared.graph

/**
 * Shared Y-axis scaling for the hourly temperature graph across Android widgets, Android
 * full-screen, and Desktop (`plans/261207-hourly-temp-vertical-stretch.md`).
 *
 * Replaces fixed degree buffers (`max(10%, 3°)` top, `max(3%, 2.5°)` bottom) with **pixel-based
 * label headroom**: the hottest visible point lands `topHeadroomPx` below `graphTop` and the
 * coldest lands `bottomHeadroomPx` above `graphBottom`, so tall canvases (Fold-4 fullscreen,
 * Desktop windows) and zoomed-in narrow-range windows stretch cleanly top-to-bottom while peak
 * and trough temperature labels keep exact clearance.
 *
 * Nearly-flat series (`rawRange < MIN_SPAN_DEGREES`) expand symmetrically to `MIN_SPAN_DEGREES`
 * so tiny 0.2–1° ripples are not exaggerated into steep cliffs.
 */
object TemperatureAxisScale {
    const val DEFAULT_FALLBACK_MIN_TEMP = 0f
    const val DEFAULT_FALLBACK_MAX_TEMP = 100f

    /** Minimum temperature span (°F) before padding, preventing flat curves from exaggerating noise. */
    const val MIN_SPAN_DEGREES = 4f

    private const val MIN_INNER_HEIGHT_PX = 1f

    /** Maximum share of plot height either top or bottom headroom may claim on ultra-short canvases. */
    const val MAX_HEADROOM_FRACTION = 0.22f

    /**
     * Bottom curve clearance fraction on ultra-short canvases where full label headroom cannot fit
     * above the footer (`bottomHeadroomPx > graphHeightPx * MAX_HEADROOM_FRACTION`). Keeps the
     * trough strictly above the footer while letting the label placer flip the trough label above
     * the curve rather than half-lifting it onto the footer text.
     */
    const val COMPACT_BOTTOM_FRACTION = 0.04f

    /** Extra vertical breathing room (dp) added beyond label height + above/below curve gap. */
    const val TOP_EXTRA_BREATHING_DP = 4f
    /**
     * Negative extra bottom padding (dp) trimming invisible font ascent/descent whitespace baked
     * into `labelHeightPx` so the hourly temperature trough and its low label sit tighter above
     * the footer icons without overlapping them.
     *
     * Stacked footers (tall canvases >= `STACKED_FOOTER_MIN_HEIGHT_DP`) have more vertical/horizontal
     * breathing room around their icons than compact inline rows, so they use a larger negative trim.
     */
    const val BOTTOM_EXTRA_BREATHING_INLINE_DP = -6f
    const val BOTTOM_EXTRA_BREATHING_STACKED_DP = -12f

    /** Top padding (dp) when the header sits above the graph canvas (Android fullscreen, Desktop). */
    const val HEADER_ABOVE_TOP_PADDING_DP = 2f

    /** Top padding (dp) when Android's RemoteViews header overlays the top of the graph bitmap. */
    const val WIDGET_OVERLAY_TOP_PADDING_DP = 16f

    data class Range(
        val minTemp: Float,
        val maxTemp: Float,
        val tempRange: Float,
    )

    /**
     * Top headroom (px) below `graphTopPx` above the hottest point so the peak label stays cleanly
     * below `minLabelTopPx` (`y >= minLabelTopPx + TOP_EXTRA_BREATHING_DP`) without double-counting
     * `graphTopPx` (e.g. Android home-screen widgets' `16 dp` `WIDGET_OVERLAY_TOP_PADDING_DP`).
     *
     * Pass `minLabelTopPx = 0f` when the header sits above the canvas (Desktop, Android Fullscreen),
     * or `headerBandBottomPx` when an overlaying RemoteViews header covers the bitmap top strip.
     */
    fun topHeadroomPx(
        labelHeightPx: Float,
        unitScalePx: Float,
        graphTopPx: Float = 0f,
        minLabelTopPx: Float = 0f,
    ): Float {
        val fromCanvasTop =
            minLabelTopPx.coerceAtLeast(0f) +
                labelHeightPx +
                (GraphLabelPlacementUtils.TEMP_PREFERRED_ABOVE_GAP_DP + TOP_EXTRA_BREATHING_DP) * unitScalePx
        return (fromCanvasTop - graphTopPx.coerceAtLeast(0f)).coerceAtLeast(0f)
    }

    /** Bottom headroom (px) below the coldest point so the trough label stays cleanly above the footer. */
    fun bottomHeadroomPx(
        labelHeightPx: Float,
        unitScalePx: Float,
        stackedFooter: Boolean = false,
    ): Float {
        val extraDp = if (stackedFooter) BOTTOM_EXTRA_BREATHING_STACKED_DP else BOTTOM_EXTRA_BREATHING_INLINE_DP
        return (labelHeightPx + (GraphLabelPlacementUtils.PREFERRED_BELOW_GAP_DP + extraDp) * unitScalePx)
            .coerceAtLeast(0f)
    }

    /**
     * Computes `(minTemp, maxTemp, tempRange)` so that `spanMax` maps to `graphTop + effectiveTop`
     * and `spanMin` maps to `graphBottom - effectiveBottom` under the standard projection:
     * `yAt(t) = graphTop + graphHeight * (1f - (t - minTemp) / tempRange)`.
     */
    fun compute(
        temps: Collection<Float>,
        graphHeightPx: Float,
        topHeadroomPx: Float,
        bottomHeadroomPx: Float,
        minSpanDegrees: Float = MIN_SPAN_DEGREES,
    ): Range {
        val finite = temps.filter { it.isFinite() }
        val rawMin = finite.minOrNull() ?: DEFAULT_FALLBACK_MIN_TEMP
        val rawMax = finite.maxOrNull() ?: DEFAULT_FALLBACK_MAX_TEMP
        val rawRange = (rawMax - rawMin).coerceAtLeast(0f)

        val safeMinSpan = minSpanDegrees.coerceAtLeast(1f)
        val spanMin: Float
        val spanMax: Float
        if (rawRange < safeMinSpan) {
            val extra = (safeMinSpan - rawRange) / 2f
            spanMin = rawMin - extra
            spanMax = rawMax + extra
        } else {
            spanMin = rawMin
            spanMax = rawMax
        }
        val span = (spanMax - spanMin).coerceAtLeast(1f)

        val safeHeight = graphHeightPx.coerceAtLeast(MIN_INNER_HEIGHT_PX)
        val maxHeadroom = safeHeight * MAX_HEADROOM_FRACTION
        val clampedTop = topHeadroomPx.coerceIn(0f, maxHeadroom)
        val clampedBottom = if (bottomHeadroomPx > maxHeadroom) {
            (safeHeight * COMPACT_BOTTOM_FRACTION).coerceIn(0f, maxHeadroom)
        } else {
            bottomHeadroomPx.coerceAtLeast(0f)
        }
        val innerHeight = (safeHeight - clampedTop - clampedBottom).coerceAtLeast(MIN_INNER_HEIGHT_PX)

        val degreesPerPx = span / innerHeight
        val minTemp = spanMin - clampedBottom * degreesPerPx
        val maxTemp = spanMax + clampedTop * degreesPerPx
        val tempRange = (maxTemp - minTemp).coerceAtLeast(1f)
        return Range(minTemp = minTemp, maxTemp = maxTemp, tempRange = tempRange)
    }

    /**
     * Extracts finite temperatures from time-ordered `(timeMs, temp)` samples that fall within
     * `[windowStartMs, windowEndMs]`, plus linear edge interpolations when a segment crosses
     * `windowStartMs` or `windowEndMs`. Prevents off-screen lookback context (e.g. Desktop's
     * 6-day actuals blend lookback) from blowing out the Y-axis scale of a narrower window.
     */
    fun visibleSeriesTemps(
        samples: List<Pair<Long, Float>>,
        windowStartMs: Long,
        windowEndMs: Long,
    ): List<Float> {
        if (samples.isEmpty() || windowEndMs < windowStartMs) return emptyList()
        val result = ArrayList<Float>(samples.size)
        var prevTime: Long? = null
        var prevTemp: Float? = null
        for ((time, temp) in samples) {
            if (!temp.isFinite()) continue
            val pt = prevTime
            val pv = prevTemp
            if (pt != null && pv != null && time > pt) {
                if (pt < windowStartMs && time > windowStartMs) {
                    val frac = (windowStartMs - pt).toFloat() / (time - pt).toFloat()
                    result += pv + (temp - pv) * frac
                }
                if (pt < windowEndMs && time > windowEndMs) {
                    val frac = (windowEndMs - pt).toFloat() / (time - pt).toFloat()
                    result += pv + (temp - pv) * frac
                }
            }
            if (time in windowStartMs..windowEndMs) {
                result += temp
            }
            prevTime = time
            prevTemp = temp
        }
        return result
    }
}
