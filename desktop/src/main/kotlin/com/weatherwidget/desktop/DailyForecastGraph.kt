package com.weatherwidget.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.weatherwidget.shared.daily.DailyAxisRange
import com.weatherwidget.shared.graph.DailyRainLabelLayout
import com.weatherwidget.shared.graph.DailyRainLabelPlanner
import com.weatherwidget.shared.graph.DualHighLabel
import com.weatherwidget.shared.graph.AdaptiveBarStrokes
import com.weatherwidget.shared.graph.DailyBarWidths
import com.weatherwidget.shared.graph.TodayColumnHighlight
import com.weatherwidget.shared.graph.TodayThermostat
import com.weatherwidget.shared.graph.TodayColumnOverlayBlocks
import com.weatherwidget.shared.graph.TodayColumnOverlayPlanner
import com.weatherwidget.shared.graph.TodayColumnOverlayStyle
import com.weatherwidget.shared.graph.WeightedColumnLayout
import com.weatherwidget.shared.actuals.TodayColumnOverlayContent
import com.weatherwidget.shared.util.DayClickResolver
import com.weatherwidget.shared.graph.DailyBottomStack
import com.weatherwidget.shared.graph.DailyDateSubLabel
import com.weatherwidget.shared.graph.DailyTopStack
import com.weatherwidget.shared.util.Log
import kotlin.math.roundToInt

private const val TAG = "DailyForecastGraph"

private val COLOR_FORECAST_RAINY = Color(com.weatherwidget.shared.util.WeatherColors.FORECAST_RAINY)
private val COLOR_OBSERVED = Color(com.weatherwidget.shared.util.WeatherColors.OBSERVED)
private val COLOR_MERCURY = Color(com.weatherwidget.shared.util.WeatherColors.MERCURY)
private val COLOR_LABEL_GRAY = Color(0xFFAAAAAA)
private val COLOR_GAP_FALLBACK = Color(com.weatherwidget.shared.util.WeatherColors.CLIMATE_NORMAL_GREEN)

/** Base size of the desktop daily high temperature labels (+30%); see the `DESKTOP_TEMP_LABEL_BASE_SP * scale` call sites. */
private const val DESKTOP_TEMP_LABEL_BASE_SP = 14f

/** Base size of the desktop daily low temperature labels (+30%); see the `DESKTOP_LOW_TEMP_LABEL_BASE_SP * scale` call sites. */
private const val DESKTOP_LOW_TEMP_LABEL_BASE_SP = 14f
private const val DAY_LABEL_BOTTOM_MARGIN = 1f
private const val PLATFORM = "desktop"
/** Day-rain base size (sp); the night label's base is the low-temp size. */
private const val DESKTOP_RAIN_LABEL_BASE_SP = 11.7f

/** Measures with [rainLabelStyle]; checked against Android by DailyRainLabelHostContract. */
internal fun desktopRainLabelHost(textMeasurer: TextMeasurer, scale: Float): DailyRainLabelLayout.Host =
    object : DailyRainLabelLayout.Host {
        override fun measure(text: String, kind: DailyRainLabelLayout.Kind, fontScale: Float): DailyRainLabelLayout.TextSize {
            val layout = textMeasurer.measure(text, rainLabelStyle(kind, fontScale, scale))
            return DailyRainLabelLayout.TextSize(
                width = layout.size.width.toFloat(),
                height = layout.size.height.toFloat(),
                baseline = layout.firstBaseline,
            )
        }

        /** Raster ink of the label, grown by half the outline stroke rain labels are drawn with. */
        override fun ink(text: String, kind: DailyRainLabelLayout.Kind, fontScale: Float): DailyRainLabelPlanner.Box? {
            val layout = textMeasurer.measure(text, rainLabelStyle(kind, fontScale, scale))
            val grow = layout.layoutInput.style.fontSize.value * OUTLINE_STROKE_FRACTION / 2f
            return layout.inkBox()?.let { DailyRainLabelPlanner.Box(it.left - grow, it.top - grow, it.right + grow, it.bottom + grow) }
        }

        /** Raster row bands of the label, grown by half its outline stroke. */
        override fun inkBands(text: String, kind: DailyRainLabelLayout.Kind, fontScale: Float): List<DailyRainLabelPlanner.Box>? {
            val layout = textMeasurer.measure(text, rainLabelStyle(kind, fontScale, scale))
            val grow = layout.layoutInput.style.fontSize.value * OUTLINE_STROKE_FRACTION / 2f
            return layout.inkBands(com.weatherwidget.shared.graph.InkScan.NIGHT_OBSTACLE_BAND_PX)
                .map { DailyRainLabelPlanner.Box(it.left - grow, it.top - grow, it.right + grow, it.bottom + grow) }
                .ifEmpty { null }
        }
    }

/** Rain label style at the shared runner's [fontScale] over the kind's base size. */
private fun rainLabelStyle(kind: DailyRainLabelLayout.Kind, fontScale: Float, scale: Float, radar: Boolean = false): TextStyle {
    val base = if (kind == DailyRainLabelLayout.Kind.NIGHT) DESKTOP_LOW_TEMP_LABEL_BASE_SP else DESKTOP_RAIN_LABEL_BASE_SP
    // What radar saw reads in its own muted blue, never as a gauge amount or a forecast (RadarRain).
    val color = if (radar) androidx.compose.ui.graphics.Color(com.weatherwidget.shared.radar.RadarRain.LABEL_ARGB) else COLOR_FORECAST_RAINY
    return TextStyle(fontSize = (base * scale * fontScale).sp, color = color)
}

