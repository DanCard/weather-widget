package com.weatherwidget.shared.observations

import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.actuals.MAX_OFFICIAL_GAP_MS
import com.weatherwidget.shared.actuals.TodayActualsCoverage
import com.weatherwidget.shared.graph.CloudActualSeries
import com.weatherwidget.shared.history.ProviderHistoryPolicy
import com.weatherwidget.shared.util.VisibleCloudCover
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.pow

/**
 * Shared hourly observation gap detection, location validation, cooldown keys, and backfill
 * planning used by both Android (`HourlyObservationBackfill`) and Desktop
 * (`DesktopHourlyBackfillCoordinator`).
 *
 * Keeps gap detection, official-station hole checks, cooldown keys, and lookback sizing in one
 * place so Android and Desktop repair observation gaps identically
 * (plans/261220-shared-hourly-observation-gap-backfill.md).
 */
/**
 * Where an observation backfill should fetch, resolved from the authoritative configured
 * location — never inferred from the observation rows being judged.
 */
sealed interface BackfillLocation {
    /** A real, quantized site to fetch under. */
    data class Anchored(val lat: Double, val lon: Double) : BackfillLocation

    /** No trustworthy location — skip the fetch rather than guess. [reason] is logged. */
    data class Unanchored(val reason: String) : BackfillLocation
}

object HourlyObservationBackfillPolicy {

    const val DEFAULT_LOOKBACK_HOURS = HourlyBackfillWindow.MAX_LOOKBACK_HOURS
    const val COOLDOWN_MS = HourlyBackfillGate.COOLDOWN_MS
    const val TAG_SKIP = "OBS_HOURLY_BACKFILL_SKIP"
    const val TAG_REQ = "OBS_HOURLY_BACKFILL_REQ"
    const val TAG_RESULT = "OBS_HOURLY_BACKFILL_RESULT"
    const val TAG_EXCEPTION = "OBS_HOURLY_BACKFILL_EXCEPTION"
    private const val LATEST_GAP_THRESHOLD_MIN = 45L
    private const val MAX_GAP_THRESHOLD_MIN = 75L
    private const val OFFICIAL_GAP_THRESHOLD_MIN = MAX_OFFICIAL_GAP_MS / 60_000L

    /** Shared `source=… [actuals=…]` log fragment for both Android and Desktop. */
    fun sourceLog(displaySource: WeatherSource, actualsSource: WeatherSource?): String =
        if (actualsSource == null || actualsSource == displaySource) {
            "source=${displaySource.id}"
        } else {
            "source=${displaySource.id} actuals=${actualsSource.id}"
        }

    /** Shared [TAG_RESULT] payload formatted identically on Android and Desktop. */
    fun resultLogMessage(reason: String, attempt: Int, result: NwsGapFillRun.RecentResult): String =
        "reason=$reason attempt=$attempt stations=${result.stationsTried} rows=${result.rowsFetched} " +
            "unreachable=${result.unreachable} affectedDates=${result.affectedDates.sorted()}"

    /** Half of one [LocationMatch.WRITE_QUANTIZE_DECIMALS] step — see [backfillSiteMismatchReason]. */
    private val QUANTIZE_SLACK_DEG = 0.5 * 10.0.pow(-LocationMatch.WRITE_QUANTIZE_DECIMALS.toDouble())

    data class Decision(
        val shouldRequest: Boolean,
        val reason: String,
        /**
         * Minutes from the start of the detected gap to the end of the checked window, when finite.
         * Allows [HourlyBackfillWindow] to size the backfill window to the gap's true age (e.g. an
         * 8 h pull after a 5 h sleep) instead of always pulling 72 h.
         */
        val gapAgeMin: Long? = null,
    )

    /** End-to-end plan outcome shared by Android and Desktop callers. */
    sealed interface Plan {
        data class Skip(
            val reason: String,
            val level: String = "INFO",
            val actualsSource: WeatherSource? = null,
            val healthy: Boolean = false,
        ) : Plan

