package com.weatherwidget.widget.handlers

import android.content.Context
import com.weatherwidget.R
import com.weatherwidget.shared.graph.GraphLabelArea
import com.weatherwidget.shared.util.HeaderButtons
import com.weatherwidget.shared.util.HeaderFit
import com.weatherwidget.widget.ZoomWindow
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * The hourly header's scale and shared fit ([HeaderFit]), resolved once from the header state for
 * [TemperatureViewBinder].
 */
internal object TemperatureHeaderFit {
    data class Resolved(
        val headerScale: Float,
        val headerButtons: HeaderButtons.Want,
        val deltaLabelText: String,
        val measured: HeaderFit.Measured,
        val fit: HeaderFit.Plan,
    )

    fun resolve(
        context: Context,
        header: TemperatureWidgetState.HeaderState,
        widthDp: Int,
        numRows: Int,
        zoom: ZoomWindow,
        centerTime: LocalDateTime,
        today: LocalDate,
    ): Resolved {
        val headerScale = HeaderWidthChecker.computeHeaderScale(
            context = context,
            widthDp = widthDp,
            apiSourceText = header.sourceIndicator,
            apiTextSizeDp = HeaderConstants.apiTextSizeDp(numRows),
            currentTempText = header.currentTemp,
            deltaText = header.deltaText,
            precipText = header.precipProbability,
            precipTextSizeDp = header.precipTextSizeDp,
            allApiSourceLabels = header.allApiSourceLabels,
        )
        val headerButtons = HeaderButtons.hourly(
            observationsInView = HeaderButtons.hourlyObservationsInView(
                centre = centerTime,
                backHours = zoom.backHours,
                forwardHours = zoom.forwardHours,
                today = today,
            ),
            fullscreen = true,
        )

        val deltaLabelText = context.getString(R.string.header_delta_from_yesterday)
        val measured = HeaderWidthChecker.measureHeader(
            context = context,
            widthDp = widthDp,
            headerScale = headerScale,
            apiSourceText = header.sourceIndicator,
            apiTextSizeDp = HeaderConstants.apiTextSizeDp(numRows),
            currentTempText = header.currentTemp,
            currentTempSizeDp = header.currentTempSizeDp,
            deltaText = if (header.isDeltaVisible) header.deltaText else null,
            deltaLabelText = deltaLabelText,
            precipText = if (header.isPrecipVisible) header.precipProbability else null,
            precipTextSizeDp = header.precipTextSizeDp,
            dateText = header.dateText.takeIf { HeaderRemoteViewsBinder.canPositionHeaderDate() },
            includeIcon = header.iconRes != 0,
            baseButtons = headerButtons.baseButtons,
            wantHome = headerButtons.wantHome,
            wantMonths = headerButtons.wantMonths,
            wantFullscreen = headerButtons.wantFullscreen,
            allApiSourceLabels = header.allApiSourceLabels,
            fogLiftText = header.fogLiftText,
        )
        return Resolved(headerScale, headerButtons, deltaLabelText, measured, HeaderFit.resolve(measured))
    }

    /**
     * Where the RemoteViews header row stops covering the graph bitmap, in bitmap px from its top.
     */
    fun headerBandBottomPx(
        context: Context,
        resolved: Resolved,
        header: TemperatureWidgetState.HeaderState,
        bitmapScale: Float,
    ): Float {
        val density = context.resources.displayMetrics.density
        val textScale = resolved.headerScale
        val tallestDp = maxOf(
            header.currentTempSizeDp * textScale,
            HeaderConstants.WEATHER_ICON_SIZE_DP * textScale,
            if (resolved.fit.showRain) header.precipTextSizeDp * resolved.headerScale else 0f,
            if (resolved.fit.showDate) HeaderConstants.DATE_TEXT_SIZE_DP * textScale else 0f,
            HeaderConstants.CENTER_ICON_SIZE_DP,
        )
        return GraphLabelArea.headerBandBottomPx(
            rowCenterDp = HEADER_ROW_CENTER_DP,
            tallestItemDp = tallestDp,
            unitScalePx = density * bitmapScale,
        )
    }

    /**
     * The header row's vertical centre, in dp below the bitmap top (`widget_weather.xml`).
     * `widget_root` has `padding="0dp"` and `graph_view` fills `match_parent`, so bitmap y = 0 is
     * the widget top. `current_weather_container` sits at `marginTop="0dp"` with 50dp touch zones
     * whose children use `layout_gravity="center_vertical"` and `layout_marginTop="-10dp"`, putting
     * their vertical centre at `(50 - h)/2 - 10 + h/2 = 15dp` (top-right cluster: 13dp; center
     * buttons: 12dp). Verified on Fold-4 `widget-392.png` (sun icon ink 1.5–30.9dp, 62.8° text ink
     * 5.7–23.2dp at 1.35x header scale).
     */
    internal const val HEADER_ROW_CENTER_DP = 15f
}