@Composable
fun DailyForecastGraph(
    state: DesktopDailyViewState,
    modifier: Modifier = Modifier,
    scale: Float = 1f,
    onDayClick: (java.time.LocalDate, DayClickResolver.DayTapZone) -> Unit = { _, _ -> },
    useCelsius: Boolean,
    /** Header row's bottom edge relative to this canvas's top (negative: it sits above), and its height. */
    headerBottomPx: Float = 0f,
    headerHeightPx: Float = 0f,
) {
    // A future provider forecast prints whole degrees (shared DailyColumn.printsWholeDegrees).
    val formatTemp = { v: Float?, day: DesktopDailyDay -> formatDayTemp(v, day, useCelsius) }
    val textMeasurer = rememberTextMeasurer()
    // Zones the Today overlay used on the previous draw, feeding the planner's hysteresis so label
    // jitter cannot migrate a block between zones between frames. A plain remembered map (not
    // mutableStateOf) on purpose: it is written during draw and must not trigger recomposition.
    val overlayZoneMemo = remember { mutableMapOf<String, TodayColumnOverlayPlanner.Zone>() }
    val displayDays = state.days
    // Use the pre-resolved, cloud-gated icon NAME (matches Android) rather than re-resolving the raw
    // condition here (which would ignore the noon cloud % and the daily partly-cloudy floor).
    val painters = displayDays.map { painterResource("drawable/${it.iconName}.xml") }

    if (displayDays.isEmpty()) return

    // A 1x1 surface the measuring pass draws onto: it lays the labels out exactly as drawn, so the
    // shared DailyTopStack solves the graph top from real extents. Never shown.
    val measureCanvas = remember { androidx.compose.ui.graphics.Canvas(androidx.compose.ui.graphics.ImageBitmap(1, 1)) }
    val measureScope = remember { androidx.compose.ui.graphics.drawscope.CanvasDrawScope() }
    // Graph top of the last real draw, so taps resolve the same geometry.
    val drawnGraphTop = remember { floatArrayOf(Float.NaN) }

    /**
     * Draws the graph with its bars starting at [graphTopOverride] (null = provisional) and every top
     * label held below [labelCeiling]. With [measureOnly] it stops before the Today overlay, whose
     * hysteresis memo must only see real draws.
     */
    fun androidx.compose.ui.graphics.drawscope.DrawScope.drawGraph(
        graphTopOverride: Float?,
        labelCeiling: Float,
        measureOnly: Boolean,
    ): DailyDrawPass {
        // Shared with Android, no padding: the hottest bar reaches the graph top, the coldest its bottom.
        val axis = DailyAxisRange.of(displayDays.flatMap(::axisTemps))
        val minTemp = axis.min
        val range = axis.range
        val todayColumnIndex = displayDays.indexOfFirst { it.isToday }.takeIf { it >= 0 }
        val columns =
            WeightedColumnLayout.resolve(
                totalWidth = size.width,
                columnCount = displayDays.size,
                todayColumnIndex = todayColumnIndex,
                widenToday = state.largeTodayOverlayEnabled,
            )
        val dayWidth = columns.normalWidth
        val iconSize = (30.dp.toPx() * scale).coerceAtMost(dayWidth * 0.6f)
        // Top: tiny reserve — the hottest bar runs to the top, and its high/rain labels ride up a
        // little past the canvas top into the header row (by design; the Canvas isn't clipped, so
        // the overflow paints over the header). Bottom: the shared DailyBottomStack reserves exactly the
        // icon + low label + day name under the coldest bar.
        val bottomStack = desktopBottomStack(
            canvasHeight = size.height,
            dayWidth = dayWidth,
            iconSize = iconSize,
            scale = scale,
            density = density,
            measureLowLabelHeight = { text, base ->
                textMeasurer.measure(text, TextStyle(fontSize = tempFontSize(text, base).sp)).size.height.toFloat()
            },
            measureDayLabelHeight = { text, sp ->
                textMeasurer.measure(text, TextStyle(fontSize = sp.sp)).size.height.toFloat()
            },
            measureLowLabelBlankBelow = { text, base ->
                textMeasurer.measure(text, TextStyle(fontSize = tempFontSize(text, base).sp)).blankBelowInk()
            },
            measureDayLabelBlankAbove = { text, sp ->
                textMeasurer.measure(text, TextStyle(fontSize = sp.sp)).blankAboveInk()
            },
            measureDateSubLabelBlankBelow = { text, sp ->
                textMeasurer.measure(text, TextStyle(fontSize = sp.sp)).blankBelowInk()
            },
        )
        // Height of the day-name row plus its bottom margin; rain labels and the Today overlay stop above it.
        val dayLabelBand = size.height - bottomStack.dayLabelTop
        val top = graphTopOverride ?: (2f * scale)
        val bottom = bottomStack.graphBottom
        val graphHeight = (bottom - top).coerceAtLeast(1f)
        Log.v(TAG) {
            val maxDay = displayDays.firstOrNull { d -> axis.max in axisTemps(d) }
            "axisRange canvas=${size.width.roundToInt()}x${size.height.roundToInt()} scale=$scale top=$top " +
                "bottom=${bottom.roundToInt()} stack=${bottomStack.stackHeightPx.roundToInt()} axis=${axis.min}..${axis.max} " +
                "maxDay=${maxDay?.date} solid=${maxDay?.solidHigh} fcst=${maxDay?.forecastHigh} " +
                "ghost=${maxDay?.ghostHigh} snap=${maxDay?.snapshotHigh}"
        }
        // Shared with Android: future single bar, today's triple bar, and past days' thinner triple
        // bar (yesterday's forecast | actual | settled forecast), touching like today's.
        val barWidths = DailyBarWidths.resolve(
            pxPerDp = 1.dp.toPx() * scale,
            dayWidthPx = dayWidth,
            todayWidened = state.largeTodayOverlayEnabled && todayColumnIndex != null,
        )
        val barWidth = barWidths.forecastPx
        val todayBarWidth = barWidths.todayPx
        val todayCenterBarWidth = barWidths.todayCenterPx
        val pastTripleWidth = barWidths.pastPx
        val pastTripleOffset = TodayColumnHighlight.tripleBarSpacing(
            centerBarWidthPx = pastTripleWidth,
            flankBarWidthPx = pastTripleWidth,
            dayWidthPx = dayWidth,
            columnEdgeMarginPx = 2.dp.toPx(),
        )
        // Opt-in "forecast from 24 h ago" left bar on future columns (shared PriorBarSlot, as Android).
        val futurePriorWidth = com.weatherwidget.shared.graph.PriorBarSlot.futureWidthPx(barWidths)
        val futurePriorOffset = com.weatherwidget.shared.graph.PriorBarSlot.futureOffsetPx(
            widths = barWidths,
            dayWidthPx = dayWidth,
            columnEdgeMarginPx = 2.dp.toPx(),
        )
        val compactTodayTripleOffset = TodayColumnHighlight.tripleBarSpacing(
            centerBarWidthPx = todayCenterBarWidth,
            flankBarWidthPx = todayBarWidth,
            dayWidthPx = todayColumnIndex?.let(columns.widths::get) ?: dayWidth,
            columnEdgeMarginPx = 2.dp.toPx(),
        )

        val todayHardObstacles = mutableListOf<TodayColumnOverlayPlanner.Bounds>()
        var todayBarTop = Float.NaN
        var todayBarBottom = Float.NaN
        val todayLeft = todayColumnIndex?.let(columns.lefts::get)
        val todayRight = todayColumnIndex?.let { columns.lefts[it] + columns.widths[it] }
        fun recordTodayObstacle(left: Float, obstacleTop: Float, right: Float, obstacleBottom: Float) {
            val panelLeft = todayLeft ?: return
            val panelRight = todayRight ?: return
            if (left < panelRight && panelLeft < right && obstacleTop < obstacleBottom) {
                todayHardObstacles += TodayColumnOverlayPlanner.Bounds(left, obstacleTop, right, obstacleBottom)
            }
        }

        fun yAt(temp: Float): Float = top + graphHeight * (1f - (temp - minTemp) / range)

        // Each column's icon and low label, obstacles for the night rain labels. Those labels sit
        // between two columns, so they are drawn after the loop, once both neighbours exist.
        val nightLabelObstacles = mutableMapOf<Int, MutableList<DailyRainLabelPlanner.Box>>()
        val lowInks = mutableMapOf<Int, DailyRainLabelPlanner.Box>()
        val dayNameInkTops = mutableMapOf<Int, Float>()
        val deferredNightLabels = mutableListOf<() -> DailyRainLabelLayout.NightInput?>()
        val rainHost = desktopRainLabelHost(textMeasurer, scale)
        fun drawRainLabel(label: DailyRainLabelLayout.Placed) {
            val layout = textMeasurer.measure(label.text, rainLabelStyle(label.kind, label.fontScale, scale, label.radar))
            drawOutlinedText(textMeasurer, layout, Offset(label.left, label.top))
            recordTodayObstacle(label.left, label.top, label.right, label.bottom)
        }

        // Each column's unclamped topmost label, for the DailyTopStack comparison logged after the loop.
        val topHeadroom = mutableListOf<DailyTopStack.ColumnHeadroom>()

        // Pre-measure the date sub-row once so every column shares one flush baseline and the
        // lowest ink in the row sits DAY_LABEL_BOTTOM_MARGIN px above the bottom edge without
        // clipping descenders ("Apr 1", "May 1", "Aug 1", "Sep 1").
        val dateSubLayouts = if (bottomStack.hasDateSubLabel) {
            displayDays.mapIndexed { index, day ->
                val colWidth = columns.widths[index]
                val dateStyle = TextStyle(
                    fontSize = (labelSizeFor(colWidth) * scale * DailyDateSubLabel.TEXT_SIZE_SCALE).sp,
                    color = if (day.isToday) Color.Yellow.copy(alpha = DailyDateSubLabel.TODAY_ALPHA) else Color(DailyDateSubLabel.COLOR_REGULAR_ARGB),
                )
                val maxDateWidth = (colWidth - 4.dp.toPx() * scale).coerceAtLeast(1f)
                val dateLabel = DailyDateSubLabel.formatFitting(day.date, maxDateWidth) { candidate ->
                    textMeasurer.measure(candidate, dateStyle).size.width.toFloat()
                }
                textMeasurer.measure(dateLabel, dateStyle)
            }
        } else {
            emptyList()
        }
        val dateSubRowBlankBelow = dateSubLayouts.minOfOrNull { it.blankBelowInk() } ?: 0f

        displayDays.forEachIndexed { index, day ->
            val columnWidth = columns.widths[index]
            val centerX = columns.centers[index]
            var rawHighTop: Float? = null
            var rawTopmost: Float? = null
            fun noteRawTop(y: Float) { rawTopmost = rawTopmost?.let { minOf(it, y) } ?: y }

            if (day.isToday) {
                // Frosted-glass focal panel behind the three today bars (shared geometry + fill with
                // Android). Drawn first so the bars, bulb, and labels sit on top of it; omitted when
                // Today draws visible morning fog so the ~12% white panel doesn't mask faint mist.
                if (TodayColumnHighlight.shouldDrawPanel(day.fog)) {
                    val panel = TodayColumnHighlight.panelBounds(
                        centerXPx = centerX,
                        tripleBarOffsetPx = compactTodayTripleOffset,
                        flankBarWidthPx = todayBarWidth,
                        dayWidthPx = columnWidth,
                        graphTopPx = top,
                        canvasHeightPx = size.height,
                        dayLabelBandPx = dayLabelBand,
                        horizontalPaddingPx = TodayColumnHighlight.PANEL_HORIZONTAL_PADDING_DP.dp.toPx(),
                        topMarginPx = TodayColumnHighlight.PANEL_TOP_MARGIN_DP.dp.toPx(),
                    )
                    drawRoundRect(
                        color = Color(TodayColumnHighlight.PANEL_FILL_ARGB),
                        topLeft = Offset(panel.left, panel.top),
                        size = Size(panel.width, panel.height),
                        cornerRadius = CornerRadius(TodayColumnHighlight.PANEL_CORNER_RADIUS_DP.dp.toPx()),
                    )
                }

                // Its own icon only, as Android: no snapshot icon → yellow, never today's live icon.
                val snapshotColor = Color(com.weatherwidget.shared.util.WeatherColors.snapshotBarArgb(day.snapshotIconName))

                // Both today bars carry today's cloud-cover ratio (same day); the rain-vs-cloud
                // bottom color follows each bar's own condition (live forecast vs 24h-prior snapshot).
                drawAdaptiveBar(centerX + compactTodayTripleOffset, day.forecastHigh, day.forecastLow, ::yAt, todayBarWidth, day.cloudCoverRatio, day.iconName, day.dayPrecipProbability)
                drawAdaptiveBar(
                    centerX - compactTodayTripleOffset, day.snapshotHigh, day.snapshotLow, ::yAt, todayBarWidth,
                    day.cloudCoverRatio, day.snapshotIconName, day.priorBarRainPercent, clearColor = snapshotColor,
                    pathEffect = standInDash(todayBarWidth).takeIf { day.snapshotIsStale },
                )
                // The thermostat — shared TodayThermostat decides the spans: solid mercury from
                // barTopHigh down to the bulb, translucent ghost from today's earlier peak down to the
                // mercury top. Drawn last so the mercury and bulb sit on top of the forecast/snapshot bars.
                val thermostat = TodayThermostat.segments(day.barTopHigh, day.solidLow, day.ghostHigh)
                thermostat.ghostTop?.let { ghostTop ->
                    drawRangeLine(centerX, ghostTop, thermostat.mercuryTop, ::yAt, COLOR_MERCURY.copy(alpha = TodayThermostat.GHOST_ALPHA), todayCenterBarWidth)
                }
                val barTop = thermostat.top
                val mercuryLow = thermostat.mercuryBottom
                drawRangeLine(centerX, thermostat.mercuryTop, mercuryLow, ::yAt, COLOR_MERCURY, todayCenterBarWidth)
                mercuryLow?.let { low ->
                    val bulbRadius = todayBarWidth * TodayThermostat.BULB_RADIUS_SCALE
                    drawCircle(
                        color = COLOR_MERCURY,
                        radius = bulbRadius,
                        center = Offset(centerX, yAt(low) + bulbRadius * TodayThermostat.BULB_VERTICAL_CENTER_FRACTION),
                    )
                }
                val todayHighs = listOfNotNull(barTop, day.forecastHigh, day.snapshotHigh, day.ghostHigh)
                val todayLows = listOfNotNull(mercuryLow, day.forecastLow, day.snapshotLow)
                todayBarTop = todayHighs.maxOrNull()?.let(::yAt) ?: (top + graphHeight * 0.35f)
                todayBarBottom =
                    (todayLows.minOrNull()?.let(::yAt)?.plus(todayBarWidth * TodayThermostat.BULB_RADIUS_SCALE * 1.5f)
                        ?: (bottom - graphHeight * 0.25f)).coerceAtMost(bottom)
            } else if (day.isPast) {
                // Past triple bar, matching Android: left = the frozen "yesterday's forecast"
                // (PriorDayForecast; absent → slot left empty, the others keep their places), centre =
                // the actual (no bulb), right = the settled forecast. Both forecasts carry the
                // cloud/rain split; the observed actual stays solid. A forecast-promoted past day (no
                // actuals) has no observation to paint red — its solid line reads as a forecast.
                val priorIcon = day.snapshotIconName ?: day.iconName
                val priorColor = Color(com.weatherwidget.shared.util.WeatherColors.snapshotBarArgb(priorIcon))
                drawAdaptiveBar(
                    centerX - pastTripleOffset, day.snapshotHigh, day.snapshotLow, ::yAt, pastTripleWidth,
                    day.cloudCoverRatio, priorIcon, day.priorBarRainPercent, clearColor = priorColor,
                    pathEffect = standInDash(pastTripleWidth).takeIf { day.snapshotIsStale },
                )
                drawAdaptiveBar(
                    centerX = centerX + pastTripleOffset,
                    high = day.forecastHigh,
                    low = day.forecastLow,
                    yAt = ::yAt,
                    width = pastTripleWidth,
                    noonCloudRatio = day.cloudCoverRatio,
                    iconName = day.iconName,
                    dayRainPercent = day.dayPrecipProbability,
                    pathEffect = standInDash(pastTripleWidth).takeIf { day.forecastIsFallback },
                )
                val solidBarColor = if (day.solidIsForecastFallback) forecastColor(day) else COLOR_MERCURY
                drawRangeLine(
                    centerX, day.solidHigh, day.solidLow, ::yAt, solidBarColor, pastTripleWidth,
                    pathEffect = standInDash(pastTripleWidth).takeIf { day.actualsFromOtherSite },
                )
            } else {
                if (day.futurePriorBarDrawn) {
                    // Drawn first so the forecast bar sits over it, as the triple bars do. Its own
                    // row's icon and rain chance, like today's left bar.
                    val priorColor = Color(com.weatherwidget.shared.util.WeatherColors.snapshotBarArgb(day.snapshotIconName))
                    drawAdaptiveBar(
                        centerX - futurePriorOffset, day.snapshotHigh, day.snapshotLow, ::yAt, futurePriorWidth,
                        day.cloudCoverRatio, day.snapshotIconName, day.priorBarRainPercent, clearColor = priorColor,
                        pathEffect = standInDash(futurePriorWidth).takeIf { day.snapshotIsStale },
                    )
                }
                val high = day.solidHigh
                val low = day.solidLow
                if (high != null && low != null) {
                    drawAdaptiveBar(
                        centerX, high, low, ::yAt, barWidth, day.cloudCoverRatio, day.iconName, day.dayPrecipProbability,
                        clearColor = COLOR_GAP_FALLBACK.takeIf { day.isClimateNormal },
                        climateTopHalf = day.highIsClimateNormal,
                    )
                }
            }

            // Morning fog: a see-through ellipse over the bars' cold end, under the labels (shared FogPatch,
            // the same ovals Android fills). plans/261111-daily-bar-morning-fog.md
            val (fogLow, fogHigh) = com.weatherwidget.shared.daily.DailyColumnBuilder.fogSpan(day)
            val fogInk = (if (day.isToday) todayCenterBarWidth else if (day.isPast) pastTripleWidth else barWidth) / 2f
            com.weatherwidget.shared.fog.FogPatch.plan(day.fog, fogLow, fogHigh, ::yAt, centerX, columnWidth, fogInk)
                .forEach { oval ->
                    drawOval(
                        color = Color(oval.argb),
                        topLeft = Offset(oval.left, oval.top),
                        size = Size(oval.right - oval.left, oval.bottom - oval.top),
                    )
                }

            // All columns funnel through the shared resolver (matches Android exactly):
            //   today  -> settle rule (TodayLowSettle): until sunrise + 30 min with a rising 3 h forecast,
            //             or 09:00, min(observed, live forecast); after, the observed
            //             actual, falling back to the forecast only when no actual exists yet. The
            //             24h-prior snapshot is a comparison bar and never the printed number.
            //   past   -> returns solidLow (the observed actual) — the forecast low is bar-only and
            //             must never win the printed number, even when it predicted colder.
            //   future -> returns solidLow (which IS the forecast for future days).
            val lowForLabel = day.lowForLabel()

            // History — and today once its high is settled (past the 5pm cutoff) — label BOTH the
            // actual high (thermostat pink) and the forecast high (yellow, matching the forecast bar)
            // when they differ enough and there's room (DualHighLabel); otherwise fall through to the
            // single high label below. Today's actual is the observed peak (max of solid/ghost).
            // Horizontal anchor (matches Android): today centers BOTH high labels on the column
            // (centerX, like its single-high label) — its forecast bar sits a full triple offset right
            // of the thermostat, so labeling over it would stagger the two stacked numbers; color marks
            // forecast vs actual. History keeps +pastTripleOffset (its overlay sits right beside the bar).
            val highForLabel = listOfNotNull(day.solidHigh, day.forecastHigh, day.ghostHigh, day.snapshotHigh).maxOrNull()
            val todayHighSettled = com.weatherwidget.shared.util.DailyDayValueResolver.isHighTrackingActual(
                isToday = day.isToday,
                solidHigh = day.solidHigh,
                ghostHigh = day.ghostHigh,
                nowHour = day.nowHour,
            )
            // Top Y of the high-temp label drawn at this column's center (actual high in dual mode,
            // the single high otherwise). The day rain label anchors to this *rendered* top so it
            // tucks against the temperature instead of floating, matching Android.
            var highLabelTopAtCenter: Float? = null
            val dualActualHigh = when {
                day.isPast -> day.solidHigh
                todayHighSettled -> listOfNotNull(day.solidHigh, day.ghostHigh).maxOrNull()
                else -> null
            }
            val dualForecastHigh = if (day.isPast || todayHighSettled) day.forecastHigh else null
            // Matching Android: both highs take the 2% two-label shrink; the forecast — the
            // secondary number — shrinks further ONLY when the two labels would collide at full
            // size (DualHighLabel.forecastFontScale), decided inside the room-test block below.
            val pastScale = if (day.isPast) com.weatherwidget.shared.graph.DailyLayoutConstants.PAST_TEMP_LABEL_SCALE else 1f
            val dualBase = DESKTOP_TEMP_LABEL_BASE_SP * scale * DualHighLabel.TWO_LABEL_FONT_SCALE * pastScale
            var dualForecastScale = 1f
            // Extra raise for the higher-valued label when the pair falls just short of the room
            // test, decided in the room-test block and reused verbatim by the draw below so both
            // measure the same positions. See DualHighLabel.extraUpperPushPx.
            var dualExtraPush = 0f
            // Role-based pinning (DualHighLabel): the actual always sits ON its own bar top; the
            // forecast pins to its own bar when it ran cooler (bottoms then follow bar tops and can
            // never cross) and keeps a raised gap when it ran hotter.
            val dualOffsets = if (dualActualHigh != null && dualForecastHigh != null)
                DualHighLabel.bottomOffsetsDp(dualActualHigh, dualForecastHigh, normalGapDp = DUAL_NORMAL_GAP)
            else null
            // Round caps extend a bar's ink half its stroke width ABOVE the geometric endpoint, so a
            // label pinned to the bare endpoint would overlap the cap. Pinned dualTop calls subtract
            // the matching bar's ink radius so the label bottom touches the visible ink top.
            val actualInkRadiusPx = if (day.isPast) pastTripleWidth / 2f else todayBarWidth / 2f
            val forecastInkRadiusPx = if (day.isToday) todayBarWidth / 2f else pastTripleWidth / 2f
            val forecastPinnedInkRadiusPx =
                if (dualOffsets != null && dualOffsets.forecastDp == 0f) forecastInkRadiusPx else 0f
            // pushPx raises the label further (Y grows downward); the header clamp still wins, so a
            // push that would run off the top is simply absorbed and the room test sees that.
            fun dualTopRaw(temp: Float, height: Float, offsetDp: Float, pushPx: Float = 0f, inkRadiusPx: Float = 0f): Float =
                yAt(temp) + offsetDp * scale - height - pushPx - inkRadiusPx
            fun dualTop(temp: Float, height: Float, offsetDp: Float, pushPx: Float = 0f, inkRadiusPx: Float = 0f): Float =
                dualTopRaw(temp, height, offsetDp, pushPx, inkRadiusPx).coerceAtLeast(labelCeiling)
            // Only the higher-valued label is raised, so the pair can never cross.
            val dualActualIsUpper = dualActualHigh != null && dualForecastHigh != null &&
                dualActualHigh >= dualForecastHigh
            val showDualHighs = if (dualActualHigh != null && dualForecastHigh != null && dualOffsets != null) {
                val aText = formatTemp(dualActualHigh, day)
                val fText = formatTemp(dualForecastHigh, day)
                val aH = textMeasurer.measure(aText, TextStyle(fontSize = tempFontSize(aText, dualBase).sp)).size.height.toFloat()
                // Collision test at FULL size decides whether the forecast shrinks at all; the room
                // test then measures the boxes at the size they will actually be drawn.
                val fHFull = textMeasurer.measure(fText, TextStyle(fontSize = tempFontSize(fText, dualBase).sp)).size.height.toFloat()
                val aTop = dualTop(dualActualHigh, aH, dualOffsets.actualDp, inkRadiusPx = actualInkRadiusPx)
                val fTopFull = dualTop(dualForecastHigh, fHFull, dualOffsets.forecastDp, inkRadiusPx = forecastPinnedInkRadiusPx)
                dualForecastScale = DualHighLabel.forecastFontScale(aTop, fTopFull, maxOf(aH, fHFull))
                val fH = if (dualForecastScale == 1f) fHFull else
                    textMeasurer.measure(fText, TextStyle(fontSize = tempFontSize(fText, dualBase * dualForecastScale).sp)).size.height.toFloat()
                val fTop = dualTop(dualForecastHigh, fH, dualOffsets.forecastDp, inkRadiusPx = forecastPinnedInkRadiusPx)
                // A small miss leaves the pair nearly on top of each other no matter how the fixed
                // nudges are tuned; spend the empty space above the upper label rather than
                // dropping a label or printing the two numbers over each other. dualTop's
                // labelCeiling clamp is the hard ceiling, so no separate headroom cap is needed.
                dualExtraPush = DualHighLabel.extraUpperPushPx(
                    currentGapPx = kotlin.math.abs(aTop - fTop),
                    labelHeightPx = maxOf(aH, fH),
                    maxExtraPushPx = maxOf(aH, fH) * DualHighLabel.DUAL_UPPER_MAX_EXTRA_PUSH_FRACTION,
                )
                val aTopPushed = if (dualActualIsUpper) dualTop(dualActualHigh, aH, dualOffsets.actualDp, dualExtraPush, actualInkRadiusPx) else aTop
                val fTopPushed = if (dualActualIsUpper) fTop else dualTop(dualForecastHigh, fH, dualOffsets.forecastDp, dualExtraPush, forecastPinnedInkRadiusPx)
                DualHighLabel.showBoth(dualActualHigh, dualForecastHigh, aTopPushed, fTopPushed, maxOf(aH, fH))
            } else false

            if (showDualHighs && dualActualHigh != null && dualForecastHigh != null && dualOffsets != null) {
                val aText = formatTemp(dualActualHigh, day)
                val aSize = tempFontSize(aText, dualBase)
                val aLayout = textMeasurer.measure(aText, TextStyle(fontSize = aSize.sp, color = COLOR_OBSERVED))
                // Same pushed positions the room test measured (dualExtraPush applies to the
                // higher-valued label only).
                val aY = dualTop(
                    dualActualHigh,
                    aLayout.size.height.toFloat(),
                    dualOffsets.actualDp,
                    if (dualActualIsUpper) dualExtraPush else 0f,
                    actualInkRadiusPx,
                )
                val aX = centerX - aLayout.size.width / 2f
                drawOutlinedText(textMeasurer, aLayout, Offset(aX, aY))
                recordTodayObstacle(aX, aY, aX + aLayout.size.width, aY + aLayout.size.height)

                val fText = formatTemp(dualForecastHigh, day)
                val fSize = tempFontSize(fText, dualBase * dualForecastScale)
                val fLayout = textMeasurer.measure(fText, TextStyle(fontSize = fSize.sp, color = Color(com.weatherwidget.shared.util.WeatherColors.FORECAST_NEUTRAL)))
                val fY = dualTop(
                    dualForecastHigh,
                    fLayout.size.height.toFloat(),
                    dualOffsets.forecastDp,
                    if (dualActualIsUpper) 0f else dualExtraPush,
                    forecastPinnedInkRadiusPx,
                )
                val fLabelX = if (day.isToday) centerX else centerX + pastTripleOffset
                val fX = fLabelX - fLayout.size.width / 2f
                drawOutlinedText(textMeasurer, fLayout, Offset(fX, fY))
                recordTodayObstacle(fX, fY, fX + fLayout.size.width, fY + fLayout.size.height)
                // Rain % anchors above the TOPMOST of the two high labels (warmer temp = higher on
                // screen) so it clears BOTH instead of wedging between them (matches Android).
                highLabelTopAtCenter = minOf(aY, fY)
                rawHighTop = minOf(
                    dualTopRaw(dualActualHigh, aLayout.size.height.toFloat(), dualOffsets.actualDp,
                        if (dualActualIsUpper) dualExtraPush else 0f, actualInkRadiusPx),
                    dualTopRaw(dualForecastHigh, fLayout.size.height.toFloat(), dualOffsets.forecastDp,
                        if (dualActualIsUpper) 0f else dualExtraPush, forecastPinnedInkRadiusPx),
                ).also(::noteRawTop)
            } else {
                // Single label uses the shared effectiveHigh() so the headline rule matches Android
                // exactly: today = max(observed, live-forecast, ghost) — deliberately EXCLUDING the
                // 24h-prior snapshot (a comparison overlay, not the headline). Past/future show the
                // actual/forecast value (day.solidHigh); falls back to forecast only if no actual.
                val singleHigh = if (day.isToday)
                    com.weatherwidget.shared.util.DailyDayValueResolver.effectiveHighForLabel(
                        isToday = true,
                        solidHigh = day.solidHigh,
                        forecastHigh = day.forecastHigh,
                        ghostHigh = day.ghostHigh,
                        nowHour = day.nowHour,
                    )
                else day.solidHigh ?: day.forecastHigh ?: day.snapshotHigh ?: day.ghostHigh
                if (singleHigh != null) {
                    val highLabelText = formatHighTemp(singleHigh, day, useCelsius)
                    val highSize = tempFontSize(highLabelText, DESKTOP_TEMP_LABEL_BASE_SP * scale * pastScale)
                    // Thermostat (observed) color whenever the printed number IS today's observed
                    // high — before 5pm too, when the day already ran hotter than forecast (shared
                    // rule, matches Android). The dual label above stays on the 5pm gate.
                    val todayHighIsActual = com.weatherwidget.shared.util.DailyDayValueResolver.isHighLabelActual(
                        isToday = day.isToday,
                        printedHigh = singleHigh,
                        solidHigh = day.solidHigh,
                        ghostHigh = day.ghostHigh,
                    )
                    val highColor = when {
                        todayHighIsActual -> COLOR_OBSERVED
                        day.isToday -> Color.Yellow
                        day.isPast && !day.solidIsForecastFallback -> COLOR_OBSERVED
                        else -> Color.White
                    }
                    val highText = textMeasurer.measure(
                        highLabelText,
                        TextStyle(fontSize = highSize.sp, color = highColor)
                    )
                    // Sit above the bar top; for the hottest bar this rides up past the canvas top into
                    // the header (a little overlap is welcome) rather than dropping onto the bar.
                    // A genuine past actual pins to its bar top instead (zero padding, mirroring
                    // Android/DualHighLabel): a promoted-forecast fallback reads as a forecast and
                    // keeps the float. The ink radius lifts the pinned label onto the round cap's
                    // visible top instead of inside it.
                    val pinnedSingle = day.isPast && !day.solidIsForecastFallback
                    val singleGapScale = if (pinnedSingle) 0f else 3f
                    val singleInkRadiusPx = if (pinnedSingle) pastTripleWidth / 2f else 0f
                    val highLabelY = (yAt(singleHigh) - highText.size.height - singleGapScale * scale - singleInkRadiusPx).coerceAtLeast(labelCeiling)
                    highLabelTopAtCenter = highLabelY
                    rawHighTop = (yAt(singleHigh) - highText.size.height - singleGapScale * scale - singleInkRadiusPx)
                        .also(::noteRawTop)
                    val highTopLeft = Offset(centerX - highText.size.width / 2f, highLabelY)
                    // Outlined whenever the column draws a left bar — history, today, and an opt-in future
                    // one, whose taller prior bar can run through the label (shared PriorBarSlot, as
                    // Android); future days without one stay plain.
                    if (com.weatherwidget.shared.graph.PriorBarSlot.highLabelOutlined(day.isToday, day.isPast, day.futurePriorBarDrawn)) {
                        drawOutlinedText(textMeasurer, highText, highTopLeft)
                    } else {
                        drawText(highText, topLeft = highTopLeft)
                    }
                    recordTodayObstacle(
                        highTopLeft.x,
                        highTopLeft.y,
                        highTopLeft.x + highText.size.width,
                        highTopLeft.y + highText.size.height,
                    )
                }
            }
            if (lowForLabel != null) {
                val lowLabelText = formatTemp(lowForLabel, day)
                val lowSize = tempFontSize(lowLabelText, DESKTOP_LOW_TEMP_LABEL_BASE_SP * scale * pastScale)
                // Thermostat (observed) color whenever the printed number IS the actual: a past day's
                // observed low, and today's once the observed low is what prints (the shared rule —
                // before the low settles too, when the night already went colder than forecast). A forecast
                // stand-in never qualifies.
                val todayLowIsActual = com.weatherwidget.shared.util.DailyDayValueResolver.isLowLabelActual(
                    isToday = day.isToday,
                    printedLow = lowForLabel,
                    actualLow = day.actual?.computedLowTemp,
                )
                val lowColor = if ((day.isPast && !day.solidIsForecastFallback) || todayLowIsActual) COLOR_OBSERVED else Color.White.copy(alpha = 0.78f)
                val lowText = textMeasurer.measure(
                    lowLabelText,
                    TextStyle(fontSize = lowSize.sp, color = lowColor)
                )
                // Order matches Android: bar → weather icon → low label. The icon anchors under the
                // LOWEST drawn bar (geometry, via the shared iconAnchorLow) rather than the printed
                // value, so it stays beneath the deepest bar even when the number tracks a higher
                // actual (today) or a forecast-overlay bar dips lower (history). Both clamp to stay
                // above the day-name row, overlapping the bar bottom rather than clipping on cold days.
                val anchorLow = com.weatherwidget.shared.util.DailyDayValueResolver.iconAnchorLow(
                    solidLow = day.solidLow,
                    forecastLow = day.forecastLow,
                    snapshotLow = day.snapshotLow,
                    solidHigh = day.solidHigh,
                    snapshotBarDrawn = day.isToday || day.isPast,
                ) ?: lowForLabel
                val iconTop = bottomStack.iconTop(yAt(anchorLow), lowText.size.height.toFloat())
                Log.v("DAILY_ICON_ANCHOR") {
                    "col=$index anchorLow=$anchorLow solidLow=${day.solidLow} fLow=${day.forecastLow} " +
                        "snapLow=${day.snapshotLow} solidHigh=${day.solidHigh} barBottomY=${yAt(anchorLow).roundToInt()} " +
                        "iconTop=${iconTop.roundToInt()} ceiling=${(iconTop - yAt(anchorLow)).roundToInt()} icon=${day.iconName}"
                }
                translate(centerX - iconSize / 2f, iconTop) {
                    with(painters[index]) { draw(Size(iconSize, iconSize)) }
                }
                recordTodayObstacle(centerX - iconSize / 2f, iconTop, centerX + iconSize / 2f, iconTop + iconSize)
                nightLabelObstacles.getOrPut(index, ::mutableListOf) +=
                    painterInkBands(day.iconName, painters[index], iconSize, com.weatherwidget.shared.graph.InkScan.NIGHT_OBSTACLE_BAND_PX).map {
                        val left = centerX - iconSize / 2f
                        DailyRainLabelPlanner.Box(left + it.left, iconTop + it.top, left + it.right, iconTop + it.bottom)
                    }

                val lowLabelY = bottomStack.lowLabelTop(iconTop)
                val lowTopLeft = Offset(centerX - lowText.size.width / 2f, lowLabelY)
                if (day.isPast) drawOutlinedText(textMeasurer, lowText, lowTopLeft)
                else drawText(lowText, topLeft = lowTopLeft)
                recordTodayObstacle(
                    lowTopLeft.x,
                    lowTopLeft.y,
                    lowTopLeft.x + lowText.size.width,
                    lowTopLeft.y + lowText.size.height,
                )
                // Ink as row bands, so open glyph space (under a 4's crossbar, under the °) stays free.
                val lowGrow = if (day.isPast) lowText.layoutInput.style.fontSize.value * OUTLINE_STROKE_FRACTION / 2f else 0f
                val lowPieces = lowText.inkBands(com.weatherwidget.shared.graph.InkScan.NIGHT_OBSTACLE_BAND_PX)
                    .map { DailyRainLabelPlanner.Box(lowTopLeft.x + it.left - lowGrow, lowTopLeft.y + it.top - lowGrow, lowTopLeft.x + it.right + lowGrow, lowTopLeft.y + it.bottom + lowGrow) }
                    .ifEmpty { listOf(DailyRainLabelPlanner.Box(lowTopLeft.x, lowTopLeft.y, lowTopLeft.x + lowText.size.width, lowTopLeft.y + lowText.size.height)) }
                lowInks[index] = DailyRainLabelPlanner.Box(
                    lowPieces.minOf { it.left }, lowPieces.minOf { it.top }, lowPieces.maxOf { it.right }, lowPieces.maxOf { it.bottom },
                )
                nightLabelObstacles.getOrPut(index, ::mutableListOf) += lowPieces
            }

            val dayText = textMeasurer.measure(
                day.label,
                TextStyle(fontSize = (labelSizeFor(columnWidth) * scale).sp, color = if (day.isToday) Color.Yellow else COLOR_LABEL_GRAY)
            )
            val dayTextY = if (bottomStack.hasDateSubLabel) {
                bottomStack.dateSubLabelTop - bottomStack.dateSubLabelGapPx - dayText.size.height
            } else {
                size.height - dayText.size.height - DAY_LABEL_BOTTOM_MARGIN
            }
            val dayTextTopLeft = Offset(centerX - dayText.size.width / 2f, dayTextY)
            drawText(dayText, topLeft = dayTextTopLeft)
            dayNameInkTops[index] = dayTextTopLeft.y + dayText.blankAboveInk()
            dayText.inkBox()?.let {
                nightLabelObstacles.getOrPut(index, ::mutableListOf) +=
                    DailyRainLabelPlanner.Box(dayTextTopLeft.x + it.left, dayTextTopLeft.y + it.top, dayTextTopLeft.x + it.right, dayTextTopLeft.y + it.bottom)
            }
            recordTodayObstacle(
                dayTextTopLeft.x,
                dayTextTopLeft.y,
                dayTextTopLeft.x + dayText.size.width,
                dayTextTopLeft.y + dayText.size.height,
            )
            if (bottomStack.hasDateSubLabel) {
                val dateText = dateSubLayouts[index]
                val dateTopLeft = Offset(
                    centerX - dateText.size.width / 2f,
                    size.height - dateText.size.height - DAY_LABEL_BOTTOM_MARGIN + dateSubRowBlankBelow,
                )
                drawText(dateText, topLeft = dateTopLeft)
                dateText.inkBox()?.let {
                    nightLabelObstacles.getOrPut(index, ::mutableListOf) +=
                        DailyRainLabelPlanner.Box(dateTopLeft.x + it.left, dateTopLeft.y + it.top, dateTopLeft.x + it.right, dateTopLeft.y + it.bottom)
                }
                recordTodayObstacle(
                    dateTopLeft.x,
                    dateTopLeft.y,
                    dateTopLeft.x + dateText.size.width,
                    dateTopLeft.y + dateText.size.height,
                )
            }

            // Day rain chance above the high label, peak hour above that, radar on top: shared rule.
            val rainText = day.dailyRainLabelText
            if (rainText != null) {
                // Past (and opt-in future) columns have a thinner left bar than today's; the chance
                // clears its cap (shared PriorBarSlot, as Android).
                val snapshotHigh = day.snapshotHigh
                val snapshotBarTop = if (
                    com.weatherwidget.shared.graph.PriorBarSlot.drawn(day.isToday, day.isPast, day.futurePriorBarDrawn) &&
                    snapshotHigh != null && day.snapshotLow != null
                ) {
                    yAt(snapshotHigh) - com.weatherwidget.shared.graph.PriorBarSlot.widthPx(day.isToday, barWidths) / 2f
                } else null
                DailyRainLabelLayout.layoutDay(
                    rainHost,
                    DailyRainLabelLayout.DayInput(
                        date = day.date.toString(),
                        rainText = rainText,
                        peakText = day.dailyRainPeakLabelText,
                        probability = day.dayPrecipProbability,
                        isPast = day.isPast,
                        daysFromToday = day.daysFromToday,
                        centerX = centerX,
                        highLabelTop = highLabelTopAtCenter,
                        snapshotBarTop = snapshotBarTop,
                        rawHighLabelTop = rawHighTop,
                        ceiling = labelCeiling,
                        // The peak hour may overlap the header row, up to its top.
                        peakCeiling = minOf(labelCeiling, headerBottomPx - headerHeightPx),
                        pxPerDp = scale,
                        radar = day.dailyRainLabelIsRadar,
                        radarText = day.dailyRainRadarLabelText,
                        radarMm = day.dailyRainRadarMm,
                        measuredMm = day.dailyRainMeasuredMm,
                    ),
                    PLATFORM,
                )?.let { labels ->
                    noteRawTop(labels.rawTop)
                    drawRainLabel(labels.rain)
                    labels.peak?.let(::drawRainLabel)
                    labels.radar?.let(::drawRainLabel)
                }
            }

            val barTopTemp = axisTemps(day).maxOrNull()
            val topmost = rawTopmost
            if (barTopTemp != null && topmost != null) {
                topHeadroom += DailyTopStack.headroom(
                    "${day.label}${day.date.dayOfMonth}", barTopTemp, minTemp, range, yAt(barTopTemp), topmost,
                )
            }

            // Night rain chance between the previous column and this one (`(date - 1) 8pm → date 8am`):
            // drawn after the loop (deferredNightLabels), once every column's icon and low label exist.
            val nightText = day.nightRainLabelText
            if (nightText != null) deferredNightLabels += night@{
                val rightLowInk = lowInks[index] ?: return@night null
                val rightFloor = dayNameInkTops[index] ?: bottomStack.dayLabelTop
                DailyRainLabelLayout.NightInput(
                    date = day.date.toString(),
                    text = nightText,
                    probability = day.nightPrecipProbability,
                    isPast = day.isPast,
                    daysFromToday = day.daysFromToday,
                    columnCenterX = centerX,
                    gapCenterX = columns.centers.getOrNull(index - 1)?.let { (it + centerX) / 2f }
                        ?: (centerX - columnWidth / 2f),
                    columnWidth = columnWidth,
                    leftLowInk = lowInks[index - 1],
                    rightLowInk = rightLowInk,
                    obstacles = nightLabelObstacles[index - 1].orEmpty() + nightLabelObstacles[index].orEmpty(),
                    floorInkTop = minOf(dayNameInkTops[index - 1] ?: rightFloor, rightFloor),
                    canvasWidth = size.width,
                    canvasHeight = size.height,
                    pxPerDp = scale,
                    radar = day.nightRainLabelIsRadar,
                    radarText = day.nightRainRadarLabelText,
                    radarMm = day.nightRainRadarMm,
                    measuredMm = day.nightRainMeasuredMm,
                )
            }
        }
        // The measuring pass only needs the columns' top-label extents; night rain labels sit at
        // the bottom under the lows and do not affect DailyTopStack.solve.
        if (measureOnly) return DailyDrawPass(topHeadroom, bottom)

        // Today's large overlay runs before night rain labels so its drawn ink feeds into Today's
        // night-label obstacles; both adjacent night labels then route cleanly around it instead
        // of colliding or splitting Today's BELOW stack (plans/261230-night-rain-label-avoids-today-overlay.md).
        val overlayContent = state.todayOverlay
        if (
            state.largeTodayOverlayEnabled && overlayContent != null &&
            todayColumnIndex != null && todayLeft != null && todayRight != null
        ) {
            val overlayObstacles = drawDesktopTodayOverlay(
                textMeasurer = textMeasurer,
                content = overlayContent,
                columnLeft = todayLeft,
                columnRight = todayRight,
                graphTop = top,
                graphBottom = size.height - dayLabelBand,
                barTop = todayBarTop.takeIf(Float::isFinite) ?: (top + graphHeight * 0.35f),
                barBottom = todayBarBottom.takeIf(Float::isFinite) ?: (bottom - graphHeight * 0.25f),
                hardObstacles = todayHardObstacles,
                scale = scale,
                previousZones = overlayZoneMemo.toMap(),
                onZonesResolved = { resolved ->
                    overlayZoneMemo.clear()
                    overlayZoneMemo.putAll(resolved)
                },
            )
            if (overlayObstacles.isNotEmpty()) {
                nightLabelObstacles.getOrPut(todayColumnIndex, ::mutableListOf) += overlayObstacles
            }
        }

        // Every night label is laid out, in column order, before any is drawn, so each avoids
        // both columns' icons/lows/overlay and those placed before it.
        DailyRainLabelLayout.layoutNights(rainHost, deferredNightLabels.mapNotNull { it() }, PLATFORM)
            .forEach { label ->
                drawRainLabel(label)
                label.below?.let(::drawRainLabel)
            }
        return DailyDrawPass(topHeadroom, bottom)
    }

    Canvas(
        modifier = modifier.pointerInput(displayDays, scale, textMeasurer) {
            detectTapGestures { offset ->
                val canvasW = size.width.toFloat()
                val canvasH = size.height.toFloat()
                val layout = computeDailyGraphTapLayout(
                    days = displayDays,
                    canvasWidth = canvasW,
                    canvasHeight = canvasH,
                    scale = scale,
                    density = density,
                    useCelsius = useCelsius,
                    widenToday = state.largeTodayOverlayEnabled,
                    measureLowLabelHeight = { text, base ->
                        textMeasurer.measure(text, TextStyle(fontSize = tempFontSize(text, base).sp)).size.height.toFloat()
                    },
                    measureDayLabelHeight = { text, sp ->
                        textMeasurer.measure(text, TextStyle(fontSize = sp.sp)).size.height.toFloat()
                    },
                    measureLowLabelBlankBelow = { text, base ->
                        textMeasurer.measure(text, TextStyle(fontSize = tempFontSize(text, base).sp)).blankBelowInk()
                    },
                    measureDayLabelBlankAbove = { text, sp ->
                        textMeasurer.measure(text, TextStyle(fontSize = sp.sp)).blankAboveInk()
                    },
                    measureDateSubLabelBlankBelow = { text, sp ->
                        textMeasurer.measure(text, TextStyle(fontSize = sp.sp)).blankBelowInk()
                    },
                    graphTop = drawnGraphTop[0].takeUnless { it.isNaN() },
                )
                val index = layout.columns.indexAt(offset.x).coerceIn(0, displayDays.lastIndex)
                val zone = classifyDailyGraphTapZone(offset.x, offset.y, index, layout)
                val day = displayDays[index]
                Log.d(
                    TAG,
                    "dayClick date=${day.date} col=$index tap=(${offset.x.roundToInt()},${offset.y.roundToInt()}) " +
                        "zone=$zone iconTop=${layout.iconTops.getOrNull(index)?.roundToInt()} " +
                        "iconSize=${layout.iconSize.roundToInt()} strip=${layout.bottomStripHeightPx.roundToInt()} " +
                        "iconName=${day.iconName}",
                )
                onDayClick(day.date, zone)
            }
        }
    ) {
        val topStack = DailyTopStack(headerBottomPx, headerHeightPx)
        var measured: DailyDrawPass? = null
        measureScope.draw(this, layoutDirection, measureCanvas, size) {
            measured = drawGraph(graphTopOverride = null, labelCeiling = topStack.labelCeiling, measureOnly = true)
        }
        val pass = measured ?: return@Canvas
        val (_, solution) = DailyTopStack.resolve(
            platform = "desktop",
            headerBottomPx = headerBottomPx,
            headerHeightPx = headerHeightPx,
            graphBottom = pass.graphBottom,
            columns = pass.needs,
        )
        drawnGraphTop[0] = solution.graphTop
        drawGraph(graphTopOverride = solution.graphTop, labelCeiling = topStack.labelCeiling, measureOnly = false)
    }
}

