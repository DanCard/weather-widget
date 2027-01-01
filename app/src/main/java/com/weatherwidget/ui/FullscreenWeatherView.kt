package com.weatherwidget.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.weatherwidget.shared.graph.CloudScrubLogic
import com.weatherwidget.shared.graph.PrecipScrubLogic
import com.weatherwidget.shared.graph.RadarStripHitTest
import com.weatherwidget.shared.months.MonthsGeometry
import com.weatherwidget.shared.months.MonthsGraphInput
import com.weatherwidget.shared.radar.RadarRain
import com.weatherwidget.shared.util.HourLabelFormatter
import com.weatherwidget.widget.CloudCoverGraphRenderer
import com.weatherwidget.widget.MonthsGraphRenderer
import kotlin.math.abs

/**
 * Interactive full-screen drawing surface for [FullscreenWidgetActivity].
 *
 * Draws either the full-resolution bitmap produced by the existing Android graph renderers
 * (Daily / Temperature / Cloud Cover / Precipitation) or the live [MonthsGraphRenderer], plus a
 * 60fps Canvas overlay layer for Cloud Cover touch-scrubbing (`CloudScrubLogic`) and Precipitation
 * radar-strip detail (`RadarStripHitTest`).
 */
class FullscreenWeatherView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    interface Listener {
        /** Continuous pinch step: [scaleFactor] > 1 zooms in, < 1 zooms out, centered at [focusX]. */
        fun onPinch(scaleFactor: Float, focusX: Float)

        /** Horizontal drag increment in pixels (positive = finger moved right). */
        fun onHorizontalDrag(dxPx: Float)

        fun onDragEnd()

        /** Single tap at view coordinates `([x], [y])`. */
        fun onTap(x: Float, y: Float)

        /** Long-press scrub pointer (Cloud Cover) or null when released. */
        fun onScrub(x: Float, y: Float)

