package com.weatherwidget.shared.fog

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.observations.MetarDecoder
import com.weatherwidget.shared.observations.NwsBlend
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

/**
 * A day's observed morning fog from **one actuals provider's** readings (the caller passes the rows
 * whose `api` is the source's resolved provider; plans/261111-daily-bar-morning-fog.md).
 *
 * Per hour of the 00:00–12:00 window, the nearest station that reported in that hour stands for it, as
 * observed rain does. A report with raw METAR text is foggy when (user, 2026-11-11, "I like adding both
 * rules"):
 *  1. the station flags fog or mist (`FG`, `BR`, `MIFG`/`BCFG`/`PRFG`) at any visibility, or reports
 *     visibility of fog (≤ [FogLevel.FOG_VISIBILITY_MI]) without precipitation; or
 *  2. its air is saturated (temperature = dewpoint at the precision reported) with wind ≤ 5 kt **and**
 *     a sign of condensation: visibility under 10 SM or cloud at or below 500 ft. Without that sign KNUQ
 *     `00000KT 10SM CLR 13/13` (2026-11-11 00:15) counted on a clear night. Such a report is only a
 *     [FogLevel.HINT].
 * Any other report (a model analysis, an NWS text-only row) is read from its condition word.
 *
 * The top is midway between the last report at the morning's height level ([MorningFog.heightLevel]:
 * fog proper when there was any) and the next report below it ([MorningFog.burnOffTemp]), or the latest
 * report's while the fog has not cleared. A saturation hint never prolongs a morning that had real fog,
 * and trailing mist never raises a morning that had fog.
 *
 * Pre-dawn ([MorningFog.predawn]) when every foggy report is before sunrise at the nearest station
 * that reported fog.
 *
 * A foggy report (above [FogLevel.HINT]) counts only while it is **active** — its station's latest
 * report, under [ACTIVE_MS] old — or once **confirmed** by a foggy report just before or after it from
 * the same station. Otherwise it is a [spikes] report and reads as no fog: KNUQ 2026-11-16 10:55
 * `M1/4SM HZ VV000 15/12` between 8 SM and 10 SM CLR drew dense fog to 58.1° (user: "Only while the
 * station report is active?"). plans/261116-isolated-fog-report-counts-only-while-active.md
 *
 * **Low-overcast + nearby-station corroboration (`plans/261217-low-overcast-fog-corroboration-and-lift.md`):**
 * When the nearest station itself reports no fog/mist (`null` or [FogLevel.HINT]) and is not
 * precipitating, two combined low-ceiling signals qualify as **at most [FogLevel.LIGHT]**:
 *  - **Path A (local low ceiling + nearby `FG`/`BR`):** nearest station reports a `BKN`/`OVC`/`VV`
 *    ceiling ≤ [CORROBORATION_CEILING_MAX_M] (1,000 ft) and another non-spike station within
 *    [NEARBY_CORROBORATION_MAX_KM] (10 km) reports real fog/mist (`> HINT`) within
 *    ±[CORROBORATION_WINDOW_MS] (45 min). Visibility is clamped to ≥ [CORROBORATED_MIN_VIS_MI] (1.5 SM).
 *  - **Path B (single-station very-low lifted-fog ceiling):** nearest station reports a confirmed or
 *    active `BKN`/`OVC`/`VV` ceiling ≤ [VERY_LOW_CEILING_MAX_M] (500 ft) with visibility
 *    < [SATURATION_VISIBILITY_MI] (10 SM).
 */
object ObservedMorningFog {

    /** Calm-enough wind for the saturation rule. */
    const val MAX_SATURATION_WIND_KT = 5

    /** Visibility below which saturation counts: the sensor saw something. */
    const val SATURATION_VISIBILITY_MI = 10f

    /** A cloud base at or below this (500 ft) counts as condensation at the ground. */
    const val SATURATION_CLOUD_BASE_M = 152.4

    /** Max local `BKN`/`OVC`/`VV` ceiling (1,000 ft) allowing nearby-station `FG`/`BR` corroboration. */
    const val CORROBORATION_CEILING_MAX_M = 305.0

    /** Max local `BKN`/`OVC`/`VV` ceiling (500 ft) for single-station lifted-fog light-mist fallback. */
    const val VERY_LOW_CEILING_MAX_M = SATURATION_CLOUD_BASE_M