        data class Request(
            val actualsSource: WeatherSource,
            val lat: Double,
            val lon: Double,
            val lookbackHours: Long,
            val decisionReason: String,
            val gateReason: String,
            val sourceKey: String,
            val siteKey: String,
        ) : Plan
    }

    /**
     * Pure resolution of the fetch location from the authoritative stored coordinates.
     * Anchored coordinates are quantized to the shared write-key grid so fetched rows land on the
     * same key every source uses.
     */
    fun resolveBackfillLocation(location: Pair<Double, Double>?): BackfillLocation {
        if (location == null) return BackfillLocation.Unanchored("unanchored_no_widget_location")
        val (lat, lon) = location
        if (!lat.isFinite() || !lon.isFinite()) {
            return BackfillLocation.Unanchored("unanchored_non_finite_location")
        }
        return BackfillLocation.Anchored(LocationMatch.quantize(lat), LocationMatch.quantize(lon))
    }

    /**
     * Non-null when the site we are about to fetch is NOT the site [observationsLat]/[observationsLon]
     * were loaded from — i.e. when the coverage decision cannot say anything about the fetch site.
     */
    fun backfillSiteMismatchReason(
        fetch: BackfillLocation.Anchored,
        observationsLat: Double,
        observationsLon: Double,
    ): String? {
        if (!observationsLat.isFinite() || !observationsLon.isFinite()) {
            return "location_mismatch_obs_location_unknown"
        }
        val boundary = LocationMatch.TOLERANCE_DEG + QUANTIZE_SLACK_DEG
        val latDelta = abs(fetch.lat - observationsLat)
        val lonDelta = abs(fetch.lon - observationsLon)
        if (latDelta <= boundary && lonDelta <= boundary) {
            return null
        }
        return "location_mismatch fetch=${fetch.lat},${fetch.lon} " +
            "observations=$observationsLat,$observationsLon"
    }

    /**
     * The source whose observations draw [displaySource]'s actual line at the fetch site — the
     * source the backfill decision must be about.
     */
    fun backfillActualsSource(
        displaySource: WeatherSource,
        lat: Double,
        lon: Double,
        preference: (WeatherSource) -> WeatherSource? = ActualsProviderResolver.preferenceSource(),
    ): WeatherSource =
        WeatherSource.fromId(ActualsProviderResolver.providerIdAt(displaySource, lat, lon, preference))

    /** Cooldown key scoped to source and quantized site. */
    fun hourlyBackfillSourceKey(
        displaySource: WeatherSource,
        lat: Double,
        lon: Double,
    ): String =
        "${displaySource.id}_HOURLY_HISTORY_${LocationMatch.quantize(lat)}_${LocationMatch.quantize(lon)}"

    /** Attempt-tracking key scoped to quantized site (shared across all widgets/sources there). */
    fun observationBackfillSiteKey(lat: Double, lon: Double): String =
        "${LocationMatch.quantize(lat)}_${LocationMatch.quantize(lon)}"

