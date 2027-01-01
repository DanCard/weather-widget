package com.weatherwidget.shared.radar

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.actuals.ObservedPrecip
import com.weatherwidget.shared.actuals.TomorrowIoActuals
import com.weatherwidget.shared.graph.RainIntensityScale
import com.weatherwidget.shared.nowcast.NowcastBand
import com.weatherwidget.shared.nowcast.NowcastSlot
import com.weatherwidget.shared.nowcast.NowcastSummary
import com.weatherwidget.shared.observations.MetarDecoder
import com.weatherwidget.shared.observations.NwsBlend
import com.weatherwidget.shared.observations.RainNow
import com.weatherwidget.shared.observations.RainNowDrops
import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.shared.util.PrecipTrace
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.abs

/**
 * Unified rainfall-first timeline for the hourly precipitation graph on both Android and desktop
 * (`plans/261231-rainfall-first-hourly-precip-graph.md`).
 *
 * Fuses three past (`< nowMs`) observation signals:
 *  1. **NOAA `radar_frames`** (10-min site pixels): primary intensity ramp (`trace → light → lt-mod → mod → heavy`).
 *  2. **Official NWS/METAR stations** (`KNUQ`, `KPAO`, `KSJC` within [RadarRain.CORROBORATION_RADIUS_KM]):
 *     active falling-rain ground-truth rails (`-RA`, `RA`, `+RA`, `+TSRA`), first post-shower dry report,
 *     and hourly gauge accumulations (`Pxxxx` / `precipitationLastHour`).
 *  3. **Tomorrow.io 5-min history** (and station reports): gap-fill bars ONLY where no radar frame
 *     (wet or dry) was sampled within ±[RADAR_COVERAGE_RADIUS_MS], so a live dry radar frame is never overridden.
 *
 * Also maps future (`>= nowMs`) 15-min Nowcast slots and hourly forecast `precipAmountMm` onto the
 * exact same [RainIntensityScale] so past and future rainfall flow continuously across `NOW`.
 */
object ObservedRainTimeline {
    /** Gap above which two wet stretches split into separate showers. */
    const val SHOWER_SPLIT_GAP_MS = 30 * 60_000L

    /** If any radar frame (wet or dry) exists within ±15 min, radar owns that slot (no gap-fill). */
    const val RADAR_COVERAGE_RADIUS_MS = 15 * 60_000L

    /** Max distance (km) for highlighting a stronger nearby station (e.g. KPAO +TSRA beside KNUQ -RA). */
    const val STRONGER_NEARBY_MAX_KM = 10f

    private const val STATION_STEP_MAX_GAP_MS = 45 * 60_000L
    private const val STATION_DRY_LOOKAHEAD_MS = 90 * 60_000L
    private const val STATION_GAUGE_LOOKAHEAD_MS = 75 * 60_000L
    private const val FIVE_MIN_MS = 5 * 60_000L
    private const val STATION_FALLBACK_SLOT_MS = 20 * 60_000L
    private const val HOUR_MS = 60 * 60_000L

    enum class BarSource { RADAR, STATION_GAP, TOMORROW_GAP, NOWCAST, FORECAST }

    /** One vertical rainfall intensity bar in time coordinates (`[startMs, endMs]`, normalized height `0..1`). */
    data class IntensityBar(
        val startMs: Long,
        val endMs: Long,
        val heightFraction: Float,
        val argb: Long,
        val source: BarSource,
        val tier: RainIntensityScale.Tier,
        val frame: RadarFrameRow? = null,
        val mmPerHour: Float? = null,
        val precipProbability: Int? = null,
    )

    /** Ground-truth active-rain rail along `graphBottom` from the nearest official station. */
    data class StationRail(
        val startMs: Long,
        val endMs: Long,
        val stationId: String,
        val drops: Int,
        val wxLabel: String,
    ) {
        val isHeavyOrModerate: Boolean get() = drops >= RainNowDrops.RAIN
    }

    /** Measured gauge tip marker at an elapsed hour. */
    data class GaugeMarker(
        val timestampMs: Long,
        val amountMm: Float,
        val stationId: String?,
    )

