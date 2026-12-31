package com.weatherwidget.widget

import android.content.Context
import com.weatherwidget.data.local.ObservationDao
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.toReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.AndroidRadarNowStore
import com.weatherwidget.shared.actuals.ObservedPrecip
import com.weatherwidget.shared.observations.RadarNowSample
import com.weatherwidget.shared.observations.RadarNowSampler
import com.weatherwidget.shared.observations.RainNow

/**
 * Android's inputs to the shared [RainNow] rule for the header's rain-now dots and the one-shot
 * rain-starting watch (`plans/261115-header-rain-now-dots.md`,
 * `plans/261230-rain-starting-one-shot-alert.md`): the site's station and Tomorrow.io rows over
 * [ObservedPrecip.GAUGE_QC_CONTEXT_MS] (24 h, so [RainNow.resolve] can suppress clogged-funnel
 * dry-hour `Pxxxx` drips while still selecting only stations within [RainNow.STATION_MAX_AGE_MS])
 * and the radar sample the worker stored.
 */
object AndroidRainNow {
    /** Station networks plus Tomorrow.io's 5-minute history; [RainNow] tells them apart. */
    internal val APIS = setOf(
        WeatherSource.NWS.id,
        WeatherSource.METAR.id,
        WeatherSource.TOMORROW_IO.id,
    )

    suspend fun verdict(
        context: Context,
        lat: Double,
        lon: Double,
        displaySource: WeatherSource,
        nowMs: Long = System.currentTimeMillis(),
        observationDao: ObservationDao = WeatherDatabase.getDatabase(context).observationDao(),
        radarStore: RadarNowSampler.Store = AndroidRadarNowStore(context),
    ): RainNow.Verdict {
        val rows = observationDao.getObservationsInRange(
            nowMs - ObservedPrecip.GAUGE_QC_CONTEXT_MS,
            nowMs + RainNow.FUTURE_SKEW_MS,
            lat,
            lon,
            apis = APIS,
        )
        return RainNow.resolve(
            readings = rows.map { it.toReading() },
            radar = RadarNowSample.atSite(radarStore.read(), lat, lon),
            displaySourceId = displaySource.id,
            nowMs = nowMs,
        )
    }

    suspend fun level(
        context: Context,
        lat: Double,
        lon: Double,
        displaySource: WeatherSource,
        where: String,
        nowMs: Long = System.currentTimeMillis(),
    ): RainNow.Now? {
        val verdict = verdict(context, lat, lon, displaySource, nowMs)
        RainNow.logTransition(verdict, where, nowMs)
        return verdict.now
    }
}
