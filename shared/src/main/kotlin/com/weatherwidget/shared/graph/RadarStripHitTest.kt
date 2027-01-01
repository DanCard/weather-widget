package com.weatherwidget.shared.graph

import com.weatherwidget.shared.radar.ObservedRainTimeline
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.shared.radar.RadarRain
import java.time.ZoneId

/**
 * Shared hit-testing for the precipitation graph's radar/shower actuals (desktop hover & Android full-screen tap/drag).
 */
object RadarStripHitTest {
    /**
     * Maximum fraction of `graphHeight` (measured upward from `graphBottom`) that triggers the
     * detailed 2-line rainfall/radar/forecast popup. Keeping rainfall detail hits in the lower
     * band leaves the upper ~72% of the plot free for unobstructed rain-probability inspection
     * and curve scrubbing.
     */
    const val DETAIL_ZONE_MAX_HEIGHT_FRACTION = 0.28f

    /** Minimum vertical height (dp) of the lower rainfall-detail hit band on compact graphs. */
    const val DETAIL_ZONE_MIN_HEIGHT_DP = 36f

    /**
     * Returns the Y ceiling (`top`) of the lower rainfall-detail hit band, clamped inside
     * `[graphTop, graphBottom]`.
     */
    fun detailZoneTop(
        graphTop: Float,
        graphBottom: Float,
        graphHeight: Float,
        pxPerDp: Float,
    ): Float {
        val bandH = maxOf(
            graphHeight * DETAIL_ZONE_MAX_HEIGHT_FRACTION,
            DETAIL_ZONE_MIN_HEIGHT_DP * pxPerDp,
        )
        return (graphBottom - bandH).coerceIn(graphTop, graphBottom)
    }

    /**
     * Resolves the 2-line [ObservedRainTimeline.ShowerDetail] for a pointer at `([xPx], [yPx])`
     * over a past shower's lower detail zone (`[hitTop..hitBottom]`), or null when outside or not
     * near any shower within [slopPx].
     */
    fun showerDetailAt(
        showers: List<ObservedRainTimeline.ShowerSpan>,
        xAtTime: (Long) -> Float,
        xPx: Float,
        yPx: Float,
        hitTop: Float,
        hitBottom: Float,
        slopPx: Float,
    ): ObservedRainTimeline.ShowerDetail? {
        if (showers.isEmpty() || yPx < hitTop || yPx > hitBottom) return null
        val hit = showers.filter { s ->
            val left = xAtTime(s.startMs) - slopPx
            val right = xAtTime(s.endMs) + slopPx
            xPx in left..right
        }.minByOrNull { s ->
            val mid = (xAtTime(s.startMs) + xAtTime(s.endMs)) / 2f
            kotlin.math.abs(xPx - mid)
        }
        return hit?.detail
    }

    /**
     * Resolves a 2-line [ObservedRainTimeline.ShowerDetail] for a pointer hovering/tapping a future
     * Nowcast or hourly forecast rainfall bar inside `[hitTop..graphBottom + slopPx]`, or null when
     * outside or not over any future bar.
     */
    fun futureDetailAt(
        future: ObservedRainTimeline.FutureBars,
        xAtTime: (Long) -> Float,
        xPx: Float,
        yPx: Float,
        graphBottom: Float,
        graphHeight: Float,
        slopPx: Float,
        zone: ZoneId = ZoneId.systemDefault(),
        hitTop: Float = Float.NEGATIVE_INFINITY,
    ): ObservedRainTimeline.ShowerDetail? {
        if (yPx < hitTop || yPx > graphBottom + slopPx) return null
        fun pick(bars: List<ObservedRainTimeline.IntensityBar>): ObservedRainTimeline.IntensityBar? =
            bars.filter { bar ->
                val left = xAtTime(bar.startMs) - slopPx
                val right = xAtTime(bar.endMs) + slopPx
                if (xPx !in left..right) return@filter false
                val barH = RainIntensityScale.barHeightPx(bar.heightFraction, graphHeight)
                val barTop = maxOf(hitTop, graphBottom - barH - slopPx * 2f)
                yPx >= barTop
            }.minByOrNull { bar ->
                val mid = (xAtTime(bar.startMs) + xAtTime(bar.endMs)) / 2f
                kotlin.math.abs(xPx - mid)
            }

        val hit = pick(future.nowcastBars) ?: pick(future.forecastBars) ?: return null
        return ObservedRainTimeline.formatFutureDetail(hit, future, zone)
    }

    /**
     * Resolves a 2-line [ObservedRainTimeline.ShowerDetail] for a pointer hovering/tapping an
     * official rain-gauge tip dot along [graphBottom], or null when not near any marker.
     */
    fun gaugeDetailAt(
        gaugeMarkers: List<ObservedRainTimeline.GaugeMarker>,
        xAtTime: (Long) -> Float,
        xPx: Float,
        yPx: Float,
        graphBottom: Float,
        slopPx: Float,
        zone: ZoneId = ZoneId.systemDefault(),
    ): ObservedRainTimeline.ShowerDetail? {
        if (gaugeMarkers.isEmpty()) return null
        val hitR = maxOf(slopPx * 1.8f, 12f)
        if (yPx < graphBottom - hitR * 2f || yPx > graphBottom + hitR) return null
        val hit = gaugeMarkers
            .map { m -> m to kotlin.math.abs(xPx - xAtTime(m.timestampMs)) }
            .filter { (_, dx) -> dx <= hitR }
            .minByOrNull { (_, dx) -> dx }
            ?.first ?: return null
        return ObservedRainTimeline.formatGaugeDetail(hit, zone)
    }

