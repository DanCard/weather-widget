package com.weatherwidget.shared.actuals

import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.graph.DayNightHours
import com.weatherwidget.shared.util.StoredDataVersion
import com.weatherwidget.shared.util.WeatherSourceOrdering
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The stored daily blend recompute, one rule for both platforms: which days, each day's observation
 * and hourly windows, the unchanged-input skip, the read of the day's existing rows, the
 * [DailyBlendWrite] plan, its application and every `DAILY_RECOMPUTE_*` / `DAILY_HISTORY_BLEND` log.
 *
 * Was Android's `DailyActualsStore.recomputeDailyExtremesForDay` and desktop's
 * `recomputeDailyExtremes`, which blended one `now − 8 d` window: it wrote a row for the oldest,
 * partly covered day and read existing rows with the window's milliseconds against UTC-midnight
 * keys, so that day's row was missed, planned as an insert and replaced whole — every NWS day lost
 * its api actual, frozen forecast and true extremes as it aged out
 * (plans/261025-shared-daily-blend-recompute.md). One whole day at a time makes both impossible.
 */
object DailyBlendRecomputeRun {
    /** Days before today a recompute still reaches (user, 2026-10-25: Android's cutoff, both platforms). */
    const val MAX_DAYS_BACK = 9L

    /**
     * Only a genuinely slow day writes `DAILY_RECOMPUTE_PERF`: a range walks up to ten days per sync,
     * so a row per day would itself become log bloat.
     */
    const val SLOW_DAY_MS = 250L

    /**
     * Cap on tracked (day, site) signatures. Retention keeps ~13 days and a device visits few places,
     * so this is never reached in normal use; a pathological run of location changes cannot grow the
     * store without bound. Cleared wholesale — a miss costs one recompute.
     */
    const val MAX_TRACKED_DAYS = 256

    /**
     * Part of every skip signature, so a change to what a recompute writes reaches days whose
     * observations have not changed since. Bump it with such a change. `2` (2026-11-07): the NWS
     * station pull no longer freezes a past day (StoredBlendGuard), and the rows it froze must be
     * rebuilt from the stored pool even though their readings are unchanged. `3` (2026-11-11): each row
     * now carries its provider's observed morning fog (ObservedMorningFog), which every day still in
     * reach must gain once (plans/261111-daily-bar-morning-fog.md). `4` (same day): the fog's top is
     * midway between the last foggy and first clear report, and hints no longer prolong real fog.
     * `5` (same day): trailing mist no longer raises the top of a morning that had fog
     * (MorningFog.heightLevel, plans/261111-fog-height-dense-top-bottom-weighted.md). `6`: observed fog
     * records whether it was gone before sunrise (MorningFog.predawn, drawn petite;
     * plans/261112-observed-no-fog-vetoes-forecast.md). `7` (2026-11-16): an isolated fog report counts
     * only while active (ObservedMorningFog.spikes), so 11-16's single KNUQ ¼ SM report leaves the stored
     * rows (plans/261116-isolated-fog-report-counts-only-while-active.md). `8` (2026-11-20): a source
     * whose actuals feed has no rain (Tomorrow.io, OpenWeatherMap) takes its rain from the gauges, so
     * its NULL past-day rain is rebuilt (plans/261120-rain-actuals-from-gauges-for-rainless-feeds.md).
     * `9` (2026-12-15): `M1/4SM` with `VV001`/`VV000` refines observed fog visibility into the 100 m /
     * 30 m pea-soup tiers (plans/261215-tiered-dense-fog-indicators.md). `10` (same day): persist
     * `observedFogClearedAt` for Forecast Comparison fog lift history
     * (plans/261215-dense-fog-lift-and-hourly-fog-band.md). `11` (2026-12-16): Gaussian
     * `σ = 45 min` time decay in `ObservationOrigin.timeDecayFactor`
     * (plans/261216-gaussian-temperature-blend-time-decay.md). `12` (2026-12-17): low-overcast
     * + nearby-station `LIGHT`-capped observed fog corroboration
     * (plans/261217-low-overcast-fog-corroboration-and-lift.md). `13` (2026-12-17): spatial
     * peer-consensus outlier downweighting in `ActualTemperatureSeriesBuilder`
     * (plans/261217-spatial-outlier-blend-downweight.md). `14` (2026-12-22): `precipNightMm`
     * shifted to the preceding evening (`(date - 1) 8pm → date 8am`,
     * plans/261222-night-rain-preceding-evening-window.md). `15` (2026-12-30): `ObservedPrecip`
     * no longer treats active precipitation without a `P` group as 0 mm and quarantines clogged
     * gauges over a rolling ±24 h window
     * (plans/261230-clogged-rain-gauge-and-active-rain-precip-qc.md).
     */
    const val WRITE_RULES_VERSION = 15

