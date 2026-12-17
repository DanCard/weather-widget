package com.weatherwidget.shared.util

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.observations.ObservationOrigin
import com.weatherwidget.shared.observations.SpatialOutlierWeight

object SpatialInterpolator {
    private const val NEAR_ZERO_KM = 0.1f        // treat as "at station" to avoid division by near-zero
    // The stations list badges a station "Stale" at exactly this age, so the two must not drift apart.
    private const val MAX_STALENESS_MS = ObservationOrigin.BLEND_MAX_AGE_MS
    private const val MAX_SPREAD_MS = SpatialOutlierWeight.LATEST_COHORT_SPREAD_MS

    private fun timeDecayFactor(ageMs: Long): Double = ObservationOrigin.timeDecayFactor(ageMs)

    /**
     * Blends temperatures from multiple station observations using Inverse Distance Weighting.
     *
     * Personal and RAWS stations are discounted by [personalStationWeight] (the user's "personal
     * station discount"), by the same rules as the actual line's blend
     * (`ActualTemperatureSeriesBuilder.computeWeightedBlend`), and active cohorts of 3+ stations
     * apply the same spatial peer-consensus outlier taper ([SpatialOutlierWeight.multipliers]).
     *
     * Returns null if [observations] is empty or all are stale.
     * Returns the observation temperature directly if only one valid observation or a non-outlier
     * station is within [NEAR_ZERO_KM] of the user.
     */
    fun interpolateIDW(
        userLat: Double,
        userLon: Double,
        observations: List<ObservationReading>,
        personalStationWeight: Double,
        nowMs: Long = System.currentTimeMillis(),
    ): Float? {
        // QC-failed readings are stored for the stations UI but are never blend inputs; a fully
        // discounted personal/RAWS station contributes nothing, so it is not an input either.
        val fresh = observations.filter {
            !it.qcFailed && nowMs - it.timestamp <= MAX_STALENESS_MS &&
                (personalStationWeight > 0.0 || !it.stationType.isDiscounted)
        }
        if (fresh.isEmpty()) return null

        // Discard outliers in time — keep only those within MAX_SPREAD_MS of the most recent
        val newestMs = fresh.maxOf { it.timestamp }
        val activeCohort = fresh.filter {
            newestMs - it.timestamp <= MAX_SPREAD_MS && timeDecayFactor(nowMs - it.timestamp) > 0.0
        }
        if (activeCohort.isEmpty()) return null

        // Single observation — no blending needed (decay already verified > 0)
        if (activeCohort.size == 1) {
            return activeCohort[0].temperature
        }

        val outlierFactors = SpatialOutlierWeight.multipliers(activeCohort.map { it.temperature })

        // If any non-outlier station is within NEAR_ZERO_KM, snap to it (closest official wins)
        val veryClose = activeCohort.indices.filter {
            activeCohort[it].distanceKm <= NEAR_ZERO_KM && outlierFactors[it] >= 1.0
        }
        if (veryClose.isNotEmpty()) {
            val pick = veryClose.filter { !activeCohort[it].stationType.isDiscounted }
                .minByOrNull { activeCohort[it].distanceKm }
                ?: veryClose.minBy { activeCohort[it].distanceKm }
            return activeCohort[pick].temperature
        }

        var weightedTempSum = 0.0
        var weightSum = 0.0
        for (i in activeCohort.indices) {
            val obs = activeCohort[i]
            val decay = timeDecayFactor(nowMs - obs.timestamp)
            val outlierFactor = outlierFactors[i]
            if (decay <= 0.0 || outlierFactor <= 0.0) continue
            val d = maxOf(obs.distanceKm.toDouble(), NEAR_ZERO_KM.toDouble())
            val typeWeight = if (obs.stationType.isDiscounted) personalStationWeight else 1.0
            val w = typeWeight * decay * outlierFactor / (d * d)
            weightedTempSum += w * obs.temperature
            weightSum += w
        }
        if (weightSum <= 0.0) return null
        return (weightedTempSum / weightSum).toFloat()
    }

    /**
     * Blends arbitrary values from multiple stations using Inverse Distance Weighting.
     * Each entry is a (distanceKm, value) pair. Callers are responsible for staleness filtering.
     */
    fun interpolateIDWValues(stations: List<Pair<Float, Float>>): Float? {
        if (stations.isEmpty()) return null
        val veryClose = stations.filter { it.first <= NEAR_ZERO_KM }
        if (veryClose.isNotEmpty()) return veryClose.minBy { it.first }.second
        if (stations.size == 1) return stations[0].second
        var weightedSum = 0.0
        var weightSum = 0.0
        for ((d, v) in stations) {
            val w = 1.0 / (d.toDouble() * d.toDouble())
            weightedSum += w * v
            weightSum += w
        }
        return (weightedSum / weightSum).toFloat()
    }
}
