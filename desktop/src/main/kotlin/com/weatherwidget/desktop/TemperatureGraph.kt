package com.weatherwidget.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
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
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.pointer.pointerInput
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.actuals.ActualTemperatureSeriesBuilder
import com.weatherwidget.shared.graph.DominantStationLabel
import com.weatherwidget.shared.graph.GraphEmptySpaceFinder
import com.weatherwidget.shared.graph.HourDataAssembler
import com.weatherwidget.shared.graph.TemperatureLabelColors
import com.weatherwidget.shared.graph.*
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.util.Log
import com.weatherwidget.util.StationHistoryUrl
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Smooth hourly temperature curve for the desktop popup.
 *
 * Faithfully reuses the Android widget's temperature→color model and gradient logic from
 * `TemperatureGraphStyle` (cold #5AC8FA ≤50°F, mild #E8A24E @70°F, hot #FF6B35 ≥90°F, blended in
 * between), but draws through Compose's Skia-backed DrawScope rather than android.graphics. The
 * curve smoothing is the same Catmull-Rom approach used by the widget's AndroidCurvePathBuilder.
 *
 * When [observations] are provided, past hours show a solid pink actual line (matching Android's
 * OBSERVED color) and future hours show a dashed forecast line. Without observations the full curve
 * is drawn solid.
 */
private val COLOR_ACTUAL = Color(com.weatherwidget.shared.util.WeatherColors.OBSERVED)

// Floors for the actual-line blend context window. The effective window scales with the visible
// back/forward span (see the build() call) so the pink actual line reaches the left edge at any
// zoom — these are just the minimums that preserved the pre-30-day-zoom behavior at near zoom.
private const val ACTUALS_CONTEXT_LOOKBACK_HOURS = 144L
private const val ACTUALS_CONTEXT_LOOKAHEAD_HOURS = 60L
// Small margin past the visible edges so the actual line interpolates cleanly to the corners.
private const val ACTUALS_CONTEXT_EDGE_PAD_HOURS = 12L
// Temperature value labels (on-curve highs/lows + now/current temp) are 10% larger than the 14sp
// time/axis labels for readability. Hour-of-day and day labels keep 14sp.
private const val TEMP_VALUE_LABEL_SP = 15f
// Dominant-station label mixed sizes, decoupled from the shared temp-label size: the temperature
// is largest (20% below TEMP_VALUE_LABEL_SP), the clock digits mid-size, and the station id plus
// the `@`/am-pm punctuation smallest (7sp, also the base dominantStyle).
private const val DOMINANT_TEMP_LABEL_SP = 13f // 14f (TEMP_VALUE_LABEL_SP) − 20%
private const val DOMINANT_STATION_LABEL_SP = 7f
// Actuals source prefix ("Actual temperature data from") reduced by 20% from provider name (7sp).
private const val ACTUALS_SOURCE_PREFIX_LABEL_SP = 5.6f
private const val DOMINANT_TIME_LABEL_SP = 11f
// Forecast-delta label: the numeric value keeps the staleness/age size; the "from forecast"
// caption runs at ForecastDeltaLabel.SUFFIX_FONT_SCALE of it (30% smaller), matching Android.
private const val DELTA_LABEL_SP = 11.25f
private const val DELTA_CAPTION_SP = DELTA_LABEL_SP * ForecastDeltaLabel.SUFFIX_FONT_SCALE
// Ghost-line label: wispier than the forecast/actual temp labels — fainter and 30% smaller.
private const val GHOST_LINE_LABEL_ALPHA = 0.43f
private const val GHOST_LINE_LABEL_SIZE_SCALE = 0.7f

/**
 * Builds the two-run forecast-delta label: the value at [DELTA_LABEL_SP] * [scale], the caption at
 * [DELTA_CAPTION_SP] * [scale], laid on one shared baseline. Extracted from the draw block so a unit
 * test can assert the split (and its 20% ratio) without a Compose render.
 */
internal fun buildDeltaLabelAnnotatedString(
    value: String,
    suffix: String,
    scale: Float,
    fontScale: Float = 1f,
): AnnotatedString =
    buildAnnotatedString {
        withStyle(SpanStyle(fontSize = (DELTA_LABEL_SP * scale * fontScale).sp)) { append(value) }
        withStyle(SpanStyle(fontSize = (DELTA_CAPTION_SP * scale * fontScale).sp)) { append(suffix) }
    }

/**
 * Fetch-dot staleness age, mirroring Android's `TemperatureGraphStyle.formatAgeLabel`: show the age
 * for any non-negative value, but only when the visible window is narrow enough (≤12h span) that
 * freshness is meaningful — so it appears in the zoomed-in view and hides in the wide 24h view.
 * Returns null when it should not be drawn. Format matches Android: "17m", "1h 5m".
 */
private fun formatAgeLabel(ageMinutes: Long, spanHours: Long): String? =
    FetchDotLabel.formatAgeLabel(ageMinutes, spanHours)

internal data class HourWindow(val startMs: Long, val endMs: Long)

internal fun temperatureGraphHourWindow(
    centerMs: Long,
    backHours: Int,
    forwardHours: Int,
    zoneId: ZoneId = ZoneId.systemDefault()
): HourWindow {
    val center = LocalDateTime.ofInstant(Instant.ofEpochMilli(centerMs), zoneId)
    val span = com.weatherwidget.shared.util.WeatherTimeUtils.hourWindow(center, backHours.toLong(), forwardHours.toLong())
    return HourWindow(span.start.atZone(zoneId).toInstant().toEpochMilli(), span.end.atZone(zoneId).toInstant().toEpochMilli())
}

/**
 * The hourly points the temperature graph draws for a window, sorted. An empty window stays empty
 * (nothing is drawn): the fallback it once had drew the earliest stored hours under this window's
 * axis — another day's curve labelled as a tapped day with no hourly yet.
 *
 * The end is **inclusive**. [temperatureGraphHourWindow] builds `endMs` as
 * `alignedCenter.plusHours(forwardHours)` — an hour mark that is part of the view, not one past it —
 * and hourly data lands exactly on those marks. Excluding it dropped the last point, and because
 * `xAtTime` maps first-point→last-point across the full width (deliberately, so the curve reaches
 * both edges), the *drawn* axis came out one hour narrower than the window: Settings → "Hourly Zoom"
 * set to 6h rendered a 5h graph. The start was already inclusive, so this also makes the two ends
 * symmetric.
 *
 * Extracted from the composable purely so the drawn span is unit-testable
 * (see NarrowZoomSpanDisplayedHoursTest).
 */
internal fun hourlyPointsInWindow(
    hourly: List<HourlyForecast>,
    startMs: Long,
    endMs: Long,
): List<HourlyForecast> =
    hourly.filter { it.dateTime in startMs..endMs }
        .sortedBy { it.dateTime }

/** The station the dominant-station label names. The label is Canvas text, which tests cannot read. */
internal val HourlyDominantStationId = SemanticsPropertyKey<String?>("HourlyDominantStationId")

