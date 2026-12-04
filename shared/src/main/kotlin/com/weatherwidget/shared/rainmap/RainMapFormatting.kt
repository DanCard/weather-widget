package com.weatherwidget.shared.rainmap

import com.weatherwidget.shared.util.DailyRainLabels
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Shared unit selection, readout numbers, and legend descriptors for the rain map viewer.
 * Android feeds these into localized `R.string.*` templates; desktop renders the English helpers.
 */
object RainMapFormatting {
    enum class UnitKind { NONE, RATE_IN, RATE_MM, TOTAL_IN, TOTAL_MM }

    data class LegendSwatch(val argb: Int, val label: String)

    data class Legend(val swatches: List<LegendSwatch>, val unit: UnitKind)

    data class Readout(
        val validTimeText: String,
        /** Formatted numeric rate (for AMOUNT/CHANCE) or cumulative total (for TOTAL), without unit. */
        val amountNumber: String,
        val unit: UnitKind,
        val chancePercent: Int,
        val isTotal: Boolean,
    )

    enum class HrrrSwatchKind { LIGHT, MODERATE, HEAVY, SEVERE, RAIN, SNOW, MIX, ICE }

    data class HrrrLegendSwatch(val argb: Int, val kind: HrrrSwatchKind)

    data class HrrrReadout(
        val validTimeText: String,
        val leadHours: Int,
        val runTimeText: String,
    )

    fun useInches(locale: Locale = Locale.getDefault()): Boolean =
        locale.country.uppercase(Locale.US) in setOf("US", "GB")

    fun formatAmountNumber(mm: Float, useInches: Boolean): String =
        if (useInches) {
            String.format(Locale.US, "%.2f", mm / 25.4f).trimEnd('0').trimEnd('.').removePrefix("0").ifEmpty { "0" }
        } else {
            String.format(Locale.US, "%.1f", mm).trimEnd('0').trimEnd('.')
        }

    fun legend(layer: RainLayer, useInches: Boolean): Legend {
        val swatches = RainColorScale.stops(layer).map { stop ->
            val label = when (layer) {
                RainLayer.CHANCE -> "${stop.value.roundToInt()}%"
                RainLayer.AMOUNT, RainLayer.TOTAL -> RainColorScale.amountLabel(stop.value, useInches)
            }
            LegendSwatch(argb = stop.argb or 0xFF000000.toInt(), label = label)
        }
        val unit = when (layer) {
            RainLayer.AMOUNT -> if (useInches) UnitKind.RATE_IN else UnitKind.RATE_MM
            RainLayer.TOTAL -> if (useInches) UnitKind.TOTAL_IN else UnitKind.TOTAL_MM
            RainLayer.CHANCE -> UnitKind.NONE
        }
        return Legend(swatches, unit)
    }

    fun readout(
        grid: RainGrid,
        layer: RainLayer,
        pos: Double,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
        use24HourClock: Boolean = DailyRainLabels.localeUses24HourClock(locale),
        useInches: Boolean = useInches(locale),
    ): Readout {
        val epochMs = grid.times[0] + (pos * RainGrid.HOUR_MS).toLong()
        val validTimeText = RainLoopTime.formatEpochMsToLocal(epochMs, zoneId, locale, use24HourClock)
        val isTotal = layer == RainLayer.TOTAL
        val valueLayer = if (isTotal) RainLayer.TOTAL else RainLayer.AMOUNT
        val mm = grid.valueAt(valueLayer, grid.centerRow, grid.centerCol, pos)
        val chance = grid.valueAt(RainLayer.CHANCE, grid.centerRow, grid.centerCol, pos).roundToInt()
        val unit = when {
            isTotal && useInches -> UnitKind.TOTAL_IN
            isTotal -> UnitKind.TOTAL_MM
            useInches -> UnitKind.RATE_IN
            else -> UnitKind.RATE_MM
        }
        return Readout(
            validTimeText = validTimeText,
            amountNumber = formatAmountNumber(mm, useInches),
            unit = unit,
            chancePercent = chance,
            isTotal = isTotal,
        )
    }

    fun englishUnit(unit: UnitKind): String = when (unit) {
        UnitKind.NONE -> ""
        UnitKind.RATE_IN -> "in/h"
        UnitKind.RATE_MM -> "mm/h"
        UnitKind.TOTAL_IN -> "in"
        UnitKind.TOTAL_MM -> "mm"
    }

    fun englishHereText(readout: Readout): String {
        val unit = englishUnit(readout.unit)
        return if (readout.isTotal) {
            "Here: ${readout.amountNumber} $unit total · ${readout.chancePercent}%"
        } else {
            "Here: ${readout.amountNumber} $unit · ${readout.chancePercent}%"
        }
    }

    fun hrrrLegend(product: HrrrProduct): List<HrrrLegendSwatch> = when (product) {
        HrrrProduct.RADAR -> listOf(
            HrrrLegendSwatch(0xFF51F051.toInt(), HrrrSwatchKind.LIGHT),
            HrrrLegendSwatch(0xFFFFEE00.toInt(), HrrrSwatchKind.MODERATE),
            HrrrLegendSwatch(0xFFFF6100.toInt(), HrrrSwatchKind.HEAVY),
            HrrrLegendSwatch(0xFFE41800.toInt(), HrrrSwatchKind.SEVERE),
        )
        HrrrProduct.PRECIP_TYPE -> listOf(
            HrrrLegendSwatch(0xFF22C55E.toInt(), HrrrSwatchKind.RAIN),
            HrrrLegendSwatch(0xFF38BDF8.toInt(), HrrrSwatchKind.SNOW),
            HrrrLegendSwatch(0xFFC084FC.toInt(), HrrrSwatchKind.MIX),
            HrrrLegendSwatch(0xFFF97316.toInt(), HrrrSwatchKind.ICE),
        )
    }

    fun hrrrReadout(
        loop: HrrrLoop,
        frameIndex: Int,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
        use24HourClock: Boolean = DailyRainLabels.localeUses24HourClock(locale),
    ): HrrrReadout {
        val frame = loop.frames[frameIndex.coerceIn(0, loop.frames.lastIndex)]
        return HrrrReadout(
            validTimeText = RainLoopTime.formatEpochMsToLocal(frame.validEpochMs, zoneId, locale, use24HourClock),
            leadHours = frame.leadMinutes / 60,
            runTimeText = RainLoopTime.formatShortClock(loop.runInitMs, zoneId, locale, use24HourClock),
        )
    }

    fun englishHrrrSwatchLabel(kind: HrrrSwatchKind): String = when (kind) {
        HrrrSwatchKind.LIGHT -> "Light"
        HrrrSwatchKind.MODERATE -> "Mod"
        HrrrSwatchKind.HEAVY -> "Heavy"
        HrrrSwatchKind.SEVERE -> "Severe"
        HrrrSwatchKind.RAIN -> "Rain"
        HrrrSwatchKind.SNOW -> "Snow"
        HrrrSwatchKind.MIX -> "Mix"
        HrrrSwatchKind.ICE -> "Ice"
    }

    fun englishHrrrHereText(readout: HrrrReadout): String =
        if (readout.leadHours == 0) "Simulated radar · now" else "Simulated radar · +${readout.leadHours} h"
}
