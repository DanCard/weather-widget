package com.weatherwidget.shared.graph

import com.weatherwidget.shared.util.TempUtils
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

/**
 * Pure, platform-free formatting + placement for the "+0.4 from forecast" delta label drawn on the
 * zoomed-in hourly temperature graph. The number itself is the resolver's `appliedDelta` (observed
 * minus forecast, measured on one forecast run, the same value that shifts the ghost line and fills
 * the daily view's today column); this object owns how it reads, what color it is, when it shows, and
 * where it sits — so Android and desktop stay pixel-consistent.
 *
 * - **Text**: signed, one decimal, e.g. `+0.4 from forecast`, `-1.2 from forecast`. A delta that
 *   rounds to zero (e.g. `+0.0 from forecast`) is never shown — see [isZero]. The number and the
 *   caption are two runs sharing one baseline: the caption is drawn at [SUFFIX_FONT_SCALE] of the
 *   number's size (see [segments]) so it reads as a label rather than competing with the value.
 * - **Color**: the thermostat gradient ([TemperatureColorModel]) evaluated at the *current* temperature,
 *   so the label harmonizes with the curve color at "now".
 * - **Visibility**: the narrow AND the 24 h view, gated by [DELTA_LABEL_MAX_HOURS_SPAN] (25 h — admits a
 *   full-day window, excludes the 3-day view), and only when a delta exists. This is intentionally wider
 *   than the fetch-dot age gate ([FetchDotLabel.AGE_LABEL_MAX_HOURS_SPAN], 12 h): "is this fresh enough to
 *   show an age?" and "is this zoomed in enough for a forecast comparison?" are different questions.
 * - **Position**: dropped into empty space — a vertical band in the plot, preferring the visual center,
 *   that clears both the temperature curve and every already-placed label/icon/fetch-dot.
 *
 * Each platform supplies its own measured [Metrics] (from its staleness paint) and a sampler of every
 * curve drawn at a given x, so this stays free of android.graphics / Compose types.
 */
object ForecastDeltaLabel {
    const val SUFFIX = " from forecast"
    const val COMPACT_CAPTION = "fcst"

    /**
     * Size of the caption run ("from forecast") relative to the numeric run. The number carries the
     * comparison, so the caption is drawn 30% smaller; both runs share the label baseline. Platform
     * renderers multiply their staleness/age paint size by this, so Android and desktop stay in step.
     */
    const val SUFFIX_FONT_SCALE = 0.7f

    /**
     * The label split into its two differently-sized runs: the signed [value] at the base size and
     * the [suffix] caption at [SUFFIX_FONT_SCALE] of it. Callers measure/draw each run separately
     * (see `TemperatureGraphAnnotationRenderer.placeForecastDeltaLabel` on Android and the delta
     * label in desktop `TemperatureGraph.kt`), keeping one baseline and one combined-width box.
     */
    data class Segments(val value: String, val suffix: String)

    /**
     * What a render did with the label, for tests and diagnostics: "drawn", a [hiddenReason], or
     * "no_empty_band". [valueText] is what was or would have been drawn. [expectedTempsByHour] is the
     * ghost line at each hour mark, where the platform reports it. [box] is the drawn bounding box
     * in canvas-local pixels when [reason] is "drawn".
     */
    data class Outcome(
        val reason: String,
        val valueText: String?,
        val suffixText: String?,
        val expectedTempsByHour: Map<Long, Float> = emptyMap(),
        val box: GraphRect? = null,
    )

    /**
     * Structured, unit-aware facts behind the "+1.2 from forecast" label for hover/tap explanations.
     * User-facing prose templates live at each platform boundary (desktop English, Android strings)
     * rather than in `:shared`, mirroring [FetchDotLabel.AgeDetails].
     */
    data class DeltaDetails(
        val deltaLabel: String,
        val observedTempText: String,
        val forecastTempText: String,
        val calculationDeltaText: String,
        val observedTimeText: String?,
        val forecastAnchorTimeText: String?,
        val forecastSourceName: String,
        val actualsSourceName: String,
    )

