package com.weatherwidget.shared.graph

import com.weatherwidget.shared.observations.RainNowDrops
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.shared.radar.RadarRain

/**
 * Perceptual rainfall-intensity Y-axis and shared visual tokens for the rainfall-first hourly
 * precipitation graph on both Android and Desktop
 * (`plans/261231-rainfall-first-hourly-precip-graph.md`).
 *
 * A raw linear `mm/hr` axis crushes light showers (`0.2 mm/hr`) into 1 px whenever a heavy burst
 * (`12 mm/hr`) appears in the same window. This piecewise curve gives every meteorological tier
 * clear vertical separation while mapping radar (`RainNowDrops.ofRadar` 1–14), 15-min Nowcast,
 * hourly forecast `mm/hr`, and measured gauge amounts onto one unified height scale.
 */
object RainIntensityScale {
    /** Bars occupy up to this fraction of `graphHeight`, reserving headroom for shower/window labels. */
    const val BAR_MAX_HEIGHT_FRACTION = 0.76f

    /** Minimum mm/hr treated as measurable rain for forecast/nowcast bars. */
    const val MIN_VISIBLE_MM_PER_HOUR = 0.05f

    /**
     * Five meteorological intensity tiers — finer than `RainNow.Level`'s 3 bands so ramp-up, peak,
     * and taper (e.g. `trace → mod → lt-mod → trace`) read clearly both visually and in text.
     */
    enum class Tier(
        val shortLabel: String,
        val argb: Long,
    ) {
        TRACE("trace", 0xCC7B92BA),
        LIGHT("light", 0xDD4BB5D8),
        LIGHT_MOD("lt-mod", 0xEE46D668),
        MODERATE("mod", 0xFF14C81E),
        HEAVY("heavy", 0xFFE6C619),
    }

    /** Shared visual colors (ARGB) so Android and desktop stay pixel-consistent. */
    const val COLOR_STATION_RAIL_ARGB: Long = 0xFFFF9F0A
    const val COLOR_STATION_GAP_BAR_ARGB: Long = 0x99FF9F0A
    const val COLOR_GAUGE_MARKER_ARGB: Long = 0xFFFFB340
    const val COLOR_NOWCAST_BAR_ARGB: Long = 0xC44FC3F7
    const val COLOR_FORECAST_BAR_FILL_ARGB: Long = 0x525AC8FA
    const val COLOR_FORECAST_BAR_CAP_ARGB: Long = 0xB85AC8FA
    const val COLOR_FUTURE_CHANCE_CURVE_ARGB: Long = 0xB85AC8FA
    const val COLOR_PAST_CHANCE_CURVE_ARGB: Long = 0x785AC8FA
    const val COLOR_FUTURE_CHANCE_LABEL_ARGB: Long = 0xCCD8EEFA
    const val COLOR_PAST_CHANCE_LABEL_ARGB: Long = 0xAAD8EEFA

    /** Quiet secondary rain-chance stroke widths (dp). */
    const val PAST_CHANCE_STROKE_DP = 1.4f
    const val FUTURE_CHANCE_STROKE_DP = 1.8f

    /** Station ground-truth rail heights (dp) along `graphBottom`. */
    const val STATION_RAIL_LIGHT_DP = 2.5f
    const val STATION_RAIL_HEAVY_DP = 4.5f

    /** Intense red/orange accent for extreme radar echoes (drops ≥ 12). */
    const val COLOR_EXTREME_RADAR_ARGB: Long = 0xFFFF6D1F

    /** Maps continuous radar `RainNowDrops` (`1..14`) to its 5-tier classification. */
    fun tierForDrops(drops: Int): Tier = when {
        drops >= 9 -> Tier.HEAVY
        drops >= 6 -> Tier.MODERATE
        drops >= 4 -> Tier.LIGHT_MOD
        drops >= 2 -> Tier.LIGHT
        else -> Tier.TRACE
    }

    /**
     * Maps discrete station / Tomorrow.io `RainNowDrops` (`TRACE=1, DRIZZLE=3, LIGHT_RAIN=4,
     * RAIN=10, HEAVY=14`) to [Tier]. Plain `"Rain"` / METAR `RA` (`RAIN=10`) is moderate rain —
     * not yellow-radar heavy — so gap-fill bars don't over-report moderate rain as heavy.
     */
    fun tierForDiscreteDrops(drops: Int): Tier = when {
        drops >= RainNowDrops.HEAVY -> Tier.HEAVY
        drops >= RainNowDrops.RAIN -> Tier.MODERATE
        drops >= RainNowDrops.DRIZZLE -> Tier.LIGHT
        else -> Tier.TRACE
    }