private data class DesktopOverlayRow(
    val value: String,
    val caption: String? = null,
) {
    fun displayText(): String = listOfNotNull(value, caption).joinToString(" ")
}

private data class DesktopOverlayBlock(
    val key: String,
    val rows: List<DesktopOverlayRow>,
)

private data class MeasuredDesktopOverlayBlock(
    val spec: DesktopOverlayBlock,
    val layout: TextLayoutResult,
)

private fun DrawScope.drawDesktopTodayOverlay(
    textMeasurer: TextMeasurer,
    content: TodayColumnOverlayContent,
    columnLeft: Float,
    columnRight: Float,
    graphTop: Float,
    graphBottom: Float,
    barTop: Float,
    barBottom: Float,
    hardObstacles: List<TodayColumnOverlayPlanner.Bounds>,
    scale: Float,
    previousZones: Map<String, TodayColumnOverlayPlanner.Zone>,
    onZonesResolved: (Map<String, TodayColumnOverlayPlanner.Zone>) -> Unit,
): List<DailyRainLabelPlanner.Box> {
    // Block selection and the ordered content variants for the planner's degradation ladder are
    // pure and shared with the Android renderer via TodayColumnOverlayBlocks.
    val variants =
        TodayColumnOverlayBlocks.variants(
            deltaValueText = content.deltaValueText,
            deltaCaptionText = content.deltaCaptionText,
            dominantTempText = content.dominantTempText,
        ).map { blocks ->
            blocks.map { block ->
                DesktopOverlayBlock(
                    key = block.key,
                    rows = block.rows.map { DesktopOverlayRow(it.text, it.caption) },
                )
            }
        }
    if (variants.isEmpty()) return emptyList()

    val horizontalPadding = TodayColumnOverlayStyle.HORIZONTAL_PADDING_DP.dp.toPx()

    fun annotated(spec: DesktopOverlayBlock, fontSizeSp: Float): AnnotatedString =
        buildAnnotatedString {
            spec.rows.forEachIndexed { index, row ->
                if (index > 0) append("\n")
                append(row.value)
                row.caption?.let { caption ->
                    append(" ")
                    withStyle(SpanStyle(fontSize = (fontSizeSp * TodayColumnOverlayStyle.INLINE_CAPTION_TEXT_SCALE).sp)) {
                        append(caption)
                    }
                }
            }
        }

    fun layoutAt(spec: DesktopOverlayBlock, fontSize: Float): TextLayoutResult =
        textMeasurer.measure(
            text = annotated(spec, fontSize),
            style =
                TextStyle(
                    fontSize = fontSize.sp,
                    lineHeight = (fontSize + TodayColumnOverlayStyle.ROW_SPACING_DP * scale).sp,
                    color = Color.White,
                ),
        )


    // The planner searches variant x zone x grouping in cost order and reports back which content
    // variant it settled on; text is always measured and drawn at the one fixed size (no font-shrink
    // ladder — removed at user request, matching Android). The old `combined` retry — merging every
    // block into one spec when a block failed to place — is gone: the planner lays the stack out as
    // a unit, which is what it approximated.
    val measuredCache = HashMap<Int, List<MeasuredDesktopOverlayBlock>>()
    fun measuredFor(variantIndex: Int): List<MeasuredDesktopOverlayBlock> =
        measuredCache.getOrPut(variantIndex) {
            // Sized against DESKTOP's own temp-label base (12f), not the raw shared dp: TEXT_SIZE_DP
            // is tuned for Android's 24dp temperature labels, so using it directly here made the
            // overlay 1.42x its neighbouring labels instead of 0.71x — visibly oversized.
            val fontSize =
                DESKTOP_TEMP_LABEL_BASE_SP *
                    TodayColumnOverlayStyle.TEXT_SIZE_FRACTION_OF_TEMP_LABEL *
                    1.2f *
                    scale
            variants[variantIndex].map { spec -> MeasuredDesktopOverlayBlock(spec, layoutAt(spec, fontSize)) }
        }

    val result =
        TodayColumnOverlayPlanner.layout(
            variantCount = variants.size,
            measureAt = { variantIndex ->
                measuredFor(variantIndex).map { block ->
                    TodayColumnOverlayPlanner.Line(
                        key = block.spec.key,
                        text = block.spec.rows.joinToString("\n", transform = DesktopOverlayRow::displayText),
                        width = block.layout.size.width.toFloat(),
                        height = block.layout.size.height.toFloat(),
                    )
                }
            },
            input =
                TodayColumnOverlayPlanner.Input(
                    columnLeft = columnLeft,
                    columnRight = columnRight,
                    graphTop = graphTop,
                    graphBottom = graphBottom,
                    barTop = barTop,
                    barBottom = barBottom,
                    hardObstacles = hardObstacles,
                    horizontalPadding = horizontalPadding,
                    padding = TodayColumnOverlayStyle.VERTICAL_PADDING_DP.dp.toPx(),
                    verticalStep = 2.dp.toPx(),
                    rowSpacing = TodayColumnOverlayStyle.ROW_SPACING_DP * scale,
                    previousZones = previousZones,
                    // Matches Android: `graphTop`/`graphBottom` are already the graph area's
                    // margins, so only the bar cap gets `padding`. See TodayColumnOverlayPlanner.
                    edgeInset = 0f,
                ),
        )
    val placements = result.placements
    if (!result.fromLastResort) {
        onZonesResolved(placements.associate { it.key to it.zone })
    }
    Log.v(
        TAG,
        "todayOverlay layout variant=${result.variantIndex}/${variants.size} " +
            "content=delta:${content.deltaValueText},temp:${content.dominantTempText} " +
            "variants=${variants.map { v -> v.map { it.key } }} " +
            "lines=${measuredFor(result.variantIndex).map { "${it.spec.key}:${it.layout.size.width}x${it.layout.size.height}" }} " +
            "column=$columnLeft..$columnRight graph=$graphTop..$graphBottom bars=$barTop..$barBottom " +
            "obstacles=${hardObstacles.map { "${it.left},${it.top},${it.right},${it.bottom}" }} " +
            "prevZones=$previousZones " +
            "placements=${placements.map { "${it.key}:${it.zone}" }}",
    )

    val inkObstacles = mutableListOf<DailyRainLabelPlanner.Box>()
    val byKey = measuredFor(result.variantIndex).associateBy { it.spec.key }
    placements.forEach { placement ->
        val layout = byKey.getValue(placement.key).layout
        drawOutlinedText(textMeasurer, layout, Offset(placement.bounds.left, placement.bounds.top))
        val grow = layout.layoutInput.style.fontSize.toPx() * OUTLINE_STROKE_FRACTION / 2f
        val pieces = layout.inkBands(com.weatherwidget.shared.graph.InkScan.NIGHT_OBSTACLE_BAND_PX)
            .map {
                DailyRainLabelPlanner.Box(
                    placement.bounds.left + it.left - grow,
                    placement.bounds.top + it.top - grow,
                    placement.bounds.left + it.right + grow,
                    placement.bounds.top + it.bottom + grow,
                )
            }
            .ifEmpty {
                listOf(
                    DailyRainLabelPlanner.Box(
                        placement.bounds.left,
                        placement.bounds.top,
                        placement.bounds.right,
                        placement.bounds.bottom,
                    ),
                )
            }
        inkObstacles += pieces
        Log.v(
            TAG,
            "todayOverlay placement key=${placement.key} zone=${placement.zone} text=${placement.text} " +
                "bounds=${placement.bounds.left},${placement.bounds.top},${placement.bounds.right},${placement.bounds.bottom}",
        )
    }
    return inkObstacles
}

