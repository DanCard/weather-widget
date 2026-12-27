package com.weatherwidget.widget

import android.content.Context
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.toReading
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.AndroidTafStore
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.fog.ActiveFogLift
import com.weatherwidget.shared.observations.RainNow
import java.time.ZoneId

/**
 * Android's inputs to the shared [ActiveFogLift] rule for the header's active fog/low-stratus lift
 * and upcoming dense-fog start tags (plans/261215-dense-fog-lift-and-hourly-fog-band.md,
 * plans/261217-aviation-taf-fog-lift.md).
 */
object AndroidActiveFogLift {

    suspend fun resolveHeaderState(
        context: Context,
        lat: Double,
        lon: Double,
        displaySource: WeatherSource,
        hourly: List<HourlyForecast>,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): ActiveFogLift.HeaderFogState {
        val providerApi = ActualsProviderResolver.providerIdFor(displaySource)
        val rows = WeatherDatabase.getDatabase(context).observationDao().getObservationsInRange(
            nowMs - ActiveFogLift.OBS_LOOKBACK_MS,
            nowMs + RainNow.FUTURE_SKEW_MS,
            lat,
            lon,
            apis = ActiveFogLift.STATION_APIS + providerApi,
        )
        return ActiveFogLift.resolveHeaderState(
            observations = rows.map { it.toReading() },
            hourly = hourly,
            displaySourceId = displaySource.id,
            nowMs = nowMs,
            zone = zone,
            tafSnapshot = AndroidTafStore(context).read(),
        )
    }

    suspend fun resolve(
        context: Context,
        lat: Double,
        lon: Double,
        displaySource: WeatherSource,
        hourly: List<HourlyForecast>,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): ActiveFogLift.Lift? = resolveHeaderState(context, lat, lon, displaySource, hourly, nowMs, zone).lift
}
