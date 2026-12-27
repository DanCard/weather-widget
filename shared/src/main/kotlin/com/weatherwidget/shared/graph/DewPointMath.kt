package com.weatherwidget.shared.graph

import com.weatherwidget.shared.util.TempUtils
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Shared dew-point calculations, clamping, saturation/frost/muggy classification, and hover readout
 * formatting (`plans/261227-dew-point-and-dense-fog-header-icon.md`).
 *
 * Air temperature cannot physically remain below its dew point, so every helper clamps valid dew
 * points to `<= tempF` and rejects non-finite or wildly out-of-range readings.
 */
object DewPointMath {
    /** Saturation spread threshold: `T - Td <= 1.0 °C` (`1.8 °F`). */
    const val SATURATION_SPREAD_C: Float = 1.0f
    const val SATURATION_SPREAD_F: Float = SATURATION_SPREAD_C * 1.8f

    /** Air temperature at or below which saturated conditions carry surface frost risk (°F). */
    const val FROST_TEMP_F: Float = 34f

    /** Dew point (°F) at or above which conditions feel noticeably muggy. */
    const val MUGGY_DEW_POINT_F: Float = 65f

    /** Lowest physically plausible dew point (°F) accepted from upstream feeds. */
    private const val MIN_PLAUSIBLE_DEW_POINT_F: Float = -120f

    /** Magnus-Tetens constants over liquid water (Alduchov & Eskridge 1996). */
    private const val MAGNUS_A: Double = 17.625
    private const val MAGNUS_B: Double = 243.04

    /** Floating-point epsilon so exact `1.0 °C` (`1.8 °F`) spreads after °C→°F conversion still qualify. */
    private const val SPREAD_EPSILON_F: Float = 0.02f

    /**
     * Derives dew point (°F) from air temperature (°F) and relative humidity (0..100 %) using the
     * Magnus-Tetens approximation. Returns null for non-finite inputs or `RH <= 0`.
     */
    fun dewPointFromTempAndHumidityF(tempF: Float, relativeHumidityPct: Float): Float? {
        if (!tempF.isFinite() || !relativeHumidityPct.isFinite()) return null
        if (relativeHumidityPct <= 0f || relativeHumidityPct > 100.5f) return null
        val rh = relativeHumidityPct.coerceIn(0.1f, 100f).toDouble()
        val tempC = TempUtils.fahrenheitToCelsius(tempF).toDouble()
        val gamma = ln(rh / 100.0) + (MAGNUS_A * tempC) / (MAGNUS_B + tempC)
        val denom = MAGNUS_A - gamma
        if (denom <= 0.0) return null
        val dewC = (MAGNUS_B * gamma) / denom
        val dewF = TempUtils.celsiusToFahrenheit(dewC.toFloat())
        return clampDewPointF(dewF, tempF)
    }

    /**
     * Sanitizes a provider or sensor dew point (°F) against [tempF]: rejects non-finite or
     * implausibly low values and clamps minor rounding overshoot to [tempF].
     */
    fun clampDewPointF(dewPointF: Float?, tempF: Float): Float? {
        if (dewPointF == null || !dewPointF.isFinite() || !tempF.isFinite()) return null
        if (dewPointF < MIN_PLAUSIBLE_DEW_POINT_F) return null
        return minOf(dewPointF, tempF)
    }

    /** True when air is saturated or near-saturated (`T - Td <= 1.0 °C` / `1.8 °F`). */
    fun isSaturated(tempF: Float, dewPointF: Float): Boolean {
        if (!tempF.isFinite() || !dewPointF.isFinite()) return false
        return (tempF - dewPointF) <= SATURATION_SPREAD_F + SPREAD_EPSILON_F
    }

    /** True when saturated air is cold enough for surface frost (`T <= 34 °F`). */
    fun isFrostRisk(tempF: Float, dewPointF: Float): Boolean =
        isSaturated(tempF, dewPointF) && tempF <= FROST_TEMP_F

    /** True when dew point is high enough to feel muggy (`Td >= 65 °F`). */
    fun isMuggy(dewPointF: Float): Boolean = dewPointF.isFinite() && dewPointF >= MUGGY_DEW_POINT_F

    /**
     * Compact dew-point readout for hover/detail UI: e.g. `"Dew 48° · Saturated"`,
     * `"Dew 32° · Frost"`, `"Dew 68° · Muggy"`, or `"Dew 41°"`.
     */
    fun formatHoverReadout(tempF: Float, dewPointF: Float, useCelsius: Boolean): String {
        val displayDew = if (useCelsius) TempUtils.fahrenheitToCelsius(dewPointF) else dewPointF
        val base = "Dew ${displayDew.roundToInt()}°"
        val note = when {
            isFrostRisk(tempF, dewPointF) -> "Frost"
            isSaturated(tempF, dewPointF) -> "Saturated"
            isMuggy(dewPointF) -> "Muggy"
            else -> null
        }
        return if (note != null) "$base · $note" else base
    }

    /**
     * Curve-hover pill text with the value first and the hovered clock time after (rounded to the
     * nearest 15 min so whole hours read `"1pm"` and mid-hour hovers read `"1:30pm"`):
     * e.g. `"Dew 55° · 1pm"` or `"Dew 48° · Saturated · 8am"`.
     */
    fun formatHoverPill(
        tempF: Float,
        dewPointF: Float,
        timeMs: Long,
        useCelsius: Boolean,
        use24HourClock: Boolean,
        zoneId: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    ): String {
        val roundedMs = ((timeMs + 450_000L) / 900_000L) * 900_000L
        val time = java.time.Instant.ofEpochMilli(roundedMs).atZone(zoneId).toLocalTime()
        val timeText = com.weatherwidget.shared.util.DailyRainLabels.formatClockTime(time, use24HourClock)
        return "${formatHoverReadout(tempF, dewPointF, useCelsius)} · $timeText"
    }
}
