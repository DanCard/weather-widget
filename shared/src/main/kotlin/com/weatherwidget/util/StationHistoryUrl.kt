package com.weatherwidget.util

import com.weatherwidget.shared.actuals.BlendContribution
import com.weatherwidget.shared.observations.NwsBlend
import com.weatherwidget.data.local.desktop.DesktopObservationEntity
import com.weatherwidget.data.model.WeatherSource

/**
 * Maps an observation-screen or graph dominant station to its public web history page, or null when
 * no such page is known. Shared by Android (`CurrentObservationsActivity`, `FullscreenWidgetActivity`)
 * and desktop (`CurrentObservationsWindow`, `TemperatureGraph`) so all surfaces link identically.
 *
 * Only NWS stations have a public per-station page: the NWS Western Region "time series" tool, which
 * accepts both OFFICIAL METAR codes (e.g. KSFO) and PERSONAL/PWS codes (e.g. AW020) as its `site`
 * parameter. Every other source identifies stations only by lat/lon, so there is nothing to link.
 *
 * [providerId] is the provider that filed the station's readings (the row's `api`), never the
 * displayed source: with actuals redirected (Open-Meteo shown, NWS actuals) the two differ, and
 * keying on the displayed source left every NWS station unlinked.
 */
object StationHistoryUrl {
    fun forStation(providerId: String, stationId: String): String? {
        if (providerId != WeatherSource.NWS.id) return null
        // Exclude the synthetic IDW blend (not a real station) and blanks.
        if (stationId.isBlank() || stationId == NwsBlend.STATION_ID) {
            return null
        }
        return "https://www.weather.gov/wrh/timeseries?site=$stationId"
    }

    /**
     * Resolves the public history page for a blend [contribution] (e.g. the hourly temperature
     * graph's dominant station label), returning null for synthetic backfill rows or non-NWS actuals.
     */
    fun forContribution(contribution: BlendContribution?): String? {
        if (contribution == null || contribution.isSynthetic) return null
        return forStation(contribution.api, contribution.stationId)
    }
}