    private const val DAY_MS = 86_400_000L

    interface Host {
        val lat: Double
        val lon: Double

        /** Read per day: the user can change it between recomputes. */
        fun personalStationWeight(): Double

        /** Retained observations in the read box over [startMs, endMs), every api. */
        suspend fun observations(startMs: Long, endMs: Long): List<ObservationReading>

        /** Live hourly rows at the site over [startMs, endMs], every source. */
        suspend fun hourlyAllSources(startMs: Long, endMs: Long): List<HourlyForecast>

        /**
         * Content signature of the observations in [startMs, endMs) at the site — count, newest
         * timestamp and the value sums the reduction reads — or null when it cannot be computed.
         */
        suspend fun observationSignature(startMs: Long, endMs: Long): String?

        /** Every `daily_history` row in the read box at the UTC-midnight key [dateKey]. */
        suspend fun dailyHistoryAt(dateKey: Long): List<DailyHistory>

        suspend fun insert(rows: List<DailyHistory>)

        /** [DailyBlendWrite.Update]'s conditional write; returns the rows updated (0 = changed meanwhile). */
        suspend fun updateBlendIfUnchanged(merged: DailyHistory, newUpdatedAt: Long, expectedUpdatedAt: Long): Int

        val signatures: ReducedSignatureStore

        suspend fun log(tag: String, message: String, level: String)

        /** Monotonic milliseconds, for the stage timings. */
        fun elapsedMs(): Long

        /** Platform diagnostics after a day is reduced (Android's opt-in `EXTREMA_WINDOW_DIAG`); default none. */
        suspend fun afterReduce(date: LocalDate, dayObservations: List<ObservationReading>, hourly: List<HourlyForecast>) {}
    }

    /** Every day of [startDate]..[endDateInclusive] within reach ([MAX_DAYS_BACK]); returns rows written. */
    suspend fun range(
        host: Host,
        startDate: LocalDate,
        endDateInclusive: LocalDate,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        force: Boolean = false,
    ): Int {
        val cutoff = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().minusDays(MAX_DAYS_BACK)
        var written = 0
        var date = maxOf(startDate, cutoff)
        while (!date.isAfter(endDateInclusive)) {
            written += day(host, date, nowMs, zone, force)
            date = date.plusDays(1)
        }
        return written
    }

    /** [day]'s reduction result: the day's rows and what its PERF line reports. */
    private class Reduced(
        val rows: List<DailyHistory>,
        val hourly: List<HourlyForecast>,
        val afterHourlyMs: Long,
        val stats: ActualsAggregator.AggregateStats,
    )

