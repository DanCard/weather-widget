package com.weatherwidget.widget

import android.graphics.Paint
import android.graphics.Typeface
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.weatherwidget.shared.daily.DailyAxisRange
import com.weatherwidget.shared.daily.DailyAxisTemps
import com.weatherwidget.shared.graph.DailyBarWidths
import com.weatherwidget.shared.graph.DailyBottomStack
import com.weatherwidget.shared.graph.DailyDateSubLabel
import com.weatherwidget.shared.graph.TodayColumnHighlight
import com.weatherwidget.shared.graph.LargeTodayOverlayPolicy
import com.weatherwidget.shared.graph.WeightedColumnLayout
import com.weatherwidget.widget.DailyForecastGraphRenderer.DayData
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

internal data class DailyGraphLayoutInfo(
    val widthPx: Int,
    val heightPx: Int,
    val columns: Int,
    val minTemp: Float,
    val maxTemp: Float,
    val tempRange: Float,
    val scaleFactor: Float,
    val graphTop: Float,
    val graphBottom: Float,
    /** No top label (high, rain %, peak hour) should rise above this (shared DailyTopStack ceiling). */
    val labelCeiling: Float,
    val graphHeight: Float,
    val dayWidth: Float,
    val columnLefts: List<Float>,
    val columnWidths: List<Float>,
    val columnCenters: List<Float>,
    val todayColumnIndex: Int?,
    val useCompactTodayBars: Boolean,
    /** Bar stroke widths for this layout, from the shared [DailyBarWidths] rule. */
    val barWidths: DailyBarWidths,
    val tempLabelMaxWidthPx: Float,
    val horizontalPadding: Float,
    val tripleBarOffset: Float,
    /** Centre-to-flank distance of a past day's (thinner) triple bar. */
    val pastTripleBarOffset: Float,
    /** A future column's forecast bar to its "forecast from 24 h ago" left bar (shared PriorBarSlot). */
    val futurePriorBarOffset: Float,
    val forecastBarOffset: Float,
    val iconSize: Int,
    /** Icon, low label and day-name geometry under the bars (shared with desktop). */
    val bottomStack: DailyBottomStack,
    val dayLabelHeight: Float,
    /** Whether the optional day-of-month sub-row is drawn beneath the weekday labels. */
    val showDateSubLabel: Boolean,
    val dateSubLabelTextSizePx: Float,
    val dateSubLabelTextByDate: Map<LocalDate, String>,
    val tempLabelHeight: Float,
    val bulbRadius: Float,
    val bitmapScale: Float,
    val minBarHeightPx: Float,
    val dayLabelTextByDate: Map<LocalDate, String>,
    val density: Float,
    val useCelsius: Boolean,
) {
    fun tempToY(temp: Float): Float =
        (graphTop + graphHeight * (1 - (temp - minTemp) / tempRange))
            .coerceIn(graphTop, graphBottom)

    fun columnCenter(index: Int): Float = columnCenters[index.coerceIn(columnCenters.indices)]

    fun columnWidth(index: Int): Float = columnWidths[index.coerceIn(columnWidths.indices)]
}

@VisibleForTesting
internal data class DailyDayLabelInput(
    val date: LocalDate,
    val label: String,
    val isToday: Boolean = false,
)

@VisibleForTesting
internal data class DailyDayLabelLayoutResult(
    val textSizePx: Float,
    val textByDate: Map<LocalDate, String>,
    val scale: Float,
    val shortenedLabels: Boolean,
)

/** Resolves all daily-graph geometry from normalized data and primitive display inputs. */
internal object DailyGraphLayoutResolver {
    private const val TAG = "DailyGraphLayout"

    internal const val DAY_LABEL_SIZE_MULTIPLIER = 1.15f
    private const val DATE_SUB_LABEL_HEIGHT_MULTIPLIER = 1.0f
    private const val DAY_LABEL_TEXT_SCALE = 1.5f
    private const val BASE_DAY_WIDTH_DP = 70f
    private const val MIN_DAY_LABEL_WIDTH_SCALE = 0.96f
    private const val MAX_DAY_LABEL_WIDTH_SCALE = 1.04f
    private const val MIN_DYNAMIC_DAY_LABEL_SCALE = 0.72f
    private const val DAY_LABEL_HORIZONTAL_GAP_DP = 4f
    private const val TEMP_LABEL_OVERLAP_ALLOWANCE_DP = 6f
    private const val MIN_BAR_HEIGHT_DP = 1f
    private const val TEMP_LABEL_TEXT_SIZE_DP = 24f
    private const val TOP_PADDING_DP = 50f
    private const val DAY_LABEL_BASE_SIZE_DP = 17f
    private const val ICON_BASE_SIZE_DP = 36f
    private const val COLUMN_EDGE_MARGIN_DP = 2f
    internal const val LARGE_TODAY_WIDTH_MULTIPLIER = LargeTodayOverlayPolicy.TODAY_WIDTH_MULTIPLIER

