package com.weatherwidget.shared.observations

import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.remote.FetchOutcome
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.test.category.ShortDuration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.experimental.categories.Category
import java.io.IOException

@Category(ShortDuration::class)
class NwsStationDiscoveryTest {

    private class MapStationCache : NwsStationDiscovery.StationCache {
        val entries = mutableMapOf<String, NwsStationDiscovery.StationCache.Entry>()
        override fun read(key: String): NwsStationDiscovery.StationCache.Entry? = entries[key]
        override fun write(key: String, stations: List<NwsApi.StationInfo>, savedAtMs: Long) {
            entries[key] = NwsStationDiscovery.StationCache.Entry(stations, savedAtMs)
        }
    }

    private val sampleStations = listOf(
        NwsApi.StationInfo("KNUQ", "Moffett Field", 37.4058, -122.0481, StationType.OFFICIAL),
        NwsApi.StationInfo("AW020", "AE6EO", 37.4015, -122.1052, StationType.PERSONAL),
    )

    private val sampleGrid = NwsApi.GridPointInfo(
        gridId = "MTR",
        gridX = 93,
        gridY = 87,
        forecastUrl = "https://api.weather.gov/gridpoints/MTR/93,87/forecast",
        observationStationsUrl = "https://api.weather.gov/gridpoints/MTR/93,87/stations",
    )

    @Test
    fun `fresh site-keyed cache hit skips gridpoint and station list requests including GPS jitter`() = runTest {
        val cache = MapStationCache()
        var nowMs = 1_000_000_000L
        var gridCalls = 0
        var stationCalls = 0

        val discovery = NwsStationDiscovery(
            getGridPoint = { _, _ -> gridCalls++; sampleGrid },
            getObservationStations = { _ -> stationCalls++; sampleStations },
            cache = cache,
            log = { _, _, _ -> },
            clock = { nowMs },
        )

        // First call discovers via /points/ + /stations and populates cache.
        assertEquals(FetchOutcome.Success(sampleStations), discovery.stationsForLocationOutcome(37.4166014, -122.0888722))
        assertEquals(1, gridCalls)
        assertEquals(1, stationCalls)

        // Second call 10 min later (with ~0.0001° GPS jitter) hits cache with zero network calls.
        nowMs += 10 * 60_000L
        assertEquals(FetchOutcome.Success(sampleStations), discovery.stationsForLocationOutcome(37.4167000, -122.0889000))
        assertEquals(sampleStations, discovery.stationsForLocationOrThrow(37.4166014, -122.0888722))
        assertEquals(1, gridCalls)
        assertEquals(1, stationCalls)
    }

    @Test
    fun `different quantized site misses cache and discovers its own stations`() = runTest {
        val cache = MapStationCache()
        val otherStations = listOf(NwsApi.StationInfo("KSFO", "SFO", 37.62, -122.37, StationType.OFFICIAL))
        val otherGrid = sampleGrid.copy(observationStationsUrl = "https://api.weather.gov/gridpoints/MTR/85,105/stations")
        var gridCalls = 0

        val discovery = NwsStationDiscovery(
            getGridPoint = { lat, _ ->
                gridCalls++
                if (lat > 37.5) otherGrid else sampleGrid
            },
            getObservationStations = { url ->
                if (url == otherGrid.observationStationsUrl) otherStations else sampleStations
            },
            cache = cache,
            log = { _, _, _ -> },
            clock = { 1_000_000L },
        )

        assertEquals(FetchOutcome.Success(sampleStations), discovery.stationsForLocationOutcome(37.4166, -122.0889))
        assertEquals(FetchOutcome.Success(otherStations), discovery.stationsForLocationOutcome(37.6200, -122.3700))
        assertEquals(2, gridCalls)
    }

    @Test
    fun `expired cache rescues when gridpoint or station list fails`() = runTest {
        val cache = MapStationCache()
        val logs = mutableListOf<Pair<String, String>>()
        val nowMs = 1_000_000_000L
        val key = NwsStationDiscovery.cacheKey(37.4166, -122.0889)
        cache.write(key, sampleStations, nowMs - NwsStationDiscovery.STATION_CACHE_MAX_AGE_MS - 1_000L)

        // /points/ timeout -> expired cache rescues instead of failing.
        val discoveryGridFail = NwsStationDiscovery(
            getGridPoint = { _, _ -> throw IOException("points timeout") },
            getObservationStations = { _ -> fail("should not call stations"); emptyList() },
            cache = cache,
            log = { tag, msg, _ -> logs += tag to msg },
            clock = { nowMs },
        )

        assertEquals(FetchOutcome.Success(sampleStations), discoveryGridFail.stationsForLocationOutcome(37.4166, -122.0889))
        assertEquals(sampleStations, discoveryGridFail.stationsForLocationOrThrow(37.4166, -122.0889))
        assertTrue(logs.any { (tag, msg) -> tag == "NWS_STATION_CACHE_STALE" && msg.contains("stage=gridpoint") })

        // /stations failure -> expired cache rescues too.
        logs.clear()
        val discoveryStationsFail = NwsStationDiscovery(
            getGridPoint = { _, _ -> sampleGrid },
            getObservationStations = { _ -> throw IOException("stations offline") },
            cache = cache,
            log = { tag, msg, _ -> logs += tag to msg },
            clock = { nowMs },
        )
        assertEquals(FetchOutcome.Success(sampleStations), discoveryStationsFail.stationsForLocationOutcome(37.4166, -122.0889))
        assertTrue(logs.any { (tag, msg) -> tag == "NWS_STATION_CACHE_STALE" && msg.contains("stage=stations") })
    }

    @Test
    fun `gridpoint failure with no cache returns Failed or rethrows original exception`() = runTest {
        val discovery = NwsStationDiscovery(
            getGridPoint = { _, _ -> throw IllegalStateException("nws unavailable") },
            getObservationStations = { _ -> emptyList() },
            cache = MapStationCache(),
            log = { _, _, _ -> },
            clock = { 1_000_000L },
        )

        assertTrue(discovery.stationsForLocationOutcome(37.42, -122.08) is FetchOutcome.Failed)
        try {
            discovery.stationsForLocationOrThrow(37.42, -122.08)
            fail("expected original exception")
        } catch (e: IllegalStateException) {
            assertEquals("nws unavailable", e.message)
        }
    }

    @Test(expected = CancellationException::class)
    fun `cancellation propagates on gridpoint lookup`() = runTest {
        val discovery = NwsStationDiscovery(
            getGridPoint = { _, _ -> throw CancellationException("stop") },
            getObservationStations = { _ -> emptyList() },
            cache = MapStationCache(),
            log = { _, _, _ -> },
        )

        discovery.stationsForLocationOutcome(37.42, -122.08)
    }

    @Test
    fun `empty station list does not overwrite existing expired cache`() = runTest {
        val cache = MapStationCache()
        val nowMs = 1_000_000_000L
        val key = NwsStationDiscovery.cacheKey(37.42, -122.08)
        cache.write(key, sampleStations, nowMs - NwsStationDiscovery.STATION_CACHE_MAX_AGE_MS - 1_000L)

        val discovery = NwsStationDiscovery(
            getGridPoint = { _, _ -> sampleGrid },
            getObservationStations = { _ -> emptyList() },
            cache = cache,
            log = { _, _, _ -> },
            clock = { nowMs },
        )
        val outcome = discovery.stationsForLocationOutcome(37.42, -122.08)

        assertEquals(FetchOutcome.Success(emptyList<NwsApi.StationInfo>()), outcome)
        assertEquals(sampleStations, cache.read(key)?.stations)
    }
}
