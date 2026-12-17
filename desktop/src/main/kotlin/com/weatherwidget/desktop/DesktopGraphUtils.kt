package com.weatherwidget.desktop

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.shared.graph.CurveMath
import com.weatherwidget.shared.graph.ForecastEvolutionStyle
import com.weatherwidget.shared.graph.GraphRect
import com.weatherwidget.shared.graph.HourlyDayLabelPlacer
import com.weatherwidget.shared.graph.HourlyGraphDefaults
import com.weatherwidget.shared.graph.HourlyFooterLabels
import com.weatherwidget.shared.graph.HourlyFooterLayoutPlanner
import com.weatherwidget.shared.graph.HourlyZoomCurve
import com.weatherwidget.shared.graph.HourlyZoomRules
import com.weatherwidget.shared.graph.NavArrowGeometry
import com.weatherwidget.shared.graph.NowIndicatorGeometry
import com.weatherwidget.shared.graph.ZoomStage
import com.weatherwidget.shared.util.HourLabelFormatter
import com.weatherwidget.util.SunPhase
import com.weatherwidget.util.SunPositionUtils
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import java.time.format.TextStyle as JavaTextStyle

/**
 * Shared utilities for desktop hourly graph renderers (Temperature, Precipitation, CloudCover).
 * Eliminates copy-paste of Catmull-Rom smoothing, hour formatting, and day labels.
 */
internal object DesktopGraphUtils {

    // --- Continuous zoom span model (delegates to :shared HourlyZoomCurve) ----------------------
    const val MIN_BACK_HOURS = HourlyZoomCurve.MIN_BACK_HOURS
    const val MAX_BACK_HOURS = HourlyZoomCurve.MAX_BACK_HOURS
    const val MIN_FORWARD_HOURS = HourlyZoomCurve.MIN_FORWARD_HOURS
    const val MAX_FORWARD_HOURS = HourlyZoomCurve.MAX_FORWARD_HOURS
    const val DEFAULT_ZOOM_FACTOR = HourlyZoomCurve.DEFAULT_ZOOM_FACTOR

    fun backHoursFor(zoomFactor: Float): Int = HourlyZoomCurve.backHoursFor(zoomFactor)

    fun forwardHoursFor(zoomFactor: Float): Int = HourlyZoomCurve.forwardHoursFor(zoomFactor)

    /** Total visible span (back + forward) for a zoom factor. */
    fun totalSpanHoursFor(zoomFactor: Float): Int = HourlyZoomCurve.totalSpanHoursFor(zoomFactor)

    fun navJumpHours(zoomFactor: Float): Int = HourlyZoomCurve.navJumpHours(zoomFactor)

    fun zoomFactorForStage(stage: ZoomStage): Float =
        HourlyZoomCurve.zoomFactorForStage(stage)

    /** A full calendar day: the span a day-click frames in the hourly view. */
    const val DAY_VIEW_SPAN_HOURS = HourlyZoomCurve.DAY_VIEW_SPAN_HOURS

    val dayViewZoomFactor: Float get() = HourlyZoomCurve.dayViewZoomFactor

    /**
     * Once the visible span reaches 2 days, the bottom strip switches from time-of-day labels
     * ("12a/12p") to one date label per day — bare clock labels can't tell you which day a region
     * belongs to.
     *
     * Delegates to the shared rule rather than holding its own number. It used to be an independent
     * `48` compared with `>`, which agreed with Android only because Android's multi-day stage was
     * 72h; a 48h stage would have drawn dates on the phone and clock hours here. Tune it in
     * [HourlyZoomRules.DATE_FOOTER_MIN_SPAN_HOURS], which both platforms read.
     */
    const val DATE_LABEL_SPAN_THRESHOLD_HOURS = HourlyZoomRules.DATE_FOOTER_MIN_SPAN_HOURS

    /** Clock-hour label cadence (must divide 24, since labels gate on `localHour % interval`). */
    fun labelIntervalFor(totalSpanHours: Int): Int = HourlyZoomRules.labelIntervalForSpan(totalSpanHours)

    /**
     * Clock-friendly hour steps for the width-aware cadence, ascending (densest first). Labels count
     * from the window's first hour ([HourlyFooterLabels]), so a step need not divide 24. Finer than
     * [labelIntervalFor]'s ladder (adds 3h and 8h) because the desktop popup is wide enough to use them.
     */
    private val LABEL_INTERVAL_STEPS = intArrayOf(1, 2, 3, 4, 6, 8, 12, 24)

