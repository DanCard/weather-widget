package com.weatherwidget.shared.stats

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.DaySourceComparison
import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.shared.util.TempUtils
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * Shared model and content-sized column layout for Forecast Comparison's "Temperature" accuracy
 * table (both platforms: Android `ForecastComparisonActivity` and desktop `ForecastComparisonWindow`).
 *
 * Mirrors [DaySourceComparison]'s layout pattern:
 * - Source column is start-aligned; numeric columns are end-aligned with spare width shared evenly
 *   as inter-column gaps.
 * - `High` and `Low` group labels span their respective `±Err` + `Bias` column pairs, starting at
 *   the first column's text edge so the hairline stays clear of the preceding column.
 * - Bias uses `forecast − actual` (`+` = ran warm, `−` = ran cool), matching the "All sources"
 *   `Bias` column on the same screen.
 *
 * See `plans/261208-temperature-accuracy-table-and-6h-prior.md`.
 */
object TemperatureAccuracyTable {

    /** Smallest space (dp) between two columns' text. */
    const val MIN_COLUMN_GAP_DP = DaySourceComparison.MIN_COLUMN_GAP_DP

    /** Shared text sizes (sp) for both Android and desktop accuracy tables and legends. */
    const val TABLE_FONT_SP = 16f
    const val LEGEND_FONT_SP = 14f

    /** The 7 columns in display order. */
    enum class Column {
        SOURCE,
        HIGH_ERR,
        HIGH_BIAS,
        LOW_ERR,
        LOW_BIAS,
        WITHIN_LIMIT,
        DAYS,
    }

    /** One source's 30-day temperature accuracy row. */
    data class Row(
        val source: WeatherSource,
        val stats: AccuracyPure.AccuracyStatistics?,
    ) {
        val hasData: Boolean get() = stats != null && stats.totalForecasts > 0
    }

    /** Formatted cell strings for one row; blank strings render as "—". */
    data class Cells(
        val source: String,
        val highErr: String,
        val highBias: String,
        val lowErr: String,
        val lowBias: String,
        val withinLimit: String,
        val days: String,
    ) {
        fun values(): List<String> =
            listOf(source, highErr, highBias, lowErr, lowBias, withinLimit, days).map { it.ifEmpty { "—" } }
    }

    /** True when at least one row has scored forecasts. */
    fun hasAnyData(rows: List<Row>): Boolean = rows.any { it.hasData }

    /** Threshold text for the within-limit column and legend ("3°" in °F, "1.7°" in °C). */
    fun withinLimitDeg(useCelsius: Boolean): String = if (useCelsius) "1.7°" else "3°"

    /** Compact column header for the within-limit column ("≤3°" in °F, "≤1.7°" in °C). */
    fun withinLimitHeader(useCelsius: Boolean): String = "≤${withinLimitDeg(useCelsius)}"

    /**
     * Localized (highCutoff, lowCutoff) clock strings for the legend and Today warning banner
     * (e.g. "9:51am", "2:15am" or fallback "10am", "2am", or the locale's 24h short time).
     */
    fun cutoffTimeLabels(
        use24HourClock: Boolean = DailyRainLabels.localeUses24HourClock(),
        locale: Locale = Locale.getDefault(),
        date: LocalDate = LocalDate.now(),
        lat: Double? = null,
        lon: Double? = null,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Pair<String, String> =
        DailyRainLabels.formatClockTime(AccuracyBreakdown.highCutoffLocalTime(date, zone, lat, lon), use24HourClock, locale) to
            DailyRainLabels.formatClockTime(AccuracyBreakdown.lowCutoffLocalTime(date, zone, lat, lon), use24HourClock, locale)

    /** One hour after [AccuracyBreakdown.highCutoffLocalTime] for the legend example (e.g. "10:51am" / "11am"). */
    fun afterHighCutoffLabel(
        use24HourClock: Boolean = DailyRainLabels.localeUses24HourClock(),
        locale: Locale = Locale.getDefault(),
        date: LocalDate = LocalDate.now(),
        lat: Double? = null,
        lon: Double? = null,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String =
        DailyRainLabels.formatClockTime(
            AccuracyBreakdown.highCutoffLocalTime(date, zone, lat, lon).plusHours(1),
            use24HourClock,
            locale,
        )

    /** Formats one [Row] into display [Cells]. */
    fun cells(row: Row, useCelsius: Boolean): Cells {
        val stats = row.stats?.takeIf { it.totalForecasts > 0 }
            ?: return Cells(
                source = row.source.shortDisplayName,
                highErr = "",
                highBias = "",
                lowErr = "",
                lowBias = "",
                withinLimit = "",
                days = "",
            )
        // Stored bias is actual − forecast; flip to forecast − actual (+ = ran warm) to match
        // the "All sources" Bias column on the same screen.
        return Cells(
            source = row.source.shortDisplayName,
            highErr = formatError(stats.avgHighError, useCelsius),
            highBias = DaySourceComparison.formatBias(-stats.highBias, useCelsius),
            lowErr = formatError(stats.avgLowError, useCelsius),
            lowBias = DaySourceComparison.formatBias(-stats.lowBias, useCelsius),
            withinLimit = String.format(Locale.getDefault(), "%.0f%%", stats.percentWithin3Degrees),
            days = stats.totalForecasts.toString(),
        )
    }

    private fun formatError(errorF: Double, useCelsius: Boolean): String =
        String.format(Locale.getDefault(), "%.1f°", TempUtils.displayDelta(errorF, useCelsius))

    /**
     * Sized columns for both platforms: [widths] sum to the table width; [contentWidths] hold each
     * column's measured text width so group headers can exclude the leading gap.
     */
    data class Layout(
        val widths: List<Float>,
        val contentWidths: List<Float>,
    ) {
        /** (start, width) for the "High" group label spanning [Column.HIGH_ERR]..[Column.HIGH_BIAS]. */
        fun highGroupBounds(): Pair<Float, Float> =
            groupBounds(Column.HIGH_ERR.ordinal, Column.HIGH_BIAS.ordinal)

        /** (start, width) for the "Low" group label spanning [Column.LOW_ERR]..[Column.LOW_BIAS]. */
        fun lowGroupBounds(): Pair<Float, Float> =
            groupBounds(Column.LOW_ERR.ordinal, Column.LOW_BIAS.ordinal)

        private fun groupBounds(firstCol: Int, lastCol: Int): Pair<Float, Float> {
            val gap = (widths[firstCol] - contentWidths[firstCol]).coerceAtLeast(0f)
            val start = widths.take(firstCol).sum() + gap
            val width = widths.subList(firstCol, lastCol + 1).sum() - gap
            return start to width.coerceAtLeast(0f)
        }
    }

    /**
     * Sizes all 7 columns to their widest header or cell (measured bold so switching viewed source
     * never re-lays out), distributing remaining width evenly across the 6 inter-column gaps.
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
        val gaps = Column.entries.size - 1
        val totalContent = content.sum()
        val slack = tableWidth - totalContent
        val widths = when {
            slack >= 0f -> content.mapIndexed { i, w -> if (i == 0) w else w + slack / gaps }
            totalContent > 0f -> content.map { it * tableWidth / totalContent }
            else -> List(Column.entries.size) { tableWidth / Column.entries.size }
        }
        return Layout(widths = widths, contentWidths = content)
    }
}
