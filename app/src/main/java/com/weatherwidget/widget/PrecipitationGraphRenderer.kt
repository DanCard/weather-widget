package com.weatherwidget.widget

import com.weatherwidget.shared.graph.GraphRect
import com.weatherwidget.shared.graph.NavArrowGeometry
import com.weatherwidget.shared.graph.NowIndicatorGeometry
import com.weatherwidget.shared.graph.SimLoopPill
import com.weatherwidget.shared.graph.HourlyGraphDefaults
import com.weatherwidget.shared.graph.ValueLabelEngine
import com.weatherwidget.shared.graph.HourlyTimelineGeometry
import com.weatherwidget.shared.graph.PrecipGraphSeries
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import android.content.Context
import android.graphics.*
import android.util.Log
import com.weatherwidget.R
import com.weatherwidget.shared.graph.DayNightHours
import com.weatherwidget.shared.graph.RainPeriodSelection
import java.time.LocalDateTime
import java.time.LocalDate
import com.weatherwidget.shared.util.DailyRainLabels
import kotlin.math.roundToInt

// Rain-period selection lives in :shared so Android and desktop cannot drift. These aliases keep the
// Android call sites reading as before; the types and the logic are the shared ones.
// See RainPeriodSelection and plans/260901-share-rain-period-selection.md.
internal typealias RainPeriod = RainPeriodSelection.RainPeriod
internal typealias DayNightSegment = RainPeriodSelection.DayNightSegment
/** How rain-amount labels are aggregated across the visible window. Shared with desktop. */
internal typealias RainLabelMode = RainPeriodSelection.Mode

object PrecipitationGraphRenderer {

    private const val TAG = "PrecipGraphRenderer"

    private const val COLOR_CURVE_FILL_TOP = "#445AC8FA"
    private const val COLOR_CURVE_FILL_BOTTOM = "#005AC8FA"
    /** The 15-minute nowcast bars: the curve's blue, opaque enough to read over its fill. */
    private const val COLOR_NOWCAST_BAND = "#B34FC3F7"

    private const val GRAPH_TOP_PADDING_DP = 44f
    private const val Y_SCALE_HEADROOM_FACTOR = 1.15f
    private const val Y_SCALE_MIN = 10f
    // NARROW zoom shows per-hour labels for the first few columns; the rightmost column sits at the
    // clipped window edge, so cap at the first 4.
    private const val PER_HOUR_MAX_COLUMNS = 4

    data class PrecipHourData(
        val dateTime: LocalDateTime,
        val precipProbability: Int, // 0-100
        val label: String, // "12a", "1p", "2p"
        val iconRes: Int? = null,
        val isNight: Boolean = false,
        val isTwilight: Boolean = false,
        val isSunBoundary: Boolean = false,
        val isSunny: Boolean = false,
        val isRainy: Boolean = false,
        val isMixed: Boolean = false,
        val isCurrentHour: Boolean = false,
        val showLabel: Boolean = true,
        val isDateLabel: Boolean = false,
        val precipAmountMm: Float? = null,
        val actualPrecipAmountMm: Float? = null,
        /** What radar saw over the site this hour (shared RadarRain.hourly); null = nothing or unknown. */
        val radar: com.weatherwidget.shared.radar.RadarRain.Summary? = null,
        /** Started hour whose forecast was fetched over 3 h before it: line dimmed (:shared StaleForecastSpans). */
        val isStaleForecast: Boolean = false,
    )

    data class LabelPlacementDebug(
        val index: Int,
        val hourLabel: String,
        val probability: Int,
        val placedAbove: Boolean,
        val isGlobalMax: Boolean,
        val isGlobalMin: Boolean,
        val reason: String = "",
        val isPeak: Boolean = false,
        val isValley: Boolean = false,
        val isSoftDip: Boolean = false,
        val firstLabelBelowRuleApplied: Boolean = false,
        val elevatedPeakRuleApplied: Boolean = false,
        val dipBelowRuleApplied: Boolean = false,
    )

    data class DayLabelPlacementDebug(
        val side: String,       // "LEFT" or "RIGHT"
        val dayText: String,
        val date: LocalDate,
        val x: Float,
        val y: Float,
        val placement: String,  // "TOP", "MIDDLE", "BOTTOM"
        val isToday: Boolean,
    )

    data class WatermarkPlacementDebug(
        val x: Float,
        val y: Float,
        val xFrac: Float,
        val yFrac: Float,
    )

    data class NowLabelPlacementDebug(
        val x: Float,
        val baselineY: Float,
        val bounds: PrecipRect,
    )

    data class PrecipRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        fun intersects(other: PrecipRect): Boolean {
            return left < other.right && right > other.left && top < other.bottom && bottom > other.top
        }

        fun toRectF(): RectF = RectF(left, top, right, bottom)