    /**
     * The blend of [day]: this date's rows with observed fog. Split out (2026-11-19) so the captured
     * `hourly` / timing vars live in a small frame
     * (plans/261119-split-oversized-android-suspend-functions.md).
     */
    private suspend fun reduce(
        host: Host,
        date: LocalDate,
        dateKey: Long,
        contextObs: List<ObservationReading>,
        windowStartMs: Long,
        windowEndMs: Long,
        afterQueryMs: Long,
        nowMs: Long,
        zone: ZoneId,
    ): Reduced {
        var hourly = emptyList<HourlyForecast>()
        var afterHourlyMs = afterQueryMs
        // apiHigh/apiLow are never derived here: the stored pool's NWS API subset is too thinly
        // sampled to carry a daily peak; NwsStationActualsRun's complete pull writes them.
        val blendStats = ActualsAggregator.AggregateStats()
        val rows = ActualsAggregator
            .aggregateStored(
                observations = contextObs,
                windowStartMs = windowStartMs,
                windowEndMs = windowEndMs,
                readHourlyAllSources = { start, end ->
                    hourly = host.hourlyAllSources(start, end)
                    afterHourlyMs = host.elapsedMs()
                    hourly
                },
                locationLat = host.lat,
                locationLon = host.lon,
                zoneId = zone,
                updatedAtMs = nowMs,
                personalStationWeight = host.personalStationWeight(),
                // The window's other dates are this day's context, not days to reduce.
                wanted = { _, rowDate -> rowDate == date },
                stats = blendStats,
            )
            .filter { it.date == dateKey }
            // Each source's observed morning fog, from its own actuals provider's readings.
            // Neighbors from the wider context, so a report across midnight can confirm or retract one.
            .map { row ->
                val providerApi = blendInputApi(row.source)
                row.withObservedFog(
                    com.weatherwidget.shared.fog.ObservedMorningFog.forDate(contextObs.filter { it.api == providerApi }, date, zone, nowMs),
                )
            }
        return Reduced(rows, hourly, afterHourlyMs, blendStats)
    }

    /** Writes [day]'s plan and then records its signature; returns rows written. */
    private suspend fun persist(
        host: Host,
        date: LocalDate,
        dateKey: Long,
        newRows: List<DailyHistory>,
        dayObs: List<ObservationReading>,
        nowMs: Long,
        zone: ZoneId,
        key: String?,
        signature: String?,
    ): Int {
        // Read here, immediately before the write: a concurrent station pull landing during the blend
        // must be seen, and the conditional update skips a row that changes after this read.
        val plan = DailyBlendWrite.plan(
            date = date,
            today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate(),
            newRows = newRows,
            existingInBox = host.dailyHistoryAt(dateKey),
            latitude = host.lat,
            longitude = host.lon,
            dayReadings = dayObs,
            zone = zone,
        )
        var updated = 0
        plan.updates.forEach { update ->
            if (host.updateBlendIfUnchanged(update.merged, update.newUpdatedAt, update.expectedUpdatedAt) == 0) {
                DailyBlendWrite.raceLine(update, date).let { host.log(it.tag, it.message, it.level) }
            } else {
                updated++
            }
        }
        plan.logs.forEach { host.log(it.tag, it.message, it.level) }
        if (plan.inserts.isNotEmpty()) host.insert(plan.inserts)
        // An open screen reloads on it: Forecast Comparison's today high line rises with the stored high
        // (plans/261130-comparison-today-high-line-from-2pm.md).
        if (updated + plan.inserts.size > 0) {
            StoredDataVersion.process.bump("daily_blend date=$date rows=${updated + plan.inserts.size}")
        }

        // Recorded only once the day is written, so a failure part way leaves it open.
        if (key != null && signature != null) {
            if (host.signatures.size >= MAX_TRACKED_DAYS) host.signatures.clear()
            host.signatures[key] = signature
        }
        return plan.inserts.size + plan.updates.size
    }

