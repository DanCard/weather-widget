package com.weatherwidget.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import com.weatherwidget.R
import com.weatherwidget.shared.graph.DewPointLegend
import com.weatherwidget.shared.graph.DewPointSeries
import com.weatherwidget.shared.graph.DominantStationLabel
import com.weatherwidget.shared.graph.GhostLineLabel
import com.weatherwidget.shared.graph.GraphLabelArea
import com.weatherwidget.shared.graph.GraphEmptySpaceFinder
import com.weatherwidget.shared.graph.GraphRect
import com.weatherwidget.shared.graph.HourlyDayLabelPlacer
import com.weatherwidget.shared.graph.NavArrowGeometry
import com.weatherwidget.shared.graph.HourData
import com.weatherwidget.shared.graph.LabelPlacementDebug
import com.weatherwidget.shared.graph.LabelTextMetrics
import com.weatherwidget.shared.graph.NowIndicatorGeometry
import com.weatherwidget.shared.graph.TemperatureLabelEngine
import com.weatherwidget.shared.graph.TemperatureRole
import com.weatherwidget.shared.graph.ForecastDeltaLabel
import com.weatherwidget.shared.util.TempUtils
import com.weatherwidget.shared.graph.TemperatureLabelColors
import java.time.Duration
import java.time.LocalDateTime
import kotlin.math.roundToInt

internal object TemperatureGraphAnnotationRenderer {
    private const val TAG = "TempGraphRenderer"
    private const val X_COORDINATE_MATCH_TOLERANCE = 0.5f
    private const val FORECAST_DELTA_LABEL_PAD_DP = 6f
    private const val DOMINANT_STATION_LABEL_PAD_DP = 2f
    private const val GHOST_LINE_LABEL_PAD_DP = 4f
    private const val GHOST_LINE_LABEL_GAP_DP = 2.5f

    private val TEMPERATURE_ROLES_OF_INTEREST: Set<TemperatureRole> =
        setOf(
            TemperatureRole.ACTUAL_END,
            TemperatureRole.ACTUAL_HIGH,
            TemperatureRole.ACTUAL_LOW,
            TemperatureRole.HIGH,
            TemperatureRole.LOW,
            TemperatureRole.LOCAL,
            TemperatureRole.CENTER,
            TemperatureRole.START,
            TemperatureRole.END,
        )

    data class Input(
        val context: Context,
        val canvas: Canvas,
        val widthPx: Int,
        val heightPx: Int,
        val density: Float,
        /**
         * Bitmap px per view px (see `WidgetSizeCalculator`). The nav arrows are sized in dp against
         * the *view*, so converting them into this bitmap's coordinates needs `density * bitmapScale`
         * — same correction the error watermark already applies. Without it a downscaled bitmap
         * over-reserves the edge band.
         */
        val bitmapScale: Float,
        val labelScale: Float,
        val graphTop: Float,
        val graphBottom: Float,
        val graphHeight: Float,
        val minTemp: Float,
        val tempRange: Float,
        val currentTime: LocalDateTime,
        val lastObservedTemp: Float?,
        val appliedDelta: Float?,
        val observedAt: Long?,
        val series: TemperatureGraphSeriesGeometry,
        val paints: PaintSet,
        val obstacles: TemperatureGraphObstacleRegistry,
        val useCelsius: Boolean,
        val onLabelPlaced: ((LabelPlacementDebug) -> Unit)?,
        val onDayLabelPlaced: ((DayLabelPlacementDebug) -> Unit)?,
        /**
         * Which nav arrows the launcher is compositing over this bitmap. They are not on this
         * canvas, so nothing the renderer draws reveals them — see [NavArrowGeometry].
         */
        val navArrowVisibility: NavArrowGeometry.Visibility = NavArrowGeometry.Visibility.NONE,
        val onDominantStationPlaced: ((DominantStationDebug) -> Unit)? = null,
        val onActualsSourcePlaced: ((ActualsSourceDebug) -> Unit)? = null,
        val onForecastDeltaPlaced: ((ForecastDeltaDebug) -> Unit)? = null,
        val onDewPointLegendPlaced: ((DewPointLegend.Placement?) -> Unit)? = null,
        /**
         * Bitmap px from the top that the RemoteViews header row covers. Context annotations,
         * day-of-week labels, and displaced/stacked temperature labels stay below it when
         * [hasHeaderOverlay] is true.
         */
        val headerBandBottomPx: Float = 0f,
        val hasHeaderOverlay: Boolean = true,
    ) {
        /** Bitmap pixels per logical dp, matching the scaled paints and [TemperatureAxisScale]. */
        val unitScalePx: Float get() = density * labelScale

        fun scaledDpToPx(dp: Float): Float = dp * unitScalePx

        fun tempToY(temp: Float): Float =
            TemperatureGraphStyle.tempToY(
                temp,
                graphTop,
                graphHeight,
                minTemp,
                tempRange,
            )
    }