    /**
     * Pixel-budget clock-hour cadence: the densest step (a divisor of 24) whose labels each get at
     * least [minLabelSpacingPx] of horizontal room across [widthPx]. Unlike [labelIntervalFor] this
     * scales with the actual graph width, so a wider popup (or a resized window) shows more markers
     * and a narrow one thins them back out. Falls back to the hours-only table when width/spacing
     * are unknown (<= 0), and to 24h when even that overflows a very narrow window. Pure.
     */
    fun labelIntervalForWidth(spanHours: Int, widthPx: Float, minLabelSpacingPx: Float): Int {
        if (widthPx <= 0f || minLabelSpacingPx <= 0f) return labelIntervalFor(spanHours)
        val maxLabels = (widthPx / minLabelSpacingPx).toInt().coerceAtLeast(1)
        return LABEL_INTERVAL_STEPS.firstOrNull { step -> spanHours / step + 1 <= maxLabels } ?: 24
    }

    /** [HourlyZoomRules.smoothIterationsForSpan], the table the widget's stages read too. */
    fun smoothIterationsFor(totalSpanHours: Int): Int = HourlyZoomRules.smoothIterationsForSpan(totalSpanHours)

    /** Maps a legacy persisted zoom string to a continuous factor (one-time migration on read). */
    fun zoomFactorFromLegacy(level: String?): Float = if (level == "NARROW") 0f else DEFAULT_ZOOM_FACTOR

    // --- Pan / zoom input math ------------------------------------------------------------------
    /** Mouse-wheel zoom step: one notch (scrollDelta.y ≈ ±1) moves the zoom factor ~0.08 of its range. */
    const val ZOOM_SENSITIVITY = 0.08f

    /**
     * Converts a horizontal drag (pixels) into a signed offset change in hours. Dragging right
     * (positive px) reveals earlier times, so the hourly offset decreases — hence the negative sign.
     */
    fun panDeltaHours(dragAmountPx: Float, widthPx: Float, spanHours: Int): Float =
        if (widthPx <= 0f) 0f else -dragAmountPx * (spanHours.toFloat() / widthPx)

    /**
     * Daily snap-step pan: how many whole days an accumulated horizontal drag should step. Dragging
     * right (positive px) reveals earlier days, so the day offset decreases — hence the negative sign.
     * Truncates toward zero, so a partial column doesn't step until a full [dayWidthPx] is crossed.
     * The caller removes the consumed columns via `accum += result * dayWidthPx`.
     */
    fun panDeltaDays(accumPx: Float, dayWidthPx: Float): Int =
        if (dayWidthPx <= 0f) 0 else -(accumPx / dayWidthPx).toInt()

    /**
     * Sub-hour pixel offset that slides the curve smoothly between whole-hour data steps. The data
     * window sits on `round(dragHours)`; this residual fills the fractional part. Across a half-hour
     * boundary the residual flips sign by exactly the per-hour step the data jumps, so the slide stays
     * continuous. [pixelsPerHour] = graphWidth / spanHours in that graph's mapping units.
     */
    fun dragResidualPx(dragHours: Float, pixelsPerHour: Float): Float =
        -(dragHours - dragHours.roundToInt()) * pixelsPerHour

    /**
     * Catmull-Rom tangent computation for smooth curve interpolation. Delegates to the shared
     * [CurveMath] (which works on plain `(x, y)` pairs) so Android and desktop share the same math;
     * only the `Offset`↔`Pair` mapping happens here.
     */
    fun computeTangents(coords: List<Offset>): List<Offset> =
        CurveMath.computeTangents(coords.map { it.x to it.y }).map { Offset(it.first, it.second) }

    /** Builds a cubic Bezier path through coords using Catmull-Rom tangents. */
    fun buildCurve(coords: List<Offset>): Path = Path().apply {
        if (coords.isEmpty()) return@apply
        moveTo(coords[0].x, coords[0].y)
        if (coords.size > 1) {
            val tangents = computeTangents(coords)
            for (i in 0 until coords.size - 1) {
                val cp1x = coords[i].x + tangents[i].x / 3f
                val cp1y = coords[i].y + tangents[i].y / 3f
                val cp2x = coords[i + 1].x - tangents[i + 1].x / 3f
                val cp2y = coords[i + 1].y - tangents[i + 1].y / 3f
                cubicTo(cp1x, cp1y, cp2x, cp2y, coords[i + 1].x, coords[i + 1].y)
            }
        }
    }

    /** Formats an hour (0-23) to short label: "12a", "1p", etc. Delegates to shared [HourLabelFormatter]. */
    fun formatHourLabel(hour: Int): String = HourLabelFormatter.hourLabel(hour)

    /** Compact multi-day footer label: weekday + day-of-month, e.g. 2026-06-11 -> "Wed 11". */
    fun formatDateLabel(date: LocalDate): String = HourLabelFormatter.dateLabel(date)

    /** Whether the visible span is wide enough that the footer labels its points with dates. */
    fun isDateMode(totalSpanHours: Int): Boolean =
        HourlyZoomRules.isDateMode(totalSpanHours.toLong())

    /** A point that gets a footer label: its index in the point list and the text to draw. */
    data class FooterLabel(val index: Int, val text: String)

