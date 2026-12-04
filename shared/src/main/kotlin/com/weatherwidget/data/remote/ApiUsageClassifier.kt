package com.weatherwidget.data.remote

import java.time.Instant
import java.time.ZoneId

/**
 * Which `api_usage_stats` row an HTTP request counts against: the source by host, the endpoint by
 * path. One rule for Android's `HttpSend` interceptor and desktop's `ResponseObserver`.
 *
 * Providers bill per endpoint (Google's quotas are `ForecastHoursQueriesPerDay`,
 * `ForecastDaysQueriesPerDay`, …), so a per-source total cannot be checked against a console.
 * The endpoint is the path with ids taken out, so rows stay few: a version segment (`v1`, `2.5`) is
 * dropped, a `:method` suffix is cut (`forecast/hours:lookup` → `forecast/hours`), and any segment
 * holding a digit — coordinates, grid points, station ids — becomes `{id}`. Coordinates must never
 * reach the table.
 *
 * The row's day is the provider's quota day ([usageDayMs]), so a day's count lines up with the
 * provider's console wherever the device is.
 */
object ApiUsageClassifier {
    data class Key(val source: String, val endpoint: String)

    private val VERSION_SEGMENT = Regex("""v?\d+(\.\d+)?""")
    private const val MAX_SEGMENTS = 4

    fun sourceForHost(host: String): String? = when {
        host.contains("silurian.ai") -> "SILURIAN"
        host.contains("tomorrow.io") -> "TOMORROW_IO"
        host.contains("weather.gov") -> "NWS"
        host.contains("open-meteo.com") -> "OPEN_METEO"
        host.contains("openweathermap.org") -> "OPEN_WEATHER_MAP"
        host.contains("weatherapi.com") -> "WEATHER_API"
        host == "weather.googleapis.com" -> "GOOGLE_WEATHER"
        host == "maps.googleapis.com" -> GOOGLE_GEOCODING
        host.contains("synopticdata.com") -> SYNOPTIC
        // The radar view's NWS mosaics (opengeo.ncep.noaa.gov) count as NWS.
        host.endsWith("ncep.noaa.gov") -> "NWS"
        host.endsWith("rainviewer.com") -> RAINVIEWER
        host.endsWith("mesonet.agron.iastate.edu") -> IEM_HRRR
        else -> null
    }

    fun endpointForPath(path: String): String =
        path.split('/')
            .filter { it.isNotEmpty() }
            .filterNot { VERSION_SEGMENT.matches(it) }
            .map { it.substringBefore(':') }
            .map { segment -> if (segment.any(Char::isDigit)) "{id}" else segment }
            .take(MAX_SEGMENTS)
            .joinToString("/")

    /**
     * [query] (encoded) only separates the Open-Meteo rain map grid — one multi-location
     * `/v1/forecast` call (`latitude=a,b,c…`) — from the ordinary forecast fetch on the same path, so
     * Usage stats shows it as its own `forecast/grid` row — and the 15-minute nowcast and its
     * coverage probe (`forecast_minutely_15=`, which the forecast fetch never sends) as
     * `forecast/nowcast`.
     */
    fun classify(host: String, path: String, query: String = ""): Key? =
        sourceForHost(host)?.let { source ->
            radarEndpoint(host, query)?.let { return Key(source, it) }
            val endpoint = endpointForPath(path)
            val openMeteoForecast = source == "OPEN_METEO" && endpoint == "forecast"
            Key(
                source,
                when {
                    openMeteoForecast && GRID_LATITUDES.containsMatchIn(query) -> "forecast/grid"
                    openMeteoForecast && NOWCAST_QUERY.containsMatchIn(query) -> "forecast/nowcast"
                    else -> endpoint
                },
            )
        }

    const val RAINVIEWER = "RAINVIEWER"
    const val IEM_HRRR = "IEM_HRRR"
    const val GOOGLE_GEOCODING = "GOOGLE_GEOCODING"
    const val SYNOPTIC = "SYNOPTIC"

    /** Usage rows for ids that are not a [com.weatherwidget.data.model.WeatherSource]. */
    val NON_SOURCE_NAMES = mapOf(
        RAINVIEWER to "RainViewer",
        IEM_HRRR to "IEM HRRR",
        GOOGLE_GEOCODING to "Google Geocoding",
        SYNOPTIC to "Synoptic",
    )

    /**
     * The radar view (`shared.radar`) and HRRR forecast radar (`shared.rainmap`): `radar/list` /
     * `radar/frame` and `hrrr/meta` / `hrrr/frame`. Tile and WMS paths are otherwise all ids.
     */
    private fun radarEndpoint(host: String, query: String): String? = when {
        host.endsWith("ncep.noaa.gov") ->
            if (query.contains("request=GetCapabilities", ignoreCase = true)) "radar/list" else "radar/frame"
        host.endsWith("mesonet.agron.iastate.edu") ->
            if (query.contains("request=GetMap", ignoreCase = true)) "hrrr/frame" else "hrrr/meta"
        host == "api.rainviewer.com" -> "radar/list"
        host.endsWith("rainviewer.com") -> "radar/frame"
        else -> null
    }

    private val NOWCAST_QUERY = Regex("""(^|&)forecast_minutely_15=""")

    private val GRID_LATITUDES = Regex("""(^|&)latitude=[^&]*(,|%2C)""", RegexOption.IGNORE_CASE)

    /** The zone whose midnight starts [source]'s quota day; null when the provider publishes none. */
    fun quotaZone(source: String): ZoneId? =
        if (source == "GOOGLE_WEATHER" || source == GOOGLE_GEOCODING) GoogleQuota.ZONE else null

    /**
     * The `date` key for a request to [source] at [now]: that day's UTC-midnight epoch ms, the day
     * taken in the provider's quota zone (Pacific for Google), else in [localZone].
     */
    fun usageDayMs(source: String, now: Instant, localZone: ZoneId): Long =
        now.atZone(quotaZone(source) ?: localZone).toLocalDate().toEpochDay() * 86_400_000L

    /** HTTP 429: the provider refused for quota or rate. Counted apart from other errors. */
    fun isQuotaRefusal(status: Int): Boolean = status == 429

    fun isError(status: Int): Boolean = status >= 400
}