    fun placeTemperatureLabels(
        input: Input,
        hours: List<HourData>,
        drawnIconBounds: List<RectF>,
        fetchDotBounds: List<RectF>,
        numColumns: Int,
    ) {
        val metricsSourcePaint = input.paints.actualTempLabelTextPaint
        val textMetrics =
            object : LabelTextMetrics {
                override fun width(
                    text: String,
                    isFuture: Boolean,
                ): Float {
                    val measurePaint =
                        if (isFuture) {
                            input.paints.forecastTempLabelTextPaint
                        } else {
                            input.paints.actualTempLabelTextPaint
                        }
                    return measurePaint.measureText(text)
                }

                override val ascent: Float =
                    TemperatureGraphStyle.fontAscent(metricsSourcePaint)
                override val descent: Float =
                    TemperatureGraphStyle.fontDescent(metricsSourcePaint)
            }
        val neutralIconBounds =
            drawnIconBounds.map { GraphRect(it.left, it.top, it.right, it.bottom) }
        val hardBounds =
            fetchDotBounds.map { GraphRect(it.left, it.top, it.right, it.bottom) }
        val placements =
            TemperatureLabelEngine.computePlacements(
                hours = hours,
                widthPx = input.widthPx,
                heightPx = input.heightPx,
                density = input.unitScalePx,
                originalPoints = input.series.originalPoints,
                forecastPoints = input.series.forecastPoints,
                actualVisiblePoints = input.series.actualVisiblePoints,
                transitionX = input.series.transitionX,
                fetchDotX = input.series.fetchDotX,
                lastObservedTemp = input.lastObservedTemp,
                observedAt = input.observedAt,
                effectiveActualEndIndex = input.series.effectiveActualEndIndex,
                fetchTime = input.series.fetchTime,
                numColumns = numColumns,
                tempToY = input::tempToY,
                metrics = textMetrics,
                drawnIconBounds = neutralIconBounds,
                reservedHardBounds = hardBounds,
                useCelsius = input.useCelsius,
                minTopPx = if (input.hasHeaderOverlay) maxOf(GraphLabelArea.TOP, input.headerBandBottomPx) else GraphLabelArea.TOP,
            )

        placements.forEach { placement ->
            // Colours are the shared rule (desktop draws the same); the paints carry size and shadow.
            val labelArgb = TemperatureLabelColors.labelArgb(placement.isFuture)
            val labelPaint =
                Paint(
                    if (placement.isFuture) input.paints.forecastTempLabelTextPaint else input.paints.actualTempLabelTextPaint,
                ).also { it.color = labelArgb }
            val leaderLinePaint =
                Paint(input.paints.forecastLeaderLinePaint).also {
                    it.color = TemperatureLabelColors.leaderArgb(labelArgb)
                }
            if (placement.drawLeaderLine) {
                input.canvas.drawLine(
                    placement.x,
                    placement.leaderFromY,
                    placement.x,
                    placement.leaderToY,
                    leaderLinePaint,
                )
            }
            input.canvas.drawText(
                placement.text,
                placement.x,
                placement.baselineY,
                labelPaint,
            )

            val seriesLabel = if (placement.isFuture) "forecast" else "actual"
            val debug =
                LabelPlacementDebug(
                    index = placement.index,
                    role = placement.role,
                    temperature = placement.displayTemperature,
                    rawTemperature = placement.rawTemperature,
                    x = placement.x,
                    y = placement.baselineY,
                    placedAbove = placement.placedAbove,
                    series = seriesLabel,
                    colorFamily = seriesLabel,
                    hexColor = TemperatureGraphStyle.formatColorHex(labelPaint.color),
                    reason = placement.reason,
                    displacementSteps = placement.displacementSteps,
                )
            if (
                placement.role in TEMPERATURE_ROLES_OF_INTEREST &&
                Log.isLoggable(TAG, Log.VERBOSE)
            ) {
                Log.v(TAG, "LabelPlacementDebug: $debug")
            }
            input.onLabelPlaced?.invoke(debug)

            val textWidth = labelPaint.measureText(placement.text)
            input.obstacles.add(
                TemperatureGraphObstacleType.TEMPERATURE_LABEL,
                RectF(
                    placement.x - textWidth / 2f,
                    placement.baselineY + textMetrics.ascent,
                    placement.x + textWidth / 2f,
                    placement.baselineY + textMetrics.descent,
                ),
            )
        }
    }