private fun DrawScope.drawRangeLine(
    centerX: Float,
    high: Float?,
    low: Float?,
    yAt: (Float) -> Float,
    color: Color,
    width: Float,
    pathEffect: PathEffect? = null,
) {
    if (high == null || low == null) return
    drawLine(
        color = color,
        start = Offset(centerX, yAt(high)),
        end = Offset(centerX, yAt(low)),
        strokeWidth = width,
        cap = StrokeCap.Round,
        pathEffect = pathEffect,
    )
}

/**
 * Weather-adaptive forecast bar. Its sky (clear · cloud · rain), colours and blended edges are shared
 * `AdaptiveBarStrokes.plan`, the same plan Android's DailyBarRenderer draws; this only strokes it.
 * Nullable high/low (skips the bar when either is absent), mirroring [drawRangeLine].
 */
private fun DrawScope.drawAdaptiveBar(
    centerX: Float,
    high: Float?,
    low: Float?,
    yAt: (Float) -> Float,
    width: Float,
    /** The day's noon cloud share (0..1); null = unknown, the icon's sky stands in. */
    noonCloudRatio: Float?,
    iconName: String?,
    /** The daytime rain chance (the blue share); a snapshot bar's is its own (priorBarRainPercent). */
    dayRainPercent: Int?,
    /** The clear share's colour; null = gold. A snapshot bar's own yellow / blue. */
    clearColor: Color? = null,
    /** Stand-in bar ([standInDash]); every stroke starts at highY, so their dashes line up. */
    pathEffect: PathEffect? = null,
    /** The high is the climate normal's: green top half (shared AdaptiveBarStrokes). */
    climateTopHalf: Boolean = false,
) {
    if (high == null || low == null) return
    val highY = yAt(high)
    val lowY = yAt(low)
    val plan = AdaptiveBarStrokes.plan(
        noonCloudRatio, iconName, dayRainPercent, highY, lowY, inkRadius = width / 2f,
        clearArgb = clearColor?.toArgb() ?: com.weatherwidget.shared.util.WeatherColors.FORECAST_SUNNY,
        climateTopHalf = climateTopHalf,
    )
    for (stroke in plan.strokes) {
        fun line() = drawLine(
            color = Color(stroke.colorArgb),
            start = Offset(centerX, highY),
            end = Offset(centerX, lowY),
            strokeWidth = width,
            cap = StrokeCap.Round,
            pathEffect = pathEffect,
        )
        val clipBottom = stroke.clipBottomY
        if (clipBottom == null) line() else clipRect(top = highY - width, bottom = clipBottom) { line() }
    }
}

