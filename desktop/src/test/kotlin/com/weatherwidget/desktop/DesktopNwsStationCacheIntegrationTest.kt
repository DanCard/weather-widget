package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.remote.FetchOutcome
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.data.remote.NwsMetarTextApi
import com.weatherwidget.shared.observations.NwsStationDiscovery
import com.weatherwidget.test.category.ShortDuration
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.io.IOException
import java.nio.file.Files
import java.time.Instant

/**
 * Integration test over a real SQLite [DesktopWeatherDatabase] + [DesktopWeatherDao] +
 * [DesktopWeatherService] verifying that a fresh service instance (as created by
 * `restartWithFreshClients` on wake from sleep) reuses the site-keyed `station_cache` without
 * calling `api.weather.gov/points/` — and falls back to expired cached stations if `/points/` fails.
 */
@Category(ShortDuration::class)
class DesktopNwsStationCacheIntegrationTest {

    private val station = NwsApi.StationInfo(
        id = "KNUQ",
        name = "Moffett Field",
        lat = 37.4058,
        lon = -122.0481,
        type = StationType.OFFICIAL,
    )

    private val grid = NwsApi.GridPointInfo(
        gridId = "MTR",
        gridX = 93,
        gridY = 87,
        forecastUrl = "https://api.weather.gov/gridpoints/MTR/93,87/forecast",
        observationStationsUrl = "https://api.weather.gov/gridpoints/MTR/93,87/stations",
    )

    private fun freshObs() = NwsApi.Observation(
        timestamp = Instant.now().minusSeconds(300).toString(),
        temperatureCelsius = 15.0f,
        textDescription = "Clear",
    )

    @Test
    fun `post-wake fresh DesktopWeatherService skips points lookup on SQLite station cache hit`() = runTest {
        val dbDir = Files.createTempDirectory("nws-station-cache-test")
        val db = DesktopWeatherDatabase(dbDir.resolve("weather.db")).apply { initialize() }
        val dao = DesktopWeatherDao(db)
        val metar = mockk<NwsMetarTextApi>()
        coEvery { metar.fetchLatest(any()) } returns FetchOutcome.NoData

        // 1. Pre-sleep service discovers stations via /points/ + /stations and persists to SQLite.
        val api1 = mockk<NwsApi>()
        coEvery { api1.getGridPoint(any(), any()) } returns grid
        coEvery { api1.getObservationStations(grid.observationStationsUrl!!) } returns listOf(station)
        coEvery { api1.getLatestObservationDetailedResult("KNUQ", any()) } returns FetchOutcome.Success(freshObs())
        coEvery { api1.getRecentObservationsResult("KNUQ", any()) } returns
            FetchOutcome.Success(NwsApi.RecentObservations.of(listOf(freshObs())))
        coEvery { api1.getObservations("KNUQ", any(), any()) } returns listOf(freshObs())

        val service1 = DesktopWeatherService(
            latitude = 37.4166014,
            longitude = -122.0888722,
            weatherSource = "NWS",
            weatherDao = dao,
            injectedNwsApi = api1,
            injectedNwsMetarTextApi = metar,
        )
        try {
            val first = service1.fetchObservationsOnly(recentOnly = true)
            assertNotNull(first.providerCurrentTemp)
            coVerify(exactly = 1) { api1.getGridPoint(any(), any()) }
            coVerify(exactly = 1) { api1.getObservationStations(any()) }
        } finally {
            service1.close()
        }

        // 2. Post-wake fresh service (mimicking restartWithFreshClients) must NOT call /points/.
        val api2 = mockk<NwsApi>()
        coEvery { api2.getGridPoint(any(), any()) } throws AssertionError("must not call /points/ on fresh cache hit")
        coEvery { api2.getObservationStations(any()) } throws AssertionError("must not call /stations on fresh cache hit")
        coEvery { api2.getLatestObservationDetailedResult("KNUQ", any()) } returns FetchOutcome.Success(freshObs())
        coEvery { api2.getRecentObservationsResult("KNUQ", any()) } returns
            FetchOutcome.Success(NwsApi.RecentObservations.of(listOf(freshObs())))
        coEvery { api2.getObservations("KNUQ", any(), any()) } returns listOf(freshObs())

        val service2 = DesktopWeatherService(
            latitude = 37.4166014,
            longitude = -122.0888722,
            weatherSource = "NWS",
            weatherDao = dao,
            injectedNwsApi = api2,
            injectedNwsMetarTextApi = metar,
        )
        try {
            val second = service2.fetchObservationsOnly(recentOnly = true)
            assertNotNull("post-wake fetch should succeed from cached stations", second.providerCurrentTemp)
            assertTrue(second.rawObservations.isNotEmpty())
            assertEquals(listOf(station), service2.nwsObservationStations().valueOrNull())
        } finally {
            service2.close()
        }

        // 3. Expired SQLite cache + /points/ timeout rescues with the stale cached station list.
        val siteKey = NwsStationDiscovery.cacheKey(37.4166014, -122.0888722)
        dao.upsertStationCache(
            siteKey,
            listOf(station),
            updatedAtMs = System.currentTimeMillis() - NwsStationDiscovery.STATION_CACHE_MAX_AGE_MS - 60_000L,
        )
        val api3 = mockk<NwsApi>()
        coEvery { api3.getGridPoint(any(), any()) } throws IOException("points timeout")
        coEvery { api3.getLatestObservationDetailedResult("KNUQ", any()) } returns FetchOutcome.Success(freshObs())
        coEvery { api3.getRecentObservationsResult("KNUQ", any()) } returns
            FetchOutcome.Success(NwsApi.RecentObservations.of(listOf(freshObs())))
        coEvery { api3.getObservations("KNUQ", any(), any()) } returns listOf(freshObs())

        val service3 = DesktopWeatherService(
            latitude = 37.4166014,
            longitude = -122.0888722,
            weatherSource = "NWS",
            weatherDao = dao,
            injectedNwsApi = api3,
            injectedNwsMetarTextApi = metar,
        )
        try {
            val rescued = service3.fetchObservationsOnly(recentOnly = true)
            assertNotNull("expired station cache should rescue /points/ timeout", rescued.providerCurrentTemp)
            coVerify(exactly = 1) { api3.getGridPoint(any(), any()) }
        } finally {
            service3.close()
        }
    }
}
