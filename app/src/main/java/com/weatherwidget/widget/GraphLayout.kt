package com.weatherwidget.widget

import android.content.Context
import android.util.Log
import android.util.TypedValue
import com.weatherwidget.shared.graph.ForecastDeltaLine
import com.weatherwidget.shared.graph.HourData
import com.weatherwidget.shared.graph.HourlyFooterLayoutPlanner
import com.weatherwidget.shared.graph.HourlyGraphDefaults
import com.weatherwidget.shared.graph.TemperatureAxisScale
import java.time.LocalDateTime

object GraphLayout {
    private const val TAG = "TempGraphRenderer"
    private const val GRAPH_TO_FOOTER_GAP_DP = -1f
    private const val MIN_GRAPH_HEIGHT_DP = 1f

    data class Layout(
        val topPadding: Float,
        val iconSize: Int,
        val footerTop: Float,
        val graphTop: Float,
        val graphBottom: Float,
        val graphHeight: Float,
        val iconTopPad: Float,
        val stackedFooter: Boolean = false,
    )

    fun computeScaling(
        hours: List<HourData>,
        graphHeightPx: Float,
        topHeadroomPx: Float,
        bottomHeadroomPx: Float,
        appliedDelta: Float? = null,
        includeGhost: Boolean = false,
        ghostFrom: LocalDateTime? = null,
        extraTemps: List<Float> = emptyList(),
    ): Triple<Float, Float, Float> {
        val allTemps = ArrayList<Float>(hours.size * 2 + extraTemps.size)
        for (h in hours) {
            if (h.temperature.isFinite()) allTemps += h.temperature
            h.actualTemperature?.takeIf { it.isFinite() }?.let { allTemps += it }
        }
        if (includeGhost && ForecastDeltaLine.drawsGhost(appliedDelta)) {
            val delta = ForecastDeltaLine.effectiveDelta(appliedDelta)
            for (h in hours) {
                if (h.temperature.isFinite() && (ghostFrom == null || !h.dateTime.isBefore(ghostFrom))) {
                    allTemps += h.temperature + delta
                }
            }
        }
        for (t in extraTemps) {
            if (t.isFinite()) allTemps += t
        }

        val range = TemperatureAxisScale.compute(
            temps = allTemps,
            graphHeightPx = graphHeightPx,
            topHeadroomPx = topHeadroomPx,
            bottomHeadroomPx = bottomHeadroomPx,
        )
        Log.v(
            TAG,
            "Scaling: graphHeightPx=$graphHeightPx topHeadroomPx=$topHeadroomPx bottomHeadroomPx=$bottomHeadroomPx " +
                "minTemp=${range.minTemp}, maxTemp=${range.maxTemp}, tempRange=${range.tempRange}",
        )
        return Triple(range.minTemp, range.maxTemp, range.tempRange)
    }

    // Compact/widget canvases reserve a single inline row (<hour><a|p><icon>); very tall canvases
    // (>= HourlyGraphDefaults.STACKED_FOOTER_MIN_HEIGHT_DP, shared HourlyFooterLayoutPlanner) stack
    // the weather icon above the label.
    fun computeLayout(
        context: Context,
        heightPx: Int,
        labelScale: Float,
        footerIconSize: Float,
        hourLabelTextHeightPx: Float = footerIconSize,
        stackedFooter: Boolean = HourlyFooterRenderer.shouldStack(
            heightPx = heightPx,
            density = context.resources.displayMetrics.density,
            labelScale = labelScale,
        ),
        textBlankAboveInkPx: Float = 0f,
        hasHeaderOverlay: Boolean = true,
    ): Layout {
        val topPaddingDp = if (hasHeaderOverlay) {
            TemperatureAxisScale.WIDGET_OVERLAY_TOP_PADDING_DP
        } else {
            TemperatureAxisScale.HEADER_ABOVE_TOP_PADDING_DP
        }
        val topPadding = dpToPx(context, topPaddingDp * labelScale)
        val bottomInset = dpToPx(context, HourlyGraphDefaults.FOOTER_BOTTOM_INSET_DP)
        val stackedIconGapPx = dpToPx(context, HourlyGraphDefaults.FOOTER_STACKED_ICON_GAP_DP * labelScale)
        val footerBandHeight = HourlyFooterLayoutPlanner.bandHeightPx(
            stacked = stackedFooter,
            drawsIcons = true,
            textHeightPx = hourLabelTextHeightPx,
            iconSizePx = footerIconSize,
            stackedIconGapPx = stackedIconGapPx,
            textBlankAboveInkPx = textBlankAboveInkPx,
        )
        val graphToFooterGapDp =
            if (stackedFooter) HourlyGraphDefaults.FOOTER_STACKED_TOP_GAP_DP else GRAPH_TO_FOOTER_GAP_DP

        val graphTop = topPadding
        val footerTop = heightPx - footerBandHeight - bottomInset
        val graphBottom = (footerTop - dpToPx(context, graphToFooterGapDp * labelScale)).coerceAtLeast(graphTop + MIN_GRAPH_HEIGHT_DP * labelScale)
        val graphHeight = (graphBottom - graphTop).coerceAtLeast(MIN_GRAPH_HEIGHT_DP * labelScale)
        Log.v(TAG, "Layout: heightPx=$heightPx, stacked=$stackedFooter, hasHeaderOverlay=$hasHeaderOverlay, footerTop=$footerTop, graphTop=$graphTop, graphBottom=$graphBottom, graphHeight=$graphHeight")
        return Layout(topPadding, footerIconSize.toInt(), footerTop, graphTop, graphBottom, graphHeight, iconTopPad = 0f, stackedFooter = stackedFooter)
    }

    private fun dpToPx(context: Context, dp: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, context.resources.displayMetrics)
}
