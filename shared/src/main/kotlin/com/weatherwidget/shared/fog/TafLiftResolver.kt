package com.weatherwidget.shared.fog

import com.weatherwidget.data.remote.AviationWeatherStationFilter
import com.weatherwidget.util.SunPositionUtils
import java.time.Instant
import java.time.ZoneId

/**
 * Resolves a fog/low-stratus clearing time from cached NWS Aviation TAFs
 * (`plans/261217-aviation-taf-fog-lift.md`).
 *
 * Ranks valid TAF airports within [MAX_TAF_DISTANCE_KM] by distance, ignores transient `TEMPO` /
 * `PROB` groups, requires the nearest corroborating airport's current prevailing period to show
 * fog/mist (`FG`/`BR`), low visibility (`<= 3 SM`), or a low ceiling (`<= 1,500 ft`), and returns
 * the first subsequent prevailing `FM` (`timeFromMs`) or `BECMG` (`timeToMs`) period where fog and
 * low ceilings clear before sunset / lookahead.
 */
object TafLiftResolver {

    /** Stale cutoff for a cached [TafSnapshot] (TAFs issue every 6 h). */
    const val MAX_SNAPSHOT_AGE_MS: Long = 6 * 3_600_000L

    /** Max distance (km) from the site for an airport TAF to speak to local stratus burn-off. */
    const val MAX_TAF_DISTANCE_KM: Double = 35.0

    /** Ceiling threshold (ft) counting as active low stratus in a TAF period. */
    const val CORROBORATION_CEILING_MAX_FT: Int = 1_500

    /** Visibility threshold (SM) counting as active fog/mist in a TAF period. */
    const val CORROBORATION_VIS_MAX_MI: Float = 3.0f

    /** Grace for a newly issued TAF whose first period begins shortly after `nowMs` (e.g. 17:50Z for 18Z). */
    const val PERIOD_LEAD_GRACE_MS: Long = 3_600_000L

    private const val FUTURE_SKEW_MS: Long = 5 * 60_000L
    private const val HOUR_MS: Long = 3_600_000L

    private val PRECIP_CODES = listOf("RA", "SN", "DZ", "PL", "GR", "GS", "SG", "IC", "UP")

    data class Result(
        val timeMs: Long,
        val icaoId: String,
    )

    fun resolveLift(
        snapshot: TafSnapshot?,
        lat: Double,
        lon: Double,
        nowMs: Long,
        zone: ZoneId,
        lookaheadHours: Long,
        requireDaylight: Boolean,
    ): Result? {
        val local = TafSnapshot.atSite(snapshot, lat, lon) ?: return null
        val ageMs = nowMs - local.fetchedAtMs
        if (ageMs > MAX_SNAPSHOT_AGE_MS || ageMs < -FUTURE_SKEW_MS) return null
        if (local.reports.isEmpty()) return null

        val localNow = Instant.ofEpochMilli(nowMs).atZone(zone)
        val date = localNow.toLocalDate()
        val windowEndMs: Long
        if (requireDaylight) {
            val validCoords = lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0
            val sunriseMs = if (validCoords) SunPositionUtils.sunriseInstant(date, lat, lon)?.toEpochMilli() else null
            val sunsetMs = if (validCoords) SunPositionUtils.sunsetInstant(date, lat, lon)?.toEpochMilli() else null
            val windowStartMs = if (sunriseMs != null && sunsetMs != null) {
                sunriseMs - ActiveFogLift.STRATUS_PRE_SUNRISE_HOURS * HOUR_MS
            } else {
                date.atTime(5, 0).atZone(zone).toInstant().toEpochMilli()
            }
            windowEndMs = if (sunriseMs != null && sunsetMs != null) {
                sunsetMs
            } else {
                date.atTime(18, 0).atZone(zone).toInstant().toEpochMilli()
            }
            if (nowMs < windowStartMs || nowMs >= windowEndMs) return null
        } else {
            windowEndMs = Long.MAX_VALUE
        }
        val maxEndMs = minOf(nowMs + lookaheadHours * HOUR_MS, windowEndMs)

        val candidates = local.reports
            .asSequence()
            .filter { it.validToMs > nowMs }
            .map { it to AviationWeatherStationFilter.distanceKm(lat, lon, it.latitude, it.longitude) }
            .filter { (_, km) -> km <= MAX_TAF_DISTANCE_KM }
            .sortedWith(compareBy({ it.second }, { it.first.icaoId }))
            .map { it.first }
            .toList()

        for (report in candidates) {
            val prevailing = report.periods
                .filter { isPrevailing(it.changeType) }
                .sortedBy { it.timeFromMs }
            if (prevailing.isEmpty()) continue

            val activeIndex = prevailing.indexOfLast { it.timeFromMs <= nowMs && it.timeToMs > nowMs }
                .takeIf { it >= 0 }
                ?: prevailing.indexOfFirst { it.timeFromMs in nowMs..(nowMs + PERIOD_LEAD_GRACE_MS) }
            if (activeIndex < 0) continue

            val active = prevailing[activeIndex]
            if (!isFogOrLowCeiling(active)) continue

            // Nearest corroborating airport owns the verdict: if it stays socked in, do not hunt farther out.
            for (i in (activeIndex + 1) until prevailing.size) {
                val period = prevailing[i]
                val clearAtMs = if (period.changeType.equals("BECMG", ignoreCase = true)) {
                    period.timeToMs
                } else {
                    period.timeFromMs
                }
                if (clearAtMs > maxEndMs || clearAtMs >= windowEndMs) return null
                if (clearAtMs > nowMs && isCleared(period)) {
                    return Result(timeMs = clearAtMs, icaoId = report.icaoId)
                }
            }
            return null
        }
        return null
    }

    internal fun isPrevailing(changeType: String?): Boolean =
        changeType.isNullOrBlank() ||
            changeType.equals("FM", ignoreCase = true) ||
            changeType.equals("BECMG", ignoreCase = true)

    internal fun isPrecipitating(wxString: String?): Boolean {
        if (wxString.isNullOrBlank()) return false
        return wxString.trim().split(Regex("\\s+"))
            .filterNot { it.startsWith("VC", ignoreCase = true) }
            .any { token -> PRECIP_CODES.any { code -> token.contains(code, ignoreCase = true) } }
    }

    internal fun hasFogOrMist(wxString: String?): Boolean {
        if (wxString.isNullOrBlank()) return false
        return wxString.trim().split(Regex("\\s+"))
            .filterNot { it.startsWith("VC", ignoreCase = true) }
            .any { token -> token.contains("FG", ignoreCase = true) || token.contains("BR", ignoreCase = true) }
    }

    internal fun isFogOrLowCeiling(period: TafPeriod): Boolean {
        if (isPrecipitating(period.wxString)) return false
        if (hasFogOrMist(period.wxString)) return true
        if (period.visibilityMi != null && period.visibilityMi <= CORROBORATION_VIS_MAX_MI) return true
        if (period.ceilingFeet != null && period.ceilingFeet <= CORROBORATION_CEILING_MAX_FT) return true
        return false
    }

    private fun isCleared(period: TafPeriod): Boolean {
        if (isPrecipitating(period.wxString)) return false
        if (hasFogOrMist(period.wxString)) return false
        if (period.visibilityMi != null && period.visibilityMi <= CORROBORATION_VIS_MAX_MI) return false
        if (period.ceilingFeet != null && period.ceilingFeet <= CORROBORATION_CEILING_MAX_FT) return false
        return true
    }
}
