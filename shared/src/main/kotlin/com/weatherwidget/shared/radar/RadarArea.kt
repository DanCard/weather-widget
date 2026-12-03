package com.weatherwidget.shared.radar

import com.weatherwidget.shared.observations.RadarNowSample
import kotlin.math.cos
import kotlin.math.hypot

/**
 * The radar around a site, from one small `GetMap` image (`plans/261130-rain-now-misses-real-rain.md`).
 *
 * One ~1 km pixel at the site missed showers that clipped it: 2026-11-30 08:52–09:02 the site's
 * pixel was green while the pixel 40 m away stayed dry. So the site's reading is the strongest echo
 * within [SITE_RADIUS_KM], and the same image says whether any echo is within [AREA_HALF_KM]
 * (which keeps [RadarWatch] reading every 5 minutes). One rule for the rain-now dots and for
 * `radar_frames` (the daily "rain radar" labels).
 */
object RadarArea {
    /** Half the side of the square read around the site. */
    const val AREA_HALF_KM = 10.0

    /** Pixels per side: ≈1 km each, about the mosaic's own cell. */
    const val GRID = 21

    /** An echo this close to the site counts as at the site. */
    const val SITE_RADIUS_KM = 2.0

    private const val KM_PER_DEG_LAT = 111.32

    private fun halfLatDeg() = AREA_HALF_KM / KM_PER_DEG_LAT
    private fun halfLonDeg(latitude: Double) = halfLatDeg() / cos(Math.toRadians(latitude))

    /** WMS 1.3.0 EPSG:4326 bbox, lat,lon order: `south,west,north,east`. */
    fun bbox(latitude: Double, longitude: Double): String {
        val dLat = halfLatDeg()
        val dLon = halfLonDeg(latitude)
        return "${latitude - dLat},${longitude - dLon},${latitude + dLat},${longitude + dLon}"
    }

    /**
     * The site's reading: [pixel] is the strongest echo within [SITE_RADIUS_KM] (nearest first among
     * equals), or the centre pixel when none; [areaEcho] when any pixel of the image has an echo,
     * with [nearestEchoKm] the closest one's distance.
     */
    data class Reading(
        val red: Int,
        val green: Int,
        val blue: Int,
        val alpha: Int,
        val siteEchoKm: Double?,
        val areaEcho: Boolean,
        val nearestEchoKm: Double?,
    )

    fun read(image: SmallPng.Image, latitude: Double): Reading {
        require(image.width > 0 && image.height > 0)
        val kmPerPxY = 2 * AREA_HALF_KM / image.height
        val kmPerPxX = 2 * AREA_HALF_KM / image.width
        val cx = (image.width - 1) / 2.0
        val cy = (image.height - 1) / 2.0
        var best: Int? = null
        var bestRank = 0
        var bestKm = Double.MAX_VALUE
        var nearestEcho: Double? = null
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val p = image.pixel(x, y)
            val rank = rank(p)
            if (rank == 0) continue
            val km = hypot((x - cx) * kmPerPxX, (y - cy) * kmPerPxY)
            if (nearestEcho == null || km < nearestEcho) nearestEcho = km
            if (km <= SITE_RADIUS_KM && (rank > bestRank || (rank == bestRank && km < bestKm))) {
                best = p
                bestRank = rank
                bestKm = km
            }
        }
        val p = best ?: image.pixel(image.width / 2, image.height / 2)
        return Reading(
            (p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF, (p ushr 24) and 0xFF,
            siteEchoKm = bestKm.takeIf { best != null },
            areaEcho = nearestEcho != null,
            nearestEchoKm = nearestEcho,
        )
    }

    /**
     * 0 = no echo, then the pixel's teardrop count 1–14 ([RainNowDrops.ofRadar]): the gradient orders
     * every shade, so yellow beats green although both are raining
     * (plans/261203-radar-gradient-drop-count.md).
     */
    private fun rank(argb: Int): Int =
        com.weatherwidget.shared.observations.RainNowDrops.ofRadar(
            (argb shr 16) and 0xFF, (argb shr 8) and 0xFF, argb and 0xFF, (argb ushr 24) and 0xFF,
        ) ?: 0
}
