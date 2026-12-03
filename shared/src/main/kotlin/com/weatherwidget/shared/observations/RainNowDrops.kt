package com.weatherwidget.shared.observations

import kotlin.math.roundToInt

/**
 * How many teardrops the header's rain-now icon draws, 1–14 (plans/261203-radar-gradient-drop-count.md;
 * user, 2026-12-03: "change the number of dots based on noaa gradient").
 *
 * NOAA's mosaic is a smooth colour ramp (stored site frames run `73,99,161` blue → `90,185,193` cyan →
 * `83,210,167` teal → `34,214,63` green), so the radar's count follows the pixel's hue between
 * [HUE_ANCHORS]. Station reports and Tomorrow.io only come in steps and take fixed counts.
 * [RainNow.Level] stays the coarse family for logs, `radar_frames` and the daily radar labels.
 */
object RainNowDrops {
    const val MIN = 1
    const val MAX = 14

    /** Weak echo with no other input agreeing: one teardrop (plans/261130-rain-now-radar-trace-drop.md). */
    const val TRACE = 1
    /** Station drizzle, a measured hourly amount without rain falling, Tomorrow.io drizzle. */
    const val DRIZZLE = 3
    /** Station `-RA` / "Light Rain" (plans/261203-light-rain-teardrops.md). */
    const val LIGHT_RAIN = 4
    /** Station `RA` / Tomorrow.io rain. */
    const val RAIN = 10
    /** Station `+RA`, thunderstorm rain / Tomorrow.io heavy rain. */
    const val HEAVY = 14

    /** Below this HSV saturation a pixel is greyish: weakest echo whatever its hue (2026-11-30 `154,160,181`). */
    const val MIN_SATURATION = 0.25f

    /** Hue (degrees) → drops, linear between anchors; bluer than the first is [TRACE]. */
    val HUE_ANCHORS: List<Pair<Float, Int>> = listOf(
        215f to 1, // blue
        185f to 2, // cyan
        160f to 4, // teal
        130f to 6, // green
        90f to 8, // yellow-green
        55f to 10, // yellow
        30f to 12, // orange
        10f to 14, // red
    )

    /** At or above this hue (magenta, wrapping to red) the pixel is red-family: [HEAVY]. */
    const val MAGENTA_MIN_HUE = 300f

    /** Hue in degrees [0, 360) and saturation [0, 1] of an RGB pixel (HSV). */
    fun hueSaturation(red: Int, green: Int, blue: Int): Pair<Float, Float> {
        val max = maxOf(red, green, blue)
        val min = minOf(red, green, blue)
        if (max == 0) return 0f to 0f
        val chroma = (max - min).toFloat()
        val saturation = chroma / max
        if (chroma == 0f) return 0f to saturation
        val hue = when (max) {
            red -> 60f * (((green - blue) / chroma) % 6f)
            green -> 60f * ((blue - red) / chroma + 2f)
            else -> 60f * ((red - green) / chroma + 4f)
        }
        return (if (hue < 0f) hue + 360f else hue) to saturation
    }

    /** The radar pixel's drops; null when [alpha] says no echo. */
    fun ofRadar(red: Int, green: Int, blue: Int, alpha: Int): Int? {
        if (alpha < RadarNowSample.ECHO_MIN_ALPHA) return null
        val (hue, saturation) = hueSaturation(red, green, blue)
        if (saturation < MIN_SATURATION) return TRACE
        if (hue >= MAGENTA_MIN_HUE || hue <= HUE_ANCHORS.last().first) return HEAVY
        if (hue >= HUE_ANCHORS.first().first) return HUE_ANCHORS.first().second
        val (upper, lower) = HUE_ANCHORS.zipWithNext().first { (hi, lo) -> hue <= hi.first && hue >= lo.first }
        val t = (upper.first - hue) / (upper.first - lower.first)
        return (upper.second + t * (lower.second - upper.second)).roundToInt().coerceIn(MIN, MAX)
    }

    /** The coarse family of a station or Tomorrow.io count. */
    fun level(drops: Int): RainNow.Level = when {
        drops >= HEAVY -> RainNow.Level.HEAVY
        drops >= RAIN -> RainNow.Level.RAINING
        drops > TRACE -> RainNow.Level.LIGHT
        else -> RainNow.Level.RADAR_TRACE
    }
}