    fun placeDayLabels(
        input: Input,
        hours: List<HourData>,
    ) {
        if (hours.isEmpty()) return
        val ghostVisible = ghostLineVisible(input, hours)
        val curves = buildList {
            if (input.series.actualVisiblePoints.size >= 2) add(input.series.actualVisiblePoints)
            if (input.series.forecastPoints.size >= 2) add(input.series.forecastPoints)
            if (ghostVisible && input.series.expectedPoints.size >= 2) {
                val fetchX = input.series.fetchDotX
                val futureExpected = if (fetchX != null) {
                    input.series.expectedPoints.filter { it.first >= fetchX }
                } else {
                    input.series.expectedPoints
                }
                if (futureExpected.size >= 2) add(futureExpected)
            }
        }
        val placements =
            HourlyDayLabelPlacer.computePlacements(
                firstDateTime = hours.first().dateTime,
                lastDateTime = hours.last().dateTime,
                currentTime = input.currentTime,
                widthPx = input.widthPx.toFloat(),
                graphTop = input.graphTop,
                graphBottom = input.graphBottom,
                headerBandBottomPx = input.headerBandBottomPx,
                measureText = { text, isToday -> dayPaint(input, isToday).measureText(text) },
                metricsFor = { isToday ->
                    val paint = dayPaint(input, isToday)
                    HourlyDayLabelPlacer.FontMetrics(
                        ascent = TemperatureGraphStyle.fontAscent(paint),
                        descent = TemperatureGraphStyle.fontDescent(paint),
                    )
                },
                obstacles = input.graphObstacles() + input.navArrowVeto(),
                curveSeries = curves,
                curvePadPx = input.scaledDpToPx(HourlyDayLabelPlacer.CURVE_PAD_DP),
            )
        placements.forEach { placement ->
            val paint = dayPaint(input, placement.isToday)
            input.canvas.drawText(placement.text, placement.x, placement.baselineY, paint)
            input.obstacles.add(TemperatureGraphObstacleType.DAY_LABEL, placement.bounds.toRectF())
            input.onDayLabelPlaced?.invoke(
                DayLabelPlacementDebug(
                    side = placement.side.name,
                    dayText = placement.text,
                    date = placement.date,
                    x = placement.x,
                    y = placement.baselineY,
                    placement = placement.placement,
                    isToday = placement.isToday,
                ),
            )
        }
    }