    internal fun resolve(
        days: List<DayData>,
        widthPx: Int,
        heightPx: Int,
        columns: Int,
        bitmapScale: Float,
        density: Float,
        useCelsius: Boolean,
        todayColumnIndex: Int? = null,
        useLargeTodayOverlay: Boolean = false,
        /** Solved by the shared DailyTopStack from a measuring pass; null = the provisional 50dp band. */
        graphTopPx: Float? = null,
        labelCeilingPx: Float? = null,
    ): DailyGraphLayoutInfo {
        val axis =
            DailyAxisRange.of(
                days.flatMap { day ->
                    DailyAxisTemps.drawn(
                        isPast = day.isPast,
                        isToday = day.isToday,
                        solidHigh = day.solidLineHigh,
                        solidLow = day.solidLineLow,
                        forecastHigh = day.dashedLineHigh,
                        forecastLow = day.dashedLineLow,
                        ghostHigh = day.ghostLineHigh,
                        snapshotHigh = day.snapshotHigh,
                        snapshotLow = day.snapshotLow,
                        futurePriorBarDrawn = day.futurePriorBarDrawn,
                    )
                },
            )
        if (axis.rejected > 0) {
            Log.w(
                TAG,
                "resolve: excluded ${axis.rejected} invalid temperature(s) from axis" +
                    " first=${axis.firstRejected} days=${days.size}",
            )
        }
        val minTemp = axis.min
        val maxTemp = axis.max
        val tempRange = axis.range

        val widthDp = widthPx / density
        val heightDp = heightPx / density
        val todayIsWeighted = useLargeTodayOverlay && todayColumnIndex in 0 until columns
        val visualSlotCount =
            columns.toFloat() +
                if (todayIsWeighted) LARGE_TODAY_WIDTH_MULTIPLIER - 1f else 0f
        val dayWidthDp = widthDp / visualSlotCount
        val widthScaleFactor = (dayWidthDp / BASE_DAY_WIDTH_DP).coerceIn(1f, 1.2f)
        val dayLabelWidthScale = computeDayLabelWidthScale(dayWidthDp)
        val heightScaleFactor = if (heightDp < 150f) 0.92f else 1f
        val scaleFactor = widthScaleFactor
        val labelScale = bitmapScale.coerceAtMost(1f)
        val horizontalPadding = 0f
        val topPadding = (TOP_PADDING_DP * labelScale).dp(density)
        val dayLabelScale = labelScale * dayLabelWidthScale
        val baseDayLabelTextSizePx =
            (DAY_LABEL_BASE_SIZE_DP * dayLabelScale * DAY_LABEL_TEXT_SCALE).dp(density)
        val weightedColumns =
            WeightedColumnLayout.resolve(
                totalWidth = widthPx.toFloat(),
                columnCount = columns,
                todayColumnIndex = todayColumnIndex,
                widenToday = todayIsWeighted,
                leftInset = horizontalPadding,
                rightInset = horizontalPadding,
            )
        val dayWidth = weightedColumns.normalWidth
        val columnWidths = weightedColumns.widths
        val columnLefts = weightedColumns.lefts
        val columnCenters = weightedColumns.centers
        val dayLabelLayout =
            resolveDayLabelLayout(
                labels = days.map { DailyDayLabelInput(it.date, it.label, it.isToday) },
                baseTextSizePx = baseDayLabelTextSizePx,
                maxTextWidthPx =
                    (dayWidth - (DAY_LABEL_HORIZONTAL_GAP_DP * labelScale).dp(density))
                        .coerceAtLeast(1f),
                minScale = MIN_DYNAMIC_DAY_LABEL_SCALE,
            )
        val dayLabelHeight = dayLabelLayout.textSizePx * DAY_LABEL_SIZE_MULTIPLIER
        val pxPerDp = labelScale.dp(density)
        val logicalHeightDp = if (pxPerDp > 0f) heightPx / pxPerDp else 0f
        val showDateSubLabel = DailyDateSubLabel.shouldShow(logicalHeightDp)
        val dateSubLabelTextSizePx = dayLabelLayout.textSizePx * DailyDateSubLabel.TEXT_SIZE_SCALE
        val dateSubLabelHeight =
            if (showDateSubLabel) dateSubLabelTextSizePx * DATE_SUB_LABEL_HEIGHT_MULTIPLIER else 0f
        val dateSubLabelTextByDate =
            if (showDateSubLabel) {
                val maxDateWidthPx =
                    (dayWidth - (DAY_LABEL_HORIZONTAL_GAP_DP * labelScale).dp(density))
                        .coerceAtLeast(1f)
                val dateMeasurePaint = dayLabelMeasurePaint(dateSubLabelTextSizePx, bold = false)
                days.associate { day ->
                    day.date to DailyDateSubLabel.formatFitting(
                        date = day.date,
                        maxWidthPx = maxDateWidthPx,
                        measureWidth = { text ->
                            DailyTemperatureLabelRenderer.measureTextWidth(dateMeasurePaint, text)
                        },
                    )
                }
            } else {
                emptyMap()
            }
        val tempLabelHeight =
            dailyForecastTempLabelSizePx(density, heightScaleFactor, bitmapScale)
        val iconSize = (ICON_BASE_SIZE_DP * labelScale).dp(density).toInt()
        val graphTop = graphTopPx ?: topPadding
        val bottomStack =
            DailyBottomStack.resolve(
                canvasHeightPx = heightPx.toFloat(),
                pxPerDp = pxPerDp,
                iconSizePx = iconSize.toFloat(),
                lowLabelHeightPx = tempLabelHeight,
                dayLabelHeightPx = dayLabelHeight,
                dayLabelBottomMarginPx = 0f,
                graphBottomFloorPx = graphTop + 1f,
                platform = "android",
                dateSubLabelHeightPx = dateSubLabelHeight,
            )
        val requestedGraphBottom = bottomStack.requestedGraphBottom
        val graphBottom = bottomStack.graphBottom
        val graphHeight = (graphBottom - graphTop).coerceAtLeast(1f)

        if (requestedGraphBottom < graphTop + 1f) {
            Log.w(
                TAG,
                "resolve: clamping undersized graph area widthPx=$widthPx heightPx=$heightPx" +
                    " graphTop=$graphTop requestedGraphBottom=$requestedGraphBottom" +
                    " graphBottom=$graphBottom",
            )
        }

        val barWidths =
            DailyBarWidths.resolve(
                pxPerDp = DailyBarRenderer.barPxPerDp(density, scaleFactor, bitmapScale),
                dayWidthPx = dayWidth,
                todayWidened = todayIsWeighted,
            )
        val barWidth = barWidths.forecastPx
        val tripleBarWidth = barWidths.todayPx
        val tripleBarOffset =
            TodayColumnHighlight.tripleBarSpacing(
                centerBarWidthPx = barWidths.todayCenterPx,
                flankBarWidthPx = tripleBarWidth,
                dayWidthPx = todayColumnIndex?.let(columnWidths::get) ?: dayWidth,
                columnEdgeMarginPx = COLUMN_EDGE_MARGIN_DP.dp(density),
            )

        val pastTripleBarWidth = barWidths.pastPx
        val pastTripleBarOffset =
            TodayColumnHighlight.tripleBarSpacing(
                centerBarWidthPx = pastTripleBarWidth,
                flankBarWidthPx = pastTripleBarWidth,
                dayWidthPx = dayWidth,
                columnEdgeMarginPx = COLUMN_EDGE_MARGIN_DP.dp(density),
            )

        val futurePriorBarOffset =
            com.weatherwidget.shared.graph.PriorBarSlot.futureOffsetPx(
                widths = barWidths,
                dayWidthPx = dayWidth,
                columnEdgeMarginPx = COLUMN_EDGE_MARGIN_DP.dp(density),
            )

        if (dayLabelLayout.scale < 0.999f || dayLabelLayout.shortenedLabels) {
            Log.v(
                TAG,
                "dayLabel layout adjusted: widthPx=$widthPx columns=$columns dayWidth=$dayWidth" +
                    " baseTextSize=$baseDayLabelTextSizePx" +
                    " finalTextSize=${dayLabelLayout.textSizePx}" +
                    " scale=${dayLabelLayout.scale}" +
                    " shortened=${dayLabelLayout.shortenedLabels}" +
                    " labels=${dayLabelLayout.textByDate.values.joinToString(",")}",
            )
        }

        return DailyGraphLayoutInfo(
            widthPx = widthPx,
            heightPx = heightPx,
            columns = columns,
            minTemp = minTemp,
            maxTemp = maxTemp,
            tempRange = tempRange,
            scaleFactor = scaleFactor,
            graphTop = graphTop,
            graphBottom = graphBottom,
            labelCeiling = labelCeilingPx ?: (graphTop * 0.2f),
            graphHeight = graphHeight,
            dayWidth = dayWidth,
            columnLefts = columnLefts,
            columnWidths = columnWidths,
            columnCenters = columnCenters,
            todayColumnIndex = todayColumnIndex,
            useCompactTodayBars = todayIsWeighted,
            barWidths = barWidths,
            tempLabelMaxWidthPx =
                dayWidth + (TEMP_LABEL_OVERLAP_ALLOWANCE_DP * labelScale).dp(density),
            horizontalPadding = horizontalPadding,
            tripleBarOffset = tripleBarOffset,
            pastTripleBarOffset = pastTripleBarOffset,
            futurePriorBarOffset = futurePriorBarOffset,
            forecastBarOffset = barWidth * DailyBarRenderer.FORECAST_BAR_OFFSET_SCALE,
            iconSize = iconSize,
            bottomStack = bottomStack,
            dayLabelHeight = dayLabelHeight,
            showDateSubLabel = showDateSubLabel,
            dateSubLabelTextSizePx = dateSubLabelTextSizePx,
            dateSubLabelTextByDate = dateSubLabelTextByDate,
            tempLabelHeight = tempLabelHeight,
            bulbRadius = tripleBarWidth * com.weatherwidget.shared.graph.TodayThermostat.BULB_RADIUS_SCALE,
            bitmapScale = bitmapScale,
            minBarHeightPx = MIN_BAR_HEIGHT_DP.dp(density),
            dayLabelTextByDate = dayLabelLayout.textByDate,
            density = density,
            useCelsius = useCelsius,
        )
    }

