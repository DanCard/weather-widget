package com.weatherwidget.shared.actuals

import com.weatherwidget.data.model.HistoricalDataKind
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.DayNightHours
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.observations.MetarDecoder
import com.weatherwidget.shared.observations.NwsBlend
import com.weatherwidget.shared.util.Log
import com.weatherwidget.shared.util.PrecipTrace
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap

/**
 * Observed rain for one site: one amount per hour, then totals — the rule behind `daily_history`
 * rain, the precip graph's "Act" labels and the rain accuracy list, on both platforms.
 *
 * Rain is a total over time, so hours add up. Stations do NOT: three airports that caught the same
 * 3 mm shower are 3 mm at the site, not 9 mm. Each hour takes the **nearest station with a known
 * amount** — a real gauge reading; showers are too local for a distance-weighted mean to be more
 * honest (plans/261021-observed-rain-combine-stations-not-sum.md).
 *
 * Within one station:
 * - **Report stations** (airport METARs, NWS station rows): an amount is a running total since the
 *   station's last routine report. A SPECI's `P` is repeated in the next routine report (KMIA
 *   `200845Z … P0002` then `200853Z … P0002`, verified 2026-10-21), so a reporting period takes its
 *   **largest** amount, never the sum. An AO2 report (rain gauge) with no `P` group, no `PNO`, and
 *   no active precipitation in present weather or remarks is **measured dry (0)** — without that,
 *   combining would average over wet stations only. Active precipitation without a `P` group is
 *   unknown (never 0), and a station whose rolling ±24 h window shows a clogged/silent gauge
 *   ([GaugeFault]) is quarantined for that period so the next nearest working gauge stands in
 *   (plans/261230-clogged-rain-gauge-and-active-rain-precip-qc.md).
 * - **Interval series** (`<SOURCE>_MAIN`, Tomorrow.io's five-minute history): each row is its own
 *   interval's amount, so an hour adds them, as before.
 */
object ObservedPrecip {
    /** Farther than this, a station says nothing about rain at the site. */
    const val MAX_STATION_KM = 25f

    /** Rolling half-window (hours) evaluated around each period to detect a clogged/silent gauge. */
    const val GAUGE_QC_WINDOW_HOURS = 24L

    /** Context padding callers should include around an observation window for gauge health QC. */
    const val GAUGE_QC_CONTEXT_MS = GAUGE_QC_WINDOW_HOURS * 3_600_000L

    const val GAUGE_QC_LOG_TAG = "OBSERVED_PRECIP_GAUGE_QC"

    /** A station's routine minute needs this many raw reports to be trusted. */
    private const val MIN_REPORTS_FOR_ROUTINE_MINUTE = 3

    /** Two hourly precip groups at one minute say routine; one may be a SPECI (KSJC 12:58 `P0001`). */
    private const val MIN_HOURLY_PRECIP_REPORTS = 2

    /** Where US routine hourly METARs are filed (:45–:59). */
    private val ROUTINE_MINUTES = 45..59

    /** Minimum active non-drizzle precip hours missing `P` to suspect a silent/clogged gauge. */
    private const val SILENT_RAIN_MIN_HOURS = 2

    /** Upper bound (mm) on rain-hour amounts when a gauge is capped/clogged (~0.02 in). */
    private const val SILENT_RAIN_MAX_PRECIP_MM = 0.60f

    /** Upper bound (mm) on dry-weather trickle amounts (~0.03 in); real rain with broken wx sensor exceeds this. */
    private const val DRY_TRICKLE_MAX_MM = 0.85f

    /** Consecutive dry-weather trickle hours indicating a slow-draining clogged funnel. */
    private const val DRY_TRICKLE_MIN_CONSECUTIVE_HOURS = 3

    /** Total dry-weather trickle hours in the rolling window indicating a clogged funnel. */
    private const val DRY_TRICKLE_MIN_TOTAL_HOURS = 4

