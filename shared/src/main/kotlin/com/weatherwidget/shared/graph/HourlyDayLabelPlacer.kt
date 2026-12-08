package com.weatherwidget.shared.graph

import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Locale

/**
 * Shared edge day-of-week label placement ("Mon" / "Tue") for all hourly graphs across Android
 * (temperature, precipitation, cloud cover) and Desktop.
 *
 * Replaces three separate platform/renderer implementations with one rule:
 * - Resolves left/right dates, `isToday`, and localized short weekday strings via
 *   [HourlyTimelineGeometry.dayLabelEndpoints].
 * - Searches strictly inside `[maxOf(graphTop, headerBandBottomPx) + topInsetPx, graphBottom]`,
 *   so day labels clear both Android's overlaying RemoteViews header band and the bottom footer
 *   icon/time row.
 * - Prefers the top slot when unobstructed, then steps downward to the highest clear slot before
 *   falling back to the bottom of the plot band (`graphBottom`, never below it into the footer).
 */
object HourlyDayLabelPlacer {
    enum class Side { LEFT, RIGHT }

    data class FontMetrics(
        val ascent: Float,
        val descent: Float,
    ) {
        val height: Float get() = (descent - ascent).coerceAtLeast(0f)
    }

    data class Placement(
        val side: Side,
        val text: String,
        val date: LocalDate,
        /** Horizontal center of the text box. */
        val x: Float,
        /** Text baseline Y (`bounds.top - ascent`); equals `bounds.bottom` when `descent == 0f`. */
        val baselineY: Float,
        val bounds: GraphRect,
        val placement: String,
        val isToday: Boolean,
    )

    /** Vertical clearance (dp) between day labels and plotted curves. */
    const val CURVE_PAD_DP = 2f

    private const val SCAN_STEPS = 25 // 0%, 4%, 8%, ..., 100%

    fun computePlacements(
        firstDateTime: LocalDateTime,
        lastDateTime: LocalDateTime,
        currentTime: LocalDateTime,
        widthPx: Float,
        graphTop: Float,
        graphBottom: Float,
        measureText: (text: String, isToday: Boolean) -> Float,
        metricsFor: (isToday: Boolean) -> FontMetrics,
        obstacles: List<GraphRect>,
        headerBandBottomPx: Float = 0f,
        topInsetPx: Float = 0f,
        obstaclePadPx: Float = 0f,
        curveSeries: List<List<Pair<Float, Float>>> = emptyList(),
        curvePadPx: Float = 0f,
        locale: Locale = Locale.getDefault(),
    ): List<Placement> {
        val endpoints = HourlyTimelineGeometry.dayLabelEndpoints(
            firstDateTime = firstDateTime,
            lastDateTime = lastDateTime,
            currentTime = currentTime,
            locale = locale,
        )
        return computePlacements(
            leftDate = endpoints.leftDate,
            rightDate = endpoints.rightDate,
            leftText = endpoints.leftText,
            rightText = endpoints.rightText,
            today = endpoints.today,
            widthPx = widthPx,
            graphTop = graphTop,
            graphBottom = graphBottom,
            measureText = measureText,
            metricsFor = metricsFor,
            obstacles = obstacles,
            headerBandBottomPx = headerBandBottomPx,
            topInsetPx = topInsetPx,
            obstaclePadPx = obstaclePadPx,
            curveSeries = curveSeries,
            curvePadPx = curvePadPx,
        )
    }

