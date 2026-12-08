package com.weatherwidget.widget

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import com.weatherwidget.shared.graph.GraphRect
import com.weatherwidget.shared.graph.HourlyDayLabelPlacer
import com.weatherwidget.shared.graph.NowIndicatorGeometry
import java.time.LocalDate

/** NOW-line and endpoint day-label placement/drawing for Android hourly graphs. */
internal object HourlyIndicatorRenderer {
    private const val TAG = "HourlyIndicator"

    data class NowLabelResult(
        val labelY: Float,
        val bounds: RectF,
    )

    data class DayLabelPlacement(
        val side: String,
        val text: String,
        val date: LocalDate,
        val x: Float,
        val y: Float,
        val placement: String,
        val isToday: Boolean,
        val bounds: GraphRect,
    )

    fun computeNowLabelBounds(
        nowX: Float,
        graphTop: Float,
        graphHeight: Float,
        textWidth: Float,
        fontAscent: Float,
        fontDescent: Float,
        drawnBounds: List<RectF> = emptyList(),
        dpToPx: (Float) -> Float,
    ): NowLabelResult? {
        val placement = NowIndicatorGeometry.computeNowLabel(
            nowX = nowX,
            graphTop = graphTop,
            graphHeight = graphHeight,
            labelWidth = textWidth,
            fontAscent = fontAscent,
            fontDescent = fontDescent,
            drawnBounds = drawnBounds.map { it.toGraphRect() },
            dpToPx = dpToPx,
        ) ?: return null
        return NowLabelResult(
            labelY = placement.baselineY,
            bounds = placement.box.toRectF(),
        )
    }

    fun drawNowLine(
        canvas: Canvas,
        nowX: Float?,
        graphTop: Float,
        graphHeight: Float,
        currentTimePaint: Paint,
    ) {
        if (nowX == null) return
        val line = NowIndicatorGeometry.computeNowLine(graphTop, graphHeight)
        canvas.drawLines(
            floatArrayOf(nowX, line.lineTop, nowX, line.lineBottom),
            currentTimePaint,
        )
    }

    fun drawNowIndicator(
        canvas: Canvas,
        nowX: Float?,
        graphTop: Float,
        graphHeight: Float,
        currentTimePaint: Paint,
        nowLabelTextPaint: Paint,
        nowLabelText: String,
        drawnBounds: List<RectF> = emptyList(),
        drawLine: Boolean = true,
        dpToPx: (Float) -> Float,
    ) {
        if (nowX == null) return
        if (drawLine) drawNowLine(canvas, nowX, graphTop, graphHeight, currentTimePaint)
        val fontMetrics = nowLabelTextPaint.fontMetrics
        val ascent =
            fontMetrics?.ascent?.takeIf { it != 0f } ?: -nowLabelTextPaint.textSize
        val descent =
            fontMetrics?.descent?.takeIf { it != 0f } ?: nowLabelTextPaint.textSize * 0.2f
        computeNowLabelBounds(
            nowX = nowX,
            graphTop = graphTop,
            graphHeight = graphHeight,
            textWidth = nowLabelTextPaint.measureText(nowLabelText),
            fontAscent = ascent,
            fontDescent = descent,
            drawnBounds = drawnBounds,
            dpToPx = dpToPx,
        )?.let { result ->
            canvas.drawText(nowLabelText, nowX, result.labelY, nowLabelTextPaint)
        }
    }

