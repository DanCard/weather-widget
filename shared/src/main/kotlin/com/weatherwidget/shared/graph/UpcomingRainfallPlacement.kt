package com.weatherwidget.shared.graph

import java.time.LocalDate

/**
 * Shared dynamic vertical placement for Forecast Comparison's "Upcoming rainfall" and
 * "Rain chance evolution" cards across Android (`ForecastComparisonActivity`) and desktop
 * (`ForecastComparisonWindow`).
 *
 * Evaluated over [UpcomingRainfall.SummaryByPeriod.all] within the next [HORIZON_DAYS] days
 * (`today .. today + 6`) so toggling the `Day | Night | All` filter never moves the card out from
 * under the user's pointer. See `plans/261228-dynamic-upcoming-rainfall-and-rain-evolution-placement.md`.
 */
object UpcomingRainfallPlacement {
    /** Lookahead window in inclusive calendar days (`today .. today + 6` = 7 days). */
    const val HORIZON_DAYS: Int = 7

    /** Consensus wet-day count that promotes directly under "All sources". */
    const val HEAVY_RAIN_DAYS: Int = 4

    /** Consensus wet-day count that places directly under High & Low forecast evolution. */
    const val MODERATE_RAIN_DAYS: Int = 3

    /** Consensus wet-day count that places directly above the Accuracy (Temperature) table. */
    const val LIGHT_RAIN_DAYS: Int = 2

    /** Cumulative 7-day median rainfall (1.0 in) that promotes directly under "All sources". */
    const val HEAVY_TOTAL_MM: Float = 25.4f

    /** Cumulative 7-day median rainfall (0.5 in) that promotes directly under High & Low evolution. */
    const val MODERATE_TOTAL_MM: Float = 12.7f

    enum class Slot {
        /** Heavy / frequent rain: directly under "All sources" (above High & Low evolution). */
        BELOW_ALL_SOURCES,

        /** Moderate rain (~3 days): directly under High & Low forecast evolution (above Actuals footer / Freshness). */
        BELOW_TEMP_EVOLUTION,

        /** Light rain (2 days): directly above "Accuracy (last 30 days)" / Temperature accuracy table. */
        ABOVE_ACCURACY,

        /** Minimal rain (<= 1 day) or dry week: at the bottom, below Accuracy. */
        AT_BOTTOM,
    }

    data class Decision(
        val slot: Slot,
        /**
         * Relative order of the two rain cards within [slot]:
         * - `true` (`BELOW_ALL_SOURCES`, `BELOW_TEMP_EVOLUTION`, `ABOVE_ACCURACY`): "Upcoming rainfall"
         *   renders first, with "Rain chance evolution" directly below it.
         * - `false` (`AT_BOTTOM`, <= 1 rainy day): "Rain chance evolution" renders directly above
         *   "Upcoming rainfall".
         */
        val rainEvolutionBelowUpcoming: Boolean,
        /** Consensus rainy days (`medianMm >= MEASURABLE_MM`) in `today .. today + 6` (for logging/tests). */
        val wetDays: Int,
        /** Cumulative median rainfall (mm) over `today .. today + 6` (for logging/tests). */
        val totalMedianMm: Float,
    )

    fun decide(
        summary: UpcomingRainfall.SummaryByPeriod,
        today: LocalDate = LocalDate.now(),
    ): Decision {
        val lastDate = today.plusDays((HORIZON_DAYS - 1).toLong())
        val inHorizon = summary.all.filter { !it.date.isBefore(today) && !it.date.isAfter(lastDate) }
        val wetDays = inHorizon.count { it.medianMm >= UpcomingRainfall.MEASURABLE_MM }
        val totalMedianMm = inHorizon.sumOf { it.medianMm.coerceAtLeast(0f).toDouble() }.toFloat()

        val slot = when {
            wetDays >= HEAVY_RAIN_DAYS || totalMedianMm >= HEAVY_TOTAL_MM -> Slot.BELOW_ALL_SOURCES
            wetDays >= MODERATE_RAIN_DAYS || totalMedianMm >= MODERATE_TOTAL_MM -> Slot.BELOW_TEMP_EVOLUTION
            wetDays >= LIGHT_RAIN_DAYS -> Slot.ABOVE_ACCURACY
            else -> Slot.AT_BOTTOM
        }
        return Decision(
            slot = slot,
            rainEvolutionBelowUpcoming = slot != Slot.AT_BOTTOM,
            wetDays = wetDays,
            totalMedianMm = totalMedianMm,
        )
    }
}
