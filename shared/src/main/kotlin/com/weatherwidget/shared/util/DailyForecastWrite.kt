package com.weatherwidget.shared.util

import com.weatherwidget.data.model.HindcastGuard
import com.weatherwidget.data.model.WeatherSource
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * One fetch's daily rows for one source at one site, as both platforms store them (Android's rule,
 * user 2026-10-24; `plans/261024-shared-forecast-persist-rules.md`): which rows are written, which
 * existing rows are only re-stamped with this fetch's `lastConfirmedAt`, and the `SNAPSHOT_*` lines.
 *
 * - Past days, climate normals and an already-ended NWS period are not written.
 * - Today's low after 07:00 and high after 17:00 are settled by [SameDayExtremeCutoff.settle]: a
 *   fresh pre-cutoff value is kept, a hindcast is accepted only when that prior is missing or stale
 *   (the held sent value goes to `hindcastLowTemp` / `hindcastHighTemp`). A fetch that sends no low
 *   keeps a recent stored one.
 * - A window this fetch's hourly did not cover keeps the prior row's summary ([DailyHourlySummaries]).
 * - A row with neither high nor low is not written (it would hide an older real row).
 * - A row equal to the prior is not written again; the prior is re-stamped, so readers aging by last
 *   confirmation ([PriorDayForecast]) still see it confirmed — unless a user Refresh, which writes.
 *
 * "Prior" is the newest stored row of the day on this site's own quantized key — never another site
 * in the proximity box. Today's cutoff guard and kept low also read the same site's jitter keys
 * (±0.002°): on 2026-11-19 a fix 0.001° away found no prior on its new key and stored OWM's
 * evening-only 53.1/52.9 over a held 53.2/50.1 (`plans/261119-hindcast-guard-same-site-priors.md`).
 * The platform reads [Stored] rows there and writes the [Plan].
 */
object DailyForecastWrite {
    /** One day as this fetch sent it. [periodEndMs]: NWS's daytime period end; null elsewhere. */
    data class Incoming(
        val date: LocalDate,
        val highTemp: Float?,
        val lowTemp: Float?,
        val condition: String,
        val iconToken: String? = null,
        val precipProbability: Int? = null,
        val precipAmountMm: Float? = null,
        val daytimePrecipProbability: Int? = null,
        val nighttimePrecipProbability: Int? = null,
        val summary: DailyHourlySummaries.Summary = DailyHourlySummaries.Summary(),
        val isClimateNormal: Boolean = false,
        val periodEndMs: Long? = null,
        val nativeDailyHighTemp: Float? = null,
    )

    /** The stored values of one row; [ref] is the platform's handle for re-stamping it. */
    data class Values(
        val highTemp: Float?,
        val lowTemp: Float?,
        val condition: String,
        val iconToken: String?,
        val precipProbability: Int?,
        val precipAmountMm: Float?,
        val daytimePrecipProbability: Int?,
        val nighttimePrecipProbability: Int?,
        val hindcastHighTemp: Float?,
        val hindcastLowTemp: Float?,
        val summary: DailyHourlySummaries.Summary,
        val nativeDailyHighTemp: Float? = null,
    )

    /**
     * A stored row of this source on this site: the exact quantized key ([exactKey]) or a GPS-jitter
     * neighbour within [com.weatherwidget.data.local.LocationMatch.sameSite]. Only exact-key rows are
     * deduplicated against, re-stamped or carried forward; neighbours count only as today's prior
     * extremes, so a 0.001° fix after a cutoff does not look like "no prior".
     */
    data class Stored<K>(
        val date: LocalDate,
        val values: Values,
        val dateOfPrediction: Long,
        val lastConfirmedAt: Long,
        val fetchedAt: Long,
        val ref: K,
        val exactKey: Boolean = true,
    )

    /** A row to write, dated [date], with `dateOfPrediction` = today and this fetch's stamps. */
    data class Row(val date: LocalDate, val values: Values)

    data class Line(val tag: String, val message: String, val level: String = "DEBUG")

    data class Plan<K>(val write: List<Row>, val restamp: List<K>, val lines: List<Line>)

    /** The days [incoming] can write, for the platform's [Stored] read; null when none. */
    fun readRange(incoming: List<Incoming>, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): ClosedRange<LocalDate>? {
        val today = PredictionDate.of(nowMs, zone)
        val dates = incoming.filter { !it.isClimateNormal && !it.date.isBefore(today) }.map { it.date }
        return if (dates.isEmpty()) null else dates.min()..dates.max()
    }

