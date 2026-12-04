package com.weatherwidget.shared.daily

import com.weatherwidget.data.model.DailyForecastSnapshot
import com.weatherwidget.shared.util.PriorDayForecast
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Compact provenance for a daily column's left ("yesterday's forecast") bar, shared by Android
 * (`DailyViewLogic`, `DailyRenderLogger`) and desktop (`DesktopDailyForecastModel`).
 *
 * Per-render details go to logcat / desktop console; [persistMessage] is persisted to `app_logs`
 * under [LOG_TAG] only on state changes via [PriorBarChangeLog] (mirroring `HeaderFitChangeLog`).
 */
object PriorBarDiag {

    const val LOG_TAG = "DAILY_PRIOR_BARS"

    private val STAMP_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd'T'HH:mm", Locale.US)

    /**
     * [diag] is the human-readable text (including the current `cutoff=` when a future bar is
     * missing). [signature] captures only structural state and fetch stamps — explicitly excluding
     * the ticking `cutoff=` clock — so [PriorBarChangeLog] does not re-persist on every 2-min tick.
     */
    data class Entry(
        val diag: String,
        val signature: String,
    )

    /** Projection of one visible column for [summary], [signature], and [persistMessage]. */
    data class Row(
        val date: LocalDate,
        val daysFromToday: Int,
        val isPast: Boolean,
        val isToday: Boolean,
        val isClimateOrGap: Boolean,
        val priorDrawn: Boolean,
        val isDashed: Boolean,
        val diag: String? = null,
        val signature: String? = null,
    )

    fun formatPast(
        pastPrior: PriorDayForecast.Past?,
        frozenHigh: Float?,
        frozenLow: Float?,
        candidateCount: Int,
    ): Entry {
        if (pastPrior == null) {
            return if (candidateCount == 0) {
                Entry("none(no_rows)", "missing(no_rows)")
            } else {
                Entry("none(incomplete,rows=$candidateCount)", "missing(incomplete)")
            }
        }
        val mode = when {
            pastPrior.isFallback -> "dashed,fallback"
            frozenHigh != null && frozenLow != null -> "frozen"
            else -> "live"
        }
        return Entry("${fmtTemp(pastPrior.high)}/${fmtTemp(pastPrior.low)}($mode)", mode)
    }

    fun formatToday(
        pick: PriorDayForecast.Pick<DailyForecastSnapshot>,
        isStale: Boolean,
        zone: ZoneId,
    ): Entry {
        val h = pick.highRow
        val l = pick.lowRow
        val hVal = h?.highTemp
        val lVal = l?.lowTemp
        if (hVal == null || lVal == null) {
            return Entry(
                diag = "none(hi=${hVal?.let(::fmtTemp) ?: "null"},lo=${lVal?.let(::fmtTemp) ?: "null"})",
                signature = "missing(hi=${hVal != null},lo=${lVal != null})",
            )
        }
        val style = if (isStale) "dashed" else "solid"
        val stamps = formatFetchStamps(h.fetchedAt, l.fetchedAt, zone)
        return Entry("${fmtTemp(hVal)}/${fmtTemp(lVal)}($style,$stamps)", "$style($stamps)")
    }

    fun formatFuture(
        showFuturePriorBar: Boolean,
        isClimateOrGap: Boolean,
        pick: PriorDayForecast.Pick<DailyForecastSnapshot>?,
        isStale: Boolean,
        candidates: List<DailyForecastSnapshot>,
        nowMs: Long,
        zone: ZoneId,
    ): Entry {
        if (!showFuturePriorBar) return Entry("off", "off")
        if (isClimateOrGap) return Entry("climate", "climate")
        val h = pick?.highRow
        val l = pick?.lowRow
        val hVal = h?.highTemp
        val lVal = l?.lowTemp
        if (hVal != null && lVal != null) {
            val style = if (isStale) "dashed" else "solid"
            val stamps = formatFetchStamps(h.fetchedAt, l.fetchedAt, zone)
            return Entry("${fmtTemp(hVal)}/${fmtTemp(lVal)}($style,$stamps)", "$style($stamps)")
        }
        val cutoffMs = PriorDayForecast.futureCutoffMs(nowMs)
        val earliestMs = candidates.minOfOrNull { it.fetchedAt }
        return when {
            earliestMs == null -> Entry("none(no_rows)", "missing(no_rows)")
            earliestMs >= cutoffMs -> {
                val earliest = fmtStamp(earliestMs, zone)
                Entry(
                    diag = "none(earliest=$earliest>cutoff=${fmtStamp(cutoffMs, zone)})",
                    signature = "missing(earliest=$earliest)",
                )
            }
            else -> Entry(
                diag = "none(missing_side,cutoff=${fmtStamp(cutoffMs, zone)})",
                signature = "missing(missing_side)",
            )
        }
    }