    /**
     * Evaluates whether [observations] over `[graphStart, min(graphEnd, now)]` have a repairable
     * gap for [displaySource] (already resolved to its actuals provider via [backfillActualsSource]).
     */
    fun evaluateNeed(
        displaySource: WeatherSource,
        graphStart: LocalDateTime,
        graphEnd: LocalDateTime,
        observations: List<ObservationReading>,
        now: LocalDateTime = LocalDateTime.now(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Decision {
        if (displaySource == WeatherSource.WEATHER_API) {
            val yesterday = now.toLocalDate().minusDays(1)
            if (graphStart.toLocalDate().isAfter(yesterday)) {
                return Decision(false, "weatherapi_history_not_visible")
            }
            val distinctHours =
                observations.asSequence()
                    .filter { matchesSource(it, displaySource) }
                    .filter {
                        Instant.ofEpochMilli(it.timestamp)
                            .atZone(zone)
                            .toLocalDate() == yesterday
                    }
                    .map { it.timestamp / 3_600_000L }
                    .distinct()
                    .count()
            return if (distinctHours < ProviderHistoryPolicy.COMPLETE_DAY_MIN_DISTINCT_HOURS) {
                Decision(true, "weatherapi_history_sparse hours=$distinctHours date=$yesterday")
            } else {
                Decision(false, "weatherapi_history_covered hours=$distinctHours date=$yesterday")
            }
        }

        if (displaySource != WeatherSource.NWS) {
            val reason =
                when (displaySource) {
                    WeatherSource.OPEN_METEO,
                    WeatherSource.SILURIAN,
                    WeatherSource.GOOGLE_WEATHER,
                    WeatherSource.TOMORROW_IO -> "provider_history_in_forecast"
                    else -> "provider_history_unsupported"
                }
            return Decision(false, reason)
        }

        val graphStartMs = graphStart.atZone(zone).toInstant().toEpochMilli()
        val sourceWindowEnd = minOf(graphEnd, now)
        val sourceWindowEndMs = sourceWindowEnd.atZone(zone).toInstant().toEpochMilli()

        // Scope to the requested window so callers holding a wider multi-day cache (e.g. desktop's
        // 6-day snapshot) never re-trigger on gaps older than the 72 h repairable horizon.
        val sourceObservations = observations.filter {
            it.timestamp in graphStartMs..sourceWindowEndMs && matchesSource(it, displaySource)
        }
        if (sourceObservations.isEmpty()) {
            return Decision(true, "no_nws_observations")
        }

        val sortedTimestamps = sourceObservations.map { it.timestamp }.sorted()
        val latestGapMin = ((sourceWindowEndMs - sortedTimestamps.last()).coerceAtLeast(0L) / 60_000L)
        val largestGap = largestConsecutiveGap(sortedTimestamps, sourceWindowEndMs)
        val maxGapMin = largestGap?.gapMin ?: 0L
        val singletonStations =
            sourceObservations.groupBy { it.stationId }
                .filterValues { rows -> rows.size <= 1 }
                .keys

        val todayDate = now.toLocalDate()
        val startOfToday = todayDate.atStartOfDay()
        val startOfTodayMs = startOfToday.atZone(zone).toInstant().toEpochMilli()
        val windowReachesDayStart = !graphStart.isAfter(startOfToday) && graphEnd.isAfter(startOfToday)
        val todayStartUncovered = windowReachesDayStart &&
            TodayActualsCoverage.dayStartUncovered(sortedTimestamps, todayDate, zone)
        val firstTodayMs = sortedTimestamps.firstOrNull { it >= startOfTodayMs }
        val todaySpanMin = ((sourceWindowEndMs - startOfTodayMs).coerceAtLeast(0L) / 60_000L)

        // Official-station coverage: personal/RAWS stations (e.g. AW020, LOAC1 via Synoptic's 12 h
        // fallback) can stay dense across an overnight sleep while official stations (KNUQ, KSJC)
        // leave a >75 min hole or miss the start of today, letting a 95%-discounted PWS dominate
        // the blend (2026-10-26, 2026-12-20). Checked only when official rows exist at this site.
        val officialObservations = sourceObservations.filter {
            it.stationType == StationType.OFFICIAL && !it.qcFailed
        }
        val officialSorted = officialObservations.map { it.timestamp }.sorted()
        val officialLatestGapMin = officialSorted.lastOrNull()
            ?.let { ((sourceWindowEndMs - it).coerceAtLeast(0L) / 60_000L) }
            ?: 0L
        val officialLargestGap = largestConsecutiveGap(officialSorted, sourceWindowEndMs)
        val officialMaxGapMin = officialLargestGap?.gapMin ?: 0L
        val officialTodayStartUncovered = officialSorted.isNotEmpty() &&
            windowReachesDayStart &&
            TodayActualsCoverage.dayStartUncovered(officialSorted, todayDate, zone)
        val firstOfficialTodayMs = officialSorted.firstOrNull { it >= startOfTodayMs }

        val cloudCoverage = cloudSeriesCoverage(sourceObservations)
        val cloudDiagnostic = cloudCoverage
            ?.let { " cloud_gap_min=${it.largestGapMs / 60_000L} cloud_bridge_min=${it.bridgeMs / 60_000L}" }
            ?: " cloud=none"

        return when {
            singletonStations.isNotEmpty() ->
                Decision(true, "singleton_stations=${singletonStations.sorted().joinToString(",")}")
            latestGapMin > LATEST_GAP_THRESHOLD_MIN ->
                Decision(true, "latest_gap_min=$latestGapMin", gapAgeMin = latestGapMin)
            maxGapMin > MAX_GAP_THRESHOLD_MIN ->
                Decision(true, "max_gap_min=$maxGapMin", gapAgeMin = largestGap?.startAgoMin)
            todayStartUncovered ->
                Decision(
                    true,
                    "day_start_uncovered firstToday=" +
                        (firstTodayMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalTime().toString() } ?: "none"),
                    gapAgeMin = todaySpanMin,
                )
            officialSorted.isNotEmpty() && officialLatestGapMin > OFFICIAL_GAP_THRESHOLD_MIN ->
                Decision(true, "official_latest_gap_min=$officialLatestGapMin", gapAgeMin = officialLatestGapMin)
            officialSorted.isNotEmpty() && officialMaxGapMin > OFFICIAL_GAP_THRESHOLD_MIN ->
                Decision(true, "official_gap_min=$officialMaxGapMin", gapAgeMin = officialLargestGap?.startAgoMin)
            officialTodayStartUncovered ->
                Decision(
                    true,
                    "official_day_start_uncovered firstOfficialToday=" +
                        (firstOfficialTodayMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalTime().toString() } ?: "none"),
                    gapAgeMin = todaySpanMin,
                )
            else ->
                (metarCloudGapReason(sourceObservations) ?: cloudBreakReason(cloudCoverage))
                    ?.let { Decision(true, it) }
                    ?: Decision(
                        false,
                        "coverage_ok latest_gap_min=$latestGapMin max_gap_min=$maxGapMin$cloudDiagnostic",
                    )
        }
    }

