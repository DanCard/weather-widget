package com.weatherwidget.widget

import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import android.content.Context
import com.weatherwidget.R
import android.graphics.*
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.weatherwidget.widget.handlers.CloudCoverDiagnosticRow
import com.weatherwidget.widget.handlers.HeaderConstants
import com.weatherwidget.widget.handlers.PriorBarDiagnosticRow
import java.time.LocalDate

object DailyForecastGraphRenderer {
    private const val TAG = "DailyGraphRenderer"

    private inline fun debug(msg: () -> String) {
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.v(TAG, msg())
        }
    }

    private const val HEADER_RAIN_OVERLAP_TOLERANCE_DP = 4f
    // Edge margin (dp) used in three places: triple-bar spacing, today-panel horizontal padding,
    // and header-rain overlap detection. Named once so the three stay in sync.
    private const val COLUMN_EDGE_MARGIN_DP = 2f

    // Today-column emphasis (frosted-glass panel + touching triple bars) is shared with desktop via
    // com.weatherwidget.shared.graph.TodayColumnHighlight — see it for the geometry/styling constants.

    /**
     * Fired once for each bar drawn, for testing and debugging.
     */
    data class BarDrawnDebug(
        val date: LocalDate,
        val barType: String,
        val highY: Float,
        val lowY: Float,
        val centerX: Float,
        val color: Int,
        val adaptiveSegments: Boolean = false,
        /** Drawn with the StandInBarStyle dash (borrowed history / stale snapshot). */
        val dashed: Boolean = false,
    )

    enum class RainLabelKind {
        DAY,
        NIGHT,
        /** The day label's peak hour ("1pm"), drawn on top of it. */
        PEAK,
    }

    data class DailyRainLabelPlacement(
        val date: LocalDate,
        val text: String,
        val placement: String,
        val kind: RainLabelKind,
        val centerX: Float,
        val leftX: Float = Float.NaN,
        val rightX: Float = Float.NaN,
        val baselineY: Float,
        val topY: Float = Float.NaN,
        val bottomY: Float = Float.NaN,
        val anchorTopY: Float = Float.NaN,
        val anchorBaselineY: Float = Float.NaN,
        /** DAY: top of the chance + peak stack before the ceiling clamp (DailyTopStack headroom). */
        val rawTopY: Float = Float.NaN,
    )

    data class DailyGraphRenderResult(
        val bitmap: Bitmap,
        val rainLabelPlacements: List<DailyRainLabelPlacement>,
        val todayOverlayPlacements: List<TodayOverlayPlacementDebug> = emptyList(),
        /** Null when no header was painted (no header data, or no days to draw). */
        val paintedHeader: PaintedHeaderCluster? = null,
    )

    /**
     * The left-cluster pieces the bitmap header actually painted. The RemoteViews row under it must
     * reserve width for exactly these, or its tap zones drift off the painted text.
     */
    data class PaintedHeaderCluster(
        val icon: Boolean,
        val temp: Boolean,
        val delta: Boolean,
        val deltaLabel: Boolean,
        val rain: Boolean,
    )

    data class TodayOverlayRenderData(
        val deltaValueText: String? = null,
        val deltaCaptionText: String? = null,
        val deltaColorArgb: Int = 0xE6FFFFFF.toInt(),
        val dominantTempText: String? = null,
        /**
         * Zone each overlay block occupied on this widget's previous render, keyed by block key.
         * Feeds the planner's hysteresis: the obstacles it avoids are labels that shift as
         * temperatures change, and without this a sub-pixel move can migrate a block between zones
         * between renders. Empty on the first render of a widget.
         */
        val previousZones: Map<String, com.weatherwidget.shared.graph.TodayColumnOverlayPlanner.Zone> =
            emptyMap(),
    )

    data class TodayOverlayPlacementDebug(
        val key: String,
        val text: String,
        val zone: String,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val mainTextSizePx: Float,
        val fromLastResort: Boolean = false,
    )

    data class HeaderDrawnDebug(
        val dateText: String?,
        val dateSuppressedForRainOverlap: Boolean,
    )

    data class DayLabelDrawnDebug(
        val date: LocalDate,
        val text: String,
        val centerX: Float,
        val baselineY: Float,
        val leftX: Float,
        val rightX: Float,
        val textSize: Float,
        val dateSubLabel: String? = null,
        val dateSubLabelBaselineY: Float? = null,
    )

    /** Renderer-owned precipitation inputs: visible label text and its sizing probability. */
    data class RainLabelData(
        /** Daytime precipitation probability, 0–100 (percentage). Divided by 100 internally for font scaling. */
        val dailyPrecipProbability: Int? = null,
        /** Nighttime precipitation probability, 0–100 (percentage). Divided by 100 internally for font scaling. */
        val nighttimePrecipProbability: Int? = null,
        val dailyRainLabelText: String? = null,
        /** When the daytime chance peaks ("1pm"), drawn above [dailyRainLabelText]; null = none. */
        val dailyRainPeakLabelText: String? = null,
        /** What radar saw, drawn small above the peak hour (shared DailyColumn.dailyRainRadarLabelText). */
        val dailyRainRadarLabelText: String? = null,
        /** What radar saw at night, tiny above the night % (shared DailyColumn.nightRainRadarLabelText). */
        val nightRainRadarLabelText: String? = null,
        val nightRainLabelText: String? = null,
        /** The day / night label is what radar saw (DailyColumn): drawn in RadarRain.LABEL_ARGB. */
        val dailyRainLabelIsRadar: Boolean = false,
        val nightRainLabelIsRadar: Boolean = false,
        /** Radar's estimated amount and the gauge amount the labels read: they size by amount (DailyColumn). */
        val dailyRainRadarMm: Float = 0f,
        val nightRainRadarMm: Float = 0f,
        val dailyRainMeasuredMm: Float? = null,
        val nightRainMeasuredMm: Float? = null,
    )

    data class HeaderRenderData(
        val iconRes: Int? = null,
        val currentTempText: String? = null,
        val deltaText: String? = null,
        val deltaColor: Int = 0xFFFF6B35.toInt(),
        /** "from yest" after the delta when the shared fit kept it; the painted geometry has the last word. */
        val deltaLabelText: String? = null,
        val precipText: String? = null,
        val precipColor: Int = 0xFF5AC8FA.toInt(),
        val precipTextSizeDp: Float = HeaderConstants.PRECIP_TEXT_BASE_SIZE_DP,
        val fogLiftText: String? = null,
        val dateText: String? = null,
        val apiSourceText: String? = null,
        val apiTextSizeDp: Float = 12.6f,
        val settingsIconRes: Int = 0,
        val showIcon: Boolean = true,
        val showDelta: Boolean = true,
        val showPrecip: Boolean = true,
        val showFogLift: Boolean = false,
        /** Scale applied to header icons and fonts on wide widgets (1.0 = normal, 1.35 = wide). */
        val headerScale: Float = 1f,
        /**
         * Width in **unscaled dp** of the centred RemoteViews icon pair (observations / forecast
         * history) overlaid on the daily header, or 0f when those icons are absent or placed
         * inline in the left cluster. Raw dp like every other metric here — the renderer applies
         * its own `labelScale`. Non-zero reserves the centre so the painted date steps aside
         * instead of drawing under them — see [DailyForecastHeaderRenderer.resolveDateDrawX].
         */
        val centerIconsWidthDp: Float = 0f,
        /** Left edge of those buttons, as a fraction of the width (`HeaderFit.buttonsSpan`). */
        val centerIconsLeftFraction: Float = 0.5f,
        /** Left edge of the date, as a fraction of the width (`HeaderFit.dateLeft`); null: no date. */
        val dateLeftFraction: Float? = null,
    )

    data class DayData(
        override val date: LocalDate,
        val label: String,
        val solidLineHigh: Float?,
        val solidLineLow: Float?,
        val bottomStackLow: Float? = null,
        val iconRes: Int? = null,
        val isSunny: Boolean = false,
        val isRainy: Boolean = false,
        val isMixed: Boolean = false,
        override val isToday: Boolean = false,
        override val isPast: Boolean = false,
        override val isClimateNormal: Boolean = false,
        override val isSourceGapFallback: Boolean = false,
        /** True when this past day's solid line is a promoted forecast (no actuals) — render as forecast. */
        val solidIsForecastFallback: Boolean = false,
        val dashedLineHigh: Float? = null,
        val dashedLineLow: Float? = null,
        val rainData: RainLabelData = RainLabelData(),
        val columnIndex: Int? = null,
        val isTodayForecastFallback: Boolean = false,
        /**
         * True when today's [solidLineLow] is a genuinely observed low from daily history.
         * False means it is a forecast stand-in (forecast-only sources like Open-Meteo) —
         * renderers must not style the low label as an observed actual (red thermostat
         * color). See DailyActualsEstimator.TodayTripleLineValues.hasActualLow.
         */
        val todayHasActualLow: Boolean = false,
        override val snapshotHigh: Float? = null,
        override val snapshotLow: Float? = null,
        val snapshotIconRes: Int? = null,
        /** The "yesterday's forecast" bar's rain chance (shared AdaptiveBarStrokes.priorBarRainPercent). */
        val priorBarRainPercent: Int? = null,
        val ghostLineHigh: Float? = null,
        override val cloudCoverRatioOverride: Float? = null,
        /** Morning fog ellipse (shared DailyMorningFog / FogPatch) and the temperatures it spans. */
        val fog: com.weatherwidget.shared.fog.MorningFog? = null,
        val fogLowTemp: Float? = null,
        val fogHighTemp: Float? = null,
        override val daysFromToday: Int = 0,
        /** Local hour-of-day (0–23) for the today column's actual-tracking cutoffs; null = legacy. */
        val nowHour: Int? = null,
        /**
         * The left ("yesterday's forecast") bar is a stand-in — drawn dashed (StandInBarStyle): today's
         * or a future day's pick last confirmed over 48 h before its anchor, or a past day's side fetched after it.
         */
        override val snapshotIsStale: Boolean = false,
        /** Shared DailyColumn.futurePriorBarDrawn: a future column draws its "forecast from 24 h ago" left bar. */
        override val futurePriorBarDrawn: Boolean = false,
        /** Compact prior-bar provenance from shared DailyColumn.priorBarDiag. */
        override val priorBarDiag: String? = null,
        /** Structural prior-bar signature from shared DailyColumn.priorBarSignature. */
        override val priorBarSignature: String? = null,
        /** A past day's right (settled forecast) bar has a fallback side (PastDayForecastOverlay) — dashed. */
        val forecastIsFallback: Boolean = false,
        /** This past day's actuals were measured at a previous site (PreviousSiteHistory) — drawn dashed. */
        val actualsFromOtherSite: Boolean = false,
        /** Shared DailyColumn.printsWholeDegrees: a future provider forecast prints whole degrees. */
        val printsWholeDegrees: Boolean = false,
        /** [printsWholeDegrees] for the high label (shared DailyColumn.printsWholeHighDegrees). */
        val printsWholeHighDegrees: Boolean = printsWholeDegrees,
        /** The high is the climate normal's: the bar's top half is green (shared AdaptiveBarStrokes). */
        val highIsClimateNormal: Boolean = false,
    ) : CloudCoverDiagnosticRow, PriorBarDiagnosticRow

    /** Drawn column hit-test box for direct touch routing in full-screen mode. */
    data class DailyColumnHitBox(
        val date: java.time.LocalDate,
        val leftPx: Float,
        val rightPx: Float,
        val midYPx: Float,
        val bottomBandTopPx: Float,
        val iconRes: Int? = null,
    )

    fun renderGraph(
        context: Context,
        days: List<DayData>,
        widthPx: Int,
        heightPx: Int,
        bitmapScale: Float = 1f,
        numColumns: Int = 0,
        job: Job? = null,
        onBarDrawn: ((BarDrawnDebug) -> Unit)? = null,
        onRainLabelDrawn: ((DailyRainLabelPlacement) -> Unit)? = null,
        onDayLabelDrawn: ((DayLabelDrawnDebug) -> Unit)? = null,
        headerData: HeaderRenderData? = null,
        showErrorWatermark: Boolean = false,
        errorSourceLabel: String? = null,
        errorCode: String? = null,
        errorFailureTimeMs: Long? = null,
        errorBannerSinceMs: Long? = null,
        onHeaderDrawn: ((HeaderDrawnDebug) -> Unit)? = null,
        useLargeTodayOverlay: Boolean = false,
        todayOverlayData: TodayOverlayRenderData? = null,
        useCelsius: Boolean,
        errorRetryAtMs: Long? = null,
        onColumnsPlaced: ((List<DailyColumnHitBox>) -> Unit)? = null,
    ): DailyGraphRenderResult {
        job?.ensureActive()
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        if (days.isEmpty()) {
            Log.w(TAG, "renderGraph: empty days list, returning blank bitmap (${widthPx}x${heightPx})")
            if (showErrorWatermark) {
                val watermarkDensity = context.resources.displayMetrics.density * bitmapScale
                GraphFailureWatermarkRenderer.drawLocalized(
                    context, canvas, widthPx.toFloat(), heightPx.toFloat(), watermarkDensity,
                    errorSourceLabel, errorCode, errorFailureTimeMs, errorBannerSinceMs, errorRetryAtMs,
                )
            }
            return DailyGraphRenderResult(bitmap, emptyList())
        }

        val columns = if (numColumns > 0) numColumns else days.size
        val normalized = DailyGraphInputNormalizer.normalize(days, columns)
        val normalizedDays = normalized.days.map { it.day }
        normalized.rejectedTemperatures.firstOrNull()?.let { first ->
            Log.w(
                TAG,
                "renderGraph: rejected ${normalized.rejectedTemperatures.size} invalid temperature(s)" +
                    " firstDate=${first.date} firstField=${first.field} firstValue=${first.value}",
            )
        }
        normalized.columnClamps.firstOrNull()?.let { first ->
            Log.w(
                TAG,
                "renderGraph: clamped ${normalized.columnClamps.size} column index(es)" +
                    " firstDate=${first.date} requested=${first.requestedColumn} resolved=${first.resolvedColumn}" +
                    " columns=$columns",
            )
        }
        normalized.columnCollisions.firstOrNull()?.let { first ->
            Log.w(
                TAG,
                "renderGraph: skipped ${normalized.columnCollisions.size} duplicate resolved column(s)" +
                    " firstColumn=${first.resolvedColumn} retainedDate=${first.retainedDate}" +
                    " skippedDate=${first.skippedDate}",
            )
        }
        fun resolveLayout(graphTopPx: Float?, labelCeilingPx: Float?) =
            DailyGraphLayoutResolver.resolve(
                days = normalizedDays,
                widthPx = widthPx,
                heightPx = heightPx,
                columns = columns,
                bitmapScale = bitmapScale,
                density = context.resources.displayMetrics.density,
                useCelsius = useCelsius,
                todayColumnIndex =
                    normalized.days.firstOrNull { it.day.isToday }?.resolvedColumn,
                useLargeTodayOverlay = useLargeTodayOverlay,
                graphTopPx = graphTopPx,
                labelCeilingPx = labelCeilingPx,
            )
        // Lay the bars and top labels out once on the provisional layout, then solve the graph top
        // so every column's labels stay below the shared DailyTopStack ceiling.
        val provisionalLayout = resolveLayout(graphTopPx = null, labelCeilingPx = null)
        val headerBottom =
            headerData?.let {
                DailyForecastHeaderRenderer.resolveHeaderInkBottom(it, widthPx, provisionalLayout, 0f, widthPx.toFloat())
            } ?: 0f
        val (topStack, topSolution) =
            com.weatherwidget.shared.graph.DailyTopStack.resolve(
                platform = "android",
                headerBottomPx = headerBottom,
                headerHeightPx = headerBottom,
                graphBottom = provisionalLayout.graphBottom,
                columns = measureTopHeadroom(context, normalized.days, provisionalLayout, widthPx, heightPx),
            )
        job?.ensureActive()
        val layout = resolveLayout(graphTopPx = topSolution.graphTop, labelCeilingPx = topStack.labelCeiling)
        val paints = DailyGraphPaintCache.get(layout)

        debug { "renderGraph: days=${normalizedDays.size}, minTemp=${layout.minTemp}, maxTemp=${layout.maxTemp}, widthPx=$widthPx, heightPx=$heightPx" }

        // Per-day cache of the daytime rain-label geometry populated by the typed placement
        // observer. Header collision checks reuse exactly what was drawn rather than measuring the
        // text and resolving placement a second time.
        val rainLabelPlacements = mutableListOf<DailyRainLabelPlacement>()
        val drawnDailyRainLabelByDate = mutableMapOf<java.time.LocalDate, DailyRainLabelPlacement>()
        val collectAndEmitRainLabel: (DailyRainLabelPlacement) -> Unit = { placement ->
            rainLabelPlacements += placement
            if (placement.kind == RainLabelKind.DAY) {
                drawnDailyRainLabelByDate[placement.date] = placement
            }
            onRainLabelDrawn?.invoke(placement)
        }
        val todayBars = mutableListOf<BarDrawnDebug>()
        val todayHighLabelBounds = mutableListOf<RectF>()
        var todayColumnBounds: DailyColumnRenderer.DrawnBounds? = null
        val columnBoundsByColumn = mutableMapOf<Int, DailyColumnRenderer.DrawnBounds>()

        normalized.days.forEach { normalizedDay ->
            job?.ensureActive()
            val day = normalizedDay.day
            val columnIndex = normalizedDay.resolvedColumn
            val centerX = layout.columnCenter(columnIndex)

            // Frosted-glass focal panel BEHIND today's triple-bar column (drawn before the bars so it
            // sits underneath them and their labels); omitted when Today draws visible morning fog so
            // the ~12% white panel doesn't mask faint mist against the dark background.
            if (day.isToday && com.weatherwidget.shared.graph.TodayColumnHighlight.shouldDrawPanel(day.fog)) {
                DailyBarRenderer.drawTodayHighlightPanel(canvas, centerX, layout, paints)
            }

            // Bars first, then column content (weather icon, low/day labels) so the icon
            // and labels render on top of any bar geometry that might overlap them.
            val highLabelBounds =
                DailyBarRenderer.drawDayBars(
                    canvas,
                    day,
                    centerX,
                    layout,
                    paints,
                ) { drawn ->
                    if (day.isToday) todayBars += drawn
                    onBarDrawn?.invoke(drawn)
                }
            if (day.isToday) todayHighLabelBounds += highLabelBounds
            val drawnColumnBounds = DailyColumnRenderer.draw(
                canvas,
                context,
                day,
                centerX,
                layout,
                paints,
                collectAndEmitRainLabel,
                onDayLabelDrawn,
            )
            if (day.isToday) todayColumnBounds = drawnColumnBounds
            columnBoundsByColumn[columnIndex] = drawnColumnBounds
        }
        onColumnsPlaced?.invoke(
            normalized.days.map { nd ->
                val colIdx = nd.resolvedColumn
                val left = layout.columnLefts[colIdx]
                val right = left + layout.columnWidth(colIdx)
                val bottomTop = columnBoundsByColumn[colIdx]?.icon?.top ?: (heightPx * 0.72f)
                DailyColumnHitBox(
                    date = nd.day.date,
                    leftPx = left,
                    rightPx = right,
                    midYPx = heightPx / 2f,
                    bottomBandTopPx = bottomTop,
                    iconRes = nd.day.iconRes,
                )
            },
        )
        // Second pass: Today's large overlay runs before night rain labels so its drawn ink feeds
        // into Today's night-label obstacles. Both adjacent night labels (Yesterday→Today and
        // Today→Tomorrow) then route cleanly around `+1.3 fcst` / `59°` instead of getting covered
        // by it or splitting Today's BELOW stack (plans/261230-night-rain-label-avoids-today-overlay.md).
        val todayOverlayPlacements =
            if (useLargeTodayOverlay && todayOverlayData != null) {
                val todayDay = normalizedDays.firstOrNull { it.isToday }
                val todayIndex = layout.todayColumnIndex
                val columnBounds = todayColumnBounds
                if (todayDay != null && todayIndex != null && columnBounds != null) {
                    val overlayResult = TodayColumnOverlayRenderer.draw(
                        canvas = canvas,
                        data = todayOverlayData,
                        layout = layout,
                        todayColumnIndex = todayIndex,
                        todayBars = todayBars,
                        highLabelBounds = todayHighLabelBounds,
                        columnBounds = columnBounds,
                        rainPlacements = rainLabelPlacements.filter { it.date == todayDay.date },
                        // How far the header intrudes over THIS column specifically — measured from
                        // the pre-suppression header on purpose: the date may still be dropped
                        // below, and an item reported that is not drawn only pushes the overlay down.
                        headerInkBottom = headerData?.let {
                            DailyForecastHeaderRenderer.resolveHeaderInkBottom(
                                header = it,
                                widthPx = widthPx,
                                layout = layout,
                                xLeft = layout.columnLefts[todayIndex],
                                xRight = layout.columnLefts[todayIndex] + layout.columnWidth(todayIndex),
                            )
                        },
                    )
                    if (overlayResult.inkObstacles.isNotEmpty()) {
                        columnBoundsByColumn[todayIndex] =
                            columnBounds.copy(nightObstacles = columnBounds.nightObstacles + overlayResult.inkObstacles)
                    }
                    overlayResult.placements
                } else {
                    emptyList()
                }
            } else {
                emptyList()
            }

        // Third pass: night rain labels sit between two columns, so they are placed once both
        // neighbours' low labels, icons, and Today's overlay are drawn.
        DailyForecastRainLabelRenderer.drawNightRainLabels(
            normalized.days.map { it.resolvedColumn to it.day },
            columnBoundsByColumn,
            layout,
            paints,
            collectAndEmitRainLabel,
            canvas,
        )

        val finalHeaderData = headerData?.let {
            suppressHeaderDateForRainOverlap(
                it,
                normalized.days,
                layout,
                paints,
                widthPx,
                drawnDailyRainLabelByDate,
                rainLabelPlacements.filter { it.kind == RainLabelKind.PEAK },
            )
        }
        if (finalHeaderData != null) {
            DailyForecastHeaderRenderer.drawHeader(canvas, context, finalHeaderData, widthPx, layout)
            onHeaderDrawn?.invoke(
                HeaderDrawnDebug(
                    dateText = finalHeaderData.dateText,
                    dateSuppressedForRainOverlap = !headerData.dateText.isNullOrBlank() && finalHeaderData.dateText == null,
                ),
            )
        }

        if (showErrorWatermark) {
            val watermarkDensity = context.resources.displayMetrics.density * bitmapScale
            GraphFailureWatermarkRenderer.drawLocalized(
                    context, canvas, widthPx.toFloat(), heightPx.toFloat(), watermarkDensity,
                    errorSourceLabel, errorCode, errorFailureTimeMs, errorBannerSinceMs, errorRetryAtMs,
                )
        }

        return DailyGraphRenderResult(
            bitmap,
            rainLabelPlacements.toList(),
            todayOverlayPlacements,
            finalHeaderData?.let { DailyForecastHeaderRenderer.resolvePaintedCluster(it, widthPx, layout) },
        )
    }

    /**
     * Each column's top-label need for the shared DailyTopStack: draws the bars and column content
     * once onto a [MeasureOnlyCanvas] (layout runs, nothing is drawn) and measures how far the topmost
     * high or day rain label reaches above the column's tallest drawn bar.
     */
    private fun measureTopHeadroom(
        context: Context,
        days: List<DailyGraphInputNormalizer.NormalizedDay>,
        layout: DailyGraphLayoutInfo,
        widthPx: Int,
        heightPx: Int,
    ): List<com.weatherwidget.shared.graph.DailyTopStack.ColumnHeadroom> {
        val paints = DailyGraphPaintCache.get(layout)
        val canvas = MeasureOnlyCanvas()
        val rainTops = mutableMapOf<LocalDate, Float>()
        val columns =
            run {
                days.mapNotNull { normalizedDay ->
                    val day = normalizedDay.day
                    val centerX = layout.columnCenter(normalizedDay.resolvedColumn)
                    val highBounds = DailyBarRenderer.drawDayBars(canvas, day, centerX, layout, paints) {}
                    DailyColumnRenderer.draw(
                        canvas, context, day, centerX, layout, paints,
                        { placement ->
                            // The unclamped stack top: a clamped label still needs its full headroom.
                            val top = placement.rawTopY.takeUnless { it.isNaN() } ?: placement.topY
                            if (placement.kind != RainLabelKind.NIGHT && !top.isNaN()) {
                                rainTops[day.date] = minOf(rainTops[day.date] ?: top, top)
                            }
                        },
                        null,
                    )
                    val barTopTemp =
                        com.weatherwidget.shared.daily.DailyAxisTemps.drawn(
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
                        ).maxOrNull() ?: return@mapNotNull null
                    val topmost =
                        (highBounds.map { it.top } + listOfNotNull(rainTops[day.date])).minOrNull()
                            ?: return@mapNotNull null
                    com.weatherwidget.shared.graph.DailyTopStack.headroom(
                        "${day.label}${day.date.dayOfMonth}", barTopTemp, layout.minTemp, layout.tempRange,
                        layout.tempToY(barTopTemp), topmost,
                    )
                }
            }
        return columns
    }

    /**
     * Unbacked canvas for the top-stack measuring pass: the renderers still lay their labels out, but
     * the draw calls are dropped, so the pass costs only measurement and never shows up as drawing.
     */
    private class MeasureOnlyCanvas : Canvas() {
        override fun drawLine(startX: Float, startY: Float, stopX: Float, stopY: Float, paint: Paint) = Unit
        override fun drawRect(left: Float, top: Float, right: Float, bottom: Float, paint: Paint) = Unit
        override fun drawRect(rect: RectF, paint: Paint) = Unit
        override fun drawRoundRect(rect: RectF, rx: Float, ry: Float, paint: Paint) = Unit
        override fun drawRoundRect(left: Float, top: Float, right: Float, bottom: Float, rx: Float, ry: Float, paint: Paint) = Unit
        override fun drawCircle(cx: Float, cy: Float, radius: Float, paint: Paint) = Unit
        override fun drawOval(oval: RectF, paint: Paint) = Unit
        override fun drawPath(path: Path, paint: Paint) = Unit
        override fun drawText(text: String, x: Float, y: Float, paint: Paint) = Unit
        override fun drawText(text: CharSequence, start: Int, end: Int, x: Float, y: Float, paint: Paint) = Unit
        override fun drawBitmap(bitmap: Bitmap, left: Float, top: Float, paint: Paint?) = Unit
    }

    private fun suppressHeaderDateForRainOverlap(
        headerData: HeaderRenderData,
        days: List<DailyGraphInputNormalizer.NormalizedDay>,
        layout: DailyGraphLayoutInfo,
        paints: DailyGraphPaintSet,
        widthPx: Int,
        // Daily rain labels actually drawn on the canvas, indexed by date. An empty map retains the
        // isolated-test fallback that resolves placement without a preceding draw pass.
        drawnDailyRainLabelByDate: Map<java.time.LocalDate, DailyRainLabelPlacement> = emptyMap(),
        drawnPeakLabels: List<DailyRainLabelPlacement> = emptyList(),
    ): HeaderRenderData {
        if (headerData.dateText.isNullOrBlank()) return headerData
        val padding = COLUMN_EDGE_MARGIN_DP.dp(layout.density)
        val dateBounds = DailyForecastHeaderRenderer.resolveHeaderDateBounds(
            header = headerData,
            widthPx = widthPx,
            layout = layout,
            extraPaddingPx = padding,
        ) ?: return headerData.also {
            // No room for the date at this width (header fit dropped it), so no rain test runs.
            Log.v(TAG, "suppressHeaderDateForRainOverlap: dateText=${headerData.dateText} skipped=date_not_laid_out widthPx=$widthPx density=${layout.density}")
        }

        days.forEach { normalizedDay ->
            val day = normalizedDay.day
            val centerX = layout.columnCenter(normalizedDay.resolvedColumn)
            // Prefer the geometry that was actually drawn. Only re-resolve when an isolated caller
            // invokes this decision without a preceding draw pass.
            val rainLabel = drawnDailyRainLabelByDate[day.date]
                ?: DailyForecastRainLabelRenderer.resolveDailyRainLabelPlacement(
                    day = day,
                    centerX = centerX,
                    layout = layout,
                    paints = paints,
                )
                ?: return@forEach
            // The peak hour ("1pm") drawn above the % reaches higher still; either one hides the date.
            (listOf(rainLabel) + drawnPeakLabels.filter { it.date == day.date }).forEach { label ->
                val bounds = RectF(label.leftX, label.topY, label.rightX, label.bottomY)
                if (hasMeaningfulHeaderRainOverlap(dateBounds, bounds, layout.density)) {
                    Log.d(
                        TAG,
                        "suppressHeaderDateForRainOverlap: dateText=${headerData.dateText} rainDate=${day.date}" +
                            " rainText=${label.text} dateBounds=$dateBounds rainBounds=$bounds" +
                            " fromCache=${drawnDailyRainLabelByDate.containsKey(day.date)}",
                    )
                    return headerData.copy(dateText = null)
                }
            }
        }
        return headerData
    }

    @VisibleForTesting
    internal fun hasMeaningfulHeaderRainOverlap(
        dateBounds: RectF,
        rainBounds: RectF,
        density: Float,
    ): Boolean {
        val overlapWidth = minOf(dateBounds.right, rainBounds.right) - maxOf(dateBounds.left, rainBounds.left)
        val overlapHeight = minOf(dateBounds.bottom, rainBounds.bottom) - maxOf(dateBounds.top, rainBounds.top)
        val tolerancePx = HEADER_RAIN_OVERLAP_TOLERANCE_DP.dp(density)
        return overlapWidth > tolerancePx && overlapHeight > tolerancePx
    }

}