    /** Station ground-truth summary attached to one contiguous shower stretch. */
    data class StationShowerSummary(
        val stationId: String,
        val wxCode: String?,
        val firstRainMs: Long?,
        val lastRainMs: Long?,
        val dryAtMs: Long?,
        val gaugeMm: Float?,
        val gaugeHourEndMs: Long?,
        val strongerNearby: NearbyHighlight? = null,
    )

    data class NearbyHighlight(
        val stationId: String,
        val wxCode: String,
        val firstRainMs: Long,
        val lastRainMs: Long,
    )

    /** Two-line rich detail card for desktop hover, Android fullscreen tap, and Android widget toast. */
    data class ShowerDetail(
        val radarLine: String,
        val stationLine: String?,
        val isForecast: Boolean = false,
    ) {
        val combinedText: String get() = if (stationLine != null) "$radarLine\n$stationLine" else radarLine
    }

    /** One contiguous past shower span (for inline callouts and hover/tap detail cards). */
    data class ShowerSpan(
        val startMs: Long,
        val endMs: Long,
        val peakTimeMs: Long,
        val peakTier: RainIntensityScale.Tier,
        val maxHeightFraction: Float,
        val radarFrames: List<RadarFrameRow>,
        val stationSummary: StationShowerSummary?,
        val detail: ShowerDetail,
    )

    /** Complete past observed-rain model for the visible window (`< nowMs`). */
    data class PastTimeline(
        val bars: List<IntensityBar>,
        val stationRails: List<StationRail>,
        val gaugeMarkers: List<GaugeMarker>,
        val showers: List<ShowerSpan>,
    )

    /** Future (`>= nowMs`) rainfall bars on the same [RainIntensityScale] axis. */
    data class FutureBars(
        val nowcastBars: List<IntensityBar>,
        val forecastBars: List<IntensityBar>,
    )

    private val STATION_APIS = setOf(WeatherSource.NWS.id, WeatherSource.METAR.id)

