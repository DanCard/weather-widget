package com.weatherwidget.shared.fog

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.observations.RainNow
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * Evaluates whether a fresh local station contradicts the displayed source's **current-hour** fog
 * forecast (plans/261216-hourly-fog-intensity-and-live-damping.md).
 *
 * When a fresh fog-capable station (`<= RainNow.STATION_MAX_AGE_MS`) reports no fog proper
 * (`< FogLevel.FOG`, i.e., `> 1 SM` and no `FG`), a model that is already predicting fog right now
 * has a live bias:
 * - Current hour forecasts `>= FogLevel.DENSE` (`< ¼ SM`): [DENSE_CONTRADICTION_DAMPING] (`0.35×`).
 * - Current hour forecasts `FogLevel.FOG` (`¼–1 SM`): [FOG_CONTRADICTION_DAMPING] (`0.65×`).
 * - Current hour is clear (`< FogLevel.FOG`, model agrees with reality now and only predicts fog
 *   later) or no fresh station is available or the station reports `>= FogLevel.FOG`: `1.0×`.
 */
object LiveFogContradiction {

    /** Alpha multiplier when a fresh clear station contradicts a current-hour `DENSE` forecast. */
    const val DENSE_CONTRADICTION_DAMPING = 0.35f

    /** Alpha multiplier when a fresh clear station contradicts a current-hour `FOG` forecast. */
    const val FOG_CONTRADICTION_DAMPING = 0.65f

    data class Result(
        val alphaScale: Float,
        val currentHourContradicted: Boolean,
        val observedClearNow: Boolean,
        /** Latest non-spike reading from the nearest fresh fog-capable station in the current hour, if any. */
        val currentHourObservedFog: Pair<Int, Float?>? = null,
    ) {
        companion object {
            val NONE = Result(alphaScale = 1f, currentHourContradicted = false, observedClearNow = false)
        }
    }

    fun evaluate(
        observations: List<ObservationReading>,
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Result {
        val providerApi = ActualsProviderResolver.providerIdFor(WeatherSource.fromId(displaySourceId))
        val stationRows = selectStationRows(observations, providerApi)
        if (stationRows.isEmpty()) return Result.NONE

        val fresh = stationRows.filter {
            it.timestamp > nowMs - RainNow.STATION_MAX_AGE_MS &&
                it.timestamp <= nowMs + RainNow.FUTURE_SKEW_MS
        }
        if (fresh.isEmpty()) return Result.NONE

        val nearestStationId = fresh.minBy { it.distanceKm }.stationId
        val spikes = ObservedMorningFog.spikes(stationRows, nowMs)
            .mapTo(HashSet()) { it.stationId to it.timestamp }
        val latest = fresh
            .filter { it.stationId == nearestStationId }
            .maxByOrNull { it.timestamp }
            ?: return Result.NONE

        val latestFog = if ((latest.stationId to latest.timestamp) in spikes) {
            null
        } else {
            ObservedMorningFog.reportFog(latest)
        }
        val currentHourMs = Instant.ofEpochMilli(nowMs)
            .atZone(zone)
            .truncatedTo(ChronoUnit.HOURS)
            .toInstant()
            .toEpochMilli()

        val inCurrentHour = latest.timestamp >= currentHourMs
        if (latestFog != null && latestFog.first >= FogLevel.FOG) {
            return Result(
                alphaScale = 1f,
                currentHourContradicted = false,
                observedClearNow = false,
                currentHourObservedFog = if (inCurrentHour) latestFog else null,
            )
        }

        // Nearest fresh station sees no fog proper right now (> 1 SM, no FG).
        val currentHourRow = hourly
            .filter { it.source == null || it.source == displaySourceId }
            .firstOrNull { it.dateTime == currentHourMs }
        val forecastNow = currentHourRow?.let { ForecastMorningFog.hourFog(it) }
        val forecastLevel = forecastNow?.first ?: FogLevel.NONE
        val scale = when {
            forecastLevel >= FogLevel.DENSE -> DENSE_CONTRADICTION_DAMPING
            forecastLevel >= FogLevel.FOG -> FOG_CONTRADICTION_DAMPING
            else -> 1f
        }
        return Result(
            alphaScale = scale,
            currentHourContradicted = scale < 1f,
            observedClearNow = true,
            currentHourObservedFog = null,
        )
    }

    /** Same provider-first METAR / station selection as [ActiveFogLift] and [HourlyFogBand]. */
    internal fun selectStationRows(
        observations: List<ObservationReading>,
        providerApi: String,
    ): List<ObservationReading> {
        val providerMetars = observations.filter {
            it.api == providerApi && !it.rawMetar.isNullOrBlank() && ObservedMorningFog.canSpeakToFog(it)
        }
        if (providerMetars.isNotEmpty()) return providerMetars
        return observations.filter { it.api in ActiveFogLift.STATION_APIS && ObservedMorningFog.canSpeakToFog(it) }
            .ifEmpty { observations.filter { it.api == providerApi && ObservedMorningFog.canSpeakToFog(it) } }
    }
}