@Composable
fun TemperatureGraph(
    hourly: List<HourlyForecast>,
    currentTemp: Float? = null,
    currentObservedAt: Long? = null,
    // The resolver's delta, the one the daily view shows. No default: every caller must supply it.
    appliedDelta: Float?,
    currentObservedTemp: Float? = null,
    forecastTempAtObservation: Float? = null,
    forecastAnchorTimeMs: Long? = null,
    observations: List<ObservationReading> = emptyList(),
    hourlyActuals: List<com.weatherwidget.data.model.HourlyActual> = emptyList(),
    displaySourceId: String = "NWS",
    latitude: Double = 0.0,
    longitude: Double = 0.0,
    modifier: Modifier = Modifier,
    centerOffsetHours: Int = 0,
    zoomFactor: Float = DesktopGraphUtils.DEFAULT_ZOOM_FACTOR,
    scale: Float = 1f,
    personalStationWeight: Double = 1.0,
    onViewModeChange: (ViewMode) -> Unit = {},
    onToggleZoom: (Int) -> Unit = {},
    onZoomScroll: (deltaZoom: Float, centerOffset: Int) -> Unit = { _, _ -> },
    onPan: (deltaHours: Int) -> Unit = {},
    useCelsius: Boolean,
    nowMs: Long? = null,
    onForecastDeltaPlaced: ((ForecastDeltaLabel.Outcome) -> Unit)? = null,
    onFetchDotAgePlaced: ((ageBounds: Rect?, dotCenter: Offset?) -> Unit)? = null,
    onDominantStationPlaced: ((box: GraphRect?, historyUrl: String?) -> Unit)? = null,
    onOpenStationUrl: (String) -> Unit = ::openInBrowser,
    fetchSchedule: com.weatherwidget.shared.util.FetchScheduleSnapshot? = null,
    liveHoverClock: Boolean = nowMs == null,
) {
    val textMeasurer = rememberTextMeasurer()
    val now = nowMs ?: System.currentTimeMillis()
    // Live, uncommitted horizontal pan (hours). Whole-hour part shifts the data window; the fractional
    // part becomes a sub-hour pixel slide in xAtTime. Committed to config once, on drag release.
    val dragHours = remember { mutableStateOf(0f) }
    val center = now + (centerOffsetHours + dragHours.value.roundToInt()) * 3_600_000L
    // TEMP DIAGNOSTIC gating keys (see ActualLineDiag / GapLabelDiag below): fire once per change.
    val lastActualDiagKey = remember { mutableStateOf("") }
    val lastGapLabelDiagKey = remember { mutableStateOf("") }
    val lastGhostLabelDiagKey = remember { mutableStateOf("") }
    val lastDominantDiagKey = remember { mutableStateOf("") }
    val lastAnchorDiagKey = remember { mutableStateOf("") }
    val lastDeltaDiagKey = remember { mutableStateOf("") }

    val backHours = DesktopGraphUtils.backHoursFor(zoomFactor)
    val forwardHours = DesktopGraphUtils.forwardHoursFor(zoomFactor)
    val totalSpanHours = backHours + forwardHours

    val zoneId = ZoneId.systemDefault()
    // Rolling window from the zoom/offset. resolveHourlyCenterTime's single rule applies: it tracks
    // NOW while NOW is in-window and is anchored (drift-free) once NOW falls outside it.
    val window = remember(center, backHours, forwardHours, zoneId) {
        temperatureGraphHourWindow(center, backHours, forwardHours, zoneId)
    }
    val start = window.startMs
    val cutoff = window.endMs

    val points = remember(hourly, start, cutoff, backHours, forwardHours) {
        hourlyPointsInWindow(hourly, start, cutoff)
    }

    // One painter per point. Icon spacing is decided by the hour-label filter in the bottom strip
    // (drawn at every labeled hour), NOT by index spacing here — index spacing never aligns with the
    // clock-hour labels in WIDE, which left every label without its day-night icon.
    val painters: List<Painter> = points.map { painterResource(WeatherIcon.getIconResource(it.condition)) }

    if (points.size < 2) return

    // Hover plumbing for the now-dot stations overlay, fetch-dot age (`20m`) explanation, and
    // forecast-delta (`+1.2 from forecast`) explanation. All three targets are plain holders
    // written during draw; `hoverTarget` is passed to the sibling popups as the MutableState itself
    // so only the popups read it — reading `.value` here would invalidate this composable on every
    // mouse move and re-run the blend below.
    val nowDotTarget = remember { NowDotTarget() }
    val fetchDotAgeTarget = remember { FetchDotAgeTarget() }
    val forecastDeltaTarget = remember { ForecastDeltaTarget() }
    val dominantStationTarget = remember { DominantStationTarget() }
    val hoverTarget = remember { mutableStateOf(TemperatureGraphHover.NONE) }
    // Remembered per-minute and on data/window inputs so unrelated recompositions (hover, header
    // updates, redundant reloads) do not re-run the blend on the Compose UI thread.
    val nowMinuteBucket = now / 60_000L
    val actualSeries = remember(
        hourly,
        observations,
        center,
        displaySourceId,
        latitude,
        longitude,
        backHours,
        forwardHours,
        nowMinuteBucket,
        currentObservedAt,
        zoneId,
        personalStationWeight,
        hourlyActuals,
    ) {
        ActualTemperatureSeriesBuilder.build(
            hourlyForecasts = hourly,
            observations = observations,
            centerTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(center), zoneId),
            displaySourceId = displaySourceId,
            userLat = latitude,
            userLon = longitude,
            backHours = backHours.toLong(),
            forwardHours = forwardHours.toLong(),
            // Scale the blend context with the visible span (zoom now reaches 30 days back) so the
            // actual line spans the whole window, not just the legacy 6-day context. Floors keep
            // near-zoom behavior identical.
            contextLookbackHours = maxOf(ACTUALS_CONTEXT_LOOKBACK_HOURS, backHours.toLong() + ACTUALS_CONTEXT_EDGE_PAD_HOURS),
            contextLookaheadHours = maxOf(ACTUALS_CONTEXT_LOOKAHEAD_HOURS, forwardHours.toLong() + ACTUALS_CONTEXT_EDGE_PAD_HOURS),
            now = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zoneId),
            zoneId = zoneId,
            smoothedForecasts = null, // raw: builder uses forecast.temperature, matching the line + Android
            personalStationWeight = personalStationWeight,
            // Names the thermometer behind the observed line for the dominant-station label below. The
            // blend runs either way; anchoring to currentObservedAt (when set) keeps the dominant
            // label aligned with the fetch dot when a distant low-weight station reported newer.
            captureLatestDominantAtOrBeforeMs = currentObservedAt ?: now,
            // Every contributor behind the newest point, for the now-dot hover overlay. captureMeta is
            // already on for the dominant label above, so this only retains rows already computed.
            captureBreakdowns = 1,
            archivedTemps = com.weatherwidget.data.model.HourlyActualsHistory.temperatures(hourlyActuals),
        )
    }


    val dominantStationId = actualSeries.latestDominantContribution?.contribution?.stationId
    val fogSpans = remember(hourly, observations, displaySourceId, start, cutoff, now, zoneId) {
        com.weatherwidget.shared.fog.HourlyFogBand.spans(
            hourly = hourly,
            observations = observations,
            displaySourceId = displaySourceId,
            windowStartMs = start,
            windowEndMs = cutoff,
            nowMs = now,
            zone = zoneId,
        )
    }
    val dewPointSeries = remember(hourly, observations, displaySourceId, start, cutoff, now) {
        com.weatherwidget.shared.graph.DewPointSeries.build(
            hourly = hourly,
            observations = observations,
            displaySourceId = displaySourceId,
            nowMs = now,
            windowStartMs = start,
            windowEndMs = cutoff,
        )
    }
    val dewHoverState = remember { mutableStateOf<Offset?>(null) }
    val dewGeometry = remember { DewPointPlotGeometry() }
    Box(modifier.semantics { set(HourlyDominantStationId, dominantStationId) }) {
    DominantStationCursorBox(hovered = hoverTarget, modifier = Modifier.fillMaxSize()) {
    Canvas(
        modifier = Modifier.fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        when (event.type) {
                            androidx.compose.ui.input.pointer.PointerEventType.Move ->
                                dewHoverState.value = event.changes.firstOrNull()?.position
                            androidx.compose.ui.input.pointer.PointerEventType.Exit ->
                                dewHoverState.value = null
                            else -> Unit
                        }
                    }
                }
            }
            .temperatureGraphHoverInput(
                nowDotTarget,
                fetchDotAgeTarget,
                hoverTarget,
                forecastDeltaTarget,
                dominantStationTarget,
            )
            .hourlyGraphTapInput(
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
            onTapIntercept = { offset ->
                val hit = resolveTemperatureGraphHover(
                    dotTarget = nowDotTarget,
                    ageTarget = fetchDotAgeTarget,
                    pointer = offset,
                    deltaTarget = forecastDeltaTarget,
                    dominantStationTarget = dominantStationTarget,
                )
                val url = dominantStationTarget.historyUrl
                if (hit == TemperatureGraphHover.DOMINANT_STATION && url != null) {
                    Log.d("TemperatureGraph", "Opening dominant station history: $url")
                    onOpenStationUrl(url)
                    true
                } else {
                    false
                }
            },
        )
    ) {
        val windowStart = start
        val windowEnd = cutoff

        val zoneId = ZoneId.systemDefault()
        // Forecast temps are the RAW hourly values — the Catmull-Rom path (buildCurve) smooths the
        // LINE without moving any data point, so the curve always passes through the forecast value.
        // This matches Android (which never value-smooths; HEADER_SMOOTH_ITERATIONS = 0). An earlier
        // value-smoothing pass here sagged non-peak nodes (e.g. 84° -> ~82.7° on a decline), which put
        // the current-temp dot on the wrong side of the line vs Android. See plan 260721-forecast-line-
        // smoothing-parity. `smoothedForecasts = null` below lets the builder fall back to raw too.
        val forecastTemps = points.map { it.temperature }
        // TEMP DIAGNOSTIC: where does the pink actual line start/end vs the visible window? Compares
        // the first/last actual point to windowStart and the raw observation range, to chase the
        // "actual line doesn't reach the left edge" report. Logs to the autostart log file.
        run {
            val actualPts = actualSeries.points.filter { it.isActual && it.actualTemp != null }
            val firstActual = actualPts.firstOrNull()?.timeMs
            val lastActual = actualPts.lastOrNull()?.timeMs
            val key = "$start|$cutoff|${observations.size}|$firstActual|$lastActual"
            if (key != lastActualDiagKey.value) {
                lastActualDiagKey.value = key
                val hrsBack = { ms: Long? -> ms?.let { (now - it) / 3_600_000L } }
                val obsMin = observations.minByOrNull { it.timestamp }?.timestamp
                val obsMax = observations.maxByOrNull { it.timestamp }?.timestamp
                Log.i(
                    "ActualLineDiag",
                    "zoom=$zoomFactor backH=$backHours ctxLookbackH=${maxOf(ACTUALS_CONTEXT_LOOKBACK_HOURS, backHours.toLong() + ACTUALS_CONTEXT_EDGE_PAD_HOURS)} " +
                        "winStartHrsBack=${hrsBack(start)} firstActualHrsBack=${hrsBack(firstActual)} lastActualHrsBack=${hrsBack(lastActual)} " +
                        "leftGapHrs=${firstActual?.let { (it - start) / 3_600_000L }} actualPts=${actualPts.size} " +
                        "obsCount=${observations.size} obsOldestHrsBack=${hrsBack(obsMin)} obsNewestHrsBack=${hrsBack(obsMax)} " +
                        "totalSeriesPts=${actualSeries.points.size} firstPtHrsBack=${hrsBack(points.firstOrNull()?.dateTime)}",
                )
            }
        }
        val transitionMs = currentObservedAt
            ?: actualSeries.latestDominantContribution?.contribution
                ?.takeUnless { it.isSynthetic }
                ?.lastReadingMs
            ?: actualSeries.points.lastOrNull { it.isObservedActual }?.timeMs
            ?: actualSeries.points.lastOrNull { it.isActual }?.timeMs
        val actualLinePoints = actualSeries.points
            .filter { point ->
                point.isActual &&
                    point.actualTemp != null &&
                    transitionMs != null &&
                    point.timeMs <= transitionMs
            }

        val lastActualPoint = actualLinePoints.lastOrNull()
        val ghostDelta = ForecastDeltaLine.effectiveDelta(appliedDelta)

        val w = size.width
        val h = size.height
        val n = points.size

        // Bottom strip (hour labels + day-night icons): size the reserve to the actual label so it
        // sits tight against the canvas bottom (shared with the precip/cloud graphs via hourlyFooter).
        val footer = hourlyFooter(textMeasurer, scale)
        val top = com.weatherwidget.shared.graph.TemperatureAxisScale.HEADER_ABOVE_TOP_PADDING_DP * scale
        val graphBottom = footer.graphBottom(h)
        val graphHeight = (graphBottom - top).coerceAtLeast(1f)

        // Map by the actual data span (first..last point) rather than the window, so the rightmost
        // hourly point lands on the right edge and the curve fills the full width (matches Android's
        // index-based hour spacing). NOW/fetch-dot/labels all route through xAtTime, so they stay
        // aligned. windowStart/windowEnd remain the gating window for visibility checks.
        val dataStart = points.first().dateTime
        val dataEnd = points.last().dateTime
        val dataSpan = (dataEnd - dataStart).coerceAtLeast(1L).toFloat()
        // Sub-hour drag slide: data steps on whole hours (via the window), this fills the fraction.
        val dragResidualPx = DesktopGraphUtils.dragResidualPx(dragHours.value, w * 3_600_000f / dataSpan)
        fun xAtTime(t: Long): Float = (((t - dataStart).toFloat() / dataSpan * w) + dragResidualPx).coerceIn(-w, 2 * w)
        fun xAt(i: Int): Float = xAtTime(points[i].dateTime)

        // Ghost gate (shifted forecast curve = expected path). Hoisted above scaling & fill so
        // only a painted future ghost line expands the Y-axis range.
        val transitionX = lastActualPoint?.let { xAtTime(it.timeMs) }
        val ghostSpanHours = (windowEnd - windowStart) / 3_600_000L
        val hoursFromNowToWindowStart = (windowStart - now) / 3_600_000L
        val nowInWindow = now in windowStart..windowEnd
        val ghostLineDrawn = transitionX != null && ForecastDeltaLine.drawsGhost(appliedDelta) &&
            com.weatherwidget.shared.graph.GhostLineGate.shouldProcess(
                fetchDotX = transitionX,
                graphWidthPx = w,
                spanHours = ghostSpanHours,
                nowIndicatorVisible = nowInWindow,
                hoursFromNowToWindowStart = hoursFromNowToWindowStart,
            )

        val visibleActualTemps = com.weatherwidget.shared.graph.TemperatureAxisScale.visibleSeriesTemps(
            samples = actualLinePoints.mapNotNull { pt -> pt.actualTemp?.let { pt.timeMs to it } },
            windowStartMs = dataStart,
            windowEndMs = dataEnd,
        )
        val visibleExpectedTemps = if (ghostLineDrawn) {
            points.indices
                .filter { transitionMs == null || points[it].dateTime >= transitionMs }
                .map { forecastTemps[it] + ghostDelta }
                .filter { it.isFinite() }
        } else {
            emptyList()
        }
        val fMin = forecastTemps.filter { !it.isNaN() }.minOrNull() ?: 0f
        val fMax = forecastTemps.filter { !it.isNaN() }.maxOrNull() ?: 100f
        val tempLabelHeight = textMeasurer.measure(
            "80°",
            TextStyle(fontSize = (TEMP_VALUE_LABEL_SP * scale).sp),
        ).size.height.toFloat()
        val axisRange = com.weatherwidget.shared.graph.TemperatureAxisScale.compute(
            temps = forecastTemps + visibleActualTemps + visibleExpectedTemps,
            graphHeightPx = graphHeight,
            topHeadroomPx = com.weatherwidget.shared.graph.TemperatureAxisScale.topHeadroomPx(tempLabelHeight, scale, top),
            bottomHeadroomPx = com.weatherwidget.shared.graph.TemperatureAxisScale.bottomHeadroomPx(
                labelHeightPx = tempLabelHeight,
                unitScalePx = scale,
                stackedFooter = footer.stacked,
            ),
        )
        val minTemp = axisRange.minTemp
        val maxTemp = axisRange.maxTemp
        val range = axisRange.tempRange

        fun yAt(t: Float): Float = top + graphHeight * (1f - (t - minTemp) / range)

        val coords = points.mapIndexed { i, _ -> Offset(xAt(i), yAt(forecastTemps[i])) }
        val expectedCoords = points.mapIndexed { i, _ -> Offset(xAt(i), yAt(forecastTemps[i] + ghostDelta)) }

        fun getCurveYAtX(x: Float): Float {
            if (coords.isEmpty()) return 0f
            if (x <= coords.first().x) return coords.first().y
            if (x >= coords.last().x) return coords.last().y
            val nextIdx = coords.indexOfFirst { it.x > x }
            if (nextIdx == -1 || nextIdx == 0) return coords.last().y
            val before = coords[nextIdx - 1]
            val after = coords[nextIdx]
            val t = (x - before.x) / (after.x - before.x)
            return before.y + (after.y - before.y) * t
        }

        drawCloudAndPrecipOverlays(points, scale, graphBottom, ::xAt)

        // The ghost projects forward from the latest observation: fill only right of the fetch dot,
        // so the past shows just the forecast and actual lines (same clip as the stroke and Android).
        if (transitionX != null && ghostLineDrawn) {
            clipRect(left = transitionX, top = 0f, right = w, bottom = graphBottom) {
                drawFill(expectedCoords, graphBottom)
            }
        }

        // Dense ground-fog band along graphBottom (shared HourlyFogBand, same ovals as Android).
        if (fogSpans.isNotEmpty()) {
            val fogBottom = graphBottom
            val fogHourWidthPx = (xAtTime(start + 3_600_000L) - xAtTime(start)).coerceAtLeast(1f)
            val fogOvals = com.weatherwidget.shared.fog.HourlyFogBand.plan(
                fogSpans, ::xAtTime, fogBottom, graphHeight, fogHourWidthPx,
            )
            if (fogOvals.isNotEmpty()) {
                clipRect(left = 0f, top = top, right = w, bottom = fogBottom) {
                    fogOvals.forEach { oval ->
                        drawOval(
                            color = Color(oval.argb),
                            topLeft = Offset(oval.left, oval.top),
                            size = Size(oval.right - oval.left, oval.bottom - oval.top),
                        )
                    }
                }
            }
        }

        // Dew-point curve and saturation/frost halo (shared DewPointSeries, clipped to temperature Y-axis).
        dewGeometry.update(
            widthPx = w,
            topPx = top,
            bottomPx = graphBottom,
            minTemp = minTemp,
            tempRange = range,
            dataStartMs = dataStart,
            dataSpanMs = dataSpan.toLong(),
            dragResidualPx = dragResidualPx,
        )
        if (!dewPointSeries.isEmpty) {
            clipRect(left = 0f, top = top, right = w, bottom = graphBottom) {
                val haloWidthPx = com.weatherwidget.shared.graph.DewPointSeries.HALO_STROKE_DP.dp.toPx() * scale
                dewPointSeries.saturationRuns.forEach { run ->
                    val haloColor = Color(
                        if (run.isFrost) com.weatherwidget.shared.graph.DewPointSeries.FROST_HALO_ARGB
                        else com.weatherwidget.shared.graph.DewPointSeries.SATURATION_HALO_ARGB,
                    ).copy(
                        alpha = if (run.isFrost) com.weatherwidget.shared.graph.DewPointSeries.FROST_HALO_ALPHA
                        else com.weatherwidget.shared.graph.DewPointSeries.SATURATION_HALO_ALPHA,
                    )
                    val runCoords = run.points.map { pt -> Offset(xAtTime(pt.timeMs), yAt((pt.tempF + pt.dewPointF) / 2f)) }
                    if (runCoords.size == 1) {
                        drawCircle(color = haloColor, radius = haloWidthPx / 2f, center = runCoords[0])
                    } else if (runCoords.size >= 2) {
                        drawPath(
                            path = buildMonotoneDewPath(runCoords),
                            color = haloColor,
                            style = Stroke(width = haloWidthPx, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                    }
                }
                val obsColor = Color(com.weatherwidget.shared.graph.DewPointSeries.LINE_ARGB)
                    .copy(alpha = com.weatherwidget.shared.graph.DewPointSeries.OBSERVED_ALPHA)
                val obsStroke = Stroke(
                    width = com.weatherwidget.shared.graph.DewPointSeries.OBSERVED_STROKE_DP.dp.toPx() * scale,
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                )
                dewPointSeries.observedSegments.forEach { seg ->
                    if (seg.size >= 2) {
                        drawPath(
                            path = buildMonotoneDewPath(seg.map { pt -> Offset(xAtTime(pt.timeMs), yAt(pt.dewPointF)) }),
                            color = obsColor,
                            style = obsStroke,
                        )
                    }
                }
                val fcstColor = Color(com.weatherwidget.shared.graph.DewPointSeries.LINE_ARGB)
                    .copy(alpha = com.weatherwidget.shared.graph.DewPointSeries.FORECAST_ALPHA)
                val fcstStroke = Stroke(
                    width = com.weatherwidget.shared.graph.DewPointSeries.FORECAST_STROKE_DP.dp.toPx() * scale,
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx() * scale, 3.dp.toPx() * scale)),
                )
                dewPointSeries.forecastSegments.forEach { seg ->
                    if (seg.size >= 2) {
                        drawPath(
                            path = buildMonotoneDewPath(seg.map { pt -> Offset(xAtTime(pt.timeMs), yAt(pt.dewPointF)) }),
                            color = fcstColor,
                            style = fcstStroke,
                        )
                    }
                }
            }
        }

        // Lines:
        // 1. Forecast Line segments (dashed, one neutral colour since 2026-11-15)
        if (coords.size >= 2) {
            val tangents = computeTangents(coords)
            // Stale hours (forecast fetched >3 h before the hour) draw dimmed, as on the widget.
            forEachStaleSpan(
                xs = coords.map { it.x },
                stale = points.map { com.weatherwidget.shared.graph.StaleForecastSpans.isStale(it.dateTime, it.currentAt, now) },
            ) { staleAlpha ->
            for (i in 0 until coords.size - 1) {
                val segmentColor = Color(com.weatherwidget.shared.util.WeatherColors.FORECAST_NEUTRAL)
                val segmentPath = Path().apply {
                    moveTo(coords[i].x, coords[i].y)
                    val cp1x = coords[i].x + tangents[i].x / 3f
                    val cp1y = coords[i].y + tangents[i].y / 3f
                    val cp2x = coords[i + 1].x - tangents[i + 1].x / 3f
                    val cp2y = coords[i + 1].y - tangents[i + 1].y / 3f
                    cubicTo(cp1x, cp1y, cp2x, cp2y, coords[i + 1].x, coords[i + 1].y)
                }
                drawPath(
                    path = segmentPath,
                    color = segmentColor,
                    alpha = staleAlpha,
                    style = Stroke(
                        width = 1.5f * scale,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx() * scale, 4.dp.toPx() * scale))
                    )
                )
            }
            }
        }

        // 2. Ghost Line (Shifted forecast curve representing expected path; gate computed above)
        if (transitionX != null && ghostLineDrawn) {
            clipRect(left = transitionX, top = 0f, right = w, bottom = graphBottom) {
                val expectedPath = buildCurve(expectedCoords)
                drawPath(
                    path = expectedPath,
                    color = Color.White.copy(alpha = 0.22f),
                    style = Stroke(
                        width = 1.2.dp.toPx() * scale,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(0.1f * scale, 4.dp.toPx() * scale))
                    )
                )
            }
        }

        // 3. Actual (Solid Pink) for observations — split across >3h gaps (shared with Android)
        com.weatherwidget.shared.graph.ActualTemperatureLineSegments
            .split(actualLinePoints, { it.timeMs })
            .forEach { segment ->
                if (segment.size >= 2) {
                    val obsCoords = segment.map { point -> Offset(xAtTime(point.timeMs), yAt(point.actualTemp!!)) }
                    drawActualLine(obsCoords, scale)
                }
            }

        // Caption for the no-actuals gap: when the window is panned/zoomed back further than any
        // observation exists, the left region is forecast-only (the pink line can't reach the edge).
        // Label it so the missing actual line reads as a data limit, not a glitch. Only shown when the
        // gap is wide enough to fit the text, so it never appears in normal (un-panned) views.
        run {
            val firstActualMs = actualLinePoints.firstOrNull()?.timeMs
            // Right edge of the gap: where the actual line begins, or — if no actuals are visible but
            // the window reaches into the past — the present/right edge. Null in future-only views.
            val gapRightMs = firstActualMs ?: if (start < now) minOf(now, cutoff) else null
            if (gapRightMs != null && gapRightMs > start) {
                val gapLeftX = xAtTime(start).coerceAtLeast(0f)
                val gapRightX = xAtTime(gapRightMs)
                val gapW = gapRightX - gapLeftX
                val mainText = if (displaySourceId == "NWS") "No NWS station data" else "No observation data"
                val subText = if (displaySourceId == "NWS") "(API limit)" else null
                val mainLayout = textMeasurer.measure(mainText, TextStyle(fontSize = (12f * scale).sp, color = Color.White.copy(alpha = 0.55f)))
                if (gapW > mainLayout.size.width + 20.dp.toPx() * scale) {
                    val cx = gapLeftX + gapW / 2f
                    val plotCenterY = top + graphHeight / 2f
                    val subLayout = subText?.let { textMeasurer.measure(it, TextStyle(fontSize = (10f * scale).sp, color = Color.White.copy(alpha = 0.4f))) }
                    val totalH = mainLayout.size.height + (subLayout?.size?.height ?: 0)
                    val startY = plotCenterY - totalH / 2f
                    drawText(mainLayout, topLeft = Offset(cx - mainLayout.size.width / 2f, startY))
                    subLayout?.let { drawText(it, topLeft = Offset(cx - it.size.width / 2f, startY + mainLayout.size.height)) }
                }
            }
        }

        val markerX = xAtTime(now)

        // NOW Indicator - Line (drawn early so it's behind labels; shared helper).
        if (nowInWindow) {
            drawNowLine(markerX, top, graphHeight, scale)
        }
        // Same line as a collision rect, so the free-floating labels below are not drawn across it.
        val nowLineVeto = nowLineVetoBounds(markerX.takeIf { nowInWindow }, top, graphHeight, scale)
        // The nav arrows are overlaid on this plot but drawn by a sibling composable, so nothing here
        // reveals them; without this the dominant-station label lands on the left chevron.
        val labelVeto =
            nowLineVeto + navArrowVetoBounds(GraphRect(0f, top, w, graphBottom), scale)

        // Peak labels (Hi / Lo / Now) anchored to forecast extremes
        val highIdx = forecastTemps.indexOf(fMax)
        val lowIdx = forecastTemps.indexOf(fMin)
        val endIdx = points.lastIndex

        val drawnLabels = mutableListOf<Rect>()
        // Fetch-dot value/age rects, treated as HARD obstacles by the label engine so a colliding
        // label (e.g. a valley forecast LOW) flips above the curve instead of drawing over the pink
        // dot value. See plans/samsung-clash-of-labels-*.md.
        val fetchDotHardBounds = mutableListOf<Rect>()

        // Fetch dot and value/age labels
        val tMs = transitionMs
        val fetchDotPoint = if (tMs != null) actualSeries.points.firstOrNull { it.timeMs == tMs && it.actualTemp != null } else null
        var fetchDotXVal: Float? = null
        var fetchDotYVal: Float? = null
        var pendingAgeTextLayout: TextLayoutResult? = null
        fetchDotAgeTarget.clear()

        if (tMs != null && fetchDotPoint != null && tMs in windowStart..windowEnd) {
            val fetchDotX = xAtTime(tMs)
            val fetchDotY = yAt(fetchDotPoint.actualTemp!!)
            fetchDotXVal = fetchDotX
            fetchDotYVal = fetchDotY

            val tempVal = fetchDotPoint.actualTemp!!
            // Same formatting as Android's fetch-dot (TemperatureGraphStyle.formatTemp + "°").
            val tempText = TemperatureLabelResolver.formatTemp(tempVal, useCelsius) + "°"
            val valueTextLayout = textMeasurer.measure(
                tempText,
                TextStyle(fontSize = (TEMP_VALUE_LABEL_SP * scale).sp, color = COLOR_ACTUAL, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
            )
            val valueWidth = valueTextLayout.size.width.toFloat()
            val valueHeight = valueTextLayout.size.height.toFloat()
            val baseSideGap = 4.dp.toPx() * scale
            val dotRadius = 4.5f * scale

            // Measure the staleness age label first so the adjacent value label reserves horizontal
            // clearance past the centered age label via shared FetchDotLabel.valueSideGapPx.
            val ageMinutes = (now - tMs) / 60000L
            val spanHours = (windowEnd - windowStart) / 3_600_000L
            val ageLabelText = formatAgeLabel(ageMinutes, spanHours)
            pendingAgeTextLayout = ageLabelText?.let { text ->
                textMeasurer.measure(
                    text,
                    TextStyle(
                        fontSize = (11.25f * scale).sp,
                        color = COLOR_ACTUAL,
                        shadow = androidx.compose.ui.graphics.Shadow(
                            color = Color.Black.copy(alpha = 0.7f),
                            offset = Offset(0f, 1f * scale),
                            blurRadius = 2f * scale
                        )
                    )
                )
            }
            val sideGap = FetchDotLabel.valueSideGapPx(
                baseSideGapPx = baseSideGap,
                dotRadiusPx = dotRadius,
                ageLabelWidthPx = pendingAgeTextLayout?.size?.width?.toFloat(),
                clearancePx = 1.dp.toPx() * scale,
            )

            val rightX = fetchDotX + dotRadius + sideGap
            val rightY = fetchDotY - valueHeight / 2f

            val leftX = fetchDotX - dotRadius - sideGap - valueWidth
            val leftY = fetchDotY - valueHeight / 2f

            val aboveX = fetchDotX - valueWidth / 2f
            val aboveY = fetchDotY - dotRadius - baseSideGap - valueHeight

            val rect = when {
                rightX + valueWidth <= w -> Rect(Offset(rightX, rightY), Size(valueWidth, valueHeight))
                leftX >= 0 -> Rect(Offset(leftX, leftY), Size(valueWidth, valueHeight))
                else -> Rect(Offset(aboveX.coerceIn(0f, w - valueWidth), aboveY), Size(valueWidth, valueHeight))
            }

            drawShadowedText(textMeasurer, valueTextLayout, rect.topLeft, scale)
            drawnLabels.add(rect)
            fetchDotHardBounds.add(rect)
            val dotRingRect = Rect(
                left = fetchDotX - dotRadius,
                top = fetchDotY - dotRadius,
                right = fetchDotX + dotRadius,
                bottom = fetchDotY + dotRadius,
            )
            fetchDotHardBounds.add(dotRingRect)
        }

        // TEMP DIAGNOSTIC (parity Phase 1): the sub-hour gap between the observation timestamp
        // (transitionMs) and the newest actual point in the series (lastActualPoint), plus the pixel
        // offset between the fetch dot and the ghost/observed transition x. Fires once per change.
        run {
            val lastActualMs = lastActualPoint?.timeMs
            val anchorX = transitionMs?.let { xAtTime(it) }
            val key = listOf(transitionMs, lastActualMs, transitionX, anchorX, ghostLineDrawn, w).joinToString("|")
            if (key != lastAnchorDiagKey.value) {
                lastAnchorDiagKey.value = key
                Log.i(
                    "AnchorDiag",
                    "transitionMs=$transitionMs lastActualMs=$lastActualMs offsetMin=" +
                        "${if (transitionMs != null && lastActualMs != null) (transitionMs - lastActualMs) / 60000L else "null"} " +
                        "transitionX=${transitionX?.roundToInt()} anchorX=${anchorX?.roundToInt()} " +
                        "pixelOffset=${if (transitionX != null && anchorX != null) (anchorX - transitionX).roundToInt() else "null"} " +
                        "fetchDotX=${fetchDotXVal?.roundToInt()} ghostLineDrawn=$ghostLineDrawn w=${w.roundToInt()}",
                )
            }
        }

        // Dense point list (hourly forecast anchors + injected sub-hourly observed points) from the
        // shared assembler — identical to what the Android widget builds. The label engine derives the
        // actual high/low from this list, so an off-hour observed peak/trough rides on its own point
        // instead of collapsing onto the nearest hour. The forecast curve + actual line keep drawing
        // from `coords`/`actualLinePoints`; only the label geometry below switches to the dense list,
        // and all three engine inputs (hours/originalPoints/forecastPoints) stay index-aligned.
        //
        // Truncate to the visible data span: actualSeries is context-padded past the window edges
        // (ACTUALS_CONTEXT_*) so the pink line interpolates cleanly to the corners, but the label
        // engine clamps every anchor's x into the canvas — an off-screen trough past dataEnd (e.g.
        // an overnight low 2h beyond a panned window) would otherwise be accepted as an interior
        // ACTUAL_LOW and drawn flush-right at a y where no line exists. With the list cut at the
        // window, that sample becomes a boundary sample and TemperatureExtrema's edge gate drops it.
        fun msOf(dt: LocalDateTime): Long = dt.atZone(zoneId).toInstant().toEpochMilli()
        val hourDataList = HourDataAssembler.assembleHourData(
            actualSeries, zoneId, com.weatherwidget.shared.graph.StaleForecastSpans.staleHourStarts(points, now),
        )
            .filter { msOf(it.dateTime) in dataStart..dataEnd }

        val originalPointsList = hourDataList.map { hd ->
            val actTemp = hd.actualTemperature ?: (hd.temperature + ghostDelta)
            xAtTime(msOf(hd.dateTime)) to yAt(actTemp)
        }
        val forecastPointsList = hourDataList.map { hd ->
            xAtTime(msOf(hd.dateTime)) to yAt(hd.temperature)
        }
        val actualVisiblePointsList = actualLinePoints.map { point ->
            xAtTime(point.timeMs) to yAt(point.actualTemp!!)
        }

        /**
         * Every temperature line painted at [x] — forecast (whole window), observed (up to the fetch
         * dot) and, when drawn, the ghost line (from the fetch dot rightwards).
         *
         * Plural on purpose: `getCurveYAtX` above answers for the forecast curve alone, and a
         * free-floating label that only clears the forecast happily lands on the pink observed line.
         * See GraphEmptySpaceFinder.find.
         */
        fun visibleCurveYsAt(x: Float): List<Float> {
            fun interpolate(pts: List<Pair<Float, Float>>): Float? {
                if (pts.isEmpty()) return null
                if (x <= pts.first().first) return pts.first().second
                if (x >= pts.last().first) return pts.last().second
                val nextIdx = pts.indexOfFirst { it.first > x }
                if (nextIdx <= 0) return pts.last().second
                val before = pts[nextIdx - 1]
                val after = pts[nextIdx]
                val span = after.first - before.first
                if (span <= 0f) return before.second
                return before.second + (after.second - before.second) * ((x - before.first) / span)
            }
            val ys = mutableListOf<Float>()
            if (coords.isNotEmpty()) ys.add(getCurveYAtX(x))
            if (transitionX == null || x <= transitionX) {
                interpolate(actualVisiblePointsList)?.let(ys::add)
            }
            if (transitionX != null && ghostLineDrawn && x >= transitionX) {
                interpolate(expectedCoords.map { it.x to it.y })?.let(ys::add)
            }
            return ys
        }

        val effectiveActualEndIndex = if (transitionMs != null) {
            hourDataList.indexOfLast { msOf(it.dateTime) <= transitionMs }
        } else {
            -1
        }
        val fetchTime = transitionMs?.let {
            LocalDateTime.ofInstant(Instant.ofEpochMilli(it), zoneId)
        }

        val textStyle = TextStyle(fontSize = (TEMP_VALUE_LABEL_SP * scale).sp)
        val textHeight = textMeasurer.measure("80°", textStyle).size.height.toFloat()
        val metricsAdapter = object : LabelTextMetrics {
            override val ascent: Float = -textHeight
            override val descent: Float = 0f
            override val height: Float = textHeight
            override fun width(text: String, isFuture: Boolean): Float {
                return textMeasurer.measure(text, textStyle).size.width.toFloat()
            }
        }

        val placements = TemperatureLabelEngine.computePlacements(
            hours = hourDataList,
            widthPx = w.toInt(),
            heightPx = h.toInt(),
            density = scale,
            originalPoints = originalPointsList,
            forecastPoints = forecastPointsList,
            actualVisiblePoints = actualVisiblePointsList,
            transitionX = transitionMs?.let { xAtTime(it) },
            fetchDotX = fetchDotXVal,
            lastObservedTemp = fetchDotPoint?.actualTemp,
            observedAt = transitionMs,
            effectiveActualEndIndex = effectiveActualEndIndex,
            fetchTime = fetchTime,
            numColumns = hourDataList.size,
            tempToY = { yAt(it) },
            metrics = metricsAdapter,
            drawnIconBounds = drawnLabels.map { GraphRect(it.left, it.top, it.right, it.bottom) },
            reservedHardBounds = fetchDotHardBounds.map { GraphRect(it.left, it.top, it.right, it.bottom) },
            useCelsius = useCelsius,
        )

        // TEMP DIAGNOSTIC: dump every placed label's role/text/x% to chase pink (ACTUAL_*) labels
        // appearing in the no-actual gap. effectiveActualEndIndex/transition mark where actuals end.
        run {
            val key = "$start|$cutoff|${placements.size}"
            if (key != lastGapLabelDiagKey.value) {
                lastGapLabelDiagKey.value = key
                val dump = placements.sortedBy { it.x }.joinToString(" ") { "${it.role}:${it.text}@${(it.x / w * 100).toInt()}%" }
                Log.i(
                    "GapLabelDiag",
                    "winStartHrsBack=${(now - start) / 3_600_000L} actualEndIdx=$effectiveActualEndIndex/${points.lastIndex} " +
                        "transitionHrsBack=${transitionMs?.let { (now - it) / 3_600_000L }} firstActualHrsBack=${actualLinePoints.firstOrNull()?.let { (now - it.timeMs) / 3_600_000L }} | $dump",
                )
            }
        }
        for (label in placements) {
            // The shared rule (the widget draws the same): a forecast label wears the forecast line's
            // neutral colour and an actual label the observed rose.
            val labelArgb = TemperatureLabelColors.labelArgb(label.isFuture)
            val color = Color(labelArgb)
            val textLayout = textMeasurer.measure(label.text, TextStyle(fontSize = (TEMP_VALUE_LABEL_SP * scale).sp, color = color))
            val textWidth = textLayout.size.width.toFloat()
            val textHeight = textLayout.size.height.toFloat()

            val textTop = label.baselineY - textHeight
            val labelRect = Rect(
                offset = Offset(label.x - textWidth / 2f, textTop),
                size = Size(textWidth, textHeight)
            )

            drawShadowedText(textMeasurer, textLayout, labelRect.topLeft, scale)
            drawnLabels.add(labelRect)

            if (label.drawLeaderLine) {
                drawLine(
                    color = Color(TemperatureLabelColors.leaderArgb(labelArgb)),
                    start = Offset(label.x, label.leaderFromY),
                    end = Offset(label.x, label.leaderToY),
                    strokeWidth = TemperatureLabelColors.LEADER_STROKE_DP.dp.toPx() * scale
                )
            }
        }

        val otherCurves = buildList {
            if (forecastPointsList.size >= 2) add(forecastPointsList)
            if (ghostLineDrawn && transitionX != null && expectedCoords.size >= 2) {
                val futureExpected = expectedCoords
                    .filter { it.x >= transitionX }
                    .map { it.x to it.y }
                if (futureExpected.size >= 2) add(futureExpected)
            }
        }
        // Wide multi-day spans label the footer with dates instead of times; the interior edge
        // day-of-week labels are then redundant, so only draw them at narrower (time-label) zooms.
        if (!DesktopGraphUtils.isDateMode(totalSpanHours)) {
            val zone = ZoneId.systemDefault()
            val dayCurves = buildList {
                if (actualVisiblePointsList.size >= 2) add(actualVisiblePointsList)
                addAll(otherCurves)
            }
            drawDayLabels(
                firstDateTime = Instant.ofEpochMilli(windowStart).atZone(zone).toLocalDateTime(),
                lastDateTime = Instant.ofEpochMilli(windowEnd).atZone(zone).toLocalDateTime(),
                currentTime = Instant.ofEpochMilli(now).atZone(zone).toLocalDateTime(),
                graphTop = top,
                graphBottom = top + graphHeight,
                textMeasurer = textMeasurer,
                occupied = drawnLabels,
                scale = scale,
                dayLabelFontSp = 14f,
                extraObstacles = navArrowVetoBounds(GraphRect(0f, top, w, graphBottom), scale),
                curveSeries = dayCurves,
            )
        }

        // Bottom strip (hour/date labels + weather icons) — shared with the precip/cloud graphs.
        drawHourlyFooterStrip(points, windowStart, painters, totalSpanHours, latitude, longitude, footer, w, h, textMeasurer, scale, ::xAt)

        // Draw fetch dot (circle rings) and staleness age label after primary temperature/day labels
        // (matching Android's pipeline so a provisional age label never blocks a curve extreme from
        // flipping above its curve; instead the age label checks all placed labels and flips below
        // if above is occupied).
        if (fetchDotXVal != null && fetchDotYVal != null && fetchDotPoint != null && tMs != null) {
            val dotRadius = 4.5f * scale
            // Publish the hover hit target. A plain holder, not state — see NowDotTarget.
            nowDotTarget.set(fetchDotXVal, fetchDotYVal, dotRadius)
            val outerRadius = dotRadius + 0.75f * scale
            drawCircle(color = Color.Black.copy(alpha = 0.26f), radius = outerRadius, center = Offset(fetchDotXVal, fetchDotYVal))
            drawCircle(color = Color.White, radius = dotRadius, center = Offset(fetchDotXVal, fetchDotYVal))
            drawCircle(color = COLOR_ACTUAL, radius = dotRadius - 1.5f * scale, center = Offset(fetchDotXVal, fetchDotYVal))

            val ageTextLayout = pendingAgeTextLayout
            if (ageTextLayout != null) {
                val ageWidth = ageTextLayout.size.width.toFloat()
                val ageHeight = ageTextLayout.size.height.toFloat()
                val padding = 4.dp.toPx() * scale
                val agePlacement = FetchDotLabel.placeAgeLabel(
                    centerX = fetchDotXVal,
                    dotY = fetchDotYVal,
                    dotRadius = dotRadius,
                    padding = padding,
                    labelWidth = ageWidth,
                    ascent = -ageHeight,
                    descent = 0f,
                    bottomLimit = graphBottom,
                    existingBounds = drawnLabels.map { GraphRect(it.left, it.top, it.right, it.bottom) },
                    topLimit = GraphLabelArea.TOP,
                    actualCurve = actualVisiblePointsList,
                    otherCurves = otherCurves,
                    curvePadPx = FetchDotLabel.CURVE_PAD_DP.dp.toPx() * scale,
                )
                val finalAgeRect = Rect(
                    left = agePlacement.bounds.left,
                    top = agePlacement.bounds.top,
                    right = agePlacement.bounds.right,
                    bottom = agePlacement.bounds.bottom,
                )
                drawText(ageTextLayout, topLeft = finalAgeRect.topLeft)
                drawnLabels.add(finalAgeRect)
                fetchDotAgeTarget.set(finalAgeRect, tMs)
            }
        } else {
            // Dot is off-window (panned away): nothing to hover.
            nowDotTarget.clear()
        }
        onFetchDotAgePlaced?.invoke(
            fetchDotAgeTarget.bounds,
            if (fetchDotXVal != null && fetchDotYVal != null) Offset(fetchDotXVal, fetchDotYVal) else null,
        )

        // "+0.4 from forecast" label: the resolver's delta, the same one the daily view shows, in
        // empty space, at the staleness/age font size and shadow, in neutral white. Placement +
        // gate + format are shared with Android (ForecastDeltaLabel). Two runs, one baseline: the
        // value keeps the base size, the caption is 30% smaller so it reads as a caption.
        val deltaCurrentTemp = fetchDotPoint?.actualTemp
        val deltaSpanHours = (windowEnd - windowStart) / 3_600_000L
        val deltaHiddenReason = ForecastDeltaLabel.hiddenReason(
            delta = appliedDelta,
            fetchDotX = fetchDotXVal,
            graphWidthPx = w,
            currentTemp = deltaCurrentTemp,
            hourCount = points.size,
            spanHours = deltaSpanHours,
            useCelsius = useCelsius,
        )
        var deltaReason = deltaHiddenReason ?: "no_empty_band"
        var deltaValueText: String? = null
        var deltaSuffixText: String? = null
        var deltaPlacedBox: GraphRect? = null
        forecastDeltaTarget.clear()
        if (deltaHiddenReason == null && appliedDelta != null && deltaCurrentTemp != null) {
            val deltaSegments = ForecastDeltaLabel.segments(appliedDelta, useCelsius)
            deltaValueText = deltaSegments.value
            deltaSuffixText = deltaSegments.suffix
            val deltaStyle = TextStyle(
                fontSize = (DELTA_LABEL_SP * scale).sp,
                shadow = androidx.compose.ui.graphics.Shadow(
                    color = Color.Black.copy(alpha = 0.7f),
                    offset = Offset(0f, 1f * scale),
                    blurRadius = 2f * scale,
                ),
            )
            fun measureDelta(fontScale: Float): TextLayoutResult =
                textMeasurer.measure(
                    buildDeltaLabelAnnotatedString(
                        value = deltaSegments.value,
                        suffix = deltaSegments.suffix,
                        scale = scale,
                        fontScale = fontScale,
                    ),
                    deltaStyle,
                )
            val scaled =
                ForecastDeltaLabel.placeWithFontFallback(
                    delta = appliedDelta,
                    currentTemp = deltaCurrentTemp,
                    spanHours = deltaSpanHours,
                    plot = GraphLabelArea.rect(w, graphBottom),
                    drawnBounds = drawnLabels.map { GraphRect(it.left, it.top, it.right, it.bottom) },
                    curveYsAt = ::visibleCurveYsAt,
                    metricsForScale = { fontScale ->
                        val measured = measureDelta(fontScale)
                        ForecastDeltaLabel.Metrics(
                            width = measured.size.width.toFloat(),
                            ascent = -measured.size.height.toFloat(),
                            descent = 0f,
                        )
                    },
                    padPx = 6f * scale,
                    useCelsius = useCelsius,
                    vetoBounds = labelVeto,
                )
            if (scaled != null) {
                val placement = scaled.placement
                val layout =
                    textMeasurer.measure(
                        buildDeltaLabelAnnotatedString(
                            value = deltaSegments.value,
                            suffix = deltaSegments.suffix,
                            scale = scale,
                            fontScale = scaled.fontScale,
                        ),
                        deltaStyle.copy(color = Color(placement.colorArgb)),
                    )
                val topLeft = Offset(placement.box.left, placement.box.top)
                drawText(layout, topLeft = topLeft)
                val drawnRect = Rect(topLeft, Size(layout.size.width.toFloat(), layout.size.height.toFloat()))
                drawnLabels.add(drawnRect)
                deltaPlacedBox = GraphRect(drawnRect.left, drawnRect.top, drawnRect.right, drawnRect.bottom)
                val explainedObservedTemp = currentObservedTemp ?: deltaCurrentTemp
                val explainedForecastTemp = forecastTempAtObservation ?: (explainedObservedTemp - appliedDelta)
                forecastDeltaTarget.set(
                    rect = drawnRect,
                    deltaF = appliedDelta,
                    observedTempF = explainedObservedTemp,
                    forecastTempF = explainedForecastTemp,
                    observedAtMs = transitionMs,
                    forecastAnchorTimeMs = forecastAnchorTimeMs ?: transitionMs,
                    accentColorArgb = placement.colorArgb,
                )
                deltaReason = "drawn"
            }
        }
        val deltaDiagKey = "$deltaReason|$deltaValueText|$deltaSpanHours"
        if (lastDeltaDiagKey.value != deltaDiagKey) {
            lastDeltaDiagKey.value = deltaDiagKey
            Log.v("ForecastDeltaDiag", "reason=$deltaReason spanH=$deltaSpanHours value=${deltaValueText ?: "null"} appliedDelta=$appliedDelta")
        }
        onForecastDeltaPlaced?.invoke(
            ForecastDeltaLabel.Outcome(
                reason = deltaReason,
                valueText = deltaValueText,
                suffixText = deltaSuffixText,
                expectedTempsByHour = points.indices.associate { i -> points[i].dateTime to forecastTemps[i] + ghostDelta },
                box = deltaPlacedBox,
            ),
        )

        // "knuq 73.4° @ 5:15 pm": the station dominating the observation blend, what it read and when,
        // dropped wherever the plot has room. Format, span gate and placement are shared with Android
        // (DominantStationLabel); drawn
        // in the observed-line color because that is the line it explains. Nothing is drawn when the
        // window is too wide (the 3-day view and beyond), the plot has no clear band, or the blend is
        // being driven by a synthetic backfill row rather than a real station (every non-NWS source).
        val dominantContribution = actualSeries.latestDominantContribution?.contribution
        val dominantSpanHours = (windowEnd - windowStart) / 3_600_000L
        val dominantLabel = DominantStationLabel.formatLabelText(
            contribution = dominantContribution,
            useCelsius = useCelsius,
            zoneId = zoneId,
        )
        val dominantText = dominantLabel?.fullText
        // Why the label may be dropped, resolved BEFORE placement so a too-wide window is not
        // misreported as "no_empty_band" (DominantStationLabel.place gates span internally too).
        var dominantReason: String? =
            when {
                dominantContribution == null -> "no_contribution"
                dominantContribution.isSynthetic -> "synthetic"
                dominantText == null -> "format_null"
                dominantSpanHours > DominantStationLabel.MAX_HOURS_SPAN -> "span_too_wide"
                else -> null
            }
        var dominantPlacedBox: GraphRect? = null
        var dominantFontScale = 1f
        if (dominantLabel != null && dominantReason == null) {
            fun measureDominant(fontScale: Float): TextLayoutResult {
                val dominantStyle = TextStyle(
                    fontSize = (DOMINANT_STATION_LABEL_SP * scale * fontScale).sp,
                    color = COLOR_ACTUAL,
                    shadow = androidx.compose.ui.graphics.Shadow(
                        color = Color.Black.copy(alpha = 0.7f),
                        offset = Offset(0f, 1f * scale),
                        blurRadius = 2f * scale,
                    ),
                )
                // Mixed-size: the temperature runs at DOMINANT_TEMP_LABEL_SP, the clock digits at
                // DOMINANT_TIME_LABEL_SP, and the station id plus the `@`/am-pm punctuation at the
                // smaller DOMINANT_STATION_LABEL_SP (the base dominantStyle). One AnnotatedString so
                // Compose lays the spans on a shared baseline.
                val annotated = buildAnnotatedString {
                    dominantLabel.segments.forEach { segment ->
                        when (segment.part) {
                            DominantStationLabel.Part.TEMPERATURE ->
                                withStyle(SpanStyle(fontSize = (DOMINANT_TEMP_LABEL_SP * scale * fontScale).sp)) {
                                    append(segment.text)
                                }
                            DominantStationLabel.Part.TIME ->
                                withStyle(SpanStyle(fontSize = (DOMINANT_TIME_LABEL_SP * scale * fontScale).sp)) {
                                    append(segment.text)
                                }
                            DominantStationLabel.Part.STATION,
                            DominantStationLabel.Part.AT,
                            DominantStationLabel.Part.AMPM,
                            DominantStationLabel.Part.SOURCE_PREFIX -> append(segment.text)
                        }
                    }
                }
                return textMeasurer.measure(annotated, dominantStyle)
            }
            val dominantPlot = GraphLabelArea.rect(w, graphBottom)
            val dominantPadPx = 2f * scale
            val scaled =
                DominantStationLabel.placeWithFontFallback(
                    text = dominantText,
                    spanHours = dominantSpanHours,
                    plot = dominantPlot,
                    drawnBounds = drawnLabels.map { GraphRect(it.left, it.top, it.right, it.bottom) },
                    curveYsAt = ::visibleCurveYsAt,
                    metricsForScale = { fontScale ->
                        val measured = measureDominant(fontScale)
                        GraphEmptySpaceFinder.Metrics(
                            width = measured.size.width.toFloat(),
                            ascent = -measured.size.height.toFloat(),
                            descent = 0f,
                        )
                    },
                    padPx = dominantPadPx,
                    vetoBounds = labelVeto,
                    nowIndicatorVisible = nowInWindow,
                )
            if (scaled != null) {
                val placement = scaled.placement
                dominantPlacedBox = placement.box
                dominantFontScale = scaled.fontScale
                val measured = measureDominant(scaled.fontScale)
                val topLeft = Offset(placement.box.left, placement.box.top)
                drawText(measured, topLeft = topLeft)
                drawnLabels.add(Rect(topLeft, Size(measured.size.width.toFloat(), measured.size.height.toFloat())))
                dominantReason = "drawn"
            } else {
                dominantReason = "no_empty_band"
            }
        }
        val dominantHistoryUrl = if (dominantPlacedBox != null) {
            StationHistoryUrl.forContribution(dominantContribution)
        } else {
            null
        }
        if (dominantPlacedBox != null && dominantHistoryUrl != null) {
            dominantStationTarget.set(
                Rect(
                    dominantPlacedBox.left,
                    dominantPlacedBox.top,
                    dominantPlacedBox.right,
                    dominantPlacedBox.bottom,
                ),
                dominantHistoryUrl,
            )
        } else {
            dominantStationTarget.clear()
        }
        onDominantStationPlaced?.invoke(dominantPlacedBox, dominantHistoryUrl)

        // TEMP DIAGNOSTIC: why is the dominant-station label absent? Mirrors the GapLabelDiag/
        // GhostLabelDiag pattern — fires once per change so it doesn't spam the console/autostart log
        // on every recomposition. Keep; these graph-label bugs recur.
        run {
            val key =
                listOf(
                    dominantReason,
                    dominantText,
                    dominantSpanHours,
                    dominantContribution?.stationId,
                    dominantContribution?.rawTemp,
                    w,
                    h,
                    drawnLabels.size,
                    dominantPlacedBox?.left?.roundToInt(),
                    dominantPlacedBox?.right?.roundToInt(),
                    dominantPlacedBox?.top?.roundToInt(),
                    dominantPlacedBox?.bottom?.roundToInt(),
                ).joinToString("|")
            if (key != lastDominantDiagKey.value) {
                lastDominantDiagKey.value = key
                Log.i(
                    "DominantStationDiag",
                    "reason=${dominantReason ?: "unknown"} spanH=$dominantSpanHours maxSpanH=${DominantStationLabel.MAX_HOURS_SPAN} " +
                        "contribution=${dominantContribution?.let { "${it.stationId} raw=${it.rawTemp} synthetic=${it.isSynthetic}" } ?: "null"} " +
                        "text=${dominantText ?: "null"} fontScale=$dominantFontScale drawnBounds=${drawnLabels.size} " +
                        "plotW=${w.roundToInt()} plotH=${(graphBottom - top).roundToInt()}" +
                        (dominantPlacedBox?.let {
                            " boxLeft=${it.left.roundToInt()} boxRight=${it.right.roundToInt()} " +
                                "boxW=${it.width.roundToInt()} boxTop=${it.top.roundToInt()} boxBottom=${it.bottom.roundToInt()}"
                        } ?: ""),
                )
            }
        }

        // Ghost-line label: the expected temperature (forecast + delta) to one decimal, snapped to an
        // hour mark on the right half so it reads against the footer hour labels ("at 6 PM → 69.4°").
        // Drawn only in the narrow view and only where there's free space. Gate, selection, and
        // placement are shared with Android (GhostLineLabel); styled ghost-like (faint italic white).
        if (transitionX != null && ForecastDeltaLine.drawsGhost(appliedDelta) &&
            com.weatherwidget.shared.graph.GhostLineGate.shouldProcess(
                fetchDotX = transitionX,
                graphWidthPx = w,
                spanHours = ghostSpanHours,
                nowIndicatorVisible = nowInWindow,
                hoursFromNowToWindowStart = hoursFromNowToWindowStart,
            )
        ) {
            // Same width + spacing as the footer strip's own call, so ghost labels land on the very
            // hour marks the footer draws (hasHourLabel below aligns "→ 69.4°" to them).
            val labeledIndices = DesktopGraphUtils
                .footerLabels(points, windowStart, totalSpanHours, ZoneId.systemDefault(), w, footerMinLabelSpacingPx(footer, textMeasurer, scale))
                .map { it.index }.toSet()
            val ghostCandidates = points.indices.mapNotNull { i ->
                val coord = expectedCoords[i]
                if (coord.x <= transitionX) return@mapNotNull null
                val expectedTemp = forecastTemps[i] + ghostDelta
                if (!expectedTemp.isFinite()) return@mapNotNull null
                val displayTemp = if (useCelsius) com.weatherwidget.shared.util.TempUtils.fahrenheitToCelsius(expectedTemp) else expectedTemp
                GhostLineLabel.Candidate(
                    x = coord.x,
                    ghostY = coord.y,
                    expectedTemp = displayTemp,
                    hasHourLabel = i in labeledIndices,
                )
            }
            if (ghostCandidates.isNotEmpty()) {
                val ghostStyle = TextStyle(
                    fontSize = (TEMP_VALUE_LABEL_SP * GHOST_LINE_LABEL_SIZE_SCALE * scale).sp,
                    color = Color.White.copy(alpha = GHOST_LINE_LABEL_ALPHA),
                    fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                )
                val sampleHeight = textMeasurer.measure(GhostLineLabel.format(ghostCandidates.first().expectedTemp), ghostStyle).size.height.toFloat()
                val maxWidth = ghostCandidates.maxOf { textMeasurer.measure(GhostLineLabel.format(it.expectedTemp), ghostStyle).size.width.toFloat() }
                val metrics = GhostLineLabel.Metrics(width = maxWidth, ascent = -sampleHeight, descent = 0f)
                val placements = GhostLineLabel.placeAll(
                    candidates = ghostCandidates,
                    spanHours = ghostSpanHours,
                    plot = GraphLabelArea.rect(w, graphBottom),
                    ghostLineStartX = transitionX,
                    drawnBounds = drawnLabels.map { GraphRect(it.left, it.top, it.right, it.bottom) },
                    curveYAt = { x -> getCurveYAtX(x) },
                    metrics = metrics,
                    padPx = 4f * scale,
                    gapPx = 2.5f * scale,
                )
                // Permanent diagnostic mirroring Android's TempGraphRenderer "GhostLineLabel" Log.v:
                // every future-hour candidate (x@temp, * = has footer label) and which got a label, so
                // a "missing 8pm marker" can be traced to placement (curve clearance / obstacle) vs
                // eligibility. Deduped per change like GapLabelDiag. These graph-label bugs recur — keep.
                run {
                    val placedXs = placements.map { it.centerX.roundToInt() }.toSet()
                    val key = ghostCandidates.joinToString { "${it.x.roundToInt()}" } + "->" + placedXs.joinToString()
                    if (key != lastGhostLabelDiagKey.value) {
                        lastGhostLabelDiagKey.value = key
                        val cand = ghostCandidates.joinToString { "${it.x.roundToInt()}@${GhostLineLabel.format(it.expectedTemp)}${if (it.hasHourLabel) "*" else ""}" }
                        val placed = placements.sortedBy { it.centerX }.joinToString { "${it.centerX.roundToInt()}=${it.text}" }
                        Log.i("GhostLabelDiag", "spanH=$ghostSpanHours startX=${transitionX.roundToInt()} candidates=[$cand] -> placed=${placements.size}: [$placed]")
                    }
                }
                for (placement in placements) {
                    val layout = textMeasurer.measure(placement.text, ghostStyle)
                    val topLeft = Offset(placement.box.left, placement.box.top)
                    drawShadowedText(textMeasurer, layout, topLeft, scale)
                    drawnLabels.add(Rect(topLeft, Size(layout.size.width.toFloat(), layout.size.height.toFloat())))
                }
            }
        }

        // "Actual temperature data from X": borrowed-actuals context, mirroring the cloud graph's
        // source label. Lowest priority — placed after every other free-floating label, so it is
        // dropped whenever nothing clear is left. English hardcoded, matching the cloud graph.
        // Only shown when the visible window actually contains observed data; future-only views
        // (no actual line points) suppress the annotation.
        val displaySource = WeatherSource.fromDisplaySource(displaySourceId)
        val actualsProviderId = ActualsProviderResolver.providerIdFor(displaySource)
        if (ActualsProviderResolver.showsBorrowedLabel(displaySource, drawsActuals = actualLinePoints.isNotEmpty())) {
            val provider = WeatherSource.fromId(actualsProviderId)
            val actualsSourceLabel = DominantStationLabel.formatActualsSourceLabel(
                localizedPattern = "Actual temperature data from %1\$s",
                providerName = provider.displayName,
            )
            if (actualsSourceLabel != null && (windowEnd - windowStart) / 3_600_000L <= DominantStationLabel.MAX_HOURS_SPAN) {
                val actualsSourceBaseStyle = TextStyle(
                    fontSize = (DOMINANT_STATION_LABEL_SP * scale).sp,
                    color = COLOR_ACTUAL,
                    shadow = androidx.compose.ui.graphics.Shadow(
                        color = Color.Black.copy(alpha = 0.7f),
                        offset = Offset(0f, 1f * scale),
                        blurRadius = 2f * scale,
                    ),
                )
                fun measureActuals(
                    segments: List<DominantStationLabel.Segment>,
                    fontScale: Float,
                ): TextLayoutResult =
                    textMeasurer.measure(
                        buildAnnotatedString {
                            segments.forEach { segment ->
                                when (segment.part) {
                                    DominantStationLabel.Part.SOURCE_PREFIX ->
                                        withStyle(SpanStyle(fontSize = (ACTUALS_SOURCE_PREFIX_LABEL_SP * scale * fontScale).sp)) {
                                            append(segment.text)
                                        }
                                    else -> append(segment.text)
                                }
                            }
                        },
                        actualsSourceBaseStyle.copy(fontSize = (DOMINANT_STATION_LABEL_SP * scale * fontScale).sp),
                    )
                // Desktop's header is a row above the canvas, so the label may use the canvas top;
                // it shrinks, then wraps onto two lines, else it is omitted (shared placeWrapped).
                val actualsSourcePlot = GraphLabelArea.rect(w, graphBottom)
                val actualsSourcePlaced =
                    DominantStationLabel.placeWrapped(
                        label = actualsSourceLabel,
                        spanHours = (windowEnd - windowStart) / 3_600_000L,
                        plot = actualsSourcePlot,
                        drawnBounds = drawnLabels.map { GraphRect(it.left, it.top, it.right, it.bottom) },
                        curveYsAt = ::visibleCurveYsAt,
                        measureLine = { segments, fontScale ->
                            val measured = measureActuals(segments, fontScale)
                            GraphEmptySpaceFinder.Metrics(
                                width = measured.size.width.toFloat(),
                                ascent = -measured.size.height.toFloat(),
                                descent = 0f,
                            )
                        },
                        padPx = 2f * scale,
                        vetoBounds = labelVeto,
                    )
                if (actualsSourcePlaced != null) {
                    actualsSourcePlaced.lines.forEach { line ->
                        drawText(
                            measureActuals(line.segments, actualsSourcePlaced.fontScale),
                            topLeft = Offset(line.left, line.top),
                        )
                    }
                    val box = actualsSourcePlaced.placement.box
                    drawnLabels.add(Rect(box.left, box.top, box.right, box.bottom))
                }
            }
        }

        // Tiny `— Dew point` legend on tall/normal windows when the dew-point curve enters the plot
        // (`plans/261227-hourly-dew-point-legend.md`). Placed last via shared DewPointLegend.
        if (!dewPointSeries.isEmpty) {
            val dewLegendStyle = TextStyle(
                fontSize = (com.weatherwidget.shared.graph.DewPointLegend.FONT_SIZE_SP * scale).sp,
                color = Color(com.weatherwidget.shared.graph.DewPointSeries.LINE_ARGB)
                    .copy(alpha = com.weatherwidget.shared.graph.DewPointLegend.ALPHA),
                shadow = androidx.compose.ui.graphics.Shadow(
                    color = Color.Black.copy(alpha = 0.7f),
                    offset = Offset(0f, 1f * scale),
                    blurRadius = 2f * scale,
                ),
            )
            val dewLegendMeasured = textMeasurer.measure("Dew point", dewLegendStyle)
            val dewLegendPlaced = com.weatherwidget.shared.graph.DewPointLegend.place(
                text = "Dew point",
                series = dewPointSeries,
                plotHeightDp = (graphBottom - top) / density,
                windowStartMs = dataStart,
                windowEndMs = dataEnd,
                minTemp = minTemp,
                maxTemp = maxTemp,
                plot = GraphLabelArea.rect(w, graphBottom),
                drawnBounds = drawnLabels.map { GraphRect(it.left, it.top, it.right, it.bottom) },
                curveYsAt = { x ->
                    val baseYs = visibleCurveYsAt(x)
                    val dewY = dewGeometry.msAtX(x)
                        ?.let { com.weatherwidget.shared.graph.DewPointSeries.pointAt(dewPointSeries, it) }
                        ?.let { yAt(it.dewPointF) }
                        ?.takeIf { it in top..graphBottom }
                    if (dewY != null) baseYs + dewY else baseYs
                },
                textMetrics = GraphEmptySpaceFinder.Metrics(
                    width = dewLegendMeasured.size.width.toFloat(),
                    ascent = -dewLegendMeasured.size.height.toFloat(),
                    descent = 0f,
                ),
                swatchWidthPx = com.weatherwidget.shared.graph.DewPointLegend.SWATCH_WIDTH_DP.dp.toPx() * scale,
                swatchGapPx = com.weatherwidget.shared.graph.DewPointLegend.SWATCH_GAP_DP.dp.toPx() * scale,
                padPx = com.weatherwidget.shared.graph.DewPointLegend.PAD_DP.dp.toPx() * scale,
                vetoBounds = labelVeto,
            )
            if (dewLegendPlaced != null) {
                drawLine(
                    color = Color(com.weatherwidget.shared.graph.DewPointSeries.LINE_ARGB)
                        .copy(alpha = com.weatherwidget.shared.graph.DewPointLegend.ALPHA),
                    start = Offset(dewLegendPlaced.swatchStartX, dewLegendPlaced.swatchY),
                    end = Offset(dewLegendPlaced.swatchEndX, dewLegendPlaced.swatchY),
                    strokeWidth = com.weatherwidget.shared.graph.DewPointLegend.SWATCH_STROKE_DP.dp.toPx() * scale,
                    cap = StrokeCap.Round,
                )
                drawText(
                    dewLegendMeasured,
                    topLeft = Offset(dewLegendPlaced.textLeftX, dewLegendPlaced.textTopY),
                )
                val box = dewLegendPlaced.box
                drawnLabels.add(Rect(box.left, box.top, box.right, box.bottom))
            }
        }

        // Mid-window temperature: the value on the drawn line at the horizontal centre of the plot,
        // where the left/right high-low labels leave room. Best effort: skipped on any collision.
        // Only when the engine placed nothing but far-left/far-right labels (shared gate): any
        // interior label already describes the middle, and the mid label would duplicate it.
        val placedIndices = placements.map { it.index }
        val midHiddenReason = MidWindowTempLabelGate.hiddenReason(placedIndices, hourDataList.lastIndex)
        if (midHiddenReason != null) {
            Log.v("MidTempLabel", "hidden reason=$midHiddenReason placed=$placedIndices lastIndex=${hourDataList.lastIndex}")
        }
        if (points.size >= 2 && MidWindowTempLabelGate.shouldShow(placedIndices, hourDataList.lastIndex)) {
            val midX = w / 2f
            val midMs = dataStart + ((midX - dragResidualPx) / w * dataSpan).toLong()
            fun lerpAt(t: Long, ts: List<Long>, vs: List<Float>): Float? {
                val j = ts.indexOfFirst { it >= t }
                if (j <= 0) return null
                val span = (ts[j] - ts[j - 1]).coerceAtLeast(1L)
                return vs[j - 1] + (vs[j] - vs[j - 1]) * ((t - ts[j - 1]).toFloat() / span)
            }
            val actualPts = actualLinePoints.filter { it.actualTemp != null }
            val actualTimes = actualPts.map { it.timeMs }
            val actualTemps = actualPts.map { it.actualTemp!! }
            val forecastTimes = points.map { it.dateTime }
            fun tempAtMs(t: Long): Float? =
                lerpAt(t, actualTimes, actualTemps)
                    ?: lerpAt(t, forecastTimes, forecastTemps)?.let { f ->
                        if (transitionMs != null && t > transitionMs) f + ghostDelta else f
                    }
            fun msAtX(x: Float): Long = dataStart + ((x - dragResidualPx) / w * dataSpan).toLong()
            // Height follows the label's own value (actual line, or the delta-shifted fill edge), not the
            // forecast curve: anchored to the forecast curve, a 76.0 sat 8° low and dodged the 75.9 now-temp
            // label it really collides with (Silurian 2026-11-05).
            fun lineYAtX(x: Float): Float? = tempAtMs(msAtX(x))?.takeIf { it.isFinite() }?.let { yAt(it) }
            val midTemp = tempAtMs(midMs)
            if (midTemp != null && midTemp.isFinite()) {
                val shown = if (useCelsius) com.weatherwidget.shared.util.TempUtils.fahrenheitToCelsius(midTemp) else midTemp
                val midLayout = textMeasurer.measure(
                    GhostLineLabel.format(shown),
                    TextStyle(fontSize = (TEMP_VALUE_LABEL_SP * scale).sp, color = Color.White.copy(alpha = 0.85f)),
                )
                val lw = midLayout.size.width.toFloat()
                val lh = midLayout.size.height.toFloat()
                val midY = yAt(midTemp)
                val curveTop = listOfNotNull(lineYAtX(midX - lw / 2f), midY, lineYAtX(midX + lw / 2f)).min()
                val rect = Rect(Offset(midX - lw / 2f, curveTop - 4f * scale - lh), Size(lw, lh))
                val inPlot = rect.top >= 0f && rect.left >= 0f && rect.right <= w
                if (inPlot && drawnLabels.none { it.overlaps(rect.inflate(2f * scale)) }) {
                    drawShadowedText(textMeasurer, midLayout, rect.topLeft, scale)
                    drawnLabels.add(rect)
                }
            }
        }

        // NOW label drawn last (on top), collision-aware against the placed labels (shared helper).
        if (now in windowStart..windowEnd) {
            drawNowLabel(markerX, top, graphHeight, scale, textMeasurer, drawnLabels)
        }
    }
    }

    // Siblings of the Canvas, never inside it: the popups read the hover state, the Canvas must not.
    // The cards and newest-station attribution are built from the same `observations` the blend above consumed.
    val weatherSource = WeatherSource.fromId(displaySourceId)
    val currentDewPoint = remember(dewPointSeries, currentObservedAt, now) {
        com.weatherwidget.shared.graph.DewPointSeries.pointAt(dewPointSeries, currentObservedAt ?: now)
    }
    NowDotStationsPopup(
        hovered = hoverTarget,
        cards = nowDotStationCards(
            breakdowns = actualSeries.blendBreakdowns,
            observations = observations,
            source = weatherSource,
        ),
        target = nowDotTarget,
        scale = scale,
        nowMs = now,
        useCelsius = useCelsius,
        currentDewPoint = currentDewPoint,
    )
    DewPointHoverPill(
        pointer = dewHoverState,
        hovered = hoverTarget,
        series = dewPointSeries,
        geometry = dewGeometry,
        scale = scale,
        useCelsius = useCelsius,
        zoneId = zoneId,
    )
    FetchDotAgePopup(
        hovered = hoverTarget,
        target = fetchDotAgeTarget,
        observations = observations,
        source = weatherSource,
        scale = scale,
        nowMs = now,
        zoneId = zoneId,
        dominantContribution = actualSeries.latestDominantContribution?.contribution,
        fetchSchedule = fetchSchedule,
        liveClock = liveHoverClock,
    )
    ForecastDeltaPopup(
        hovered = hoverTarget,
        target = forecastDeltaTarget,
        source = weatherSource,
        scale = scale,
        useCelsius = useCelsius,
        zoneId = zoneId,
    )
    }
}