    fun buildPast(
        radarFrames: List<RadarFrameRow>,
        observations: List<ObservationReading>,
        windowStartMs: Long,
        windowEndMs: Long,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): PastTimeline {
        val pastEndMs = minOf(windowEndMs, nowMs)
        if (pastEndMs <= windowStartMs) {
            return PastTimeline(emptyList(), emptyList(), emptyList(), emptyList())
        }

        // All radar frames (wet AND dry) in/near the window so gap detection knows where radar actually sampled.
        val allRadar = radarFrames
            .filter { it.frameTimeMs in (windowStartMs - RadarRain.STEP_MS)..(pastEndMs + RadarRain.STEP_MS) }
            .distinctBy { it.frameTimeMs }
            .sortedBy { it.frameTimeMs }
        val wetRadar = allRadar.filter { it.isWet && it.frameTimeMs in windowStartMs..pastEndMs }

        val officialObs = observations
            .filter {
                it.api in STATION_APIS &&
                    it.stationType == StationType.OFFICIAL &&
                    !it.qcFailed &&
                    it.stationId != NwsBlend.STATION_ID &&
                    it.stationId != TomorrowIoActuals.FIVE_MINUTE_HISTORY_STATION_ID &&
                    it.distanceKm <= RadarRain.CORROBORATION_RADIUS_KM &&
                    it.timestamp in (windowStartMs - HOUR_MS)..(pastEndMs + STATION_DRY_LOOKAHEAD_MS)
            }
            .sortedBy { it.timestamp }

        val nearestStationId = nearestSpeakingStationId(officialObs, windowStartMs, pastEndMs)
        val nearestObs = if (nearestStationId != null) officialObs.filter { it.stationId == nearestStationId } else emptyList()

        // 1. Primary radar intensity bars.
        val radarBars = wetRadar.mapNotNull { frame ->
            val tier = RainIntensityScale.tierOfRadar(frame) ?: return@mapNotNull null
            val height = RainIntensityScale.fromRadar(frame)
            IntensityBar(
                startMs = frame.frameTimeMs,
                endMs = minOf(frame.frameTimeMs + RadarRain.STEP_MS, pastEndMs),
                heightFraction = height,
                argb = RainIntensityScale.radarArgb(frame),
                source = BarSource.RADAR,
                tier = tier,
                frame = frame,
            )
        }

        // 2. Gap-fill bars ONLY where radar had no sample (wet or dry) within ±15 min.
        fun radarCovered(atMs: Long): Boolean =
            allRadar.any { abs(it.frameTimeMs - atMs) <= RADAR_COVERAGE_RADIUS_MS }

        val gapBars = mutableListOf<IntensityBar>()
        val tomorrowWet = observations
            .filter {
                it.stationId == TomorrowIoActuals.FIVE_MINUTE_HISTORY_STATION_ID &&
                    it.timestamp in windowStartMs..pastEndMs
            }
            .sortedBy { it.timestamp }
            .distinctBy { it.timestamp }

        for (row in tomorrowWet) {
            val drops = RainNow.tomorrowDrops(row.condition) ?: continue
            if (radarCovered(row.timestamp)) continue
            gapBars += IntensityBar(
                startMs = row.timestamp,
                endMs = minOf(row.timestamp + FIVE_MIN_MS, pastEndMs),
                heightFraction = RainIntensityScale.fromDiscreteDrops(drops),
                argb = RainIntensityScale.COLOR_STATION_GAP_BAR_ARGB,
                source = BarSource.TOMORROW_GAP,
                tier = RainIntensityScale.tierForDiscreteDrops(drops),
            )
        }
        // If neither radar nor Tomorrow.io covered an active station rain report, fill from nearest station.
        for (row in nearestObs) {
            if (row.timestamp !in windowStartMs..pastEndMs) continue
            val drops = RainNow.stationFallingDrops(row) ?: continue
            if (radarCovered(row.timestamp)) continue
            if (gapBars.any { abs(it.startMs - row.timestamp) <= RADAR_COVERAGE_RADIUS_MS }) continue
            gapBars += IntensityBar(
                startMs = maxOf(windowStartMs, row.timestamp - STATION_FALLBACK_SLOT_MS / 2),
                endMs = minOf(pastEndMs, row.timestamp + STATION_FALLBACK_SLOT_MS / 2),
                heightFraction = RainIntensityScale.fromDiscreteDrops(drops),
                argb = RainIntensityScale.COLOR_STATION_GAP_BAR_ARGB,
                source = BarSource.STATION_GAP,
                tier = RainIntensityScale.tierForDiscreteDrops(drops),
            )
        }

        val allBars = (radarBars + gapBars).sortedBy { it.startMs }

        // 3. Station ground-truth rails along graphBottom (nearest official station's active falling rain).
        val stationRails = buildStationRails(nearestObs, windowStartMs, pastEndMs)

        // 4. Gauge markers for elapsed hours with measured rainfall > trace.
        val gaugeMarkers = buildGaugeMarkers(nearestObs, officialObs, windowStartMs, pastEndMs)

        // 5. Group bars into contiguous showers and enrich each with station ground truth + 2-line detail.
        val showers = buildShowers(allBars, nearestStationId, nearestObs, officialObs, zone)

        return PastTimeline(
            bars = allBars,
            stationRails = stationRails,
            gaugeMarkers = gaugeMarkers,
            showers = showers,
        )
    }

