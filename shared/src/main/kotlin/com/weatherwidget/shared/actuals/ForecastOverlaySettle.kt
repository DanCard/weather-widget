package com.weatherwidget.shared.actuals

import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.HindcastGuard
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.stats.AccuracyBreakdown
import com.weatherwidget.shared.util.SameDayExtremeCutoff
import java.time.LocalDate
import java.time.ZoneId

/**
 * A past day's forecast overlay (the right/yellow bar of the triple bar) is the last forecast
 * fetched at least 5 hours before the solar typical extreme — matching [AccuracyBreakdown]:
 * - **high:** newest valid forecast fetched at or before 5 h before the solar afternoon peak
 *   (`sunrise + 0.70 × daylight`; fallback 10:00 local), capped at `computedHighAt` if an
 *   early-morning high happened earlier;
 * - **low:** newest valid forecast fetched at or before 5 h before local `sunrise` (fallback 02:00 local).
 *
 * If the newest pre-cutoff forecast is missing or stale (last confirmed more than [MAX_PRIOR_AGE_MS]
 * = 8 h before the cutoff), the **earliest** valid pre-extreme forecast after the cutoff stands in
 * instead; if none exists, the stale pre-cutoff forecast stands rather than a post-extreme hindcast.
 *
 * The two values may come from different fetches; that is the rule, not a mixing defect. Today is
 * not settled (today's bar stays up-to-the-minute via [SameDayExtremeCutoff]); the live freeze in
 * [DailyHistoryMaintenance.planSnapshotDisplayedRainChance] keeps it current until midnight.
 * See plans/261210-6h-prior-historical-forecasts.md and plans/261213-solar-5h-prior-cutoffs-and-audit.md.
 */
object ForecastOverlaySettle {
    /**
     * An extreme counts as reached the first time the blended actual line comes within this of the
     * day's max (min), so a flat afternoon does not keep the forecast open after the heat has
     * effectively peaked.
     */
    const val EXTREME_REACHED_TOLERANCE_F = 0.5f

    /**
     * Maximum age before the 5 h cutoff (by `lastConfirmedAt`, clamped at the cutoff) before a
     * pre-cutoff forecast is considered stale and yields to the earliest post-cutoff pre-extreme
     * forecast. Matches [HindcastGuard.hourlyMaxPriorAgeMs] (8 h).
     */
    const val MAX_PRIOR_AGE_MS: Long = HindcastGuard.hourlyMaxPriorAgeMs

    /** Epoch ms of the first point within [EXTREME_REACHED_TOLERANCE_F] of [target]; null if none. */
    fun <T> firstReachedAt(
        points: List<T>,
        timeOf: (T) -> Long,
        valueOf: (T) -> Float,
        target: Float,
        isHigh: Boolean,
    ): Long? = points
        .filter {
            val v = valueOf(it)
            if (isHigh) v >= target - EXTREME_REACHED_TOLERANCE_F else v <= target + EXTREME_REACHED_TOLERANCE_F
        }
        .minOfOrNull(timeOf)

    /**
     * A forecast value usable for one side of the overlay. Per field, not per row: NWS drops the low
     * from later batches once it has passed, so requiring both would push the high pick back before
     * dawn. Climate normals, generic gap fill and degenerate high==low rows never qualify.
     */
    private fun usable(row: DailyHistoryMaintenance.ForecastHistoryRow, value: Float?): Boolean =
        value != null &&
            !row.isClimateNormal &&
            row.source != WeatherSource.GENERIC_GAP.id &&
            !(row.highTemp != null && row.lowTemp != null && row.highTemp == row.lowTemp)

    data class Settled(
        val row: DailyHistory,
        val highFetchedAt: Long?,
        val lowFetchedAt: Long?,
    )

