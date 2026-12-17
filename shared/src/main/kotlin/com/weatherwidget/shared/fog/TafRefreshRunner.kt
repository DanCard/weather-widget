package com.weatherwidget.shared.fog

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.remote.AviationWeatherApi
import com.weatherwidget.data.remote.AviationWeatherBbox
import com.weatherwidget.data.remote.FetchOutcome
import com.weatherwidget.shared.util.Log

/**
 * Fetches and caches nearby Aviation TAFs around the active weather site on a low-traffic cadence
 * (`plans/261217-aviation-taf-fog-lift.md`), mirroring [com.weatherwidget.shared.observations.RadarNowSampler].
 *
 * - While active fog or low overcast is observed, refreshes every [ACTIVE_REFRESH_MS] (45 min).
 * - Otherwise refreshes every [IDLE_REFRESH_MS] (3 h, since TAFs update every 6 h).
 * - Transient failures back off for [FAILURE_BACKOFF_MS] (15 min) while preserving any stored snapshot.
 */
class TafRefreshRunner(
    private val api: AviationWeatherApi,
    private val store: TafStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class RefreshResult(
        val snapshot: TafSnapshot?,
        val updated: Boolean,
    )

    @Volatile
    private var lastFailureAtMs: Long? = null

    /** True when the store has no snapshot yet for ([lat], [lon]). */
    fun isMissingAtSite(lat: Double, lon: Double): Boolean =
        lat.isFinite() && lon.isFinite() && TafSnapshot.atSite(store.read(), lat, lon) == null

    suspend fun refreshIfDue(
        lat: Double,
        lon: Double,
        observations: List<ObservationReading>,
        force: Boolean = false,
    ): RefreshResult {
        if (!lat.isFinite() || !lon.isFinite()) return RefreshResult(null, updated = false)
        val nowMs = clock()
        val existing = TafSnapshot.atSite(store.read(), lat, lon)
        val active = ActiveFogLift.hasActiveFogOrLowStratus(observations, nowMs)
        val maxAgeMs = if (active) ACTIVE_REFRESH_MS else IDLE_REFRESH_MS

        if (!force && existing != null && nowMs - existing.fetchedAtMs in 0 until maxAgeMs) {
            return RefreshResult(existing, updated = false)
        }
        val failedAt = lastFailureAtMs
        if (!force && failedAt != null && nowMs - failedAt in 0 until FAILURE_BACKOFF_MS) {
            return RefreshResult(existing, updated = false)
        }

        val bbox = AviationWeatherBbox.forLocation(lat, lon, step = 0)
        return when (val outcome = api.fetchTafs(bbox)) {
            is FetchOutcome.Success -> {
                lastFailureAtMs = null
                val snapshot = TafSnapshot(lat, lon, nowMs, outcome.value)
                store.write(snapshot)
                val ids = outcome.value.joinToString(",") { it.icaoId }
                Log.i(LOG_TAG, "site=$lat,$lon reports=${outcome.value.size} ids=$ids active=$active")
                RefreshResult(snapshot, updated = true)
            }
            is FetchOutcome.NoData -> {
                lastFailureAtMs = null
                val snapshot = TafSnapshot(lat, lon, nowMs, emptyList())
                store.write(snapshot)
                Log.d(LOG_TAG, "site=$lat,$lon reports=0 active=$active")
                RefreshResult(snapshot, updated = true)
            }
            is FetchOutcome.Failed -> {
                lastFailureAtMs = nowMs
                Log.w(LOG_TAG, "TAF fetch failed for bbox=$bbox: ${outcome.reason}")
                RefreshResult(existing, updated = false)
            }
        }
    }

    companion object {
        const val LOG_TAG = "TAF_FETCH"
        const val ACTIVE_REFRESH_MS: Long = 45 * 60_000L
        const val IDLE_REFRESH_MS: Long = 3 * 3_600_000L
        const val FAILURE_BACKOFF_MS: Long = 15 * 60_000L
    }
}
