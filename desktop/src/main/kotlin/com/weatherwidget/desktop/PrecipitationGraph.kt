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

private val COLOR_PRECP_CURVE = Color(0xFF5AC8FA)
/** The 15-minute nowcast bars: the header rain %'s blue, opaque enough to read over the fill. */
private val COLOR_NOWCAST_BAND = Color(0xB34FC3F7)
private val COLOR_PRECP_FILL_START = Color(0xFF5AC8FA).copy(alpha = 0.27f)
private val COLOR_PRECP_FILL_END = Color.Transparent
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
    // The radar strip as last drawn (marks, strip band) and the pointer over it, for the hover detail.
    var radarMarks by remember { mutableStateOf<List<com.weatherwidget.shared.graph.RadarTicks.Tick>>(emptyList()) }
    var radarStrip by remember { mutableStateOf(0f..0f) }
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

        // Draw Fill Path
        val fillPath = Path().apply {
            if (coords.isNotEmpty()) {
                addPath(buildCurve(coords))
                lineTo(coords.last().x, graphBottom)
                lineTo(coords.first().x, graphBottom)
                close()
            }
        }
        val fillBrush = Brush.verticalGradient(
            colors = listOf(COLOR_PRECP_FILL_START, COLOR_PRECP_FILL_END),
            startY = graphTop,
            endY = graphBottom
        )
        drawPath(fillPath, brush = fillBrush)

        // The 15-minute nowcast: bars along the plot's bottom, over the fill, under every label
        // (`:shared` NowcastBand, the same geometry as Android's).
        if (nowcastSlots.isNotEmpty() && points.isNotEmpty()) {
            val t0 = points.first().dateTime
            val x0 = xAtTime(t0)
            val hourPx = xAtTime(t0 + 60 * 60 * 1000L) - x0
            val bandMax = graphHeight * com.weatherwidget.shared.nowcast.NowcastBand.BAND_HEIGHT_FRACTION
            for (bar in com.weatherwidget.shared.nowcast.NowcastBand.bars(nowcastSlots, t0, hourPx)) {
                val top = graphBottom - bandMax * bar.heightFraction
                drawRect(
                    color = COLOR_NOWCAST_BAND,
                    topLeft = Offset(x0 + bar.leftX, top),
                    size = androidx.compose.ui.geometry.Size(bar.rightX - bar.leftX, graphBottom - top),
                )
            }
        }

        val markerX = xAtTime(now)

        // Draw Now vertical dashed guide line - EARLY for lowest z-order (shared helper).
        if (now in windowStart..windowEnd) {
            drawNowLine(markerX, graphTop, graphHeight, scale)
        }

        // Draw Curve Line
        val curveStroke = if (totalSpanHours <= 8) 2.dp.toPx() * scale else 3.dp.toPx() * scale
        // Stale hours (forecast fetched >3 h before the hour) draw dimmed, as on the widget.
        val curvePath = buildCurve(coords)
        forEachStaleSpan(
            xs = coords.map { it.x },
            // The rain's own fetch: it may predate the row's (plans/261113-rain-no-hindcast-any-prior.md).
            stale = points.map { com.weatherwidget.shared.graph.StaleForecastSpans.isStale(it.dateTime, it.rainCurrentAt, now) },
        ) { alpha ->
            drawPath(
                path = curvePath,
                color = COLOR_PRECP_CURVE,
                alpha = alpha,
                style = Stroke(width = curveStroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
        }

        // Draw Day/Night boundary dividers at 8AM / 8PM
        val zoneId = ZoneId.systemDefault()
        if (totalSpanHours >= 12) {
            for (i in 1..points.lastIndex) {
                val ldt1 = LocalDateTime.ofInstant(Instant.ofEpochMilli(points[i - 1].dateTime), zoneId)
                val ldt2 = LocalDateTime.ofInstant(Instant.ofEpochMilli(points[i].dateTime), zoneId)
                val isDay1 = ldt1.hour in 8 until 20
                val isDay2 = ldt2.hour in 8 until 20
                if (isDay1 != isDay2) {
                    // Use the same time->x mapping as the curve/labels (xAt) so the divider stays
                    // locked to the curve under drag/zoom instead of drifting (stepWidth was index-only).
                    val boundaryX = xAt(i)
                    drawLine(
                        color = COLOR_DAY_NIGHT_DIVIDER,
                        start = Offset(boundaryX, graphTop),
                        end = Offset(boundaryX, graphBottom),
                        strokeWidth = 1.dp.toPx() * scale,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx() * scale, 3.dp.toPx() * scale))
                    )
                }
            }
        }

        // Value (%) labels (peak / dip / start / end) via the shared ValueLabelEngine — the same
        // engine used by the cloud graph and the Android renderers. Compose draws top-left anchored,
        // so we treat the measured box bottom as the baseline (ascent = -height, descent = 0).
        val labelSignal = probs.map { it.roundToInt().coerceIn(0, 100) }
        val labelStyle = TextStyle(fontSize = (11 * scale).sp, color = Color.White)
        val labelHeight = textMeasurer.measure("0%", labelStyle).size.height.toFloat()
        val placements = ValueLabelEngine.computePlacements(
            labelSignal = labelSignal,
            points = coords.map { ValueLabelEngine.GraphPoint(it.x, it.y) },
            geometry = ValueLabelEngine.Geometry(graphTop, graphBottom, graphHeight, w, h),
            config = ValueLabelEngine.Config.precip(),
            measureText = { textMeasurer.measure(it, labelStyle).size.width.toFloat() },
            textAscent = -labelHeight,
            textDescent = 0f,
            dpToPx = { it.dp.toPx() * scale },
        )
        val drawnLabels = mutableListOf<Rect>()
        for (p in placements) {
            val r = Rect(p.box.left, p.box.top, p.box.right, p.box.bottom)
            drawText(textMeasurer.measure(p.text, labelStyle), topLeft = r.topLeft)
            drawnLabels.add(r)
        }

        // Resolving rain periods & drawing rain amount labels. Both series come from ONE shared call
        // (the same RainPeriodSelection Android uses), because the desktop copy this replaced summed
        // the forecast field for the actual series and had no now-gate — so "Actual: " printed the
        // forecast number, at anchors that could sit entirely in the future. Observed 2026-09-01 on
        // Silurian; see plans/260901-share-rain-period-selection.md.
        val rainHours = buildRainHours(
            points = points,
            // The display source's rain provider, as the daily actual reads it.
            observations = com.weatherwidget.shared.actuals.ObservedPrecip.rowsForActualsOf(
                observations,
                com.weatherwidget.data.model.WeatherSource.fromId(displaySourceId),
            ),
            now = now,
            hourlyActuals = hourlyActuals,
            radarFrames = radarFrames,
        )
        // Radar marks along the bottom edge: one per wet frame at its time, a drop where the
        // 10-min slot is wide enough (shared RadarTicks, as Android).
        val marks = com.weatherwidget.shared.graph.RadarTicks.build(rainHours, xAt, stepWidth, pxPerDp = 1.dp.toPx() * scale)
        drawRadarMarks(marks, graphBottom, 1.dp.toPx() * scale)
        if (marks != radarMarks) radarMarks = marks
        val stripTop = graphBottom - com.weatherwidget.shared.graph.RadarTicks.DROP_HEAVY_DP.dp.toPx() * scale - 6.dp.toPx() * scale
        if (radarStrip.start != stripTop) radarStrip = stripTop..(graphBottom + 4.dp.toPx() * scale)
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
        )

        // "Radar" then "Sim loop" pills in the plot's empty space — same shared rule as Android's bitmap.
        val pxPerDp = 1.dp.toPx() * scale
        val pillStyle = TextStyle(fontSize = (11 * scale).sp, color = Color.White, fontWeight = FontWeight.Bold)
        val pillText = textMeasurer.measure(SIM_LOOP_LABEL, pillStyle)
        val radarText = textMeasurer.measure(RADAR_LABEL, pillStyle)
        val plotRect = GraphRect(0f, graphTop, w, graphBottom)
        // Open-Meteo shown → its own rain map (global); any other source → WeatherNext's rule.
        val simLoopOffered = displaySourceId == com.weatherwidget.data.model.WeatherSource.OPEN_METEO.id ||
            com.weatherwidget.data.remote.weathernext.WeatherNextAvailability.showPill(
                latitude, longitude,
            )
        // Radar is observed and source-independent: offered wherever the popup has a location.
        val radarOffered = latitude != 0.0 || longitude != 0.0
        val pills = SimLoopPill.placeRadarAndSimLoop(
            plot = plotRect,
            curvePoints = coords.map { it.x to it.y },
            drawnBounds = drawnLabels.map { GraphRect(it.left, it.top, it.right, it.bottom) },
            vetoBounds = (if (now in windowStart..windowEnd) nowLineVetoBounds(markerX, graphTop, graphHeight, scale) else emptyList()) +
                navArrowVetoBounds(plotRect, scale),
            radarWidthPx = if (radarOffered) SimLoopPill.pillWidthPx(radarText.size.width.toFloat(), pxPerDp) else null,
            simLoopWidthPx = if (simLoopOffered) SimLoopPill.pillWidthPx(pillText.size.width.toFloat(), pxPerDp) else null,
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

        // Hovering the radar strip: what radar saw in the shower under the pointer, frame by frame
        // (shared RadarRain.detailText; Android shows the same text on a tap).
        val pointer = hoverAt
        if (pointer != null && pointer.y in radarStrip) {
            val under = com.weatherwidget.shared.graph.RadarTicks.at(radarMarks, pointer.x, 4.dp.toPx() * scale).firstOrNull()?.frame
            val shower = under?.let { f ->
                com.weatherwidget.shared.radar.RadarRain.stretches(radarMarks.mapNotNull { it.frame }).firstOrNull { s -> s.any { it.frameTimeMs == f.frameTimeMs } }
            }
            val detail = shower?.let { com.weatherwidget.shared.radar.RadarRain.detailText(it, ZoneId.systemDefault()) }
            if (detail != null) drawRadarDetail(textMeasurer, detail, pointer, radarStrip.start, scale)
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

/** Fills each radar mark: a tick rectangle, or the shared teardrop outline (RadarDrop). */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawRadarMarks(
    marks: List<com.weatherwidget.shared.graph.RadarTicks.Tick>,
    graphBottom: Float,
    pxPerDp: Float,
) {
    for (tick in marks) {
        val height = tick.heightDp * pxPerDp
        if (tick.shape == com.weatherwidget.shared.graph.RadarTicks.Shape.DROP) {
            val width = com.weatherwidget.shared.graph.RadarTicks.dropWidthPx(tick, height)
            val pts = com.weatherwidget.shared.graph.RadarDrop.outline(tick.centerX, graphBottom, width, height)
            val path = Path().apply {
                moveTo(pts.first().first, pts.first().second)
                pts.drop(1).forEach { (x, y) -> lineTo(x, y) }
                close()
            }
            drawPath(path, Color(tick.argb))
        } else {
            drawRect(
                color = Color(tick.argb),
                topLeft = Offset(tick.left, graphBottom - height),
                size = Size((tick.right - tick.left).coerceAtLeast(1f), height),
            )
        }
    }
}

/** The hover detail: a dark box above the strip, kept inside the canvas. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawRadarDetail(
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    text: String,
    pointer: Offset,
    stripTop: Float,
    scale: Float,
) {
    val layout = textMeasurer.measure(text, TextStyle(fontSize = (11 * scale).sp, color = Color(com.weatherwidget.shared.radar.RadarRain.LABEL_ARGB)))
    val pad = 4.dp.toPx() * scale
    val w = layout.size.width + 2 * pad
    val h = layout.size.height + 2 * pad
    val left = (pointer.x - w / 2f).coerceIn(0f, (size.width - w).coerceAtLeast(0f))
    val top = (stripTop - h - 2.dp.toPx() * scale).coerceAtLeast(0f)
    drawRoundRect(Color(0xE6202124), Offset(left, top), Size(w, h), androidx.compose.ui.geometry.CornerRadius(4.dp.toPx() * scale))
    drawText(layout, topLeft = Offset(left + pad, top + pad))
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