    /**
     * Picks one side for [cutoffMs] with the 8-hour staleness rule and [extremeLimitMs] ceiling:
     * 1. newest row with `fetchedAt <= cutoffMs`, if confirmed within [maxPriorAgeMs] of [cutoffMs];
     * 2. else earliest row with `fetchedAt` in `(cutoffMs, extremeLimitMs]`;
     * 3. else the stale pre-cutoff row (never a post-extreme hindcast).
     */
    internal fun <T> pickSide(
        usableRows: List<T>,
        cutoffMs: Long,
        extremeLimitMs: Long,
        fetchedAt: (T) -> Long,
        lastConfirmedAt: (T) -> Long = fetchedAt,
        maxPriorAgeMs: Long = MAX_PRIOR_AGE_MS,
    ): T? {
        val bestPre = usableRows.filter { fetchedAt(it) <= cutoffMs }.maxByOrNull(fetchedAt)
        val preAgeMs = bestPre?.let {
            val confirmed = minOf(maxOf(lastConfirmedAt(it), fetchedAt(it)), cutoffMs)
            cutoffMs - confirmed
        }
        if (bestPre != null && preAgeMs != null && preAgeMs <= maxPriorAgeMs) {
            return bestPre
        }
        val earliestAfter = usableRows
            .filter { val t = fetchedAt(it); t > cutoffMs && t <= extremeLimitMs }
            .minByOrNull(fetchedAt)
        return earliestAfter ?: bestPre
    }

    /**
     * The settled overlay for one past [history] row, or null when nothing changes. Only forecasts
     * for the same date, source and site are candidates. A side with no qualifying forecast keeps
     * its existing value — a frozen value is never erased.
     */
    fun settle(
        history: DailyHistory,
        forecasts: List<DailyHistoryMaintenance.ForecastHistoryRow>,
        todayMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Settled? {
        if (history.date >= todayMs) return null
        val candidates = forecasts.filter {
            it.dateMs == history.date &&
                it.source == history.source &&
                LocationMatch.sameSite(it.locationLat, it.locationLon, history.locationLat, history.locationLon)
        }
        if (candidates.isEmpty()) return null

        val date = LocalDate.ofEpochDay(history.date / AccuracyBreakdown.MS_IN_A_DAY)
        val baseHighCutoff = AccuracyBreakdown.highCutoffMs(date, zone, history.locationLat, history.locationLon)
        val highCutoff = history.computedHighAt?.let { minOf(it, baseHighCutoff) } ?: baseHighCutoff
        val highExtremeLimit = history.computedHighAt
            ?: SameDayExtremeCutoff.cutoffMs(date, SameDayExtremeCutoff.HIGH_CUTOFF, zone)

        val lowCutoff = AccuracyBreakdown.lowCutoffMs(date, zone, history.locationLat, history.locationLon)
        val lowExtremeLimit = history.computedLowAt
            ?: SameDayExtremeCutoff.cutoffMs(date, SameDayExtremeCutoff.LOW_CUTOFF, zone)

        val highRow = pickSide(
            usableRows = candidates.filter { usable(it, it.highTemp) },
            cutoffMs = highCutoff,
            extremeLimitMs = highExtremeLimit,
            fetchedAt = { it.fetchedAt },
            lastConfirmedAt = { it.lastConfirmedAt },
        )
        val lowRow = pickSide(
            usableRows = candidates.filter { usable(it, it.lowTemp) },
            cutoffMs = lowCutoff,
            extremeLimitMs = lowExtremeLimit,
            fetchedAt = { it.fetchedAt },
            lastConfirmedAt = { it.lastConfirmedAt },
        )
        val updated = history.copy(
            forecastHighTemp = highRow?.highTemp ?: history.forecastHighTemp,
            forecastLowTemp = lowRow?.lowTemp ?: history.forecastLowTemp,
            nativeDailyHighTemp = if (highRow != null) highRow.nativeDailyHighTemp else history.nativeDailyHighTemp,
            lastWriter = DailyHistoryWriter.FORECAST_FREEZE.storedValue,
        )
        if (updated.forecastHighTemp == history.forecastHighTemp &&
            updated.forecastLowTemp == history.forecastLowTemp &&
            updated.nativeDailyHighTemp == history.nativeDailyHighTemp
        ) {
            return null
        }
        return Settled(updated, highRow?.fetchedAt, lowRow?.fetchedAt)
    }
}