    /** Builds future (`>= nowMs`) Nowcast + hourly forecast rainfall bars on [RainIntensityScale]. */
    fun buildFuture(
        hourly: List<HourlyForecast>,
        nowcastSlots: List<NowcastSlot>,
        nowMs: Long,
        windowEndMs: Long,
    ): FutureBars {
        val probByHour = hourly.associate { it.dateTime to it.precipProbability }
        val nowcastBars = nowcastSlots
            .filter { it.endMs > nowMs && it.startMs < windowEndMs && it.mm >= NowcastSummary.RAIN_SLOT_MM }
            .sortedBy { it.startMs }
            .mapNotNull { slot ->
                val mmPerHour = slot.mm * (HOUR_MS.toFloat() / (slot.endMs - slot.startMs).coerceAtLeast(1L))
                val height = RainIntensityScale.fromMmPerHour(mmPerHour)
                if (height <= 0f) return@mapNotNull null
                val hourFloor = (slot.startMs / HOUR_MS) * HOUR_MS
                IntensityBar(
                    startMs = maxOf(slot.startMs, nowMs),
                    endMs = minOf(slot.endMs, windowEndMs),
                    heightFraction = height,
                    argb = RainIntensityScale.COLOR_NOWCAST_BAR_ARGB,
                    source = BarSource.NOWCAST,
                    tier = tierForMmPerHour(mmPerHour),
                    mmPerHour = mmPerHour,
                    precipProbability = probByHour[hourFloor],
                )
            }

        val nowcastRange = if (nowcastSlots.isNotEmpty()) {
            nowcastSlots.minOf { it.startMs }..nowcastSlots.maxOf { it.endMs }
        } else {
            null
        }

        val forecastBars = hourly
            .filter { it.dateTime + HOUR_MS > nowMs && it.dateTime < windowEndMs }
            .sortedBy { it.dateTime }
            .mapNotNull { h ->
                val mm = h.precipAmountMm ?: return@mapNotNull null
                val height = RainIntensityScale.fromMmPerHour(mm)
                if (height <= 0f) return@mapNotNull null
                val startMs = maxOf(h.dateTime, nowMs)
                val endMs = minOf(h.dateTime + HOUR_MS, windowEndMs)
                if (endMs <= startMs) return@mapNotNull null
                // Don't double-draw hourly forecast bars underneath the finer 15-min Nowcast window.
                val clippedStart = if (nowcastRange != null && startMs < nowcastRange.last && endMs > nowcastRange.first) {
                    maxOf(startMs, nowcastRange.last)
                } else {
                    startMs
                }
                if (endMs <= clippedStart) return@mapNotNull null
                IntensityBar(
                    startMs = clippedStart,
                    endMs = endMs,
                    heightFraction = height,
                    argb = RainIntensityScale.COLOR_FORECAST_BAR_FILL_ARGB,
                    source = BarSource.FORECAST,
                    tier = tierForMmPerHour(mm),
                    mmPerHour = mm,
                    precipProbability = h.precipProbability,
                )
            }

        return FutureBars(nowcastBars = nowcastBars, forecastBars = forecastBars)
    }

    /**
     * Formats a 2-line hover/tap card for an official hourly rain-gauge tip marker along the bottom
     * axis (e.g. a `:55` METAR `Pxxxx` report landing after a shower ends).
     */
    fun formatGaugeDetail(
        marker: GaugeMarker,
        zone: ZoneId = ZoneId.systemDefault(),
    ): ShowerDetail {
        val timeStr = RadarRain.clockText(marker.timestampMs, zone)
        val who = marker.stationId?.takeIf { it.isNotBlank() } ?: "Station"
        val amt = DailyRainLabels.formatObservedPrecipAmount(marker.amountMm)
        val hourSpan = RadarRain.spanText(marker.timestampMs - HOUR_MS, marker.timestampMs, zone)
        return ShowerDetail(
            radarLine = "$who rain gauge · $timeStr",
            stationLine = "$amt measured ($hourSpan)",
            isForecast = false,
        )
    }