    fun computePlacements(
        leftDate: LocalDate,
        rightDate: LocalDate,
        leftText: String,
        rightText: String,
        today: LocalDate,
        widthPx: Float,
        graphTop: Float,
        graphBottom: Float,
        measureText: (text: String, isToday: Boolean) -> Float,
        metricsFor: (isToday: Boolean) -> FontMetrics,
        obstacles: List<GraphRect>,
        headerBandBottomPx: Float = 0f,
        topInsetPx: Float = 0f,
        obstaclePadPx: Float = 0f,
        curveSeries: List<List<Pair<Float, Float>>> = emptyList(),
        curvePadPx: Float = 0f,
    ): List<Placement> {
        data class Candidate(val side: Side, val date: LocalDate, val text: String)

        val candidates = listOf(
            Candidate(Side.LEFT, leftDate, leftText),
            Candidate(Side.RIGHT, rightDate, rightText),
        )
        val plotTop = maxOf(graphTop, headerBandBottomPx) + topInsetPx.coerceAtLeast(0f)
        val pad = obstaclePadPx.coerceAtLeast(0f)
        val cPad = curvePadPx.coerceAtLeast(0f)
        val nonEmptyCurves = curveSeries.filter { it.size >= 2 }
        val placedBounds = mutableListOf<GraphRect>()

        fun collidesObstacle(box: GraphRect): Boolean {
            val testBox = if (pad > 0f) {
                GraphRect(box.left - pad, box.top - pad, box.right + pad, box.bottom + pad)
            } else {
                box
            }
            return obstacles.any { it.intersects(testBox) } || placedBounds.any { it.intersects(testBox) }
        }

        fun collidesCurve(box: GraphRect): Boolean {
            if (nonEmptyCurves.isEmpty()) return false
            val testBox = if (cPad > 0f) {
                GraphRect(box.left, box.top - cPad, box.right, box.bottom + cPad)
            } else {
                box
            }
            return nonEmptyCurves.any { !curveIntrusionInLabel(it, testBox).isEmpty }
        }

        fun placementTag(step: Int): String = when (step) {
            0 -> "TOP"
            SCAN_STEPS -> "BOTTOM"
            else -> "yFrac=${(step * 100) / SCAN_STEPS}%"
        }

        return buildList(candidates.size) {
            for (candidate in candidates) {
                val isToday = candidate.date == today
                val metrics = metricsFor(isToday)
                val labelHeight = metrics.height
                val textWidth = measureText(candidate.text, isToday).coerceAtLeast(0f)
                val halfW = textWidth / 2f
                val maxCenter = (widthPx - halfW).coerceAtLeast(halfW)
                val x = when (candidate.side) {
                    Side.LEFT -> halfW.coerceAtMost(widthPx)
                    Side.RIGHT -> (widthPx - halfW).coerceIn(0f, maxCenter)
                }

                val minTop = plotTop
                val maxTop = (graphBottom - labelHeight).coerceAtLeast(minTop)
                val travel = maxTop - minTop

                fun boxAt(top: Float) = GraphRect(
                    left = x - halfW,
                    top = top,
                    right = x + halfW,
                    bottom = top + labelHeight,
                )

                var chosenTop: Float? = null
                var chosenTag = "BOTTOM_FALLBACK"
                var obstacleOnlyTop: Float? = null
                var obstacleOnlyTag = "BOTTOM_FALLBACK"

                for (step in 0..SCAN_STEPS) {
                    val frac = step.toFloat() / SCAN_STEPS.toFloat()
                    val top = minTop + travel * frac
                    val box = boxAt(top)
                    if (!collidesObstacle(box)) {
                        if (obstacleOnlyTop == null) {
                            obstacleOnlyTop = top
                            obstacleOnlyTag = placementTag(step)
                        }
                        if (!collidesCurve(box)) {
                            chosenTop = top
                            chosenTag = placementTag(step)
                            break
                        }
                    }
                    if (travel <= 0f) break
                }

                val finalTop = chosenTop ?: obstacleOnlyTop ?: maxTop
                val finalTag = if (chosenTop != null) chosenTag else obstacleOnlyTag
                val finalBox = boxAt(finalTop)
                val placement = Placement(
                    side = candidate.side,
                    text = candidate.text,
                    date = candidate.date,
                    x = x,
                    baselineY = finalTop - metrics.ascent,
                    bounds = finalBox,
                    placement = finalTag,
                    isToday = isToday,
                )
                add(placement)
                placedBounds.add(finalBox)
            }
        }
    }
}