/** Dash for a stand-in bar; the pattern is shared with Android via StandInBarStyle. */
private fun standInDash(strokeWidth: Float): PathEffect =
    PathEffect.dashPathEffect(com.weatherwidget.shared.graph.StandInBarStyle.intervals(strokeWidth), 0f)

private fun forecastColor(day: DesktopDailyDay): Color =
    Color(com.weatherwidget.shared.util.WeatherColors.dailyForecastArgb(day.iconName, day.dayPrecipProbability))

/** Layout inputs for daily-graph tap routing (icon bounds + bottom strip). */
/** One draw pass's top-label needs and the bars' bottom, for the DailyTopStack solve. */
internal data class DailyDrawPass(val needs: List<DailyTopStack.ColumnHeadroom>, val graphBottom: Float)

internal data class DailyGraphTapLayout(
    val columns: WeightedColumnLayout,
    val iconSize: Float,
    val iconTops: List<Float?>,
    val bottomStripHeightPx: Float,
    val canvasHeight: Float,
) {
    val dayWidth: Float get() = columns.normalWidth
}

/**
 * The desktop's [DailyBottomStack]: the draw pass and the tap layout both build it here, from the
 * same measured low-label and day-name heights, so the bars and the tap zones agree.
 */
internal fun desktopBottomStack(
    canvasHeight: Float,
    dayWidth: Float,
    iconSize: Float,
    scale: Float,
    density: Float,
    measureLowLabelHeight: (text: String, baseSp: Float) -> Float,
    measureDayLabelHeight: (text: String, sp: Float) -> Float,
    /** Blank line-box space under the low digits' ink ([blankBelowInk]); 0 = reserve the whole box. */
    measureLowLabelBlankBelow: (text: String, baseSp: Float) -> Float = { _, _ -> 0f },
    /** Blank line-box space above the day name's ink ([blankAboveInk]). */
    measureDayLabelBlankAbove: (text: String, sp: Float) -> Float = { _, _ -> 0f },
    /** Blank line-box space below the date sub-row's ink ([blankBelowInk]). */
    measureDateSubLabelBlankBelow: (text: String, sp: Float) -> Float = { _, _ -> 0f },
): DailyBottomStack {
    val lowSp = DESKTOP_LOW_TEMP_LABEL_BASE_SP * scale
    val daySp = labelSizeFor(dayWidth) * scale
    val logicalHeightDp = if (density > 0f) canvasHeight / density else 0f
    val dateSubLabelHeightPx =
        if (DailyDateSubLabel.shouldShow(logicalHeightDp)) {
            val dateSubSp = daySp * DailyDateSubLabel.TEXT_SIZE_SCALE
            (measureDayLabelHeight("28", dateSubSp) -
                measureDayLabelBlankAbove("28", dateSubSp) -
                measureDateSubLabelBlankBelow("28", dateSubSp))
                .coerceAtLeast(0f)
        } else {
            0f
        }
    return DailyBottomStack.resolve(
        canvasHeightPx = canvasHeight,
        pxPerDp = density * scale,
        iconSizePx = iconSize,
        lowLabelHeightPx = measureLowLabelHeight("00°", lowSp),
        dayLabelHeightPx = measureDayLabelHeight("Wed", daySp),
        dayLabelBottomMarginPx = DAY_LABEL_BOTTOM_MARGIN,
        graphBottomFloorPx = canvasHeight * 0.4f,
        platform = "desktop",
        lowLabelBlankBelowPx = measureLowLabelBlankBelow("00°", lowSp),
        dayLabelBlankAbovePx = measureDayLabelBlankAbove("Wed", daySp),
        dateSubLabelHeightPx = dateSubLabelHeightPx,
    )
}