    /**
     * Formats a self-explanatory 2-line hover/tap card for a future Nowcast or hourly forecast
     * rainfall bar, matching [ShowerDetail] so both desktop hover and Android fullscreen render
     * past and future rainfall details consistently.
     */
    fun formatFutureDetail(
        bar: IntensityBar,
        allFuture: FutureBars,
        zone: ZoneId = ZoneId.systemDefault(),
    ): ShowerDetail {
        val span = RadarRain.spanText(bar.startMs, bar.endMs, zone)
        val rate = bar.mmPerHour
        val ratePart = rate?.let { " (${DailyRainLabels.formatPrecipAmount(it)}/hr)" } ?: ""
        return if (bar.source == BarSource.NOWCAST) {
            val line1 = "Nowcast $span · ${bar.tier.shortLabel}$ratePart"
            val slotMm = rate?.let { it * ((bar.endMs - bar.startMs).coerceAtLeast(1L) / HOUR_MS.toFloat()) }
            val parts = buildList {
                if (slotMm != null && slotMm > 0f) add("15-min slot ${DailyRainLabels.formatPrecipAmount(slotMm)}")
                bar.precipProbability?.let { add("Rain chance $it%") }
            }
            ShowerDetail(radarLine = line1, stationLine = parts.joinToString(" · ").ifEmpty { null }, isForecast = true)
        } else {
            val run = contiguousFutureRun(allFuture.forecastBars, bar)
            val totalPart = if (run.size >= 2) {
                val totalMm = run.sumOf { ((it.mmPerHour ?: 0f) * ((it.endMs - it.startMs).coerceAtLeast(1L) / HOUR_MS.toFloat())).toDouble() }.toFloat()
                if (totalMm > 0f) {
                    val runSpan = RadarRain.spanText(run.first().startMs, run.last().endMs, zone)
                    " · $runSpan total ${DailyRainLabels.formatPrecipAmount(totalMm)}"
                } else {
                    ""
                }
            } else {
                ""
            }
            val line1 = "Forecast $span · ${bar.tier.shortLabel}$ratePart$totalPart"
            val line2 = bar.precipProbability?.let { "Rain chance $it%" }
            ShowerDetail(radarLine = line1, stationLine = line2, isForecast = true)
        }
    }

    private fun contiguousFutureRun(bars: List<IntensityBar>, target: IntensityBar): List<IntensityBar> {
        val sorted = bars.sortedBy { it.startMs }
        val idx = sorted.indexOfFirst { it.startMs == target.startMs && it.endMs == target.endMs }
        if (idx < 0) return listOf(target)
        var lo = idx
        while (lo > 0 && sorted[lo].startMs - sorted[lo - 1].endMs <= 15 * 60_000L) lo--
        var hi = idx
        while (hi < sorted.lastIndex && sorted[hi + 1].startMs - sorted[hi].endMs <= 15 * 60_000L) hi++
        return sorted.subList(lo, hi + 1)
    }

    private fun tierForMmPerHour(mmPerHour: Float): RainIntensityScale.Tier = when {
        mmPerHour >= 6.0f -> RainIntensityScale.Tier.HEAVY
        mmPerHour >= 2.5f -> RainIntensityScale.Tier.MODERATE
        mmPerHour >= 1.0f -> RainIntensityScale.Tier.LIGHT_MOD
        mmPerHour >= 0.25f -> RainIntensityScale.Tier.LIGHT
        else -> RainIntensityScale.Tier.TRACE
    }

    private fun nearestSpeakingStationId(
        officialObs: List<ObservationReading>,
        windowStartMs: Long,
        pastEndMs: Long,
    ): String? {
        val inWindow = officialObs.filter {
            it.timestamp in (windowStartMs - HOUR_MS)..pastEndMs &&
                (!it.rawMetar.isNullOrBlank() || it.condition.isNotBlank() || it.precipAmountMm != null)
        }
        return inWindow.minByOrNull { it.distanceKm }?.stationId
    }

