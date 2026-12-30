package com.weatherwidget.shared.graph

import com.weatherwidget.shared.stats.TemperatureAccuracyTable
import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.shared.util.Log
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

/**
 * Shared formatting, visual style constants, and priority-dropping column layout for Forecast
 * Comparison's "Upcoming rainfall" multi-day card (Android `ForecastComparisonActivity` and desktop
 * `ForecastComparisonWindow`).
 *
 * Displays `Date | Day | Night | All | [Range] | [Bar] | Src` side-by-side in one table:
 * - On wide viewports (desktop default, tablets, landscape), all 7 columns fit.
 * - On medium viewports (standard portrait phones), `Range` drops first while `[Bar]` stays visible.
 * - On narrow viewports (Fold cover, narrow windows), `[Bar]` drops next so `Date | Day | Night |
 *   All | Src` stay uncrowded and single-line.
 */
object UpcomingRainfallTable {
    private const val TAG = "UpcomingRainfallTable"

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

    /** Matches [DataScreenStyle.ACCENT] (`#4FC3F7`): highlights column peaks in Day, Night, and All. */
    const val WETTEST_TEXT_ARGB: Int = 0xFF4FC3F7.toInt()

    const val WETTEST_STAR: String = "★ "
    const val MISSING_VALUE: String = "—"

    enum class Column {
        DATE,
        DAY,
        NIGHT,
        ALL,
        RANGE,
        BAR,
        SOURCES,
    }