private fun formatHourLabel(hour: Int): String = DesktopGraphUtils.formatHourLabel(hour)

private const val MIN_PRECIP_TICK_SIGNAL = 0.5f

private fun DrawScope.drawCloudAndPrecipOverlays(
    points: List<HourlyForecast>,
    scale: Float,
    bandBottom: Float,
    xAt: (Int) -> Float,
) {
    if (points.isEmpty()) return
    val cloudHeight = bandBottom.coerceAtLeast(0f)
    val stepWidth = if (points.size > 1) size.width / (points.size - 1) else size.width
    points.forEachIndexed { i, p ->
        val left = (xAt(i) - stepWidth / 2f).coerceAtLeast(0f)
        val right = (xAt(i) + stepWidth / 2f).coerceAtMost(size.width)
        p.cloudCover?.let { cover ->
            val alpha = (cover.coerceIn(0, 100) / 100f) * 0.22f
            drawRect(
                color = Color(0xFFB8C7D9).copy(alpha = alpha),
                topLeft = Offset(left, 0f),
                size = Size((right - left).coerceAtLeast(1f), cloudHeight),
            )
        }
        val precipSignal = maxOf(
            p.precipProbability?.toFloat()?.div(100f) ?: 0f,
            p.precipAmountMm?.let { (it / 6f).coerceIn(0f, 1f) } ?: 0f,
        )
        // Below 50% the tick is noise: NWS files dry hours at 1-2%, which drew a row of floor-height
        // dots under the curve. Rain chance has its own graph; this only flags likely rain.
        if (precipSignal >= MIN_PRECIP_TICK_SIGNAL) {
            val barHeight = (precipSignal * 18f * scale).coerceAtLeast(2f * scale)
            drawLine(
                color = Color(0xFF4FC3F7).copy(alpha = 0.35f + 0.45f * precipSignal),
                start = Offset(xAt(i), bandBottom - barHeight),
                end = Offset(xAt(i), bandBottom),
                strokeWidth = 2.5f * scale,
                cap = StrokeCap.Round,
            )
        }
    }
}

