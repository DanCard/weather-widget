package com.weatherwidget.data.remote

import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.shared.util.DailyForecastWrite
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

/**
 * Whether a Google fetch needs its `forecast/hours` pages at all.
 *
 * Every page is one billed request against `ForecastHoursQueriesPerDay`, a per-project daily quota
 * shared by every device: a full 192 h fetch is 8 pages, and 2026-11-27 spent the 100 by evening.
 * `forecast/days` (one request, all 10 days) is fetched first. When no day from today through the end
 * of the hourly horizon moved against the stored daily row, and the stored hours are recent and reach
 * the horizon, the stored hours stand and no hour page is requested: 2 calls instead of 10. The stored
 * hours that have not started are then confirmed (`HourlyForecast.confirmedAt`) so they do not fade.
 * User's design, 2026-11-28: page 1 is no longer fetched every time.
 * plans/261128-google-hour-pages-skip-when-daily-unchanged.md
 *
 * "Moved" needs tolerances, not equality: a fresh run nudges values every hour.
 */
object GoogleHourPaging {
    const val TEMP_TOLERANCE_F = 1f
    const val PRECIP_TOLERANCE_POINTS = 10

    /** The stored hours are downloaded again at least this often, however still the daily forecast is. */
    const val MAX_TAIL_AGE_MS = 24 * 3_600_000L

    /**
     * The stored hours must reach this close to the requested horizon to count as covering it. They end
     * one horizon after the *previous* full download, so they are short by the time since then; the same
     * 24 h as [MAX_TAIL_AGE_MS]: hours not too old are never more than that short.
     */
    private const val HORIZON_SLACK_MS = MAX_TAIL_AGE_MS

    data class Decision(val fetchHours: Boolean, val reason: String)

    /**
     * @param days this reply's daily rows, lows filed from [stored] the way a skip would save them.
     * @param storedDays the newest stored daily row per day at the site.
     * @param stored this source's stored hourly rows at the site (any `fetchedAt`).
     * @param horizonEndMs the end of the requested horizon (now + requested hours).
     */
    fun decide(
        days: List<DailyForecast>,
        storedDays: Map<LocalDate, DailyForecastWrite.Values>,
        stored: List<HourlyForecast>,
        nowMs: Long,
        horizonEndMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Decision {
        if (days.isEmpty()) return Decision(true, "no_days")
        val ahead = stored.filter { it.dateTime > nowMs }
        if (ahead.isEmpty()) return Decision(true, "no_cache")
        val tailEnd = ahead.maxOf { it.dateTime }
        if (tailEnd < horizonEndMs - HORIZON_SLACK_MS) return Decision(true, "tail_short tailEnd=$tailEnd")
        // The newest download among the stored hours marks the last fetch that covered them.
        val tailFetchedAt = ahead.maxOf { it.fetchedAt }
        val tailAgeMin = (nowMs - tailFetchedAt) / 60_000L
        if (nowMs - tailFetchedAt > MAX_TAIL_AGE_MS) return Decision(true, "tail_old tailAgeMin=$tailAgeMin")

        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val lastDay = Instant.ofEpochMilli(horizonEndMs).atZone(zone).toLocalDate()
        val compared = days.mapNotNull { day -> runCatching { LocalDate.parse(day.date) }.getOrNull()?.let { it to day } }
            .filter { (date, _) -> !date.isBefore(today) && !date.isAfter(lastDay) }
        if (compared.isEmpty()) return Decision(true, "no_days")
        val changed = compared.filter { (date, day) -> dailyChanged(day, storedDays[date]) }.map { it.first }
        if (changed.isNotEmpty()) {
            val offsets = changed.joinToString(",") { (it.toEpochDay() - today.toEpochDay()).toString() }
            return Decision(true, "daily_changed days=$offsets tailAgeMin=$tailAgeMin")
        }
        return Decision(false, "unchanged days=${compared.size} tailAgeMin=$tailAgeMin")
    }

    /**
     * True when [fresh] differs from [stored]: no stored row; high or low ≥ [TEMP_TOLERANCE_F]; day or
     * night rain chance ≥ [PRECIP_TOLERANCE_POINTS]; a different condition (user, 2026-11-28). A value
     * this reply does not send cannot have moved; one it sends where the stored row has none has.
     */
    fun dailyChanged(fresh: DailyForecast, stored: DailyForecastWrite.Values?): Boolean {
        stored ?: return true
        fun moved(new: Float?, old: Float?) = new != null && (old == null || abs(new - old) >= TEMP_TOLERANCE_F)
        fun moved(new: Int?, old: Int?) = new != null && (old == null || abs(new - old) >= PRECIP_TOLERANCE_POINTS)
        return moved(fresh.highTemp, stored.highTemp) ||
            moved(fresh.lowTemp, stored.lowTemp) ||
            moved(fresh.daytimePrecipProbability, stored.daytimePrecipProbability) ||
            moved(fresh.nighttimePrecipProbability, stored.nighttimePrecipProbability) ||
            fresh.condition != stored.condition
    }
}
