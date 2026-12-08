package com.weatherwidget.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import com.weatherwidget.shared.graph.FetchDotLabel
import com.weatherwidget.shared.graph.GraphLabelArea
import com.weatherwidget.shared.graph.GraphRect
import com.weatherwidget.shared.graph.HourData
import java.time.Duration
import java.time.LocalDateTime

internal object TemperatureFetchDotRenderer {
    private const val STALENESS_MINOR_OVERLAP_RATIO = 0.40f
    private const val VALUE_LABEL_BASELINE_DIVISOR = 3f

    data class Input(
        val context: Context,
        val canvas: Canvas,
        val widthPx: Int,
        val heightPx: Int,
        val labelScale: Float,
        val graphTop: Float,
        val graphHeight: Float,
        val minTemp: Float,
        val tempRange: Float,
        val fetchTime: LocalDateTime?,
        val fetchDotX: Float?,
        val lastObservedTemp: Float?,
        val observedAt: Long?,
        val currentTime: LocalDateTime,
        val hours: List<HourData>,
        val paints: PaintSet,
        val useCelsius: Boolean,
        val onResolved: ((FetchDotDebug) -> Unit)?,
    ) {
        fun tempToY(temp: Float): Float =
            TemperatureGraphStyle.tempToY(
                temp = temp,
                graphTop = graphTop,
                graphHeight = graphHeight,
                minTemp = minTemp,
                tempRange = tempRange,
            )
    }

    data class Plan(
        internal val observedAt: Long,
        internal val clampedX: Float,
        internal val fetchY: Float,
        internal val dotRadius: Float,
        internal val outerRadius: Float,
        internal val lastObservedTemp: Float,
        internal val valueLabel: String,
        internal val valueLayout: ValueLabelLayout?,
        internal val staleness: StalenessPlan?,
    ) {
        val reservationBounds: List<RectF>
            get() =
                buildList {
                    add(ringBounds())
                    valueLayout?.let { add(RectF(it.bounds)) }
                }

        internal fun ringBounds(): RectF =
            RectF(
                clampedX - outerRadius,
                fetchY - outerRadius,
                clampedX + outerRadius,
                fetchY + outerRadius,
            )
    }

    internal data class StalenessPlan(
        val ageLabel: String,
        val ageWidth: Float,
        val ascent: Float,
        val descent: Float,
        val padding: Float,
        val minorOverlapThreshold: Float,
        val provisional: FetchDotLabel.AgePlacement,
    )

    fun plan(input: Input): Plan? {
        val observedAt = input.observedAt ?: return null
        val fetchDotX = input.fetchDotX ?: return null
        if (fetchDotX < 0f || fetchDotX > input.widthPx) return null
        val lastObservedTemp = input.lastObservedTemp ?: return null

        val fetchY = input.tempToY(lastObservedTemp)
        val dotRadius =
            TemperatureGraphStyle.dpToPx(
                input.context,
                TemperatureGraphStyle.DOT_RADIUS_DP * input.labelScale,
            )
        val clampedX = fetchDotX.coerceIn(dotRadius, input.widthPx - dotRadius)
        val outerRadius = dotRadius + input.paints.ringPaint.strokeWidth / 2f
        val valueLabel = TemperatureGraphStyle.formatTemp(lastObservedTemp, input.useCelsius) + "°"
        val valuePaint = input.paints.fetchDotValueTextPaint
        val ageLabel = resolveAgeLabel(input)
        val baseSideGap =
            TemperatureGraphStyle.dpToPx(
                input.context,
                TemperatureGraphStyle.FETCH_DOT_SIDE_GAP_DP * input.labelScale,
            )
        val sideGap =
            FetchDotLabel.valueSideGapPx(
                baseSideGapPx = baseSideGap,
                dotRadiusPx = dotRadius,
                ageLabelWidthPx = ageLabel?.let(input.paints.stalenessTextPaint::measureText),
                clearancePx = TemperatureGraphStyle.dpToPx(input.context, input.labelScale),
            )
        val valueLayout =
            resolveValueLabelLayout(
                clampedX = clampedX,
                fetchY = fetchY,
                dotRadius = dotRadius,
                valueWidth = valuePaint.measureText(valueLabel),
                sideGap = sideGap,
                aboveGap =
                    TemperatureGraphStyle.dpToPx(
                        input.context,
                        TemperatureGraphStyle.FETCH_DOT_ABOVE_GAP_DP * input.labelScale,
                    ),
                widthPx = input.widthPx,
                baselineOffset = valuePaint.textSize / VALUE_LABEL_BASELINE_DIVISOR,
                ascent = TemperatureGraphStyle.fontAscent(valuePaint),
                descent = TemperatureGraphStyle.fontDescent(valuePaint),
            )

        val staleness =
            resolveStalenessPlan(
                input = input,
                clampedX = clampedX,
                fetchY = fetchY,
                dotRadius = dotRadius,
                ringBounds =
                    RectF(
                        clampedX - outerRadius,
                        fetchY - outerRadius,
                        clampedX + outerRadius,
                        fetchY + outerRadius,
                ),
                valueLayout = valueLayout,
                ageLabel = ageLabel,
            )

        return Plan(
            observedAt = observedAt,
            clampedX = clampedX,
            fetchY = fetchY,
            dotRadius = dotRadius,
            outerRadius = outerRadius,
            lastObservedTemp = lastObservedTemp,
            valueLabel = valueLabel,
            valueLayout = valueLayout,
            staleness = staleness,
        )
    }