    private fun buildStationRails(
        nearestObs: List<ObservationReading>,
        windowStartMs: Long,
        pastEndMs: Long,
    ): List<StationRail> {
        if (nearestObs.isEmpty()) return emptyList()
        val rails = mutableListOf<StationRail>()
        var openStart: Long? = null
        var openEnd = 0L
        var openMaxDrops = 0
        var openWx = ""
        var openStation = ""

        fun closeRail() {
            val s = openStart ?: return
            val clampedStart = maxOf(s, windowStartMs)
            val clampedEnd = minOf(maxOf(openEnd, s + 10 * 60_000L), pastEndMs)
            if (clampedEnd > clampedStart) {
                rails += StationRail(clampedStart, clampedEnd, openStation, openMaxDrops, openWx)
            }
            openStart = null
            openMaxDrops = 0
            openWx = ""
        }

        for (obs in nearestObs) {
            if (obs.timestamp > pastEndMs) break
            val drops = RainNow.stationFallingDrops(obs)
            if (drops != null) {
                val wx = metarWxCode(obs)
                if (openStart == null) {
                    openStart = obs.timestamp
                    openEnd = obs.timestamp
                    openMaxDrops = drops
                    openWx = wx
                    openStation = obs.stationId
                } else if (obs.timestamp - openEnd <= STATION_STEP_MAX_GAP_MS) {
                    openEnd = obs.timestamp
                    if (drops >= openMaxDrops) {
                        openMaxDrops = drops
                        openWx = wx
                    }
                } else {
                    closeRail()
                    openStart = obs.timestamp
                    openEnd = obs.timestamp
                    openMaxDrops = drops
                    openWx = wx
                    openStation = obs.stationId
                }
            } else if (openStart != null && obs.timestamp > openEnd && (!obs.rawMetar.isNullOrBlank() || obs.condition.isNotBlank())) {
                // First dry report terminates the active rain rail cleanly.
                closeRail()
            }
        }
        closeRail()
        return rails
    }

    private fun buildGaugeMarkers(
        nearestObs: List<ObservationReading>,
        officialObs: List<ObservationReading>,
        windowStartMs: Long,
        pastEndMs: Long,
    ): List<GaugeMarker> {
        val sourceObs = if (nearestObs.isNotEmpty()) nearestObs else officialObs
        return sourceObs
            .filter { it.timestamp in windowStartMs..pastEndMs }
            .mapNotNull { obs ->
                val mm = RainNow.measuredHourMm(obs) ?: return@mapNotNull null
                if (mm <= PrecipTrace.MAX_MM) return@mapNotNull null
                GaugeMarker(obs.timestamp, mm, obs.stationId)
            }
            .distinctBy { it.timestampMs / (15 * 60_000L) }
    }

    private fun buildShowers(
        bars: List<IntensityBar>,
        nearestStationId: String?,
        nearestObs: List<ObservationReading>,
        officialObs: List<ObservationReading>,
        zone: ZoneId,
    ): List<ShowerSpan> {
        if (bars.isEmpty()) return emptyList()
        val groups = mutableListOf<MutableList<IntensityBar>>()
        for (bar in bars) {
            val prev = groups.lastOrNull()?.last()
            if (prev == null || bar.startMs - prev.endMs > SHOWER_SPLIT_GAP_MS) {
                groups += mutableListOf(bar)
            } else {
                groups.last() += bar
            }
        }
        return groups.map { group ->
            val startMs = group.first().startMs
            val endMs = group.last().endMs
            val peakBar = group.maxWith(compareBy<IntensityBar> { it.heightFraction }.thenBy { it.tier.ordinal })
            val radarFrames = group.mapNotNull { it.frame }.distinctBy { it.frameTimeMs }.sortedBy { it.frameTimeMs }
            val stationSummary = nearestStationId?.let { stId ->
                summarizeStationForShower(stId, nearestObs, officialObs, startMs, endMs)
            }
            val detail = formatDetail(group, radarFrames, peakBar, stationSummary, zone)
            ShowerSpan(
                startMs = startMs,
                endMs = endMs,
                peakTimeMs = peakBar.startMs,
                peakTier = peakBar.tier,
                maxHeightFraction = peakBar.heightFraction,
                radarFrames = radarFrames,
                stationSummary = stationSummary,
                detail = detail,
            )
        }
    }

