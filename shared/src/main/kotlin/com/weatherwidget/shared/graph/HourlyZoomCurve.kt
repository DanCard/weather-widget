package com.weatherwidget.shared.graph

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Continuous hourly zoom span curve shared by Desktop and Android's full-screen interactive viewer.
 *
 * `zoomFactor` `z` in `[0, 1]`: `0` = tightest (`±2h`), `1` = widest (history-leaning 30 days back /
 * 7 days forward). Spans interpolate geometrically across orders of magnitude, with the forward half
 * piecewise-anchored to [ZoomStage.WIDE] and [ZoomStage.TWO_DAY] so discrete stage clicks/taps land
 * on the exact same windows as the Android home-screen widget.
 */
object HourlyZoomCurve {
    const val MIN_BACK_HOURS = 2
    const val MAX_BACK_HOURS = 720
    const val MIN_FORWARD_HOURS = 2
    const val MAX_FORWARD_HOURS = 168

    /** Default zoom factor matching [ZoomStage.WIDE] (9h back / 9h forward = 18h total). */
    const val DEFAULT_ZOOM_FACTOR = 0.256f

    /** Full calendar day span framed by a day click/tap. */
    const val DAY_VIEW_SPAN_HOURS = 24

    fun backHoursFor(zoomFactor: Float): Int =
        geomInterp(MIN_BACK_HOURS, MAX_BACK_HOURS, zoomFactor)

    fun forwardHoursFor(zoomFactor: Float): Int {
        val z = zoomFactor.coerceIn(0f, 1f)
        val anchors = forwardAnchors
        val upper = anchors.indexOfFirst { it.first >= z }.let { if (it <= 0) 1 else it }
        val (z0, f0) = anchors[upper - 1]
        val (z1, f1) = anchors[upper]
        val t = (z - z0) / (z1 - z0)
        return (f0 * (f1 / f0).pow(t)).roundToInt().coerceIn(MIN_FORWARD_HOURS, MAX_FORWARD_HOURS)
    }

    private val forwardAnchors: List<Pair<Float, Float>> by lazy {
        val narrowCeiling = backHoursInverse(
            ZoomStage.NARROW.window(HourlyZoomRules.MAX_NARROW_SPAN_HOURS).backHours,
        )
        val stages = listOf(ZoomStage.WIDE, ZoomStage.TWO_DAY)
            .map { stage -> backHoursInverse(stage.window().backHours) to stage.window().forwardHours.toFloat() }
            .sortedBy { it.first }
        listOf(
            0f to MIN_FORWARD_HOURS.toFloat(),
            narrowCeiling to geomInterpRaw(MIN_FORWARD_HOURS, MAX_FORWARD_HOURS, narrowCeiling),
        ) + stages + listOf(1f to MAX_FORWARD_HOURS.toFloat())
    }

    /** Total visible span (`back + forward`) in hours for [zoomFactor]. */
    fun totalSpanHoursFor(zoomFactor: Float): Int =
        backHoursFor(zoomFactor) + forwardHoursFor(zoomFactor)

    /** Left/right nav-arrow step in hours for [zoomFactor], delegating to [HourlyZoomRules.navJumpHours]. */
    fun navJumpHours(zoomFactor: Float): Int =
        HourlyZoomRules.navJumpHours(totalSpanHoursFor(zoomFactor))

    /** Maps a discrete [ZoomStage] to the continuous [zoomFactor] that reproduces its exact span. */
    fun zoomFactorForStage(
        stage: ZoomStage,
        narrowSpanHours: Int = HourlyZoomRules.DEFAULT_NARROW_SPAN_HOURS,
    ): Float {
        if (stage == ZoomStage.NARROW) {
            return narrowZoomFactors.getValue(HourlyZoomRules.clampNarrowSpan(narrowSpanHours))
        }
        return backHoursInverse(stage.window(narrowSpanHours).backHours)
    }

    /** The nearest discrete [ZoomStage] for a continuous [zoomFactor]. */
    fun nearestStage(
        zoomFactor: Float,
        narrowSpanHours: Int = HourlyZoomRules.DEFAULT_NARROW_SPAN_HOURS,
    ): ZoomStage = ZoomStage.nearestByTotalSpan(totalSpanHoursFor(zoomFactor), narrowSpanHours)

    /** Builds a [ZoomWindow] matching [zoomFactor] for Android and desktop graph builders. */
    fun windowFor(
        zoomFactor: Float,
        narrowSpanHours: Int = HourlyZoomRules.DEFAULT_NARROW_SPAN_HOURS,
    ): ZoomWindow {
        val back = backHoursFor(zoomFactor)
        val forward = forwardHoursFor(zoomFactor)
        val total = back + forward
        return ZoomWindow(
            stage = nearestStage(zoomFactor, narrowSpanHours),
            backHours = back.toLong(),
            forwardHours = forward.toLong(),
            navJump = HourlyZoomRules.navJumpHours(total),
            labelInterval = HourlyZoomRules.labelIntervalForSpan(total),
            smoothIterations = HourlyZoomRules.smoothIterationsForSpan(total),
        )
    }

    /** Zoom factor whose total span (`back + forward`) is closest to [DAY_VIEW_SPAN_HOURS] (24h). */
    val dayViewZoomFactor: Float by lazy {
        (0..1000)
            .map { it / 1000f }
            .minBy { z -> abs(backHoursFor(z) + forwardHoursFor(z) - DAY_VIEW_SPAN_HOURS) }
    }

    private val narrowZoomFactors: Map<Int, Float> by lazy {
        val steps = (0..1000).map { it / 1000f }
        (HourlyZoomRules.MIN_NARROW_SPAN_HOURS..HourlyZoomRules.MAX_NARROW_SPAN_HOURS).associateWith { span ->
            steps.firstOrNull { z -> backHoursFor(z) + forwardHoursFor(z) == span }
                ?: steps.minBy { z -> abs(backHoursFor(z) + forwardHoursFor(z) - span) }
        }
    }

    private fun geomInterp(min: Int, max: Int, z: Float): Int =
        geomInterpRaw(min, max, z).roundToInt().coerceIn(min, max)

    private fun geomInterpRaw(min: Int, max: Int, z: Float): Float =
        min * (max.toFloat() / min).pow(z.coerceIn(0f, 1f))

    private fun backHoursInverse(backHours: Long): Float =
        (ln(backHours.toFloat() / MIN_BACK_HOURS) / ln(MAX_BACK_HOURS.toFloat() / MIN_BACK_HOURS))
            .coerceIn(0f, 1f)
}