    fun computeDayLabelPlacements(
        leftDate: LocalDate,
        rightDate: LocalDate,
        leftText: String,
        rightText: String,
        widthPx: Float,
        today: LocalDate,
        graphTop: Float,
        graphBottom: Float,
        dayLabelFontMetrics: Pair<Float, Float>,
        todayLabelFontMetrics: Pair<Float, Float>,
        measureDayText: (String, Boolean) -> Float,
        drawnLabelBounds: List<GraphRect>,
        drawnIconBounds: List<GraphRect>,
        headerBandBottomPx: Float = 0f,
        curveSeries: List<List<Pair<Float, Float>>> = emptyList(),
        curvePadPx: Float = 0f,
    ): List<DayLabelPlacement> =
        HourlyDayLabelPlacer.computePlacements(
            leftDate = leftDate,
            rightDate = rightDate,
            leftText = leftText,
            rightText = rightText,
            today = today,
            widthPx = widthPx,
            graphTop = graphTop,
            graphBottom = graphBottom,
            measureText = measureDayText,
            metricsFor = { isToday ->
                val (ascent, descent) = if (isToday) todayLabelFontMetrics else dayLabelFontMetrics
                HourlyDayLabelPlacer.FontMetrics(ascent = ascent, descent = descent)
            },
            obstacles = drawnLabelBounds + drawnIconBounds,
            headerBandBottomPx = headerBandBottomPx,
            curveSeries = curveSeries,
            curvePadPx = curvePadPx,
        ).map { placement ->
            DayLabelPlacement(
                side = placement.side.name,
                text = placement.text,
                date = placement.date,
                x = placement.x,
                y = placement.baselineY,
                placement = placement.placement,
                isToday = placement.isToday,
                bounds = placement.bounds,
            )
        }

    fun drawDayLabels(
        canvas: Canvas,
        leftDate: LocalDate,
        rightDate: LocalDate,
        leftText: String,
        rightText: String,
        widthPx: Float,
        today: LocalDate,
        graphTop: Float,
        graphBottom: Float,
        dayLabelTextPaint: Paint,
        todayDayLabelPaint: Paint,
        drawnLabelBounds: MutableList<RectF>,
        drawnIconBounds: List<RectF>,
        headerBandBottomPx: Float = 0f,
        curveSeries: List<List<Pair<Float, Float>>> = emptyList(),
        curvePadPx: Float = 0f,
        onDayLabelPlaced: ((
            side: String,
            text: String,
            date: LocalDate,
            x: Float,
            y: Float,
            placement: String,
            isToday: Boolean,
        ) -> Unit)? = null,
    ) {
        val dayMetrics = dayLabelTextPaint.metricsPair()
        val todayMetrics = todayDayLabelPaint.metricsPair()
        val placements = computeDayLabelPlacements(
            leftDate = leftDate,
            rightDate = rightDate,
            leftText = leftText,
            rightText = rightText,
            widthPx = widthPx,
            today = today,
            graphTop = graphTop,
            graphBottom = graphBottom,
            dayLabelFontMetrics = dayMetrics,
            todayLabelFontMetrics = todayMetrics,
            measureDayText = { text, isToday ->
                (if (isToday) todayDayLabelPaint else dayLabelTextPaint).measureText(text)
            },
            drawnLabelBounds = drawnLabelBounds.map { it.toGraphRect() },
            drawnIconBounds = drawnIconBounds.map { it.toGraphRect() },
            headerBandBottomPx = headerBandBottomPx,
            curveSeries = curveSeries,
            curvePadPx = curvePadPx,
        )
        placements.forEach { placement ->
            val paint = if (placement.isToday) todayDayLabelPaint else dayLabelTextPaint
            canvas.drawText(placement.text, placement.x, placement.y, paint)
            // Register the drawn day label so later free-floating annotations (the actuals-source
            // label) treat it as an obstacle instead of drawing through it.
            drawnLabelBounds.add(placement.bounds.toRectF())
            Log.v(
                TAG,
                "${placement.side} \"${placement.text}\" at y=${placement.y} " +
                    "${placement.placement} iconBounds=${drawnIconBounds.size} " +
                    "labelBounds=${drawnLabelBounds.size}",
            )
            onDayLabelPlaced?.invoke(
                placement.side,
                placement.text,
                placement.date,
                placement.x,
                placement.y,
                placement.placement,
                placement.isToday,
            )
        }
    }

    private fun Paint.metricsPair(): Pair<Float, Float> {
        val metrics = fontMetrics
        return if (metrics != null && (metrics.ascent != 0f || metrics.descent != 0f)) {
            metrics.ascent to metrics.descent
        } else {
            -textSize to textSize * 0.2f
        }
    }

    private fun RectF.toGraphRect(): GraphRect = GraphRect(left, top, right, bottom)
    private fun GraphRect.toRectF(): RectF = RectF(left, top, right, bottom)
}