    /**
     * The footer labels for the bottom strip of the temperature, cloud-cover and precipitation
     * graphs: `:shared` [HourlyFooterLabels.select] from the window's first hour ([windowStartMs]) at
     * the pixel-budget cadence ([labelIntervalForWidth], denser on wide windows). [widthPx]/[minLabelSpacingPx] drive only the
     * clock-hour cadence and are ignored in date mode. Returned sorted by index.
     */
    fun footerLabels(
        points: List<HourlyForecast>,
        windowStartMs: Long,
        totalSpanHours: Int,
        zone: ZoneId,
        widthPx: Float,
        minLabelSpacingPx: Float,
    ): List<FooterLabel> =
        // The selection is `:shared` HourlyFooterLabels (Android's three graphs call it too); only
        // the interval is desktop's own, from the pixel budget.
        HourlyFooterLabels.select(
            pointTimesMs = points.map { it.dateTime },
            windowStartMs = windowStartMs,
            spanHours = totalSpanHours.toLong(),
            interval = labelIntervalForWidth(totalSpanHours, widthPx, minLabelSpacingPx),
            zone = zone,
        ).map { FooterLabel(it.index, it.text) }

    /** Finds the index of the hourly forecast closest to [targetTime]. */
    fun List<HourlyForecast>.indexOfByClosestTime(targetTime: Long): Int {
        var minDiff = Long.MAX_VALUE
        var closestIdx = 0
        forEachIndexed { index, forecast ->
            val diff = abs(forecast.dateTime - targetTime)
            if (diff < minDiff) {
                minDiff = diff
                closestIdx = index
            }
        }
        return closestIdx
    }
}

/**
 * Android-matched temperature-label drop shadow: a solid-black Compose [Shadow] mirroring Android's
 * `setShadowLayer(radius=TEMP_LABEL_SHADOW_RADIUS_DP, dy=TEMP_LABEL_SHADOW_DY_DP, COLOR_SHADOW_SOLID)`.
 * Softer than the old glyph-outline stroke, which read too strong on desktop.
 */
internal fun DrawScope.tempLabelShadow(scale: Float): Shadow = Shadow(
    color = Color(HourlyGraphDefaults.COLOR_SHADOW_SOLID),
    offset = Offset(0f, HourlyGraphDefaults.TEMP_LABEL_SHADOW_DY_DP.dp.toPx() * scale),
    blurRadius = HourlyGraphDefaults.TEMP_LABEL_SHADOW_RADIUS_DP.dp.toPx() * scale,
)

/**
 * Draws [real] with the Android-matched soft drop shadow ([tempLabelShadow]). Re-measures [real]'s
 * own style with the shadow added, so its size / color / font weight are preserved. This is the
 * desktop port of the daily-history high-temp label shadow, using Android's blur rather than a hard
 * glyph outline. Used by both the daily forecast and hourly temperature graphs.
 */
internal fun DrawScope.drawShadowedText(
    measurer: TextMeasurer,
    real: TextLayoutResult,
    topLeft: Offset,
    scale: Float,
) {
    val shadowed = measurer.measure(
        real.layoutInput.text,
        real.layoutInput.style.copy(shadow = tempLabelShadow(scale)),
    )
    drawText(shadowed, topLeft = topLeft)
}

// Thin black outline stroke (fraction of font size) for daily HISTORY temp labels. Larger than
// Android's 0.12 because desktop labels are smaller (14sp), so the same fraction read too faint here.
internal const val OUTLINE_STROKE_FRACTION = 0.18f

/**
 * Draws [real] with a thin black glyph OUTLINE (a stroked copy under the fill), keeping the label
 * crisp over a same-colored bar. Used for daily-view history labels only; today/future use plain
 * [drawText] and the hourly graph uses the softer [drawShadowedText] blur.
 */
internal fun DrawScope.drawOutlinedText(
    measurer: TextMeasurer,
    real: TextLayoutResult,
    topLeft: Offset,
) {
    val strokeWidth = real.layoutInput.style.fontSize.toPx() * OUTLINE_STROKE_FRACTION
    val outline = measurer.measure(
        real.layoutInput.text,
        real.layoutInput.style.copy(color = Color.Black, drawStyle = Stroke(width = strokeWidth)),
    )
    drawText(outline, topLeft = topLeft)
    drawText(real, topLeft = topLeft)
}

// --- Shared hourly-graph footer strip + NOW indicator ------------------------------------------
// The Temperature, Precipitation, and CloudCover graphs all draw an identical bottom strip (hour /
// date labels + weather icons) and NOW indicator (dashed line + label). These live here so the
// three renderers can't drift (a past copy-paste left the precip NOW label half-size). Geometry is
// owned by the shared NowIndicatorGeometry; this file only does the Compose drawing.

/**
 * Footer-band metrics: compact/medium canvases (`< HourlyGraphDefaults.STACKED_FOOTER_MIN_HEIGHT_DP`,
 * shared [HourlyFooterLayoutPlanner]) keep a single inline row sized to the hour-label height; very
 * tall canvases stack the weather icon above the time/date label so both platforms stay consistent.
 */
