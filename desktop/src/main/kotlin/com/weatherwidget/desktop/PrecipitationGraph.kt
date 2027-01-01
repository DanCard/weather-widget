package com.weatherwidget.desktop

import com.weatherwidget.shared.observations.NwsBlend
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.graph.*
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.roundToInt

/** Rain-period types now live in :shared alongside the selection logic. */
private typealias RainPeriod = RainPeriodSelection.RainPeriod

private val COLOR_PRECP_CURVE_FUTURE = Color(com.weatherwidget.shared.graph.RainIntensityScale.COLOR_FUTURE_CHANCE_CURVE_ARGB)
private val COLOR_PRECP_CURVE_PAST = Color(com.weatherwidget.shared.graph.RainIntensityScale.COLOR_PAST_CHANCE_CURVE_ARGB)
private val COLOR_FUTURE_CHANCE_LABEL = Color(com.weatherwidget.shared.graph.RainIntensityScale.COLOR_FUTURE_CHANCE_LABEL_ARGB)
private val COLOR_PAST_CHANCE_LABEL = Color(com.weatherwidget.shared.graph.RainIntensityScale.COLOR_PAST_CHANCE_LABEL_ARGB)
private val COLOR_FORECAST_BAR_CAP = Color(com.weatherwidget.shared.graph.RainIntensityScale.COLOR_FORECAST_BAR_CAP_ARGB)
private val COLOR_STATION_RAIL = Color(com.weatherwidget.shared.graph.RainIntensityScale.COLOR_STATION_RAIL_ARGB)
private val COLOR_GAUGE_MARKER = Color(com.weatherwidget.shared.graph.RainIntensityScale.COLOR_GAUGE_MARKER_ARGB)
private val COLOR_RAIN_AMOUNT = Color(0xFFFFFFFF)
private val COLOR_ACTUAL_RAIN_AMOUNT = Color(0xFFFF9F0A)
// Kept subtle on desktop (Compose renders crisper than Android, where the same line is barely
// visible); Android uses #66FFFFFF (~0.4 alpha) and is untouched.
private val COLOR_DAY_NIGHT_DIVIDER = Color.White.copy(alpha = 0.2f)