    @VisibleForTesting
    internal fun resolveDayLabelLayout(
        labels: List<DailyDayLabelInput>,
        baseTextSizePx: Float,
        maxTextWidthPx: Float,
        minScale: Float = MIN_DYNAMIC_DAY_LABEL_SCALE,
    ): DailyDayLabelLayoutResult {
        if (labels.isEmpty() || baseTextSizePx <= 0f) {
            return DailyDayLabelLayoutResult(
                textSizePx = baseTextSizePx,
                textByDate = labels.associate { it.date to it.label },
                scale = 1f,
                shortenedLabels = false,
            )
        }

        val originalTextByDate = labels.associate { it.date to it.label }
        val originalScale =
            fittingScale(labels, originalTextByDate, baseTextSizePx, maxTextWidthPx)
        if (originalScale >= minScale) {
            return DailyDayLabelLayoutResult(
                textSizePx = baseTextSizePx * originalScale,
                textByDate = originalTextByDate,
                scale = originalScale,
                shortenedLabels = false,
            )
        }

        val shortenedTextByDate =
            labels.associate { input ->
                val label =
                    if (input.isToday) {
                        input.date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault())
                    } else {
                        input.label
                    }
                input.date to label
            }
        val shortenedScale =
            fittingScale(labels, shortenedTextByDate, baseTextSizePx, maxTextWidthPx)
                .coerceAtLeast(minScale)
        return DailyDayLabelLayoutResult(
            textSizePx = baseTextSizePx * shortenedScale,
            textByDate = shortenedTextByDate,
            scale = shortenedScale,
            shortenedLabels = shortenedTextByDate != originalTextByDate,
        )
    }

    private fun fittingScale(
        labels: List<DailyDayLabelInput>,
        textByDate: Map<LocalDate, String>,
        baseTextSizePx: Float,
        maxTextWidthPx: Float,
    ): Float {
        val regularPaint = dayLabelMeasurePaint(baseTextSizePx, bold = false)
        val todayPaint = dayLabelMeasurePaint(baseTextSizePx, bold = true)
        val widest =
            labels.maxOfOrNull { input ->
                val text = textByDate[input.date].orEmpty()
                val paint = if (input.isToday) todayPaint else regularPaint
                DailyTemperatureLabelRenderer.measureTextWidth(paint, text)
            } ?: 0f
        if (widest <= 0f || widest <= maxTextWidthPx) return 1f
        return (maxTextWidthPx / widest).coerceAtMost(1f)
    }

    private fun dayLabelMeasurePaint(
        textSizePx: Float,
        bold: Boolean,
    ): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = textSizePx
            textAlign = Paint.Align.CENTER
            if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

    @VisibleForTesting
    internal fun computeDayLabelWidthScale(dayWidthDp: Float): Float =
        (dayWidthDp / BASE_DAY_WIDTH_DP)
            .coerceIn(MIN_DAY_LABEL_WIDTH_SCALE, MAX_DAY_LABEL_WIDTH_SCALE)

    @VisibleForTesting
    internal fun dailyForecastTempLabelSizePx(
        density: Float,
        heightScaleFactor: Float = 1f,
        bitmapScale: Float = 1f,
    ): Float {
        val labelScale = bitmapScale.coerceIn(0.5f, 1f)
        return (TEMP_LABEL_TEXT_SIZE_DP * heightScaleFactor * labelScale).dp(density)
    }

}