    fun reserve(
        plan: Plan,
        obstacles: TemperatureGraphObstacleRegistry,
    ) {
        obstacles.add(TemperatureGraphObstacleType.FETCH_DOT_RING, plan.ringBounds())
        plan.valueLayout?.let {
            obstacles.add(TemperatureGraphObstacleType.FETCH_DOT_VALUE, it.bounds)
        }
    }

    fun draw(
        plan: Plan,
        input: Input,
        obstacles: TemperatureGraphObstacleRegistry,
    ) {
        val localDotPaint =
            Paint(input.paints.dotPaint).apply {
                color = com.weatherwidget.shared.util.WeatherColors.OBSERVED
            }
        input.canvas.drawCircle(plan.clampedX, plan.fetchY, plan.dotRadius, localDotPaint)
        input.canvas.drawCircle(plan.clampedX, plan.fetchY, plan.dotRadius, input.paints.ringPaint)
        input.canvas.drawCircle(plan.clampedX, plan.fetchY, plan.outerRadius, input.paints.outerRingPaint)

        plan.valueLayout?.let { valueLayout ->
            val localValuePaint =
                Paint(input.paints.fetchDotValueTextPaint).apply {
                    textAlign = valueLayout.align
                }
            input.canvas.drawText(plan.valueLabel, valueLayout.x, valueLayout.y, localValuePaint)
        }

        // The provisional age rectangle reserved space for earlier label stages. It must not
        // participate in final placement or it collides with itself.
        obstacles.remove(TemperatureGraphObstacleType.FETCH_DOT_AGE_RESERVATION)
        val stalenessResult = drawStaleness(plan, input, obstacles)

        input.onResolved?.invoke(
            FetchDotDebug(
                observedAt = plan.observedAt,
                fetchDotX = plan.clampedX,
                fetchY = plan.fetchY,
                withinWindow = true,
                ageText =
                    if (plan.staleness != null) {
                        "${plan.valueLabel} (${plan.staleness.ageLabel})"
                    } else {
                        plan.valueLabel
                    },
                valueColor = input.paints.fetchDotValueTextPaint.color,
                stalenessColor = plan.staleness?.let { input.paints.stalenessTextPaint.color },
                stalenessLabelY = stalenessResult?.first,
                dotRadius = plan.dotRadius,
                stalenessBounds = stalenessResult?.second,
            ),
        )
    }

    private fun drawStaleness(
        plan: Plan,
        input: Input,
        obstacles: TemperatureGraphObstacleRegistry,
    ): Pair<Float, RectF>? {
        val staleness = plan.staleness ?: return null
        val externalBounds = obstacles.bounds().map { it.toGraphRect() }
        val bump =
            TemperatureGraphStyle.dpToPx(
                input.context,
                TemperatureGraphStyle.FETCH_DOT_ABOVE_GAP_DP * input.labelScale,
            )
        val placement =
            FetchDotLabel.placeAgeLabel(
                centerX = plan.clampedX,
                dotY = plan.fetchY,
                dotRadius = plan.dotRadius,
                padding = staleness.padding,
                labelWidth = staleness.ageWidth,
                ascent = staleness.ascent,
                descent = staleness.descent,
                bottomLimit = input.graphTop + input.graphHeight,
                existingBounds = externalBounds,
                topLimit = GraphLabelArea.TOP,
                minorOverlapThreshold = staleness.minorOverlapThreshold,
                bumpStepPx = bump,
            )

        if (placement.drawLeaderLine) {
            input.canvas.drawLine(
                placement.centerX,
                placement.leaderStartY,
                placement.centerX,
                placement.leaderEndY,
                input.paints.actualLeaderLinePaint,
            )
        }

        input.canvas.drawText(
            staleness.ageLabel,
            placement.centerX,
            placement.baselineY,
            input.paints.stalenessTextPaint,
        )
        val bounds = placement.bounds.toRectF()
        obstacles.replace(
            removedType = TemperatureGraphObstacleType.FETCH_DOT_AGE_RESERVATION,
            finalType = TemperatureGraphObstacleType.FETCH_DOT_AGE,
            bounds = bounds,
        )
        return placement.baselineY to RectF(bounds)
    }