    /**
     * One local day: skipped when its observations are unchanged since it was last reduced (unless
     * [force], for the repair paths that call precisely because they distrust what is stored).
     * Returns rows written.
     */
    suspend fun day(
        host: Host,
        date: LocalDate,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        force: Boolean = false,
    ): Int {
        val startedMs = host.elapsedMs()
        val dateKey = date.toEpochDay() * DAY_MS
        val dayStartMs = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEndMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

        // A day's extremes cannot move while its observations are unchanged (Samsung 2026-09-06: 91% of
        // per-day recomputes were byte-identical). Content-derived; `MAX(fetchedAt)` never fired.
        val key = if (force) null else signatureKey(date, host.lat, host.lon)
        val signature = if (force) null else currentSignature(host, date, zone)
        if (key != null && signature != null && host.signatures[key] == signature) {
            host.log("DAILY_RECOMPUTE_SKIP", "date=$date sig=$signature at=${host.lat},${host.lon}", "VERBOSE")
            return 0
        }

        val windowStartMs = dayStartMs - ActualsAggregator.DAILY_BLEND_CONTEXT_MS
        val windowEndMs = dayEndMs + ActualsAggregator.DAILY_BLEND_CONTEXT_MS
        val contextObs = host.observations(windowStartMs, windowEndMs)
        val afterQueryMs = host.elapsedMs()
        val dayObs = contextObs.filter { it.timestamp in dayStartMs until dayEndMs }
        if (dayObs.isEmpty()) return 0

        val reduced = reduce(host, date, dateKey, contextObs, windowStartMs, windowEndMs, afterQueryMs, nowMs, zone)
        val newRows = reduced.rows
        val hourly = reduced.hourly
        val afterHourlyMs = reduced.afterHourlyMs
        val blendStats = reduced.stats
        logFogSpikes(host, date, dayObs, nowMs)
        val afterExtremesMs = host.elapsedMs()
        // What the blend did, always: the PERF row below appears only for a slow day.
        host.log("DAILY_RECOMPUTE_BLEND", "date=$date ${blendStats.logFragment()}", "VERBOSE")
        logBlendBreakdown(host, date, dayObs, newRows)
        val afterBreakdownMs = host.elapsedMs()
        host.afterReduce(date, dayObs, hourly)
        val afterDiagMs = host.elapsedMs()

        val written = persist(host, date, dateKey, newRows, dayObs, nowMs, zone, key, signature)
        val endMs = host.elapsedMs()
        if (endMs - startedMs >= SLOW_DAY_MS) {
            host.log(
                "DAILY_RECOMPUTE_PERF",
                "date=$date total=${endMs - startedMs}ms " +
                    "query=${afterQueryMs - startedMs}ms " +
                    "hourly=${afterHourlyMs - afterQueryMs}ms " +
                    "extremes=${afterExtremesMs - afterHourlyMs}ms " +
                    "logBreakdown=${afterBreakdownMs - afterExtremesMs}ms " +
                    "logDiag=${afterDiagMs - afterBreakdownMs}ms " +
                    "persist=${endMs - afterDiagMs}ms " +
                    "contextObs=${contextObs.size} dayObs=${dayObs.size} hourly=${hourly.size} " +
                    blendStats.logFragment(),
                "INFO",
            )
        }
        return written
    }

