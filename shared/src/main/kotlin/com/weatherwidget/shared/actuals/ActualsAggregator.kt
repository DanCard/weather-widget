package com.weatherwidget.shared.actuals

import com.weatherwidget.shared.observations.NwsBlend
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.WeatherSourceOrdering
import com.weatherwidget.shared.util.WeatherTimeUtils
import com.weatherwidget.shared.observations.ActualsProviderResolver
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Aggregates raw observations into daily highs and lows, grouped by source.
 * Uses time-aligned IDW blending to match what the live widget displayed during the day.
 */
object ActualsAggregator {

    // Precip day/night split (8 AM – 8 PM local). Distinct from the OTHER day-partition conventions,
    // each with its own purpose: StationDailyExtremes' coverage windows (12–18 high / 0–7 low)
    // gate what a sparse station must have reported; DailyHistorySnapshotter's freeze windows
    // (20:00 / 08:00) decide when a day's overlay/rain-chance is frozen; DailyActualsStore's
    // DAYTIME_COVERAGE_HOUR (14) is a one-hour afternoon-coverage probe.
    private const val DAY_START_HOUR = 8
    private const val DAY_END_HOUR = 20

    // Daily extremes blend the temperature series over a window that extends this far past each
    // side of the calendar day, so stations whose feed lapsed near midnight still participate in
    // the day's edge timestamps (interpolation reach is only ~3h). Extrema are still taken from
    // the target day alone. This keeps the daily low/high in step with the hourly graph, which
    // blends over its multi-day render window; a day-isolated window instead dropped such stations
    // and let a lone cold outlier dominate. See daily_vs_hourly_actual_extrema_mismatch.
    //
    // Public and authoritative: every Android caller that fetches observations to feed aggregate()
    // (daily_history recompute AND the live-today display paths) must reach back at least this far
    // across midnight, or the widen is defeated by a too-narrow query. One constant = no drift.
    const val DAILY_BLEND_CONTEXT_MS = 24 * 3600_000L

    data class DailyPrecip(val total: Float?, val day: Float?, val night: Float?)

    /**
     * Memo for the current-observation blend. Shared with [YesterdayDeltaCalculator] so one bounded
     * cache covers both windows of a single current-status resolve. See [BlendSeriesCache].
     */
    val blendCache = BlendSeriesCache()

