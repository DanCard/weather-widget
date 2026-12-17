package com.weatherwidget.shared.fog

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The fog ellipse over a daily bar's cold end, planned once for Android (`DailyBarRenderer`) and
 * desktop (`DailyForecastGraph`); a platform only fills each [Oval] in order
 * (plans/261111-daily-bar-morning-fog.md, user 2026-11-11: "A2", an ellipse, see-through, wider than the
 * bar, drawn over it).
 *
 * The ellipse runs from just below the low up past the burn-off temperature, at least a circle so a short
 * patch shows, at most the whole bar. It is [LAYERS] nested translucent ellipses — densest low in the
 * middle, soft at the rim and fading toward the top ([TOP_SHRINK]) — instead of a gradient shader, which
 * Samsung launchers flattened (6deaeece). Their combined alpha where all overlap is [FogOpacity.alpha].
 */
object FogPatch {

    data class Oval(val left: Float, val top: Float, val right: Float, val bottom: Float, val argb: Int)

    /** Visual footprint and rim softness for a given fog intensity (plans/261215-tiered-dense-fog-indicators.md). */
    data class Style(val widthFraction: Float, val alphaWeightPower: Double)

    /** Width as a share of the column: 30 m pea-soup keeps the full 1.30× spill; lighter fog narrows gently. */
    const val BASE_WIDTH_FRACTION = 1.10f
    const val FOG_200M_WIDTH_FRACTION = 1.18f
    const val FOG_100M_WIDTH_FRACTION = 1.24f
    const val WIDTH_FRACTION = 1.3f

    /** Nested ellipses; each is inset [INSET_FRACTION] of the outer size from the last. */
    // Many thin steps so the fade reads as continuous: three, then six, showed rings (user, 2026-11-11:
    // "more of a continuous spectrum, rather than defined steps"). The innermost is 30 % of the outer.
    const val LAYERS = 16
    const val INSET_FRACTION = 0.35f / (LAYERS - 1)

    /**
     * Vertically the layers shrink mostly from the top: by the innermost layer the top has come down
     * [TOP_SHRINK] of the height and the bottom up only [BOTTOM_SHRINK], so the fog is densest just above
     * the low and thins toward the burn-off (user, 2026-11-11, "B + C": a few hours of fog read as half
     * the bar when the ellipse was equally dense to its outline).
     * plans/261111-fog-height-dense-top-bottom-weighted.md
     */
    const val TOP_SHRINK = 0.75f
    const val BOTTOM_SHRINK = 0.10f

    /** Layer alphas weight the inner layers by this power of their rank, so the outline is faint without collapsing the halo. */
    const val ALPHA_WEIGHT_POWER = 2.0

    /**
     * Gentler outer falloff for light mist (≥ 1 SM), ramping smoothly to [ALPHA_WEIGHT_POWER] at
     * 200 m dense fog so faint mist remains visible outside Today's triple bars without darkening
     * dense fog's core.
     */
    const val MIST_ALPHA_WEIGHT_POWER = 1.15

    /** The smallest patch: a circle this many times the ellipse's normal width. */
    const val MIN_PATCH_SCALE = 1.25f

    /** Extra height past the fog's span, so the narrow tips do not cut it short. */
    const val TIP_EXTRA_FRACTION = 0.15f

    /**
     * Pre-dawn fog ([MorningFog.predawn]) is petite: this share of the height and [PREDAWN_WIDTH_SCALE]
     * of the width it would otherwise draw, still sitting on the low (user, 2026-11-12: "Not very tall.
     * Maybe a third height? Not very wide either."). plans/261112-observed-no-fog-vetoes-forecast.md
     */
    const val PREDAWN_HEIGHT_SCALE = 1f / 3f
    const val PREDAWN_WIDTH_SCALE = 0.5f

    /** Fog white (#E6EBEF); the alpha is per layer. */
    const val FOG_RGB = 0xE6EBEF

