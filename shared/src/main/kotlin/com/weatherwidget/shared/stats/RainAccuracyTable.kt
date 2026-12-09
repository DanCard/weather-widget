package com.weatherwidget.shared.stats

import com.weatherwidget.data.model.WeatherSource

/**
 * Shared model and content-sized column layout for Forecast Comparison's "Rain amount" accuracy
 * table (both platforms: Android `ForecastComparisonActivity` and desktop `ForecastComparisonWindow`).
 *
 * Mirrors [TemperatureAccuracyTable]:
 * - Shares [TemperatureAccuracyTable.TABLE_FONT_SP] and [TemperatureAccuracyTable.LEGEND_FONT_SP].
 * - Source column is start-aligned; numeric columns are end-aligned with spare width shared evenly
 *   as inter-column gaps.
 * - Bias uses `predicted − measured` (`+` = too wet, `−` = too dry), matching the Temperature
 *   table's `forecast − actual` sign convention directly above it.
 *
 * See `plans/261208-rain-accuracy-table-and-larger-accuracy-fonts.md`.
 */
object RainAccuracyTable {

    /** The 6 columns in display order. */
    enum class Column {
        RANK,
        SOURCE,
        ERR,
        BIAS,
        HIT,
        DAYS,
    }

    /** One source's rain-amount row in ranked order (from [RainAccuracySummary.scoreLines]). */
    data class Row(
        val source: WeatherSource,
        val line: RainAccuracySummary.ScoreLine,
    )

    /** Formatted cell strings for one row; blank strings render as "—". */
    data class Cells(
        val rank: String,
        val source: String,
        val err: String,
        val bias: String,
        val hit: String,
        val days: String,
    ) {
        fun values(): List<String> =
            listOf(rank, source, err, bias, hit, days).map { it.ifEmpty { "—" } }
    }

    /** Builds the ranked rows from [report]; empty when no source has a scored day yet. */
    fun rows(report: RainAccuracyReport): List<Row> =
        RainAccuracySummary.scoreLines(report).map { line ->
            val source = when (line) {
                is RainAccuracySummary.ScoreLine.Ranked -> line.score.source
                is RainAccuracySummary.ScoreLine.TooFewRainDays -> line.score.source
                is RainAccuracySummary.ScoreLine.NoScoredDays -> line.source
            }
            Row(source = source, line = line)
        }

    /** Formats one [Row] into display [Cells]. */
    fun cells(row: Row): Cells = when (val line = row.line) {
        is RainAccuracySummary.ScoreLine.Ranked -> {
            val s = line.score
            val biasMm = s.biasMm ?: 0f
            val biasText = when (RainAccuracySummary.lean(biasMm)) {
                RainAccuracySummary.Lean.EVEN -> "0"
                RainAccuracySummary.Lean.WET, RainAccuracySummary.Lean.DRY -> RainAccuracySummary.signedAmount(biasMm)
            }
            Cells(
                rank = line.rank.toString(),
                source = row.source.shortDisplayName,
                err = s.meanAbsErrorMm?.let(RainAccuracySummary::amount).orEmpty(),
                bias = biasText,
                hit = s.hitRate?.let(RainAccuracySummary::percent).orEmpty(),
                days = s.rainDays.toString(),
            )
        }
        is RainAccuracySummary.ScoreLine.TooFewRainDays -> Cells(
            rank = "",
            source = row.source.shortDisplayName,
            err = "",
            bias = "",
            hit = line.score.hitRate?.let(RainAccuracySummary::percent).orEmpty(),
            days = line.score.rainDays.toString(),
        )
        is RainAccuracySummary.ScoreLine.NoScoredDays -> Cells(
            rank = "",
            source = row.source.shortDisplayName,
            err = "",
            bias = "",
            hit = "",
            days = "",
        )
    }

    /** Sized columns summing to the table width. */
    data class Layout(val widths: List<Float>)

    /**
     * Sizes all 6 columns to their widest header or bold cell, distributing remaining width evenly
     * across the 5 inter-column gaps. Column 0 (`#`) and column 1 (`Source`) are start-aligned;
     * columns 2..5 (`±Err`, `Bias`, `Hit`, `Days`) are end-aligned.
     */
    fun layout(
        tableWidth: Float,
        headers: List<String>,
        cells: List<Cells>,
        measure: (text: String, bold: Boolean) -> Float,
    ): Layout {
        require(headers.size == Column.entries.size) {
            "Expected ${Column.entries.size} headers, got ${headers.size}"
        }
        val rows = cells.map { it.values() }
        val content = Column.entries.indices.map { col ->
            maxOf(measure(headers[col], false), rows.maxOfOrNull { measure(it[col], true) } ?: 0f)
        }
        val totalContent = content.sum()
        val slack = tableWidth - totalContent
        val widths = when {
            slack >= 0f -> {
                // Keep `#` snug next to `Source` (capped at half a column width of `#` or 1/5 of slack),
                // and spread the rest evenly as leading gaps on the 4 end-aligned numeric columns.
                val rankGap = minOf(slack / (Column.entries.size - 1), content[0] * 0.75f)
                val numericGap = (slack - rankGap) / (Column.entries.size - 2)
                content.mapIndexed { i, w ->
                    when (i) {
                        0 -> w + rankGap
                        1 -> w
                        else -> w + numericGap
                    }
                }
            }
            totalContent > 0f -> content.map { it * tableWidth / totalContent }
            else -> List(Column.entries.size) { tableWidth / Column.entries.size }
        }
        return Layout(widths = widths)
    }
}