    /** Max distance (km) for a nearby station to corroborate fog under a local low ceiling. */
    const val NEARBY_CORROBORATION_MAX_KM = 10.0f

    /** How long an unconfirmed foggy report stays active as its station's latest (user: 45 minutes). */
    const val ACTIVE_MS = 45 * 60_000L

    /** Max time gap between a local low-ceiling report and a corroborating nearby `FG`/`BR` report. */
    const val CORROBORATION_WINDOW_MS = ACTIVE_MS

    /** Minimum visibility (SM) assigned to corroborated/local-unflagged light fog (strictly in mist tier). */
    const val CORROBORATED_MIN_VIS_MI = 1.5f

    private const val VERY_LOW_CEILING_MIN_VIS_MI = 3f
    private const val VERY_LOW_CEILING_MAX_VIS_MI = 6f

    /** Automated ASOS visibility floor (`M1/4SM`, decoded as ⅛ SM ≈ 200 m). */
    private const val AUTO_FLOOR_VISIBILITY_MI = 0.125f

    /** Vertical visibility thresholds (m) for refining an `M1/4SM` report: `VV000` (0 ft) and `VV001` (100 ft). */
    private const val VV000_MAX_METERS = 15.0
    private const val VV001_MAX_METERS = 35.0

    /** Effective visibility when an automated station hits `M1/4SM` with `VV001` (100 m) or `VV000` (30 m). */
    const val VV001_VISIBILITY_MI = FogOpacity.FOG_100M_MI
    const val VV000_VISIBILITY_MI = FogOpacity.PEASOUP_30M_MI

    /**
     * [date]'s fog from [readings]: null when no reading in the window can speak to fog (none at all,
     * or only personal stations with neither a condition nor a raw report), [MorningFog.NONE] when the
     * stations that could saw none. [nowMs] decides whether an unconfirmed report is still active.
     */
    fun forDate(readings: List<ObservationReading>, date: LocalDate, zone: ZoneId, nowMs: Long): MorningFog? {
        val startMs = MorningFogWindow.startMs(date, zone)
        val endMs = MorningFogWindow.endMs(date, zone)
        val dayEndMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val sequence = nearestPerHour(readings.filter { canSpeakToFog(it) && it.timestamp in startMs until dayEndMs })
        val inWindow = sequence.filter { it.timestamp < endMs }
        if (inWindow.isEmpty()) return null

        val directSpikes = spikes(readings, nowMs).mapTo(HashSet()) { it.stationId to it.timestamp }
        val lowCeilingSpikes = lowCeilingSpikes(readings, nowMs).mapTo(HashSet()) { it.stationId to it.timestamp }
        val raw = sequence.map {
            it to effectiveLocalFog(it, readings, directSpikes, lowCeilingSpikes)
        }
        // On a morning with real (flagged) fog, saturation hints do not prolong it: KNUQ 2026-11-09 read
        // `8SM FEW004 15/15` at 10:15, 20 minutes after its last mist, and the hint carried the fog to
        // 10:35 at 62.6° (user: "Fog only lasted till around 10 am").
        val hasRealFog = raw.any { (reading, fog) -> fog != null && fog.first > FogLevel.HINT && reading.timestamp < endMs }
        val judged = if (hasRealFog) raw.map { (r, fog) -> r to fog?.takeIf { it.first > FogLevel.HINT } } else raw
        val foggy = judged.filter { (reading, fog) -> fog != null && reading.timestamp < endMs }
        if (foggy.isEmpty()) return MorningFog.NONE
        val level = foggy.maxOf { it.second!!.first }
        // The top comes from the fog proper; trailing mist does not raise it (MorningFog.heightLevel).
        val heightLevel = MorningFog.heightLevel(level)
        fun setsHeight(fog: Pair<Int, Float?>?) = fog != null && fog.first >= heightLevel
        val lastFoggyIndex = judged.indexOfLast { (reading, fog) -> setsHeight(fog) && reading.timestamp < endMs }
        val lastFoggy = judged[lastFoggyIndex].first
        val firstClear = judged.drop(lastFoggyIndex + 1).firstOrNull { !setsHeight(it.second) }?.first

        val strongest = foggy.filter { it.second!!.first > FogLevel.HINT }.ifEmpty { foggy }
        val site = foggy.minBy { it.first.distanceKm }.first
        val sunriseMs = MorningFogWindow.sunriseMs(date, site.locationLat, site.locationLon)
        return MorningFog(
            level = level,
            topTempF = MorningFog.burnOffTemp(lastFoggy.temperature, firstClear?.temperature ?: judged.last().first.temperature),
            visibilityMi = strongest.mapNotNull { it.second!!.second }.minOrNull(),
            predawn = sunriseMs != null && foggy.all { it.first.timestamp < sunriseMs },
            clearedAtMs = firstClear?.timestamp,
        )
    }

