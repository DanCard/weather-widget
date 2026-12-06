package com.weatherwidget.shared.graph

import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.shared.radar.RadarRain
import java.time.ZoneId

/**
 * Shared hit-testing for the precipitation graph's radar strip (desktop hover & Android full-screen tap/drag).
 */
object RadarStripHitTest {
    /**
     * Resolves the shower detail text (`RadarRain.detailText`) for a pointer at `([xPx], [yPx])`,
     * or null when outside `[stripTop..stripBottom]` or when no radar mark sits within [slopPx].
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

    /** Clamped top-left placement for the inline radar detail box directly above [stripTop]. */
    fun placeDetailBox(
        pointerX: Float,
        boxWidth: Float,
        boxHeight: Float,
        containerWidth: Float,
        stripTop: Float,
        gapAboveStripPx: Float,
    ): Pair<Float, Float> {
        val left = (pointerX - boxWidth / 2f).coerceIn(0f, (containerWidth - boxWidth).coerceAtLeast(0f))
        val top = (stripTop - boxHeight - gapAboveStripPx).coerceAtLeast(0f)
        return left to top
    }
}
