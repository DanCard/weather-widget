package com.weatherwidget.ui

import android.appwidget.AppWidgetManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.weatherwidget.R
import com.weatherwidget.widget.WidgetViewsHistory
import com.weatherwidget.widget.handlers.WidgetSizeCalculator
import java.io.ByteArrayOutputStream

private const val TAG = "WidgetImageCapture"

/**
 * Draws a widget for a bug report from what the app last sent the launcher
 * ([WidgetViewsHistory]): the full tree inflated at the widget's resolved size, then each partial
 * update replayed in order. Shows header buttons and their visibility exactly as pushed; not the
 * launcher's own cropping, corner rounding or scaling. Must run on the main thread (view inflation).
 */
object WidgetImageCapture {
    /** Backdrop behind the (partly transparent) widget, so text and bars are readable in the PNG. */
    private const val BACKDROP = 0xFF303030.toInt()

    private val HEADER_TEXT_VIEW_IDS: List<Pair<Int, String>> = listOf(
        R.id.current_temp to "current_temp",
        R.id.current_temp_delta to "current_temp_delta",
        R.id.current_temp_delta_label to "current_temp_delta_label",
        R.id.precip_probability to "precip_probability",
        R.id.fog_lift_text to "fog_lift_text",
        R.id.header_date_center to "header_date_center",
        R.id.header_date_right to "header_date_right",
        R.id.api_source to "api_source",
        R.id.text_mode_api_source to "text_mode_api_source",
        R.id.graph_selector_icon to "graph_selector_icon",
    )

    private val LEFT_CLUSTER_CONTENT_IDS: List<Int> = listOf(
        R.id.weather_icon,
        R.id.current_temp,
        R.id.current_temp_delta,
        R.id.current_temp_delta_label,
        R.id.precip_probability,
        R.id.fog_lift_text,
    )

    private val RIGHT_CLUSTER_CONTENT_IDS: List<Int> = listOf(
        R.id.api_source,
        R.id.settings_icon,
    )

    data class Result(
        val png: ByteArray?,
        val note: String,
        val layoutIssues: List<String> = emptyList(),
        val widthDp: Int? = null,
    ) {
        val layoutNote: String
            get() = if (layoutIssues.isEmpty()) "layout: OK" else "layout: ISSUES[${layoutIssues.joinToString("; ")}]"
    }

    fun capture(context: Context, appWidgetManager: AppWidgetManager, appWidgetId: Int): Result {
        val snapshot = WidgetViewsHistory.snapshot(appWidgetId)
            ?: return Result(null, "image: not rendered since app process start")
        return try {
            val dims = WidgetSizeCalculator.getWidgetSize(context, appWidgetManager, appWidgetId)
            val density = context.resources.displayMetrics.density
            val widthPx = (dims.widthDp * density).toInt().coerceAtLeast(1)
            val heightPx = (dims.heightDp * density).toInt().coerceAtLeast(1)

            // Inflate as the launcher does: plain framework views. An AppCompat activity's inflater
            // swaps in AppCompatImageView, whose setImageBitmap is not a @RemotableViewMethod, so
            // RemoteViews refuses it (ActionException, seen on the API 37 emulator 2026-11-21).
            val hostContext = context.applicationContext
            val parent = FrameLayout(hostContext)
            val view = snapshot.full.apply(hostContext, parent)
            snapshot.partials.forEach { it.reapply(hostContext, view) }
            view.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, widthPx, heightPx)

            val layoutIssues = inspectHeaderLayout(view)

            val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
            Canvas(bitmap).apply {
                drawColor(BACKDROP)
                view.draw(this)
            }
            val png = ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
            bitmap.recycle()
            val age = (System.currentTimeMillis() - snapshot.fullAtMs) / 1000
            Result(
                png = png,
                note = "image: ${dims.widthDp}x${dims.heightDp}dp from ${snapshot.fullCaller} full push ${age}s ago" +
                    " + ${snapshot.partials.size} partial" + if (snapshot.partialOverflow) " (oldest partials dropped)" else "",
                layoutIssues = layoutIssues,
                widthDp = dims.widthDp,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Could not draw widget $appWidgetId for bug report", e)
            Result(null, "image: failed (${e.javaClass.simpleName})")
        }
    }

    /**
     * Inspects an inflated and laid-out widget view tree for header text wrapping (>1 line),
     * ellipsization, or horizontal overlap between visible header clusters.
     */
    internal fun inspectHeaderLayout(root: View): List<String> {
        val issues = mutableListOf<String>()

        for ((id, name) in HEADER_TEXT_VIEW_IDS) {
            val tv = root.findViewById<TextView>(id) ?: continue
            if (!isEffectivelyVisible(root, tv)) continue
            val text = tv.text?.toString().orEmpty()
            if (text.isBlank()) continue
            val lines = tv.lineCount
            if (lines > 1) {
                issues.add("wrap($name=${lines}L:\"${text.take(24)}\")")
            } else if (lines == 1 && (tv.layout?.getEllipsisCount(0) ?: 0) > 0) {
                issues.add("ellipsized($name:\"${text.take(24)}\")")
            }
        }

        val leftBounds = visibleUnionBounds(root, LEFT_CLUSTER_CONTENT_IDS)
        val rightBounds = visibleUnionBounds(root, RIGHT_CLUSTER_CONTENT_IDS)
        val buttonsContainer = root.findViewById<ViewGroup>(R.id.hourly_center_header_container)
        val buttonsBounds = if (buttonsContainer != null && isEffectivelyVisible(root, buttonsContainer)) {
            visibleChildrenUnionBounds(root, buttonsContainer)
        } else {
            null
        }

        if (leftBounds != null && buttonsBounds != null && leftBounds.right > buttonsBounds.left) {
            issues.add("overlap(left>buttons=${leftBounds.right - buttonsBounds.left}px)")
        }
        if (buttonsBounds != null && rightBounds != null && buttonsBounds.right > rightBounds.left) {
            issues.add("overlap(buttons>right=${buttonsBounds.right - rightBounds.left}px)")
        }
        if (leftBounds != null && rightBounds != null && leftBounds.right > rightBounds.left) {
            issues.add("overlap(left>right=${leftBounds.right - rightBounds.left}px)")
        }

        return issues
    }

    private fun isEffectivelyVisible(root: View, view: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current.visibility != View.VISIBLE) return false
            if (current === root) return true
            current = current.parent as? View
        }
        return false
    }

    private fun boundsRelativeToRoot(root: View, view: View): Rect? {
        if (view.width <= 0 || view.height <= 0) return null
        var left = view.left
        var top = view.top
        var current = view.parent as? View
        while (current != null && current !== root) {
            left += current.left
            top += current.top
            current = current.parent as? View
        }
        return Rect(left, top, left + view.width, top + view.height)
    }

    private fun visibleUnionBounds(root: View, ids: List<Int>): Rect? {
        var union: Rect? = null
        for (id in ids) {
            val v = root.findViewById<View>(id) ?: continue
            if (!isEffectivelyVisible(root, v)) continue
            if (v is TextView && v.text.isNullOrBlank()) continue
            val r = boundsRelativeToRoot(root, v) ?: continue
            union = if (union == null) Rect(r) else union.apply { union(r) }
        }
        return union
    }

    private fun visibleChildrenUnionBounds(root: View, group: ViewGroup): Rect? {
        var union: Rect? = null
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (!isEffectivelyVisible(root, child)) continue
            val r = boundsRelativeToRoot(root, child) ?: continue
            union = if (union == null) Rect(r) else union.apply { union(r) }
        }
        return union
    }
}
