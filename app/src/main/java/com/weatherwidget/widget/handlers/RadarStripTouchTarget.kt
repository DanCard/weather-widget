package com.weatherwidget.widget.handlers

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import com.weatherwidget.R
import com.weatherwidget.shared.graph.GraphRect
import com.weatherwidget.shared.graph.RadarTicks
import com.weatherwidget.shared.radar.RadarRain
import com.weatherwidget.widget.WidgetActions
import com.weatherwidget.widget.WidgetInteractionReceiver
import java.time.ZoneId

/**
 * The precipitation graph's radar strip tap target (`radar_strip_touch_zone`;
 * plans/261130-hourly-radar-drops-and-detail.md): over the drawn radar marks, a band [ZONE_HEIGHT_DP]
 * tall ending at the plot's bottom edge. A tap shows what radar saw, frame by frame
 * ([RadarRain.detailText], the same text desktop shows on hover). Placed like the Radar pill's zone,
 * so API 31+ only; the rest of the graph keeps its zoom taps.
 */
internal object RadarStripTouchTarget {
    /** Tall enough to tap; short enough to leave the graph's zoom taps above it. */
    const val ZONE_HEIGHT_DP = 24f

    /** The zone in content dp: the marks' span, at least [ZONE_HEIGHT_DP] wide, on the plot's bottom. */
    fun zoneDp(marksDp: GraphRect, plotBottomDp: Float, contentWidthDp: Float): GraphRect {
        val width = maxOf(marksDp.right - marksDp.left, ZONE_HEIGHT_DP)
        val left = ((marksDp.left + marksDp.right) / 2f - width / 2f).coerceIn(0f, (contentWidthDp - width).coerceAtLeast(0f))
        return GraphRect(left, plotBottomDp - ZONE_HEIGHT_DP, left + width, plotBottomDp)
    }

    /** Shows the zone over [marks], or hides it when there are none. Returns the detail text it carries. */
    fun apply(
        context: Context,
        views: RemoteViews,
        appWidgetId: Int,
        marks: List<RadarTicks.Tick>,
        plotBottomPx: Float,
        bitmapWidthPx: Int,
        bitmapHeightPx: Int,
        widgetWidthDp: Int,
        widgetHeightDp: Int,
        zone: ZoneId = ZoneId.systemDefault(),
        showers: List<com.weatherwidget.shared.radar.ObservedRainTimeline.ShowerSpan> = emptyList(),
    ): String? {
        val detail = showers.lastOrNull()?.detail?.combinedText
            ?: RadarRain.detailText(marks.mapNotNull { it.frame }, zone)
        if (marks.isEmpty() || detail == null || !SimLoopTouchTarget.supported()) {
            views.setViewVisibility(R.id.radar_strip_touch_zone, View.GONE)
            return null
        }
        val (viewW, viewH) = SimLoopTouchTarget.graphViewSizeDp(widgetWidthDp, widgetHeightDp)
        fun map(r: GraphRect) = SimLoopTouchTarget.bitmapToContentDp(r, bitmapWidthPx, bitmapHeightPx, viewW, viewH)
        val marksDp = map(GraphRect(marks.minOf { it.left }, plotBottomPx, marks.maxOf { it.right }, plotBottomPx))
        val zoneDp = zoneDp(marksDp, marksDp.bottom, widgetWidthDp - 2 * SimLoopTouchTarget.ROOT_PADDING_DP)

        val id = R.id.radar_strip_touch_zone
        views.setViewVisibility(id, View.VISIBLE)
        views.setViewLayoutWidth(id, zoneDp.width, TypedValue.COMPLEX_UNIT_DIP)
        views.setViewLayoutHeight(id, zoneDp.height, TypedValue.COMPLEX_UNIT_DIP)
        views.setViewLayoutMargin(id, RemoteViews.MARGIN_START, zoneDp.left, TypedValue.COMPLEX_UNIT_DIP)
        views.setViewLayoutMargin(id, RemoteViews.MARGIN_TOP, zoneDp.top, TypedValue.COMPLEX_UNIT_DIP)
        val intent = Intent(context, WidgetInteractionReceiver::class.java).apply {
            action = WidgetActions.ACTION_SHOW_TOAST
            putExtra(WidgetActions.EXTRA_TOAST_MESSAGE, detail)
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
        }
        views.setOnClickPendingIntent(
            id,
            PendingIntent.getBroadcast(
                context, WidgetRequestCodes.radarDetail(appWidgetId), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        return detail
    }
}
