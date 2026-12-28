package com.weatherwidget.shared.graph

import com.weatherwidget.shared.stats.TemperatureAccuracyTable
import com.weatherwidget.shared.util.DailyRainLabels
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

/**
 * Shared formatting, visual style constants, and content-sized column layout for Forecast
 * Comparison's "Upcoming rainfall" multi-day card (Android `ForecastComparisonActivity` and desktop
 * `ForecastComparisonWindow`).
 *
 * Mirrors `RainAccuracyTable` and `TemperatureAccuracyTable`: one model and one layout rule on both
 * platforms so widths, labels, bar ratios, and colors stay identical.
 */
object UpcomingRainfallTable {

    const val TABLE_FONT_SP: Float = TemperatureAccuracyTable.TABLE_FONT_SP
    const val LEGEND_FONT_SP: Float = TemperatureAccuracyTable.LEGEND_FONT_SP

    const val BAR_HEIGHT_DP: Float = 10f
    const val MIN_BAR_WIDTH_DP: Float = 44f
    const val MAX_BAR_WIDTH_DP: Float = 140f
    const val MIN_GAP_DP: Float = 8f

    const val BAR_TRACK_ARGB: Int = 0x264DA3FF
    const val BAR_RANGE_ARGB: Int = 0x594DA3FF
    const val BAR_MEDIAN_ARGB: Int = 0xFF4DA3FF.toInt()
    const val BAR_WETTEST_ARGB: Int = 0xFF60B5FF.toInt()
    const val SELECTED_ROW_BG_ARGB: Int = 0x264DA3FF

    const val WETTEST_STAR: String = "★ "

    /** Selector order shared across desktop and Android (`Day | Night | All`). */
    val SELECTOR_OPTIONS: List<UpcomingRainfall.Period> = listOf(
        UpcomingRainfall.Period.DAY,
        UpcomingRainfall.Period.NIGHT,
        UpcomingRainfall.Period.ALL,
    )

    const val SELECTOR_FONT_SP: Float = 12f
    const val SELECTOR_RADIUS_DP: Float = 8f

    enum class Column {
        DAY,
        MEDIAN,
        RANGE,
        BAR,
        SOURCES,
    }

    data class Cells(
        val date: LocalDate,
        val day: String,
        val median: String,
        val range: String,
        val sources: String,
        val isWettest: Boolean,
        val isSelected: Boolean,
        val barFraction: Float,
        val minBarFraction: Float,
        val maxBarFraction: Float,
    )

    fun cells(
        row: UpcomingRainfall.DaySummary,
        today: LocalDate,
        selectedDate: LocalDate,
        todayLabel: String = "Today",
        locale: Locale = Locale.getDefault(),
    ): Cells {
        val dayName = if (row.date == today) {
            todayLabel
        } else {
            val dow = row.date.dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
            "$dow ${row.date.dayOfMonth}"
        }
        val dayText = if (row.isWettest) "$WETTEST_STAR$dayName" else dayName
        val medianText = formatAmountOrZero(row.medianMm, locale)
        val rangeText = formatRange(row.minMm, row.maxMm, row.coveringSources, locale)
        val sourcesText = "${row.coveringSources}/${row.totalEnabledSources}"
        return Cells(
            date = row.date,
            day = dayText,
            median = medianText,
            range = rangeText,
            sources = sourcesText,
            isWettest = row.isWettest,
            isSelected = row.date == selectedDate,
            barFraction = row.barFraction,
            minBarFraction = row.minBarFraction,
            maxBarFraction = row.maxBarFraction,
        )
    }

    internal fun formatAmountOrZero(mm: Float, locale: Locale = Locale.getDefault()): String =
        if (mm < UpcomingRainfall.MEASURABLE_MM) {
            "0"
        } else {
            DailyRainLabels.formatPrecipAmount(mm, locale)
        }

    internal fun formatRange(
        minMm: Float,
        maxMm: Float,
        coveringSources: Int,
        locale: Locale = Locale.getDefault(),
    ): String {
        if (coveringSources <= 1) return "—"
        val minText = formatAmountOrZero(minMm, locale)
        val maxText = formatAmountOrZero(maxMm, locale)
        if (minText == maxText) return minText
        // Strip repeated trailing unit suffix ("in" or "mm") from the lower bound so narrow phones
        // read ".61–1.4in" / "15–34mm" instead of ".61in–1.4in".
        val strippedMin = when {
            minText.endsWith("in") && maxText.endsWith("in") -> minText.removeSuffix("in")
            minText.endsWith("mm") && maxText.endsWith("mm") -> minText.removeSuffix("mm")
            else -> minText
        }
        return "$strippedMin–$maxText"
    }

    data class Layout(
        val dayWidth: Float,
        val medianWidth: Float,
        val rangeWidth: Float,
        val barWidth: Float,
        val sourcesWidth: Float,
        val gap: Float,
        val showBar: Boolean,
    )

    /**
     * Content-sized widths summing to [tableWidth] (in dp or px — caller supplies [minGap],
     * [minBarWidth], [maxBarWidth] and [measure] in the same unit). Drops the visual bar column
     * cleanly if the viewport is too narrow to fit text + [minBarWidth].
     */
    fun layout(
        tableWidth: Float,
        dayHeader: String,
        medianHeader: String,
        rangeHeader: String,
        sourcesHeader: String,
        cells: List<Cells>,
        minGap: Float,
        minBarWidth: Float,
        maxBarWidth: Float,
        measure: (text: String, bold: Boolean) -> Float,
    ): Layout {
        fun colWidth(header: String, values: List<String>): Float =
            maxOf(measure(header, false), values.maxOfOrNull { measure(it, true) } ?: 0f)

        val dayW = colWidth(dayHeader, cells.map { it.day })
        val medianW = colWidth(medianHeader, cells.map { it.median })
        val rangeW = colWidth(rangeHeader, cells.map { it.range })
        val sourcesW = colWidth(sourcesHeader, cells.map { it.sources })

        val textTotal = dayW + medianW + rangeW + sourcesW
        val gapsWithBar = minGap * 4f
        val availForBar = tableWidth - textTotal - gapsWithBar
        if (availForBar >= minBarWidth) {
            val barW = availForBar.coerceAtMost(maxBarWidth)
            val leftover = (tableWidth - textTotal - barW).coerceAtLeast(gapsWithBar)
            return Layout(
                dayWidth = dayW,
                medianWidth = medianW,
                rangeWidth = rangeW,
                barWidth = barW,
                sourcesWidth = sourcesW,
                gap = leftover / 4f,
                showBar = true,
            )
        }
        val gapsNoBar = minGap * 3f
        val slackNoBar = tableWidth - textTotal - gapsNoBar
        return if (slackNoBar >= 0f) {
            Layout(
                dayWidth = dayW,
                medianWidth = medianW,
                rangeWidth = rangeW,
                barWidth = 0f,
                sourcesWidth = sourcesW,
                gap = (tableWidth - textTotal) / 3f,
                showBar = false,
            )
        } else if (textTotal > 0f) {
            val scale = ((tableWidth - gapsNoBar).coerceAtLeast(1f)) / textTotal
            Layout(
                dayWidth = dayW * scale,
                medianWidth = medianW * scale,
                rangeWidth = rangeW * scale,
                barWidth = 0f,
                sourcesWidth = sourcesW * scale,
                gap = minGap,
                showBar = false,
            )
        } else {
            val each = tableWidth / 4f
            Layout(each, each, each, 0f, each, 0f, showBar = false)
        }
    }
}