        fun onScrubEnd()
    }

    var listener: Listener? = null

    /** Enables long-press + drag scrub (active in Cloud Cover view). */
    var scrubEnabled: Boolean = false
        set(value) {
            field = value
            if (!value) clearScrub()
        }

    private val density = resources.displayMetrics.density
    private val monthsRenderer = MonthsGraphRenderer(density)

    private var monthsInput: MonthsGraphInput? = null
    private var monthsCaption: String = ""
    private var monthsEmptyMessage: String = ""
    private var graphBitmap: Bitmap? = null

    /** Visual-only horizontal translation while dragging, reset to 0 on new frame or drag end. */
    private var dragPreviewTranslationX: Float = 0f

    /** Cloud scrub geometry reported by [CloudCoverGraphRenderer] for 60fps overlay drawing. */
    private var cloudScrubGeometry: CloudCoverGraphRenderer.CloudScrubGeometry? = null
    /** Precip scrub geometry reported by [PrecipitationGraphRenderer] for 60fps overlay drawing. */
    private var precipScrubGeometry: com.weatherwidget.widget.PrecipitationGraphRenderer.PrecipScrubGeometry? = null
    private var activeScrubPoint: Pair<Float, Float>? = null

    private val radarStationTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = com.weatherwidget.shared.graph.RainIntensityScale.COLOR_STATION_RAIL_ARGB.toInt()
        textSize = 11.5f * density
        typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
    }

    private val forecastSubTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = com.weatherwidget.shared.graph.RainIntensityScale.COLOR_FUTURE_CHANCE_LABEL_ARGB.toInt()
        textSize = 11.5f * density
        typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
    }

    /** Inline radar/forecast detail pill (Precipitation view) drawn above the bar/strip (1 or 2 lines). */
    private var radarDetailText: String? = null
    private var radarDetailIsForecast: Boolean = false
    private var radarDetailX: Float = 0f
    private var radarDetailStripTop: Float = 0f

    var lastMonthsGeometry: MonthsGeometry? = null
        private set

    private val scrubLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 147, 197, 253)
        strokeWidth = 1.2f * density
    }
    private val scrubDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(147, 197, 253)
        style = Paint.Style.FILL
    }
    private val scrubBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 15, 23, 42)
        style = Paint.Style.FILL
    }
    private val scrubTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * density
    }
    private val radarBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 32, 33, 36)
        style = Paint.Style.FILL
    }
    private val radarTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = RadarRain.LABEL_ARGB.toInt()
        textSize = 12f * density
    }

    fun showBitmap(bitmap: Bitmap?, previewOffsetPx: Float = 0f) {
        monthsInput = null
        lastMonthsGeometry = null
        graphBitmap = bitmap
        dragPreviewTranslationX = previewOffsetPx
        invalidate()
    }

    fun showMonths(input: MonthsGraphInput, caption: String, emptyMessage: String) {
        monthsInput = input
        monthsCaption = caption
        monthsEmptyMessage = emptyMessage
        graphBitmap = null
        cloudScrubGeometry = null
        precipScrubGeometry = null
        activeScrubPoint = null
        radarDetailText = null
        dragPreviewTranslationX = 0f
        invalidate()
    }

    fun setCloudScrubGeometry(geometry: CloudCoverGraphRenderer.CloudScrubGeometry?) {
        cloudScrubGeometry = geometry
        if (geometry != null) precipScrubGeometry = null
        if (geometry == null && precipScrubGeometry == null) activeScrubPoint = null
        invalidate()
    }

    fun setPrecipScrubGeometry(geometry: com.weatherwidget.widget.PrecipitationGraphRenderer.PrecipScrubGeometry?) {
        precipScrubGeometry = geometry
        if (geometry != null) cloudScrubGeometry = null
        if (geometry == null && cloudScrubGeometry == null) activeScrubPoint = null
        invalidate()
    }

    fun setScrubPointer(x: Float, y: Float) {
        activeScrubPoint = x to y
        invalidate()
    }

    fun clearScrub() {
        if (activeScrubPoint != null) {
            activeScrubPoint = null
            invalidate()
        }
    }

    fun showRadarDetail(text: String?, pointerX: Float, stripTopPx: Float, isForecast: Boolean = false) {
        radarDetailText = text
        radarDetailIsForecast = isForecast
        radarDetailX = pointerX
        radarDetailStripTop = stripTopPx
        invalidate()
    }

    fun clearRadarDetail() {
        if (radarDetailText != null) {
            radarDetailText = null
            invalidate()
        }
    }

    fun setDragPreviewOffset(dxPx: Float) {
        dragPreviewTranslationX = dxPx
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        monthsInput?.let { input ->
            val geometry = monthsRenderer.layout(input, width.toFloat(), height.toFloat())
            lastMonthsGeometry = geometry
            monthsRenderer.draw(canvas, geometry, monthsCaption, monthsEmptyMessage)
            return
        }
        val bmp = graphBitmap ?: return
        canvas.save()
        if (dragPreviewTranslationX != 0f) {
            canvas.translate(dragPreviewTranslationX, 0f)
        }
        canvas.drawBitmap(bmp, null, RectF(0f, 0f, width.toFloat(), height.toFloat()), null)
        canvas.restore()

        drawCloudScrubOverlay(canvas)
        drawPrecipScrubOverlay(canvas)
        drawRadarDetailOverlay(canvas)
    }

    private fun drawCloudScrubOverlay(canvas: Canvas) {
        val pointer = activeScrubPoint ?: return
        val geom = cloudScrubGeometry ?: return
        val idx = CloudScrubLogic.nearestIndex(
            pointXs = geom.points.map { it.x },
            pointerX = pointer.first,
            pointerY = pointer.second,
            graphTop = geom.graphTop,
            graphBottom = geom.graphBottom,
        ) ?: return
        val pt = geom.points[idx]
        val hourLabel = HourLabelFormatter.hourLabel(pt.dateTime.hour)
        val text = "$hourLabel \u00B7 ${pt.coverPercent}%"

        canvas.drawLine(pt.x, geom.graphTop, pt.x, geom.graphBottom, scrubLinePaint)
        canvas.drawCircle(pt.x, pt.y, 4.5f * density, scrubDotPaint)

        val padX = 7f * density
        val padY = 4f * density
        val textWidth = scrubTextPaint.measureText(text)
        val fm = scrubTextPaint.fontMetrics
        val textHeight = fm.descent - fm.ascent
        val boxW = textWidth + padX * 2f
        val boxH = textHeight + padY * 2f
        val pos = CloudScrubLogic.placePill(
            pointX = pt.x,
            pointY = pt.y,
            pillWidth = boxW,
            pillHeight = boxH,
            containerWidth = width.toFloat(),
            graphTop = geom.graphTop,
            graphBottom = geom.graphBottom,
            verticalGapPx = 10f * density,
            edgeMarginPx = 4f * density,
        )
        val radius = 5f * density
        canvas.drawRoundRect(
            RectF(pos.left, pos.top, pos.left + boxW, pos.top + boxH),
            radius,
            radius,
            scrubBoxPaint,
        )
        canvas.drawText(text, pos.left + padX, pos.top + padY - fm.ascent, scrubTextPaint)
    }

    private fun drawPrecipScrubOverlay(canvas: Canvas) {
        val pointer = activeScrubPoint ?: return
        val geom = precipScrubGeometry ?: return
        val readout = PrecipScrubLogic.resolve(
            points = geom.points,
            pointerX = pointer.first,
            pointerY = pointer.second,
            graphTop = geom.graphTop,
            graphBottom = geom.graphBottom,
            nowMs = geom.nowMs,
        ) ?: return
        val pt = readout.point

        canvas.drawLine(pt.x, geom.graphTop, pt.x, geom.graphBottom, scrubLinePaint)
        canvas.drawCircle(pt.x, pt.y, 4.5f * density, scrubDotPaint)

        val padX = 7f * density
        val padY = 4f * density
        val textWidth = scrubTextPaint.measureText(readout.label)
        val fm = scrubTextPaint.fontMetrics
        val textHeight = fm.descent - fm.ascent
        val boxW = textWidth + padX * 2f
        val boxH = textHeight + padY * 2f
        val pos = PrecipScrubLogic.placePill(
            pointX = pt.x,
            pointY = pt.y,
            pillWidth = boxW,
            pillHeight = boxH,
            containerWidth = width.toFloat(),
            graphTop = geom.graphTop,
            graphBottom = geom.graphBottom,
            verticalGapPx = 10f * density,
            edgeMarginPx = 4f * density,
        )
        val radius = 5f * density
        canvas.drawRoundRect(
            RectF(pos.left, pos.top, pos.left + boxW, pos.top + boxH),
            radius,
            radius,
            scrubBoxPaint,
        )
        canvas.drawText(readout.label, pos.left + padX, pos.top + padY - fm.ascent, scrubTextPaint)
    }

    private fun drawRadarDetailOverlay(canvas: Canvas) {
        val text = radarDetailText ?: return
        val rawLines = text.split('\n')
        val rawLine1 = rawLines.firstOrNull().orEmpty()
        val rawLine2 = rawLines.getOrNull(1)?.takeIf { it.isNotBlank() }
        val edgeMargin = RadarStripHitTest.DETAIL_EDGE_MARGIN_DP * density
        val padX = 8f * density
        val padY = 5f * density
        val lineGap = 2f * density
        val sectionGap = 3f * density
        val maxTextW = (width.toFloat() - 2f * edgeMargin - 2f * padX).coerceAtLeast(40f * density)

        val line2Paint = if (radarDetailIsForecast) forecastSubTextPaint else radarStationTextPaint
        val lines1 = RadarStripHitTest.wrapText(rawLine1, maxTextW) { radarTextPaint.measureText(it) }
        val lines2 = rawLine2?.let { RadarStripHitTest.wrapText(it, maxTextW) { s -> line2Paint.measureText(s) } }.orEmpty()

        val fm1 = radarTextPaint.fontMetrics
        val rowH1 = fm1.descent - fm1.ascent
        val fm2 = line2Paint.fontMetrics
        val rowH2 = fm2.descent - fm2.ascent

        val h1 = lines1.size * rowH1 + (lines1.size - 1).coerceAtLeast(0) * lineGap
        val h2 = if (lines2.isNotEmpty()) {
            sectionGap + lines2.size * rowH2 + (lines2.size - 1).coerceAtLeast(0) * lineGap
        } else {
            0f
        }
        val textWidth = maxOf(
            lines1.maxOfOrNull { radarTextPaint.measureText(it) } ?: 0f,
            lines2.maxOfOrNull { line2Paint.measureText(it) } ?: 0f,
        )
        val boxW = (textWidth + padX * 2f).coerceAtMost((width.toFloat() - 2f * edgeMargin).coerceAtLeast(padX * 2f))
        val boxH = h1 + h2 + padY * 2f
        val (left, top) = RadarStripHitTest.placeDetailBox(
            pointerX = radarDetailX,
            boxWidth = boxW,
            boxHeight = boxH,
            containerWidth = width.toFloat(),
            stripTop = radarDetailStripTop,
            gapAboveStripPx = 4f * density,
            edgeMarginPx = edgeMargin,
        )
        val radius = 5f * density
        canvas.drawRoundRect(
            RectF(left, top, left + boxW, top + boxH),
            radius,
            radius,
            radarBoxPaint,
        )
        var y = top + padY
        for ((idx, line) in lines1.withIndex()) {
            if (idx > 0) y += lineGap
            canvas.drawText(line, left + padX, y - fm1.ascent, radarTextPaint)
            y += rowH1
        }
        if (lines2.isNotEmpty()) {
            y += sectionGap
            for ((idx, line) in lines2.withIndex()) {
                if (idx > 0) y += lineGap
                canvas.drawText(line, left + padX, y - fm2.ascent, line2Paint)
                y += rowH2
            }
        }
    }

    private var scaling = false
    private var scrubbing = false
    private var dragging = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                scaling = true
                scrubbing = false
                clearScrub()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                if (factor.isFinite() && abs(factor - 1f) > 0.01f) {
                    listener?.onPinch(factor, detector.focusX)
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                scaling = false
            }
        },
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (!scaling) listener?.onTap(e.x, e.y)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (!scaling && scrubEnabled) {
                    scrubbing = true
                    listener?.onScrub(e.x, e.y)
                }
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float,
            ): Boolean {
                if (scaling || scrubbing) return false
                if (abs(distanceX) > 0f) {
                    dragging = true
                    listener?.onHorizontalDrag(-distanceX)
                }
                return true
            }
        },
    )

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (scrubbing) {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> listener?.onScrub(event.x, event.y)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    scrubbing = false
                    listener?.onScrubEnd()
                }
            }
            return true
        }
        val handled = gestureDetector.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (dragging) {
                dragging = false
                listener?.onDragEnd()
            }
        }
        return handled || scaling || super.onTouchEvent(event)
    }
}
