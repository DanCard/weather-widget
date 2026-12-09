package com.weatherwidget.widget

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import com.weatherwidget.shared.graph.AdaptiveBarStrokes
import com.weatherwidget.shared.graph.DualHighLabel
import com.weatherwidget.shared.graph.PriorBarSlot
import com.weatherwidget.shared.graph.StandInBarStyle
import com.weatherwidget.shared.graph.TodayColumnHighlight
import com.weatherwidget.shared.graph.TodayThermostat
import com.weatherwidget.shared.util.WeatherColors
import com.weatherwidget.util.WeatherConditionColors
import com.weatherwidget.util.WeatherIconMapper
import com.weatherwidget.widget.DailyForecastGraphRenderer.BarDrawnDebug
import com.weatherwidget.widget.DailyForecastGraphRenderer.DayData
import com.weatherwidget.widget.DailyGraphLayoutInfo
import com.weatherwidget.widget.DailyGraphPaintSet
import kotlin.math.abs

/**
 * Draws the bar layer of the daily forecast graph, including today's highlighted triple bar,
 * adaptive mixed-weather segments, forecast overlays, and the high-temperature labels attached to
 * those bars. Layout, paint caching, and the icon/rain/day-label layer remain orchestrated by
 * [DailyForecastGraphRenderer].
 *
 * Extracted as split B of `plans/260728b-dailyforecastgraphrenderer-code-review.md`.
 */
internal object DailyBarRenderer {
    private const val TAG = "DailyGraphRenderer"

    internal const val CLIMATE_OVERLAY_ALPHA = 80

    /** Offset of a non-past day's comparison overlay (none is drawn today; kept for the layout field). */
    internal const val FORECAST_BAR_OFFSET_SCALE = 0.7f
    internal const val CLIMATE_OVERLAY_WIDTH_SCALE = 0.8f

    internal val COLOR_FORECAST = 0xFF5AC8FA.toInt()
    internal val COLOR_OBSERVED_RED = WeatherConditionColors.OBSERVED
    internal val COLOR_MERCURY = WeatherColors.MERCURY
    internal val COLOR_TODAY_HIGHLIGHT = 0xFFFFFF00.toInt()
    internal val COLOR_GAP_FALLBACK = WeatherColors.CLIMATE_NORMAL_GREEN

