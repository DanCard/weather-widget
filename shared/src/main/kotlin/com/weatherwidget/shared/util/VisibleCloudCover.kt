package com.weatherwidget.shared.util

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import kotlin.math.roundToInt

/**
 * What "how cloudy is it" means everywhere the app reports cloud.
 *
 * Computes an opacity-weighted maximum across reported vertical layers: low (`1.0×`), mid
 * (`1.0×`), and high (`0.40×`). Low and mid decks are optically opaque — an `OVC110` mid-level
 * overcast or a 100% low marine layer reads `100%` — while thin high cirrus (`H=100%`, `L=0`,
 * `M=0`) dampens to `40%` instead of painting a dark overcast. When bands are absent, falls back
 * to the total column (`plans/261228-opacity-weighted-max-cloud-cover.md`).
 *
 * Existing in ONE place is the point. Call sites go through this resolver so the forecast curve,
 * actual curve, daily bars, and text displays answer the same question.
 */
object VisibleCloudCover {

    const val LOW_OPACITY = 1.0f
    const val MID_OPACITY = 1.0f
    const val HIGH_OPACITY = 0.40f

    /**
     * Resolves cloud cover (0–100) using the opacity-weighted maximum of available bands
     * (`max(low, mid, high * 0.40)`). When no bands are reported, falls back to [total].
     *
     * Null in means not reported and null out. A missing value must never become a zero: that would
     * be an observation of a clear sky nobody made. A report of `0`, by contrast, IS a report.
     */
    fun of(total: Int?, low: Int? = null, mid: Int? = null, high: Int? = null): Int? {
        val bands = listOfNotNull(
            low?.let { it.coerceIn(0, 100) * LOW_OPACITY },
            mid?.let { it.coerceIn(0, 100) * MID_OPACITY },
            high?.let { it.coerceIn(0, 100) * HIGH_OPACITY },
        )
        val resolved = if (bands.isNotEmpty()) {
            bands.max().roundToInt()
        } else {
            total
        }
        return resolved?.coerceIn(0, 100)
    }

    /** The value the cloud graph draws for a forecast hour. */
    fun HourlyForecast.visibleCloudCover(): Int? =
        of(total = cloudCover, low = cloudCoverLow, mid = cloudCoverMid, high = cloudCoverHigh)

    /** The value the cloud graph draws for an observation. */
    fun ObservationReading.visibleCloudCover(): Int? =
        of(total = cloudCover, low = cloudCoverLow, mid = cloudCoverMid, high = cloudCoverHigh)
}