    /** METAR remarks precip begin/end tokens (e.g. `RAB04`, `RAE49`, `SNB32`, `DZB10`). */
    private val REMARKS_PRECIP_BEGIN_END = Regex("""\b(?:RA|DZ|SN|SG|IC|PL|GR|GS|UP)[BE]\d""")

    /** Same as [REMARKS_PRECIP_BEGIN_END], excluding drizzle-only (`DZ`). */
    private val REMARKS_NON_DRIZZLE_BEGIN_END = Regex("""\b(?:RA|SN|SG|IC|PL|GR|GS|UP)[BE]\d""")

    private val PRECIP_PHENOMENA = Regex("""(?:RA|DZ|SN|SG|IC|PL|GR|GS|UP)""")
    private val NON_DRIZZLE_PRECIP_PHENOMENA = Regex("""(?:RA|SN|SG|IC|PL|GR|GS|UP)""")

    private const val TAG = "ObservedPrecip"

    enum class GaugeFault {
        /** Repeated active rain/snow hours with no `P` group while max rain-hour amount stays <= ~0.02 in. */
        SILENT_DURING_RAIN,
        /** Repeated dry-weather tiny `P` trickles (<= ~0.03 in) with no precipitation reported. */
        DRY_TRICKLE,
    }

    private val lastLoggedFault = ConcurrentHashMap<String, String>()

    data class Totals(val total: Float?, val day: Float?, val night: Float?)

    /**
     * The observed-rain rows that stand for [source]: its rain provider's
     * ([ActualsProviderResolver.rainProviderIdFor], or [providerId] when given), through [rowsFor]. This
     * is what the daily blend reads, so the hourly "Act" matches the daily actual: Silurian and
     * Google borrow their provider's gauges, a source whose user picked NWS reads NWS stations, not
     * its own model series (plans/261114-hourly-actual-rain-from-actuals-provider.md), and a source
     * whose own feed has no rain (Tomorrow.io, OpenWeatherMap) reads the gauges
     * (plans/261120-rain-actuals-from-gauges-for-rainless-feeds.md).
     */
    fun rowsForActualsOf(
        rows: List<ObservationReading>,
        source: WeatherSource,
        providerId: String = ActualsProviderResolver.rainProviderIdFor(source),
    ): List<ObservationReading> = rowsFor(rows, WeatherSource.fromId(providerId))

    /**
     * The rows that are [source]'s own observed-rain series. A source without a historical
     * precipitation product has none: Silurian's past hours are forecast output, and relabelling
     * them "Actual" would lie about provenance.
     */
    fun rowsFor(rows: List<ObservationReading>, source: WeatherSource): List<ObservationReading> {
        if (!source.historicalDataKind.preservesHistoricalPrecipitation) return emptyList()
        return rows.filter { row ->
            row.api == source.id && when {
                // Station feeds (NWS, METAR): their real gauges, never the NWS blend. METAR only
                // arrives here as a borrowing source's actuals provider.
                source.historicalDataKind == HistoricalDataKind.STATION_OBSERVATION -> row.stationId != NwsBlend.STATION_ID
                source == WeatherSource.TOMORROW_IO -> TomorrowIoActuals.isAllowedStation(row.stationId)
                else -> row.stationId == HistoricalActualsBackfill.syntheticStationId(source.id)
            }
        }
    }

    /**
     * Real gauge reports only, whichever source is being graded: rows from station-observation
     * feeds (NWS, METAR), without the NWS blend or any re-filed `<SOURCE>_MAIN` provider
     * series. Rain accuracy grades every source against this one series, not against a model's
     * own analysis of the past (plans/261113-per-source-rain-score.md).
     */
    fun measuredRows(rows: List<ObservationReading>): List<ObservationReading> =
        rows.filter { row ->
            WeatherSource.entries.any { it.id == row.api && it.historicalDataKind == HistoricalDataKind.STATION_OBSERVATION } &&
                row.stationId != NwsBlend.STATION_ID &&
                !row.stationId.endsWith(SYNTHETIC_SUFFIX)
        }