    private inline fun debug(msg: () -> String) {
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.v(TAG, msg())
        }
    }

    /**
     * Draws the frosted-glass focal panel behind the today column. Spans the three bars horizontally
     * and the bar/icon/low-label area vertically. It is drawn separately from [drawDayBars] so the
     * caller can keep it behind every other element in the column.
     */
    internal fun drawTodayHighlightPanel(
        canvas: Canvas,
        centerX: Float,
        layout: DailyGraphLayoutInfo,
        paints: DailyGraphPaintSet,
    ) {
        val density = layout.density
        val tripleBarWidth = layout.barWidths.todayPx
        val bounds = TodayColumnHighlight.panelBounds(
            centerXPx = centerX,
            tripleBarOffsetPx = layout.tripleBarOffset,
            flankBarWidthPx = tripleBarWidth,
            dayWidthPx =
                layout.todayColumnIndex?.let(layout::columnWidth) ?: layout.dayWidth,
            graphTopPx = layout.graphTop,
            canvasHeightPx = layout.heightPx.toFloat(),
            dayLabelBandPx = layout.heightPx - layout.bottomStack.dayLabelTop,
            horizontalPaddingPx = TodayColumnHighlight.PANEL_HORIZONTAL_PADDING_DP.dp(density),
            topMarginPx = TodayColumnHighlight.PANEL_TOP_MARGIN_DP.dp(density),
        )
        val radius = TodayColumnHighlight.PANEL_CORNER_RADIUS_DP.dp(density)
        val rect = RectF(bounds.left, bounds.top, bounds.right, bounds.bottom)
        canvas.drawRoundRect(rect, radius, radius, paints.todayPanelFillPaint)
    }

    internal fun drawDayBars(
        canvas: Canvas,
        day: DayData,
        centerX: Float,
        layout: DailyGraphLayoutInfo,
        paints: DailyGraphPaintSet,
        onBarDrawn: ((BarDrawnDebug) -> Unit)?,
    ): List<RectF> {
        val highY = day.solidLineHigh?.let { layout.tempToY(it) }
        val lowY = day.solidLineLow?.let { layout.tempToY(it) }

        if (day.isToday) {
            // Mercury, ghost and bulb spans come from the shared TodayThermostat (desktop draws
            // the same shape); only the pixel minimum bar height is applied here.
            val thermostat = TodayThermostat.segments(day.solidLineHigh, day.solidLineLow, day.ghostLineHigh)
            drawTodayTripleBar(canvas, day, centerX, thermostat, layout, paints, onBarDrawn)
        } else if (highY != null || lowY != null) {
            // Past triple bar, left slot: the frozen "yesterday's forecast". Drawn first so the
            // actual sits over it, as on today's column. No bulb on past days.
            if (day.isPast) {
                drawSnapshotBar(
                    canvas = canvas,
                    day = day,
                    snapshotX = centerX - layout.pastTripleBarOffset,
                    layout = layout,
                    paintForColor = paints::pastTripleForColor,
                    barType = "PAST_SNAPSHOT",
                    onBarDrawn = onBarDrawn,
                )
            } else if (day.futurePriorBarDrawn) {
                // Opt-in "forecast from 24 h ago" (shared PriorBarSlot): the past-day width, touching
                // the unchanged forecast bar on its left.
                drawSnapshotBar(
                    canvas = canvas,
                    day = day,
                    snapshotX = centerX - layout.futurePriorBarOffset,
                    layout = layout,
                    paintForColor = paints::pastTripleForColor,
                    barType = "FUTURE_PRIOR",
                    onBarDrawn = onBarDrawn,
                )
            }
            val endpoints = resolveBarEndpoints(highY, lowY, layout.minBarHeightPx)
            if (endpoints == null) {
                Log.w(
                    TAG,
                    "drawDayBars: resolveBarEndpoints returned null despite non-null guard" +
                        " date=${day.date} highY=$highY lowY=$lowY",
                )
            } else {
                val (hY, effectiveLowY) = endpoints
                val condColor = forecastArgb(day)
                val paint = when {
                    day.isPast && !day.solidIsForecastFallback -> paints.historyBarPaint
                    day.isSourceGapFallback -> paints.gapFallbackBarPaint
                    day.isPast -> paints.pastTripleForColor(condColor)
                    else -> paints.barForColor(condColor)
                }

                debug {
                    "Bar color decision: date=${day.date}" +
                        " isPast=${day.isPast} isSunny=${day.isSunny} isRainy=${day.isRainy}" +
                        " isMixed=${day.isMixed} iconRes=${day.iconRes}" +
                        " color=${String.format("#%08X", paint.color)}" +
                        " cloudRatioOverride=${day.cloudCoverRatioOverride}"
                }
                drawWeatherAdaptiveBar(
                    canvas = canvas,
                    centerX = centerX,
                    topY = hY,
                    bottomY = effectiveLowY,
                    paint = paint,
                    day = day,
                    logPrefix = "primary",
                    allowAdaptiveSegments = !day.isPast,
                    // A source-gap stand-in keeps its own colour in the clear share, like desktop's climate normal.
                    clearArgb = if (day.isSourceGapFallback) paint.color else WeatherColors.FORECAST_SUNNY,
                    dashed = day.isPast && day.actualsFromOtherSite,
                    // A climate-normal high: green top half (shared AdaptiveBarStrokes).
                    climateTopHalf = day.highIsClimateNormal,
                )
                onBarDrawn?.invoke(
                    BarDrawnDebug(
                        day.date,
                        if (day.isPast) "HISTORY" else "FUTURE",
                        hY,
                        effectiveLowY,
                        centerX,
                        paint.color,
                        dashed = day.isPast && day.actualsFromOtherSite,
                    ),
                )
            }
        }

        if (!day.isToday && day.dashedLineHigh != null && day.dashedLineLow != null) {
            val fHighY = layout.tempToY(day.dashedLineHigh)
            val fLowY = layout.tempToY(day.dashedLineLow)
            val effectiveFLowY = clampMinBarHeight(fHighY, fLowY, layout.minBarHeightPx)

            val forecastX = centerX + comparisonOffset(day, layout)
            val condColor = forecastArgb(day)
            val overlayPaint = if (day.isClimateNormal) {
                paints.climateOverlayForColor(condColor)
            } else {
                paints.forecastForColor(condColor)
            }
            debug {
                "Overlay color decision: date=${day.date}" +
                    " isSunny=${day.isSunny} isRainy=${day.isRainy}" +
                    " isMixed=${day.isMixed} iconRes=${day.iconRes}" +
                    " color=${String.format("#%08X", condColor)}" +
                    " cloudRatioOverride=${day.cloudCoverRatioOverride}" +
                    " isClimateNormal=${day.isClimateNormal}"
            }
            drawWeatherAdaptiveBar(
                canvas = canvas,
                centerX = forecastX,
                topY = fHighY,
                bottomY = effectiveFLowY,
                paint = overlayPaint,
                day = day,
                logPrefix = "overlay",
                dashed = day.isPast && day.forecastIsFallback,
            )
            onBarDrawn?.invoke(
                BarDrawnDebug(
                    day.date,
                    "FORECAST_OVERLAY",
                    fHighY,
                    effectiveFLowY,
                    forecastX,
                    overlayPaint.color,
                    dashed = day.isPast && day.forecastIsFallback,
                ),
            )
        }

        drawMorningFog(canvas, day, centerX, layout)
        return drawHighLabels(canvas, day, centerX, highY, layout, paints)
    }

    /**
     * The see-through fog ellipse over the bars' cold end, after the bars and before the labels — the
     * shared FogPatch ovals desktop's DailyForecastGraph fills too. plans/261111-daily-bar-morning-fog.md
     */
    private fun drawMorningFog(canvas: Canvas, day: DayData, centerX: Float, layout: DailyGraphLayoutInfo) {
        val fog = day.fog ?: return
        if (!fog.isFoggy) return
        val column = layout.columnCenters.indexOfFirst { kotlin.math.abs(it - centerX) < 0.5f }
        val columnWidth = if (column >= 0) layout.columnWidth(column) else layout.dayWidth
        val barWidth = when {
            day.isToday -> layout.barWidths.todayCenterPx
            day.isPast -> layout.barWidths.pastPx
            else -> layout.barWidths.forecastPx
        }
        val ovals = com.weatherwidget.shared.fog.FogPatch.plan(
            fog, day.fogLowTemp, day.fogHighTemp, layout::tempToY, centerX, columnWidth, barWidth / 2f,
        )
        // Local, not cached on this object: renders for different widgets may run concurrently.
        val fogPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val fogOval = RectF()
        ovals.forEach { oval ->
            fogPaint.color = oval.argb
            fogOval.set(oval.left, oval.top, oval.right, oval.bottom)
            canvas.drawOval(fogOval, fogPaint)
        }
        if (ovals.isNotEmpty()) {
            Log.v(TAG, "DAILY_FOG_DRAWN date=${day.date} level=${fog.level} top=${fog.topTempF} vis=${fog.visibilityMi} " +
                "outer=${ovals.first().let { "${it.left},${it.top},${it.right},${it.bottom}" }} layers=${ovals.size}")
        }
    }

    private fun drawHighLabels(
        canvas: Canvas,
        day: DayData,
        centerX: Float,
        highY: Float?,
        layout: DailyGraphLayoutInfo,
        paints: DailyGraphPaintSet,
    ): List<RectF> {
        if (day.solidLineHigh == null) return emptyList()

        val basePaint = when {
            day.isToday -> paints.todayTempTextPaint
            // A past day whose solid value is a promoted forecast (no actuals) reads as a forecast,
            // not an observation — white label, not the observed-red past label.
            day.isPast && !day.solidIsForecastFallback -> paints.pastTempTextPaint
            else -> paints.tempTextPaint
        }
        // History — and today once its high is settled (past the 5pm cutoff) — can label BOTH the
        // actual (thermostat color) and forecast when the forecast missed by enough and there is
        // vertical room. DailyHighLabelPlanner is shared with the rain-label resolver.
        val plan = DailyHighLabelPlanner.resolveHighLabelPlan(day, layout, paints)
        if (plan != null &&
            plan.showBoth &&
            plan.forecastHigh != null &&
            plan.forecastBaseline != null
        ) {
            // White = forecast (the bar keeps its weather colour); a blue temperature read as rain.
            val condColor = WeatherColors.FORECAST_NEUTRAL
            // Today centers both labels on the column; past forecast labels follow their overlay.
            val forecastLabelX =
                if (day.isToday) centerX else centerX + comparisonOffset(day, layout)
            val actualBounds = DailyTemperatureLabelRenderer.draw(
                canvas = canvas,
                text = DailyTemperatureLabelRenderer.format(
                    plan.actualHigh,
                    useCelsius = layout.useCelsius,
                    wholeDegrees = day.printsWholeDegrees,
                ),
                centerX = centerX,
                baselineY = plan.actualBaseline,
                base = basePaint,
                extraScale = DualHighLabel.TWO_LABEL_FONT_SCALE,
                colorOverride = COLOR_OBSERVED_RED,
                drawOutline = true,
                maxWidthPx = layout.tempLabelMaxWidthPx,
            )
            // The forecast shrinks only when the planner found the two labels colliding at full size.
            val forecastBounds = DailyTemperatureLabelRenderer.draw(
                canvas = canvas,
                text = DailyTemperatureLabelRenderer.format(
                    plan.forecastHigh,
                    useCelsius = layout.useCelsius,
                    wholeDegrees = day.printsWholeDegrees,
                ),
                centerX = forecastLabelX,
                baselineY = plan.forecastBaseline,
                base = basePaint,
                extraScale = DualHighLabel.TWO_LABEL_FONT_SCALE * plan.forecastFontScale,
                colorOverride = condColor,
                drawOutline = true,
                maxWidthPx = layout.tempLabelMaxWidthPx,
            )
            return listOf(actualBounds, forecastBounds)
        }

        // Reuse the plan's anchorHigh so today's cutoff resolution runs once per day per render.
        val displayHigh = plan?.anchorHigh ?: day.effectiveHigh() ?: day.solidLineHigh
        val highLabel = DailyTemperatureLabelRenderer.format(
            displayHigh,
            useCelsius = layout.useCelsius,
            wholeDegrees = day.printsWholeHighDegrees,
        )
        val labelBaseline = plan?.anchorBaseline ?: run {
            Log.w(
                TAG,
                "drawDayBars: high label plan null despite non-null solidLineHigh date=${day.date}",
            )
            val labelOffset =
                DailyHighLabelPlanner.HIGH_LABEL_OFFSET_DP *
                    layout.bitmapScale.coerceAtMost(1f) *
                    layout.density
            (highY ?: layout.graphTop) - labelOffset
        }
        // Thermostat color whenever the printed number IS today's observed high — before 5pm too,
        // when the day already ran hotter than forecast.
        val highColorOverride =
            if (plan?.todayHighIsActual == true) COLOR_OBSERVED_RED else null
        return listOf(DailyTemperatureLabelRenderer.draw(
            canvas = canvas,
            text = highLabel,
            centerX = centerX,
            baselineY = labelBaseline,
            base = basePaint,
            colorOverride = highColorOverride,
            // Outlined over a left bar (shared PriorBarSlot): today, past, and an opt-in future one.
            drawOutline = PriorBarSlot.highLabelOutlined(day.isToday, day.isPast, day.futurePriorBarDrawn),
            maxWidthPx = layout.tempLabelMaxWidthPx,
        ))
    }

    /** Right-hand comparison slot: a past day's settled forecast sits in its triple-bar slot. */
    private fun comparisonOffset(day: DayData, layout: DailyGraphLayoutInfo): Float =
        if (day.isPast) layout.pastTripleBarOffset else layout.forecastBarOffset

    /**
     * The triple bar's left slot: "yesterday's forecast" ([DayData.snapshotHigh]/[DayData.snapshotLow],
     * see PriorDayForecast). Shared by today's, past and (opt-in) future columns, which differ only in
     * width (paint), offset, and debug tag. Nothing is drawn unless both ends are known.
     */
    private fun drawSnapshotBar(
        canvas: Canvas,
        day: DayData,
        snapshotX: Float,
        layout: DailyGraphLayoutInfo,
        paintForColor: (Int) -> Paint,
        barType: String,
        onBarDrawn: ((BarDrawnDebug) -> Unit)?,
    ) {
        val sHigh = day.snapshotHigh ?: return
        val sLow = day.snapshotLow ?: return
        val sHighY = layout.tempToY(sHigh)
        val sLowY = layout.tempToY(sLow)
        val effectiveSLowY = clampMinBarHeight(sHighY, sLowY, layout.minBarHeightPx)

        val sIsSunny = day.snapshotIconRes?.let { WeatherIconMapper.isSunny(it) } ?: false
        val sIsRainy = day.snapshotIconRes?.let { WeatherIconMapper.isPrecipitation(it) } ?: false
        val sIsMixed = day.snapshotIconRes?.let { WeatherIconMapper.isMixed(it) } ?: false

        val sCondColor = WeatherColors.snapshotBarArgb(day.snapshotIconRes?.let(WeatherIconMapper::iconResToName))
        val sPaint = paintForColor(sCondColor)

        // Yesterday's forecast for the day carries the day's noon cloud; its own icon is the fallback.
        val snapshotDay = day.copy(
            iconRes = day.snapshotIconRes,
            isSunny = sIsSunny,
            isRainy = sIsRainy,
            isMixed = sIsMixed,
        )

        drawWeatherAdaptiveBar(
            canvas = canvas,
            centerX = snapshotX,
            topY = sHighY,
            bottomY = effectiveSLowY,
            paint = sPaint,
            day = snapshotDay,
            logPrefix = barType.lowercase(),
            allowAdaptiveSegments = true,
            dashed = day.snapshotIsStale,
            dayPrecipProbability = day.priorBarRainPercent,
            clearArgb = sPaint.color,
        )
        onBarDrawn?.invoke(
            BarDrawnDebug(
                day.date,
                barType,
                sHighY,
                effectiveSLowY,
                snapshotX,
                sPaint.color,
                adaptiveSegments = true,
                dashed = day.snapshotIsStale,
            ),
        )
    }

    private fun drawTodayTripleBar(
        canvas: Canvas,
        day: DayData,
        centerX: Float,
        thermostat: TodayThermostat.Segments,
        layout: DailyGraphLayoutInfo,
        paints: DailyGraphPaintSet,
        onBarDrawn: ((BarDrawnDebug) -> Unit)?,
    ) {
        val (obsHighY, effectiveObsLowY) = resolveBarEndpoints(
            thermostat.mercuryTop?.let { layout.tempToY(it) },
            thermostat.mercuryBottom?.let { layout.tempToY(it) },
            layout.minBarHeightPx,
        ) ?: return

        drawSnapshotBar(
            canvas = canvas,
            day = day,
            snapshotX = centerX - layout.tripleBarOffset,
            layout = layout,
            paintForColor = paints::todayForecastForColor,
            barType = "TODAY_SNAPSHOT",
            onBarDrawn = onBarDrawn,
        )

        // Require both forecast endpoints (matches desktop DailyForecastGraph): a first-time
        // afternoon fetch with no morning low must not borrow solidLineLow (the observed actual).
        val fHigh = day.dashedLineHigh
        val fLow = day.dashedLineLow
        if (fHigh != null && fLow != null) {
            val fHighY = layout.tempToY(fHigh)
            val fLowY = layout.tempToY(fLow)
            val effectiveFLowY = clampMinBarHeight(fHighY, fLowY, layout.minBarHeightPx)

            val condColor = forecastArgb(day)
            val forecastPaint = paints.todayForecastForColor(condColor)
            val todayForecastX = centerX + layout.tripleBarOffset
            drawWeatherAdaptiveBar(
                canvas = canvas,
                centerX = todayForecastX,
                topY = fHighY,
                bottomY = effectiveFLowY,
                paint = forecastPaint,
                day = day,
                logPrefix = "today_forecast",
            )
            onBarDrawn?.invoke(
                BarDrawnDebug(
                    day.date,
                    "TODAY_FORECAST",
                    fHighY,
                    effectiveFLowY,
                    todayForecastX,
                    forecastPaint.color,
                ),
            )
        }

        canvas.drawLine(
            centerX,
            obsHighY,
            centerX,
            effectiveObsLowY,
            paints.todayObservedRedPaint,
        )
        canvas.drawCircle(
            centerX,
            effectiveObsLowY + layout.bulbRadius * TodayThermostat.BULB_VERTICAL_CENTER_FRACTION,
            layout.bulbRadius,
            paints.todayObservedRedBulbPaint,
        )

        thermostat.ghostTop?.let { ghostTop ->
            val ghostHighY = layout.tempToY(ghostTop)
            canvas.drawLine(
                centerX,
                ghostHighY,
                centerX,
                obsHighY,
                paints.todayObservedGhostPaint,
            )
            onBarDrawn?.invoke(
                BarDrawnDebug(
                    day.date,
                    "TODAY_GHOST",
                    ghostHighY,
                    obsHighY,
                    centerX,
                    paints.todayObservedGhostPaint.color,
                ),
            )
        }

        onBarDrawn?.invoke(
            BarDrawnDebug(
                day.date,
                "TODAY",
                obsHighY,
                effectiveObsLowY,
                centerX,
                paints.todayObservedRedPaint.color,
            ),
        )
    }

    private fun drawWeatherAdaptiveBar(
        canvas: Canvas,
        centerX: Float,
        topY: Float,
        bottomY: Float,
        paint: Paint,
        day: DayData,
        logPrefix: String,
        allowAdaptiveSegments: Boolean = true,
        /** A stand-in bar (StandInBarStyle): same colors, dashed. */
        dashed: Boolean = false,
        /** The daytime rain chance (the blue share); a snapshot bar's is its own (priorBarRainPercent). */
        dayPrecipProbability: Int? = day.rainData.dailyPrecipProbability,
        /** The clear share's colour: gold, or a snapshot bar's own yellow / blue. */
        clearArgb: Int = WeatherColors.FORECAST_SUNNY,
        /** The high is the climate normal's: green top half (shared AdaptiveBarStrokes). */
        climateTopHalf: Boolean = false,
    ) {
        @Suppress("NAME_SHADOWING")
        val paint = if (dashed) standInDashed(paint) else paint
        if (!allowAdaptiveSegments) {
            canvas.drawLine(centerX, topY, centerX, bottomY, paint)
            return
        }
        // The sky (clear · cloud · rain), its colours and the blended edges are shared
        // AdaptiveBarStrokes.plan — the same plan the desktop DailyForecastGraph draws; this only strokes it.
        val plan = AdaptiveBarStrokes.plan(
            noonCloudRatio = day.cloudCoverRatioOverride,
            fallbackIconName = day.iconRes?.let(WeatherIconMapper::iconResToName),
            dayRainPercent = dayPrecipProbability,
            highY = topY,
            lowY = bottomY,
            inkRadius = paint.strokeWidth / 2f,
            clearArgb = clearArgb,
            climateTopHalf = climateTopHalf,
        )
        for (stroke in plan.strokes) {
            val strokePaint = Paint(paint).apply {
                color = stroke.colorArgb
                alpha = paint.alpha
                shader = null
            }
            val clipBottom = stroke.clipBottomY
            if (clipBottom == null) {
                canvas.drawLine(centerX, topY, centerX, bottomY, strokePaint)
            } else {
                canvas.save()
                canvas.clipRect(centerX - paint.strokeWidth, topY - paint.strokeWidth, centerX + paint.strokeWidth, clipBottom)
                canvas.drawLine(centerX, topY, centerX, bottomY, strokePaint)
                canvas.restore()
            }
        }

        if (day.isToday) {
            Log.d(
                TAG,
                "$logPrefix bar sky: date=${day.date} centerX=$centerX topY=$topY bottomY=$bottomY" +
                    " noonCloud=${day.cloudCoverRatioOverride} sky=${plan.sky} strokes=${plan.strokes.size}"
            )
        } else {
            debug {
                "$logPrefix bar sky: date=${day.date} centerX=$centerX topY=$topY bottomY=$bottomY" +
                    " noonCloud=${day.cloudCoverRatioOverride} sky=${plan.sky} strokes=${plan.strokes.size}"
            }
        }
    }

    // Every stroke is cloned from this paint and starts at topY, so their dashes line up.
    private fun standInDashed(paint: Paint): Paint =
        Paint(paint).apply { pathEffect = DashPathEffect(StandInBarStyle.intervals(paint.strokeWidth), 0f) }

    /**
     * A rain icon colors the day's forecast bar blue only when its daytime precip also reads as rain
     * (shared WeatherColors.isDaytimeRain) — overnight-only rain has its own between-column label.
     * Bar/label color only: [DayData.isRainy] still drives the icon's (untinted) rendering.
     */
    private fun forecastArgb(day: DayData): Int =
        WeatherColors.dailyForecastArgb(
            day.iconRes?.let(WeatherIconMapper::iconResToName),
            day.rainData.dailyPrecipProbability,
        )


    /**
     * Widget px per dp for [com.weatherwidget.shared.graph.DailyBarWidths]: density × scale factor ×
     * the bitmap label scale (floored at 0.5 so a downscaled bitmap keeps legible bars).
     */
    internal fun barPxPerDp(
        density: Float,
        scaleFactor: Float = 1f,
        bitmapScale: Float = 1f,
    ): Float = scaleFactor * bitmapScale.coerceIn(0.5f, 1f) * density

    private fun clampMinBarHeight(
        highY: Float,
        lowY: Float,
        minBarHeight: Float,
    ): Float = if (abs(highY - lowY) < minBarHeight) highY + minBarHeight else lowY

    private fun resolveBarEndpoints(
        highY: Float?,
        lowY: Float?,
        minBarHeight: Float,
    ): Pair<Float, Float>? {
        val hY = highY ?: (lowY?.let { it - minBarHeight }) ?: return null
        val lY = lowY ?: (hY + minBarHeight)
        return hY to clampMinBarHeight(hY, lY, minBarHeight)
    }

}