    /**
     * Full shared planning pipeline: resolves location anchor, actuals provider, site match,
     * coverage need, cooldown gate, and gap-sized lookback hours.
     */
    suspend fun plan(
        authoritativeLocation: Pair<Double, Double>?,
        observationsLat: Double,
        observationsLon: Double,
        displaySource: WeatherSource,
        graphStart: LocalDateTime,
        graphEnd: LocalDateTime,
        observations: List<ObservationReading>,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        cooldownMs: Long = COOLDOWN_MS,
        defaultLookbackHours: Long = DEFAULT_LOOKBACK_HOURS,
        preference: (WeatherSource) -> WeatherSource? = ActualsProviderResolver.preferenceSource(),
        requestedAtMs: suspend (sourceKey: String) -> Long,
        attemptedAtMs: suspend (siteKey: String) -> Long,
        isPending: suspend (siteKey: String) -> Boolean,
    ): Plan {
        val fetchLocation = when (val resolved = resolveBackfillLocation(authoritativeLocation)) {
            is BackfillLocation.Unanchored -> return Plan.Skip(resolved.reason, level = "INFO")
            is BackfillLocation.Anchored -> resolved
        }
        val lat = fetchLocation.lat
        val lon = fetchLocation.lon
        val actualsSource = backfillActualsSource(displaySource, lat, lon, preference)

        backfillSiteMismatchReason(fetchLocation, observationsLat, observationsLon)?.let { mismatch ->
            return Plan.Skip(mismatch, level = "WARN", actualsSource = actualsSource)
        }

        val now = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDateTime()
        val decision = evaluateNeed(actualsSource, graphStart, graphEnd, observations, now, zone)
        if (!decision.shouldRequest) {
            return Plan.Skip(decision.reason, level = "INFO", actualsSource = actualsSource, healthy = true)
        }

        val sourceKey = hourlyBackfillSourceKey(actualsSource, lat, lon)
        val siteKey = observationBackfillSiteKey(lat, lon)
        val gate = HourlyBackfillGate.decide(
            nowMs = nowMs,
            cooldownMs = cooldownMs,
            requestedAtMs = requestedAtMs(sourceKey),
            attemptedAtMs = attemptedAtMs(siteKey),
            attemptTracked = actualsSource != WeatherSource.WEATHER_API,
            isPending = { isPending(siteKey) },
        )
        if (!gate.request) {
            return Plan.Skip("${gate.reason} ${decision.reason}", level = "INFO", actualsSource = actualsSource)
        }

        val lookbackHours = HourlyBackfillWindow.lookbackHours(decision, defaultLookbackHours)
        return Plan.Request(
            actualsSource = actualsSource,
            lat = lat,
            lon = lon,
            lookbackHours = lookbackHours,
            decisionReason = decision.reason,
            gateReason = gate.reason,
            sourceKey = sourceKey,
            siteKey = siteKey,
        )
    }