    /**
     * The foggy reports (above [FogLevel.HINT]) in [readings] that are neither confirmed by the same
     * station's previous or next report (by distinct time) being foggy too, nor active: their station's
     * latest report and under [ACTIVE_MS] old at [nowMs]. Neighbors come from every reading passed in,
     * so a clear report after noon retracts a late-morning spike.
     */
    fun spikes(readings: List<ObservationReading>, nowMs: Long): List<ObservationReading> =
        readings.filter { canSpeakToFog(it) }
            .groupBy { it.stationId }
            .values
            .flatMap { station ->
                // One report per time: a duplicate row must not confirm itself.
                val reports = station.groupBy { it.timestamp }.toSortedMap().values.map { it.first() }
                val foggy = reports.map { r -> reportFog(r)?.let { it.first > FogLevel.HINT } == true }
                reports.indices.filter { i ->
                    foggy[i] &&
                        !(i > 0 && foggy[i - 1]) &&
                        !(i < reports.lastIndex && foggy[i + 1]) &&
                        !(i == reports.lastIndex && nowMs - reports[i].timestamp < ACTIVE_MS)
                }.map { reports[it] }
            }

    /** False for rows that say nothing about fog: QC failures, the blend, conditionless personal stations. */
    internal fun canSpeakToFog(reading: ObservationReading): Boolean =
        !reading.qcFailed &&
            reading.stationId != NwsBlend.STATION_ID &&
            (!reading.rawMetar.isNullOrBlank() || reading.condition.isNotBlank())

    /** Per hour, the readings of the nearest station that reported in it, in time order. */
    internal fun nearestPerHour(readings: List<ObservationReading>): List<ObservationReading> =
        readings.groupBy { it.timestamp / HOUR_MS }
            .toSortedMap()
            .values
            .flatMap { hour ->
                val nearest = hour.minBy { it.distanceKm }.stationId
                hour.filter { it.stationId == nearest }.sortedBy { it.timestamp }
            }

    /** The report's (level, visibility) when foggy, else null. */
    internal fun reportFog(reading: ObservationReading): Pair<Int, Float?>? {
        val report = reading.rawMetar?.takeIf { it.isNotBlank() }?.let(MetarDecoder::decode)
            ?: return FogLevel.fromCondition(reading.condition)
                .takeIf { it > FogLevel.NONE }
                ?.let { it to FogLevel.standInVisibility(it) }
        return metarFog(report)
    }

    /** Both station rules on a decoded report. */
    fun metarFog(report: MetarDecoder.MetarReport): Pair<Int, Float?>? {
        val visibility = effectiveVisibility(report)
        val flagged = report.presentWeather.filterNot { it.startsWith("VC") }
        val fogFlag = flagged.firstOrNull { "FG" in it }
        val mistFlag = flagged.any { "BR" in it }
        if (fogFlag != null) {
            // Shallow, patchy or partial fog (MIFG, BCFG, PRFG) is light whatever the prevailing visibility.
            val partial = fogFlag.contains("MI") || fogFlag.contains("BC") || fogFlag.contains("PR")
            val level = when {
                partial -> FogLevel.LIGHT
                visibility != null -> maxOf(FogLevel.FOG, FogLevel.fromVisibility(visibility))
                else -> FogLevel.FOG
            }
            return level to (visibility ?: FogLevel.standInVisibility(level))
        }
        if (mistFlag) {
            val level = visibility?.let(FogLevel::fromVisibility) ?: FogLevel.LIGHT
            return level to (visibility ?: FogLevel.standInVisibility(level))
        }
        // Fog by visibility alone: KPAO 2026-11-11 06:47 `1/16SM VV001 12/12` wrote no FG. Not when
        // precipitation is what cuts the visibility.
        val precipitating = flagged.any { w -> PRECIP_CODES.any { it in w } }
        if (visibility != null && visibility <= FogLevel.FOG_VISIBILITY_MI && !precipitating) {
            return FogLevel.fromVisibility(visibility) to visibility
        }
        return if (saturatedWithCondensation(report)) FogLevel.HINT to visibility else null
    }

