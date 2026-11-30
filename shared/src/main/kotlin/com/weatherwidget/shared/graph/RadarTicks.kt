package com.weatherwidget.shared.graph

import com.weatherwidget.shared.observations.RainNow
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.shared.radar.RadarRain
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.cos
import kotlin.math.sin

/**
 * The hourly rain graph's radar strip, both platforms: one mark along the graph's bottom edge per wet
 * radar frame, in that frame's own 10-minute slot, coloured by strength ([RadarRain.markArgb]). A
 * teardrop when the slot is wide enough to show one, else a tick filling the slot
 * (plans/261130-hourly-radar-drops-and-detail.md). Marks, not a line or bars: radar gives no amount,
 * and the graph's lines and "Act" are measurements (plans/261129-radar-observed-rain-history.md).
 */
object RadarTicks {
    /** Pale and thin for an unconfirmed weak echo; solid for confirmed sprinkles and radar rain. */
    const val THIN_HEIGHT_DP = 2f
    const val SOLID_HEIGHT_DP = 4f

    /**
     * A 10-minute slot at least this wide draws drops; narrower ones draw ticks. 6 dp drew ticks on
     * the desktop's default 18 h view (≈5.6 dp slots on a HiDPI screen, user 2026-11-30: "I don't
     * see rain drops"), and a phone's 18 h view has ≈3–4 dp slots ("Can we get skinny rain drops on
     * fold-4?"). Narrow slots draw skinny drops: full height, at most [DROP_MAX_SLOT_FRACTION] slots wide.
     */
    const val DROP_MIN_SLOT_DP = 2.5f

    /** A drop is at most this many slots wide, so neighbouring drops may just touch. */
    const val DROP_MAX_SLOT_FRACTION = 1.4f

    /** A drop's drawn width for a mark of [heightPx]: its natural width, capped by its slot. */
    fun dropWidthPx(tick: Tick, heightPx: Float): Float =
        minOf(heightPx * DROP_WIDTH_RATIO, (tick.right - tick.left) * DROP_MAX_SLOT_FRACTION)

    /** Drop heights by strength: light echo, sprinkles, rain, heavy. */
    const val DROP_LIGHT_DP = 6f
    const val DROP_SPRINKLES_DP = 8f
    const val DROP_RAIN_DP = 9f
    const val DROP_HEAVY_DP = 11f

    /** A drop's width as a fraction of its height (the classic teardrop is about two-thirds). */
    const val DROP_WIDTH_RATIO = 0.68f

    enum class Shape { TICK, DROP }

    /**
     * One mark, in graph px: a tick fills `[left, right] × [bottom − height, bottom]`; a drop is
     * [RadarDrop.outline] centred on `(left + right) / 2` with its round end on the bottom edge.
     * [frame] is null for an hour summarized without its frames (drawn as before: one tick per hour).
     */
    data class Tick(
        val left: Float,
        val right: Float,
        val heightDp: Float,
        val argb: Long,
        val kind: RadarRain.Kind,
        val shape: Shape = Shape.TICK,
        val frame: RadarFrameRow? = null,
    ) {
        val centerX: Float get() = (left + right) / 2f
    }

    /**
     * [hours] as the graph lays them out: hour `i` starts at [xAt]`(i)` and is [hourWidth] wide;
     * [pxPerDp] decides drops against ticks. Hours without radar get no mark.
     */
    fun build(
        hours: List<RainPeriodSelection.RainHour>,
        xAt: (Int) -> Float,
        hourWidth: Float,
        pxPerDp: Float = 1f,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<Tick> {
        val slot = hourWidth * RadarRain.STEP_MINUTES / 60f
        val drops = slot >= DROP_MIN_SLOT_DP * pxPerDp
        return hours.flatMapIndexed { i, hour ->
            val radar = hour.radar ?: return@flatMapIndexed emptyList()
            val start = xAt(i)
            if (radar.frames.isEmpty()) {
                val fraction = (radar.wetMinutes / 60f).coerceIn(0f, 1f)
                return@flatMapIndexed listOf(
                    Tick(
                        left = start,
                        right = start + hourWidth * fraction,
                        heightDp = tickHeight(radar.kind),
                        argb = RadarRain.tickArgb(radar.kind),
                        kind = radar.kind,
                    ),
                )
            }
            radar.frames.filter { it.isWet }.map { frame ->
                val minute = LocalDateTime.ofInstant(Instant.ofEpochMilli(frame.frameTimeMs), zone).minute
                val left = start + hourWidth * minute / 60f
                val kind = RadarRain.frameKind(frame)
                Tick(
                    left = left,
                    // Not clipped at the hour's end: an :53 frame's slot runs into the next hour.
                    right = left + slot,
                    heightDp = if (drops) dropHeight(frame) else tickHeight(kind),
                    argb = RadarRain.markArgb(frame),
                    kind = kind,
                    shape = if (drops) Shape.DROP else Shape.TICK,
                    frame = frame,
                )
            }
        }
    }

    private fun tickHeight(kind: RadarRain.Kind) = if (kind == RadarRain.Kind.LIGHT_ECHO) THIN_HEIGHT_DP else SOLID_HEIGHT_DP

    private fun dropHeight(frame: RadarFrameRow) = when {
        frame.level == RainNow.Level.HEAVY -> DROP_HEAVY_DP
        RadarRain.frameKind(frame) == RadarRain.Kind.RAIN -> DROP_RAIN_DP
        RadarRain.frameKind(frame) == RadarRain.Kind.SPRINKLES -> DROP_SPRINKLES_DP
        else -> DROP_LIGHT_DP
    }

    /** The marks within [slopPx] of [x], nearest first: what a pointer over the strip is on. */
    fun at(ticks: List<Tick>, x: Float, slopPx: Float): List<Tick> =
        ticks.filter { x >= it.left - slopPx && x <= it.right + slopPx }.sortedBy { kotlin.math.abs(it.centerX - x) }
}

/** The teardrop both platforms fill: one outline, so the drops match pixel for pixel in shape. */
object RadarDrop {
    /**
     * The drop's outline as a closed polygon: point up, round end resting on [bottom], [height] tall
     * and at most [width] wide, centred on [cx]. The teardrop curve `x = sin t · sin(t/2)`,
     * `y = (1 − cos t)/2` traced over [segments] steps.
     */
    fun outline(cx: Float, bottom: Float, width: Float, height: Float, segments: Int = 28): List<Pair<Float, Float>> {
        val top = bottom - height
        // The curve's widest point is 0.7698 of its unit radius; scale so it spans [width].
        val r = width / 2f / 0.7698f
        return (0 until segments).map { k ->
            val t = 2.0 * Math.PI * k / segments
            val x = cx + (r * sin(t) * sin(t / 2)).toFloat()
            val y = top + (height * (1 - cos(t)) / 2).toFloat()
            x to y
        }
    }
}