    fun placeForecastDeltaLabel(
        input: Input,
        hours: List<HourData>,
        forecastDelta: Float?,
    ) {
        val basePaint = input.paints.stalenessTextPaint
        val suffix = " " + input.context.getString(R.string.forecast_delta_suffix)
        // Caption run: same paint, [ForecastDeltaLabel.SUFFIX_FONT_SCALE] of the value's size, sharing
        // the value's baseline. Shadow/typeface carry over with the copy.
        val suffixPaint =
            Paint(basePaint).apply {
                textSize = basePaint.textSize * ForecastDeltaLabel.SUFFIX_FONT_SCALE
            }

        var reason: String
        var valueText: String? = null
        var placement: ForecastDeltaLabel.Placement? = null
        var forecastDeltaFontScale = 1f

        val fetchDotX = input.series.fetchDotX
        val currentTemp = input.lastObservedTemp
        val delta = forecastDelta
        val spanHours =
            if (hours.size >= 2) {
                Duration.between(hours.first().dateTime, hours.last().dateTime).toHours()
            } else {
                0L
            }
        val hiddenReason =
            ForecastDeltaLabel.hiddenReason(
                delta = delta,
                fetchDotX = fetchDotX,
                graphWidthPx = input.widthPx.toFloat(),
                currentTemp = currentTemp,
                hourCount = hours.size,
                spanHours = spanHours,
                useCelsius = input.useCelsius,
            )
        when {
            hiddenReason != null -> reason = hiddenReason
            delta == null || currentTemp == null -> reason = "no_delta"
            else -> {
                val segments = ForecastDeltaLabel.segments(delta, input.useCelsius, suffix)
                valueText = segments.value
                val ghostVisible = ghostLineVisible(input, hours)
                val scaled =
                    ForecastDeltaLabel.placeWithFontFallback(
                        delta = delta,
                        currentTemp = currentTemp,
                        spanHours = spanHours,
                        plot = input.contextLabelArea(),
                        drawnBounds = input.graphObstacles(),
                        curveYsAt = { visibleCurveYs(input, it, ghostVisible) },
                        metricsForScale = { scale ->
                            val base = scaledPaint(basePaint, scale)
                            val cap = scaledPaint(suffixPaint, scale)
                            ForecastDeltaLabel.Metrics(
                                // Combined ink width: the empty-space finder reserves what is
                                // actually drawn, not the old single-run width. Height stays the
                                // value's, since the caption is smaller and fits inside it.
                                width = base.measureText(segments.value) + cap.measureText(segments.suffix),
                                ascent = TemperatureGraphStyle.fontAscent(base),
                                descent = TemperatureGraphStyle.fontDescent(base),
                            )
                        },
                        padPx = input.scaledDpToPx(FORECAST_DELTA_LABEL_PAD_DP),
                        useCelsius = input.useCelsius,
                        suffix = suffix,
                        vetoBounds = input.labelVetoBounds(),
                    )
                if (scaled == null) {
                    reason = "no_empty_band"
                } else {
                    val placed = scaled.placement
                    placement = placed
                    forecastDeltaFontScale = scaled.fontScale
                    val base = scaledPaint(basePaint, scaled.fontScale)
                    val cap = scaledPaint(suffixPaint, scaled.fontScale)
                    val valueWidth = base.measureText(segments.value)
                    val combinedWidth = valueWidth + cap.measureText(segments.suffix)
                    // Split the centered box at the run boundary: value right-aligned and caption
                    // left-aligned on the same x keeps them flush with no rounding gap.
                    val splitX = placed.centerX - combinedWidth / 2f + valueWidth
                    val valuePaint =
                        Paint(base).apply {
                            color = placed.colorArgb
                            textAlign = Paint.Align.RIGHT
                        }
                    val captionPaint =
                        Paint(cap).apply {
                            color = placed.colorArgb
                            textAlign = Paint.Align.LEFT
                        }
                    input.canvas.drawText(segments.value, splitX, placed.baselineY, valuePaint)
                    input.canvas.drawText(segments.suffix, splitX, placed.baselineY, captionPaint)
                    input.obstacles.add(
                        TemperatureGraphObstacleType.FORECAST_DELTA,
                        placed.box.toRectF(),
                    )
                    reason = "drawn"
                }
            }
        }

        input.onForecastDeltaPlaced?.invoke(
            ForecastDeltaDebug(
                outcome = ForecastDeltaLabel.Outcome(reason, valueText, suffix, box = placement?.box),
                text = placement?.text ?: valueText?.let { it + suffix },
                valueTextSizePx = basePaint.textSize,
                suffixTextSizePx = suffixPaint.textSize,
                box = placement?.box?.toRectF(),
                centerX = placement?.centerX,
                baselineY = placement?.baselineY,
                colorArgb = placement?.colorArgb,
            ),
        )
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.v(
                TAG,
                "ForecastDeltaDiag: reason=$reason spanH=$spanHours " +
                    "value=${valueText ?: "null"} suffix=$suffix fontScale=$forecastDeltaFontScale " +
                    "valueSizePx=${basePaint.textSize} suffixSizePx=${suffixPaint.textSize}" +
                    (placement?.let {
                        " boxLeft=${it.box.left.roundToInt()} boxRight=${it.box.right.roundToInt()} " +
                            "centerX=${it.centerX.roundToInt()} baselineY=${it.baselineY.roundToInt()}"
                    } ?: ""),
            )
        }
    }

    /**
     * Names the station dominating the observation blend, e.g. `knuq 73.4°`, wherever the plot has room.
     *
     * Drawn with the staleness paint UNRECOLORED — that paint is already the observed-line color, which
     * is exactly what this label explains. (The delta label recolors the same paint to the thermostat
     * gradient; leaving this one alone is what keeps the two readable as different things.)
     */
    fun placeDominantStationLabel(
        input: Input,
        hours: List<HourData>,
        dominantStationLabel: DominantStationLabel.LabelText?,
        nowIndicatorVisible: Boolean = true,
    ) {
        val text = dominantStationLabel?.fullText?.takeIf { it.isNotBlank() }
        val spanHours =
            if (hours.size >= 2) {
                Duration.between(hours.first().dateTime, hours.last().dateTime).toHours()
            } else {
                0L
            }
        var dominantPlacement: DominantStationLabel.Placement? = null
        var dominantFontScale = 1f
        val reason: String
        if (dominantStationLabel == null) {
            reason = "no_text"
        } else if (hours.size < 2) {
            reason = "too_few_hours"
        } else if (spanHours > DominantStationLabel.MAX_HOURS_SPAN) {
            reason = "span_too_wide"
        } else {
            val ghostVisible = ghostLineVisible(input, hours)
            val tempPaint = input.paints.dominantTempTextPaint
            val stationPaint = input.paints.dominantStationTextPaint
            val timePaint = input.paints.dominantTimeTextPaint
            fun paintFor(part: DominantStationLabel.Part, scale: Float): Paint =
                when (part) {
                    DominantStationLabel.Part.TEMPERATURE -> scaledPaint(tempPaint, scale)
                    DominantStationLabel.Part.TIME -> scaledPaint(timePaint, scale)
                    DominantStationLabel.Part.STATION,
                    DominantStationLabel.Part.AT,
                    DominantStationLabel.Part.AMPM,
                    DominantStationLabel.Part.SOURCE_PREFIX -> scaledPaint(stationPaint, scale)
                }
            val scaled =
                DominantStationLabel.placeWithFontFallback(
                    text = text,
                    spanHours = spanHours,
                    plot = input.contextLabelArea(),
                    drawnBounds = input.graphObstacles(),
                    curveYsAt = { visibleCurveYs(input, it, ghostVisible) },
                    metricsForScale = { scale ->
                        val widths =
                            dominantStationLabel.segments.map { segment ->
                                paintFor(segment.part, scale).measureText(segment.text)
                            }
                        val tempPaintScaled = paintFor(DominantStationLabel.Part.TEMPERATURE, scale)
                        GraphEmptySpaceFinder.Metrics(
                            width = widths.sum(),
                            ascent = TemperatureGraphStyle.fontAscent(tempPaintScaled),
                            descent = TemperatureGraphStyle.fontDescent(tempPaintScaled),
                        )
                    },
                    padPx = input.scaledDpToPx(DOMINANT_STATION_LABEL_PAD_DP),
                    vetoBounds = input.labelVetoBounds(),
                    nowIndicatorVisible = nowIndicatorVisible,
                )
            if (scaled != null) {
                val placement = scaled.placement
                dominantPlacement = placement
                var x = placement.box.left
                dominantStationLabel.segments.forEach { segment ->
                    val paint = paintFor(segment.part, scaled.fontScale)
                    input.canvas.drawText(segment.text, x, placement.baselineY, paint)
                    x += paint.measureText(segment.text)
                }
                input.obstacles.add(
                    TemperatureGraphObstacleType.DOMINANT_STATION,
                    placement.box.toRectF(),
                )
                reason = "drawn"
                dominantFontScale = scaled.fontScale
            } else {
                reason = "no_empty_band"
            }
        }
        input.onDominantStationPlaced?.invoke(
            DominantStationDebug(
                reason = reason,
                text = text,
                box = dominantPlacement?.box?.toRectF(),
                centerX = dominantPlacement?.centerX,
                baselineY = dominantPlacement?.baselineY,
                navArrowBounds = input.navArrowVeto().map { it.toRectF() },
                topPx = input.headerBandBottomPx,
            ),
        )
        // Mirrors the desktop DominantStationDiag. Placement-side reasons only: the upstream
        // no_contribution/synthetic/format_null gate lives in TemperatureStateResolver.
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.v(
                TAG,
                "DominantStationDiag: reason=$reason spanH=$spanHours maxSpanH=${DominantStationLabel.MAX_HOURS_SPAN} topPx=${input.headerBandBottomPx.roundToInt()} " +
                    "text=${text ?: "null"} fontScale=$dominantFontScale drawnBounds=${input.obstacles.bounds().size} " +
                    "plotW=${input.widthPx} plotH=${(input.graphBottom - input.graphTop).roundToInt()}" +
                    (dominantPlacement?.let {
                        " boxLeft=${it.box.left.roundToInt()} boxRight=${it.box.right.roundToInt()} " +
                            "centerX=${it.centerX.roundToInt()} baselineY=${it.baselineY.roundToInt()} boxW=${it.box.width.roundToInt()}"
                    } ?: ""),
            )
        }
    }

    private fun scaledPaint(base: Paint, scale: Float): Paint =
        if (scale == 1f) base else Paint(base).apply { textSize = base.textSize * scale }

    fun placeGhostLineLabel(
        input: Input,
        hours: List<HourData>,
    ) {
        if (
            !TemperatureGraphSeriesRenderer.shouldRenderGhostLine(
                TemperatureGraphSeriesRenderer.GhostGateInput(
                    hours = hours,
                    currentTime = input.currentTime,
                    fetchDotX = input.series.fetchDotX,
                    widthPx = input.widthPx,
                    nowIndicatorVisible = input.series.nowIndicatorVisible,
                    appliedDelta = input.appliedDelta,
                ),
            )
        ) {
            return
        }
        if (hours.size < 2 || input.series.expectedPoints.size != hours.size) return
        val fetchDotX = requireNotNull(input.series.fetchDotX)
        val spanHours = Duration.between(hours.first().dateTime, hours.last().dateTime).toHours()
        val candidates =
            hours.indices.mapNotNull { index ->
                val (x, ghostY) = input.series.expectedPoints[index]
                if (x <= fetchDotX + X_COORDINATE_MATCH_TOLERANCE) return@mapNotNull null
                val expectedTemp = input.series.expectedTemps[index]
                if (!expectedTemp.isFinite()) return@mapNotNull null
                GhostLineLabel.Candidate(
                    x = x,
                    ghostY = ghostY,
                    expectedTemp =
                        if (input.useCelsius) {
                            TempUtils.fahrenheitToCelsius(expectedTemp)
                        } else {
                            expectedTemp
                        },
                    hasHourLabel = hours[index].showLabel,
                )
            }
        if (candidates.isEmpty()) return

        val paint = input.paints.ghostLineLabelPaint
        val placements =
            GhostLineLabel.placeAll(
                candidates = candidates,
                spanHours = spanHours,
                plot = input.labelArea(),
                ghostLineStartX = fetchDotX,
                drawnBounds = input.graphObstacles(),
                curveYAt = { sampleVisibleCurveY(input, it) },
                metrics =
                    GhostLineLabel.Metrics(
                        width =
                            candidates.maxOf {
                                paint.measureText(GhostLineLabel.format(it.expectedTemp))
                            },
                        ascent = TemperatureGraphStyle.fontAscent(paint),
                        descent = TemperatureGraphStyle.fontDescent(paint),
                    ),
                padPx = input.scaledDpToPx(GHOST_LINE_LABEL_PAD_DP),
                gapPx = input.scaledDpToPx(GHOST_LINE_LABEL_GAP_DP),
            )
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.v(
                TAG,
                "GhostLineLabel: span=${spanHours}h candidates=[" +
                    candidates.joinToString {
                        "${it.x.roundToInt()}@${GhostLineLabel.format(it.expectedTemp)}" +
                            if (it.hasHourLabel) "*" else ""
                    } +
                    "] -> placed=${placements.size}: [" +
                    placements.joinToString { "${it.centerX.roundToInt()}=${it.text}" } +
                    "]",
            )
        }
        placements.forEach { placement ->
            input.canvas.drawText(
                placement.text,
                placement.centerX,
                placement.baselineY,
                paint,
            )
            input.obstacles.add(
                TemperatureGraphObstacleType.GHOST_LABEL,
                placement.box.toRectF(),
            )
        }
    }

    /**
     * "Actual temperature data from X" — the borrowed-actuals context annotation. Mirrors the
     * cloud-cover graph's source label, and is the LOWEST priority free-floating label: it is placed
     * after the delta, dominant-station and ghost labels. Like the dominant-station label it keeps
     * below the RemoteViews header row ([contextLabelArea]), and when no single line fits it shrinks, then wraps onto two
     * lines, else it is omitted (`DominantStationLabel.placeWrapped`). Drawn in the small actual-pink
     * station paint, matching how the cloud graph renders the same annotation.
     */
    fun placeActualsSourceLabel(
        input: Input,
        hours: List<HourData>,
        actualsSourceLabel: DominantStationLabel.LabelText?,
    ) {
        val topPx = input.headerBandBottomPx
        val text = actualsSourceLabel?.fullText?.takeIf { it.isNotBlank() }
        val spanHours =
            if (hours.size >= 2) {
                Duration.between(hours.first().dateTime, hours.last().dateTime).toHours()
            } else {
                0L
            }
        var placed: DominantStationLabel.WrappedPlacement? = null
        val reason: String
        if (actualsSourceLabel == null || text == null) {
            reason = "no_text"
        } else if (hours.size < 2) {
            reason = "too_few_hours"
        } else if (spanHours > DominantStationLabel.MAX_HOURS_SPAN) {
            reason = "span_too_wide"
        } else {
            val ghostVisible = ghostLineVisible(input, hours)
            val stationPaint = input.paints.dominantStationTextPaint
            val prefixPaint = input.paints.actualsSourcePrefixTextPaint
            fun paintFor(part: DominantStationLabel.Part, scale: Float): Paint =
                when (part) {
                    DominantStationLabel.Part.SOURCE_PREFIX -> scaledPaint(prefixPaint, scale)
                    else -> scaledPaint(stationPaint, scale)
                }
            placed =
                DominantStationLabel.placeWrapped(
                    label = actualsSourceLabel,
                    spanHours = spanHours,
                    plot = input.contextLabelArea(),
                    drawnBounds = input.graphObstacles(),
                    curveYsAt = { visibleCurveYs(input, it, ghostVisible) },
                    measureLine = { segments, scale ->
                        val stationPaintScaled = paintFor(DominantStationLabel.Part.STATION, scale)
                        GraphEmptySpaceFinder.Metrics(
                            width = segments.sumOf { paintFor(it.part, scale).measureText(it.text).toDouble() }.toFloat(),
                            ascent = TemperatureGraphStyle.fontAscent(stationPaintScaled),
                            descent = TemperatureGraphStyle.fontDescent(stationPaintScaled),
                        )
                    },
                    padPx = input.scaledDpToPx(DOMINANT_STATION_LABEL_PAD_DP),
                    vetoBounds = input.labelVetoBounds(),
                )
            if (placed != null) {
                placed.lines.forEach { line ->
                    var x = line.left
                    line.segments.forEach { segment ->
                        val paint = paintFor(segment.part, placed.fontScale)
                        input.canvas.drawText(segment.text, x, line.baselineY, paint)
                        x += paint.measureText(segment.text)
                    }
                }
                input.obstacles.add(
                    TemperatureGraphObstacleType.ACTUALS_SOURCE,
                    placed.placement.box.toRectF(),
                )
                reason = "drawn"
            } else {
                reason = "no_empty_band"
            }
        }
        val placement = placed?.placement
        input.onActualsSourcePlaced?.invoke(
            ActualsSourceDebug(
                reason = reason,
                text = text,
                box = placement?.box?.toRectF(),
                centerX = placement?.centerX,
                baselineY = placement?.baselineY,
                navArrowBounds = input.navArrowVeto().map { it.toRectF() },
                topPx = topPx,
                lines = placed?.lines?.map { it.text } ?: emptyList(),
                fontScale = placed?.fontScale ?: 1f,
            ),
        )
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.v(
                TAG,
                "ActualsSourceDiag: reason=$reason spanH=$spanHours maxSpanH=${DominantStationLabel.MAX_HOURS_SPAN} " +
                    "text=${text ?: "null"} topPx=${topPx.roundToInt()} fontScale=${placed?.fontScale ?: 1f} " +
                    "lines=${placed?.lines?.map { it.text } ?: emptyList<String>()} drawnBounds=${input.obstacles.bounds().size}" +
                    (placement?.let {
                        " boxLeft=${it.box.left.roundToInt()} boxRight=${it.box.right.roundToInt()} " +
                            "boxTop=${it.box.top.roundToInt()} boxBottom=${it.box.bottom.roundToInt()}"
                    } ?: ""),
            )
        }
    }

    /**
     * Tiny `— Dew point` legend for tall / fullscreen graphs (`plans/261227-hourly-dew-point-legend.md`).
     * Lowest priority: placed last via shared [DewPointLegend.place], gated by plot height
     * (`>= 180 dp`) and visible dew-point curve inside `[minTemp, maxTemp]`.
     */
    fun placeDewPointLegend(
        input: Input,
        hours: List<HourData>,
        dewPointSeries: DewPointSeries.Series,
    ) {
        if (hours.size < 2 || dewPointSeries.isEmpty) {
            input.onDewPointLegendPlaced?.invoke(null)
            return
        }
        val zone = java.time.ZoneId.systemDefault()
        val windowStartMs = hours.first().dateTime.atZone(zone).toInstant().toEpochMilli()
        val windowEndMs = hours.last().dateTime.atZone(zone).toInstant().toEpochMilli()
        val maxTemp = input.minTemp + input.tempRange
        val plotHeightDp = input.graphHeight / (input.density * input.bitmapScale).coerceAtLeast(0.01f)
        val labelText = input.context.getString(R.string.dew_point_legend)

        val alphaInt = (DewPointLegend.ALPHA * 255f).roundToInt().coerceIn(0, 255)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.LEFT
            textSize = DewPointLegend.FONT_SIZE_SP * input.unitScalePx
            color = DewPointSeries.LINE_ARGB
            alpha = alphaInt
            setShadowLayer(2f * input.unitScalePx, 0f, 1f * input.unitScalePx, 0xB3000000.toInt())
        }
        val ghostVisible = ghostLineVisible(input, hours)
        val spanMs = (windowEndMs - windowStartMs).coerceAtLeast(1L)
        val widthF = input.widthPx.toFloat().coerceAtLeast(1f)
        val placed = DewPointLegend.place(
            text = labelText,
            series = dewPointSeries,
            plotHeightDp = plotHeightDp,
            windowStartMs = windowStartMs,
            windowEndMs = windowEndMs,
            minTemp = input.minTemp,
            maxTemp = maxTemp,
            plot = input.contextLabelArea(),
            drawnBounds = input.graphObstacles(),
            curveYsAt = { x ->
                val baseYs = visibleCurveYs(input, x, ghostVisible)
                val ms = windowStartMs + ((x / widthF) * spanMs).toLong()
                val dewY = DewPointSeries.pointAt(dewPointSeries, ms)?.let { pt ->
                    val y = input.tempToY(pt.dewPointF)
                    y.takeIf { it in input.graphTop..input.graphBottom }
                }
                if (dewY != null) baseYs + dewY else baseYs
            },
            textMetrics = GraphEmptySpaceFinder.Metrics(
                width = textPaint.measureText(labelText),
                ascent = TemperatureGraphStyle.fontAscent(textPaint),
                descent = TemperatureGraphStyle.fontDescent(textPaint),
            ),
            swatchWidthPx = input.scaledDpToPx(DewPointLegend.SWATCH_WIDTH_DP),
            swatchGapPx = input.scaledDpToPx(DewPointLegend.SWATCH_GAP_DP),
            padPx = input.scaledDpToPx(DewPointLegend.PAD_DP),
            vetoBounds = input.labelVetoBounds(),
        )
        if (placed != null) {
            val swatchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = input.scaledDpToPx(DewPointLegend.SWATCH_STROKE_DP)
                strokeCap = Paint.Cap.ROUND
                color = DewPointSeries.LINE_ARGB
                alpha = alphaInt
            }
            input.canvas.drawLine(
                placed.swatchStartX,
                placed.swatchY,
                placed.swatchEndX,
                placed.swatchY,
                swatchPaint,
            )
            input.canvas.drawText(placed.text, placed.textLeftX, placed.textBaselineY, textPaint)
            input.obstacles.add(TemperatureGraphObstacleType.DEW_POINT_LEGEND, placed.box.toRectF())
        }
        input.onDewPointLegendPlaced?.invoke(placed)
    }

    private fun dayPaint(
        input: Input,
        isToday: Boolean,
    ): Paint =
        if (isToday) {
            input.paints.todayDayLabelPaint
        } else {
            input.paints.dayLabelTextPaint
        }

    /**
     * Every temperature line actually drawn at [x], for free-floating-label collision tests.
     *
     * Distinct from [sampleVisibleCurveY], which models the graph as ONE curve that switches from
     * observed to forecast at the transition point. That model is right for the ghost-line geometry but
     * wrong for collision: both lines are painted across their own x ranges at the same time, so a
     * one-answer sampler reports open air where the other line is. The dominant-station label shipped
     * sitting on the forecast dashes because of exactly that.
     *
     * [ghostVisible] must be the caller's own ghost-line gate result — the expected line is only painted
     * when the gate passes, and reserving space for an unpainted line loses slots for nothing.
     */
    private fun visibleCurveYs(
        input: Input,
        x: Float,
        ghostVisible: Boolean,
    ): List<Float> {
        val ys = mutableListOf<Float>()
        // The forecast line spans the whole window.
        if (input.series.forecastPoints.isNotEmpty()) {
            ys.add(TemperatureGraphSeriesResolver.interpolateYAtX(input.series.forecastPoints, x))
        }
        // The observed line spans from its first real sample to the transition (the fetch dot).
        val transitionX = input.series.transitionX
        val firstActualX = input.series.actualVisiblePoints.firstOrNull()?.first
        if (transitionX != null && firstActualX != null && x in firstActualX..transitionX) {
            ys.add(TemperatureGraphSeriesResolver.interpolateYAtX(input.series.actualVisiblePoints, x))
        }
        // The ghost (expected) line starts at the fetch dot and runs to the right edge.
        val fetchDotX = input.series.fetchDotX
        if (ghostVisible && fetchDotX != null && x >= fetchDotX && input.series.expectedPoints.isNotEmpty()) {
            ys.add(TemperatureGraphSeriesResolver.interpolateYAtX(input.series.expectedPoints, x))
        }
        return ys
    }

    /** The ghost-line gate, so [visibleCurveYs] knows whether the expected line is on the canvas. */
    private fun ghostLineVisible(input: Input, hours: List<HourData>): Boolean =
        TemperatureGraphSeriesRenderer.shouldRenderGhostLine(
            TemperatureGraphSeriesRenderer.GhostGateInput(
                hours = hours,
                currentTime = input.currentTime,
                fetchDotX = input.series.fetchDotX,
                widthPx = input.widthPx,
                nowIndicatorVisible = input.series.nowIndicatorVisible,
                appliedDelta = input.appliedDelta,
            ),
        )

    private fun sampleVisibleCurveY(
        input: Input,
        x: Float,
    ): Float? {
        val firstActualX = input.series.actualVisiblePoints.firstOrNull()?.first
        val useActual =
            input.series.transitionX != null &&
                firstActualX != null &&
                x in firstActualX..input.series.transitionX
        val points =
            if (useActual) {
                input.series.actualVisiblePoints
            } else {
                input.series.forecastPoints
            }
        if (points.isEmpty()) return null
        return TemperatureGraphSeriesResolver.interpolateYAtX(points, x)
    }

    private fun Input.graphObstacles(): List<GraphRect> =
        obstacles.bounds().map { GraphRect(it.left, it.top, it.right, it.bottom) }

    /**
     * Where free-floating labels may go: the shared label area, from the bitmap top (not the plot
     * top) down to the plot bottom. Value and ghost labels do not avoid the header row over that strip
     * (`da576280`); the context annotations use [contextLabelArea] instead.
     */
    private fun Input.labelArea(): GraphRect = GraphLabelArea.rect(widthPx.toFloat(), graphBottom)

    /**
     * [labelArea] below the header band ([Input.headerBandBottomPx]): where the free-floating
     * empty-space annotations (forecast delta, dominant station, actuals source) search, so none of
     * them is drawn under the header row (`plans/261106-actuals-source-label-clears-header.md`,
     * `plans/261208-hourly-graph-header-scale-and-day-label-consistency.md`).
     */
    private fun Input.contextLabelArea(): GraphRect =
        GraphLabelArea.contextRect(widthPx.toFloat(), graphBottom, headerBandBottomPx)

    /**
     * Every obstacle a free-floating label must not be drawn *across* but need not keep clear of:
     * the NOW line plus the nav arrows. Both are invisible to [graphObstacles] — NOW because it is a
     * vertical that `curveYsAt` cannot express, the arrows because they are RemoteViews children
     * composited over this bitmap rather than ink on it.
     */
    private fun Input.labelVetoBounds(): List<GraphRect> = nowLineVeto() + navArrowVeto()

    /** The arrows as veto rects, also surfaced on [DominantStationDebug] so tests need not guess. */
    private fun Input.navArrowVeto(): List<GraphRect> =
        NavArrowGeometry.arrowBounds(
            plot = GraphRect(0f, graphTop, widthPx.toFloat(), graphBottom),
            density = density * bitmapScale,
            visibility = navArrowVisibility,
        )

    /**
     * The dashed NOW line as a veto rectangle for the free-floating label searches, or empty when the
     * indicator is off-window. Not in [graphObstacles] on purpose: this must block a label drawn ACROSS
     * it without repelling one drawn beside it — see [NowIndicatorGeometry.nowLineBounds].
     */
    private fun Input.nowLineVeto(): List<GraphRect> {
        val nowX = series.nowX?.takeIf { series.nowIndicatorVisible } ?: return emptyList()
        return listOf(
            NowIndicatorGeometry.nowLineBounds(
                nowX = nowX,
                graphTop = graphTop,
                graphHeight = graphHeight,
                halfWidthPx = paints.currentTimePaint.strokeWidth.coerceAtLeast(1f),
            ),
        )
    }

    private fun GraphRect.toRectF(): RectF = RectF(left, top, right, bottom)
}