    /**
     * Unified hover/tap hit-test across past observed showers, standalone rain-gauge dots, and
     * future forecast/Nowcast bars within the lower detail band `[hitTop..graphBottom + slopPx]`.
     * Shared by desktop hover and Android fullscreen tap.
     */
    fun detailAtRain(
        showers: List<ObservedRainTimeline.ShowerSpan>,
        future: ObservedRainTimeline.FutureBars,
        xAtTime: (Long) -> Float,
        xPx: Float,
        yPx: Float,
        hitTop: Float,
        graphBottom: Float,
        graphHeight: Float,
        slopPx: Float,
        zone: ZoneId = ZoneId.systemDefault(),
        gaugeMarkers: List<ObservedRainTimeline.GaugeMarker> = emptyList(),
    ): ObservedRainTimeline.ShowerDetail? =
        showerDetailAt(showers, xAtTime, xPx, yPx, hitTop, graphBottom + slopPx, slopPx)
            ?: gaugeDetailAt(gaugeMarkers, xAtTime, xPx, yPx, graphBottom, slopPx, zone)
            ?: futureDetailAt(future, xAtTime, xPx, yPx, graphBottom, graphHeight, slopPx, zone, hitTop = hitTop)

    /**
     * Resolves the legacy 1-line shower detail text (`RadarRain.detailText`) for a pointer at
     * `([xPx], [yPx])`, or null when outside `[stripTop..stripBottom]` or when no radar mark sits
     * within [slopPx].
     */
    fun detailAt(
        marks: List<RadarTicks.Tick>,
        xPx: Float,
        yPx: Float,
        stripTop: Float,
        stripBottom: Float,
        slopPx: Float,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String? {
        if (marks.isEmpty() || yPx < stripTop || yPx > stripBottom) return null
        val hitFrame = RadarTicks.at(marks, xPx, slopPx).firstOrNull()?.frame ?: return null
        val shower = showerFor(marks.mapNotNull { it.frame }, hitFrame) ?: return null
        return RadarRain.detailText(shower, zone)
    }

    /** Finds the contiguous shower stretch containing [target] across [allFrames]. */
    fun showerFor(allFrames: List<RadarFrameRow>, target: RadarFrameRow): List<RadarFrameRow>? =
        RadarRain.stretches(allFrames).firstOrNull { stretch ->
            stretch.any { it.frameTimeMs == target.frameTimeMs }
        }

    /** Shared edge margin (dp) keeping detail cards comfortably inside the window bounds. */
    const val DETAIL_EDGE_MARGIN_DP = 6f

    /**
     * Wraps [text] into lines that each fit within [maxWidthPx] (according to [measureWidth]).
     * Prefers breaking on `" · "` segment boundaries so timestamps and tiers like `12:43–1:08p trace`
     * stay intact, falling back to word wrapping when a single segment exceeds [maxWidthPx].
     */
    fun wrapText(
        text: String,
        maxWidthPx: Float,
        measureWidth: (String) -> Float,
    ): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || maxWidthPx <= 0f || measureWidth(trimmed) <= maxWidthPx) {
            return listOf(trimmed).filter { it.isNotEmpty() }
        }
        val sep = " · "
        val segments = trimmed.split(sep)
        val out = mutableListOf<String>()
        var current = ""

        fun emitWordWrapped(segment: String) {
            val words = segment.split(' ').filter { it.isNotEmpty() }
            var line = ""
            for (word in words) {
                val candidate = if (line.isEmpty()) word else "$line $word"
                if (line.isEmpty() || measureWidth(candidate) <= maxWidthPx) {
                    line = candidate
                } else {
                    out += line
                    line = word
                }
            }
            if (line.isNotEmpty()) out += line
        }

        for (seg in segments) {
            if (current.isEmpty()) {
                if (measureWidth(seg) <= maxWidthPx) {
                    current = seg
                } else {
                    emitWordWrapped(seg)
                }
            } else {
                val candidate = "$current$sep$seg"
                if (measureWidth(candidate) <= maxWidthPx) {
                    current = candidate
                } else {
                    out += current
                    if (measureWidth(seg) <= maxWidthPx) {
                        current = seg
                    } else {
                        current = ""
                        emitWordWrapped(seg)
                    }
                }
            }
        }
        if (current.isNotEmpty()) out += current
        return out
    }

    /** Clamped top-left placement for the inline radar detail box directly above [stripTop]. */
    fun placeDetailBox(
        pointerX: Float,
        boxWidth: Float,
        boxHeight: Float,
        containerWidth: Float,
        stripTop: Float,
        gapAboveStripPx: Float,
        edgeMarginPx: Float = 0f,
    ): Pair<Float, Float> {
        val minLeft = edgeMarginPx
        val maxLeft = (containerWidth - boxWidth - edgeMarginPx).coerceAtLeast(minLeft)
        val left = (pointerX - boxWidth / 2f).coerceIn(minLeft, maxLeft)
        val top = (stripTop - boxHeight - gapAboveStripPx).coerceAtLeast(edgeMarginPx)
        return left to top
    }
}