    /**
     * Builds the structured calculation facts for a forecast delta label. Uses 1 decimal place when
     * `round1(observed) - round1(forecast) == round1(delta)`, and automatically switches the three
     * calculation operands to 2 decimal places when 1-decimal rounding would make the subtraction
     * look off by 0.1° (while [DeltaDetails.deltaLabel] always matches the hovered label).
     */
    fun deltaDetails(
        deltaF: Float,
        observedTempF: Float,
        forecastTempF: Float,
        observedAtMs: Long?,
        forecastSourceName: String,
        actualsSourceName: String,
        useCelsius: Boolean,
        forecastAnchorTimeMs: Long? = observedAtMs,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): DeltaDetails? {
        if (!deltaF.isFinite() || !observedTempF.isFinite() || !forecastTempF.isFinite()) return null
        val obsDisp = TempUtils.display(observedTempF, useCelsius)
        val fcstDisp = TempUtils.display(forecastTempF, useCelsius)
        val deltaDisp = TempUtils.displayDelta(deltaF, useCelsius)

        val obsTenths = round(obsDisp * 10f).toInt()
        val fcstTenths = round(fcstDisp * 10f).toInt()
        val deltaTenths = round(deltaDisp * 10f).toInt()
        val useTwoDecimals = (obsTenths - fcstTenths) != deltaTenths

        fun formatFixed(value: Float, decimals: Int, signed: Boolean): String {
            val scale = if (decimals == 2) 100 else 10
            val scaled = round(value * scale).toInt()
            val mag = abs(scaled)
            val sign = when {
                scaled < 0 -> "-"
                signed -> "+"
                else -> ""
            }
            val frac = (mag % scale).toString().padStart(decimals, '0')
            return "$sign${mag / scale}.$frac°"
        }

        val decimals = if (useTwoDecimals) 2 else 1
        val deltaLabel = "${formatValue(deltaF, useCelsius)}°"

        fun formatClock(ms: Long): String? = runCatching {
            val zoned = Instant.ofEpochMilli(ms).atZone(zoneId)
            val clock = zoned.format(DateTimeFormatter.ofPattern("h:mm", locale))
            val amPm = zoned.format(DateTimeFormatter.ofPattern("a", locale)).lowercase(locale)
            "$clock $amPm"
        }.getOrNull()

        val observedTimeText = observedAtMs?.takeIf { it > 0L }?.let(::formatClock)
        val forecastAnchorTimeText = forecastAnchorTimeMs
            ?.takeIf { it > 0L && it != observedAtMs }
            ?.let(::formatClock)

        return DeltaDetails(
            deltaLabel = deltaLabel,
            observedTempText = formatFixed(obsDisp, decimals, signed = false),
            forecastTempText = formatFixed(fcstDisp, decimals, signed = false),
            calculationDeltaText = formatFixed(deltaDisp, decimals, signed = true),
            observedTimeText = observedTimeText,
            forecastAnchorTimeText = forecastAnchorTimeText,
            forecastSourceName = forecastSourceName,
            actualsSourceName = actualsSourceName,
        )
    }

    fun segments(delta: Float, useCelsius: Boolean, suffix: String = SUFFIX): Segments =
        Segments(formatValue(delta, useCelsius), suffix)

    /**
     * Show the label for windows up to this span: admits the narrow view and the 24 h view (span 24 h),
     * excludes the 3-day view (span 72 h). Deliberately wider than the 12 h fetch-dot age gate.
     */
    const val DELTA_LABEL_MAX_HOURS_SPAN = 25L

    /**
     * Number of x-anchors tried, in order; the first that yields any clear band wins (center first).
     * [DominantStationLabel] deliberately takes the opposite preference (left/right edges first, plus
     * a left-hugging lead anchor) so the two labels drift to opposite ends of an empty plot instead of
     * landing shoulder-to-shoulder.
     */
    val X_FRACTIONS = listOf(0.5f, 0.35f, 0.65f, 0.22f, 0.78f)

    /** Vertical search resolution: candidate top positions stepped through the plot band. */
    const val VERTICAL_STEPS = GraphEmptySpaceFinder.VERTICAL_STEPS

    fun format(delta: Float, useCelsius: Boolean, suffix: String = SUFFIX): String {
        return formatValue(delta, useCelsius) + suffix
    }

    /**
     * True when the delta formats to zero (e.g. `+0.0 from forecast` / `-0.0 from forecast`).
     * A zero delta carries no comparison information, so the on-graph label is suppressed.
     */
    fun isZero(delta: Float, useCelsius: Boolean): Boolean {
        val displayDelta = TempUtils.displayDelta(delta, useCelsius)
        return round(displayDelta * 10f).toInt() == 0
    }

    /**
     * Why the label is not drawn, or null when it should be placed. Checked in this order, so the
     * reason reported is the first that applies. "no_empty_band" comes later, from [place].
     */
    fun hiddenReason(
        delta: Float?,
        fetchDotX: Float?,
        graphWidthPx: Float,
        currentTemp: Float?,
        hourCount: Int,
        spanHours: Long,
        useCelsius: Boolean,
    ): String? =
        when {
            delta == null -> "no_delta"
            fetchDotX == null || fetchDotX < 0f || fetchDotX > graphWidthPx -> "fetch_dot_offscreen"
            currentTemp == null -> "no_current_temp"
            hourCount < 2 -> "too_few_hours"
            isZero(delta, useCelsius) -> "zero_delta"
            spanHours > DELTA_LABEL_MAX_HOURS_SPAN -> "span_too_wide"
            else -> null
        }

    /** Signed numeric portion, shared by the one-line hourly label and multi-line daily overlay. */
    fun formatValue(delta: Float, useCelsius: Boolean): String {
        // The delta is a temperature *difference* in °F: convert by scaling only (no −32 offset).
        val displayDelta = TempUtils.displayDelta(delta, useCelsius)
        val tenths = round(displayDelta * 10f).toInt() // round-half-up at the tenths place
        val sign = if (tenths >= 0) "+" else "-"
        val mag = abs(tenths)
        return "$sign${mag / 10}.${mag % 10}"
    }