    /**
     * Automated stations (ASOS/AWOS, e.g. KNUQ `AUTO`) bottom out at `M1/4SM` (0.125 mi ≈ 200 m) and
     * cannot report `1/16SM` or `0SM`. When a report sits on that `M`-prefixed floor and the ceilometer
     * reports an obscured sky (`VV001` = 100 ft, `VV000` = 0 ft), refine the visibility into the 100 m
     * or 30 m pea-soup tier; `OVC002` / `OVC001` / `VV002+` stay at 200 m.
     * plans/261215-tiered-dense-fog-indicators.md
     */
    internal fun effectiveVisibility(report: MetarDecoder.MetarReport): Float? {
        val raw = report.visibilityStatuteMiles ?: return null
        if (!report.visibilityBelowFloor || raw > AUTO_FLOOR_VISIBILITY_MI) return raw
        val vvMeters = report.skyLayers.firstOrNull { it.amount == "VV" }?.baseMeters ?: return raw
        return when {
            vvMeters < VV000_MAX_METERS -> VV000_VISIBILITY_MI
            vvMeters <= VV001_MAX_METERS -> VV001_VISIBILITY_MI
            else -> raw
        }
    }

    private val PRECIP_CODES = listOf("RA", "SN", "DZ", "PL", "GR", "GS", "SG", "IC", "UP")

    private val CEILING_AMOUNTS = setOf("BKN", "OVC", "VV")

    internal fun isPrecipitating(report: MetarDecoder.MetarReport): Boolean =
        report.presentWeather
            .filterNot { it.startsWith("VC") }
            .any { w -> PRECIP_CODES.any { it in w } }

    /**
     * Lowest `BKN`/`OVC`/`VV` ceiling base in meters on a non-precipitating METAR, or `null` when
     * precipitating or no ceiling layer is present.
     */
    internal fun lowCeilingMeters(report: MetarDecoder.MetarReport): Double? {
        if (isPrecipitating(report)) return null
        return report.skyLayers
            .asSequence()
            .filter { it.amount in CEILING_AMOUNTS }
            .mapNotNull { it.baseMeters }
            .minOrNull()
    }

    /** Path B: single-station very-low lifted-fog ceiling (≤ 500 ft, vis < 10 SM, non-precipitating). */
    internal fun veryLowCeilingFog(report: MetarDecoder.MetarReport): Pair<Int, Float?>? {
        val ceilingM = lowCeilingMeters(report) ?: return null
        if (ceilingM > VERY_LOW_CEILING_MAX_M) return null
        val vis = report.visibilityStatuteMiles ?: return null
        if (vis >= SATURATION_VISIBILITY_MI) return null
        return FogLevel.LIGHT to vis.coerceIn(VERY_LOW_CEILING_MIN_VIS_MI, VERY_LOW_CEILING_MAX_VIS_MI)
    }

    /**
     * Isolated Path B very-low-ceiling reports that are neither confirmed by a neighboring fog or
     * very-low-ceiling report from the same station nor active (latest and under [ACTIVE_MS] old).
     */
    internal fun lowCeilingSpikes(readings: List<ObservationReading>, nowMs: Long): List<ObservationReading> =
        readings.filter { canSpeakToFog(it) }
            .groupBy { it.stationId }
            .values
            .flatMap { station ->
                val reports = station.groupBy { it.timestamp }.toSortedMap().values.map { it.first() }
                val decoded = reports.map { r -> r.rawMetar?.takeIf { it.isNotBlank() }?.let(MetarDecoder::decode) }
                val veryLow = decoded.map { it?.let(::veryLowCeilingFog) != null }
                val fogOrVeryLow = reports.indices.map { i ->
                    veryLow[i] || (reportFog(reports[i])?.let { it.first > FogLevel.HINT } == true)
                }
                reports.indices.filter { i ->
                    veryLow[i] &&
                        !(i > 0 && fogOrVeryLow[i - 1]) &&
                        !(i < reports.lastIndex && fogOrVeryLow[i + 1]) &&
                        !(i == reports.lastIndex && nowMs - reports[i].timestamp < ACTIVE_MS)
                }.map { reports[it] }
            }

