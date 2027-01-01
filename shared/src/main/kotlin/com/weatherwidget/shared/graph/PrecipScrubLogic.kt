package com.weatherwidget.shared.graph

import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.shared.util.HourLabelFormatter
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

/**
 * Shared rain-probability curve hover/scrub logic for the hourly precipitation graph on desktop
 * (upper ~72% hover zone and dry lower-zone gaps) and Android fullscreen (long-press + drag scrub).
 */
object PrecipScrubLogic {
    data class Point(
        val x: Float,
        val y: Float,
        val timestampMs: Long,
        val precipProbability: Int,
        val precipAmountMm: Float? = null,
    )

    data class Readout(
        val index: Int,
        val point: Point,
        val label: String,
    )

    /**
     * Resolves the nearest plotted rain-chance point at `([pointerX], [pointerY])`, returning
     * `null` outside `[graphTop, graphBottom]` or when hovering an excluded control pill
     * (such as `Radar` or `Sim loop`).
     */
    fun resolve(
        points: List<Point>,
        pointerX: Float,
        pointerY: Float,
        graphTop: Float,
        graphBottom: Float,
        nowMs: Long,
        excludedRects: List<GraphRect> = emptyList(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Readout? {
        if (points.isEmpty() || pointerY !in graphTop..graphBottom) return null
        if (excludedRects.any { pointerX in it.left..it.right && pointerY in it.top..it.bottom }) {
            return null
        }
        val idx = points.indices.minByOrNull { abs(points[it].x - pointerX) } ?: return null
        val pt = points[idx]
        val hour = Instant.ofEpochMilli(pt.timestampMs).atZone(zone).hour
        val hourLabel = HourLabelFormatter.hourLabel(hour)
        val pct = pt.precipProbability.coerceIn(0, 100)
        val rateSuffix = if (pt.timestampMs + 3_600_000L > nowMs) {
            val mm = pt.precipAmountMm
            if (mm != null && mm >= RainIntensityScale.MIN_VISIBLE_MM_PER_HOUR) {
                " \u00B7 ${DailyRainLabels.formatPrecipAmount(mm)}/hr"
            } else {
                ""
            }
        } else {
            ""
        }
        return Readout(
            index = idx,
            point = pt,
            label = "$hourLabel \u00B7 $pct%$rateSuffix",
        )
    }

    /** Places the compact scrub pill near the curve dot, delegating to [CloudScrubLogic.placePill]. */
    fun placePill(
        pointX: Float,
        pointY: Float,
        pillWidth: Float,
        pillHeight: Float,
        containerWidth: Float,
        graphTop: Float,
        graphBottom: Float,
        verticalGapPx: Float,
        edgeMarginPx: Float,
    ): CloudScrubLogic.PillPosition = CloudScrubLogic.placePill(
        pointX = pointX,
        pointY = pointY,
        pillWidth = pillWidth,
        pillHeight = pillHeight,
        containerWidth = containerWidth,
        graphTop = graphTop,
        graphBottom = graphBottom,
        verticalGapPx = verticalGapPx,
        edgeMarginPx = edgeMarginPx,
    )
}