    /**
     * The observed amount an hourly rain view shows for [hour]: from [byHour] once the hour has begun
     * before [now], else null — an hour that has not happened has no actual, whatever the rows hold
     * (without it "Actual:" anchored on a future run; plans/260901-share-rain-period-selection.md).
     */
    fun elapsedHourAmount(hour: LocalDateTime, now: LocalDateTime, byHour: Map<LocalDateTime, Float>): Float? =
        if (hour.isBefore(now)) byHour[hour.truncatedTo(ChronoUnit.HOURS)] else null

    /**
     * The site's amount per local hour, for hours where some station within [MAX_STATION_KM] knew
     * it. Hours nobody knew are absent, not 0.
     */
    fun byHour(
        rows: List<ObservationReading>,
        zone: ZoneId = ZoneId.systemDefault(),
        /** Decoded reports by raw METAR; a caller reducing overlapping windows passes one map to all. */
        decoded: MutableMap<String, MetarDecoder.MetarReport?> = HashMap(),
    ): Map<LocalDateTime, Float> {
        // hour -> (distance, amount) of the nearest station that knew it.
        val nearest = HashMap<LocalDateTime, Pair<Float, Float>>()
        for ((key, stationRows) in rows.groupBy { it.stationId to it.api }) {
            val distance = stationRows.minOf { it.distanceKm }
            if (distance > MAX_STATION_KM) continue
            val amounts = if (isIntervalSeries(stationRows.first())) {
                intervalHours(stationRows, zone)
            } else {
                reportHours(key.first, key.second, stationRows, zone, decoded)
            }
            for ((hour, amount) in amounts) {
                val best = nearest[hour]
                if (best == null || distance < best.first) nearest[hour] = distance to amount
            }
        }
        return nearest.mapValues { it.value.second }
    }

    /**
     * Whether [stationId]/[api]'s rain gauge shows a clogging/silence fault in the rolling ±24 h
     * window around [timestampMs]. Used by [com.weatherwidget.shared.observations.RainNow] so a
     * clogged funnel slowly dripping `P0001` under clear skies does not turn on header teardrops
     * while the station's optical present-weather sensor (`-RA`/`RA`) keeps working.
     */
    fun gaugeFaultAt(
        rows: List<ObservationReading>,
        stationId: String,
        api: String,
        timestampMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        decoded: MutableMap<String, MetarDecoder.MetarReport?> = HashMap(),
    ): GaugeFault? {
        val stationRows = rows.filter { it.stationId == stationId && it.api == api && !it.qcFailed }
        if (stationRows.isEmpty() || isIntervalSeries(stationRows.first())) return null
        val routineMinute = routineMinute(stationRows, zone, decoded)
        val periods = buildReportPeriods(stationRows, routineMinute, zone, decoded)
        if (periods.isEmpty() || periods.values.none { it.hasAo2Working || it.maxMeasuredMm != null }) return null
        val sortedHours = periods.keys.sorted()
        val targetPeriod = periodOf(timestampMs, routineMinute, zone)
        return suspectGaugeFault(periods, sortedHours, targetPeriod)
    }

    /**
     * [date]'s calendar-day total, 8am–8pm amount and night amount from [byHour]; each null when no
     * hour in it was known. The night is the one ending on [date]'s morning: `(date - 1) 8pm` until
     * `date 8am`, matching the night rain chance and the label drawn before [date]
     * (`plans/261222-night-rain-preceding-evening-window.md`). So [rows] must reach the preceding
     * evening, and day + night is not the calendar-day total.
     */
    fun daily(
        rows: List<ObservationReading>,
        date: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        decoded: MutableMap<String, MetarDecoder.MetarReport?> = HashMap(),
    ): Totals {
        val allHours = byHour(rows, zone, decoded)
        val hours = allHours.filterKeys { it.toLocalDate() == date }
        val nightStart = date.minusDays(1).atTime(DayNightHours.DAY_END_HOUR, 0)
        val nightEnd = date.atTime(DayNightHours.DAY_START_HOUR, 0)
        fun sumOrNull(values: Collection<Float>) = values.takeIf { it.isNotEmpty() }?.sum()
        val totals = Totals(
            total = sumOrNull(hours.values),
            day = sumOrNull(hours.filterKeys { DayNightHours.isDayHour(it) }.values),
            night = sumOrNull(allHours.filterKeys { !it.isBefore(nightStart) && it.isBefore(nightEnd) }.values),
        )
        Log.v(TAG) {
            "OBSERVED_PRECIP date=$date stations=${rows.map { it.stationId }.distinct().size} " +
                "hours=${hours.size} total=${totals.total} day=${totals.day} night=${totals.night}"
        }
        return totals
    }

