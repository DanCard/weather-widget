package com.weatherwidget.util

import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.actuals.BlendContribution
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class StationHistoryUrlTest {
    private fun contribution(
        stationId: String,
        api: String,
        isSynthetic: Boolean = false,
    ) = BlendContribution(
        stationId = stationId,
        stationName = stationId,
        stationType = StationType.OFFICIAL,
        distanceKm = 3.5f,
        lastReadingMs = 1_700_000_000_000L,
        rawTemp = 42.8f,
        resolvedTemp = 42.8f,
        sourceKind = "observed",
        ageMs = 5 * 60_000L,
        weight = 1.0,
        weightShare = 1.0,
        isSynthetic = isSynthetic,
        api = api,
    )

    @Test
    fun `official NWS station links to its time-series page`() {
        assertEquals(
            "https://www.weather.gov/wrh/timeseries?site=KSFO",
            StationHistoryUrl.forStation(WeatherSource.NWS.id, "KSFO"),
        )
    }

    @Test
    fun `personal NWS station links to its time-series page`() {
        assertEquals(
            "https://www.weather.gov/wrh/timeseries?site=AW020",
            StationHistoryUrl.forStation(WeatherSource.NWS.id, "AW020"),
        )
    }

    @Test
    fun `synthetic blend has no link`() {
        assertNull(StationHistoryUrl.forStation(WeatherSource.NWS.id, "NWS_BLEND"))
    }

    @Test
    fun `blank station id has no link`() {
        assertNull(StationHistoryUrl.forStation(WeatherSource.NWS.id, ""))
    }

    @Test
    fun `non-NWS sources have no link`() {
        assertNull(StationHistoryUrl.forStation(WeatherSource.OPEN_METEO.id, "KSFO"))
        assertNull(StationHistoryUrl.forStation(WeatherSource.SILURIAN.id, "anything"))
        assertNull(StationHistoryUrl.forStation(WeatherSource.METAR.id, "KNUQ"))
        assertNull(StationHistoryUrl.forStation(WeatherSource.TOMORROW_IO.id, "KNUQ"))
    }

    @Test
    fun `forContribution resolves NWS stations and rejects synthetic or non-NWS actuals`() {
        assertEquals(
            "https://www.weather.gov/wrh/timeseries?site=KNUQ",
            StationHistoryUrl.forContribution(contribution(stationId = "KNUQ", api = WeatherSource.NWS.id)),
        )
        assertEquals(
            "https://www.weather.gov/wrh/timeseries?site=AW020",
            StationHistoryUrl.forContribution(contribution(stationId = "AW020", api = WeatherSource.NWS.id)),
        )
        assertNull(StationHistoryUrl.forContribution(null))
        assertNull(StationHistoryUrl.forContribution(contribution(stationId = "KNUQ", api = WeatherSource.NWS.id, isSynthetic = true)))
        assertNull(StationHistoryUrl.forContribution(contribution(stationId = "NWS_BLEND", api = WeatherSource.NWS.id)))
        assertNull(StationHistoryUrl.forContribution(contribution(stationId = "KNUQ", api = WeatherSource.METAR.id)))
        assertNull(StationHistoryUrl.forContribution(contribution(stationId = "KNUQ", api = WeatherSource.TOMORROW_IO.id)))
        assertNull(StationHistoryUrl.forContribution(contribution(stationId = "OPEN_METEO_MAIN", api = WeatherSource.OPEN_METEO.id)))
    }
}