internal class HourlyFooter(
    val labelFontSize: TextUnit,
    val iconPx: Float,
    val bandHeight: Float,
    val margin: Float,
    val labelHeightPx: Float = bandHeight,
    val stacked: Boolean = false,
    val stackedIconGapPx: Float = 0f,
    val textBlankAboveInkPx: Float = 0f,
    val topGapPx: Float = 0f,
) {
    /** Bottom y of the plot area: canvas height minus the footer band and its top clearance. */
    fun graphBottom(heightPx: Float): Float = heightPx - (margin + bandHeight + topGapPx)

    /** Vertical center of the footer band, where inline labels and icons are anchored. */
    fun bandCenterY(heightPx: Float): Float = heightPx - margin - bandHeight / 2f
}

/** Pure desktop footer sizing (shared policy via [HourlyFooterLayoutPlanner]), used by [hourlyFooter]. */
internal fun computeHourlyFooter(
    labelFontSize: TextUnit,
    iconPx: Float,
    labelHeightPx: Float,
    canvasHeightPx: Float,
    density: Float,
    scale: Float,
    textBlankAboveInkPx: Float = 0f,
): HourlyFooter {
    val stacked = HourlyFooterLayoutPlanner.shouldStack(
        HourlyFooterLayoutPlanner.logicalHeightDp(canvasHeightPx, density),
    )
    val stackedIconGapPx = HourlyGraphDefaults.FOOTER_STACKED_ICON_GAP_DP * density * scale
    val topGapPx = HourlyGraphDefaults.FOOTER_STACKED_TOP_GAP_DP * density * scale
    val bandHeight = HourlyFooterLayoutPlanner.bandHeightPx(
        stacked = stacked,
        drawsIcons = true,
        textHeightPx = labelHeightPx,
        iconSizePx = iconPx,
        stackedIconGapPx = stackedIconGapPx,
        textBlankAboveInkPx = textBlankAboveInkPx,
    )
    return HourlyFooter(
        labelFontSize = labelFontSize,
        iconPx = iconPx,
        bandHeight = bandHeight,
        margin = 0f * scale,
        labelHeightPx = labelHeightPx,
        stacked = stacked,
        stackedIconGapPx = stackedIconGapPx,
        textBlankAboveInkPx = textBlankAboveInkPx,
        topGapPx = topGapPx,
    )
}

/** Measures the footer band once, selecting inline vs. stacked mode from [canvasHeightPx]. */
internal fun DrawScope.hourlyFooter(
    textMeasurer: TextMeasurer,
    scale: Float,
    canvasHeightPx: Float = size.height,
): HourlyFooter {
    val labelFontSize = (12f * scale).sp
    val iconPx = 12.dp.toPx() * scale
    val sample = textMeasurer.measure("12p", TextStyle(fontSize = labelFontSize))
    return computeHourlyFooter(
        labelFontSize = labelFontSize,
        iconPx = iconPx,
        labelHeightPx = sample.size.height.toFloat(),
        canvasHeightPx = canvasHeightPx,
        density = density,
        scale = scale,
        textBlankAboveInkPx = sample.blankAboveInk(),
    )
}

/**
 * Minimum horizontal room one clock-hour footer label needs: its (short) text plus any inline
 * icon footprint (via shared [HourlyFooterLayoutPlanner.slotWidthPx]), plus breathing room.
 * Uses a representative "12p" measure so both footer callers agree without re-measuring every
 * label first.
 */
internal fun DrawScope.footerMinLabelSpacingPx(
    footer: HourlyFooter,
    textMeasurer: TextMeasurer,
    scale: Float,
): Float {
    val sampleTextW = textMeasurer.measure("12p", TextStyle(fontSize = footer.labelFontSize)).size.width.toFloat()
    val gap = 2.dp.toPx() * scale
    val breathing = 12.dp.toPx() * scale
    return HourlyFooterLayoutPlanner.slotWidthPx(
        textWidthPx = sampleTextW,
        iconSizePx = footer.iconPx,
        inlineGapPx = gap,
        stacked = footer.stacked,
    ) + breathing
}

/**
 * The plot bounds and x-axis mapping shared by the cloud-cover and precipitation graphs (the
 * temperature graph computes the same geometry too). Only the per-graph y-mapping (`yAt`, which
 * scales by cloud `topScale` vs precip `yScaleMax`) and the `coords` it produces differ, so those
 * stay at each call site.
 *
 * [xAtTime]/[xAt] map by the actual data span (first..last point) rather than the window, so the
 * rightmost hourly point lands on the right edge and the curve fills the full width. NOW and labels
 * route through [xAtTime] too, so they stay aligned; the window stays the visibility gate at the
 * call site.
 */
internal class HourlyGraphCanvasGeometry(
    val w: Float,
    val h: Float,
    val graphTop: Float,
    val graphBottom: Float,
    val graphHeight: Float,
    val footer: HourlyFooter,
    val xAtTime: (Long) -> Float,
    val xAt: (Int) -> Float,
)