        companion object {
            fun fromRectF(rect: RectF): PrecipRect = PrecipRect(rect.left, rect.top, rect.right, rect.bottom)
        }
    }

    data class ProbabilityLabelPlacement(
        val index: Int,
        val text: String,
        val x: Float,
        val baselineY: Float,
        val bounds: PrecipRect,
        val debug: LabelPlacementDebug
    )

    data class RainAmountPlacement(
        val text: String,
        val x: Float,
        val y: Float,
        val bounds: PrecipRect,
        val overlapArea: Float
    )


    data class TextMeasurer(
        val measureProbabilityText: (String) -> Float,
        val getProbabilityTextBounds: (String) -> Pair<Float, Float>,
        val measureRainAmountText: (String) -> Float,
        val getRainAmountTextBounds: (String) -> Pair<Float, Float>,
        val measureActualRainAmountText: (String) -> Float,
        val getActualRainAmountTextBounds: (String) -> Pair<Float, Float>,
        val dpToPx: (Float) -> Float,
        val measureNowText: (String) -> Float,
        val getNowTextBounds: (String) -> Pair<Float, Float>,
        val measureDayText: (String, Boolean) -> Float,
        val getDayTextBounds: (Boolean) -> Pair<Float, Float>,
        /** A window-block run's width at a scale of the amount size (shared RainWindowLabels). */
        val measureRunText: (String, Float) -> Float = { text, scale -> measureRainAmountText(text) * scale },
        /** Ascent (positive) and descent of a run at a scale of the amount size. */
        val getRunBounds: (Float) -> Pair<Float, Float> = { scale ->
            getRainAmountTextBounds("Ag").let { (a, d) -> -a * scale to d * scale }
        },
    )

    data class PrecipScrubGeometry(
        val points: List<com.weatherwidget.shared.graph.PrecipScrubLogic.Point>,
        val graphTop: Float,
        val graphBottom: Float,
        val nowMs: Long,
    )

    data class PrecipGraphLayout(
        val points: List<Pair<Float, Float>>,
        val probabilityPlacements: List<ProbabilityLabelPlacement>,
        val rainAmountPlacements: List<RainAmountPlacement>,
        val actualRainAmountPlacements: List<RainAmountPlacement>,
        /** Radar rain no gauge measured ("Act 0 · radar sprinkles"; shared RainPeriodSelection.radarPeriods). */
        val radarRainAmountPlacements: List<RainAmountPlacement> = emptyList(),
        /** Day/night mode: one block per window (shared RainWindowLabels); the three lists above stay empty. */
        val windowBlocks: List<com.weatherwidget.shared.graph.RainWindowLabels.PlacedBlock> = emptyList(),
        /** The radar strip along the bottom edge (shared RadarTicks, as desktop). */
        val radarTicks: List<com.weatherwidget.shared.graph.RadarTicks.Tick> = emptyList(),
        /** Unified past rainfall bars, station rails, gauge tips, and grouped showers (:shared ObservedRainTimeline). */
        val pastTimeline: com.weatherwidget.shared.radar.ObservedRainTimeline.PastTimeline =
            com.weatherwidget.shared.radar.ObservedRainTimeline.PastTimeline(emptyList(), emptyList(), emptyList(), emptyList()),
        /** Future Nowcast + hourly forecast rainfall bars on the perceptual intensity axis. */
        val futureBars: com.weatherwidget.shared.radar.ObservedRainTimeline.FutureBars =
            com.weatherwidget.shared.radar.ObservedRainTimeline.FutureBars(emptyList(), emptyList()),
        /** Inline 2-line past shower callouts placed above each shower (:shared RainShowerLabels). */
        val showerCallouts: List<com.weatherwidget.shared.graph.RainShowerLabels.PlacedCallout> = emptyList(),
        val graphTop: Float,
        val graphBottom: Float,
        val graphHeight: Float,
        val hourWidth: Float,
        val nowX: Float?,
        val labelSignal: List<Int>,
        val nowLabelPlacement: NowLabelPlacementDebug? = null,
        val dayLabelPlacements: List<DayLabelPlacementDebug> = emptyList(),
        val watermarkPlacement: WatermarkPlacementDebug? = null,
        val iconBounds: List<PrecipRect> = emptyList(),
        val dayNightBoundaryXs: List<Float> = emptyList(),
        /** Every label, day label and the watermark — what a free-floating control must not cover. */
        val occupiedBounds: List<PrecipRect> = emptyList(),
    )

    fun calculateLayout(
        hours: List<PrecipHourData>,
        widthPx: Int,
        heightPx: Int,
        currentTime: LocalDateTime,
        bitmapScale: Float = 1f,
        rainAmountWindowHours: Int = 0,
        rainLabelMode: RainLabelMode = RainLabelMode.WINDOW_TOTAL,
        showHourlyIcons: Boolean,
        footerIconSize: Float = 0f,
        footerIconBounds: List<PrecipRect>? = null,
        textMeasurer: TextMeasurer,
        onDebugLog: ((String) -> Unit)? = null,
        nowLabelText: String = "NOW",
        hourLabelTextHeightPx: Float = footerIconSize,
        stackedFooter: Boolean? = null,
        textBlankAboveInkPx: Float = 0f,
        observations: List<com.weatherwidget.data.model.ObservationReading> = emptyList(),
        radarFrames: List<com.weatherwidget.shared.radar.RadarFrameRow> = emptyList(),
        nowcastSlots: List<com.weatherwidget.shared.nowcast.NowcastSlot> = emptyList(),
        /** Bitmap px from top covered by an overlaying RemoteViews header (`0f` on Fullscreen). */
        headerBandBottomPx: Float = 0f,
    ): PrecipGraphLayout {
        val labelScale = bitmapScale.coerceAtMost(1f)
        val effectiveStackedFooter = stackedFooter ?: (
            showHourlyIcons && com.weatherwidget.shared.graph.HourlyFooterLayoutPlanner.shouldStack(
                com.weatherwidget.shared.graph.HourlyFooterLayoutPlanner.logicalHeightDp(
                    heightPx = heightPx.toFloat(),
                    density = textMeasurer.dpToPx(1f),
                    scale = labelScale,
                ),
            )
        )
        val (probAscent, probDescent) = textMeasurer.getProbabilityTextBounds("0%")
        val minGraphTopForHeader = if (headerBandBottomPx > 0f) {
            val probHeight = (probDescent - probAscent).coerceAtLeast(0f)
            // ValueLabelEngine calls textMeasurer.dpToPx(PREFERRED_ABOVE_GAP_DP) unscaled by labelScale;
            // match that exact gap so a 100% peak sits ABOVE the curve and still clears headerBandBottomPx.
            val gapAbove = textMeasurer.dpToPx(
                com.weatherwidget.shared.graph.GraphLabelPlacementUtils.PREFERRED_ABOVE_GAP_DP,
            )
            val breathing = textMeasurer.dpToPx(2f * labelScale)
            (headerBandBottomPx + probHeight + gapAbove + breathing).coerceAtMost(heightPx * 0.25f)
        } else {
            0f
        }
        val geometry = PrecipGraphGeometry.compute(
            widthPx = widthPx,
            heightPx = heightPx,
            labelScale = labelScale,
            showHourlyIcons = showHourlyIcons,
            footerIconSize = footerIconSize,
            dpToPx = { textMeasurer.dpToPx(it) },
            topPaddingDp = GRAPH_TOP_PADDING_DP,
            hourLabelTextHeightPx = hourLabelTextHeightPx,
            stackedFooter = effectiveStackedFooter,
            textBlankAboveInkPx = textBlankAboveInkPx,
            minGraphTopPx = minGraphTopForHeader,
        )
        val footerBottomInset = geometry.footerBottomInset
        val graphTop = geometry.graphTop
        val graphBottom = geometry.graphBottom
        val graphHeight = geometry.graphHeight
        val hourWidth = widthPx.toFloat() / (hours.size - 1).coerceAtLeast(1)

        val points = mutableListOf<Pair<Float, Float>>()
        // Raw source values, never smoothed (shared PrecipGraphSeries).
        val probs = PrecipGraphSeries.values(hours.map { it.precipProbability })

        val rawMax = probs.maxOrNull() ?: 0f
        val yScaleMax = (rawMax * Y_SCALE_HEADROOM_FACTOR).coerceAtLeast(Y_SCALE_MIN).coerceAtMost(100f)

        hours.forEachIndexed { index, _ ->
            val x = hourWidth * index
            val prob = probs[index]
            val y = graphBottom - graphHeight * (prob / yScaleMax)
            points.add(x to y)
        }

        val nowX = HourlyTimelineGeometry.computeNowX(
            items = hours,
            points = points,
            currentTime = currentTime,
            hourWidth = hourWidth,
            isCurrentHour = { it.isCurrentHour },
            dateTimeOf = { it.dateTime },
        )

        val labelSignal = probs.map { it.roundToInt().coerceIn(0, 100) }
        // Candidate selection + placement is owned by the shared ValueLabelEngine; only this
        // renderer-specific "first labeled positive" index is computed here and passed in.
        val firstLabeledPositive = hours.indexOfFirst { it.precipProbability > 0 && it.showLabel }

        // Pre-calculate icon bounds for collision detection using the shared vertical band so
        // inline and stacked modes reserve the exact icon row.
        val drawnIconBounds = footerIconBounds?.toMutableList() ?: mutableListOf()
        if (footerIconBounds == null && showHourlyIcons) {
            val band = com.weatherwidget.shared.graph.HourlyFooterLayoutPlanner.verticalBand(
                heightPx = heightPx.toFloat(),
                textAscent = -hourLabelTextHeightPx,
                textDescent = 0f,
                iconSizePx = footerIconSize,
                stackedIconGapPx = textMeasurer.dpToPx(HourlyGraphDefaults.FOOTER_STACKED_ICON_GAP_DP * labelScale),
                footerBottomInsetPx = footerBottomInset,
                stacked = effectiveStackedFooter,
                drawsIcons = true,
                textBlankAboveInkPx = textBlankAboveInkPx,
            )
            val obstacleBottom = if (effectiveStackedFooter) band.textBottomPx else band.iconBottomPx
            hours.forEachIndexed { index, hour ->
                if (hour.iconRes != null) {
                    val x = hourWidth * index
                    val clampedX = x.coerceIn(footerIconSize / 2f, widthPx - footerIconSize / 2f)
                    val iconX = clampedX - footerIconSize / 2f
                    drawnIconBounds.add(PrecipRect(iconX, band.iconTopPx, iconX + footerIconSize, obstacleBottom))
                }
            }
        }

        val firstFutureIndex = hours.indexOfFirst { !it.dateTime.isBefore(currentTime) }
        val probabilityPlacements = ValueLabelEngine.computePrecipPlacements(
            labelSignal = labelSignal,
            points = points.map { ValueLabelEngine.GraphPoint(it.first, it.second) },
            firstFutureIndex = firstFutureIndex,
            geometry = ValueLabelEngine.Geometry(
                graphTop = graphTop,
                graphBottom = graphBottom,
                graphHeight = graphHeight,
                widthPx = widthPx.toFloat(),
                heightPx = heightPx.toFloat(),
                minTopPx = headerBandBottomPx,
            ),
            config = ValueLabelEngine.Config.precip(),
            measureText = textMeasurer.measureProbabilityText,
            textAscent = probAscent,
            textDescent = probDescent,
            dpToPx = textMeasurer.dpToPx,
            drawnIconBounds = drawnIconBounds.map { GraphRect(it.left, it.top, it.right, it.bottom) },
            firstLabeledPositive = firstLabeledPositive,
        ).map { p ->
            ProbabilityLabelPlacement(
                index = p.index,
                text = p.text,
                x = p.centerX,
                baselineY = p.baselineY,
                bounds = PrecipRect(p.box.left, p.box.top, p.box.right, p.box.bottom),
                debug = LabelPlacementDebug(
                    index = p.index,
                    hourLabel = hours[p.index].label,
                    probability = labelSignal[p.index],
                    placedAbove = p.placedAbove,
                    isGlobalMax = p.isGlobalMax,
                    isGlobalMin = p.isGlobalMin,
                    reason = p.reason,
                    isPeak = p.isPeak,
                    isValley = p.isValley,
                    isSoftDip = p.isSoftDip,
                    firstLabelBelowRuleApplied = p.isFirstRising && !p.placedAbove,
                ),
            )
        }

        // One shared call yields both series, so the forecast and actual totals cannot be sourced
        // from the same field by accident — the desktop defect fixed on 2026-09-01.
        val rainHours = hours.toRainHours()
        val selected = RainPeriodSelection.selectPeriods(
            hours = rainHours,
            mode = rainLabelMode,
            hourWidth = hourWidth,
            windowHours = rainAmountWindowHours,
        )
        val rainPeriods = selected.forecast
        val actualRainPeriods = selected.actual
        val dayNightBoundaryXs = if (rainLabelMode == RainLabelMode.DAY_NIGHT) {
            RainPeriodSelection.computeDayNightBoundaryXs(rainHours, hourWidth)
        } else {
            emptyList()
        }
        val rainCollisionBounds = probabilityPlacements.map { it.bounds }.toMutableList()

        val nowLabelPlacement = if (nowX != null) {
            val nowText = nowLabelText
            val nowTextWidth = textMeasurer.measureNowText(nowText)
            val (nowTextAscent, nowTextDescent) = textMeasurer.getNowTextBounds(nowText)
            HourlyIndicatorRenderer.computeNowLabelBounds(
                nowX = nowX,
                graphTop = graphTop,
                graphHeight = graphHeight,
                textWidth = nowTextWidth,
                fontAscent = nowTextAscent,
                fontDescent = nowTextDescent,
                drawnBounds = rainCollisionBounds.map { it.toRectF() },
                dpToPx = textMeasurer.dpToPx,
            )?.let {
                val bounds = PrecipRect.fromRectF(it.bounds)
                rainCollisionBounds.add(bounds)
                NowLabelPlacementDebug(x = nowX, baselineY = it.labelY, bounds = bounds)
            }
        } else {
            null
        }

        val grouped = rainLabelMode == RainLabelMode.DAY_NIGHT
        val windowBlocks = if (!grouped) emptyList() else com.weatherwidget.shared.graph.RainWindowLabels.place(
            blocks = com.weatherwidget.shared.graph.RainWindowLabels.blocks(
                rainHours,
                selected,
                headingStyle = com.weatherwidget.shared.graph.RainWindowLabels.headingStyleAt(currentTime),
            ),
            measure = object : com.weatherwidget.shared.graph.RainWindowLabels.Measure {
                override fun width(text: String, scale: Float) = textMeasurer.measureRunText(text, scale)
                override fun ascent(scale: Float) = textMeasurer.getRunBounds(scale).first
                override fun descent(scale: Float) = textMeasurer.getRunBounds(scale).second
            },
            widthPx = widthPx.toFloat(),
            graphTop = graphTop,
            graphBottom = graphBottom,
            graphHeight = graphHeight,
            initialCollisions = rainCollisionBounds.map { com.weatherwidget.shared.graph.GraphRect(it.left, it.top, it.right, it.bottom) },
            curvePoints = points,
            paddingPx = textMeasurer.dpToPx(com.weatherwidget.shared.graph.RainAmountLabelPlacer.PADDING_DP),
        )
        val rainPlacements = if (grouped) emptyList() else calculateRainAmountPlacements(
            rainPeriods = rainPeriods,
            geometry = GraphGeometry(widthPx, heightPx, graphTop, graphBottom, graphHeight),
            initialCollisionBounds = rainCollisionBounds,
            curvePoints = points,
            labelPrefix = "Pred ",
            measureText = textMeasurer.measureRainAmountText,
            getTextBounds = textMeasurer.getRainAmountTextBounds,
            dpToPx = textMeasurer.dpToPx
        )
        val actualRainPlacements = if (grouped) emptyList() else calculateRainAmountPlacements(
            rainPeriods = actualRainPeriods,
            geometry = GraphGeometry(widthPx, heightPx, graphTop, graphBottom, graphHeight),
            initialCollisionBounds = rainCollisionBounds + rainPlacements.map { it.bounds },
            curvePoints = points,
            labelPrefix = "Act ",
            observed = true,
            measureText = textMeasurer.measureActualRainAmountText,
            getTextBounds = textMeasurer.getActualRainAmountTextBounds,
            dpToPx = textMeasurer.dpToPx
        )

        val radarRainPlacements = if (grouped) emptyList() else calculateRainAmountPlacements(
            rainPeriods = selected.radar,
            geometry = GraphGeometry(widthPx, heightPx, graphTop, graphBottom, graphHeight),
            initialCollisionBounds = rainCollisionBounds + rainPlacements.map { it.bounds } + actualRainPlacements.map { it.bounds },
            curvePoints = points,
            measureText = textMeasurer.measureActualRainAmountText,
            getTextBounds = textMeasurer.getActualRainAmountTextBounds,
            dpToPx = textMeasurer.dpToPx
        )
        // Bitmap px per screen dp: the bitmap may be drawn downscaled and stretched (Fold 4: 0.33x),
        // so the device density alone made every slot look a third as wide and drew only ticks.
        val radarTicks = com.weatherwidget.shared.graph.RadarTicks.build(
            rainHours, { hourWidth * it }, hourWidth,
            pxPerDp = textMeasurer.dpToPx(1f) * bitmapScale.coerceAtMost(1f),
        )
        if (radarTicks.isNotEmpty()) onDebugLog?.invoke(
            "radarMarks n=${radarTicks.size} shapes=${radarTicks.groupingBy { it.shape }.eachCount()} " +
                "slotDp=${"%.1f".format(hourWidth / 6f / (textMeasurer.dpToPx(1f) * bitmapScale.coerceAtMost(1f)))}",
        )

        val overlayBounds = (
            probabilityPlacements.map { it.bounds } +
                rainPlacements.map { it.bounds } +
                actualRainPlacements.map { it.bounds } +
                radarRainPlacements.map { it.bounds } +
                windowBlocks.map { PrecipRect(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom) }
            ).toMutableList()
        nowLabelPlacement?.let { overlayBounds.add(it.bounds) }

        val (today, leftDate, rightDate, leftText, rightText) =
            HourlyTimelineGeometry.dayLabelEndpoints(hours.first().dateTime, hours.last().dateTime, currentTime)
        val dayLabelFontMetrics = textMeasurer.getDayTextBounds(false)
        val todayLabelFontMetrics = textMeasurer.getDayTextBounds(true)
        val computedDayPlacements = HourlyIndicatorRenderer.computeDayLabelPlacements(
            leftDate = leftDate,
            rightDate = rightDate,
            leftText = leftText,
            rightText = rightText,
            widthPx = widthPx.toFloat(),
            today = today,
            graphTop = graphTop,
            graphBottom = graphBottom,
            dayLabelFontMetrics = dayLabelFontMetrics,
            todayLabelFontMetrics = todayLabelFontMetrics,
            measureDayText = textMeasurer.measureDayText,
            drawnLabelBounds = overlayBounds.map { GraphRect(it.left, it.top, it.right, it.bottom) },
            drawnIconBounds = drawnIconBounds.map { GraphRect(it.left, it.top, it.right, it.bottom) },
            curveSeries = listOf(points),
            curvePadPx = textMeasurer.dpToPx(
                com.weatherwidget.shared.graph.HourlyDayLabelPlacer.CURVE_PAD_DP * bitmapScale.coerceAtMost(1f),
            ),
        )
        val dayPlacements = computedDayPlacements.map {
            DayLabelPlacementDebug(
                side = it.side,
                dayText = it.text,
                date = it.date,
                x = it.x,
                y = it.y,
                placement = it.placement,
                isToday = it.isToday,
            )
        }
        overlayBounds.addAll(
            computedDayPlacements.map {
                PrecipRect(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom)
            },
        )

        val zoneId = java.time.ZoneId.systemDefault()
        val firstHourMs = hours.first().dateTime.atZone(zoneId).toInstant().toEpochMilli()
        val lastHourMs = hours.last().dateTime.atZone(zoneId).toInstant().toEpochMilli()
        val nowMs = currentTime.atZone(zoneId).toInstant().toEpochMilli()
        val effectiveRadarFrames = if (radarFrames.isNotEmpty()) radarFrames else hours.flatMap { it.radar?.frames.orEmpty() }
        val pastTimeline = com.weatherwidget.shared.radar.ObservedRainTimeline.buildPast(
            radarFrames = effectiveRadarFrames,
            observations = observations,
            windowStartMs = firstHourMs,
            windowEndMs = lastHourMs + 3_600_000L,
            nowMs = nowMs,
            zone = zoneId,
        )
        val futureBars = com.weatherwidget.shared.radar.ObservedRainTimeline.buildFuture(
            hourly = hours.map { h ->
                com.weatherwidget.data.model.HourlyForecast(
                    dateTime = h.dateTime.atZone(zoneId).toInstant().toEpochMilli(),
                    temperature = 0f,
                    condition = "",
                    precipProbability = h.precipProbability,
                    precipAmountMm = h.precipAmountMm,
                )
            },
            nowcastSlots = nowcastSlots,
            nowMs = nowMs,
            windowEndMs = lastHourMs + 3_600_000L,
        )
        val pxPerDp = textMeasurer.dpToPx(1f) * bitmapScale.coerceAtMost(1f)
        val xAtTime: (Long) -> Float = { ms -> ((ms - firstHourMs).toFloat() / 3_600_000f) * hourWidth }
        val showerCallouts = com.weatherwidget.shared.graph.RainShowerLabels.place(
            showers = pastTimeline.showers,
            xAtTime = xAtTime,
            widthPx = widthPx.toFloat(),
            graphTop = graphTop,
            graphBottom = graphBottom,
            graphHeight = graphHeight,
            pxPerDp = pxPerDp,
            measure = object : com.weatherwidget.shared.graph.RainShowerLabels.Measure {
                override fun width(text: String, scale: Float) = textMeasurer.measureRunText(text, scale * 0.60f)
                override fun ascent(scale: Float) = textMeasurer.getRunBounds(scale * 0.60f).first
                override fun descent(scale: Float) = textMeasurer.getRunBounds(scale * 0.60f).second
            },
            initialCollisions = overlayBounds.map { GraphRect(it.left, it.top, it.right, it.bottom) },
            zone = zoneId,
            bars = pastTimeline.bars + futureBars.nowcastBars + futureBars.forecastBars,
        )
        overlayBounds.addAll(showerCallouts.map { PrecipRect(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom) })

        var watermarkPlacement: WatermarkPlacementDebug? = null
        if (hours.size >= HourlyGraphDefaults.WATERMARK_MIN_HOURS) {
            val iconSizePx = textMeasurer.dpToPx(HourlyGraphDefaults.WATERMARK_ICON_SIZE_DP).toInt()
            val halfIcon = iconSizePx / 2f
            val xFractions = HourlyGraphDefaults.OVERLAY_X_FRACTIONS
            val yFractions = HourlyGraphDefaults.OVERLAY_Y_FRACTIONS

            var placed = false
            for (yFrac in yFractions) {
                for (xFrac in xFractions) {
                    val cx = widthPx * xFrac
                    val cy = graphTop + graphHeight * yFrac
                    val bounds = PrecipRect(cx - halfIcon, cy - halfIcon, cx + halfIcon, cy + halfIcon)
                    if (bounds.left < 0f || bounds.right > widthPx) continue
                    if (bounds.top < graphTop || bounds.bottom > graphBottom) continue
                    if (overlayBounds.any { it.intersects(bounds) }) continue

                    watermarkPlacement = WatermarkPlacementDebug(x = bounds.left, y = bounds.top, xFrac = xFrac, yFrac = yFrac)
                    overlayBounds.add(bounds)
                    placed = true
                    break
                }
                if (placed) break
            }
        }

        return PrecipGraphLayout(
            points = points,
            probabilityPlacements = probabilityPlacements,
            rainAmountPlacements = rainPlacements,
            actualRainAmountPlacements = actualRainPlacements,
            radarRainAmountPlacements = radarRainPlacements,
            windowBlocks = windowBlocks,
            radarTicks = radarTicks,
            pastTimeline = pastTimeline,
            futureBars = futureBars,
            showerCallouts = showerCallouts,
            graphTop = graphTop,
            graphBottom = graphBottom,
            graphHeight = graphHeight,
            hourWidth = hourWidth,
            nowX = nowX,
            labelSignal = labelSignal,
            nowLabelPlacement = nowLabelPlacement,
            dayLabelPlacements = dayPlacements,
            watermarkPlacement = watermarkPlacement,
            iconBounds = drawnIconBounds,
            dayNightBoundaryXs = dayNightBoundaryXs,
            occupiedBounds = overlayBounds + drawnIconBounds,
        )
    }

    /** A window-block run's paint: [base] at [scale] of its size, drawn from its left edge. */
    private fun windowRunPaint(base: android.graphics.Paint, scale: Float) = android.graphics.Paint(base).apply {
        textSize = base.textSize * scale
        textAlign = android.graphics.Paint.Align.LEFT
    }

    private fun ensurePaints(context: Context, heightDp: Float, labelScale: Float) =
        PrecipitationGraphStyle.ensurePaints(context, heightDp, labelScale)

    data class GraphGeometry(
        val widthPx: Int,
        val heightPx: Int,
        val graphTop: Float,
        val graphBottom: Float,
        val graphHeight: Float,
    )

    internal fun calculateRainAmountPlacements(
        rainPeriods: List<RainPeriod>,
        geometry: GraphGeometry,
        initialCollisionBounds: List<PrecipRect>,
        curvePoints: List<Pair<Float, Float>>,
        labelPrefix: String = "",
        observed: Boolean = false,
        measureText: (String) -> Float,
        getTextBounds: (String) -> Pair<Float, Float>,
        dpToPx: (Float) -> Float
    ): List<RainAmountPlacement> {
        val sharedBounds = initialCollisionBounds.map { com.weatherwidget.shared.graph.GraphRect(it.left, it.top, it.right, it.bottom) }
        val sharedPlacements = com.weatherwidget.shared.graph.RainAmountLabelPlacer.calculatePlacements(
            rainPeriods = rainPeriods,
            widthPx = geometry.widthPx.toFloat(),
            graphTop = geometry.graphTop,
            graphBottom = geometry.graphBottom,
            graphHeight = geometry.graphHeight,
            initialCollisionBounds = sharedBounds,
            curvePoints = curvePoints,
            labelPrefix = labelPrefix,
            observed = observed,
            measureText = measureText,
            getTextBounds = getTextBounds,
            paddingPx = dpToPx(com.weatherwidget.shared.graph.RainAmountLabelPlacer.PADDING_DP),
        )
        return sharedPlacements.map {
            RainAmountPlacement(
                text = it.text,
                x = it.x,
                y = it.y,
                bounds = PrecipRect(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom),
                overlapArea = it.overlapArea,
            )
        }
    }

    private data class RainCandidate(
        val x: Float,
        val y: Float,
        val bounds: PrecipRect,
        val overlapArea: Float,
    )

    fun renderGraph(
        context: Context,
        hours: List<PrecipHourData>,
        widthPx: Int,
        heightPx: Int,
        currentTime: LocalDateTime,
        bitmapScale: Float = 1f,
        hourLabelSpacingDp: Float = HourlyGraphDefaults.DEFAULT_HOUR_LABEL_SPACING_DP,
        rainAmountWindowHours: Int = 0,
        rainLabelMode: RainLabelMode = RainLabelMode.WINDOW_TOTAL,
        numColumns: Int = 0,
        job: Job? = null,
        onDebugLog: ((String) -> Unit)? = null,
        onLabelPlaced: ((LabelPlacementDebug) -> Unit)? = null,
        onHourIconDrawn: ((index: Int) -> Unit)? = null,
        onDayLabelPlaced: ((DayLabelPlacementDebug) -> Unit)? = null,
        onWatermarkPlaced: ((WatermarkPlacementDebug) -> Unit)? = null,
        showErrorWatermark: Boolean = false,
        errorSourceLabel: String? = null,
        errorCode: String? = null,
        errorFailureTimeMs: Long? = null,
        errorRetryAtMs: Long? = null,
        errorBannerSinceMs: Long? = null,
        /** The "Sim loop" pill's label; null draws no pill. */
        simLoopLabel: String? = null,
        /** The "Radar" pill's label; null draws no pill. Placed before Sim loop (`SimLoopPill.placeRadarAndSimLoop`). */
        radarLabel: String? = null,
        /** Where each pill was drawn (bitmap px; null when not offered or no space fit it) and the plot's bottom. */
        onPillsPlaced: ((radar: RectF?, simLoop: RectF?, plotBottomPx: Float) -> Unit)? = null,
        /** The radar marks as drawn (bitmap px) and the plot's bottom, for the strip's tap zone. */
        onRadarMarksPlaced: ((marks: List<com.weatherwidget.shared.graph.RadarTicks.Tick>, plotBottomPx: Float) -> Unit)? = null,
        /** Past shower spans & time mapping as drawn (bitmap px), for rich 2-line tap/hover details. */
        onPastShowersPlaced: ((showers: List<com.weatherwidget.shared.radar.ObservedRainTimeline.ShowerSpan>, xAtTime: (Long) -> Float, plotTopPx: Float, plotBottomPx: Float) -> Unit)? = null,
        /** Future Nowcast & hourly forecast rainfall bars as drawn, for tap/hover details. */
        onFutureBarsPlaced: ((futureBars: com.weatherwidget.shared.radar.ObservedRainTimeline.FutureBars) -> Unit)? = null,
        /** Official rain-gauge tip markers as drawn along the bottom axis, for tap/hover details. */
        onGaugeMarkersPlaced: ((gaugeMarkers: List<com.weatherwidget.shared.radar.ObservedRainTimeline.GaugeMarker>) -> Unit)? = null,
        /** Rain-chance curve scrub geometry for Android fullscreen long-press scrubbing. */
        onScrubGeometryResolved: ((PrecipScrubGeometry) -> Unit)? = null,
        /** Window observations (official stations + Tomorrow.io 5m) for station rails & shower detail. */
        observations: List<com.weatherwidget.data.model.ObservationReading> = emptyList(),
        /** Window radar frames (wet frames at the site) for 10-min perceptual intensity bars. */
        radarFrames: List<com.weatherwidget.shared.radar.RadarFrameRow> = emptyList(),
        /** Open-Meteo's next 2 h at 15 min (`:shared` NowcastDisplay.bandSlots); empty draws no band. */
        nowcastSlots: List<com.weatherwidget.shared.nowcast.NowcastSlot> = emptyList(),
        /** Bitmap px from top covered by an overlaying RemoteViews header (`0f` on Fullscreen). */
        headerBandBottomPx: Float = 0f,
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

        val density = context.resources.displayMetrics.density
        val heightDp = heightPx / density
        val labelScale = bitmapScale.coerceAtMost(1f)
        val paints = ensurePaints(context, heightDp, labelScale)
        val showHourlyIcons = hours.any { it.iconRes != null } && widthPx >= HourlyGraphDefaults.MIN_ICON_GRAPH_WIDTH_PX
        val footerIconSize = HourlyFooterRenderer.iconSize(paints.hourLabelTextPaint)
        val footerTextHeight = HourlyFooterRenderer.textHeight(paints.hourLabelTextPaint)
        val stackedCandidate = showHourlyIcons && HourlyFooterRenderer.shouldStack(heightPx, density, labelScale)
        val footerHourWidth = widthPx.toFloat() / (hours.size - 1).coerceAtLeast(1)
        val footerPoints = hours.indices.map { index -> footerHourWidth * index to 0f }
        val minHourLabelSpacing = dpToPx(context, hourLabelSpacingDp)
        val footerPlan = HourlyFooterRenderer.planHourLabels(
            items = hours,
            points = footerPoints,
            widthPx = widthPx,
            heightPx = heightPx,
            minHourLabelSpacing = minHourLabelSpacing,
            hourLabelTextPaint = paints.hourLabelTextPaint,
            dpToPx = { dpToPx(context, it) },
            showLabel = { it.showLabel },
            labelText = { it.label },
            iconSize = footerIconSize,
            iconTextGapDp = HourlyFooterRenderer.iconGapDp(numColumns),
            hasIcon = { showHourlyIcons && it.iconRes != null },
            isDateLabel = { it.isDateLabel },
            iconsAvailable = showHourlyIcons,
            stacked = stackedCandidate,
            stackedIconGapDp = HourlyGraphDefaults.FOOTER_STACKED_ICON_GAP_DP * labelScale,
        )
        val footerIconBounds =
            footerPlan.placements.mapNotNull { placement ->
                placement.obstacleBounds(footerPlan.stacked)?.let {
                    PrecipRect(it.left, it.top, it.right, it.bottom)
                }
            }

        val textMeasurer = TextMeasurer(
            measureProbabilityText = { paints.percentLabelPaint.measureText(it) },
            getProbabilityTextBounds = {
                val fm = paints.percentLabelPaint.fontMetrics
                (fm?.ascent ?: -paints.percentLabelPaint.textSize) to (fm?.descent ?: 0f)
            },
            measureRainAmountText = { paints.rainAmountPaint.measureText(it) },
            getRainAmountTextBounds = {
                val fm = paints.rainAmountPaint.fontMetrics
                (fm?.ascent ?: -paints.rainAmountPaint.textSize) to (fm?.descent ?: 0f)
            },
            measureActualRainAmountText = { paints.actualRainAmountPaint.measureText(it) },
            getActualRainAmountTextBounds = {
                val fm = paints.actualRainAmountPaint.fontMetrics
                (fm?.ascent ?: -paints.actualRainAmountPaint.textSize) to (fm?.descent ?: 0f)
            },
            dpToPx = { dpToPx(context, it) },
            measureNowText = { paints.nowLabelTextPaint.measureText(it) },
            getNowTextBounds = {
                val fm = paints.nowLabelTextPaint.fontMetrics
                (fm?.ascent ?: -paints.nowLabelTextPaint.textSize) to (fm?.descent ?: 0f)
            },
            measureDayText = { text, isToday ->
                (if (isToday) paints.todayDayLabelPaint else paints.dayLabelTextPaint).measureText(text)
            },
            getDayTextBounds = { isToday ->
                val paint = if (isToday) paints.todayDayLabelPaint else paints.dayLabelTextPaint
                val fm = paint.fontMetrics
                (fm?.ascent ?: -paint.textSize) to (fm?.descent ?: 0f)
            },
            measureRunText = { text, scale -> windowRunPaint(paints.rainAmountPaint, scale).measureText(text) },
            getRunBounds = { scale ->
                val fm = windowRunPaint(paints.rainAmountPaint, scale).fontMetrics
                -(fm?.ascent ?: -paints.rainAmountPaint.textSize * scale) to (fm?.descent ?: 0f)
            },
        )

        val nowLabelText = context.getString(R.string.forecast_hourly_legend)
        val layout = calculateLayout(
            hours = hours,
            widthPx = widthPx,
            heightPx = heightPx,
            currentTime = currentTime,
            bitmapScale = bitmapScale,
            rainAmountWindowHours = rainAmountWindowHours,
            rainLabelMode = rainLabelMode,
            showHourlyIcons = showHourlyIcons,
            footerIconSize = footerIconSize,
            footerIconBounds = footerIconBounds,
            textMeasurer = textMeasurer,
            onDebugLog = onDebugLog,
            nowLabelText = nowLabelText,
            hourLabelTextHeightPx = footerTextHeight,
            stackedFooter = footerPlan.stacked,
            textBlankAboveInkPx = if (footerPlan.stacked) HourlyFooterRenderer.paintBlankAboveInk(paints.hourLabelTextPaint) else 0f,
            observations = observations,
            radarFrames = radarFrames,
            nowcastSlots = nowcastSlots,
            headerBandBottomPx = headerBandBottomPx,
        )

        // --- Draw current-time line early so it's behind labels and curves (lowest z-order) ---
        HourlyIndicatorRenderer.drawNowLine(
            canvas = canvas,
            nowX = layout.nowX,
            graphTop = layout.graphTop,
            graphHeight = layout.graphHeight,
            currentTimePaint = paints.currentTimePaint
        )

        val zoneId = java.time.ZoneId.systemDefault()
        val firstHourMs = hours.first().dateTime.atZone(zoneId).toInstant().toEpochMilli()
        val xAtTime: (Long) -> Float = { ms -> ((ms - firstHourMs).toFloat() / 3_600_000f) * layout.hourWidth }
        val pxPerDp = dpToPx(context, 1f) * labelScale

        // Primary rainfall-first layers: future forecast/nowcast bars + past radar/station bars & rails.
        drawRainfallBars(canvas, layout.futureBars.forecastBars, xAtTime, widthPx.toFloat(), layout.graphBottom, layout.graphHeight, pxPerDp, drawTopCap = true)
        drawRainfallBars(canvas, layout.futureBars.nowcastBars, xAtTime, widthPx.toFloat(), layout.graphBottom, layout.graphHeight, pxPerDp, drawTopCap = false)
        drawRainfallBars(canvas, layout.pastTimeline.bars, xAtTime, widthPx.toFloat(), layout.graphBottom, layout.graphHeight, pxPerDp, drawTopCap = false)
        drawStationRailsAndGauges(canvas, layout.pastTimeline, xAtTime, widthPx.toFloat(), layout.graphBottom, pxPerDp)

        // Deprioritized rain-chance (%) curve: ghosted past (< NOW), quiet muted future (>= NOW).
        drawQuietChanceCurve(canvas, hours, layout, paints, widthPx.toFloat(), heightPx.toFloat())

        // --- Draw labels and current-time indicator ---
        HourlyFooterRenderer.drawPlan(
            canvas = canvas,
            plan = footerPlan,
            hourLabelTextPaint = paints.hourLabelTextPaint,
        ) { index, iconRect ->
            val hour = hours[index]
            val iconRes = hour.iconRes ?: return@drawPlan
            HourlyFooterRenderer.drawHourIcon(
                context, canvas, iconRes, iconRect,
                isRainy = hour.isRainy, isMixed = hour.isMixed,
                isNight = hour.isNight, isTwilight = hour.isTwilight, isSunny = hour.isSunny,
            )
            onHourIconDrawn?.invoke(index)
        }

        for (placement in layout.probabilityPlacements) {
            val isFuture = !hours[placement.index].dateTime.isBefore(currentTime)
            val paint = if (isFuture) paints.percentLabelPaint else paints.pastPercentLabelPaint
            canvas.drawText(placement.text, placement.x, placement.baselineY, paint)
            if (placement.index == hours.lastIndex) {
                val logMsg = "PLACED end label: ${placement.text} at right edge"
                Log.d(TAG, logMsg)
                onDebugLog?.invoke(logMsg)
            }
            onLabelPlaced?.invoke(placement.debug)
        }

        for (placement in layout.rainAmountPlacements) {
            canvas.drawText(placement.text, placement.x, placement.y, paints.rainAmountPaint)
            val logMsg = "rainAmountPlaced: \"${placement.text}\" at x=${placement.x} y=${placement.y} widgetSize=${widthPx}x${heightPx} overlapArea=${placement.overlapArea}"
            Log.d(TAG, logMsg)
            onDebugLog?.invoke(logMsg)
        }
        for (placement in layout.actualRainAmountPlacements) {
            canvas.drawText(placement.text, placement.x, placement.y, paints.actualRainAmountPaint)
            val logMsg = "actualRainAmountPlaced: \"${placement.text}\" at x=${placement.x} y=${placement.y} widgetSize=${widthPx}x${heightPx} overlapArea=${placement.overlapArea}"
            Log.d(TAG, logMsg)
            onDebugLog?.invoke(logMsg)
        }

        // Radar rain no gauge measured, in the radar colour (shared RadarRain.LABEL_ARGB, as desktop).
        val radarLabelPaint = android.graphics.Paint(paints.actualRainAmountPaint).apply {
            color = com.weatherwidget.shared.radar.RadarRain.LABEL_ARGB.toInt()
        }
        for (placement in layout.radarRainAmountPlacements) {
            canvas.drawText(placement.text, placement.x, placement.y, radarLabelPaint)
            val logMsg = "radarRainPlaced: \"${placement.text}\" at x=${placement.x} y=${placement.y}"
            Log.v(TAG, logMsg)
            onDebugLog?.invoke(logMsg)
        }
        // Day/night mode: one block per window ("8a–8p" over Pred and Act; shared RainWindowLabels, as desktop).
        for (block in layout.windowBlocks) {
            for (placed in block.runs) {
                val base = when (placed.run.role) {
                    com.weatherwidget.shared.graph.RainWindowLabels.Role.ACT -> paints.actualRainAmountPaint
                    else -> paints.rainAmountPaint
                }
                val paint = windowRunPaint(base, placed.run.scale).apply {
                    when (placed.run.role) {
                        com.weatherwidget.shared.graph.RainWindowLabels.Role.HEADING -> alpha = 153
                        com.weatherwidget.shared.graph.RainWindowLabels.Role.RADAR -> color = com.weatherwidget.shared.radar.RadarRain.LABEL_ARGB.toInt()
                        else -> Unit
                    }
                }
                canvas.drawText(placed.run.text, placed.x, placed.baseline, paint)
            }
            val logMsg = "rainWindowBlock: \"${block.text}\" at ${block.bounds}"
            Log.d(TAG, logMsg)
            onDebugLog?.invoke(logMsg)
        }
        drawShowerCallouts(canvas, layout.showerCallouts, paints.rainAmountPaint)

        val drawnLabelBounds = (
            layout.probabilityPlacements.map { it.bounds.toRectF() } +
                layout.rainAmountPlacements.map { it.bounds.toRectF() } +
                layout.actualRainAmountPlacements.map { it.bounds.toRectF() } +
                layout.radarRainAmountPlacements.map { it.bounds.toRectF() } +
                layout.windowBlocks.map { RectF(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom) }
            ).toMutableList()

        // Day/night dividers span the full plot height so the day vs night regions read clearly;
        // drawn before the NOW line so NOW stays visually dominant where they coincide.
        for (boundaryX in layout.dayNightBoundaryXs) {
            canvas.drawLines(
                floatArrayOf(boundaryX, layout.graphTop, boundaryX, layout.graphBottom),
                paints.dayNightDividerPaint,
            )
        }
        layout.nowLabelPlacement?.let { placement ->
            canvas.drawText(nowLabelText, placement.x, placement.baselineY, paints.nowLabelTextPaint)
            drawnLabelBounds.add(placement.bounds.toRectF())
        }

        for (placement in layout.dayLabelPlacements) {
            val paint = if (placement.isToday) paints.todayDayLabelPaint else paints.dayLabelTextPaint
            canvas.drawText(placement.dayText, placement.x, placement.y, paint)
            onDayLabelPlaced?.invoke(placement)
        }

        // Rain cloud icon watermark
        val rainDrawable = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.ic_weather_rain)
        if (rainDrawable != null && layout.watermarkPlacement != null) {
            val placement = layout.watermarkPlacement
            val iconSizePx = dpToPx(context, HourlyGraphDefaults.WATERMARK_ICON_SIZE_DP).toInt()
            rainDrawable.alpha = HourlyGraphDefaults.WATERMARK_ALPHA
            rainDrawable.setBounds(placement.x.toInt(), placement.y.toInt(), (placement.x + iconSizePx).toInt(), (placement.y + iconSizePx).toInt())
            rainDrawable.draw(canvas)
            onWatermarkPlaced?.invoke(placement)
        }
        if (showErrorWatermark) {
            val watermarkDensity = context.resources.displayMetrics.density * bitmapScale
            GraphFailureWatermarkRenderer.drawLocalized(
                    context, canvas, widthPx.toFloat(), heightPx.toFloat(), watermarkDensity,
                    errorSourceLabel, errorCode, errorFailureTimeMs, errorBannerSinceMs, errorRetryAtMs,
                )
        }

        if (simLoopLabel != null || radarLabel != null) {
            val (radar, simLoop) = drawPills(canvas, layout, paints, radarLabel, simLoopLabel, widthPx, density * labelScale)
            fun describe(name: String, label: String?, pill: RectF?) = when {
                label == null -> "${name}_PILL reason=not_offered"
                pill == null -> "${name}_PILL reason=no_space bitmap=${widthPx}x${heightPx}"
                else -> "${name}_PILL placed rect=${pill.left.toInt()},${pill.top.toInt()},${pill.right.toInt()},${pill.bottom.toInt()} bitmap=${widthPx}x${heightPx}"
            }
            // Persisted by the caller with the tap zones it chose.
            Log.d(TAG, describe("RADAR", radarLabel, radar))
            Log.d(TAG, describe("SIM_LOOP", simLoopLabel, simLoop))
            onPillsPlaced?.invoke(radar, simLoop, layout.graphBottom)
        }
        onRadarMarksPlaced?.invoke(layout.radarTicks, layout.graphBottom)
        onPastShowersPlaced?.invoke(layout.pastTimeline.showers, xAtTime, layout.graphTop, layout.graphBottom)
        onFutureBarsPlaced?.invoke(layout.futureBars)
        onGaugeMarkersPlaced?.invoke(layout.pastTimeline.gaugeMarkers)
        onScrubGeometryResolved?.invoke(
            PrecipScrubGeometry(
                points = hours.mapIndexed { i, h ->
                    com.weatherwidget.shared.graph.PrecipScrubLogic.Point(
                        x = layout.points[i].first,
                        y = layout.points[i].second,
                        timestampMs = h.dateTime.atZone(zoneId).toInstant().toEpochMilli(),
                        precipProbability = layout.labelSignal[i],
                        precipAmountMm = h.precipAmountMm,
                    )
                },
                graphTop = layout.graphTop,
                graphBottom = layout.graphBottom,
                nowMs = currentTime.atZone(zoneId).toInstant().toEpochMilli(),
            ),
        )

        return bitmap
    }

    private fun drawRainfallBars(
        canvas: Canvas,
        bars: List<com.weatherwidget.shared.radar.ObservedRainTimeline.IntensityBar>,
        xAtTime: (Long) -> Float,
        widthPx: Float,
        graphBottom: Float,
        graphHeight: Float,
        pxPerDp: Float,
        drawTopCap: Boolean,
    ) {
        if (bars.isEmpty()) return
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val capPaint = if (drawTopCap) {
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = com.weatherwidget.shared.graph.RainIntensityScale.COLOR_FORECAST_BAR_CAP_ARGB.toInt()
                strokeWidth = 1.5f * pxPerDp
                style = Paint.Style.STROKE
            }
        } else {
            null
        }
        val radius = 1.5f * pxPerDp
        for (bar in bars) {
            val left = xAtTime(bar.startMs)
            val right = xAtTime(bar.endMs)
            if (right < 0f || left > widthPx) continue
            val clampedLeft = left.coerceAtLeast(0f)
            val clampedRight = maxOf(right.coerceAtMost(widthPx), clampedLeft + 1.5f * pxPerDp)
            val height = com.weatherwidget.shared.graph.RainIntensityScale.barHeightPx(bar.heightFraction, graphHeight)
                .coerceAtLeast(2f * pxPerDp)
            val top = graphBottom - height
            fillPaint.color = bar.argb.toInt()
            canvas.drawRoundRect(clampedLeft, top, clampedRight, graphBottom, radius, radius, fillPaint)
            if (capPaint != null) {
                canvas.drawLine(clampedLeft, top, clampedRight, top, capPaint)
            }
        }
    }

    private fun drawStationRailsAndGauges(
        canvas: Canvas,
        timeline: com.weatherwidget.shared.radar.ObservedRainTimeline.PastTimeline,
        xAtTime: (Long) -> Float,
        widthPx: Float,
        graphBottom: Float,
        pxPerDp: Float,
    ) {
        if (timeline.stationRails.isNotEmpty()) {
            val railPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = com.weatherwidget.shared.graph.RainIntensityScale.COLOR_STATION_RAIL_ARGB.toInt()
                style = Paint.Style.FILL
            }
            for (rail in timeline.stationRails) {
                val left = xAtTime(rail.startMs).coerceIn(0f, widthPx)
                val right = xAtTime(rail.endMs).coerceIn(0f, widthPx)
                if (right <= left) continue
                val h = (if (rail.isHeavyOrModerate) {
                    com.weatherwidget.shared.graph.RainIntensityScale.STATION_RAIL_HEAVY_DP
                } else {
                    com.weatherwidget.shared.graph.RainIntensityScale.STATION_RAIL_LIGHT_DP
                }) * pxPerDp
                canvas.drawRect(left, graphBottom - h, maxOf(right, left + 2f * pxPerDp), graphBottom, railPaint)
            }
        }
        if (timeline.gaugeMarkers.isNotEmpty()) {
            val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = com.weatherwidget.shared.graph.RainIntensityScale.COLOR_GAUGE_MARKER_ARGB.toInt()
                style = Paint.Style.FILL
            }
            val r = 2.5f * pxPerDp
            for (marker in timeline.gaugeMarkers) {
                val cx = xAtTime(marker.timestampMs)
                if (cx < 0f || cx > widthPx) continue
                canvas.drawCircle(cx, graphBottom - r, r, dotPaint)
            }
        }
    }

    private fun drawQuietChanceCurve(
        canvas: Canvas,
        hours: List<PrecipHourData>,
        layout: PrecipGraphLayout,
        paints: PrecipitationGraphStyle.PaintSet,
        widthPx: Float,
        heightPx: Float,
    ) {
        val (curvePath, _) = AndroidCurvePathBuilder.buildSmoothCurveAndFillPaths(layout.points, layout.graphBottom)
        val splitX = layout.nowX ?: if (hours.last().isCurrentHour) widthPx else 0f
        if (splitX > 0f) {
            canvas.save()
            canvas.clipRect(0f, 0f, splitX, heightPx)
            canvas.drawPath(curvePath, paints.pastCurvePaint)
            canvas.restore()
        }
        if (splitX < widthPx) {
            canvas.save()
            canvas.clipRect(splitX, 0f, widthPx, heightPx)
            StaleSpanDrawing.drawDimmingStale(
                canvas, curvePath, paints.curvePaint,
                xs = layout.points.map { it.first }, stale = hours.map { it.isStaleForecast },
                widthPx = widthPx, heightPx = heightPx,
            )
            canvas.restore()
        }
    }

    private fun drawShowerCallouts(
        canvas: Canvas,
        callouts: List<com.weatherwidget.shared.graph.RainShowerLabels.PlacedCallout>,
        baseAmountPaint: Paint,
    ) {
        if (callouts.isEmpty()) return
        for (callout in callouts) {
            for (placed in callout.runs) {
                val paint = windowRunPaint(baseAmountPaint, placed.run.scale * 0.60f).apply {
                    color = placed.run.argb.toInt()
                    if (placed.run.role == com.weatherwidget.shared.graph.RainShowerLabels.Role.TIME) {
                        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
                    }
                }
                canvas.drawText(placed.run.text, placed.x, placed.baseline, paint)
            }
        }
    }

    /**
     * Maps the renderer's row type onto the shared one. The actual field is passed through as-is:
     * [PrecipViewHandler] has already nulled it for hours that have not elapsed, and that gate is
     * what keeps an "Act" label out of the future.
     */
    /**
     * The 15-minute nowcast as bars along the plot's bottom, over the chance fill and under every
     * label (`plans/261021-open-meteo-15-min-nowcast.md`). Geometry is `:shared` NowcastBand.
     */
    private fun drawNowcastBand(
        canvas: Canvas,
        hours: List<PrecipHourData>,
        layout: PrecipGraphLayout,
        slots: List<com.weatherwidget.shared.nowcast.NowcastSlot>,
        onDebugLog: ((String) -> Unit)?,
    ) {
        if (slots.isEmpty() || hours.isEmpty()) return
        val firstHourMs = hours.first().dateTime.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val bars = com.weatherwidget.shared.nowcast.NowcastBand.bars(slots, firstHourMs, layout.hourWidth)
        if (bars.isEmpty()) return
        val maxHeight = layout.graphHeight * com.weatherwidget.shared.nowcast.NowcastBand.BAND_HEIGHT_FRACTION
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(COLOR_NOWCAST_BAND)
            style = Paint.Style.FILL
        }
        for (bar in bars) {
            canvas.drawRect(bar.leftX, layout.graphBottom - maxHeight * bar.heightFraction, bar.rightX, layout.graphBottom, paint)
        }
        val msg = "nowcastBand: bars=${bars.size} x=${bars.first().leftX.toInt()}..${bars.last().rightX.toInt()}"
        Log.d(TAG, msg)
        onDebugLog?.invoke(msg)
    }

    /**
     * Draws the "Radar" and "Sim loop" pills in the plot's empty space ([SimLoopPill]) and returns
     * their rects (radar, sim loop), null for one not offered or not fitting. Over the curve only
     * when nothing clear exists; the fill is translucent. The plot starts at graphTop (44dp), below
     * the header buttons, so the search never offers a pill a slot under them.
     */
    private fun drawPills(
        canvas: Canvas,
        layout: PrecipGraphLayout,
        paints: PrecipitationGraphStyle.PaintSet,
        radarLabel: String?,
        simLoopLabel: String?,
        widthPx: Int,
        pxPerDp: Float,
    ): Pair<RectF?, RectF?> {
        val plot = GraphRect(0f, layout.graphTop, widthPx.toFloat(), layout.graphBottom)
        val veto = buildList {
            layout.nowX?.let {
                add(NowIndicatorGeometry.nowLineBounds(it, layout.graphTop, layout.graphHeight, paints.currentTimePaint.strokeWidth.coerceAtLeast(1f)))
            }
            addAll(NavArrowGeometry.arrowBounds(plot, pxPerDp, NavArrowGeometry.Visibility.BOTH))
        }
        val textPaint = paints.simLoopTextPaint
        val pills = SimLoopPill.placeRadarAndSimLoop(
            plot = plot,
            curvePoints = layout.points,
            drawnBounds = layout.occupiedBounds.map { GraphRect(it.left, it.top, it.right, it.bottom) },
            vetoBounds = veto,
            radarWidthPx = radarLabel?.let { SimLoopPill.pillWidthPx(textPaint.measureText(it), pxPerDp) },
            simLoopWidthPx = simLoopLabel?.let { SimLoopPill.pillWidthPx(textPaint.measureText(it), pxPerDp) },
            density = pxPerDp,
        )
        fun draw(placement: SimLoopPill.Placement?, label: String?): RectF? {
            if (placement == null || label == null) return null
            val rect = placement.box
            val pill = RectF(rect.left, rect.top, rect.right, rect.bottom)
            val radius = pill.height() / 2f
            canvas.drawRoundRect(pill, radius, radius, paints.simLoopFillPaint)
            canvas.drawRoundRect(pill, radius, radius, paints.simLoopStrokePaint)
            val baseline = pill.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(label, pill.centerX(), baseline, textPaint)
            return pill
        }
        Log.d(TAG, "GRAPH_PILLS radarOverCurve=${pills.radar?.overCurve} simLoopOverCurve=${pills.simLoop?.overCurve}")
        return draw(pills.radar, radarLabel) to draw(pills.simLoop, simLoopLabel)
    }

    private fun List<PrecipHourData>.toRainHours(): List<RainPeriodSelection.RainHour> = map {
        RainPeriodSelection.RainHour(
            dateTime = it.dateTime,
            precipAmountMm = it.precipAmountMm,
            actualPrecipAmountMm = it.actualPrecipAmountMm,
            label = it.label,
            radar = it.radar,
        )
    }

    // Thin delegates over RainPeriodSelection. They exist so the renderer's own tests keep asserting
    // Android behaviour against the shared implementation; the logic has one home.

    internal fun findVisibleWindowRainPeriods(hours: List<PrecipHourData>): List<RainPeriod> =
        RainPeriodSelection.findVisibleWindowRainPeriods(hours.toRainHours()) { it.precipAmountMm }

    internal fun findVisibleWindowActualRainPeriods(hours: List<PrecipHourData>): List<RainPeriod> =
        RainPeriodSelection.findVisibleWindowRainPeriods(hours.toRainHours()) { it.actualPrecipAmountMm }

    internal fun findFixedWindowRainPeriods(hours: List<PrecipHourData>, windowHours: Int): List<RainPeriod> =
        RainPeriodSelection.findFixedWindowRainPeriods(hours.toRainHours(), windowHours) { it.precipAmountMm }

    internal fun findFixedWindowActualRainPeriods(hours: List<PrecipHourData>, windowHours: Int): List<RainPeriod> =
        RainPeriodSelection.findFixedWindowRainPeriods(hours.toRainHours(), windowHours) { it.actualPrecipAmountMm }

    internal fun dayNightRuns(hours: List<PrecipHourData>): List<DayNightSegment> =
        RainPeriodSelection.dayNightRuns(hours.toRainHours())

    internal fun selectDayNightSegments(hours: List<PrecipHourData>): List<DayNightSegment> =
        RainPeriodSelection.selectDayNightSegments(hours.toRainHours())

    internal fun perHourRainPeriods(
        hours: List<PrecipHourData>,
        hourWidth: Float,
        amountFor: (RainPeriodSelection.RainHour) -> Float?,
    ): List<RainPeriod> =
        RainPeriodSelection.perHourRainPeriods(hours.toRainHours(), hourWidth, amountFor)

    internal fun computeDayNightBoundaryXs(hours: List<PrecipHourData>, hourWidth: Float): List<Float> =
        RainPeriodSelection.computeDayNightBoundaryXs(hours.toRainHours(), hourWidth)

    private fun dpToPx(context: Context, dp: Float): Float =
        PrecipitationGraphStyle.dpToPx(context, dp)
}
