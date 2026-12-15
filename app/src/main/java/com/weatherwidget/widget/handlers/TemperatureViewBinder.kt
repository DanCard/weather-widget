package com.weatherwidget.widget.handlers

import com.weatherwidget.shared.util.HeaderButtons
import com.weatherwidget.shared.util.HeaderFit
import com.weatherwidget.data.model.ForecastProduct
import android.appwidget.AppWidgetManager
import android.content.Context
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import com.weatherwidget.R
import com.weatherwidget.widget.ViewMode

import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.shared.graph.HourData
import java.time.LocalDateTime

internal object TemperatureViewBinder {
    fun bind(
        context: Context,
        views: RemoteViews,
        state: TemperatureWidgetState,
        stateManager: WidgetStateManager,
        centerTime: LocalDateTime,
        hourlyForecasts: List<HourlyForecastEntity>
    ) {
        val appWidgetId = state.appWidgetId
        val header = state.header
        val routedHourIcons = state.graph.hourData
            .filter { it.showLabel }
            .map { it.iconRes }
            .ifEmpty { state.graph.hourData.map { it.iconRes } }

        views.setViewVisibility(R.id.header_date_center, View.GONE)
        views.setViewVisibility(R.id.header_date_right, View.GONE)
        views.setViewVisibility(R.id.graph_day_zones, View.GONE)
        views.setViewVisibility(R.id.graph_interaction_container, View.VISIBLE)
        // Reset sticky visibility from DailyViewHandler

        // 1. Warning
        if (state.warning != null) {
            ApiSourceWarningHelper.renderSourceWarningState(context, views, appWidgetId, state.warning.warning)
            setupApiToggle(context, views, appWidgetId, state.numRows)
            return
        }
        ApiSourceWarningHelper.hideSourceWarning(views)

        // 2. Header. The fit is shared with the resolver, which derives the header band bottom
        // (TemperatureHeaderFit.headerBandBottomPx) for top headroom and header-clearing labels.
        val (headerScale, headerButtons, deltaLabelText, measured, fit) = TemperatureHeaderFit.resolve(
            context = context,
            header = header,
            widthDp = state.widthDp,
            numRows = state.numRows,
            zoom = state.zoom,
            centerTime = centerTime,
            today = LocalDateTime.now().toLocalDate(),
        )
        HeaderFitPersistLog.record(context, appWidgetId, "temperature", state.widthDp.toFloat(), headerScale, fit, measured)
        // Width only, never the source shown: a source tap must not resize the buttons.
        val buttonScale = HeaderWidthChecker.buttonScale(state.widthDp, fit, context.resources.displayMetrics.density)

        // Explicitly set VISIBLE because DailyViewHandler sets these to INVISIBLE
        // when rendering the source label into the bitmap — RemoteViews updates are
        // deltas, so the prior INVISIBLE state persists until restored here.
        HeaderRemoteViewsBinder.bindApiSource(
            context = context,
            views = views,
            sourceText = header.sourceIndicator,
            textSizeDp = HeaderConstants.apiTextSizeDp(state.numRows),
            scale = headerScale,
        )
        views.setViewVisibility(R.id.api_touch_zone, View.VISIBLE)
        HeaderRemoteViewsBinder.bindScaledIcon(
            context = context,
            views = views,
            viewId = R.id.settings_icon,
            iconRes = R.drawable.ic_settings_gear,
            sizeDp = HeaderConstants.SETTINGS_ICON_SIZE_DP,
            scale = headerScale,
            tintColor = 0xAAFFFFFF.toInt()
        )
        views.setViewVisibility(R.id.top_right_header_container, View.VISIBLE)
        HeaderRemoteViewsBinder.bindScaledIcon(
            context = context,
            views = views,
            viewId = R.id.weather_icon,
            iconRes = header.iconRes,
            sizeDp = HeaderConstants.WEATHER_ICON_SIZE_DP,
            scale = headerScale,
        )
        
        HeaderRemoteViewsBinder.bindCurrentTemp(
            context = context,
            views = views,
            formattedTemp = header.currentTemp,
            textSizeDp = header.currentTempSizeDp,
            scale = headerScale,
        )

        HeaderRemoteViewsBinder.bindDelta(
            context = context,
            views = views,
            deltaText = header.deltaText,
            deltaVisible = header.isDeltaVisible,
            scale = headerScale,
        )

        val isDeltaLabelVisible = header.isDeltaVisible && fit.showCaption
        HeaderRemoteViewsBinder.bindDeltaLabel(
            context = context,
            views = views,
            labelText = deltaLabelText,
            labelVisible = isDeltaLabelVisible,
            scale = headerScale,
        )

        HeaderRemoteViewsBinder.bindPrecipProbability(
            context = context,
            views = views,
            precipText = if (header.isPrecipVisible) header.precipProbability else null,
            textSizeDp = header.precipTextSizeDp,
            scale = headerScale,
        )
        HeaderTapTargetHelper.setPrecipitationTouchZoneVisible(views, header.isPrecipVisible)

        HeaderRemoteViewsBinder.bindFogLift(
            context = context,
            views = views,
            fogLiftText = header.fogLiftText,
            scale = headerScale,
        )

        // What the fit kept (computed above, before the header binds).
        HeaderRemoteViewsBinder.applyFit(
            views,
            fit,
            isDeltaVisible = header.isDeltaVisible,
            isPrecipVisible = header.isPrecipVisible,
            isIconVisible = header.iconRes != 0,
            isFogLiftVisible = !header.fogLiftText.isNullOrBlank(),
        )
        HeaderRemoteViewsBinder.bindHeaderDate(
            context = context,
            views = views,
            dateText = header.dateText,
            dateLeftPx = HeaderFit.dateLeft(measured, fit),
            scale = headerScale,
        )

// 3. Center Icons & Navigation (headerButtons computed above, before the header fit)

        // 4. Setup Intent Listeners
        val (drawnAxis, tapNowMs) = com.weatherwidget.shared.graph.DrawnTimeAxis.resolveForCenter(
            first = state.graph.hourData.firstOrNull()?.dateTime,
            last = state.graph.hourData.lastOrNull()?.dateTime,
            centerTime = centerTime,
            hourlyOffset = state.hourlyOffset,
            zoom = state.zoom,
        )
        setupZoomTapZones(
            context, views, appWidgetId, state.zoom, state.hourlyOffset,
            drawnAxis = drawnAxis, nowMs = tapNowMs,
        )
        setupNavigationButtons(context, views, appWidgetId, stateManager)
        setupApiToggle(context, views, appWidgetId, state.numRows, scale = headerScale)
        setupHomeShortcut(context, views, appWidgetId, scale = buttonScale)
        setupSettingsShortcut(context, views, appWidgetId)
        setupComparisonShortcut(context, views, appWidgetId, centerTime, hourlyForecasts, state.displaySource, scale = buttonScale)
        setupCurrentObservationsShortcut(context, views, appWidgetId, scale = buttonScale)

        setupGraphSelectorShortcut(
            context = context,
            views = views,
            appWidgetId = appWidgetId,
            currentViewMode = com.weatherwidget.widget.ViewMode.TEMPERATURE,
            scale = buttonScale,
        )
        if (fit.fullscreenShown) {
            setupFullscreenShortcut(
                context = context,
                views = views,
                appWidgetId = appWidgetId,
                viewMode = com.weatherwidget.widget.ViewMode.TEMPERATURE,
                displaySource = state.displaySource,
                hourlyOffset = state.hourlyOffset,
                zoomStage = state.zoom.stage,
                scale = buttonScale,
            )
        }

        positionCenterIcons(
            views, state.widthDp, context.resources.displayMetrics.density,
            measured, fit, HeaderButtons.shown(headerButtons, fit),
        )

        
        HeaderTapTargetHelper.bindToggleTemperatureHeader(context, views, appWidgetId)
        HeaderTapTargetHelper.bindWeatherIconHeader(context, views, appWidgetId, isRainingNow = header.isRainingNow)
        HeaderTapTargetHelper.bindPrecipitationHeader(context, views, appWidgetId)

        views.setViewVisibility(R.id.sim_loop_touch_zone, View.GONE)

        views.setViewVisibility(R.id.radar_touch_zone, View.GONE)
        views.setViewVisibility(R.id.radar_strip_touch_zone, View.GONE)

        // 5. Graph
        if (state.graph.useGraph && state.graph.bitmap != null) {
            views.setViewVisibility(R.id.text_container, View.GONE)
            views.setViewVisibility(R.id.graph_view, View.VISIBLE)
            views.setImageViewBitmap(R.id.graph_view, state.graph.bitmap)

            HourlyBottomZoneHelper.setup(
                context = context,
                views = views,
                appWidgetId = appWidgetId,
                hourIconResources = routedHourIcons,
                currentViewMode = ViewMode.TEMPERATURE,
                zoom = state.zoom,
                hourlyOffset = state.hourlyOffset,
                drawnAxis = drawnAxis,
                nowMs = tapNowMs,
            )

            ErrorPillTouchTargetHelper.setupErrorPillTouchTarget(
                context = context,
                views = views,
                appWidgetId = appWidgetId,
                showErrorWatermark = stateManager.viewWatermark(state.displaySource, ForecastProduct.HOURLY).show,
                errorCode = stateManager.viewWatermark(state.displaySource, ForecastProduct.HOURLY).errorCode,
                bannerSinceMs = stateManager.viewWatermark(state.displaySource, ForecastProduct.HOURLY).bannerSinceMs,
                sourceId = state.displaySource.id,
                product = ForecastProduct.HOURLY,
            )
        } else if (state.graph.showTextMode) {
            views.setViewVisibility(R.id.error_pill_touch_zone, View.GONE)
            showTextMode(views)
        }
        // useGraph with a null bitmap means renderGraph threw (HOURLY_RENDER_EXCEPTION). Do not
        // fall through to text mode: text_container is the daily layout, unpopulated on this
        // path, so that "fallback" is an empty body. Leaving graph_view untouched keeps the last
        // good bitmap on screen — RemoteViews visibility is sticky, so the previous frame stands.
    }

    private fun showTextMode(views: RemoteViews) {
        views.setViewVisibility(R.id.text_container, View.VISIBLE)
        views.setViewVisibility(R.id.graph_view, View.GONE)
        views.setViewVisibility(R.id.graph_hour_zones, View.GONE)
        views.setViewVisibility(R.id.graph_body_tap_zone, View.GONE)
        views.setViewVisibility(R.id.graph_bottom_zone, View.GONE)
        views.setViewVisibility(R.id.graph_bottom_hour_zones, View.GONE)
 views.setViewVisibility(R.id.graph_bottom_reserved_space, View.VISIBLE)
    }
}
