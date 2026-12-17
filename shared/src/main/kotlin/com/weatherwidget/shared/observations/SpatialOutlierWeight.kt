package com.weatherwidget.shared.observations

import com.weatherwidget.data.model.StationType
import kotlin.math.abs

/**
 * Blend-time spatial peer-consensus outlier downweighting for concurrent station temperatures.
 *
 * A manual METAR typo (e.g., `KPAO 171915Z ... 19/09` = 66.2 °F while four nearby stations read
 * 51.8–54.0 °F) or a stuck/drifting sensor can pass every single-reading check ([MetarPlausibility]
 * and [NwsQualityControl]) because the message is structurally valid and satisfies `Td <= T`.
 * Single-station jump checks were previously rejected because genuine marine pushes move
 * temperature rapidly (`plans/260831-metar-physical-plausibility-qc.md`).
 *
 * Instead, this compares every active station in a blend cohort against the cohort's robust
 * consensus (`median` and `2 × MAD`), requiring at least [MIN_STATIONS] active stations:
 * - Within `softStart = max(8 °F, 1.5 × 2×MAD)` of the median: full weight (`1.0`, [Status.NORMAL]).
 * - Between `softStart` and `zeroCutoff = max(12 °F, 2.5 × 2×MAD)`: smooth Tukey biweight taper
 *   `(1 - u²)²` ([Status.SUSPECT]) so microclimate differences never create a hard cliff.
 * - At or beyond `zeroCutoff`: zero weight (`0.0`, [Status.IGNORED]).
 *
 * Leave-in `median` + `2 × MAD` guarantees the median station itself always stays below `softStart`
 * (so bimodal coastal/inland splits like `[55, 55, 70, 70]` keep `1.0` on every station and the
 * cohort can never collapse to all-zero), while remaining robust against two simultaneous outliers
 * in 5+ station cohorts. Stored database rows are never mutated, so the blend self-heals
 * automatically if later peer readings confirm a genuine front.
 *
 * Shared by [com.weatherwidget.shared.actuals.ActualTemperatureSeriesBuilder],
 * [com.weatherwidget.shared.util.SpatialInterpolator], and the station-card UIs on both platforms.
 * See `plans/261217-spatial-outlier-blend-downweight.md`.
 */
object SpatialOutlierWeight {

    /** Minimum concurrent stations needed to form a spatial consensus. */
    const val MIN_STATIONS: Int = 3

    /** Minimum °F deviation from the cohort median before downweighting begins. */
    const val SOFT_MIN_DEVIATION_F: Double = 8.0

    /** Multiplier on `2 × MAD` for the soft-taper start threshold. */
    const val SOFT_SPAN_MULTIPLIER: Double = 1.5

    /** Minimum °F deviation from the cohort median at which weight drops to zero. */
    const val ZERO_MIN_DEVIATION_F: Double = 12.0

    /** Multiplier on `2 × MAD` for the hard-zero cutoff threshold. */
    const val ZERO_SPAN_MULTIPLIER: Double = 2.5

    /** Cohort timestamp spread used when classifying latest station rows (matches `SpatialInterpolator`). */
    const val LATEST_COHORT_SPREAD_MS: Long = 60 * 60 * 1000L

    enum class Status {
        NORMAL,
        SUSPECT,
        IGNORED,
    }

    fun statusOf(multiplier: Double): Status = when {
        multiplier <= 0.0 -> Status.IGNORED
        multiplier < 1.0 -> Status.SUSPECT
        else -> Status.NORMAL
    }

    /**
     * Returns per-station weight multipliers in `[0.0, 1.0]`, aligned by index with [temperatures].
     */
    fun multipliers(temperatures: List<Float>): DoubleArray {
        val n = temperatures.size
        if (n < MIN_STATIONS) return DoubleArray(n) { 1.0 }

        val sorted = DoubleArray(n) { temperatures[it].toDouble() }
        sorted.sort()
        val median = medianOfSorted(sorted)

        val absDevs = DoubleArray(n) { abs(temperatures[it].toDouble() - median) }
        val sortedDevs = absDevs.copyOf().also { it.sort() }
        val mad = medianOfSorted(sortedDevs)
        val span = 2.0 * mad

        val softStart = maxOf(SOFT_MIN_DEVIATION_F, SOFT_SPAN_MULTIPLIER * span)
        val zeroCutoff = maxOf(ZERO_MIN_DEVIATION_F, ZERO_SPAN_MULTIPLIER * span)
        val taperWidth = zeroCutoff - softStart

        val result = DoubleArray(n)
        var anyPositive = false
        for (i in 0 until n) {
            val dev = absDevs[i]
            val factor = when {
                dev <= softStart -> 1.0
                dev >= zeroCutoff -> 0.0
                else -> {
                    val u = (dev - softStart) / taperWidth
                    val oneMinusU2 = 1.0 - u * u
                    oneMinusU2 * oneMinusU2
                }
            }
            result[i] = factor
            if (factor > 0.0) anyPositive = true
        }
        return if (anyPositive) result else DoubleArray(n) { 1.0 }
    }

    /**
     * Classifies each station in a latest-readings list (Observations tab, now-dot station cards)
     * using the same active-cohort selection as [com.weatherwidget.shared.util.SpatialInterpolator]:
     * non-QC-failed, fresh within [ObservationOrigin.BLEND_MAX_AGE_MS], eligible under
     * [personalStationWeight], and within [LATEST_COHORT_SPREAD_MS] of the newest eligible reading.
     *
     * Stations outside the active cohort (e.g., stale or QC-failed) are omitted from the returned
     * map and default to [Status.NORMAL].
     */
    fun <R> classifyLatestRows(
        rows: List<R>,
        nowMs: Long,
        personalStationWeight: Double,
        stationIdOf: (R) -> String,
        temperatureOf: (R) -> Float,
        timestampOf: (R) -> Long,
        qcFailedOf: (R) -> Boolean,
        stationTypeOf: (R) -> StationType,
    ): Map<String, Status> {
        val fresh = rows.filter { row ->
            !qcFailedOf(row) &&
                ObservationOrigin.timeDecayFactor(nowMs - timestampOf(row)) > 0.0 &&
                (personalStationWeight > 0.0 || !stationTypeOf(row).isDiscounted)
        }
        if (fresh.size < MIN_STATIONS) return emptyMap()

        val newestMs = fresh.maxOf(timestampOf)
        val cohort = fresh.filter { newestMs - timestampOf(it) <= LATEST_COHORT_SPREAD_MS }
        if (cohort.size < MIN_STATIONS) return emptyMap()

        val factors = multipliers(cohort.map(temperatureOf))
        val statuses = HashMap<String, Status>(cohort.size)
        for (i in cohort.indices) {
            val status = statusOf(factors[i])
            if (status != Status.NORMAL) {
                statuses[stationIdOf(cohort[i])] = status
            }
        }
        return statuses
    }

    private fun medianOfSorted(sorted: DoubleArray): Double {
        val n = sorted.size
        val mid = n / 2
        return if (n % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) * 0.5
    }
}