    /**
     * Path A: when [local] has a non-precipitating low ceiling (≤ 1,000 ft) without reporting fog
     * itself, check whether a nearby non-spike station (≤ [NEARBY_CORROBORATION_MAX_KM]) reported
     * real non-precipitating `FG`/`BR` within ±[CORROBORATION_WINDOW_MS]. Strictly capped at
     * [FogLevel.LIGHT] with visibility ≥ [CORROBORATED_MIN_VIS_MI].
     */
    internal fun corroboratedLowCeilingFog(
        local: ObservationReading,
        allReadings: List<ObservationReading>,
        directSpikes: Set<Pair<String, Long>>,
    ): Pair<Int, Float?>? {
        val localReport = local.rawMetar?.takeIf { it.isNotBlank() }?.let(MetarDecoder::decode) ?: return null
        val ceilingM = lowCeilingMeters(localReport) ?: return null
        if (ceilingM > CORROBORATION_CEILING_MAX_M) return null

        var minNearbyVis: Float? = null
        var corroborated = false
        for (other in allReadings) {
            if (!canSpeakToFog(other)) continue
            if (other.stationId == local.stationId) continue
            if (other.distanceKm > NEARBY_CORROBORATION_MAX_KM) continue
            if (abs(other.timestamp - local.timestamp) > CORROBORATION_WINDOW_MS) continue
            if ((other.stationId to other.timestamp) in directSpikes) continue
            val otherReport = other.rawMetar?.takeIf { it.isNotBlank() }?.let(MetarDecoder::decode)
            if (otherReport != null && isPrecipitating(otherReport)) continue
            val otherFog = if (otherReport != null) metarFog(otherReport) else reportFog(other)
            if (otherFog == null || otherFog.first <= FogLevel.HINT) continue
            corroborated = true
            otherFog.second?.let { v ->
                minNearbyVis = minNearbyVis?.let { minOf(it, v) } ?: v
            }
        }
        if (!corroborated) return null
        val fallbackVis = FogLevel.standInVisibility(FogLevel.LIGHT) ?: 3f
        return FogLevel.LIGHT to maxOf(minNearbyVis ?: fallbackVis, CORROBORATED_MIN_VIS_MI)
    }

    /**
     * Resolves a local station reading's effective fog, keeping direct station fog unchanged and
     * applying Path A (low ceiling + nearby corroboration) and Path B (very-low ceiling + < 10 SM)
     * strictly capped at [FogLevel.LIGHT] whenever the local station itself does not report fog.
     */
    internal fun effectiveLocalFog(
        local: ObservationReading,
        allReadings: List<ObservationReading>,
        directSpikes: Set<Pair<String, Long>>,
        lowCeilingSpikes: Set<Pair<String, Long>>,
    ): Pair<Int, Float?>? {
        val direct = if ((local.stationId to local.timestamp) in directSpikes) null else reportFog(local)
        if (direct != null && direct.first > FogLevel.HINT) return direct

        corroboratedLowCeilingFog(local, allReadings, directSpikes)?.let { return it }

        if ((local.stationId to local.timestamp) !in lowCeilingSpikes) {
            local.rawMetar?.takeIf { it.isNotBlank() }?.let(MetarDecoder::decode)?.let(::veryLowCeilingFog)?.let { return it }
        }
        return direct
    }

    internal fun saturatedWithCondensation(report: MetarDecoder.MetarReport): Boolean {
        val temp = report.bestTemperatureCelsius ?: return false
        val dew = report.bestDewpointCelsius ?: return false
        if (abs(temp - dew) > 0.05f) return false
        val wind = report.windSpeedKt ?: return false
        if (wind > MAX_SATURATION_WIND_KT) return false
        val lowVisibility = report.visibilityStatuteMiles?.let { it < SATURATION_VISIBILITY_MI } ?: false
        val groundCloud = report.skyLayers.any { layer -> layer.baseMeters?.let { it <= SATURATION_CLOUD_BASE_M } ?: false }
        return lowVisibility || groundCloud
    }

    private const val HOUR_MS = 3_600_000L
}