private fun computeTangents(coords: List<Offset>): List<Offset> = DesktopGraphUtils.computeTangents(coords)

private fun buildCurve(coords: List<Offset>): Path = DesktopGraphUtils.buildCurve(coords)

private fun buildMonotoneDewPath(coords: List<Offset>): Path = Path().apply {
    if (coords.isEmpty()) return@apply
    moveTo(coords[0].x, coords[0].y)
    for (seg in com.weatherwidget.shared.graph.DewPointSeries.monotoneCubics(coords.map { it.x to it.y })) {
        cubicTo(seg.cp1x, seg.cp1y, seg.cp2x, seg.cp2y, seg.x1, seg.y1)
    }
}

/** Fill under the expected curve: the neutral forecast colour fading out downward (was a temperature gradient). */
private fun DrawScope.drawFill(coords: List<Offset>, graphBottom: Float) {
    val fill = Path().apply {
        if (coords.isNotEmpty()) {
            addPath(buildCurve(coords))
            lineTo(coords.last().x, graphBottom)
            lineTo(coords.first().x, graphBottom)
            close()
        }
    }
    val color = Color(com.weatherwidget.shared.util.WeatherColors.FORECAST_NEUTRAL)
    drawPath(
        fill,
        brush = Brush.verticalGradient(
            colorStops = arrayOf(0f to color.copy(alpha = 0.40f), 1f to color.copy(alpha = 0f)),
            startY = 0f,
            endY = graphBottom,
        ),
    )
}