    /** Perceptual bar height fraction (`0f..1f`) for discrete station / Tomorrow.io `RainNowDrops`. */
    fun fromDiscreteDrops(drops: Int): Float = when {
        drops <= 0 -> 0f
        drops >= RainNowDrops.HEAVY -> 0.90f
        drops >= RainNowDrops.RAIN -> 0.64f
        drops >= RainNowDrops.LIGHT_RAIN -> 0.36f
        drops >= RainNowDrops.DRIZZLE -> 0.26f
        else -> 0.16f
    }

    /** Maps a radar frame pixel to its [Tier], or null if dry (`alpha < ECHO_MIN_ALPHA`). */
    fun tierOfRadar(frame: RadarFrameRow): Tier? =
        RainNowDrops.ofRadar(frame.red, frame.green, frame.blue, frame.alpha)?.let(::tierForDrops)

    /** Color for a wet radar frame using the 5-tier NOAA-aligned ramp. */
    fun radarArgb(frame: RadarFrameRow): Long {
        val drops = RainNowDrops.ofRadar(frame.red, frame.green, frame.blue, frame.alpha)
            ?: return RadarRain.LABEL_ARGB
        return if (drops >= 12) COLOR_EXTREME_RADAR_ARGB else tierForDrops(drops).argb
    }

    /** Perceptual bar height fraction (`0f..1f`) for a `RainNowDrops` count (`1..14`). */
    fun fromDrops(drops: Int): Float {
        if (drops <= 0) return 0f
        return when (drops.coerceAtMost(RainNowDrops.MAX)) {
            1 -> 0.16f
            2 -> 0.28f
            3 -> 0.36f
            4 -> 0.46f
            5 -> 0.56f
            6 -> 0.66f
            7 -> 0.73f
            8 -> 0.80f
            9 -> 0.86f
            10 -> 0.91f
            11 -> 0.94f
            12 -> 0.97f
            13 -> 0.99f
            else -> 1.00f
        }
    }

    /** Perceptual bar height fraction (`0f..1f`) for a radar frame; `0f` when dry. */
    fun fromRadar(frame: RadarFrameRow): Float =
        RainNowDrops.ofRadar(frame.red, frame.green, frame.blue, frame.alpha)?.let(::fromDrops) ?: 0f

    /**
     * Perceptual bar height fraction (`0f..1f`) for a rainfall rate in `mm/hr` (forecast hourly
     * amount, 15-min Nowcast rate, or hourly gauge measurement).
     *
     * Anchors align with the 5 tiers:
     * - `0.05..0.25 mm/hr` (trace) → `0.14..0.22`
     * - `0.25..1.0 mm/hr` (light) → `0.22..0.38`
     * - `1.0..2.5 mm/hr` (lt-mod) → `0.38..0.58`
     * - `2.5..6.0 mm/hr` (mod) → `0.58..0.80`
     * - `6.0..15.0+ mm/hr` (heavy) → `0.80..1.00`
     */
    fun fromMmPerHour(mmPerHour: Float): Float {
        if (!mmPerHour.isFinite() || mmPerHour < MIN_VISIBLE_MM_PER_HOUR) return 0f
        return when {
            mmPerHour <= 0.25f -> lerp(mmPerHour, 0.05f, 0.25f, 0.14f, 0.22f)
            mmPerHour <= 1.0f -> lerp(mmPerHour, 0.25f, 1.0f, 0.22f, 0.38f)
            mmPerHour <= 2.5f -> lerp(mmPerHour, 1.0f, 2.5f, 0.38f, 0.58f)
            mmPerHour <= 6.0f -> lerp(mmPerHour, 2.5f, 6.0f, 0.58f, 0.80f)
            else -> lerp(mmPerHour.coerceAtMost(15.0f), 6.0f, 15.0f, 0.80f, 1.00f)
        }
    }

    /** Pixel height of a bar with normalized [heightFraction] inside [graphHeight]. */
    fun barHeightPx(heightFraction: Float, graphHeight: Float): Float =
        (heightFraction.coerceIn(0f, 1f) * graphHeight * BAR_MAX_HEIGHT_FRACTION)

    private fun lerp(v: Float, x0: Float, x1: Float, y0: Float, y1: Float): Float {
        val t = ((v - x0) / (x1 - x0)).coerceIn(0f, 1f)
        return y0 + t * (y1 - y0)
    }
}