    /** Provider history re-filed as one synthetic station: each row is its own interval. */
    private fun isIntervalSeries(row: ObservationReading): Boolean =
        row.rawMetar == null &&
            (row.stationId.endsWith(SYNTHETIC_SUFFIX) || TomorrowIoActuals.isAllowedStation(row.stationId)) &&
            WeatherSource.fromId(row.api).historicalDataKind != HistoricalDataKind.STATION_OBSERVATION

    private const val SYNTHETIC_SUFFIX = "_MAIN"

    private fun intervalHours(rows: List<ObservationReading>, zone: ZoneId): Map<LocalDateTime, Float> =
        rows.mapNotNull { row -> row.precipAmountMm?.let { hourOf(row.timestamp, zone) to it } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, amounts) -> amounts.sum() }

    private class PeriodSummary {
        var maxMeasuredMm: Float? = null
        var hasAo2Working: Boolean = false
        var hasPno: Boolean = false
        var hasActivePrecipWx: Boolean = false
        var hasActiveNonDrizzlePrecipWx: Boolean = false
    }

    private fun reportHours(
        stationId: String,
        api: String,
        rows: List<ObservationReading>,
        zone: ZoneId,
        decoded: MutableMap<String, MetarDecoder.MetarReport?>,
    ): Map<LocalDateTime, Float> {
        val routineMinute = routineMinute(rows, zone, decoded)
        val periods = buildReportPeriods(rows, routineMinute, zone, decoded)
        if (periods.isEmpty() || periods.values.none { it.hasAo2Working || it.maxMeasuredMm != null }) return emptyMap()
        val sortedHours = periods.keys.sorted()
        val byPeriod = HashMap<LocalDateTime, Float>(periods.size)
        var quarantined = 0
        var latestFault: GaugeFault? = null
        for (period in sortedHours) {
            val summary = periods.getValue(period)
            val fault = suspectGaugeFault(periods, sortedHours, period)
            if (period == sortedHours.last()) latestFault = fault
            if (fault != null) {
                quarantined++
                continue
            }
            val amount = when {
                summary.maxMeasuredMm != null -> summary.maxMeasuredMm
                // Active precipitation reported without any P group is NOT measured dry (0 mm).
                summary.hasActivePrecipWx -> null
                summary.hasAo2Working && !summary.hasPno -> 0f
                else -> null
            } ?: continue
            byPeriod[period] = amount
        }
        logGaugeFaultTransition(stationId, api, latestFault, quarantined, sortedHours.size)
        return byPeriod
    }

    private fun buildReportPeriods(
        rows: List<ObservationReading>,
        routineMinute: Int?,
        zone: ZoneId,
        decoded: MutableMap<String, MetarDecoder.MetarReport?>,
    ): Map<LocalDateTime, PeriodSummary> {
        val periods = HashMap<LocalDateTime, PeriodSummary>()
        for (row in rows) {
            if (row.qcFailed) continue
            val report = row.rawMetar?.let { raw -> decoded.getOrPut(raw) { MetarDecoder.decode(raw) } }
            val remarks = report?.remarks
            val period = periodOf(row.timestamp, routineMinute, zone)
            val summary = periods.getOrPut(period) { PeriodSummary() }
            val measured = row.precipAmountMm ?: remarks?.hourlyPrecipMm
            if (measured != null) {
                summary.maxMeasuredMm = maxOf(summary.maxMeasuredMm ?: measured, measured)
            }
            if (remarks != null) {
                if (remarks.precipSensorOff) {
                    summary.hasPno = true
                } else if (remarks.hasPrecipDiscriminator) {
                    summary.hasAo2Working = true
                }
                val rmkUpper = remarks.rawRemarks.uppercase()
                if (REMARKS_PRECIP_BEGIN_END.containsMatchIn(rmkUpper)) {
                    summary.hasActivePrecipWx = true
                    if (REMARKS_NON_DRIZZLE_BEGIN_END.containsMatchIn(rmkUpper)) {
                        summary.hasActiveNonDrizzlePrecipWx = true
                    }
                }
            }
            if (report != null && report.presentWeather.isNotEmpty()) {
                for (token in report.presentWeather) {
                    if (token.startsWith("VC")) continue
                    if (PRECIP_PHENOMENA.containsMatchIn(token)) {
                        summary.hasActivePrecipWx = true
                        if (NON_DRIZZLE_PRECIP_PHENOMENA.containsMatchIn(token)) {
                            summary.hasActiveNonDrizzlePrecipWx = true
                        }
                    }
                }
            }
        }
        return periods
    }

    /**
     * Checks whether this station's gauge is malfunctioning in the rolling ±[GAUGE_QC_WINDOW_HOURS]
     * window around [targetPeriod]:
     * 1. [GaugeFault.SILENT_DURING_RAIN]: repeated active rain/snow hours with no `P` group while
     *    reported rain-hour amounts never exceed ~0.02 in ([SILENT_RAIN_MAX_PRECIP_MM]).
     * 2. [GaugeFault.DRY_TRICKLE]: repeated dry-weather tiny `P` trickles (<= ~0.03 in,
     *    [DRY_TRICKLE_MAX_MM]) with no precipitation reported — classic slow-draining clogged
     *    funnel. Larger dry-weather amounts (> 0.85 mm) are never flagged so a healthy gauge with
     *    a broken present-weather sensor (e.g. KSNS 2026-12-30 `P0032`) stays trusted.
     */
    private fun suspectGaugeFault(
        periods: Map<LocalDateTime, PeriodSummary>,
        sortedHours: List<LocalDateTime>,
        targetPeriod: LocalDateTime,
    ): GaugeFault? {
        val windowStart = targetPeriod.minusHours(GAUGE_QC_WINDOW_HOURS)
        val windowEnd = targetPeriod.plusHours(GAUGE_QC_WINDOW_HOURS)

        var rainNoP = 0
        var rainMaxMm = 0f

        var dryPosCount = 0
        var dryPosMaxMm = 0f
        var dryConsec = 0
        var maxDryConsec = 0
        var prevDryHour: LocalDateTime? = null

        for (h in sortedHours) {
            if (h.isBefore(windowStart)) continue
            if (h.isAfter(windowEnd)) break
            val summary = periods.getValue(h)
            val measured = summary.maxMeasuredMm

            if (summary.hasActiveNonDrizzlePrecipWx) {
                if (measured == null) {
                    rainNoP++
                } else if (measured > rainMaxMm) {
                    rainMaxMm = measured
                }
            }

            val isDryPositive = !summary.hasActivePrecipWx && measured != null && measured > PrecipTrace.MAX_MM
            if (isDryPositive) {
                dryPosCount++
                if (measured > dryPosMaxMm) dryPosMaxMm = measured
                dryConsec = if (prevDryHour != null && prevDryHour.plusHours(1) == h) dryConsec + 1 else 1
                if (dryConsec > maxDryConsec) maxDryConsec = dryConsec
                prevDryHour = h
            } else {
                dryConsec = 0
                prevDryHour = null
            }
        }

        if (rainNoP >= SILENT_RAIN_MIN_HOURS && rainMaxMm <= SILENT_RAIN_MAX_PRECIP_MM) {
            return GaugeFault.SILENT_DURING_RAIN
        }
        if (
            dryPosCount > 0 &&
            dryPosMaxMm <= DRY_TRICKLE_MAX_MM &&
            (maxDryConsec >= DRY_TRICKLE_MIN_CONSECUTIVE_HOURS || dryPosCount >= DRY_TRICKLE_MIN_TOTAL_HOURS)
        ) {
            return GaugeFault.DRY_TRICKLE
        }
        return null
    }

    private fun logGaugeFaultTransition(
        stationId: String,
        api: String,
        latestFault: GaugeFault?,
        quarantinedHours: Int,
        totalHours: Int,
    ) {
        val stateKey = "$stationId:$api"
        val stateVal = latestFault?.name ?: "HEALTHY"
        val prev = lastLoggedFault.put(stateKey, stateVal)
        if (prev == stateVal) return
        if (prev == null && latestFault == null) return
        Log.i(
            GAUGE_QC_LOG_TAG,
            "station=$stationId api=$api state=$stateVal quarantinedHours=$quarantinedHours/$totalHours",
        )
    }

    /**
     * The minute a station files its routine hourly reports (KSJC :53, KNUQ :55, KPAO :47).
     * api.weather.gov drops the METAR/SPECI word, so this is how a SPECI is told apart there. Null when
     * there are too few reports to say. In order:
     * 1. the minute at least [MIN_HOURLY_PRECIP_REPORTS] reports carrying an hourly precip group were
     *    filed at (the `P` group totals the hour since the last routine report);
     * 2. else the most common minute in :45–:59, where US routine hourly reports are filed;
     * 3. else the most common minute.
     * Ties go to the later minute. KNUQ files every 20 minutes (:15/:35/:55) and a bare "most common
     * minute" flipped between :15 and :55 with the rows each device held: desktop read 137 vs 135 and
     * filed the 19:55 `P0011` into 20:00, Android filed it into 19:00
     * (plans/261129-routine-minute-tie-splits-rain-hour.md).
     */
    private fun routineMinute(
        rows: List<ObservationReading>,
        zone: ZoneId,
        decoded: MutableMap<String, MetarDecoder.MetarReport?>,
    ): Int? {
        val reports = rows.filter { it.rawMetar != null }
        if (reports.size < MIN_REPORTS_FOR_ROUTINE_MINUTE) return null
        fun minuteOf(row: ObservationReading) = Instant.ofEpochMilli(row.timestamp).atZone(zone).minute
        fun modal(minutes: List<Int>): Pair<Int, Int>? =
            minutes.groupingBy { it }.eachCount().entries
                .maxWithOrNull(compareBy<Map.Entry<Int, Int>> { it.value }.thenBy { it.key })
                ?.let { it.key to it.value }
        val withHourlyPrecip = reports.filter { row ->
            val raw = row.rawMetar ?: return@filter false
            decoded.getOrPut(raw) { MetarDecoder.decode(raw) }?.remarks?.hourlyPrecipMm != null
        }
        modal(withHourlyPrecip.map(::minuteOf))
            ?.takeIf { it.second >= MIN_HOURLY_PRECIP_REPORTS }
            ?.let { return it.first }
        val minutes = reports.map(::minuteOf)
        modal(minutes.filter { it in ROUTINE_MINUTES })
            ?.takeIf { it.second >= MIN_REPORTS_FOR_ROUTINE_MINUTE }
            ?.let { return it.first }
        return modal(minutes)?.first
    }

    /**
     * The hour a report's amount belongs to: the hour of the routine report that closes its
     * period. A 12:58 SPECI counts toward the period the 13:53 report closes, not 12:53's. Without a
     * routine minute, the report's own hour.
     */
    private fun periodOf(timestampMs: Long, routineMinute: Int?, zone: ZoneId): LocalDateTime {
        val at = Instant.ofEpochMilli(timestampMs).atZone(zone).toLocalDateTime()
        val hour = at.truncatedTo(ChronoUnit.HOURS)
        return if (routineMinute != null && at.minute > routineMinute) hour.plusHours(1) else hour
    }

    private fun hourOf(timestampMs: Long, zone: ZoneId): LocalDateTime =
        Instant.ofEpochMilli(timestampMs).atZone(zone).toLocalDateTime().truncatedTo(ChronoUnit.HOURS)
}