/** Line-box space under the glyph ink: the descent a low label's digits and ° never use. */
internal fun TextLayoutResult.blankBelowInk(): Float = (size.height - 1 - inkRows().last).coerceAtLeast(0).toFloat()

/** Line-box space above the glyph ink: the room over a day name's capitals. */
internal fun TextLayoutResult.blankAboveInk(): Float = inkRows().first.coerceAtLeast(0).toFloat()

private val inkRowsCache = java.util.concurrent.ConcurrentHashMap<String, IntRange>()

/**
 * First..last pixel rows holding ink, found by drawing the text once offscreen (cached per text and
 * size). Compose's getPathForRange returns line boxes, not glyph outlines, so it cannot tell.
 */
private fun TextLayoutResult.inkRows(): IntRange {
    val key = "${layoutInput.text}|${layoutInput.style.fontSize}|${size.width}x${size.height}"
    return inkRowsCache.getOrPut(key) {
        val box = inkBox()
        if (box == null) 0 until size.height.coerceAtLeast(1) else box.top.toInt() until box.bottom.toInt()
    }
}

private val inkPixelsCache = java.util.concurrent.ConcurrentHashMap<String, androidx.compose.ui.graphics.PixelMap>()

private fun TextLayoutResult.inkPixels(): androidx.compose.ui.graphics.PixelMap {
    val key = "${layoutInput.text}|${layoutInput.style.fontSize}|${size.width}x${size.height}"
    return inkPixelsCache.getOrPut(key) {
        val w = size.width.coerceAtLeast(1)
        val h = size.height.coerceAtLeast(1)
        val bitmap = ImageBitmap(w, h)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(w.toFloat(), h.toFloat())) {
            drawText(this@inkPixels, color = Color.Black)
        }
        bitmap.toPixelMap()
    }
}

