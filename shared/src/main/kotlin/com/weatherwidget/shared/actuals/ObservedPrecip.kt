package com.weatherwidget.shared.actuals

import com.weatherwidget.data.model.HistoricalDataKind
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.DayNightHours
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.observations.MetarDecoder
import com.weatherwidget.shared.observations.NwsBlend
import com.weatherwidget.shared.util.Log
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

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
 *   **largest** amount, never the sum. An AO2 report (rain gauge) with no `P` group and no `PNO` is
 *   **measured dry (0)** — without that, combining would average over wet stations only.
 * - **Interval series** (`<SOURCE>_MAIN`, Tomorrow.io's five-minute history): each row is its own
 *   interval's amount, so an hour adds them, as before.
 */
object ObservedPrecip {
    /** Farther than this, a station says nothing about rain at the site. */
    const val MAX_STATION_KM = 25f

    /** A station's routine minute needs this many raw reports to be trusted. */
    private const val MIN_REPORTS_FOR_ROUTINE_MINUTE = 3

    /** Two hourly precip groups at one minute say routine; one may be a SPECI (KSJC 12:58 `P0001`). */
    private const val MIN_HOURLY_PRECIP_REPORTS = 2

    /** Where US routine hourly METARs are filed (:45–:59). */
    private val ROUTINE_MINUTES = 45..59

    private const val TAG = "ObservedPrecip"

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
        /** Decoded remarks by raw METAR; a caller reducing overlapping windows passes one map to all. */
        decoded: MutableMap<String, MetarDecoder.MetarRemarks?> = HashMap(),
    ): Map<LocalDateTime, Float> {
        // hour -> (distance, amount) of the nearest station that knew it.
        val nearest = HashMap<LocalDateTime, Pair<Float, Float>>()
        for ((_, stationRows) in rows.groupBy { it.stationId to it.api }) {
            val distance = stationRows.minOf { it.distanceKm }
            if (distance > MAX_STATION_KM) continue
            val amounts = if (isIntervalSeries(stationRows.first())) {
                intervalHours(stationRows, zone)
            } else {
                reportHours(stationRows, zone, decoded)
            }
            for ((hour, amount) in amounts) {
                val best = nearest[hour]
                if (best == null || distance < best.first) nearest[hour] = distance to amount
            }
        }
        return nearest.mapValues { it.value.second }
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
        decoded: MutableMap<String, MetarDecoder.MetarRemarks?> = HashMap(),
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

    private fun reportHours(
        rows: List<ObservationReading>,
        zone: ZoneId,
        decoded: MutableMap<String, MetarDecoder.MetarRemarks?>,
    ): Map<LocalDateTime, Float> {
        val routineMinute = routineMinute(rows, zone, decoded)
        val byPeriod = HashMap<LocalDateTime, Float>()
        for (row in rows) {
            if (row.qcFailed) continue
            val amount = row.precipAmountMm ?: measuredDry(row, decoded) ?: continue
            val period = periodOf(row.timestamp, routineMinute, zone)
            byPeriod[period] = maxOf(byPeriod[period] ?: amount, amount)
        }
        return byPeriod
    }

    /** 0 for an AO2 report with no `P` group (and a working gauge); null when it says nothing. */
    private fun measuredDry(row: ObservationReading, decoded: MutableMap<String, MetarDecoder.MetarRemarks?>): Float? {
        val raw = row.rawMetar ?: return null
        val remarks = decoded.getOrPut(raw) { MetarDecoder.decode(raw)?.remarks } ?: return null
        return 0f.takeIf { remarks.hasPrecipDiscriminator && !remarks.precipSensorOff && remarks.hourlyPrecipMm == null }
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
        decoded: MutableMap<String, MetarDecoder.MetarRemarks?>,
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
            decoded.getOrPut(raw) { MetarDecoder.decode(raw)?.remarks }?.hourlyPrecipMm != null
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