    private fun summarizeStationForShower(
        stationId: String,
        nearestObs: List<ObservationReading>,
        officialObs: List<ObservationReading>,
        startMs: Long,
        endMs: Long,
    ): StationShowerSummary? {
        val windowObs = nearestObs.filter { it.timestamp in (startMs - 30 * 60_000L)..(endMs + STATION_DRY_LOOKAHEAD_MS) }
        if (windowObs.isEmpty()) return null

        val rainObs = windowObs.filter {
            it.timestamp in (startMs - 30 * 60_000L)..(endMs + 30 * 60_000L) &&
                RainNow.stationFallingDrops(it) != null
        }
        val firstRainMs = rainObs.firstOrNull()?.timestamp
        val lastRainMs = rainObs.lastOrNull()?.timestamp
        val maxNearestDrops = rainObs.maxOfOrNull { RainNow.stationFallingDrops(it) ?: 0 } ?: 0
        val strongestObs = rainObs.maxByOrNull { RainNow.stationFallingDrops(it) ?: 0 }
        val wxCode = strongestObs?.let(::metarWxCode)

        // First dry observation after the last rain obs (or after radar ended) within 90 min.
        val drySearchStart = lastRainMs ?: endMs
        val dryAtMs = nearestObs.firstOrNull { obs ->
            obs.timestamp > drySearchStart &&
                obs.timestamp <= drySearchStart + STATION_DRY_LOOKAHEAD_MS &&
                RainNow.stationFallingDrops(obs) == null &&
                (!obs.rawMetar.isNullOrBlank() || obs.condition.isNotBlank())
        }?.timestamp

        // Gauge amounts whose hourly accumulation period overlaps the shower (report lands up to ~75 min after).
        val gaugeRows = nearestObs.filter { obs ->
            obs.timestamp in startMs..(endMs + STATION_GAUGE_LOOKAHEAD_MS) &&
                (RainNow.measuredHourMm(obs) ?: 0f) > PrecipTrace.MAX_MM
        }.distinctBy { it.timestamp / (45 * 60_000L) }
        val gaugeMm = gaugeRows.sumOf { (RainNow.measuredHourMm(it) ?: 0f).toDouble() }.toFloat().takeIf { it > 0f }
        val gaugeHourEndMs = gaugeRows.lastOrNull()?.timestamp

        // Check if another nearby official station (within 10 km, e.g. KPAO) reported a strictly stronger tier.
        val strongerNearby = officialObs
            .filter {
                it.stationId != stationId &&
                    it.distanceKm <= STRONGER_NEARBY_MAX_KM &&
                    it.timestamp in (startMs - 20 * 60_000L)..(endMs + 20 * 60_000L) &&
                    (RainNow.stationFallingDrops(it) ?: 0) > maxNearestDrops &&
                    (RainNow.stationFallingDrops(it) ?: 0) >= RainNowDrops.RAIN
            }
            .groupBy { it.stationId }
            .values
            .maxByOrNull { rows -> rows.maxOf { RainNow.stationFallingDrops(it) ?: 0 } }
            ?.let { rows ->
                val peak = rows.maxBy { RainNow.stationFallingDrops(it) ?: 0 }
                NearbyHighlight(
                    stationId = peak.stationId,
                    wxCode = metarWxCode(peak),
                    firstRainMs = rows.minOf { it.timestamp },
                    lastRainMs = rows.maxOf { it.timestamp },
                )
            }

        return StationShowerSummary(
            stationId = stationId,
            wxCode = wxCode,
            firstRainMs = firstRainMs,
            lastRainMs = lastRainMs,
            dryAtMs = dryAtMs,
            gaugeMm = gaugeMm,
            gaugeHourEndMs = gaugeHourEndMs,
            strongerNearby = strongerNearby,
        )
    }

    /** Above this many tier flips, condense the radar ramp into start → peak → end so long storms stay compact. */
    const val MAX_RAMP_SEGMENTS = 6

    private data class RadarRampSegment(
        val startMs: Long,
        val endMs: Long,
        val text: String,
    )