internal fun DrawScope.hourlyGraphCanvasGeometry(
    points: List<HourlyForecast>,
    textMeasurer: TextMeasurer,
    scale: Float,
    dragHours: Float,
): HourlyGraphCanvasGeometry {
    val w = size.width
    val h = size.height
    val graphTop = 38.dp.toPx() * scale
    val footer = hourlyFooter(textMeasurer, scale)
    val graphBottom = footer.graphBottom(h)
    val graphHeight = (graphBottom - graphTop).coerceAtLeast(1f)

    val dataStart = points.first().dateTime
    val dataEnd = points.last().dateTime
    val dataSpan = (dataEnd - dataStart).coerceAtLeast(1L).toFloat()
    val dragResidualPx = DesktopGraphUtils.dragResidualPx(dragHours, w * 3_600_000f / dataSpan)
    val xAtTime: (Long) -> Float = { t -> (((t - dataStart).toFloat() / dataSpan * w) + dragResidualPx).coerceIn(-w, 2 * w) }
    val xAt: (Int) -> Float = { i -> xAtTime(points[i].dateTime) }

    return HourlyGraphCanvasGeometry(w, h, graphTop, graphBottom, graphHeight, footer, xAtTime, xAt)
}

/**
 * Draws the bottom strip: hour (or per-day date) labels plus the day/night-tinted weather icon at
 * each labeled point. Which points get a label is decided by [DesktopGraphUtils.footerLabels]; this
 * only positions and paints. [painters] is one painter per point (a null entry simply skips the
 * icon). [xAt] maps a point index to its x.
 */
internal fun DrawScope.drawHourlyFooterStrip(
    points: List<HourlyForecast>,
    windowStartMs: Long,
    painters: List<Painter?>,
    totalSpanHours: Int,
    latitude: Double,
    longitude: Double,
    footer: HourlyFooter,
    widthPx: Float,
    heightPx: Float,
    textMeasurer: TextMeasurer,
    scale: Float,
    xAt: (Int) -> Float,
) {
    val labelStyle = TextStyle(fontSize = footer.labelFontSize, color = Color.Gray)
    val minSpacing = footerMinLabelSpacingPx(footer, textMeasurer, scale)
    val measured = DesktopGraphUtils.footerLabels(points, windowStartMs, totalSpanHours, ZoneId.systemDefault(), widthPx, minSpacing)
        .map { it to textMeasurer.measure(it.text, labelStyle) }

    // In multi-day date mode the one-label-per-day strip crowds at wide zoom (e.g. a 30-day zoom-out
    // packs ~30 "Wed 11" labels). When the labels plus their weather icons would collide, drop the
    // icons and slant the dates like the forecast-history x-axis so they stay readable. Clock-hour
    // mode (≤2-day spans) keeps its horizontal labels + icons untouched.
    if (DesktopGraphUtils.isDateMode(totalSpanHours) && footerLabelsWouldOverlap(measured, footer, scale, xAt)) {
        // Each label is right-anchored at its tick and rotated like the forecast-history x-axis. That
        // rotation swings the label's lower-left corner ~width*sin(slant) BELOW the pivot, so the
        // pivot baseline must sit that far above the canvas bottom or the text clips off-screen.
        val slantRad = abs(ForecastEvolutionStyle.X_LABEL_SLANT_DEG) * (PI.toFloat() / 180f)
        val maxDownSwing = measured.maxOf { it.second.size.width } * sin(slantRad)
        val baseline = heightPx - maxDownSwing - footer.margin - 2.dp.toPx() * scale
        for ((label, layout) in measured) {
            val x = xAt(label.index)
            rotate(ForecastEvolutionStyle.X_LABEL_SLANT_DEG, pivot = Offset(x, baseline)) {
                drawText(layout, topLeft = Offset(x - layout.size.width, baseline - layout.size.height))
            }
        }
        return
    }

    val band = HourlyFooterLayoutPlanner.verticalBand(
        heightPx = heightPx,
        textAscent = -footer.labelHeightPx,
        textDescent = 0f,
        iconSizePx = footer.iconPx,
        stackedIconGapPx = footer.stackedIconGapPx,
        footerBottomInsetPx = footer.margin,
        stacked = footer.stacked,
        drawsIcons = true,
        textBlankAboveInkPx = footer.textBlankAboveInkPx,
    )
    val inlineGap = 2.dp.toPx() * scale

    for ((label, textLayout) in measured) {
        val i = label.index
        val p = points[i]
        val localZdt = Instant.ofEpochMilli(p.dateTime).atZone(ZoneId.systemDefault()).toLocalDateTime()
        val x = xAt(i)

        val textW = textLayout.size.width.toFloat()
        val textH = textLayout.size.height.toFloat()

        // Inline mode drops the rightmost icon so it doesn't spill past the right edge;
        // stacked mode centers the icon over the label so every tick keeps its icon.
        val isLastInline = !footer.stacked &&
            (i == points.lastIndex || (x + (textW + 14.dp.toPx() * scale) / 2f > widthPx))
        val drawIcon = !isLastInline && painters[i] != null
        val edgeMargin = if (drawIcon && !footer.stacked) 2f * scale else 4f * scale
        val slot = HourlyFooterLayoutPlanner.placeSlot(
            centerX = x,
            textWidthPx = textW,
            textHeightPx = textH,
            iconSizePx = footer.iconPx,
            inlineGapPx = inlineGap,
            widthPx = widthPx,
            edgeMarginPx = edgeMargin,
            band = band,
            stacked = footer.stacked,
            drawIcon = drawIcon,
        )

        drawText(textLayout, topLeft = Offset(slot.textLeftPx, slot.textTopPx))

        slot.iconBounds?.let { iconBounds ->
            painters[i]?.let { painter ->
                val sunInfo = SunPositionUtils.getSunInfo(localZdt, latitude, longitude)
                val flags = WeatherIcon.getConditionFlags(p.condition, isNight = sunInfo.isNight).copy(
                    isTwilight = sunInfo.phase == SunPhase.TWILIGHT
                )
                val filter = if (!flags.isRainy && !flags.isMixed) {
                    val tint = when {
                        flags.isNight -> Color(HourlyGraphDefaults.ICON_TINT_NIGHT)
                        flags.isTwilight -> Color(HourlyGraphDefaults.ICON_TINT_TWILIGHT)
                        flags.isSunny -> Color(HourlyGraphDefaults.ICON_TINT_SUNNY)
                        else -> Color(HourlyGraphDefaults.ICON_TINT_DEFAULT)
                    }
                    ColorFilter.tint(tint)
                } else {
                    null
                }
                translate(iconBounds.left, iconBounds.top) {
                    with(painter) { draw(size = Size(iconBounds.width, iconBounds.height), colorFilter = filter) }
                }
            }
        }
    }
}

