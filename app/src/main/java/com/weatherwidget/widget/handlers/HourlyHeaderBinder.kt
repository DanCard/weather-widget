package com.weatherwidget.widget.handlers

import android.content.Context
import android.widget.RemoteViews
import com.weatherwidget.R
import com.weatherwidget.shared.util.HeaderButton
import com.weatherwidget.shared.util.HeaderButtons
import com.weatherwidget.shared.util.HeaderFit

internal object HourlyHeaderBinder {

    data class HeaderResult(
        /** What the header shows ([HeaderFit]); [measured] is what it was resolved from. */
        val fit: HeaderFit.Plan,
        val measured: HeaderFit.Measured,
        /** [HeaderButtons.shown] for [fit]: what [positionCenterIcons] draws. */
        val shown: List<HeaderButton>,
        val isPrecipVisible: Boolean,
        val headerScale: Float,
    )

    fun bindHourlyHeader(
        context: Context,
        views: RemoteViews,
        appWidgetId: Int,
        /** [HeaderFit.LOG_TAG] view name: `cloud` or `precip`. */
        view: String,
        iconRes: Int,
        formattedTemp: String?,
        isPrecipVisible: Boolean,
        headerPrecipProbability: Int?,
        precipTextSizeDp: Float?,
        widthDp: Int,
        numRows: Int,
        sourceIndicator: String?,
        /** Which buttons the row wants ([HeaderButtons.hourly]). */
        buttons: HeaderButtons.Want,
        allApiSourceLabels: List<String> = emptyList(),
        dateText: String? = null,
        fogLiftText: String? = null,
    ): HeaderResult {
        val safeSourceIndicator = sourceIndicator ?: ""
        val headerScale = HeaderWidthChecker.computeHeaderScale(
            context = context,
            widthDp = widthDp,
            apiSourceText = safeSourceIndicator,
            apiTextSizeDp = HeaderConstants.apiTextSizeDp(numRows),
            currentTempText = formattedTemp,
            deltaText = null,
            precipText = if (isPrecipVisible && headerPrecipProbability != null) "$headerPrecipProbability%" else null,
            precipTextSizeDp = precipTextSizeDp,
            allApiSourceLabels = allApiSourceLabels,
        )

        val precipText = if (isPrecipVisible && headerPrecipProbability != null) "$headerPrecipProbability%" else null
        val measured = HeaderWidthChecker.measureHeader(
            context = context,
            widthDp = widthDp,
            headerScale = headerScale,
            apiSourceText = safeSourceIndicator,
            apiTextSizeDp = HeaderConstants.apiTextSizeDp(numRows),
            currentTempText = formattedTemp,
            currentTempSizeDp = HeaderConstants.CURRENT_TEMP_TEXT_SIZE_DP,
            deltaText = null,
            deltaLabelText = null,
            precipText = precipText,
            precipTextSizeDp = precipTextSizeDp,
            dateText = dateText.takeIf { HeaderRemoteViewsBinder.canPositionHeaderDate() },
            includeIcon = iconRes != 0,
            baseButtons = buttons.baseButtons,
            wantHome = buttons.wantHome,
            wantMonths = buttons.wantMonths,
            wantFullscreen = buttons.wantFullscreen,
            allApiSourceLabels = allApiSourceLabels,
            fogLiftText = fogLiftText,
        )
        val fit = HeaderFit.resolve(measured)
        HeaderFitPersistLog.record(context, appWidgetId, view, widthDp.toFloat(), headerScale, fit, measured)

        HeaderRemoteViewsBinder.bindApiSource(
            context = context,
            views = views,
            sourceText = safeSourceIndicator,
            textSizeDp = HeaderConstants.apiTextSizeDp(numRows),
            scale = headerScale,
        )
        views.setViewVisibility(R.id.api_touch_zone, android.view.View.VISIBLE)
        HeaderRemoteViewsBinder.bindScaledIcon(
            context = context,
            views = views,
            viewId = R.id.settings_icon,
            iconRes = R.drawable.ic_settings_gear,
            sizeDp = HeaderConstants.SETTINGS_ICON_SIZE_DP,
            scale = headerScale,
            tintColor = 0xAAFFFFFF.toInt(),
        )
        views.setViewVisibility(R.id.top_right_header_container, android.view.View.VISIBLE)

        HeaderRemoteViewsBinder.bindScaledIcon(
            context = context,
            views = views,
            viewId = R.id.weather_icon,
            iconRes = iconRes,
            sizeDp = HeaderConstants.WEATHER_ICON_SIZE_DP,
            scale = headerScale,
        )

        HeaderRemoteViewsBinder.bindCurrentTemp(
            context = context,
            views = views,
            formattedTemp = formattedTemp,
            scale = headerScale,
        )

        HeaderRemoteViewsBinder.bindPrecipProbability(
            context = context,
            views = views,
            precipText = if (isPrecipVisible && headerPrecipProbability != null) "$headerPrecipProbability%" else null,
            textSizeDp = precipTextSizeDp ?: 0f,
            scale = headerScale,
        )
        HeaderTapTargetHelper.setPrecipitationTouchZoneVisible(views, isPrecipVisible)

        HeaderRemoteViewsBinder.bindFogLift(
            context = context,
            views = views,
            fogLiftText = fogLiftText,
            scale = headerScale,
        )

        HeaderRemoteViewsBinder.applyFit(
            views,
            fit,
            isDeltaVisible = false,
            isPrecipVisible = isPrecipVisible,
            isIconVisible = iconRes != 0,
            isFogLiftVisible = !fogLiftText.isNullOrBlank(),
        )
        HeaderRemoteViewsBinder.bindHeaderDate(
            context = context,
            views = views,
            dateText = dateText,
            dateLeftPx = HeaderFit.dateLeft(measured, fit),
            scale = headerScale,
        )

        return HeaderResult(
            fit = fit,
            measured = measured,
            shown = HeaderButtons.shown(buttons, fit),
            isPrecipVisible = isPrecipVisible,
            headerScale = headerScale,
        )
    }

    /**
     * Where the RemoteViews hourly header row stops covering the graph bitmap, in bitmap px from
     * its top. Mirrors [TemperatureHeaderFit.headerBandBottomPx] via shared
     * [com.weatherwidget.shared.graph.GraphLabelArea.headerBandBottomPx].
     */
    fun headerBandBottomPx(
        context: Context,
        result: HeaderResult,
        precipTextSizeDp: Float?,
        bitmapScale: Float,
    ): Float {
        val density = context.resources.displayMetrics.density
        val textScale = result.headerScale
        val tallestDp = maxOf(
            HeaderConstants.CURRENT_TEMP_TEXT_SIZE_DP * textScale,
            HeaderConstants.WEATHER_ICON_SIZE_DP * textScale,
            if (result.fit.showRain && precipTextSizeDp != null) precipTextSizeDp * textScale else 0f,
            if (result.fit.showDate) HeaderConstants.DATE_TEXT_SIZE_DP * textScale else 0f,
            HeaderConstants.CENTER_ICON_SIZE_DP,
        )
        return com.weatherwidget.shared.graph.GraphLabelArea.headerBandBottomPx(
            rowCenterDp = TemperatureHeaderFit.HEADER_ROW_CENTER_DP,
            tallestItemDp = tallestDp,
            unitScalePx = density * bitmapScale,
        )
    }
}
