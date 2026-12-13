package com.weatherwidget.data.model

/**
 * Which of an hour's forecast rows stands for that hour — the one rule shared by
 * [HourlyForecastStitcher], `DailyNoonCloudCover`, `CurrentTemperatureResolver`, and
 * `HistorySnapshotRetention` (which must keep every row this can read).
 *
 * - **Hour not yet started** (`hourMs >= nowMs`): the newest fetch, so the forecast keeps updating.
 * - **Hour started**, with `cutoffMs = hourMs - leadMs` and `T` = [HindcastGuard.hourlyMaxPriorAgeMs] (8 h):
 *   1. the newest fetch at or before `cutoffMs`, if it is at most `T` older than `cutoffMs`;
 *   2. otherwise (no prior, or only a stale one) the **earliest** fetch after `cutoffMs` — the
 *      closest thing to a prediction, and it stays put as later fetches arrive;
 *   3. otherwise (only a stale prior) that prior.
 *
 * Historical days (`date < today`) and today's completed hours past their typical extreme settle
 * times (`09:00` for `00:00–08:00`, `17:00` for remaining completed hours) use
 * `leadMs = [HISTORICAL_LEAD_MS]` (5 h prior) in [HourlyForecastStitcher] so past/settled hourly
 * graphs do not show late same-day updates; today's active/cheat hours and current clock hour stay
 * at `leadMs = 0` (`plans/261210-6h-prior-historical-forecasts.md`,
 * `plans/261212-cheat-forecast-hourly-revert-and-strict-comparison.md`,
 * `plans/261213-solar-5h-prior-cutoffs-and-audit.md`).
 *
 * "Made at" is the provider's issuance time when known (NWS `updateTime`), else the fetch time
 * (plans/261114-nws-issuance-time-prior.md): a 03:10 fetch of a 02:30 issuance is a prior for 3 am.
 *
 * Synthesized rows (`fetchedAt = 0`) are pre-hour but always stale, so they lose to any later fetch.
 * Sorts are stable, so on a `fetchedAt` tie the row listed first wins (the stitcher lists live rows
 * first).
 */
object SettledForecastPick {

    /** Lead time required for historical-day and settled-today hourly forecasts (5 h before each hour). */
    const val HISTORICAL_LEAD_HOURS = 5L
    const val HISTORICAL_LEAD_MS = HISTORICAL_LEAD_HOURS * 3_600_000L

    fun <T> pick(
        rows: List<T>,
        hourMs: Long,
        nowMs: Long,
        maxPriorAgeMs: Long = HindcastGuard.hourlyMaxPriorAgeMs,
        leadMs: Long = 0L,
        fetchedAt: (T) -> Long,
    ): T? = backfillOrder(rows, hourMs, nowMs, maxPriorAgeMs, leadMs, fetchedAt).firstOrNull()

    /**
     * Every row the rule may read for this hour, best first: [pick] is the head, and a null field on
     * it borrows from the first row below that carries one. NWS near-term hours carry no skyCover,
     * so the fill comes from the nearest-in-time fetch rather than whatever row the query happened
     * to list first. For a started hour: the chosen side first (pre-cutoff newest-first or
     * post-cutoff earliest-first), then the other side in its own order.
     */
    fun <T> backfillOrder(
        rows: List<T>,
        hourMs: Long,
        nowMs: Long,
        maxPriorAgeMs: Long = HindcastGuard.hourlyMaxPriorAgeMs,
        leadMs: Long = 0L,
        fetchedAt: (T) -> Long,
    ): List<T> {
        if (hourMs >= nowMs) return rows.sortedByDescending(fetchedAt)
        val cutoffMs = hourMs - leadMs
        val pre = rows.filter { fetchedAt(it) <= cutoffMs }.sortedByDescending(fetchedAt)
        val post = rows.filter { fetchedAt(it) > cutoffMs }.sortedBy(fetchedAt)
        val freshPrior = pre.firstOrNull()?.let { cutoffMs - fetchedAt(it) <= maxPriorAgeMs } == true
        return if (freshPrior || post.isEmpty()) pre + post else post + pre
    }

    /** Rows compete on [HourlyForecast.madeAt]: the issuance when the provider sends one (NWS), else the fetch. */
    fun pick(
        rows: List<HourlyForecast>,
        hourMs: Long,
        nowMs: Long,
        leadMs: Long = 0L,
    ): HourlyForecast? = pick(rows, hourMs, nowMs, leadMs = leadMs) { it.madeAt }

    fun backfillOrder(
        rows: List<HourlyForecast>,
        hourMs: Long,
        nowMs: Long,
        leadMs: Long = 0L,
    ): List<HourlyForecast> = backfillOrder(rows, hourMs, nowMs, leadMs = leadMs) { it.madeAt }
}