    /** Width and rim weighting for [fog]: 30 m pea-soup uses the full dense ceiling; lighter tiers step down gently. */
    fun style(fog: MorningFog): Style {
        val v = FogOpacity.effectiveVisibilityMi(fog)
        val widthFraction = when {
            v >= FogOpacity.FOG_BOUNDARY_MI -> BASE_WIDTH_FRACTION
            v >= FogOpacity.FOG_200M_MI -> {
                val t = FogOpacity.logFraction(v, FogOpacity.FOG_BOUNDARY_MI, FogOpacity.FOG_200M_MI)
                BASE_WIDTH_FRACTION + t * (FOG_200M_WIDTH_FRACTION - BASE_WIDTH_FRACTION)
            }
            v >= FogOpacity.FOG_100M_MI -> {
                val t = FogOpacity.logFraction(v, FogOpacity.FOG_200M_MI, FogOpacity.FOG_100M_MI)
                FOG_200M_WIDTH_FRACTION + t * (FOG_100M_WIDTH_FRACTION - FOG_200M_WIDTH_FRACTION)
            }
            else -> {
                val t = FogOpacity.logFraction(v, FogOpacity.FOG_100M_MI, FogOpacity.PEASOUP_30M_MI)
                FOG_100M_WIDTH_FRACTION + t * (WIDTH_FRACTION - FOG_100M_WIDTH_FRACTION)
            }
        }
        val alphaWeightPower = when {
            v >= FogOpacity.FOG_BOUNDARY_MI -> MIST_ALPHA_WEIGHT_POWER
            v >= FogOpacity.FOG_200M_MI -> {
                val t = FogOpacity.logFraction(v, FogOpacity.FOG_BOUNDARY_MI, FogOpacity.FOG_200M_MI).toDouble()
                MIST_ALPHA_WEIGHT_POWER + t * (ALPHA_WEIGHT_POWER - MIST_ALPHA_WEIGHT_POWER)
            }
            else -> ALPHA_WEIGHT_POWER
        }
        return Style(widthFraction = widthFraction, alphaWeightPower = alphaWeightPower)
    }

    /**
     * @param lowTempF the column's lowest drawn temperature; the ellipse sits on it.
     * @param highTempF the column's highest drawn temperature; the ellipse never reaches past it.
     * @param yAt the graph's temperature → y mapping (y grows downward).
     * @param inkRadius half the bar's stroke width (its round cap reaches this far past the low).
     */
    fun plan(
        fog: MorningFog?,
        lowTempF: Float?,
        highTempF: Float?,
        yAt: (Float) -> Float,
        centerX: Float,
        columnWidth: Float,
        inkRadius: Float,
    ): List<Oval> {
        if (fog == null || !fog.isFoggy || lowTempF == null) return emptyList()
        val totalAlpha = FogOpacity.alpha(fog)
        if (totalAlpha <= 0f) return emptyList()
        val high = maxOf(highTempF ?: lowTempF, lowTempF)
        val top = (fog.topTempF ?: lowTempF).coerceIn(lowTempF, high)

        val style = style(fog)
        val baseWidth = columnWidth * style.widthFraction
        // A fog that has only just begun (top at the low) is a circle MIN_PATCH_SCALE × the ellipse's
        // width, narrowing smoothly to that width as the fog grows (user, 2026-11-11: "B: Bigger
        // minimum circle" — today's 26 % circle was hard to see over the bright today column).
        val minSize = baseWidth * MIN_PATCH_SCALE
        val bottomY = yAt(lowTempF) + inkRadius
        val barTopY = yAt(high) - inkRadius
        val span = bottomY - yAt(top)
        val fullHeight = minOf(maxOf(span * (1f + TIP_EXTRA_FRACTION), minSize), maxOf(bottomY - barTopY, minSize))
        val fullWidth = maxOf(baseWidth, minSize * minSize / fullHeight)
        val height = if (fog.predawn) fullHeight * PREDAWN_HEIGHT_SCALE else fullHeight
        val width = if (fog.predawn) fullWidth * PREDAWN_WIDTH_SCALE else fullWidth

        // Each layer's 8-bit alpha tracks the ideal running total, so rounding (≈1.5 % layers round
        // to 4/255) does not drift the centre off the target.
        var reached = 0.0
        val alphas = (1..LAYERS).map { k ->
            val ideal = 1.0 - (1.0 - totalAlpha).pow((k.toDouble() / LAYERS).pow(style.alphaWeightPower))
            val needed = 1.0 - (1.0 - ideal) / (1.0 - reached)
            val byte = (needed * 255.0).roundToInt().coerceIn(0, 255)
            reached = 1.0 - (1.0 - reached) * (1.0 - byte / 255.0)
            byte
        }
        return (0 until LAYERS).filter { alphas[it] > 0 }.map { i ->
            val argb = (alphas[i] shl 24) or FOG_RGB
            val insetX = width * INSET_FRACTION * i
            val t = i.toFloat() / (LAYERS - 1)
            Oval(
                left = centerX - width / 2f + insetX,
                top = bottomY - height + height * TOP_SHRINK * t,
                right = centerX + width / 2f - insetX,
                bottom = bottomY - height * BOTTOM_SHRINK * t,
                argb = argb,
            )
        }
    }
}

