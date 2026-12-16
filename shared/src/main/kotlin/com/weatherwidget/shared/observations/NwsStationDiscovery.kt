package com.weatherwidget.shared.observations

import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.remote.FetchOutcome
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.shared.util.Log
import kotlinx.coroutines.CancellationException

private const val TAG = "NwsStationDiscovery"

/**
 * Shared 24-hour site-keyed NWS observation-station discovery, used by both Android and desktop.
 *
 * Previously both platforms keyed the 24-hour station cache by `observationStationsUrl.hashCode()`,
 * which required calling `api.weather.gov/points/{lat},{lon}` on every observation refresh just to
 * compute the cache key — stalling wake and 10-minute observation refreshes whenever `/points/`
 * was slow or timed out (15+ s on 2026-12-15 wakes at 14:07 and 17:35) even while the station list
 * was already cached locally.
 *
 * Keying the cache by the `LocationMatch`-quantized site (`WRITE_QUANTIZE_DECIMALS`, ~111 m)
 * avoids `/points/` completely on cache hits and lets an expired cached station list rescue
 * refreshes when either `/points/` or `/stations` fails.
 */
class NwsStationDiscovery(
    private val getGridPoint: suspend (Double, Double) -> NwsApi.GridPointInfo,
    private val getObservationStations: suspend (String) -> List<NwsApi.StationInfo>,
    private val cache: StationCache,
    private val log: suspend (tag: String, message: String, level: String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(
        nwsApi: NwsApi,
        cache: StationCache,
        log: suspend (tag: String, message: String, level: String) -> Unit,
        clock: () -> Long = System::currentTimeMillis,
    ) : this(
        getGridPoint = { lat, lon -> nwsApi.getGridPoint(lat, lon) },
        getObservationStations = { url -> nwsApi.getObservationStations(url) },
        cache = cache,
        log = log,
        clock = clock,
    )

    interface StationCache {
        fun read(key: String): Entry?
        fun write(key: String, stations: List<NwsApi.StationInfo>, savedAtMs: Long)

        data class Entry(
            val stations: List<NwsApi.StationInfo>,
            val savedAtMs: Long,
        )
    }

    /**
     * Resolves NWS observation stations for [latitude]/[longitude], distinguishing a transport
     * failure with no usable cache ([FetchOutcome.Failed]) from a definitive empty/unsupported
     * answer ([FetchOutcome.NoData] or [FetchOutcome.Success] of empty list).
     */
    suspend fun stationsForLocationOutcome(
        latitude: Double,
        longitude: Double,
    ): FetchOutcome<List<NwsApi.StationInfo>> {
        val key = cacheKey(latitude, longitude)
        val entry = cache.read(key)
        val cached = entry?.stations.orEmpty()
        val nowMs = clock()
        if (cached.isNotEmpty() && isFresh(entry?.savedAtMs, nowMs)) {
            return FetchOutcome.Success(cached)
        }

        val gridPoint = try {
            getGridPoint(latitude, longitude)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (cached.isNotEmpty()) {
                logStaleRescue(key, "gridpoint", cached.size, e)
                return FetchOutcome.Success(cached)
            }
            Log.e(TAG, "Failed to get NWS grid point for ($latitude, $longitude)", e)
            log(
                "NWS_GRIDPOINT_FAIL",
                "lat=$latitude lon=$longitude error=${e::class.simpleName}:${e.message}",
                "WARN",
            )
            return FetchOutcome.failed(e)
        }

        val stationsUrl = gridPoint.observationStationsUrl.orEmpty()
        if (stationsUrl.isEmpty()) return FetchOutcome.NoData
        return fetchAndCacheFromUrl(
            stationsUrl = stationsUrl,
            cacheKey = key,
            cached = cached,
            nowMs = clock(),
        )
    }

    /**
     * Same cache-first + stale-cache-rescue discovery as [stationsForLocationOutcome], but rethrows
     * the original `/points/` exception when no cached station list exists so callers that classify
     * offline vs source errors (e.g. desktop observation catch-ups) preserve the exact cause.
     */
    suspend fun stationsForLocationOrThrow(
        latitude: Double,
        longitude: Double,
    ): List<NwsApi.StationInfo> {
        val key = cacheKey(latitude, longitude)
        val entry = cache.read(key)
        val cached = entry?.stations.orEmpty()
        val nowMs = clock()
        if (cached.isNotEmpty() && isFresh(entry?.savedAtMs, nowMs)) {
            return cached
        }

        val gridPoint = try {
            getGridPoint(latitude, longitude)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (cached.isNotEmpty()) {
                logStaleRescue(key, "gridpoint", cached.size, e)
                return cached
            }
            throw e
        }

        val stationsUrl = gridPoint.observationStationsUrl.orEmpty()
        if (stationsUrl.isEmpty()) return emptyList()
        return fetchAndCacheFromUrl(
            stationsUrl = stationsUrl,
            cacheKey = key,
            cached = cached,
            nowMs = clock(),
        ).valueOrNull().orEmpty()
    }

    /**
     * URL-keyed lookup retained for callers that already hold a `stationsUrl` (e.g. legacy Android
     * callers/tests). Uses the same 24-hour TTL and stale-cache fallback rules.
     */
    suspend fun stationsFromUrlOutcome(
        stationsUrl: String,
        cacheKey: String,
    ): FetchOutcome<List<NwsApi.StationInfo>> {
        if (stationsUrl.isEmpty()) return FetchOutcome.NoData
        val entry = cache.read(cacheKey)
        val cached = entry?.stations.orEmpty()
        val nowMs = clock()
        if (cached.isNotEmpty() && isFresh(entry?.savedAtMs, nowMs)) {
            return FetchOutcome.Success(cached)
        }
        return fetchAndCacheFromUrl(
            stationsUrl = stationsUrl,
            cacheKey = cacheKey,
            cached = cached,
            nowMs = nowMs,
        )
    }

    private suspend fun fetchAndCacheFromUrl(
        stationsUrl: String,
        cacheKey: String,
        cached: List<NwsApi.StationInfo>,
        nowMs: Long,
    ): FetchOutcome<List<NwsApi.StationInfo>> {
        val fetched = try {
            getObservationStations(stationsUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (cached.isNotEmpty()) {
                logStaleRescue(cacheKey, "stations", cached.size, e)
                return FetchOutcome.Success(cached)
            }
            log(
                "NWS_STATION_LIST_FAIL",
                "key=$cacheKey error=${e::class.simpleName}:${e.message}",
                "WARN",
            )
            Log.e(TAG, "Failed to fetch NWS station list", e)
            return FetchOutcome.failed(e)
        }

        if (fetched.isNotEmpty()) {
            cache.write(cacheKey, fetched, nowMs)
        }
        return FetchOutcome.Success(fetched)
    }

    private suspend fun logStaleRescue(
        cacheKey: String,
        stage: String,
        count: Int,
        error: Exception,
    ) {
        log(
            "NWS_STATION_CACHE_STALE",
            "key=$cacheKey stage=$stage count=$count error=${error::class.simpleName}:${error.message}",
            "WARN",
        )
        Log.w(TAG, "Station refresh ($stage) failed; using $count cached stations", error)
    }

    private fun isFresh(savedAtMs: Long?, nowMs: Long): Boolean {
        if (savedAtMs == null) return false
        val age = nowMs - savedAtMs
        return age in 0 until STATION_CACHE_MAX_AGE_MS
    }

    companion object {
        const val STATION_CACHE_MAX_AGE_MS = 86_400_000L

        /** Quantized site key (~111 m), matching [MetarObservationFetcher.cacheKey]. */
        fun cacheKey(latitude: Double, longitude: Double): String {
            val keyLat = LocationMatch.quantize(latitude)
            val keyLon = LocationMatch.quantize(longitude)
            return "nws_stations_site_${keyLat}_$keyLon"
        }

        val NOOP_CACHE: StationCache = object : StationCache {
            override fun read(key: String): StationCache.Entry? = null
            override fun write(key: String, stations: List<NwsApi.StationInfo>, savedAtMs: Long) = Unit
        }
    }
}