    internal fun formatDetail(
        bars: List<IntensityBar>,
        radarFrames: List<RadarFrameRow>,
        peakBar: IntensityBar,
        station: StationShowerSummary?,
        zone: ZoneId,
    ): ShowerDetail {
        val radarLine = if (radarFrames.isNotEmpty()) {
            val span = RadarRain.spanText(radarFrames.first().frameTimeMs, radarFrames.last().frameTimeMs, zone)
            val peakStr = "${RadarRain.clockText(peakBar.startMs, zone)} ${peakBar.tier.shortLabel}"
            val segments = buildRadarRampSegments(radarFrames, zone)
            when {
                segments.size <= 1 -> "Radar $span (${peakBar.tier.shortLabel})"
                segments.size <= MAX_RAMP_SEGMENTS ->
                    "Radar $span (peak $peakStr) · ${segments.joinToString(" · ") { it.text }}"
                else -> {
                    val peakSeg = segments.firstOrNull { peakBar.startMs in it.startMs..it.endMs }
                    val condensed = listOfNotNull(segments.first(), peakSeg, segments.last())
                        .distinctBy { it.startMs to it.endMs }
                    "Radar $span (peak $peakStr) · ${condensed.joinToString(" → ") { it.text }}"
                }
            }
        } else {
            val span = RadarRain.spanText(bars.first().startMs, bars.last().endMs, zone)
            val label = if (bars.any { it.source == BarSource.TOMORROW_GAP }) "Tmrw 5m" else "Station"
            "$label $span (${peakBar.tier.shortLabel})"
        }

        val stationLine = station?.let { st -> formatStationLine(st, zone) }
        return ShowerDetail(radarLine = radarLine, stationLine = stationLine)
    }

    private fun buildRadarRampSegments(frames: List<RadarFrameRow>, zone: ZoneId): List<RadarRampSegment> {
        val parts = mutableListOf<RadarRampSegment>()
        var runStart = frames.first()
        var runPrev = runStart
        var runTier = RainIntensityScale.tierOfRadar(runStart) ?: RainIntensityScale.Tier.TRACE

        fun close() {
            parts += RadarRampSegment(
                startMs = runStart.frameTimeMs,
                endMs = runPrev.frameTimeMs,
                text = "${RadarRain.spanText(runStart.frameTimeMs, runPrev.frameTimeMs, zone)} ${runTier.shortLabel}",
            )
        }
        for (f in frames.drop(1)) {
            val tier = RainIntensityScale.tierOfRadar(f) ?: RainIntensityScale.Tier.TRACE
            val contiguous = f.frameTimeMs - runPrev.frameTimeMs <= RadarRain.STEP_MS + 10 * 60_000L
            if (contiguous && tier == runTier) {
                runPrev = f
            } else {
                close()
                runStart = f
                runPrev = f
                runTier = tier
            }
        }
        close()
        return parts
    }

    private fun formatStationLine(st: StationShowerSummary, zone: ZoneId): String {
        val chunks = mutableListOf<String>()
        if (st.firstRainMs != null && st.lastRainMs != null) {
            val span = RadarRain.spanText(st.firstRainMs, st.lastRainMs, zone)
            val wx = st.wxCode?.takeIf { it.isNotBlank() } ?: "rain"
            val dryPart = st.dryAtMs?.let { " (dry ${RadarRain.clockText(it, zone)})" } ?: ""
            chunks += "${st.stationId} $wx $span$dryPart"
        } else {
            chunks += "${st.stationId} dry"
        }
        st.gaugeMm?.let { mm ->
            val amt = DailyRainLabels.formatObservedPrecipAmount(mm)
            val endStr = st.gaugeHourEndMs?.let { " (hr → ${RadarRain.clockText(it, zone)})" } ?: ""
            chunks += "$amt$endStr"
        }
        st.strongerNearby?.let { nb ->
            val span = RadarRain.spanText(nb.firstRainMs, nb.lastRainMs, zone)
            chunks += "${nb.stationId} ${nb.wxCode} $span"
        }
        return chunks.joinToString(" · ")
    }

    private fun metarWxCode(reading: ObservationReading): String {
        val decoded = reading.rawMetar?.takeIf { it.isNotBlank() }?.let(MetarDecoder::decode)
        val wx = decoded?.presentWeather?.filterNot { it.startsWith("VC") }
            ?.firstOrNull { "RA" in it || "DZ" in it || "UP" in it }
        if (wx != null) return wx
        val c = reading.condition.lowercase()
        return when {
            "thunderstorm" in c -> "+TSRA"
            "heavy" in c && "rain" in c -> "+RA"
            "light" in c && "rain" in c -> "-RA"
            "drizzle" in c -> "-DZ"
            "rain" in c -> "RA"
            else -> "rain"
        }
    }
}