/**
 * Ink bounds of the text between columns [fromX]..[toX] of its layout box, relative to the box's
 * top-left, from an offscreen raster (cached). Null when nothing is drawn there.
 */
internal fun TextLayoutResult.inkBox(fromX: Float = 0f, toX: Float = size.width.toFloat()): DailyRainLabelPlanner.Box? {
    val pixels = inkPixels()
    val x0 = fromX.toInt().coerceIn(0, pixels.width)
    val x1 = kotlin.math.ceil(toX).toInt().coerceIn(x0, pixels.width)
    return com.weatherwidget.shared.graph.InkScan.opaqueBounds(pixels.height, x0, x1) { x, y -> pixels[x, y].alpha > 0.1f }
}

private val inkBandsCache = java.util.concurrent.ConcurrentHashMap<String, List<DailyRainLabelPlanner.Box>>()

/** The text's ink as row bands [bandPx] tall ([com.weatherwidget.shared.graph.InkScan.rowBands]), relative to its box's top-left (cached). */
internal fun TextLayoutResult.inkBands(bandPx: Int): List<DailyRainLabelPlanner.Box> {
    val key = "${layoutInput.text}|${layoutInput.style.fontSize}|${size.width}x${size.height}|$bandPx"
    return inkBandsCache.getOrPut(key) {
        val pixels = inkPixels()
        com.weatherwidget.shared.graph.InkScan.rowBands(pixels.height, 0, pixels.width, bandPx) { x, y -> pixels[x, y].alpha > 0.1f }
    }
}