    /**
     * What [day]'s skip compares: the stored observations' signature from the preceding 8pm through
     * the end of [date] (the day's night rain starts at `(date - 1) 8pm`, DayNightHours), the
     * resolved actuals providers (a switched provider builds the day from other rows though none
     * changed), and [WRITE_RULES_VERSION] (re-reduces every tracked day once when the write rules
     * change).
     */
    private suspend fun currentSignature(host: Host, date: LocalDate, zone: ZoneId): String? {
        val nightStartMs = date.minusDays(1).atTime(DayNightHours.DAY_END_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
        val dayEndMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        return host.observationSignature(nightStartMs, dayEndMs)?.let { "$it|${providerSignature()}|$WRITE_RULES_VERSION" }
    }

    private fun providerSignature(): String {
        val temps = WeatherSourceOrdering.ALL_CONFIGURABLE
            .map { it.id to ActualsProviderResolver.providerIdFor(it) }
            .filter { (sourceId, providerId) -> providerId != sourceId }
            .sortedBy { (sourceId, _) -> sourceId }
            .joinToString(",") { (sourceId, providerId) -> "$sourceId=$providerId" }
        // The rain provider differs from the actuals provider only for a rainless feed; a move of
        // the gauges (NWS ↔ METAR at the coverage edge) rebuilds those rows' rain.
        val rain = WeatherSourceOrdering.ALL_CONFIGURABLE
            .map { Triple(it.id, ActualsProviderResolver.providerIdFor(it), ActualsProviderResolver.rainProviderIdFor(it)) }
            .filter { (_, providerId, rainId) -> rainId != providerId }
            .sortedBy { it.first }
            .joinToString(",") { (sourceId, _, rainId) -> "$sourceId=$rainId" }
        return if (rain.isEmpty()) temps else "$temps|rain:$rain"
    }

    /**
     * Quantized to the write grid so GPS jitter cannot mint unbounded keys for one place. Format kept
     * from Android's persisted store (`date|lat|lon` at 3 dp), so its stored signatures stay valid.
     */
    fun signatureKey(date: LocalDate, latitude: Double, longitude: Double): String =
        "$date|${"%.3f".format(latitude)}|${"%.3f".format(longitude)}"

    /**
     * The observation `api` whose rows built [rowSource]'s daily blend: the resolved actuals provider,
     * which for a redirected source is another feed entirely. Keying on the row's own id logged
     * Open-Meteo's Warsaw row (built from 8 Synoptic stations) as `stations=[OPEN_METEO_MAIN]`, 2026-09-28.
     */
    fun blendInputApi(
        rowSource: String,
        /** Null = the installed actuals-provider preferences. */
        preference: ((WeatherSource) -> WeatherSource?)? = null,
    ): String {
        val source = WeatherSource.entries.firstOrNull { it.id == rowSource } ?: return rowSource
        return if (preference == null) {
            ActualsProviderResolver.providerIdFor(source)
        } else {
            ActualsProviderResolver.providerIdFor(source, preference)
        }
    }

    /** Isolated fog reports this day that no longer count (ObservedMorningFog.spikes); VERBOSE. */
    private suspend fun logFogSpikes(host: Host, date: LocalDate, dayObs: List<ObservationReading>, nowMs: Long) {
        val spikes = com.weatherwidget.shared.fog.ObservedMorningFog.spikes(dayObs, nowMs)
        if (spikes.isEmpty()) return
        val listed = spikes.joinToString(" ") { r ->
            val level = com.weatherwidget.shared.fog.ObservedMorningFog.reportFog(r)?.first
            "${r.api}/${r.stationId}@${Instant.ofEpochMilli(r.timestamp)}:level=$level"
        }
        host.log("FOG_SPIKE_DROPPED", "date=$date $listed", "VERBOSE")
    }

    private suspend fun logBlendBreakdown(host: Host, date: LocalDate, dayObs: List<ObservationReading>, rows: List<DailyHistory>) {
        val perApi = dayObs.groupBy { it.api }.mapValues { (_, apiObs) ->
            apiObs.groupBy { it.stationId }.entries.joinToString(",") { (stationId, stationObs) ->
                "$stationId(d=${"%.2f".format(stationObs.first().distanceKm)}km," +
                    "hi=${stationObs.maxOf { it.temperature }},lo=${stationObs.minOf { it.temperature }},n=${stationObs.size})"
            }
        }
        rows.forEach { row ->
            host.log(
                "DAILY_HISTORY_BLEND",
                "date=$date src=${row.source} computed_hi=${row.computedHighTemp} computed_lo=${row.computedLowTemp} " +
                    "stations=[${perApi[blendInputApi(row.source)] ?: "n/a"}] userLat=${host.lat} userLon=${host.lon}",
                "VERBOSE",
            )
        }
    }
}