/**
 * Whether the horizontal date-label strip (each label centered on its day, with its weather icon
 * beside or stacked above it) would collide. Compares each label's full horizontal footprint via
 * shared [HourlyFooterLayoutPlanner.slotWidthPx] against the spacing between adjacent day
 * positions. True triggers the slanted, icon-less fallback.
 */
private fun DrawScope.footerLabelsWouldOverlap(
    measured: List<Pair<DesktopGraphUtils.FooterLabel, TextLayoutResult>>,
    footer: HourlyFooter,
    scale: Float,
    xAt: (Int) -> Float,
): Boolean {
    if (measured.size < 2) return false
    val gap = 2.dp.toPx() * scale
    val pad = 4.dp.toPx() * scale
    val entries = measured
        .map { (label, layout) ->
            xAt(label.index) to HourlyFooterLayoutPlanner.slotWidthPx(
                textWidthPx = layout.size.width.toFloat(),
                iconSizePx = footer.iconPx,
                inlineGapPx = gap,
                stacked = footer.stacked,
            )
        }
        .sortedBy { it.first }
    for (k in 0 until entries.size - 1) {
        val (x1, fp1) = entries[k]
        val (x2, fp2) = entries[k + 1]
        if (x2 - x1 < (fp1 + fp2) / 2f + pad) return true
    }
    return false
}

/** Draws the dashed vertical NOW line (drawn early, behind labels). [markerX] = xAtTime(now). */
internal fun DrawScope.drawNowLine(markerX: Float, graphTop: Float, graphHeight: Float, scale: Float) {
    val line = NowIndicatorGeometry.computeNowLine(graphTop, graphHeight)
    drawLine(
        color = Color(HourlyGraphDefaults.COLOR_CURRENT_TIME),
        start = Offset(markerX, line.lineTop),
        end = Offset(markerX, line.lineBottom),
        strokeWidth = HourlyGraphDefaults.CURRENT_TIME_STROKE_DP.dp.toPx() * scale,
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(
            HourlyGraphDefaults.CURRENT_TIME_DASH_ON_DP.dp.toPx() * scale,
            HourlyGraphDefaults.CURRENT_TIME_DASH_OFF_DP.dp.toPx() * scale
        ))
    )
}

/**
 * The NOW line as veto bounds for the free-floating label searches, or empty when [markerX] is null
 * (indicator off-window). Mirrors Android's `nowLineVeto()`; both route through
 * [NowIndicatorGeometry.nowLineBounds] so a label can never cross the line on one platform and clear
 * it on the other. Pass as `vetoBounds`, not `drawnBounds` — it blocks overlap without repelling.
 */
internal fun DrawScope.nowLineVetoBounds(
    markerX: Float?,
    graphTop: Float,
    graphHeight: Float,
    scale: Float,
): List<GraphRect> {
    if (markerX == null) return emptyList()
    return listOf(
        NowIndicatorGeometry.nowLineBounds(
            nowX = markerX,
            graphTop = graphTop,
            graphHeight = graphHeight,
            halfWidthPx =
                (HourlyGraphDefaults.CURRENT_TIME_STROKE_DP.dp.toPx() * scale).coerceAtLeast(1f),
        ),
    )
}

