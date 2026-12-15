package com.weatherwidget.widget.handlers

import android.graphics.Bitmap
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.HourData
import com.weatherwidget.widget.ZoomWindow

internal data class TemperatureWidgetState(
    val appWidgetId: Int,
    val numRows: Int,
    val widthDp: Int,
    val header: HeaderState,
    val graph: GraphState,
    val warning: SourceWarningState?,
    val displaySource: WeatherSource,
    val zoom: ZoomWindow,
    val hourlyOffset: Int,
) {
    data class HeaderState(
        val sourceIndicator: String,
        val iconRes: Int,
        /** True when [iconRes] is an active rain-now dot icon (`rainNow != null`). */
        val isRainingNow: Boolean = false,
        val currentTemp: String?,
        val currentTempSizeDp: Float,
        val deltaText: String?,
        val deltaColor: Int,
        val precipProbability: String?,
        val precipTextSizeDp: Float,
        val isPrecipVisible: Boolean,
        val isCurrentTempVisible: Boolean,
        val isDeltaVisible: Boolean,
        val isStaleEstimate: Boolean,
        val allApiSourceLabels: List<String> = emptyList(),
        val dateText: String? = null,
        val fogLiftText: String? = null,
    )

    data class GraphState(
        val useGraph: Boolean,
        val bitmap: Bitmap?,
        val hourData: List<HourData>,
        /**
         * The 1-row text layout (`!useGraph`). Never true for a failed graph render: with
         * [useGraph] set and [bitmap] null the binder leaves the previous bitmap on screen.
         */
        val showTextMode: Boolean,
    )

    data class SourceWarningState(
        val warning: ApiSourceWarningHelper.SourceWarning,
    )
}