    /**
     * Single-field rollup for `DAILY_RENDER` / desktop console logs, matching `cloud=X/Y cloudMissing=...`:
     * e.g. `prior=5/7(dashed=3,missing=2026-12-07(d3),2026-12-08(d4))`.
     */
    fun summary(rows: List<Row>, showFuturePriorBar: Boolean): String {
        val eligible = rows.filter { isEligible(it, showFuturePriorBar) }
        val drawn = eligible.count { it.priorDrawn }
        val dashed = eligible.count { it.priorDrawn && it.isDashed }
        val missing = eligible.filter { !it.priorDrawn }.map { "${it.date}(d${it.daysFromToday})" }
        val details = buildList {
            if (dashed > 0) add("dashed=$dashed")
            if (missing.isNotEmpty()) add("missing=${missing.joinToString(",")}")
        }
        return if (details.isEmpty()) {
            "prior=$drawn/${eligible.size}"
        } else {
            "prior=$drawn/${eligible.size}(${details.joinToString(",")})"
        }
    }

    /** Stable change-detection signature across all visible columns (no ticking `cutoff=` clock). */
    fun signature(rows: List<Row>, showFuturePriorBar: Boolean): String =
        "future=$showFuturePriorBar " + rows.joinToString(",") { row ->
            val colSig = row.signature ?: fallbackColumnSignature(row, showFuturePriorBar)
            "${row.date}:$colSig"
        }

    /**
     * Compact `DAILY_PRIOR_BARS` `app_logs` payload: includes [summary], and appends `nonSolid=[...]`
     * only when at least one eligible column is dashed or missing.
     */
    fun persistMessage(
        scopeLabel: String,
        sourceId: String,
        rows: List<Row>,
        showFuturePriorBar: Boolean,
    ): String {
        val rollup = summary(rows, showFuturePriorBar)
        val nonSolid = rows
            .filter { isEligible(it, showFuturePriorBar) && (!it.priorDrawn || it.isDashed) }
            .map { row ->
                val detail = row.diag ?: if (row.priorDrawn) "dashed" else "missing"
                "${row.date}:$detail"
            }
        return if (nonSolid.isEmpty()) {
            "$scopeLabel source=$sourceId $rollup"
        } else {
            "$scopeLabel source=$sourceId $rollup nonSolid=[${nonSolid.joinToString(", ")}]"
        }
    }

    private fun isEligible(row: Row, showFuturePriorBar: Boolean): Boolean =
        row.isPast || row.isToday || (showFuturePriorBar && !row.isClimateOrGap)

    private fun fallbackColumnSignature(row: Row, showFuturePriorBar: Boolean): String = when {
        !row.isPast && !row.isToday && !showFuturePriorBar -> "off"
        !row.isPast && !row.isToday && row.isClimateOrGap -> "climate"
        !row.priorDrawn -> "missing"
        row.isDashed -> "dashed"
        else -> "solid"
    }

    private fun formatFetchStamps(highFetchedAt: Long, lowFetchedAt: Long, zone: ZoneId): String =
        if (highFetchedAt == lowFetchedAt) {
            "at=${fmtStamp(highFetchedAt, zone)}"
        } else {
            "hi=${fmtStamp(highFetchedAt, zone)},lo=${fmtStamp(lowFetchedAt, zone)}"
        }

    private fun fmtStamp(epochMs: Long, zone: ZoneId): String =
        STAMP_FMT.format(Instant.ofEpochMilli(epochMs).atZone(zone))

    private fun fmtTemp(t: Float): String = String.format(Locale.US, "%.1f", t)
}