/**
 * The nav arrows as veto bounds for the free-floating label searches. Desktop's `NavArrow` is a
 * Compose `IconButton` overlaid on the graph as a sibling of the plot in the same full-size `Box`,
 * so it shares this coordinate space but is invisible to everything the graph draws — see
 * [NavArrowGeometry].
 *
 * Both arrows are always rendered on desktop (a disabled one is drawn at alpha 0.18, not removed),
 * so there is no visibility gate here.
 *
 * The button is [NAV_ARROW_WIDTH_DP] wide and `fillMaxHeight()`, but only the centred
 * [NAV_ARROW_ICON_DP] chevron is inked. Veto the icon's band, not the button's: a full-height veto
 * column at both edges would evict every edge anchor the finder has and be worse than the overlap it
 * is meant to prevent.
 */
internal fun DrawScope.navArrowVetoBounds(
    plot: GraphRect,
    scale: Float,
): List<GraphRect> =
    NavArrowGeometry.arrowBounds(
        plot = plot,
        density = 1f, // unused: both dimensions are supplied explicitly below
        visibility = NavArrowGeometry.Visibility.BOTH,
        widthPx = NAV_ARROW_WIDTH_DP.dp.toPx() * scale,
        heightPx = NAV_ARROW_ICON_DP.dp.toPx() * scale,
    )

/** Mirrors `NavArrow`'s `Modifier.width(28.dp)` in Main.kt. */
internal const val NAV_ARROW_WIDTH_DP = 28f

/** Compose `Icon`'s default size — the actual inked height of the chevron inside the button. */
internal const val NAV_ARROW_ICON_DP = 24f

/**
 * Draws the full-size "NOW" label (drawn last, on top). Below-first, collision-aware placement
 * against [drawnLabels] via NowIndicatorGeometry; appends its box to [drawnLabels] when placed.
 */
internal fun DrawScope.drawNowLabel(
    markerX: Float,
    graphTop: Float,
    graphHeight: Float,
    scale: Float,
    textMeasurer: TextMeasurer,
    drawnLabels: MutableList<Rect>,
) {
    val style = TextStyle(
        fontSize = (14f * HourlyGraphDefaults.NOW_LABEL_TO_TEMP_RATIO * scale).sp,
        color = Color(HourlyGraphDefaults.COLOR_NOW_LABEL),
        shadow = Shadow(
            color = Color(HourlyGraphDefaults.COLOR_SHADOW_LIGHT),
            offset = Offset(0f, 0f),
            blurRadius = HourlyGraphDefaults.SHADOW_RADIUS_LIGHT_DP.dp.toPx() * scale,
        ),
    )
    val layout = textMeasurer.measure("NOW", style)
    val labelW = layout.size.width.toFloat()
    val labelH = layout.size.height.toFloat()

    // Compose drawText is top-left anchored, so treat the measured box's bottom as the baseline:
    // fontAscent = -height, fontDescent = 0 -> box.top is the top-left y.
    val placement = NowIndicatorGeometry.computeNowLabel(
        nowX = markerX,
        graphTop = graphTop,
        graphHeight = graphHeight,
        labelWidth = labelW,
        fontAscent = -labelH,
        fontDescent = 0f,
        drawnBounds = drawnLabels.map { GraphRect(it.left, it.top, it.right, it.bottom) },
        dpToPx = { it.dp.toPx() * scale },
    )
    placement?.let {
        drawText(layout, topLeft = Offset(it.box.left, it.box.top))
        drawnLabels.add(Rect(Offset(it.box.left, it.box.top), Size(labelW, labelH)))
    }
}

/**
 * Draws the left/right edge day-of-week labels ("Mon"/"Tue"), today highlighted. Placement is
 * shared with Android via [HourlyDayLabelPlacer] (scans top-to-bottom within `[graphTop, graphBottom]`,
 * collision-aware against [occupied] with a `4 * scale` cushion, and appends the chosen boxes).
 * Shared by all three hourly graphs; the temperature graph uses a larger [dayLabelFontSp] (14) than
 * the cloud/precip graphs (10), so the font size is a parameter.
 */
