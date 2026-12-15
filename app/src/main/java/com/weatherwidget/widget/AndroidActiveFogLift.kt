package com.weatherwidget.widget

import android.content.Context
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.toReading
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.fog.ActiveFogLift
import com.weatherwidget.shared.observations.RainNow
import java.time.ZoneId

/**
 * Android's inputs to the shared [ActiveFogLift] rule for the header's active dense-fog lift tag
 * (plans/261215-dense-fog-lift-and-hourly-fog-band.md).
 */
object AndroidActiveFogLift {

    suspend fun resolve(
        context: Context,
        lat: Double,
        lon: Double,
        displaySource: WeatherSource,
        hourly: List<HourlyForecast>,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): ActiveFogLift.Lift? {
        val providerApi = ActualsProviderResolver.providerIdFor(displaySource)
        val rows = WeatherDatabase.getDatabase(context).observationDao().getObservationsInRange(
            nowMs - ActiveFogLift.OBS_LOOKBACK_MS,
            nowMs + RainNow.FUTURE_SKEW_MS,
            lat,
            lon,
            apis = ActiveFogLift.STATION_APIS + providerApi,
        )
        return ActiveFogLift.resolve(
            observations = rows.map { it.toReading() },
            hourly = hourly,
            displaySourceId = displaySource.id,
            nowMs = nowMs,
            zone = zone,
        )
    }
}