    private fun resolveStalenessPlan(
        input: Input,
        clampedX: Float,
        fetchY: Float,
        dotRadius: Float,
        ringBounds: RectF,
        valueLayout: ValueLabelLayout?,
        ageLabel: String?,
    ): StalenessPlan? {
        ageLabel ?: return null
        val paint = input.paints.stalenessTextPaint
        val ageWidth = paint.measureText(ageLabel)
        val ascent = TemperatureGraphStyle.fontAscent(paint)
        val descent = TemperatureGraphStyle.fontDescent(paint)
        val padding =
            TemperatureGraphStyle.dpToPx(
                input.context,
                TemperatureGraphStyle.FETCH_DOT_SIDE_GAP_DP * input.labelScale,
            )
        val minorOverlapThreshold = paint.textSize * STALENESS_MINOR_OVERLAP_RATIO
        val provisional =
            FetchDotLabel.placeAgeLabel(
                centerX = clampedX,
                dotY = fetchY,
                dotRadius = dotRadius,
                padding = padding,
                labelWidth = ageWidth,
                ascent = ascent,
                descent = descent,
                bottomLimit = input.graphTop + input.graphHeight,
                existingBounds = buildList {
                    add(ringBounds.toGraphRect())
                    valueLayout?.let { add(it.bounds.toGraphRect()) }
                },
                topLimit = GraphLabelArea.TOP,
                minorOverlapThreshold = minorOverlapThreshold,
            )
        return StalenessPlan(
            ageLabel = ageLabel,
            ageWidth = ageWidth,
            ascent = ascent,
            descent = descent,
            padding = padding,
            minorOverlapThreshold = minorOverlapThreshold,
            provisional = provisional,
        )
    }

    private fun resolveAgeLabel(input: Input): String? {
        val ageMinutes =
            input.fetchTime?.let {
                Duration.between(it, input.currentTime).toMinutes()
            } ?: 0L
        val hoursSpan =
            Duration.between(input.hours.first().dateTime, input.hours.last().dateTime).toHours()
        return TemperatureGraphStyle.formatAgeLabel(ageMinutes, hoursSpan)
    }

    /**
     * Picks RIGHT, then LEFT, then ABOVE. The staleness label prefers ABOVE and flips BELOW when
     * ABOVE is occupied (including if the value label fell back to ABOVE) or clips the top.
     */
    private fun resolveValueLabelLayout(
        clampedX: Float,
        fetchY: Float,
        dotRadius: Float,
        valueWidth: Float,
        sideGap: Float,
        aboveGap: Float,
        widthPx: Int,
        baselineOffset: Float,
        ascent: Float,
        descent: Float,
    ): ValueLabelLayout? {
        if (clampedX + dotRadius + sideGap + valueWidth <= widthPx) {
            val x = clampedX + dotRadius + sideGap
            val y = fetchY + baselineOffset
            return ValueLabelLayout(
                x,
                y,
                RectF(x, y + ascent, x + valueWidth, y + descent),
                Paint.Align.LEFT,
            )
        }
        if (clampedX - dotRadius - sideGap - valueWidth >= 0) {
            val x = clampedX - dotRadius - sideGap
            val y = fetchY + baselineOffset
            return ValueLabelLayout(
                x,
                y,
                RectF(x - valueWidth, y + ascent, x, y + descent),
                Paint.Align.RIGHT,
            )
        }
        if (fetchY - dotRadius - aboveGap + ascent >= 0) {
            val x = clampedX
            val y = fetchY - dotRadius - aboveGap
            return ValueLabelLayout(
                x,
                y,
                RectF(x - valueWidth / 2f, y + ascent, x + valueWidth / 2f, y + descent),
                Paint.Align.CENTER,
            )
        }
        return null
    }

    private fun GraphRect.toRectF(): RectF = RectF(left, top, right, bottom)

    private fun RectF.toGraphRect(): GraphRect = GraphRect(left, top, right, bottom)
}