internal fun DrawScope.drawDayLabels(
    firstDateTime: LocalDateTime,
    lastDateTime: LocalDateTime,
    currentTime: LocalDateTime,
    graphTop: Float,
    graphBottom: Float,
    textMeasurer: TextMeasurer,
    occupied: MutableList<Rect>,
    scale: Float,
    dayLabelFontSp: Float,
    extraObstacles: List<GraphRect> = emptyList(),
    curveSeries: List<List<Pair<Float, Float>>> = emptyList(),
) {
    fun styleFor(isToday: Boolean) = TextStyle(
        fontSize = (dayLabelFontSp * scale).sp,
        color = if (isToday) Color.Yellow.copy(alpha = 0.9f) else Color.White.copy(alpha = 0.45f),
    )
    val layouts = HashMap<Pair<String, Boolean>, TextLayoutResult>(2)
    fun layoutFor(text: String, isToday: Boolean): TextLayoutResult =
        layouts.getOrPut(text to isToday) { textMeasurer.measure(text, styleFor(isToday)) }

    val placements = HourlyDayLabelPlacer.computePlacements(
        firstDateTime = firstDateTime,
        lastDateTime = lastDateTime,
        currentTime = currentTime,
        widthPx = size.width,
        graphTop = graphTop,
        graphBottom = graphBottom,
        measureText = { text, isToday -> layoutFor(text, isToday).size.width.toFloat() },
        metricsFor = { isToday ->
            val h = layoutFor("Wed", isToday).size.height.toFloat()
            HourlyDayLabelPlacer.FontMetrics(ascent = -h, descent = 0f)
        },
        obstacles = occupied.map { GraphRect(it.left, it.top, it.right, it.bottom) } + extraObstacles,
        obstaclePadPx = 4f * scale,
        curveSeries = curveSeries,
        curvePadPx = HourlyDayLabelPlacer.CURVE_PAD_DP * scale,
    )
    placements.forEach { placement ->
        val layout = layoutFor(placement.text, placement.isToday)
        val rect = Rect(
            left = placement.bounds.left,
            top = placement.bounds.top,
            right = placement.bounds.right,
            bottom = placement.bounds.bottom,
        )
        drawText(layout, topLeft = rect.topLeft)
        occupied.add(rect)
    }
}

/**
 * The byte-identical tail block shared by the cloud-cover and precipitation graphs: edge day labels
 * (suppressed in multi-day date mode), the bottom hour/date + icon strip, and the NOW label drawn
 * last (on top), collision-aware against [drawnLabels].
 *
 * The temperature graph intentionally does NOT use this — it interleaves its fetch-dot rings between
 * the footer strip and the NOW label, so combining would reorder its drawing.
 */
internal fun DrawScope.drawDayLabelsFooterAndNow(
    points: List<HourlyForecast>,
    painters: List<Painter?>,
    totalSpanHours: Int,
    latitude: Double,
    longitude: Double,
    footer: HourlyFooter,
    widthPx: Float,
    heightPx: Float,
    textMeasurer: TextMeasurer,
    scale: Float,
    now: Long,
    markerX: Float,
    graphTop: Float,
    graphHeight: Float,
    windowStart: Long,
    windowEnd: Long,
    drawnLabels: MutableList<Rect>,
    xAt: (Int) -> Float,
    curveSeries: List<List<Pair<Float, Float>>> = emptyList(),
) {
    // Multi-day spans label the footer with dates instead of times; suppress the redundant interior
    // edge day-labels then (parity with the temperature graph).
    if (!DesktopGraphUtils.isDateMode(totalSpanHours)) {
        val zone = ZoneId.systemDefault()
        val plotBottom = graphTop + graphHeight
        drawDayLabels(
            firstDateTime = Instant.ofEpochMilli(windowStart).atZone(zone).toLocalDateTime(),
            lastDateTime = Instant.ofEpochMilli(windowEnd).atZone(zone).toLocalDateTime(),
            currentTime = Instant.ofEpochMilli(now).atZone(zone).toLocalDateTime(),
            graphTop = graphTop,
            graphBottom = plotBottom,
            textMeasurer = textMeasurer,
            occupied = drawnLabels,
            scale = scale,
            dayLabelFontSp = 10f,
            extraObstacles = navArrowVetoBounds(GraphRect(0f, graphTop, widthPx, plotBottom), scale),
            curveSeries = curveSeries,
        )
    }
    drawHourlyFooterStrip(points, windowStart, painters, totalSpanHours, latitude, longitude, footer, widthPx, heightPx, textMeasurer, scale, xAt)
    if (now in windowStart..windowEnd) {
        drawNowLabel(markerX, graphTop, graphHeight, scale, textMeasurer, drawnLabels)
    }
}


/**
 * Calls [draw] once per [com.weatherwidget.shared.graph.StaleForecastSpans] span, clipped to it,
 * with the alpha to draw the forecast line at (dimmed over stale hours). Android's counterpart is
 * `StaleSpanDrawing.forEachSpan`. Paths are never split, so dashes and curve shape are unchanged.
 */
internal inline fun DrawScope.forEachStaleSpan(
    xs: List<Float>,
    stale: List<Boolean>,
    draw: (alpha: Float) -> Unit,
) {
    val spans = com.weatherwidget.shared.graph.StaleForecastSpans.spans(xs, stale, 0f, size.width)
    if (spans.size == 1 && !spans[0].stale) {
        draw(1f)
        return
    }
    for (span in spans) {
        clipRect(left = span.start, top = 0f, right = span.end, bottom = size.height) {
            draw(if (span.stale) com.weatherwidget.shared.graph.StaleForecastSpans.DIM_ALPHA_FACTOR else 1f)
        }
    }
}