/**
 * Which fog a daily column shows, one rule for every column on both platforms
 * (plans/261112-observed-no-fog-vetoes-forecast.md):
 *  1. Observed fog ([observed] foggy, `daily_history`): combined ([MorningFog.combine]) with the
 *     provider's whole-morning forecast answer, the newest fetch's row, else the stored hours. A fetch
 *     made after the morning is the provider's hindsight: reading only the hours still ahead made
 *     Open-Meteo's dense fog (0.0 mi, 04–08) fade to its word-only "Light Fog" observation as each
 *     foggy hour passed (Fold 4, 2026-11-11). plans/261111-today-fog-whole-morning.md
 *  2. Observed no fog ([MorningFog.NONE]) or only a saturation hint ([FogLevel.HINT]: saturated, calm
 *     air, no fog or mist reported): the stations win for the hours already gone; only forecast
 *     fog still ahead of now counts ([aheadOfNow]: NONE once the window has passed). NWS 2026-11-12
 *     forecast 0.24 mi at 04:00 while KNUQ read `10SM CLR` all morning, and the combine drew a 77 %
 *     dense ellipse on a clear day (user: "has fog indicator this morning, but there is no fog"). A hint
 *     combines with the fog still ahead, so a hint-only morning draws only the hint's faint haze.
 *  3. Nothing observed (future days, no station that can speak to fog): the forecast alone.
 */
object DailyMorningFog {
    data class Resolved(val fog: MorningFog?, val from: String)

    fun forColumn(
        observed: MorningFog?,
        row: MorningFog?,
        aheadOfNow: () -> MorningFog?,
        /**
         * True when [observed] comes from METAR-capable stations (`NWS`/`METAR`): overnight light
         * mist (`FogLevel.LIGHT`, e.g. `2.5 SM BR`) then also vetoes elapsed forecast fog so false
         * past-hour dense forecasts do not survive once stations reported clear skies
         * (plans/261216-hourly-fog-intensity-and-live-damping.md). False keeps non-METAR word-only
         * `"Light Fog"` observations combined with the whole-morning forecast row.
         */
        vetoElapsedWhenLight: Boolean = false,
        fromHourly: () -> MorningFog?,
    ): Resolved {
        // A saturation hint is not fog seen; with METAR-backed actuals, light mist (> 1 SM) also
        // proves no fog proper occurred during elapsed hours, so only hours ahead of now count.
        val vetoElapsed = observed != null &&
            (observed.level <= FogLevel.HINT || (vetoElapsedWhenLight && observed.level == FogLevel.LIGHT))
        if (vetoElapsed) {
            val ahead = aheadOfNow()
            val from = if (ahead != null) "observed+ahead" else "observed"
            return Resolved(MorningFog.combine(observed, ahead), from)
        }
        val forecast = row ?: fromHourly()
        val from = listOfNotNull(
            "observed".takeIf { observed != null },
            (if (row != null) "row" else "hourly").takeIf { forecast != null },
        ).joinToString("+").ifEmpty { "none" }
        return Resolved(MorningFog.combine(observed, forecast), from)
    }
}