    /**
     * The newest stored row per day on the exact key (prediction date, then last confirmation, then
     * fetch): what [plan] dedups against, and what a fetch compares its daily reply with
     * (`GoogleHourPaging.dailyChanged`).
     */
    fun <K> newestExactByDate(stored: List<Stored<K>>): Map<LocalDate, Stored<K>> {
        val newestFirst = compareByDescending<Stored<K>> { it.dateOfPrediction }
            .thenByDescending { it.lastConfirmedAt }
            .thenByDescending { it.fetchedAt }
        return stored.filter { it.exactKey }.sortedWith(newestFirst).distinctBy { it.date }.associateBy { it.date }
    }

    fun <K> plan(
        incoming: List<Incoming>,
        stored: List<Stored<K>>,
        sourceId: String,
        nowMs: Long,
        lastConfirmedAt: Long = nowMs,
        userRefresh: Boolean = false,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Plan<K> {
        val lines = mutableListOf<Line>()
        val today = PredictionDate.of(nowMs, zone)
        val candidates = incoming.filter { day ->
            if (day.date.isBefore(today) || day.isClimateNormal) return@filter false
            val periodEnd = day.periodEndMs?.let { Instant.ofEpochMilli(it).atZone(zone) }
            if (periodEnd != null && periodEnd.toInstant().toEpochMilli() < nowMs) {
                lines += Line("SNAPSHOT_SKIP_ELAPSED", "date=${day.date} source=$sourceId periodEnd=$periodEnd")
                return@filter false
            }
            true
        }
        if (candidates.isEmpty()) return Plan(emptyList(), emptyList(), lines)

        // Dedup, re-stamp and carried summaries stay on this key; neighbours are only extreme priors.
        val priorByDate = newestExactByDate(stored)
        // Newest stored row per day that has a low: the newest row may have none (a source that no
        // longer reports the night ending this morning), so it cannot be the one to keep from.
        val newestLowByDate = stored.filter { it.values.lowTemp != null }
            .groupBy { it.date }
            .mapValues { (_, rows) -> rows.maxBy { it.fetchedAt } }

        val rows = candidates.mapNotNull { day ->
            val high = day.highTemp?.takeIf { it.isFinite() }
            val low = day.lowTemp?.takeIf { it.isFinite() }
            if (high == null && low == null) return@mapNotNull null
            val isToday = day.date == today
            val prior = priorByDate[day.date]?.values
            val dayRows = if (isToday) stored.filter { it.date == day.date } else emptyList()
            fun settle(cutoff: java.time.LocalTime, sent: Float?, value: (Values) -> Float?) =
                if (!isToday) {
                    SameDayExtremeCutoff.Settled(sent, held = false, SameDayExtremeCutoff.Reason.BEFORE_CUTOFF, null)
                } else {
                    SameDayExtremeCutoff.settle(
                        priors = dayRows.map { SameDayExtremeCutoff.Prior(value(it.values), it.fetchedAt, it.lastConfirmedAt) },
                        sent = sent,
                        cutoffMs = SameDayExtremeCutoff.cutoffMs(day.date, cutoff, zone),
                        nowMs = nowMs,
                    )
                }
            val highSettled = settle(SameDayExtremeCutoff.HIGH_CUTOFF, high) { it.highTemp }
            val lowSettled = settle(SameDayExtremeCutoff.LOW_CUTOFF, low) { it.lowTemp }
            val highToStore = highSettled.value
            val lowToStore = lowSettled.value ?: newestLowByDate[day.date].let {
                SameDayExtremeCutoff.keptTodayLow(isToday, it?.values?.lowTemp, it?.fetchedAt, nowMs)
            }
            val nativeHigh = day.nativeDailyHighTemp?.takeIf { it.isFinite() }
            // Keep nativeDailyHighTemp paired with highTemp across today's 17:00 cutoff: when
            // highTemp holds a pre-cutoff value, hold the pre-cutoff nativeDailyHighTemp too rather
            // than mixing it with a post-cutoff fetch.
            val nativeHighToStore = if (highSettled.held) {
                val cutoffMs = SameDayExtremeCutoff.cutoffMs(day.date, SameDayExtremeCutoff.HIGH_CUTOFF, zone)
                dayRows.filter { it.values.nativeDailyHighTemp != null && it.fetchedAt <= cutoffMs }
                    .maxByOrNull { it.fetchedAt }
                    ?.values?.nativeDailyHighTemp
            } else {
                nativeHigh
            }
            // A held sent value is kept: readers ignore hindcast*, and a past day with no pre-cutoff
            // forecast draws it as a dashed fallback (PastDayForecastOverlay).
            val hindcastHigh = high.takeIf { highSettled.held && it != highSettled.value }
            val hindcastLow = low.takeIf { lowSettled.held && it != lowSettled.value }
            val neighbourRows = dayRows.count { !it.exactKey }
            for ((name, settled, sent) in listOf(Triple("high", highSettled, high), Triple("low", lowSettled, low))) {
                val ageH = settled.priorAgeMs?.let { String.format(java.util.Locale.US, "%.1f", it / 3_600_000.0) }
                when {
                    settled.held && sent != null && sent != settled.value -> lines += Line(
                        "SNAPSHOT_SKIP_HINDCAST",
                        "date=${day.date} source=$sourceId froze=$name kept=${settled.value} sent=$sent " +
                            "reason=${settled.reason} prior_age_h=$ageH neighbour_rows=$neighbourRows",
                    )
                    settled.reason == SameDayExtremeCutoff.Reason.THIS_FETCH_FIRST && sent != null -> lines += Line(
                        "SNAPSHOT_HINDCAST_ACCEPTED",
                        "date=${day.date} source=$sourceId $name=${settled.value} prior_age_h=$ageH " +
                            "max_age_h=${HindcastGuard.MAX_PRIOR_AGE_HOURS} neighbour_rows=$neighbourRows",
                    )
                }
            }
            if (highToStore == null && lowToStore == null && hindcastHigh == null && hindcastLow == null) {
                return@mapNotNull null
            }
            val summary = DailyHourlySummaries.carryForward(day.summary, prior?.summary)
            // Daytime fetches on today (e.g. NWS/Google after 6–7am) no longer include today's
            // already-ended night ((today-1) 8pm → today 8am); keep the prior stored night chance.
            val providerNight = day.nighttimePrecipProbability
                ?: prior?.nighttimePrecipProbability?.takeIf { isToday }
            val periods = DailyPrecipPeriods.resolve(
                providerDay = day.daytimePrecipProbability,
                providerNight = providerNight,
                hourly = summary,
            )
            Row(
                day.date,
                Values(
                    highTemp = highToStore,
                    lowTemp = lowToStore,
                    condition = day.condition,
                    iconToken = day.iconToken,
                    precipProbability = day.precipProbability,
                    precipAmountMm = day.precipAmountMm,
                    daytimePrecipProbability = periods.day,
                    nighttimePrecipProbability = periods.night,
                    hindcastHighTemp = hindcastHigh,
                    hindcastLowTemp = hindcastLow,
                    summary = summary,
                    nativeDailyHighTemp = nativeHighToStore,
                ),
            )
        }

        val write = mutableListOf<Row>()
        val restamp = mutableListOf<K>()
        for (row in rows) {
            val existing = priorByDate[row.date]
            val new = row.values
            val strictlyBetter = existing != null &&
                ((existing.values.highTemp == null && new.highTemp != null) || (existing.values.lowTemp == null && new.lowTemp != null))
            val unchanged = existing != null && existing.values == new && !strictlyBetter
            val recentDuplicate = existing != null && nowMs - existing.fetchedAt in 0 until 60_000L
            if (unchanged && (!userRefresh || recentDuplicate)) {
                val old = existing!!.values
                lines += Line(
                    "SNAPSHOT_SKIP",
                    "date=${row.date} source=$sourceId " +
                        "existing_high=${old.highTemp} new_high=${new.highTemp} " +
                        "existing_low=${old.lowTemp} new_low=${new.lowTemp} " +
                        "existing_cond=${old.condition} new_cond=${new.condition} " +
                        "existing_precip=${old.precipProbability} new_precip=${new.precipProbability}",
                )
                restamp += existing.ref
            } else {
                if (existing != null && strictlyBetter) {
                    lines += Line(
                        "SNAPSHOT_UPGRADE",
                        "date=${row.date} source=$sourceId " +
                            "existing_high=${existing.values.highTemp} new_high=${new.highTemp} " +
                            "existing_low=${existing.values.lowTemp} new_low=${new.lowTemp}",
                    )
                }
                lines += Line("SNAPSHOT_SAVE", "date=${row.date} source=$sourceId" + if (unchanged && userRefresh) " user_refresh=true" else "")
                write += row
            }
        }
        if (sourceId == WeatherSource.NWS.id) {
            lines += Line(
                "NWS_BATCH_SAVE_SUMMARY",
                "batch=$lastConfirmedAt " +
                    "rawCount=${incoming.size} rawMaxDate=${incoming.maxOfOrNull { it.date }} " +
                    "filteredCount=${rows.size} filteredMaxDate=${rows.maxOfOrNull { it.date }} " +
                    "savedCount=${write.size} savedMaxDate=${write.maxOfOrNull { it.date }} " +
                    "terminal=${rows.maxByOrNull { it.date }?.let { "${it.date} high=${it.values.highTemp} low=${it.values.lowTemp}" }}",
            )
        }
        return Plan(write, restamp, lines)
    }
}
