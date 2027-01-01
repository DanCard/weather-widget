package com.weatherwidget.widget

import com.weatherwidget.shared.graph.HourlyFooterLayoutPlanner
import com.weatherwidget.shared.graph.HourlyGraphDefaults

/**
 * Encapsulates the geometry coordinates and bounds of the precipitation graph.
 * Extracted from [PrecipitationGraphRenderer].
 */
data class PrecipGraphGeometry(
    val widthPx: Int,
    val heightPx: Int,
    val graphTop: Float,
    val graphBottom: Float,
    val graphHeight: Float,
    val footerBottomInset: Float,
) {
    companion object {
        fun compute(
            widthPx: Int,
            heightPx: Int,
            labelScale: Float,
            showHourlyIcons: Boolean,
            footerIconSize: Float,
            dpToPx: (Float) -> Float,
            topPaddingDp: Float,
            hourLabelTextHeightPx: Float = footerIconSize,
            stackedFooter: Boolean = false,
            textBlankAboveInkPx: Float = 0f,
            minGraphTopPx: Float = 0f,
        ): PrecipGraphGeometry {
            val topPadding = dpToPx(topPaddingDp * labelScale)
            val labelHeight = dpToPx(HourlyGraphDefaults.BOTTOM_LABEL_HEIGHT_DP * labelScale)
            val footerBottomInset = dpToPx(HourlyGraphDefaults.FOOTER_BOTTOM_INSET_DP)
            val stackedIconGapPx = dpToPx(HourlyGraphDefaults.FOOTER_STACKED_ICON_GAP_DP * labelScale)

            val graphTop = maxOf(topPadding, minGraphTopPx)
            val graphBottom =
                if (showHourlyIcons) {
                    val footerBandHeight = HourlyFooterLayoutPlanner.bandHeightPx(
                        stacked = stackedFooter,
                        drawsIcons = true,
                        textHeightPx = hourLabelTextHeightPx,
                        iconSizePx = footerIconSize,
                        stackedIconGapPx = stackedIconGapPx,
                        textBlankAboveInkPx = textBlankAboveInkPx,
                    )
                    heightPx - footerBandHeight - footerBottomInset
                } else {
                    heightPx - labelHeight
                }
            val graphHeight = (graphBottom - graphTop).coerceAtLeast(1f)
            return PrecipGraphGeometry(
                widthPx = widthPx,
                heightPx = heightPx,
                graphTop = graphTop,
                graphBottom = graphBottom,
                graphHeight = graphHeight,
                footerBottomInset = footerBottomInset,
            )
        }
    }
}
