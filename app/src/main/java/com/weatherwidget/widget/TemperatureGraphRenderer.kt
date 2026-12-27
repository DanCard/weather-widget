package com.weatherwidget.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import com.weatherwidget.R
import android.graphics.RectF
import android.util.Log
import com.weatherwidget.shared.graph.DominantStationLabel
import com.weatherwidget.shared.graph.GraphRect
import com.weatherwidget.shared.graph.NavArrowGeometry
import com.weatherwidget.shared.graph.HourData
import com.weatherwidget.shared.graph.HourlyGraphDefaults
import com.weatherwidget.shared.graph.LabelPlacementDebug
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.math.abs

object TemperatureGraphRenderer {
    private const val TAG = "TempGraphRenderer"

    private const val X_COORDINATE_MATCH_TOLERANCE = 0.5f
    private const val SECONDS_PER_HOUR = 3600f

    private fun ensurePaints(context: Context, labelScale: Float): PaintSet = TemperatureGraphStyle.ensurePaints(context, labelScale)
    private fun dpToPx(context: Context, dp: Float): Float = TemperatureGraphStyle.dpToPx(context, dp)

    private fun drawHourLabelsAndIcons(
        context: Context,
        canvas: Canvas,
        hours: List<HourData>,
        widthPx: Int,
        heightPx: Int,
        labelScale: Float,
        originalPoints: List<Pair<Float, Float>>,
        paints: PaintSet,
        iconSize: Int,
        numColumns: Int,
        stackedFooter: Boolean,
    ): List<RectF> {
        val drawnIconBounds = mutableListOf<RectF>()
        val minHourLabelSpacing =
            dpToPx(
                context,
                TemperatureGraphStyle.HOUR_LABEL_SPACING_DP * labelScale,
            )
        val footerPlan = HourlyFooterRenderer.planHourLabels(
            items = hours,
            points = originalPoints,
            widthPx = widthPx,
            heightPx = heightPx,
            minHourLabelSpacing = minHourLabelSpacing,
            hourLabelTextPaint = paints.hourLabelTextPaint,
            dpToPx = { dpToPx(context, it) },
            showLabel = { it.showLabel },
            labelText = { it.label },
            iconSize = iconSize.toFloat(),
            iconTextGapDp = HourlyFooterRenderer.iconGapDp(numColumns),
            hasIcon = { it.iconRes != null },
            isDateLabel = { it.isDateLabel },
            iconsAvailable = true,
            stacked = stackedFooter,
            stackedIconGapDp = HourlyGraphDefaults.FOOTER_STACKED_ICON_GAP_DP * labelScale,
        )
        HourlyFooterRenderer.drawPlan(
            canvas = canvas,
            plan = footerPlan,
            hourLabelTextPaint = paints.hourLabelTextPaint,
        ) { index, iconRect ->
            val hour = hours[index]
            val iconRes = hour.iconRes ?: return@drawPlan
            HourlyFooterRenderer.drawHourIcon(
                context = context,
                canvas = canvas,
                iconRes = iconRes,
                iconRect = iconRect,
                isRainy = hour.isRainy,
                isMixed = hour.isMixed,
                isNight = hour.isNight,
                isTwilight = hour.isTwilight,
                isSunny = hour.isSunny,
            )
        }
        footerPlan.placements.forEach { placement ->
            placement.obstacleBounds(footerPlan.stacked)?.let { b ->
                drawnIconBounds.add(RectF(b.left, b.top, b.right, b.bottom))
            }
        }
        return drawnIconBounds
    }

