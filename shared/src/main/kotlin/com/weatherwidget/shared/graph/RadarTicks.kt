package com.weatherwidget.shared.graph

import com.weatherwidget.shared.radar.RadarRain

/**
 * The hourly rain graph's radar strip, both platforms: one tick along the graph's bottom edge per
 * hour radar saw rain, starting at the hour and as long as its wet minutes (a full hour fills the
 * slot). Ticks, not a line or bars: radar gives no amount, and the graph's lines and "Act" are
 * measurements (plans/261129-radar-observed-rain-history.md).
 */
object RadarTicks {
    /** Pale and thin for an unconfirmed weak echo; solid for confirmed sprinkles and radar rain. */
    const val THIN_HEIGHT_DP = 2f
    const val SOLID_HEIGHT_DP = 4f

    /** One tick, in graph px; draw `[left, right] × [bottom − height, bottom]`. */
    data class Tick(val left: Float, val right: Float, val heightDp: Float, val argb: Long, val kind: RadarRain.Kind)

    /**
     * [hours] as the graph lays them out: hour `i` starts at [xAt]`(i)` and is [hourWidth] wide.
     * Hours without radar get no tick.
     */
    fun build(hours: List<RainPeriodSelection.RainHour>, xAt: (Int) -> Float, hourWidth: Float): List<Tick> =
        hours.mapIndexedNotNull { i, hour ->
            val radar = hour.radar ?: return@mapIndexedNotNull null
            val left = xAt(i)
            val fraction = (radar.wetMinutes / 60f).coerceIn(0f, 1f)
            Tick(
                left = left,
                right = left + hourWidth * fraction,
                heightDp = if (radar.kind == RadarRain.Kind.LIGHT_ECHO) THIN_HEIGHT_DP else SOLID_HEIGHT_DP,
                argb = RadarRain.tickArgb(radar.kind),
                kind = radar.kind,
            )
        }
}