    /**
     * The centre the current-observation blend window is built around: [nowMs] rounded to the
     * nearest **local** hour in [zoneId] (half up, at :30) — the same rule as every hourly window
     * ([WeatherTimeUtils.alignToNearestHourHalfUp]). It rounded epoch millis on UTC hour boundaries,
     * which put the centre on :30 local in half-hour zones (India, Newfoundland).
     *
     * Authoritative and public because it is what makes the blend memoizable — the window (and
     * therefore the entire emitted series) is identical for every [nowMs] from one :30 to the next,
     * so a per-minute caller recomputes the same result ~60 times. [BlendSeriesCache] keys on the
     * derived start/end; anything that needs to reason about that cadence must use this function
     * rather than restate the arithmetic.
     */
    fun alignedCenterMs(nowMs: Long, zoneId: ZoneId): Long =
        WeatherTimeUtils.alignToNearestHourHalfUp(LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zoneId))
            .atZone(zoneId)
            .toInstant()
            .toEpochMilli()

    data class CurrentObservationResolution(
        val temperature: Float,
        val observedAt: Long,
        val rowFetchedAt: Long,
        val         dominantContribution: DominantBlend?,
    )

    /**
     * Resolves the current observed temperature by blending the latest station observations.
     */
    fun resolveCurrentObservation(
        observations: List<ObservationReading>,
        hourlyForecasts: List<HourlyForecast>,
        displaySourceId: String,
        userLat: Double,
        userLon: Double,
        nowMs: Long = System.currentTimeMillis(),
        lookbackHours: Long = 12L,
        lookaheadHours: Long = 3L,
        zoneId: ZoneId = ZoneId.systemDefault(),
        personalStationWeight: Double = 1.0
    ): Triple<Float, Long, Long>? =
        resolveCurrentObservationInternal(
            observations = observations,
            hourlyForecasts = hourlyForecasts,
            displaySourceId = displaySourceId,
            userLat = userLat,
            userLon = userLon,
            nowMs = nowMs,
            lookbackHours = lookbackHours,
            lookaheadHours = lookaheadHours,
            zoneId = zoneId,
            personalStationWeight = personalStationWeight,
            includeDominantContribution = false,
        )?.let { Triple(it.temperature, it.observedAt, it.rowFetchedAt) }

    /**
     * Resolves the same current blend as [resolveCurrentObservation] and includes the station whose
     * final blend weight is greatest at that exact point.
     */
    fun resolveCurrentObservationDetails(
        observations: List<ObservationReading>,
        hourlyForecasts: List<HourlyForecast>,
        displaySourceId: String,
        userLat: Double,
        userLon: Double,
        nowMs: Long = System.currentTimeMillis(),
        lookbackHours: Long = 12L,
        lookaheadHours: Long = 3L,
        zoneId: ZoneId = ZoneId.systemDefault(),
        personalStationWeight: Double = 1.0,
    ): CurrentObservationResolution? =
        resolveCurrentObservationInternal(
            observations = observations,
            hourlyForecasts = hourlyForecasts,
            displaySourceId = displaySourceId,
            userLat = userLat,
            userLon = userLon,
            nowMs = nowMs,
            lookbackHours = lookbackHours,
            lookaheadHours = lookaheadHours,
            zoneId = zoneId,
            personalStationWeight = personalStationWeight,
            includeDominantContribution = true,
        )

    private fun resolveCurrentObservationInternal(
        observations: List<ObservationReading>,
        hourlyForecasts: List<HourlyForecast>,
        displaySourceId: String,
        userLat: Double,
        userLon: Double,
        nowMs: Long,
        lookbackHours: Long,
        lookaheadHours: Long,
        zoneId: ZoneId,
        personalStationWeight: Double,
        includeDominantContribution: Boolean,
    ): CurrentObservationResolution? {
        val alignedCenterMs = alignedCenterMs(nowMs, zoneId)

        val contextStartMs = alignedCenterMs - (lookbackHours * 3600_000L)
        val contextEndMs = alignedCenterMs + (lookaheadHours * 3600_000L)

        fun computeSeries() = ActualTemperatureSeriesBuilder.blendObservationSeries(
            observations = observations,
            hourlyForecasts = hourlyForecasts,
            displaySourceId = displaySourceId,
            userLat = userLat,
            userLon = userLon,
            startMs = contextStartMs,
            endMs = contextEndMs,
            personalStationWeight = personalStationWeight,
            zoneId = zoneId,
            onBlendDebug = null,
            captureLatestDominantAtOrBeforeMs = nowMs.takeIf { includeDominantContribution },
        )

        // The memo covers only the hot path. The diagnostics path passes
        // `captureLatestDominantAtOrBeforeMs = nowMs`, which varies every minute and changes the
        // retained contribution table, so it is not a function of the cache key and must recompute.
        val result = if (includeDominantContribution) {
            computeSeries()
        } else {
            blendCache.getOrCompute(
                observations = observations,
                hourlyForecasts = hourlyForecasts,
                displaySourceId = displaySourceId,
                userLat = userLat,
                userLon = userLon,
                startMs = contextStartMs,
                endMs = contextEndMs,
                personalStationWeight = personalStationWeight,
                zoneId = zoneId,
                compute = ::computeSeries,
            )
        }

        val pastBlended = result.observations.filter { it.timestamp <= nowMs }

        val newestObserved = pastBlended
            .filter { it.condition == "observed" }
            .maxByOrNull { it.timestamp }
            ?: pastBlended
                .filter { it.condition == "interpolated" }
                .maxByOrNull { it.timestamp }

        // Anchor the current observation to the dominant station's latest reading so a distant,
        // low-weight station reporting more recently does not pull the dot and age label forward
        // over forecast-extrapolated readings from the station actually driving the blend.
        val dominantAnchorMs = newestObserved?.let { result.dominantReadingMsByTimestamp[it.timestamp] }
        val latestObs =
            if (dominantAnchorMs != null && dominantAnchorMs < newestObserved.timestamp) {
                pastBlended.firstOrNull { it.timestamp == dominantAnchorMs } ?: newestObserved
            } else {
                newestObserved
            }

        return latestObs?.let {
            CurrentObservationResolution(
                temperature = it.temperature,
                observedAt = it.timestamp,
                rowFetchedAt = it.fetchedAt,
                dominantContribution =
                    result.dominantByTimestamp[it.timestamp]
                        ?: result.latestDominantContribution?.takeIf { dominant ->
                            dominant.targetMs == it.timestamp
                        },
            )
        }
    }

    /**
     * The stored daily recompute, one rule for both platforms: [observations] cover
     * [[windowStartMs], [windowEndMs]), and the hourly forecast is read over that same window for
     * EVERY source at the site ([readHourlyAllSources]). Each source's row extrapolates across its
     * stations' reading gaps against its own forecast ([aggregate] keys `sourceHourly` on the row's
     * source), so a row whose source's hourly is missing loses those stations — desktop used to read
     * the displayed source's last 72 h alone (lows up to 0.07 °F apart on older days, 2026-10-25),
     * and Android's widget bundle passed its graph list instead of reading.
     *
     * Inline so the read runs in the caller's context: Room's DAO suspends, desktop's JDBC does not.
     */
    inline fun aggregateStored(
        observations: List<ObservationReading>,
        windowStartMs: Long,
        windowEndMs: Long,
        readHourlyAllSources: (startMs: Long, endMs: Long) -> List<HourlyForecast>,
        locationLat: Double,
        locationLon: Double,
        zoneId: ZoneId = ZoneId.systemDefault(),
        updatedAtMs: Long = System.currentTimeMillis(),
        personalStationWeight: Double = 1.0,
        /** See [aggregate]. */
        noinline wanted: ((sourceId: String, date: LocalDate) -> Boolean)? = null,
        stats: AggregateStats? = null,
    ): List<DailyHistory> =
        aggregate(
            observations = observations,
            hourlyForecasts = readHourlyAllSources(windowStartMs, windowEndMs),
            locationLat = locationLat,
            locationLon = locationLon,
            zoneId = zoneId,
            updatedAtMs = updatedAtMs,
            personalStationWeight = personalStationWeight,
            wanted = wanted,
            stats = stats,
        )

    /**
     * What one [aggregate] call did, for `DAILY_RECOMPUTE_PERF`: how many source groups it ran, how
     * many (source, date) blends it made or skipped, and the time inside the series blend. Not
     * thread-safe; one instance per call.
     */
    class AggregateStats {
        var groups = 0
        var datesBlended = 0
        var datesSkipped = 0
        var blendMs = 0L
        var observationsBlended = 0L
        var precipMs = 0L
        /** Observed-rain reductions actually run; less than [datesBlended] when groups share a provider. */
        var rainReductions = 0
        var groupingMs = 0L
        var totalMs = 0L

        fun logFragment(): String =
            "groups=$groups blended=$datesBlended skipped=$datesSkipped blendMs=$blendMs blendObs=$observationsBlended " +
                "precipMs=$precipMs rainReductions=$rainReductions groupingMs=$groupingMs aggregateMs=$totalMs"
    }

    /**
     * Aggregates raw observations into daily highs and lows.
     */
    fun aggregate(
        observations: List<ObservationReading>,
        hourlyForecasts: List<HourlyForecast>,
        locationLat: Double,
        locationLon: Double,
        zoneId: ZoneId = ZoneId.systemDefault(),
        updatedAtMs: Long = System.currentTimeMillis(),
        personalStationWeight: Double = 1.0,
        /**
         * Which (source, date) rows the caller will use; null for all of them. A row is built only
         * when this says so. The callers pass a day plus its ±[DAILY_BLEND_CONTEXT_MS] context and
         * want that one day: the neighbours are there to steady its edges, and blending them as days
         * of their own was at least half of a recompute's work for rows that were then dropped
         * (performance/261115-phase3-targeted-refresh-and-daily-blend-cost.md). A wanted row is the
         * same either way: its observations and window do not depend on this.
         */
        wanted: ((sourceId: String, date: LocalDate) -> Boolean)? = null,
        stats: AggregateStats? = null,
        /**
         * The source groups to build, by the row's source id; null for every displayable source.
         * A borrowed group is kept when its BORROWING source is listed, not its provider. The daily
         * view's live read passes the sources on screen: without it every configurable source that
         * borrows a listed provider got a full blend nobody read (Pixel cold start 2026-11-18:
         * groups=4 for two displayed sources, GOOGLE_WEATHER and OPEN_METEO equal to NWS to the
         * last digit). performance/261118-cold-start-daily-actuals-cost.md
         */
        sources: Set<String>? = null,
    ): List<DailyHistory> {
        val aggregateStartNs = System.nanoTime()
        val today = LocalDate.now(zoneId)

        val byApi = observations
            .filter { it.stationId != NwsBlend.STATION_ID }
            .groupBy { it.api }

        // A source whose actuals come from ANOTHER feed ([ActualsProviderResolver.providerIdFor])
        // gets an extra group synthesised under its own id from that provider's rows. That covers
        // both forced borrowers (Silurian: no observations of its own) and sources the user pointed
        // elsewhere (Open-Meteo → Synoptic). Its own hourly forecast is still what those actuals get
        // compared against, because `sourceHourly` below keys on the group id: Open-Meteo's forecast,
        // Synoptic's measurements.
        //
        // Keyed on the resolved provider, NOT on `borrows()`: the series builder's source matcher
        // already honours the preference, so a redirected source's own-api group has every row
        // rejected there. Gating on `borrows()` left Open-Meteo (which has its own analysis rows)
        // with neither group — no actuals at all, today's low falling back to the forecast under a
        // Synoptic current temp (2026-09-25, Pixel 7 Pro + emulator).
        val redirected = WeatherSourceOrdering.ALL_CONFIGURABLE
            .associate { it.id to ActualsProviderResolver.providerIdFor(it) }
            .filter { (sourceId, providerId) -> providerId != sourceId }
        val borrowedGroups = redirected.mapNotNull { (sourceId, providerId) ->
            byApi[providerId]?.takeIf { it.isNotEmpty() }?.let { sourceId to it }
        }

        // Feeds that cannot be DISPLAYED are dropped from the output. A daily-history row filed
        // under one is never read — only written, retained a month and recomputed — because every
        // reader selects by display source: DailyActualsStore filters `it.source in activeSources`,
        // ForecastComparisonActivity matches `requestedSource`, and AccuracyBreakdown's baseline
        // resolver walks `orderedVisibleSources` only. The rows still do their work through
        // `borrowedGroups`, which is built from `byApi` ABOVE this filter.
        //
        // This used to name METAR alone (`api != DEFAULT_PROVIDER.id`) while the comment described
        // the whole category, so SYNOPTIC — equally unselectable, absent from ALL_CONFIGURABLE —
        // kept getting rows. Measured 2026-09-06: METAR 0 rows, SYNOPTIC 51, and SYNOPTIC's group is
        // the most expensive in the aggregator (34,726 observations in one 132h window against NWS's
        // 7,862), duplicating the blend that Silurian's borrowed group already runs over the same
        // rows on any device configured with actuals_provider_SILURIAN = SYNOPTIC.
        //
        // Derived from ALL_CONFIGURABLE rather than a list of exclusions, so making a feed
        // selectable in Settings restores its rows with no second place to remember.
        val displayableIds = WeatherSourceOrdering.ALL_CONFIGURABLE.mapTo(HashSet()) { it.id }
        val groups = byApi.entries
            // A redirected source's own rows would all be rejected by the source matcher, and its id
            // is already taken by the borrowed group.
            .filter { (api, _) -> api in displayableIds && api !in redirected }
            .map { it.key to it.value } + borrowedGroups
        val keptGroups = if (sources == null) groups else groups.filter { (sourceId, _) -> sourceId in sources }

        // Observed rain is a pure function of (rows, date, zone), and groups that share a provider
        // share its list INSTANCE (`byApi[providerId]`), so their per-date window and totals are
        // equal: reduce once per (list, date). Keyed by identity, so a hit is cheap and two lists
        // that merely look alike are never merged. The forecast fallback stays per source.
        val observedRainMemo = java.util.IdentityHashMap<List<ObservationReading>, HashMap<LocalDate, ObservedPrecip.Totals>>()
        val decodedMetars = HashMap<String, com.weatherwidget.shared.observations.MetarDecoder.MetarRemarks?>()

        stats?.groups = keptGroups.size
        val rows = keptGroups
            .flatMap { (sourceId, obsList) ->
                val groupingStartNs = System.nanoTime()
                val sourceHourly = hourlyForecasts.filter { it.source == sourceId || it.source == "GENERIC_GAP" }
                // Rain from the source's rain provider: its own feed when that measures rain, else the
                // gauges (Tomorrow.io's five-minute history and OpenWeatherMap carry none). The shared
                // `byApi` instance keeps the observed-rain memo reducing each provider once per date.
                val rainProviderId = ActualsProviderResolver.rainProviderIdAt(WeatherSource.fromId(sourceId), locationLat, locationLon)
                val rainList = if (rainProviderId == ActualsProviderResolver.providerIdFor(WeatherSource.fromId(sourceId))) {
                    obsList
                } else {
                    byApi[rainProviderId].orEmpty()
                }
                val byDate = obsList
                    .groupBy { obs -> Instant.ofEpochMilli(obs.timestamp).atZone(zoneId).toLocalDate() }
                stats?.let { it.groupingMs += (System.nanoTime() - groupingStartNs) / 1_000_000L }
                byDate
                    .mapNotNull { (date, dayObs) ->
                        if (wanted != null && !wanted(sourceId, date)) {
                            stats?.let { it.datesSkipped++ }
                            return@mapNotNull null
                        }
                        val dayStartMs = date.atStartOfDay(zoneId).toInstant().toEpochMilli()
                        val dayEndMs = date.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()

                        // Feed the blend a ±context window drawn from the source's full observation
                        // list (not just this day's rows) so the contributing station set matches the
                        // hourly graph. Extrema are still extracted from the target day only.
                        val windowStartMs = dayStartMs - DAILY_BLEND_CONTEXT_MS
                        val windowEndMs = dayEndMs + DAILY_BLEND_CONTEXT_MS
                        val windowObs = obsList.filter { it.timestamp in windowStartMs until windowEndMs }

                        val blendStartNs = System.nanoTime()
                        val blended = blendDailyExtremesViaSeries(
                            contextObs = windowObs,
                            hourlyForecasts = sourceHourly,
                            sourceId = sourceId,
                            locationLat = locationLat,
                            locationLon = locationLon,
                            dayStartMs = dayStartMs,
                            dayEndMs = dayEndMs,
                            windowStartMs = windowStartMs,
                            windowEndMs = windowEndMs,
                            personalStationWeight = personalStationWeight,
                            zoneId = zoneId,
                        )
                        stats?.let {
                            it.datesBlended++
                            it.observationsBlended += windowObs.size
                            it.blendMs += (System.nanoTime() - blendStartNs) / 1_000_000L
                        }
                        val extremes = blended ?: return@mapNotNull null

                        val mostCommonCondition = dayObs
                            .map { it.condition }
                            .groupingBy { it }
                            .eachCount()
                            .maxByOrNull { it.value }
                            ?.key ?: "Unknown"

                        // The context window, not just the day: a 23:58 SPECI belongs to the period
                        // the next day's first routine report closes.
                        val precipStartNs = System.nanoTime()
                        val rainWindowObs = if (rainList === obsList) {
                            windowObs
                        } else {
                            rainList.filter { it.timestamp in windowStartMs until windowEndMs }
                        }
                        val observedRain = observedRainMemo
                            .getOrPut(rainList) { HashMap() }
                            .getOrPut(date) {
                                stats?.let { it.rainReductions++ }
                                ObservedPrecip.daily(rainWindowObs, date, zoneId, decodedMetars)
                            }
                        val precip = resolveDailyPrecip(
                            rainWindowObs, sourceHourly, date, zoneId,
                            allowForecastFallback = !date.isBefore(today),
                            observed = observedRain,
                        )
                        stats?.let { it.precipMs += (System.nanoTime() - precipStartNs) / 1_000_000L }

                        DailyHistory(
                            date = date.toEpochDay() * 86_400_000L, // UTC midnight epoch millis approximation
                            source = sourceId,
                            locationLat = locationLat,
                            locationLon = locationLon,
                            computedHighTemp = extremes.high,
                            computedLowTemp = extremes.low,
                            condition = mostCommonCondition,
                            updatedAt = updatedAtMs,
                            precipAmountMm = precip.total,
                            precipDayMm = precip.day,
                            precipNightMm = precip.night,
                            computedHighAt = extremes.highAt,
                            computedLowAt = extremes.lowAt,
                        )
                    }
            }
        stats?.totalMs = (System.nanoTime() - aggregateStartNs) / 1_000_000L
        return rows
    }

    /** A day's blended extremes and when the line first came within reach of each. */
    private data class DayExtremes(val high: Float, val low: Float, val highAt: Long?, val lowAt: Long?)

    private fun blendDailyExtremesViaSeries(
        contextObs: List<ObservationReading>,
        hourlyForecasts: List<HourlyForecast>,
        sourceId: String,
        locationLat: Double,
        locationLon: Double,
        dayStartMs: Long,
        dayEndMs: Long,
        windowStartMs: Long,
        windowEndMs: Long,
        personalStationWeight: Double = 1.0,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): DayExtremes? {
        if (contextObs.isEmpty()) return null

        val result = ActualTemperatureSeriesBuilder.blendObservationSeries(
            observations = contextObs,
            hourlyForecasts = hourlyForecasts,
            displaySourceId = sourceId,
            userLat = locationLat,
            userLon = locationLon,
            startMs = windowStartMs,
            endMs = windowEndMs,
            personalStationWeight = personalStationWeight,
            zoneId = zoneId,
            onBlendDebug = null,
        )

        // Extrema belong to the target calendar day; the wider blend window only stabilises the
        // station set at the day's edges, it must not leak neighbouring days into the high/low.
        val series = result.observations.filter { it.timestamp in dayStartMs until dayEndMs }
        if (series.isEmpty()) return null
        val high = series.maxOf { it.temperature }
        val low = series.minOf { it.temperature }
        // When each extreme was reached: the past-day forecast overlay is settled to the last
        // forecast fetched before it (ForecastOverlaySettle).
        return DayExtremes(
            high = high,
            low = low,
            highAt = ForecastOverlaySettle.firstReachedAt(series, { it.timestamp }, { it.temperature }, high, isHigh = true),
            lowAt = ForecastOverlaySettle.firstReachedAt(series, { it.timestamp }, { it.temperature }, low, isHigh = false),
        )
    }

    /**
     * [date]'s rain from [observations] (any span covering the day): measured first, combined per
     * hour across stations by [ObservedPrecip]; else, when [allowForecastFallback], the source's
     * hourly forecast (today only — a past day with no measurement stays null).
     */
    fun resolveDailyPrecip(
        observations: List<ObservationReading>,
        sourceHourly: List<HourlyForecast>,
        date: LocalDate,
        zone: ZoneId,
        allowForecastFallback: Boolean = true,
        /** [ObservedPrecip.daily] over [observations]; passed by [aggregate], which shares it per provider. */
        observed: ObservedPrecip.Totals = ObservedPrecip.daily(observations, date, zone),
    ): DailyPrecip {
        // The night can be known alone: rain measured only after midnight still belongs to [date].
        if (observed.total != null || observed.night != null) {
            return DailyPrecip(total = observed.total, day = observed.day, night = observed.night)
        }

        if (!allowForecastFallback) {
            return DailyPrecip(total = null, day = null, night = null)
        }

        // Forecast fallback
        val hourlyForDate = sourceHourly
            .filter { Instant.ofEpochMilli(it.dateTime).atZone(zone).toLocalDate() == date }
        
        val total = hourlyForDate.mapNotNull { it.precipAmountMm }.takeIf { it.isNotEmpty() }?.sum()
        val day = hourlyForDate.filter { 
            Instant.ofEpochMilli(it.dateTime).atZone(zone).hour in DAY_START_HOUR until DAY_END_HOUR 
        }.mapNotNull { it.precipAmountMm }.takeIf { it.isNotEmpty() }?.sum()
        val nightStartMs = date.minusDays(1).atTime(DAY_END_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
        val nightEndMs = date.atTime(DAY_START_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
        val night = sourceHourly.filter { it.dateTime in nightStartMs until nightEndMs }
            .mapNotNull { it.precipAmountMm }.takeIf { it.isNotEmpty() }?.sum()

        return DailyPrecip(total = total, day = day, night = night)
    }
}