    data class Cells(
        val date: LocalDate,
        val dateLabel: String,
        val day: String,
        val night: String,
        val all: String,
        val range: String,
        val sources: String,
        val isWettest: Boolean,
        val isWettestDay: Boolean,
        val isWettestNight: Boolean,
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
        val dateText = if (row.isWettest) "$WETTEST_STAR$dayName" else dayName
        val dayText = row.dayMedianMm?.let { formatAmountOrZero(it, locale) } ?: MISSING_VALUE
        val nightText = row.nightMedianMm?.let { formatAmountOrZero(it, locale) } ?: MISSING_VALUE
        val allText = if (row.hasAllCoverage) formatAmountOrZero(row.medianMm, locale) else MISSING_VALUE
        val rangeText = if (row.hasAllCoverage) {
            formatRange(row.minMm, row.maxMm, row.coveringSources, locale)
        } else {
            MISSING_VALUE
        }
        val sourcesText = "${row.coveringSources}/${row.totalEnabledSources}"
        return Cells(
            date = row.date,
            dateLabel = dateText,
            day = dayText,
            night = nightText,
            all = allText,
            range = rangeText,
            sources = sourcesText,
            isWettest = row.isWettest,
            isWettestDay = row.isWettestDay,
            isWettestNight = row.isWettestNight,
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
        if (coveringSources <= 1) return MISSING_VALUE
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
        val dateWidth: Float,
        val dayWidth: Float,
        val nightWidth: Float,
        val allWidth: Float,
        val rangeWidth: Float,
        val barWidth: Float,
        val sourcesWidth: Float,
        val gap: Float,
        val showRange: Boolean,
        val showBar: Boolean,
    ) {
        /**
         * Left edge and width (in the same unit as [dateWidth]) of the "Median" group label
         * spanning `Day | Night | All`. Starts at `Day`'s text (`dateWidth + gap`, clear of `Date`)
         * and ends at `All`'s right edge.
         */
        fun medianGroupBounds(): Pair<Float, Float> {
            val start = dateWidth + gap
            val width = dayWidth + gap + nightWidth + gap + allWidth
            return start to width
        }
    }

    /**
     * Content-sized widths summing to [tableWidth] (in dp or px — caller supplies [minGap],
     * [minBarWidth], [maxBarWidth] and [measure] in the same unit).
     *
     * Progressive priority ladder:
     * 1. `Date | Day | Night | All | Range | [Bar] | Src` when all 7 fit with [minBarWidth].
     * 2. Drops `Range` first (`Date | Day | Night | All | [Bar] | Src`) so standard portrait phones
     *    keep the visual median + min–max bar.
     * 3. Drops `[Bar]` next (`Date | Day | Night | All | Src`), scaling only if even the 5 core
     *    columns exceed [tableWidth].
     */
    fun layout(
        tableWidth: Float,
        dateHeader: String,
        dayHeader: String,
        nightHeader: String,
        allHeader: String,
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

        val dateW = colWidth(dateHeader, cells.map { it.dateLabel })
        val dayW = colWidth(dayHeader, cells.map { it.day })
        val nightW = colWidth(nightHeader, cells.map { it.night })
        val allW = colWidth(allHeader, cells.map { it.all })
        val rangeW = colWidth(rangeHeader, cells.map { it.range })
        val sourcesW = colWidth(sourcesHeader, cells.map { it.sources })

        val coreTotal = dateW + dayW + nightW + allW + sourcesW
        val withRangeTotal = coreTotal + rangeW

        // Tier 1: all 7 columns (Date, Day, Night, All, Range, Bar, Src).
        val gapsAll = minGap * 6f
        val availForBar = tableWidth - withRangeTotal - gapsAll
        if (availForBar >= minBarWidth) {
            val barW = availForBar.coerceAtMost(maxBarWidth)
            val leftover = (tableWidth - withRangeTotal - barW).coerceAtLeast(gapsAll)
            val result = Layout(
                dateWidth = dateW,
                dayWidth = dayW,
                nightWidth = nightW,
                allWidth = allW,
                rangeWidth = rangeW,
                barWidth = barW,
                sourcesWidth = sourcesW,
                gap = leftover / 6f,
                showRange = true,
                showBar = true,
            )
            logLayout(tableWidth, result)
            return result
        }

        // Tier 2: drop Range first, keep Bar (Date, Day, Night, All, Bar, Src).
        val gapsBarOnly = minGap * 5f
        val availForBarNoRange = tableWidth - coreTotal - gapsBarOnly
        if (availForBarNoRange >= minBarWidth) {
            val barW = availForBarNoRange.coerceAtMost(maxBarWidth)
            val leftover = (tableWidth - coreTotal - barW).coerceAtLeast(gapsBarOnly)
            val result = Layout(
                dateWidth = dateW,
                dayWidth = dayW,
                nightWidth = nightW,
                allWidth = allW,
                rangeWidth = 0f,
                barWidth = barW,
                sourcesWidth = sourcesW,
                gap = leftover / 5f,
                showRange = false,
                showBar = true,
            )
            logLayout(tableWidth, result)
            return result
        }

        // Tier 3: drop Range and Bar (core 5 columns: Date, Day, Night, All, Src).
        val gapsCore = minGap * 4f
        val slackCore = tableWidth - coreTotal - gapsCore
        val result = if (slackCore >= 0f) {
            Layout(
                dateWidth = dateW,
                dayWidth = dayW,
                nightWidth = nightW,
                allWidth = allW,
                rangeWidth = 0f,
                barWidth = 0f,
                sourcesWidth = sourcesW,
                gap = (tableWidth - coreTotal) / 4f,
                showRange = false,
                showBar = false,
            )
        } else if (coreTotal > 0f) {
            val scale = ((tableWidth - gapsCore).coerceAtLeast(1f)) / coreTotal
            Layout(
                dateWidth = dateW * scale,
                dayWidth = dayW * scale,
                nightWidth = nightW * scale,
                allWidth = allW * scale,
                rangeWidth = 0f,
                barWidth = 0f,
                sourcesWidth = sourcesW * scale,
                gap = minGap,
                showRange = false,
                showBar = false,
            )
        } else {
            val each = tableWidth / 5f
            Layout(each, each, each, each, 0f, 0f, each, 0f, showRange = false, showBar = false)
        }
        logLayout(tableWidth, result)
        return result
    }

    private fun logLayout(tableWidth: Float, layout: Layout) {
        Log.v(TAG) {
            "UPCOMING_RAINFALL_LAYOUT width=${"%.0f".format(Locale.US, tableWidth)} " +
                "showRange=${layout.showRange} showBar=${layout.showBar} " +
                "barW=${"%.0f".format(Locale.US, layout.barWidth)} gap=${"%.1f".format(Locale.US, layout.gap)}"
        }
    }
}