@Composable
fun PrecipitationGraph(
    hourly: List<HourlyForecast>,
    observations: List<ObservationReading> = emptyList(),
    hourlyActuals: List<com.weatherwidget.data.model.HourlyActual> = emptyList(),
    /** Wet radar frames over the site (`ForecastSnapshot.radarFrames`): ticks and the radar label. */
    radarFrames: List<com.weatherwidget.shared.radar.RadarFrameRow> = emptyList(),
    displaySourceId: String = "NWS",
    latitude: Double = 0.0,
    longitude: Double = 0.0,
    modifier: Modifier = Modifier,
    centerOffsetHours: Int = 0,
    zoomFactor: Float = DesktopGraphUtils.DEFAULT_ZOOM_FACTOR,
    scale: Float = 1f,
    onViewModeChange: (ViewMode) -> Unit = {},
    onToggleZoom: (clickedOffset: Int) -> Unit = {},
    onZoomScroll: (deltaZoom: Float, centerOffset: Int) -> Unit = { _, _ -> },
    onPan: (deltaHours: Int) -> Unit = {},
    onOpenSimLoop: () -> Unit = {},
    onOpenRadar: () -> Unit = {},
    /** Open-Meteo's next 2 h at 15 min (`:shared` NowcastDisplay.bandSlots); empty draws no band. */
    nowcastSlots: List<com.weatherwidget.shared.nowcast.NowcastSlot> = emptyList(),
) {
    val textMeasurer = rememberTextMeasurer()
    val setup = rememberHourlyGraphSetup(hourly, centerOffsetHours, zoomFactor) ?: return
    val now = setup.now
    val dragHours = setup.dragHours
    val totalSpanHours = setup.totalSpanHours
    val start = setup.start
    val cutoff = setup.cutoff
    val points = setup.points
    val painters = setup.painters

    val watermarkPainter = painterResource("drawable/ic_weather_rain.xml")
    // Where the canvas drew the "Sim loop" and "Radar" pills (px), so the clickable overlays can sit on them.
    var simLoopPill by remember { mutableStateOf<Rect?>(null) }
    var radarPill by remember { mutableStateOf<Rect?>(null) }
    // The past showers, gauge dots, & future rainfall bars as last drawn, for the 2-line hover detail card.
    var pastShowers by remember { mutableStateOf<List<com.weatherwidget.shared.radar.ObservedRainTimeline.ShowerSpan>>(emptyList()) }
    var pastGaugeMarkers by remember { mutableStateOf<List<com.weatherwidget.shared.radar.ObservedRainTimeline.GaugeMarker>>(emptyList()) }
    var futureRainBars by remember { mutableStateOf(com.weatherwidget.shared.radar.ObservedRainTimeline.FutureBars(emptyList(), emptyList())) }
    var hoverAt by remember { mutableStateOf<Offset?>(null) }

    Box(modifier = modifier) {
        Canvas(
            modifier = Modifier.fillMaxSize().radarHoverInput { hoverAt = it }.hourlyGraphTapInput(
            start = start,
            cutoff = cutoff,
            nowMs = now,
            spanHours = totalSpanHours,
            dragHours = dragHours,
            points = points,
            zoomFactor = zoomFactor,
            scale = scale,
            onViewModeChange = onViewModeChange,
            onToggleZoom = onToggleZoom,
            onZoomScroll = onZoomScroll,
            onPan = onPan,
        )
    ) {
        val windowStart = start
        val windowEnd = cutoff

        // Raw source values, never smoothed (shared PrecipGraphSeries, same as the widget).
        val probs = com.weatherwidget.shared.graph.PrecipGraphSeries.values(points.map { it.precipProbability })
        
        val maxProb = probs.maxOrNull() ?: 0f
        val yScaleMax = (maxProb * 1.15f).coerceAtLeast(10f).coerceAtMost(100f)

        // Plot bounds + x-axis mapping shared with the cloud/temperature graphs.
        val geo = hourlyGraphCanvasGeometry(points, textMeasurer, scale, dragHours.value)
        val w = geo.w
        val h = geo.h
        val graphTop = geo.graphTop
        val graphBottom = geo.graphBottom
        val graphHeight = geo.graphHeight
        val footer = geo.footer
        val xAtTime = geo.xAtTime
        val xAt = geo.xAt
        val stepWidth = w / (points.size - 1).coerceAtLeast(1)
        fun yAt(prob: Float): Float {
            val clamped = prob.coerceIn(0f, 100f)
            return graphBottom - graphHeight * (clamped / yScaleMax)
        }

        val coords = points.mapIndexed { i, _ -> Offset(xAt(i), yAt(probs[i])) }
        val pxPerDp = 1.dp.toPx() * scale
        val zoneId = ZoneId.systemDefault()
        val markerX = xAtTime(now)

        // Draw Now vertical dashed guide line - EARLY for lowest z-order (shared helper).
        if (now in windowStart..windowEnd) {
            drawNowLine(markerX, graphTop, graphHeight, scale)
        }

        // Draw Day/Night boundary dividers at 8AM / 8PM
        if (totalSpanHours >= 12) {
            for (i in 1..points.lastIndex) {
                val ldt1 = LocalDateTime.ofInstant(Instant.ofEpochMilli(points[i - 1].dateTime), zoneId)
                val ldt2 = LocalDateTime.ofInstant(Instant.ofEpochMilli(points[i].dateTime), zoneId)
                val isDay1 = ldt1.hour in 8 until 20
                val isDay2 = ldt2.hour in 8 until 20
                if (isDay1 != isDay2) {
                    val boundaryX = xAt(i)
                    drawLine(
                        color = COLOR_DAY_NIGHT_DIVIDER,
                        start = Offset(boundaryX, graphTop),
                        end = Offset(boundaryX, graphBottom),
                        strokeWidth = pxPerDp,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(2f * pxPerDp, 3f * pxPerDp))
                    )
                }
            }
        }

        // --- Primary Rainfall-First Layers (shared RainIntensityScale + ObservedRainTimeline) ---
        // Cover the full plotted hour axis (points.first()..points.last()+1h) so bars near the
        // left/right hour boundary are never clipped when `now` is mid-hour.
        val timelineStartMs = minOf(windowStart, points.first().dateTime)
        val timelineEndMs = maxOf(windowEnd, points.last().dateTime + 3_600_000L)
        val pastTimeline = com.weatherwidget.shared.radar.ObservedRainTimeline.buildPast(
            radarFrames = radarFrames,
            observations = observations,
            windowStartMs = timelineStartMs,
            windowEndMs = timelineEndMs,
            nowMs = now,
            zone = zoneId,
        )
        val futureBars = com.weatherwidget.shared.radar.ObservedRainTimeline.buildFuture(
            hourly = points,
            nowcastSlots = nowcastSlots,
            nowMs = now,
            windowEndMs = timelineEndMs,
        )
        if (pastTimeline.showers != pastShowers) pastShowers = pastTimeline.showers
        if (pastTimeline.gaugeMarkers != pastGaugeMarkers) pastGaugeMarkers = pastTimeline.gaugeMarkers
        if (futureBars != futureRainBars) futureRainBars = futureBars

        // 1. Future hourly forecast rainfall bars & 15-min Nowcast bars on the perceptual intensity axis.
        drawRainfallBars(futureBars.forecastBars, xAtTime, graphBottom, graphHeight, pxPerDp, drawTopCap = true)
        drawRainfallBars(futureBars.nowcastBars, xAtTime, graphBottom, graphHeight, pxPerDp, drawTopCap = false)

        // 2. Past radar intensity bars (+ station/Tomorrow.io gap-fills), orange station ground-truth rail, and gauge ticks.
        drawRainfallBars(pastTimeline.bars, xAtTime, graphBottom, graphHeight, pxPerDp, drawTopCap = false)
        drawStationRailsAndGauges(pastTimeline, xAtTime, graphBottom, pxPerDp)

        // 3. Deprioritized rain-chance (%) curve: faint ghost in past (< NOW), quiet muted curve in future (>= NOW).
        val pastStroke = RainIntensityScale.PAST_CHANCE_STROKE_DP * pxPerDp
        val futureStroke = RainIntensityScale.FUTURE_CHANCE_STROKE_DP * pxPerDp
        val curvePath = buildCurve(coords)
        val splitX = if (now in windowStart..windowEnd) markerX else if (now > windowEnd) w else 0f
        if (splitX > 0f) {
            drawContext.canvas.save()
            drawContext.canvas.clipRect(0f, 0f, splitX, h)
            drawPath(
                path = curvePath,
                color = COLOR_PRECP_CURVE_PAST,
                style = Stroke(width = pastStroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
            drawContext.canvas.restore()
        }
        if (splitX < w) {
            drawContext.canvas.save()
            drawContext.canvas.clipRect(splitX, 0f, w, h)
            forEachStaleSpan(
                xs = coords.map { it.x },
                stale = points.map { com.weatherwidget.shared.graph.StaleForecastSpans.isStale(it.dateTime, it.rainCurrentAt, now) },
            ) { alpha ->
                drawPath(
                    path = curvePath,
                    color = COLOR_PRECP_CURVE_FUTURE,
                    alpha = alpha,
                    style = Stroke(width = futureStroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
            drawContext.canvas.restore()
        }

        // Past + future rain-chance (%) labels (dimmer in past, clearer in future; shared ValueLabelEngine).
        val labelSignal = probs.map { it.roundToInt().coerceIn(0, 100) }
        val futureLabelStyle = TextStyle(fontSize = (9.5f * scale).sp, color = COLOR_FUTURE_CHANCE_LABEL)
        val pastLabelStyle = TextStyle(fontSize = (9.5f * scale).sp, color = COLOR_PAST_CHANCE_LABEL)
        val labelHeight = textMeasurer.measure("0%", futureLabelStyle).size.height.toFloat()
        val firstFutureIndex = points.indexOfFirst { it.dateTime >= now }
        val placements = ValueLabelEngine.computePrecipPlacements(
            labelSignal = labelSignal,
            points = coords.map { ValueLabelEngine.GraphPoint(it.x, it.y) },
            firstFutureIndex = firstFutureIndex,
            geometry = ValueLabelEngine.Geometry(graphTop, graphBottom, graphHeight, w, h),
            config = ValueLabelEngine.Config.precip(),
            measureText = { textMeasurer.measure(it, futureLabelStyle).size.width.toFloat() },
            textAscent = -labelHeight,
            textDescent = 0f,
            dpToPx = { it.dp.toPx() * scale },
        )
        val drawnLabels = mutableListOf<Rect>()
        for (p in placements) {
            val r = Rect(p.box.left, p.box.top, p.box.right, p.box.bottom)
            val style = if (points[p.index].dateTime >= now) futureLabelStyle else pastLabelStyle
            drawText(textMeasurer.measure(p.text, style), topLeft = r.topLeft)
            drawnLabels.add(r)
        }

        // Resolving rain periods & drawing window totals (Pred / Act).
        val rainHours = buildRainHours(
            points = points,
            observations = com.weatherwidget.shared.actuals.ObservedPrecip.rowsForActualsOf(
                observations,
                com.weatherwidget.data.model.WeatherSource.fromId(displaySourceId),
            ),
            now = now,
            hourlyActuals = hourlyActuals,
            radarFrames = radarFrames,
        )
        val selectedRain = RainPeriodSelection.selectPeriods(
            hours = rainHours,
            mode = RainPeriodSelection.Mode.DAY_NIGHT,
            hourWidth = stepWidth,
        )
        // One block per day/night window: "8a–8p" over Pred and Act, radar last (shared
        // RainWindowLabels, as Android; plans/261129-rain-graph-grouped-window-labels.md).
        val rainCurvePoints = coords.map { it.x to it.y }
        fun runStyle(run: com.weatherwidget.shared.graph.RainWindowLabels.Run) = TextStyle(
            fontSize = (10 * scale * run.scale).sp,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
            color = when (run.role) {
                com.weatherwidget.shared.graph.RainWindowLabels.Role.HEADING -> Color.White.copy(alpha = 0.6f)
                com.weatherwidget.shared.graph.RainWindowLabels.Role.PRED -> COLOR_RAIN_AMOUNT
                com.weatherwidget.shared.graph.RainWindowLabels.Role.ACT -> COLOR_ACTUAL_RAIN_AMOUNT
                com.weatherwidget.shared.graph.RainWindowLabels.Role.RADAR -> Color(com.weatherwidget.shared.radar.RadarRain.LABEL_ARGB)
            },
        )
        val windowMeasure = object : com.weatherwidget.shared.graph.RainWindowLabels.Measure {
            private fun style(s: Float) = TextStyle(fontSize = (10 * scale * s).sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
            override fun width(text: String, scale: Float) = textMeasurer.measure(text, style(scale)).size.width.toFloat()
            override fun ascent(scale: Float) = textMeasurer.measure("Ag", style(scale)).firstBaseline
            override fun descent(scale: Float) = textMeasurer.measure("Ag", style(scale)).let { it.size.height - it.firstBaseline }
        }
        val windowBlocks = com.weatherwidget.shared.graph.RainWindowLabels.place(
            blocks = com.weatherwidget.shared.graph.RainWindowLabels.blocks(
                rainHours,
                selectedRain,
                headingStyle = com.weatherwidget.shared.graph.RainWindowLabels.headingStyleAt(now),
            ),
            measure = windowMeasure,
            widthPx = w,
            graphTop = graphTop,
            graphBottom = graphBottom,
            graphHeight = graphHeight,
            initialCollisions = drawnLabels.map { com.weatherwidget.shared.graph.GraphRect(it.left, it.top, it.right, it.bottom) },
            curvePoints = rainCurvePoints,
            paddingPx = com.weatherwidget.shared.graph.RainAmountLabelPlacer.PADDING_DP * 1.dp.toPx() * scale,
        )
        for (block in windowBlocks) {
            for (placed in block.runs) {
                val layout = textMeasurer.measure(placed.run.text, runStyle(placed.run))
                drawText(layout, topLeft = Offset(placed.x, placed.baseline - layout.firstBaseline))
            }
            drawnLabels.add(Rect(block.bounds.left, block.bounds.top, block.bounds.right, block.bounds.bottom))
            com.weatherwidget.shared.util.Log.v("PrecipitationGraph", "rainWindowBlock: \"${block.text}\" at ${block.bounds}")
        }

        // Inline 2-line past shower callouts (span + peak intensity / gauge amount) above each shower.
        val showerMeasure = object : RainShowerLabels.Measure {
            private fun style(s: Float) = TextStyle(fontSize = (9.5f * scale * s).sp, fontWeight = FontWeight.Bold)
            override fun width(text: String, scale: Float) = textMeasurer.measure(text, style(scale)).size.width.toFloat()
            override fun ascent(scale: Float) = textMeasurer.measure("Ag", style(scale)).firstBaseline
            override fun descent(scale: Float) = textMeasurer.measure("Ag", style(scale)).let { it.size.height - it.firstBaseline }
        }
        val showerCallouts = RainShowerLabels.place(
            showers = pastTimeline.showers,
            xAtTime = xAtTime,
            widthPx = w,
            graphTop = graphTop,
            graphBottom = graphBottom,
            graphHeight = graphHeight,
            pxPerDp = pxPerDp,
            measure = showerMeasure,
            initialCollisions = drawnLabels.map { GraphRect(it.left, it.top, it.right, it.bottom) } +
                (if (now in windowStart..windowEnd) nowLineVetoBounds(markerX, graphTop, graphHeight, scale) else emptyList()),
            zone = zoneId,
            bars = pastTimeline.bars + futureBars.nowcastBars + futureBars.forecastBars,
        )
        for (callout in showerCallouts) {
            for (placed in callout.runs) {
                val style = TextStyle(
                    fontSize = (9.5f * scale * placed.run.scale).sp,
                    fontWeight = if (placed.run.role == RainShowerLabels.Role.TIME) FontWeight.Medium else FontWeight.Bold,
                    color = Color(placed.run.argb),
                )
                val layout = textMeasurer.measure(placed.run.text, style)
                drawText(layout, topLeft = Offset(placed.x, placed.baseline - layout.firstBaseline))
            }
            drawnLabels.add(Rect(callout.bounds.left, callout.bounds.top, callout.bounds.right, callout.bounds.bottom))
        }

        // Draw Watermark Rain Icon (centered)
        var watermarkPlaced = false
        val watermarkIconSize = 44.dp.toPx() * scale
        val candidateCenters = listOf(coords.size / 2, coords.size / 3, 2 * coords.size / 3)
        for (center in candidateCenters) {
            val curveX = coords[center].x
            val curveY = coords[center].y
            for (fraction in listOf(0.5f, 0.65f, 0.35f)) {
                val centerY = graphTop + (curveY - graphTop) * fraction
                val bounds = Rect(
                    offset = Offset(curveX - watermarkIconSize / 2f, centerY - watermarkIconSize / 2f),
                    size = Size(watermarkIconSize, watermarkIconSize)
                )
                val fitsAboveCurve = bounds.top >= 0f && bounds.bottom < curveY - 2.dp.toPx() * scale
                val overlapsLabels = drawnLabels.any { it.overlaps(bounds) }
                if (fitsAboveCurve && !overlapsLabels) {
                    translate(bounds.left, bounds.top) {
                        with(watermarkPainter) {
                            draw(
                                size = Size(watermarkIconSize, watermarkIconSize),
                                alpha = 0.08f
                            )
                        }
                    }
                    watermarkPlaced = true
                    drawnLabels.add(bounds)
                    break
                }
            }
            if (watermarkPlaced) break
        }

        // Shared tail: edge day labels (suppressed in date mode) + footer strip + NOW label on top.
        drawDayLabelsFooterAndNow(
            points = points,
            painters = painters,
            totalSpanHours = totalSpanHours,
            latitude = latitude,
            longitude = longitude,
            footer = footer,
            widthPx = w,
            heightPx = h,
            textMeasurer = textMeasurer,
            scale = scale,
            now = now,
            markerX = markerX,
            graphTop = graphTop,
            graphHeight = graphHeight,
            windowStart = windowStart,
            windowEnd = windowEnd,
            drawnLabels = drawnLabels,
            xAt = xAt,
            curveSeries = listOf(coords.map { it.x to it.y }),
        )

        // "Radar" then "Sim loop" pills in the plot's empty space — same shared rule as Android's bitmap.
        val pillStyle = TextStyle(fontSize = (11 * scale).sp, color = Color.White, fontWeight = FontWeight.Bold)
        val pillText = textMeasurer.measure(SIM_LOOP_LABEL, pillStyle)
        val radarText = textMeasurer.measure(RADAR_LABEL, pillStyle)
        val plotRect = GraphRect(0f, graphTop, w, graphBottom)
        val pillsAvailability = SimLoopPill.availability(hasLocation = latitude != 0.0 || longitude != 0.0)
        val pills = SimLoopPill.placeRadarAndSimLoop(
            plot = plotRect,
            curvePoints = coords.map { it.x to it.y },
            drawnBounds = drawnLabels.map { GraphRect(it.left, it.top, it.right, it.bottom) },
            vetoBounds = (if (now in windowStart..windowEnd) nowLineVetoBounds(markerX, graphTop, graphHeight, scale) else emptyList()) +
                navArrowVetoBounds(plotRect, scale),
            radarWidthPx = if (pillsAvailability.offerRadar) SimLoopPill.pillWidthPx(radarText.size.width.toFloat(), pxPerDp) else null,
            simLoopWidthPx = if (pillsAvailability.offerSimLoop) SimLoopPill.pillWidthPx(pillText.size.width.toFloat(), pxPerDp) else null,
            density = pxPerDp,
        )
        fun drawPill(placement: SimLoopPill.Placement?, text: androidx.compose.ui.text.TextLayoutResult): Rect? {
            val pillRect = placement?.box?.let { Rect(it.left, it.top, it.right, it.bottom) } ?: return null
            val radius = CornerRadius(pillRect.height / 2f)
            drawRoundRect(SIM_LOOP_FILL, pillRect.topLeft, pillRect.size, radius)
            drawRoundRect(SIM_LOOP_STROKE, pillRect.topLeft, pillRect.size, radius, style = Stroke(width = pxPerDp))
            drawText(
                text,
                topLeft = Offset(pillRect.center.x - text.size.width / 2f, pillRect.center.y - text.size.height / 2f),
            )
            return pillRect
        }
        val radarRect = drawPill(pills.radar, radarText)
        val pillRect = drawPill(pills.simLoop, pillText)
        if (pillRect != simLoopPill) simLoopPill = pillRect
        if (radarRect != radarPill) radarPill = radarRect

        // Two-zone hover:
        //  - Lower ~28% zone over any past shower, gauge dot, or future rainfall bar: 2-line detail card.
        //  - Upper ~72% zone (and dry gaps in the lower zone): compact rain-probability curve scrub pill.
        val pointer = hoverAt
        if (pointer != null) {
            val pillPadPx = (SimLoopPill.CLEARANCE_DP / 2f) * pxPerDp
            val excludedPills = listOfNotNull(radarRect, pillRect).map { r ->
                GraphRect(r.left - pillPadPx, r.top - pillPadPx, r.right + pillPadPx, r.bottom + pillPadPx)
            }
            val overControlPill = excludedPills.any {
                pointer.x in it.left..it.right && pointer.y in it.top..it.bottom
            }
            if (!overControlPill) {
                val detailTop = com.weatherwidget.shared.graph.RadarStripHitTest.detailZoneTop(
                    graphTop = graphTop,
                    graphBottom = graphBottom,
                    graphHeight = graphHeight,
                    pxPerDp = pxPerDp,
                )
                val detail = com.weatherwidget.shared.graph.RadarStripHitTest.detailAtRain(
                    showers = pastShowers,
                    future = futureRainBars,
                    xAtTime = xAtTime,
                    xPx = pointer.x,
                    yPx = pointer.y,
                    hitTop = detailTop,
                    graphBottom = graphBottom,
                    graphHeight = graphHeight,
                    slopPx = 6f * pxPerDp,
                    zone = zoneId,
                    gaugeMarkers = pastGaugeMarkers,
                )
                if (detail != null) {
                    drawShowerDetailCard(textMeasurer, detail, pointer, graphTop, graphBottom, scale)
                } else {
                    val scrubPoints = points.mapIndexed { i, pt ->
                        PrecipScrubLogic.Point(
                            x = coords[i].x,
                            y = coords[i].y,
                            timestampMs = pt.dateTime,
                            precipProbability = labelSignal[i],
                            precipAmountMm = pt.precipAmountMm,
                        )
                    }
                    val readout = PrecipScrubLogic.resolve(
                        points = scrubPoints,
                        pointerX = pointer.x,
                        pointerY = pointer.y,
                        graphTop = graphTop,
                        graphBottom = graphBottom,
                        nowMs = now,
                        excludedRects = excludedPills,
                        zone = zoneId,
                    )
                    if (readout != null) {
                        drawPrecipScrubPill(textMeasurer, readout, w, graphTop, graphBottom, scale)
                    }
                }
            }
        }
    }

    for ((pill, onOpen) in listOf(simLoopPill to onOpenSimLoop, radarPill to onOpenRadar)) {
        if (pill == null) continue
        // Clickable area a few dp past the drawn pill; the canvas below keeps its own tap handling.
        // The shared placement keeps the pills ≥ CLEARANCE_DP (6 dp) apart, so 3 dp margins never overlap.
        val density = LocalDensity.current
        val padPx = with(density) { (SimLoopPill.CLEARANCE_DP / 2f).dp.toPx() } * scale
        val hit = pill.inflate(padPx)
        with(density) {
            Box(
                Modifier
                    .offset { IntOffset(hit.left.roundToInt(), hit.top.roundToInt()) }
                    .size(hit.width.toDp(), hit.height.toDp())
                    .clickable { onOpen() },
            )
        }
    }
    }
}

/** Draws perceptual rainfall intensity bars (radar, gap-fills, nowcast, or hourly forecast). */
private fun DrawScope.drawRainfallBars(
    bars: List<com.weatherwidget.shared.radar.ObservedRainTimeline.IntensityBar>,
    xAtTime: (Long) -> Float,
    graphBottom: Float,
    graphHeight: Float,
    pxPerDp: Float,
    drawTopCap: Boolean,
) {
    val radius = CornerRadius(1.5f * pxPerDp)
    for (bar in bars) {
        val left = xAtTime(bar.startMs)
        val right = xAtTime(bar.endMs)
        if (right < 0f || left > size.width) continue
        val clampedLeft = left.coerceAtLeast(0f)
        val clampedRight = right.coerceAtMost(size.width)
        val width = (clampedRight - clampedLeft).coerceAtLeast(1.5f * pxPerDp)
        val height = RainIntensityScale.barHeightPx(bar.heightFraction, graphHeight).coerceAtLeast(2f * pxPerDp)
        val top = graphBottom - height
        drawRoundRect(
            color = Color(bar.argb),
            topLeft = Offset(clampedLeft, top),
            size = Size(width, height),
            cornerRadius = radius,
        )
        if (drawTopCap) {
            drawLine(
                color = COLOR_FORECAST_BAR_CAP,
                start = Offset(clampedLeft, top),
                end = Offset(clampedLeft + width, top),
                strokeWidth = 1.5f * pxPerDp,
            )
        }
    }
}

/** Draws the orange station ground-truth rain rail and hourly gauge-tip markers along `graphBottom`. */
private fun DrawScope.drawStationRailsAndGauges(
    timeline: com.weatherwidget.shared.radar.ObservedRainTimeline.PastTimeline,
    xAtTime: (Long) -> Float,
    graphBottom: Float,
    pxPerDp: Float,
) {
    for (rail in timeline.stationRails) {
        val left = xAtTime(rail.startMs).coerceIn(0f, size.width)
        val right = xAtTime(rail.endMs).coerceIn(0f, size.width)
        if (right <= left) continue
        val h = (if (rail.isHeavyOrModerate) RainIntensityScale.STATION_RAIL_HEAVY_DP else RainIntensityScale.STATION_RAIL_LIGHT_DP) * pxPerDp
        drawRect(
            color = COLOR_STATION_RAIL,
            topLeft = Offset(left, graphBottom - h),
            size = Size((right - left).coerceAtLeast(2f * pxPerDp), h),
        )
    }
    val dotR = 2.5f * pxPerDp
    for (marker in timeline.gaugeMarkers) {
        val cx = xAtTime(marker.timestampMs)
        if (cx < 0f || cx > size.width) continue
        drawCircle(
            color = COLOR_GAUGE_MARKER,
            radius = dotR,
            center = Offset(cx, graphBottom - dotR),
        )
    }
}

/** Wrapped multi-line hover card: Line(s) 1 = Radar/Forecast detail, Line(s) 2 = station/chance detail. */
private fun DrawScope.drawShowerDetailCard(
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    detail: com.weatherwidget.shared.radar.ObservedRainTimeline.ShowerDetail,
    pointer: Offset,
    graphTop: Float,
    graphBottom: Float,
    scale: Float,
) {
    val radarStyle = TextStyle(fontSize = (10.5f * scale).sp, color = Color(com.weatherwidget.shared.radar.RadarRain.LABEL_ARGB), fontWeight = FontWeight.Medium)
    val line2Color = if (detail.isForecast) COLOR_FUTURE_CHANCE_LABEL else COLOR_STATION_RAIL
    val stationStyle = TextStyle(fontSize = (10.5f * scale).sp, color = line2Color, fontWeight = FontWeight.Bold)
    val edgeMargin = com.weatherwidget.shared.graph.RadarStripHitTest.DETAIL_EDGE_MARGIN_DP.dp.toPx() * scale
    val pad = 6.dp.toPx() * scale
    val lineGap = 2.dp.toPx() * scale
    val sectionGap = 3.dp.toPx() * scale
    val maxTextW = (size.width - 2f * edgeMargin - 2f * pad).coerceAtLeast(40.dp.toPx() * scale)

    val radarLayouts = com.weatherwidget.shared.graph.RadarStripHitTest.wrapText(detail.radarLine, maxTextW) {
        textMeasurer.measure(it, radarStyle).size.width.toFloat()
    }.map { textMeasurer.measure(it, radarStyle) }
    val stationLayouts = detail.stationLine?.let { st ->
        com.weatherwidget.shared.graph.RadarStripHitTest.wrapText(st, maxTextW) {
            textMeasurer.measure(it, stationStyle).size.width.toFloat()
        }.map { textMeasurer.measure(it, stationStyle) }
    }.orEmpty()

    val maxLineW = maxOf(
        radarLayouts.maxOfOrNull { it.size.width } ?: 0,
        stationLayouts.maxOfOrNull { it.size.width } ?: 0,
    )
    val radarH = radarLayouts.sumOf { it.size.height } + (radarLayouts.size - 1).coerceAtLeast(0) * lineGap
    val stationH = if (stationLayouts.isNotEmpty()) {
        sectionGap + stationLayouts.sumOf { it.size.height } + (stationLayouts.size - 1).coerceAtLeast(0) * lineGap
    } else {
        0f
    }
    val w = (maxLineW + 2 * pad).coerceAtMost((size.width - 2f * edgeMargin).coerceAtLeast(2 * pad))
    val h = radarH + stationH + 2 * pad
    val minAnchorY = (graphTop + h + 4.dp.toPx() * scale).coerceAtMost(graphBottom)
    val anchorY = (pointer.y - 10.dp.toPx() * scale).coerceIn(minAnchorY, graphBottom)
    val (left, top) = com.weatherwidget.shared.graph.RadarStripHitTest.placeDetailBox(
        pointerX = pointer.x,
        boxWidth = w,
        boxHeight = h,
        containerWidth = size.width,
        stripTop = anchorY,
        gapAboveStripPx = 4.dp.toPx() * scale,
        edgeMarginPx = edgeMargin,
    )
    drawRoundRect(Color(0xEE1A1C1F), Offset(left, top), Size(w, h), CornerRadius(5.dp.toPx() * scale))
    drawRoundRect(Color(0x55FFFFFF), Offset(left, top), Size(w, h), CornerRadius(5.dp.toPx() * scale), style = Stroke(width = 0.8.dp.toPx() * scale))
    var y = top + pad
    for ((idx, layout) in radarLayouts.withIndex()) {
        if (idx > 0) y += lineGap
        drawText(layout, topLeft = Offset(left + pad, y))
        y += layout.size.height
    }
    if (stationLayouts.isNotEmpty()) {
        y += sectionGap
        for ((idx, layout) in stationLayouts.withIndex()) {
            if (idx > 0) y += lineGap
            drawText(layout, topLeft = Offset(left + pad, y))
            y += layout.size.height
        }
    }
}

/** Compact single-line rain-probability scrub readout anchored near the curve dot. */
private fun DrawScope.drawPrecipScrubPill(
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    readout: PrecipScrubLogic.Readout,
    containerWidth: Float,
    graphTop: Float,
    graphBottom: Float,
    scale: Float,
) {
    val ptX = readout.point.x
    val ptY = readout.point.y
    drawLine(
        color = COLOR_PRECP_CURVE_FUTURE.copy(alpha = 0.35f),
        start = Offset(ptX, graphTop),
        end = Offset(ptX, graphBottom),
        strokeWidth = 1.dp.toPx(),
    )
    drawCircle(
        color = COLOR_FUTURE_CHANCE_LABEL,
        radius = 4.dp.toPx() * scale,
        center = Offset(ptX, ptY),
    )
    val style = TextStyle(fontSize = (11 * scale).sp, color = Color.White)
    val measured = textMeasurer.measure(readout.label, style)
    val padX = 6.dp.toPx() * scale
    val padY = 3.dp.toPx() * scale
    val boxW = measured.size.width + padX * 2f
    val boxH = measured.size.height + padY * 2f
    val pillPos = PrecipScrubLogic.placePill(
        pointX = ptX,
        pointY = ptY,
        pillWidth = boxW,
        pillHeight = boxH,
        containerWidth = containerWidth,
        graphTop = graphTop,
        graphBottom = graphBottom,
        verticalGapPx = 8.dp.toPx() * scale,
        edgeMarginPx = 2.dp.toPx(),
    )
    drawRoundRect(
        color = Color(0xCC0F172A),
        topLeft = Offset(pillPos.left, pillPos.top),
        size = Size(boxW, boxH),
        cornerRadius = CornerRadius(4.dp.toPx() * scale, 4.dp.toPx() * scale),
    )
    drawText(measured, topLeft = Offset(pillPos.left + padX, pillPos.top + padY))
}

/** Reports the pointer's position over the graph (null when it leaves), for the radar hover detail. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
private fun Modifier.radarHoverInput(onHover: (Offset?) -> Unit): Modifier = this
    .onPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Enter) { onHover(it.changes.first().position) }
    .onPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Move) { onHover(it.changes.first().position) }
    .onPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Exit) { onHover(null) }

private const val SIM_LOOP_LABEL = "🌧 Sim loop"
private const val RADAR_LABEL = "📡 Radar"
private val SIM_LOOP_FILL = Color(0x465AC8FA)
private val SIM_LOOP_STROKE = Color(0x965AC8FA)

private fun buildCurve(coords: List<Offset>): Path = DesktopGraphUtils.buildCurve(coords)

private fun computeTangents(coords: List<Offset>): List<Offset> = DesktopGraphUtils.computeTangents(coords)

/**
 * Maps the forecast curve plus this source's observation rows onto the shared row type.
 *
 * The now-gate lives here, and it is the whole point: an hour at or after [now] has not happened, so
 * its actual amount is null no matter what the observation list holds. Without it the "Actual: "
 * label anchors on a future day/night run. Android applies the same gate in `PrecipViewHandler`.
 */
internal fun buildRainHours(
    points: List<HourlyForecast>,
    observations: List<ObservationReading>,
    /** Epoch millis; matches `HourlyGraphSetup.now`. */
    now: Long,
    hourlyActuals: List<com.weatherwidget.data.model.HourlyActual> = emptyList(),
    radarFrames: List<com.weatherwidget.shared.radar.RadarFrameRow> = emptyList(),
): List<RainPeriodSelection.RainHour> {
    val zoneId = ZoneId.systemDefault()
    val radarByHour = com.weatherwidget.shared.radar.RadarRain.hourly(radarFrames, zoneId)
    val nowLdt = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zoneId)
    // One amount per hour for the site: stations are combined, not added (ObservedPrecip).
    val actualByHour = com.weatherwidget.data.model.HourlyActualsHistory.merge(
        com.weatherwidget.shared.actuals.ObservedPrecip.byHour(observations, zoneId),
        com.weatherwidget.data.model.HourlyActualsHistory.rainByHour(hourlyActuals, zoneId),
    )
    return points.map { forecast ->
        val hour = LocalDateTime.ofInstant(Instant.ofEpochMilli(forecast.dateTime), zoneId)
        RainPeriodSelection.RainHour(
            dateTime = hour,
            precipAmountMm = forecast.precipAmountMm,
            actualPrecipAmountMm = com.weatherwidget.shared.actuals.ObservedPrecip.elapsedHourAmount(hour, nowLdt, actualByHour),
            radar = radarByHour[hour],
        )
    }
}