    fun renderGraph(
        context: Context,
        hours: List<HourData>,
        widthPx: Int,
        heightPx: Int,
        currentTime: LocalDateTime,
        bitmapScale: Float = 1f,
        appliedDelta: Float? = null,
        observedAt: Long? = null,
        lastObservedTemp: Float? = null,
        numColumns: Int = 0,
        job: Job? = null,
        onLabelPlaced: ((LabelPlacementDebug) -> Unit)? = null,
        onFetchDotResolved: ((FetchDotDebug) -> Unit)? = null,
        onDayLabelPlaced: ((DayLabelPlacementDebug) -> Unit)? = null,
        onGhostLineDebug: ((GhostLineDebug) -> Unit)? = null,
        onPointsResolved: ((PointsDebug) -> Unit)? = null,
        onActualLineResolved: ((ActualLineDebug) -> Unit)? = null,
        showErrorWatermark: Boolean = false,
        errorSourceLabel: String? = null,
        errorCode: String? = null,
        errorFailureTimeMs: Long? = null,
        errorRetryAtMs: Long? = null,
        errorBannerSinceMs: Long? = null,
        useCelsius: Boolean,
        /** Pre-formatted `knuq 73.4° @ 5:15 pm` (with segments for mixed sizing); null suppresses the annotation entirely. */
        dominantStationLabel: DominantStationLabel.LabelText? = null,
        /**
         * Pre-formatted `Actual temperature data from X` (plain text); null suppresses the
         * annotation entirely. Low priority: placed after every other free-floating label and
         * dropped whenever no empty band fits.
         */
        actualsSourceLabel: DominantStationLabel.LabelText? = null,
        /**
         * Bitmap px from the top that the RemoteViews header row covers. The context annotations
         * ([dominantStationLabel], [actualsSourceLabel]) keep below it; value and ghost labels may
         * use the strip (`da576280`).
         */
        headerBandBottomPx: Float = 0f,
        /**
         * True when Android's RemoteViews header overlays the bitmap top (home-screen widget);
         * false when the header sits in a separate row above the canvas (FullscreenWidgetActivity).
         */
        hasHeaderOverlay: Boolean = true,
        /**
         * Which nav arrows the launcher composites over this bitmap, so free-floating labels are not
         * drawn underneath them. Defaults to BOTH: the hourly path shows both unconditionally
         * (`TemperatureTouchTargets.setupNavigationButtons`), and over-reserving a 36dp edge band is
         * a far cheaper mistake than printing a label under a chevron.
         */
        navArrowVisibility: NavArrowGeometry.Visibility = NavArrowGeometry.Visibility.BOTH,
        onDominantStationPlaced: ((DominantStationDebug) -> Unit)? = null,
        onActualsSourcePlaced: ((ActualsSourceDebug) -> Unit)? = null,
        onForecastDeltaPlaced: ((ForecastDeltaDebug) -> Unit)? = null,
        onDewPointLegendPlaced: ((com.weatherwidget.shared.graph.DewPointLegend.Placement?) -> Unit)? = null,
        fogSpans: List<com.weatherwidget.shared.fog.HourlyFogBand.Span> = emptyList(),
        dewPointSeries: com.weatherwidget.shared.graph.DewPointSeries.Series = com.weatherwidget.shared.graph.DewPointSeries.Series.EMPTY,
    ): Bitmap {
        job?.ensureActive()
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        if (hours.isEmpty()) {
            Log.w(TAG, "renderGraph: empty hours list, returning blank bitmap (${widthPx}x${heightPx})")
            if (showErrorWatermark) {
                val watermarkDensity = context.resources.displayMetrics.density * bitmapScale
                GraphFailureWatermarkRenderer.drawLocalized(
                    context, canvas, widthPx.toFloat(), heightPx.toFloat(), watermarkDensity,
                    errorSourceLabel, errorCode, errorFailureTimeMs, errorBannerSinceMs, errorRetryAtMs,
                )
            }
            return bitmap
        }

        val timings = RenderTimings()
        timings.mark("start")

        val labelScale = bitmapScale.coerceAtMost(1f)
        val paints = ensurePaints(context, labelScale)
        val density = context.resources.displayMetrics.density
        timings.mark("paints")

        val footerIconSize = HourlyFooterRenderer.iconSize(paints.hourLabelTextPaint)
        val footerTextHeight = HourlyFooterRenderer.textHeight(paints.hourLabelTextPaint)
        val stackedFooter = hours.any { it.iconRes != null } &&
            HourlyFooterRenderer.shouldStack(heightPx, density, labelScale)
        val layout = GraphLayout.computeLayout(
            context = context,
            heightPx = heightPx,
            labelScale = labelScale,
            footerIconSize = footerIconSize,
            hourLabelTextHeightPx = footerTextHeight,
            stackedFooter = stackedFooter,
            textBlankAboveInkPx = if (stackedFooter) HourlyFooterRenderer.paintBlankAboveInk(paints.hourLabelTextPaint) else 0f,
            hasHeaderOverlay = hasHeaderOverlay,
        )

        val minTimeEpoch = hours.firstOrNull()?.dateTime?.toEpochSecond(ZoneOffset.UTC) ?: 0L
        val maxTimeEpoch = hours.lastOrNull()?.dateTime?.toEpochSecond(ZoneOffset.UTC) ?: 0L
        val timeRangeHours = if (maxTimeEpoch > minTimeEpoch) (maxTimeEpoch - minTimeEpoch) / SECONDS_PER_HOUR else hours.size.toFloat() - 1f
        val hourWidth = widthPx.toFloat() / timeRangeHours.coerceAtLeast(1f)

        val xPoints = hours.map {
            val epoch = it.dateTime.toEpochSecond(ZoneOffset.UTC)
            ((epoch - minTimeEpoch) / SECONDS_PER_HOUR) * hourWidth to 0f
        }
        val fetchTime = observedAt?.let {
            java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime()
        }
        val nowX = com.weatherwidget.shared.graph.HourlyTimelineGeometry.computeNowX(
            hours, xPoints, currentTime, hourWidth, { it.isCurrentHour }, { it.dateTime },
        )
        val fetchDotX = fetchTime?.let {
            com.weatherwidget.shared.graph.HourlyTimelineGeometry.computeXForTime(it, hours, xPoints, hourWidth) { h -> h.dateTime }
        }
        val includeGhost = TemperatureGraphSeriesRenderer.shouldRenderGhostLine(
            TemperatureGraphSeriesRenderer.GhostGateInput(
                hours = hours,
                currentTime = currentTime,
                fetchDotX = fetchDotX,
                widthPx = widthPx,
                nowIndicatorVisible = nowX != null && nowX in 0f..widthPx.toFloat(),
                appliedDelta = appliedDelta,
            ),
        )
        val extraTemps = buildList {
            if (fetchTime != null && lastObservedTemp != null && lastObservedTemp.isFinite() &&
                hours.isNotEmpty() && !fetchTime.isBefore(hours.first().dateTime) && !fetchTime.isAfter(hours.last().dateTime)
            ) {
                add(lastObservedTemp)
            }
        }
        val tempLabelHeightPx =
            TemperatureGraphStyle.fontDescent(paints.forecastTempLabelTextPaint) -
                TemperatureGraphStyle.fontAscent(paints.forecastTempLabelTextPaint)
        val unitScalePx = density * labelScale
        val (minTemp, maxTemp, tempRange) = GraphLayout.computeScaling(
            hours = hours,
            graphHeightPx = layout.graphHeight,
            topHeadroomPx = com.weatherwidget.shared.graph.TemperatureAxisScale.topHeadroomPx(
                labelHeightPx = tempLabelHeightPx,
                unitScalePx = unitScalePx,
                graphTopPx = layout.graphTop,
                minLabelTopPx = if (hasHeaderOverlay) headerBandBottomPx else 0f,
            ),
            bottomHeadroomPx = com.weatherwidget.shared.graph.TemperatureAxisScale.bottomHeadroomPx(
                labelHeightPx = tempLabelHeightPx,
                unitScalePx = unitScalePx,
                stackedFooter = layout.stackedFooter,
            ),
            appliedDelta = appliedDelta,
            includeGhost = includeGhost,
            ghostFrom = fetchTime,
            extraTemps = extraTemps,
        )
        timings.mark("layout")

        val series =
            TemperatureGraphSeriesResolver.resolve(
                TemperatureGraphSeriesResolver.Input(
                    hours = hours,
                    minTemp = minTemp,
                    tempRange = tempRange,
                    graphTop = layout.graphTop,
                    graphHeight = layout.graphHeight,
                    graphBottom = layout.graphBottom,
                    hourWidth = hourWidth,
                    minTimeEpoch = minTimeEpoch,
                    currentTime = currentTime,
                    appliedDelta = appliedDelta,
                    observedAt = observedAt,
                    lastObservedTemp = lastObservedTemp,
                    widthPx = widthPx,
                    job = job,
                    onPointsResolved = onPointsResolved,
                ),
            )
        timings.mark("points")

        job?.ensureActive()
        val obstacles = TemperatureGraphObstacleRegistry()

        onActualLineResolved?.invoke(
            ActualLineDebug(
                endX = series.actualVisiblePoints.lastOrNull()?.first,
                endY = series.actualVisiblePoints.lastOrNull()?.second,
                pointCount = series.actualVisiblePoints.size,
                anchoredToFetchDot = series.fetchDotX != null &&
                    series.actualVisiblePoints.lastOrNull()?.first?.let { abs(it - series.fetchDotX) <= X_COORDINATE_MATCH_TOLERANCE } == true,
            ),
        )

        // Draw Now Line early so it's behind all labels and curves (lowest z-order)
        HourlyIndicatorRenderer.drawNowLine(
            canvas,
            if (series.nowIndicatorVisible) series.nowX else null,
            layout.graphTop,
            layout.graphHeight,
            paints.currentTimePaint
        )

        HourlyFogBandRenderer.draw(
            canvas = canvas,
            spans = fogSpans,
            minTimeEpochUtcSec = minTimeEpoch,
            hourWidthPx = hourWidth,
            widthPx = widthPx.toFloat(),
            graphTop = layout.graphTop,
            graphBottom = layout.graphBottom,
            graphHeight = layout.graphHeight,
        )

        DewPointCurveRenderer.draw(
            context = context,
            canvas = canvas,
            series = dewPointSeries,
            minTimeEpochUtcSec = minTimeEpoch,
            hourWidthPx = hourWidth,
            widthPx = widthPx.toFloat(),
            graphTop = layout.graphTop,
            graphBottom = layout.graphBottom,
            minTemp = minTemp,
            tempRange = tempRange,
            labelScale = labelScale,
        )

        TemperatureGraphSeriesRenderer.draw(
            TemperatureGraphSeriesRenderer.Input(
                context = context,
                canvas = canvas,
                widthPx = widthPx,
                heightPx = heightPx,
                labelScale = labelScale,
                graphTop = layout.graphTop,
                graphBottom = layout.graphBottom,
                minTemp = minTemp,
                tempRange = tempRange,
                currentTime = currentTime,
                appliedDelta = appliedDelta,
                lastObservedTemp = lastObservedTemp,
                hours = hours,
                series = series,
                paints = paints,
                onGhostLineDebug = onGhostLineDebug,
            ),
        )
        timings.mark("curves")

        val drawnIconBounds =
            drawHourLabelsAndIcons(
                context = context,
                canvas = canvas,
                hours = hours,
                widthPx = widthPx,
                heightPx = heightPx,
                labelScale = labelScale,
                originalPoints = series.originalPoints,
                paints = paints,
                iconSize = layout.iconSize,
                numColumns = numColumns,
                stackedFooter = layout.stackedFooter,
            )
        obstacles.addAll(TemperatureGraphObstacleType.ICON, drawnIconBounds)
        timings.mark("icons")

        val annotationInput =
            TemperatureGraphAnnotationRenderer.Input(
                context = context,
                canvas = canvas,
                widthPx = widthPx,
                heightPx = heightPx,
                density = density,
                bitmapScale = bitmapScale,
                labelScale = labelScale,
                graphTop = layout.graphTop,
                graphBottom = layout.graphBottom,
                graphHeight = layout.graphHeight,
                minTemp = minTemp,
                tempRange = tempRange,
                currentTime = currentTime,
                lastObservedTemp = lastObservedTemp,
                appliedDelta = appliedDelta,
                observedAt = observedAt,
                series = series,
                paints = paints,
                obstacles = obstacles,
                useCelsius = useCelsius,
                onLabelPlaced = onLabelPlaced,
                onDayLabelPlaced = onDayLabelPlaced,
                navArrowVisibility = navArrowVisibility,
                onDominantStationPlaced = onDominantStationPlaced,
                onActualsSourcePlaced = onActualsSourcePlaced,
                onForecastDeltaPlaced = onForecastDeltaPlaced,
                onDewPointLegendPlaced = onDewPointLegendPlaced,
                headerBandBottomPx = headerBandBottomPx,
                hasHeaderOverlay = hasHeaderOverlay,
            )
        val ghostVisible =
            TemperatureGraphSeriesRenderer.shouldRenderGhostLine(
                TemperatureGraphSeriesRenderer.GhostGateInput(
                    hours = hours,
                    currentTime = currentTime,
                    fetchDotX = series.fetchDotX,
                    widthPx = widthPx,
                    nowIndicatorVisible = series.nowIndicatorVisible,
                    appliedDelta = appliedDelta,
                ),
            )
        val fetchDotOtherCurves =
            buildList {
                if (series.forecastPoints.size >= 2) add(series.forecastPoints)
                if (ghostVisible && series.expectedPoints.size >= 2) {
                    val fetchX = series.fetchDotX
                    val futureExpected =
                        if (fetchX != null) {
                            series.expectedPoints.filter { it.first >= fetchX }
                        } else {
                            series.expectedPoints
                        }
                    if (futureExpected.size >= 2) add(futureExpected)
                }
            }
        val fetchDotInput =
            TemperatureFetchDotRenderer.Input(
                context = context,
                canvas = canvas,
                widthPx = widthPx,
                heightPx = heightPx,
                labelScale = labelScale,
                graphTop = layout.graphTop,
                graphHeight = layout.graphHeight,
                minTemp = minTemp,
                tempRange = tempRange,
                fetchTime = series.fetchTime,
                fetchDotX = series.fetchDotX,
                lastObservedTemp = lastObservedTemp,
                observedAt = observedAt,
                currentTime = currentTime,
                hours = hours,
                paints = paints,
                useCelsius = useCelsius,
                onResolved = onFetchDotResolved,
                actualCurve = series.actualVisiblePoints,
                otherCurves = fetchDotOtherCurves,
            )
        val fetchDotPlan = TemperatureFetchDotRenderer.plan(fetchDotInput)
        fetchDotPlan?.let { TemperatureFetchDotRenderer.reserve(it, obstacles) }
        val fetchDotReservationBounds = fetchDotPlan?.reservationBounds.orEmpty()
        TemperatureGraphAnnotationRenderer.placeTemperatureLabels(
            input = annotationInput,
            hours = hours,
            drawnIconBounds = drawnIconBounds,
            fetchDotBounds = fetchDotReservationBounds,
            numColumns = numColumns,
        )
        TemperatureGraphAnnotationRenderer.placeDayLabels(annotationInput, hours)
        timings.mark("labels")

        fetchDotPlan?.let {
            TemperatureFetchDotRenderer.draw(
                plan = it,
                input = fetchDotInput,
                obstacles = obstacles,
            )
        }

        // Order is a priority ladder over the same free space: the delta claims first (center-first
        // anchors), the station label second (edge-first), the ghost labels route around both, and
        // the borrowed-actuals source annotation is last — it is context, never worth pushing another
        // number off the graph for.
        TemperatureGraphAnnotationRenderer.placeForecastDeltaLabel(
            annotationInput,
            hours,
            appliedDelta,
        )
        TemperatureGraphAnnotationRenderer.placeDominantStationLabel(
            annotationInput,
            hours,
            dominantStationLabel,
            nowIndicatorVisible = series.nowIndicatorVisible,
        )
        TemperatureGraphAnnotationRenderer.placeGhostLineLabel(annotationInput, hours)
        TemperatureGraphAnnotationRenderer.placeActualsSourceLabel(
            annotationInput,
            hours,
            actualsSourceLabel,
        )
        TemperatureGraphAnnotationRenderer.placeDewPointLegend(
            annotationInput,
            hours,
            dewPointSeries,
        )

        HourlyIndicatorRenderer.drawNowIndicator(
            canvas = canvas,
            nowX = if (series.nowIndicatorVisible) series.nowX else null,
            graphTop = layout.graphTop,
            graphHeight = layout.graphHeight,
            currentTimePaint = paints.currentTimePaint,
            nowLabelTextPaint = paints.nowLabelTextPaint,
            nowLabelText = context.getString(R.string.forecast_hourly_legend),
            drawnBounds = obstacles.bounds(),
            drawLine = false,
            dpToPx = { it * unitScalePx },
        )
        timings.mark("decorations")

        timings.log(widthPx, heightPx, hours.size, TAG)

        if (showErrorWatermark) {
            val watermarkDensity = context.resources.displayMetrics.density * bitmapScale
            GraphFailureWatermarkRenderer.drawLocalized(
                    context, canvas, widthPx.toFloat(), heightPx.toFloat(), watermarkDensity,
                    errorSourceLabel, errorCode, errorFailureTimeMs, errorBannerSinceMs, errorRetryAtMs,
                )
        }

        return bitmap
    }
}