    /** Test seam for the cloud-break gate, in the reason-string form [Decision] uses. */
    fun metarCloudBreakReason(sourceObservations: List<ObservationReading>): String? =
        cloudBreakReason(cloudSeriesCoverage(sourceObservations))

    /**
     * Detects a broken METAR actual-cloud series under otherwise-healthy temperature coverage.
     * OFFICIAL-only basis: PERSONAL stations have no ceilometer and report empty cloud layers.
     */
    fun metarCloudGapReason(sourceObservations: List<ObservationReading>): String? {
        val officialRows = sourceObservations
            .filter { it.stationType == StationType.OFFICIAL && !it.qcFailed }
        if (officialRows.isEmpty()) return null
        fun bucketOf(ts: Long) = CloudHourBucket.indexOf(ts)
        val officialBuckets = officialRows.map { bucketOf(it.timestamp) }.distinct().size
        val cloudBuckets = officialRows
            .filter {
                VisibleCloudCover.of(
                    total = it.cloudCover,
                    low = it.cloudCoverLow,
                    mid = it.cloudCoverMid,
                    high = it.cloudCoverHigh,
                ) != null
            }
            .map { bucketOf(it.timestamp) }
            .distinct()
            .size
        return if (cloudBuckets * 2 < officialBuckets) {
            "metar_cloud_sparse cloudBuckets=$cloudBuckets officialBuckets=$officialBuckets"
        } else {
            null
        }
    }

    private fun matchesSource(observation: ObservationReading, displaySource: WeatherSource): Boolean =
        observation.stationId != NwsBlend.STATION_ID &&
            ObservationSourceMatcher.matchesActualSource(
                stationId = observation.stationId,
                api = observation.api,
                source = displaySource,
            )

    private data class GapSpan(val gapMin: Long, val startAgoMin: Long)

    private fun largestConsecutiveGap(sortedTimestamps: List<Long>, windowEndMs: Long): GapSpan? {
        var bestGapMs = -1L
        var bestStartMs = 0L
        for (i in 0 until sortedTimestamps.size - 1) {
            val a = sortedTimestamps[i]
            val b = sortedTimestamps[i + 1]
            val gapMs = b - a
            if (gapMs > bestGapMs) {
                bestGapMs = gapMs
                bestStartMs = a
            }
        }
        if (bestGapMs < 0L) return null
        return GapSpan(
            gapMin = bestGapMs / 60_000L,
            startAgoMin = ((windowEndMs - bestStartMs).coerceAtLeast(0L) / 60_000L),
        )
    }

    private fun cloudSeriesCoverage(
        sourceObservations: List<ObservationReading>,
    ): CloudActualSeries.Coverage? =
        CloudActualSeries.coverage(
            sourceObservations.asSequence()
                .filter { !it.qcFailed }
                .filter {
                    VisibleCloudCover.of(
                        total = it.cloudCover,
                        low = it.cloudCoverLow,
                        mid = it.cloudCoverMid,
                        high = it.cloudCoverHigh,
                    ) != null
                }
                .map { it.timestamp }
                .toList(),
        )

    private fun cloudBreakReason(coverage: CloudActualSeries.Coverage?): String? =
        coverage?.takeIf { it.breaks }?.let {
            "cloud_series_break_min=${it.largestGapMs / 60_000L} bridge_min=${it.bridgeMs / 60_000L}"
        }
}