private val iconBandCache = java.util.concurrent.ConcurrentHashMap<String, List<DailyRainLabelPlanner.Box>>()

/** Opaque pixels of an icon painter drawn at [size]², as row bands relative to its top-left (cached per icon, size and band). */
private fun painterInkBands(name: String, painter: androidx.compose.ui.graphics.painter.Painter, size: Float, bandPx: Int): List<DailyRainLabelPlanner.Box> =
    iconBandCache.getOrPut("$name|$size|$bandPx") {
        val n = size.toInt().coerceAtLeast(1)
        val full = listOf(DailyRainLabelPlanner.Box(0f, 0f, size, size))
        val bitmap = ImageBitmap(n, n)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(n.toFloat(), n.toFloat())) {
            with(painter) { draw(Size(n.toFloat(), n.toFloat())) }
        }
        val pixels = bitmap.toPixelMap()
        com.weatherwidget.shared.graph.InkScan.rowBands(n, 0, n, bandPx) { x, y -> pixels[x, y].alpha > 0.1f }.ifEmpty { full }
    }

/**
 * Computes per-column weather-icon tops using the same geometry as the draw loop so taps on the
 * rendered icon route to [DayClickResolver.DayTapZone.BOTTOM_ICON] even when the icon sits above
 * the fixed bottom strip (tall bars / cold lows).
 */
internal fun computeDailyGraphTapLayout(
    days: List<DesktopDailyDay>,
    canvasWidth: Float,
    canvasHeight: Float,
    scale: Float,
    density: Float,
    useCelsius: Boolean,
    widenToday: Boolean = false,
    measureLowLabelHeight: (text: String, baseSp: Float) -> Float = { _, base -> base * 1.4f },
    measureDayLabelHeight: (text: String, sp: Float) -> Float = { _, sp -> sp * 1.4f },
    measureLowLabelBlankBelow: (text: String, baseSp: Float) -> Float = { _, _ -> 0f },
    measureDayLabelBlankAbove: (text: String, sp: Float) -> Float = { _, _ -> 0f },
    measureDateSubLabelBlankBelow: (text: String, sp: Float) -> Float = { _, _ -> 0f },
    /** The drawn graph top (DailyTopStack solve); null = the provisional top. */
    graphTop: Float? = null,
): DailyGraphTapLayout {
    if (days.isEmpty()) {
        return DailyGraphTapLayout(
            WeightedColumnLayout.resolve(canvasWidth, 1, null, false),
            0f,
            emptyList(),
            0f,
            canvasHeight,
        )
    }
    val axis = DailyAxisRange.of(days.flatMap(::axisTemps))
    val minTemp = axis.min
    val range = axis.range
    val todayIndex = days.indexOfFirst { it.isToday }.takeIf { it >= 0 }
    val columns = WeightedColumnLayout.resolve(canvasWidth, days.size, todayIndex, widenToday)
    val dayWidth = columns.normalWidth
    val iconSize = (30f * density * scale).coerceAtMost(dayWidth * 0.6f)
    val bottomStack = desktopBottomStack(
        canvasHeight, dayWidth, iconSize, scale, density, measureLowLabelHeight, measureDayLabelHeight,
        measureLowLabelBlankBelow, measureDayLabelBlankAbove, measureDateSubLabelBlankBelow,
    )
    val top = graphTop ?: (2f * scale)
    val bottom = bottomStack.graphBottom
    val graphHeight = (bottom - top).coerceAtLeast(1f)

    fun yAt(temp: Float): Float = top + graphHeight * (1f - (temp - minTemp) / range)

    val iconTops = days.map { day ->
        val lowForLabel = day.lowForLabel() ?: return@map null
        val lowLabelText = formatDayTemp(lowForLabel, day, useCelsius)
        val lowTextHeight = measureLowLabelHeight(lowLabelText, DESKTOP_LOW_TEMP_LABEL_BASE_SP * scale)
        val anchorLow = com.weatherwidget.shared.util.DailyDayValueResolver.iconAnchorLow(
            solidLow = day.solidLow,
            forecastLow = day.forecastLow,
            snapshotLow = day.snapshotLow,
            solidHigh = day.solidHigh,
            snapshotBarDrawn = day.isToday || day.isPast,
        ) ?: lowForLabel
        bottomStack.iconTop(yAt(anchorLow), lowTextHeight)
    }
    return DailyGraphTapLayout(columns, iconSize, iconTops, bottomStack.tapStripHeightPx, canvasHeight)
}

internal fun classifyDailyGraphTapZone(
    tapX: Float,
    tapY: Float,
    columnIndex: Int,
    layout: DailyGraphTapLayout,
): DayClickResolver.DayTapZone {
    val iconTop = layout.iconTops.getOrNull(columnIndex)
    if (iconTop != null) {
        val centerX = layout.columns.centers[columnIndex]
        val half = layout.iconSize / 2f
        if (tapX in (centerX - half)..(centerX + half) && tapY in iconTop..(iconTop + layout.iconSize)) {
            return DayClickResolver.DayTapZone.BOTTOM_ICON
        }
    }
    return when {
        tapY >= layout.canvasHeight - layout.bottomStripHeightPx ->
            DayClickResolver.DayTapZone.BOTTOM_ICON
        // The nav chevrons centre on the canvas midpoint, so this is the line the user sees.
        // Checked after the icon rect above: an icon floated up here is still an aimed tap on a
        // glyph, not a body tap.
        tapY < layout.canvasHeight / 2f -> DayClickResolver.DayTapZone.MAIN_COLUMN_UPPER
        else -> DayClickResolver.DayTapZone.MAIN_COLUMN
    }
}

/** The temperatures this column draws; the y-axis spans exactly these (shared with Android). */
private fun axisTemps(day: DesktopDailyDay): List<Float> =
    com.weatherwidget.shared.daily.DailyAxisTemps.drawn(
        isPast = day.isPast,
        isToday = day.isToday,
        solidHigh = day.solidHigh,
        solidLow = day.solidLow,
        forecastHigh = day.forecastHigh,
        forecastLow = day.forecastLow,
        ghostHigh = day.ghostHigh,
        snapshotHigh = day.snapshotHigh,
        snapshotLow = day.snapshotLow,
        futurePriorBarDrawn = day.futurePriorBarDrawn,
    )

private fun labelSizeFor(dayWidth: Float): Float =
    when {
        dayWidth < 34f -> 9f
        dayWidth < 46f -> 10f
        else -> 11f
    }

/** The printed low for a column — one call so the label, its Y and the tap layout agree. */
private fun DesktopDailyDay.lowForLabel(): Float? =
    com.weatherwidget.shared.util.DailyDayValueResolver.effectiveLowForLabel(
        isToday = isToday,
        solidLow = solidLow,
        forecastLow = forecastLow,
        lowSettled = lowSettled,
        actualLow = actual?.computedLowTemp,
    )

/**
 * A column's temperature label, as Android's daily view (shared TempUtils.formatDayTemp): a future
 * provider forecast prints whole degrees ([DesktopDailyDay.printsWholeDegrees]); today, past days and
 * climate normals show the tenth for any non-whole value.
 */
private fun formatDayTemp(v: Float?, day: DesktopDailyDay, useCelsius: Boolean): String {
    if (v == null) return ""
    return com.weatherwidget.shared.util.TempUtils.formatDayTemp(v, useCelsius, wholeDegrees = day.printsWholeDegrees) ?: ""
}

/** [formatDayTemp] for a column's own high: a climate-normal high keeps its tenth ([DesktopDailyDay.printsWholeHighDegrees]). */
private fun formatHighTemp(v: Float?, day: DesktopDailyDay, useCelsius: Boolean): String {
    if (v == null) return ""
    return com.weatherwidget.shared.util.TempUtils.formatDayTemp(v, useCelsius, wholeDegrees = day.printsWholeHighDegrees) ?: ""
}

/** Temp-label font size: wide 3+ digit temps (100°, 97.7°) draw a further 10% smaller. */
private fun tempFontSize(text: String, base: Float): Float =
    base * (if (DualHighLabel.isWideLabel(text)) DualHighLabel.WIDE_LABEL_FONT_SCALE else 1f)

// Usual gap between a high label's bottom and its bar top, in the same units as `scale`. Fed to
// DualHighLabel.bottomOffsetsDp so an upper (ran-hot) forecast raises by the same room Android
// gives (Android's HIGH_LABEL_OFFSET_DP is 8); pinned labels are unaffected by it.
private const val DUAL_NORMAL_GAP = 3f