    /**
     * Neutral white ([com.weatherwidget.shared.util.WeatherColors.FORECAST_NEUTRAL]), matching the
     * forecast curve/labels and avoiding cold-blue (`#5AC8FA`) collisions with the cyan dew-point
     * curve (`plans/261227-dew-point-and-dense-fog-header-icon.md`).
     */
    fun colorArgb(currentTemp: Float): Int = com.weatherwidget.shared.util.WeatherColors.FORECAST_NEUTRAL

    /** Text metrics from the platform's staleness paint. [ascent] is negative, [descent] positive. */
    data class Metrics(val width: Float, val ascent: Float, val descent: Float) {
        val height: Float get() = descent - ascent
    }

    /**
     * A placed label, in both coordinate conventions: [centerX] + [baselineY] for a center-aligned
     * Android `Canvas.drawText`, and [box] (top-left) for Compose `drawText(topLeft = box.topLeft)`.
     */
    data class Placement(
        val text: String,
        val centerX: Float,
        val baselineY: Float,
        val box: GraphRect,
        val colorArgb: Int,
    )

    /**
     * Font scales tried in order when the full-size label finds no empty band (the wide view packs
     * enough numbers that the delta caption no longer fits). Mirrors [DominantStationLabel].
     */
    val FALLBACK_FONT_SCALES = listOf(1.0f, 0.8f, 0.6f)

    /** A [Placement] plus the [fontScale] from [FALLBACK_FONT_SCALES] that produced it. */
    data class ScaledPlacement(val placement: Placement, val fontScale: Float)

    /**
     * [place] with the [FALLBACK_FONT_SCALES] fallback: tries each scale in order and returns the
     * first that fits, or null when none does. The platform supplies [metricsForScale] (re-measured
     * runs for that scale) and draws with the returned [ScaledPlacement.fontScale].
     */
    fun placeWithFontFallback(
        delta: Float?,
        currentTemp: Float?,
        spanHours: Long,
        plot: GraphRect,
        drawnBounds: List<GraphRect>,
        curveYsAt: (Float) -> List<Float>,
        metricsForScale: (Float) -> Metrics,
        padPx: Float,
        useCelsius: Boolean,
        suffix: String = SUFFIX,
        maxSpanHours: Long = DELTA_LABEL_MAX_HOURS_SPAN,
        vetoBounds: List<GraphRect> = emptyList(),
        fontScales: List<Float> = FALLBACK_FONT_SCALES,
    ): ScaledPlacement? {
        for (scale in fontScales) {
            val placement =
                place(
                    delta = delta,
                    currentTemp = currentTemp,
                    spanHours = spanHours,
                    plot = plot,
                    drawnBounds = drawnBounds,
                    curveYsAt = curveYsAt,
                    metrics = metricsForScale(scale),
                    padPx = padPx,
                    useCelsius = useCelsius,
                    suffix = suffix,
                    maxSpanHours = maxSpanHours,
                    vetoBounds = vetoBounds,
                )
            if (placement != null) return ScaledPlacement(placement, scale)
        }
        return null
    }

    /**
     * Resolves the label, or null when it should not be drawn (no delta / current temp, window too wide,
     * or no empty band fits). [plot] is the curve-drawing area (exclude the footer). [drawnBounds] are
     * obstacles already on the canvas (labels, icons, fetch-dot). [curveYsAt] returns the y of every line
     * drawn at a given x — see [GraphEmptySpaceFinder.find] for why that must be plural. [padPx] is the
     * minimum clearance kept on all sides. [vetoBounds] are draw-over-nothing obstacles that exert no
     * repulsion — the NOW indicator line; see [GraphEmptySpaceFinder.find].
     */
    fun place(
        delta: Float?,
        currentTemp: Float?,
        spanHours: Long,
        plot: GraphRect,
        drawnBounds: List<GraphRect>,
        curveYsAt: (Float) -> List<Float>,
        metrics: Metrics,
        padPx: Float,
        useCelsius: Boolean,
        suffix: String = SUFFIX,
        maxSpanHours: Long = DELTA_LABEL_MAX_HOURS_SPAN,
        vetoBounds: List<GraphRect> = emptyList(),
    ): Placement? {
        if (delta == null || currentTemp == null) return null
        if (isZero(delta, useCelsius)) return null
        if (spanHours > maxSpanHours) return null

        val slot =
            GraphEmptySpaceFinder.find(
                plot = plot,
                drawnBounds = drawnBounds,
                curveYsAt = curveYsAt,
                metrics = GraphEmptySpaceFinder.Metrics(metrics.width, metrics.ascent, metrics.descent),
                padPx = padPx,
                xFractions = X_FRACTIONS,
                vetoBounds = vetoBounds,
            ) ?: return null

        return Placement(
            text = format(delta, useCelsius, suffix),
            centerX = slot.centerX,
            baselineY = slot.baselineY,
            box = slot.box,
            colorArgb = colorArgb(currentTemp),
        )
    }
}