private fun DrawScope.drawActualLine(coords: List<Offset>, scale: Float) {
    drawPath(
        buildCurve(coords),
        color = COLOR_ACTUAL,
        style = Stroke(width = 1.5f * scale, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
}

private fun List<HourlyForecast>.indexOfByClosestTime(targetTime: Long): Int = DesktopGraphUtils.run { indexOfByClosestTime(targetTime) }

private class DewPointPlotGeometry {
    var widthPx: Float = 0f
    var topPx: Float = 0f
    var bottomPx: Float = 0f
    var minTemp: Float = 0f
    var tempRange: Float = 1f
    var dataStartMs: Long = 0L
    var dataSpanMs: Long = 1L
    var dragResidualPx: Float = 0f

    fun update(
        widthPx: Float,
        topPx: Float,
        bottomPx: Float,
        minTemp: Float,
        tempRange: Float,
        dataStartMs: Long,
        dataSpanMs: Long,
        dragResidualPx: Float,
    ) {
        this.widthPx = widthPx
        this.topPx = topPx
        this.bottomPx = bottomPx
        this.minTemp = minTemp
        this.tempRange = tempRange.coerceAtLeast(0.01f)
        this.dataStartMs = dataStartMs
        this.dataSpanMs = dataSpanMs.coerceAtLeast(1L)
        this.dragResidualPx = dragResidualPx
    }

    fun msAtX(x: Float): Long? {
        if (widthPx <= 0f) return null
        return dataStartMs + (((x - dragResidualPx) / widthPx) * dataSpanMs).toLong()
    }

    fun yAt(tempF: Float): Float {
        val graphHeight = (bottomPx - topPx).coerceAtLeast(1f)
        return topPx + graphHeight * (1f - (tempF - minTemp) / tempRange)
    }
}

@Composable
private fun DewPointHoverPill(
    pointer: MutableState<Offset?>,
    hovered: MutableState<TemperatureGraphHover>,
    series: com.weatherwidget.shared.graph.DewPointSeries.Series,
    geometry: DewPointPlotGeometry,
    scale: Float,
    useCelsius: Boolean,
    zoneId: ZoneId,
) {
    if (hovered.value != TemperatureGraphHover.NONE || series.isEmpty) return
    val pos = pointer.value ?: return
    if (pos.y < geometry.topPx || pos.y > geometry.bottomPx) return
    val ms = geometry.msAtX(pos.x) ?: return
    val pt = com.weatherwidget.shared.graph.DewPointSeries.pointAt(series, ms) ?: return
    val dewY = geometry.yAt(pt.dewPointF)
    val slopPx = with(LocalDensity.current) { (18f * scale).dp.toPx() }
    if (kotlin.math.abs(pos.y - dewY) > slopPx) return

    val label = com.weatherwidget.shared.graph.DewPointMath.formatHoverPill(
        tempF = pt.tempF,
        dewPointF = pt.dewPointF,
        timeMs = ms,
        useCelsius = useCelsius,
        use24HourClock = com.weatherwidget.shared.util.DailyRainLabels.localeUses24HourClock(),
        zoneId = zoneId,
    )
    Box(modifier = Modifier.fillMaxSize()) {
        androidx.compose.material3.Text(
            text = label,
            color = Color(com.weatherwidget.shared.graph.DewPointSeries.LINE_ARGB),
            fontSize = (11f * scale).sp,
            modifier = Modifier
                .align(androidx.compose.ui.Alignment.BottomEnd)
                .padding(end = (8f * scale).dp, bottom = (26f * scale).dp)
                .background(Color(0xDD1C1C1E), androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                .padding(horizontal = (6f * scale).dp, vertical = (2f * scale).dp),
        )
    }
}
