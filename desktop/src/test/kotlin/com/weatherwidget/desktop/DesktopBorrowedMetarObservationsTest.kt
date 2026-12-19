package com.weatherwidget.desktop

import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.FetchOutcome
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import io.mockk.coEvery
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * Desktop drew no actual temperature curve for Open-Meteo. `fetchObservationsOnly` listed the
 * forecast-only sources under a branch that logged "no current-only desktop path is defined" and
 * returned an empty [RawFetch] — correct while those sources had no actuals, and the whole bug once
 * they began borrowing METAR. The live database showed it plainly: 51,991 NWS rows, zero METAR rows,
 * and not one `METAR_*` log line.
 */
@Category(ShortDuration::class)
class DesktopBorrowedMetarObservationsTest {

    private fun engine(requestedHours: MutableList<Int> = mutableListOf()) = MockEngine { request ->
        val path = request.url.encodedPath
        if (path.endsWith("/metar")) {
            request.url.parameters["hours"]?.toIntOrNull()?.let(requestedHours::add)
        }
        val content = when {
            path.endsWith("/stationinfo") -> stationInfoJson()
            path.endsWith("/metar") -> metarJson()
            else -> "[]"
        }
        respond(
            content = content,
            status = HttpStatusCode.OK,
            headers = headersOf(HttpHeaders.ContentType, "application/json"),
        )
    }

    @Test
    fun `open-meteo observations-only refresh with METAR preference returns borrowed METAR readings`() = runTest {
        val requestedHours = mutableListOf<Int>()
        val service = DesktopWeatherService(
            latitude = 37.42,
            longitude = -122.08,
            weatherSource = WeatherSource.OPEN_METEO.id,
            injectedHttpClient = HttpClient(engine(requestedHours)),
        )
        com.weatherwidget.shared.observations.ActualsProviderResolver.installPreferenceSource { WeatherSource.METAR }
        try {
            val result = service.fetchObservationsOnly(recentOnly = true)

            assertTrue(
                "With METAR preference, Open-Meteo observations-only refresh returns METAR rows",
                result.rawObservations.isNotEmpty(),
            )
            val knuq = result.rawObservations.first { it.stationId == "KNUQ" }
            assertEquals(
                "Borrowed rows keep the provider's provenance; filing them under OPEN_METEO is what " +
                    "the observations primary key now exists to prevent",
                WeatherSource.METAR.id,
                knuq.api,
            )
            // No DAO, so nothing is stored: the recent pull asks for the whole day (MetarFetchWindow).
            assertEquals(listOf(com.weatherwidget.shared.util.MetarFetchWindow.DEEP_HOURS), requestedHours)
        } finally {
            com.weatherwidget.shared.observations.ActualsProviderResolver.resetPreferenceSource()
            service.close()
        }
    }

    @Test
    fun `full refresh mode requests bounded borrowed METAR recovery history`() = runTest {
        val requestedHours = mutableListOf<Int>()
        val service = DesktopWeatherService(
            latitude = 37.42,
            longitude = -122.08,
            weatherSource = WeatherSource.SILURIAN.id,
            injectedHttpClient = HttpClient(engine(requestedHours)),
        )
        // In NWS coverage the default is NWS now; this exercises the METAR path, so choose it.
        com.weatherwidget.shared.observations.ActualsProviderResolver.installPreferenceSource { WeatherSource.METAR }
        try {
            val result = service.fetchObservationsOnly(recentOnly = false)

            assertTrue(result.rawObservations.isNotEmpty())
            assertEquals(listOf(DesktopWeatherService.RECOVERY_BORROWED_METAR_HOURS), requestedHours)
            assertTrue(result.rawObservations.all { it.api == WeatherSource.METAR.id })
        } finally {
            com.weatherwidget.shared.observations.ActualsProviderResolver.resetPreferenceSource()
            service.close()
        }
    }

    /**
     * The 2026-11-21 desktop bug, through the real SQLite DAO and Ktor pipeline: Google's actuals were
     * switched NWS -> METAR, the launch check chose an observations-only refresh, and the recent pull
     * asked for 2 h although no METAR row was stored — 16 rows, 05:35–07:15, and a today high computed
     * from them. The recent pull now asks for the gap since the newest stored METAR row.
     * plans/261121-metar-gap-fetch-window.md
     */
    @Test
    fun `recent METAR pull sizes its window from the newest stored METAR row`() = runTest {
        val dbPath = java.nio.file.Files.createTempFile("borrowed-metar-window", ".db")
        val db = com.weatherwidget.data.local.desktop.DesktopWeatherDatabase(dbPath).apply { initialize() }
        val dao = com.weatherwidget.data.local.desktop.DesktopWeatherDao(db)
        val lat = 37.42
        val lon = -122.08
        val requestedHours = mutableListOf<Int>()
        val service = DesktopWeatherService(
            latitude = lat,
            longitude = lon,
            weatherSource = WeatherSource.GOOGLE_WEATHER.id,
            weatherDao = dao,
            injectedHttpClient = HttpClient(engine(requestedHours)),
        )
        com.weatherwidget.shared.observations.ActualsProviderResolver.installPreferenceSource { WeatherSource.METAR }
        fun storeRow(api: String, ageMs: Long) = dao.upsertObservations(
            listOf(
                com.weatherwidget.data.local.desktop.DesktopObservationEntity(
                    stationId = "KNUQ",
                    stationName = "Moffett",
                    timestamp = System.currentTimeMillis() - ageMs,
                    temperature = 40f,
                    condition = "Clear",
                    locationLat = lat,
                    locationLon = lon,
                    api = api,
                ),
            ),
        )
        try {
            // Only NWS rows stored: the switch case. METAR has nothing, so the whole day.
            storeRow(WeatherSource.NWS.id, ageMs = 10 * 60_000L)
            service.fetchObservationsOnly(recentOnly = true)
            println("no METAR rows -> requested hours=$requestedHours")
            assertEquals(listOf(24), requestedHours)

            // A 5 h sleep gap: 5 h + 30 min margin, rounded up.
            requestedHours.clear()
            storeRow(WeatherSource.METAR.id, ageMs = 5 * 3_600_000L)
            service.fetchObservationsOnly(recentOnly = true)
            println("METAR newest 5 h old -> requested hours=$requestedHours")
            assertEquals(listOf(6), requestedHours)

            // Steady state: a fresh METAR row keeps the cheap 2 h pull.
            requestedHours.clear()
            storeRow(WeatherSource.METAR.id, ageMs = 10 * 60_000L)
            service.fetchObservationsOnly(recentOnly = true)
            println("METAR newest 10 min old -> requested hours=$requestedHours")
            assertEquals(listOf(2), requestedHours)
        } finally {
            com.weatherwidget.shared.observations.ActualsProviderResolver.resetPreferenceSource()
            service.close()
            java.nio.file.Files.deleteIfExists(dbPath)
        }
    }

    @Test
    fun `silurian borrows the same feed`() = runTest {
        val service = DesktopWeatherService(
            latitude = 37.42,
            longitude = -122.08,
            weatherSource = WeatherSource.SILURIAN.id,
            injectedHttpClient = HttpClient(engine()),
        )
        // In NWS coverage the default is NWS now; this exercises the METAR path, so choose it.
        com.weatherwidget.shared.observations.ActualsProviderResolver.installPreferenceSource { WeatherSource.METAR }
        try {
            assertTrue(service.fetchObservationsOnly(recentOnly = true).rawObservations.isNotEmpty())
        } finally {
            com.weatherwidget.shared.observations.ActualsProviderResolver.resetPreferenceSource()
            service.close()
        }
    }

    /**
     * NWS for NWS (user, 2026-10-15): even when Aviation Weather holds a newer KNUQ METAR, the NWS path
     * never asks it — its web leg is NWS's own METAR text file
     * (plans/261015-nws-web-leg-from-nws-tgftp-metar-text.md; this test used to assert the opposite).
     */
    @Test
    fun `NWS never asks Aviation Weather, even when it holds a newer METAR`() = runTest {
        val hits = mutableListOf<String>()
        val nowSeconds = System.currentTimeMillis() / 1000L
        val recording = MockEngine { request ->
            hits += request.url.host + request.url.encodedPath
            val content = when {
                request.url.encodedPath.endsWith("/stationinfo") -> stationInfoJson()
                request.url.encodedPath.endsWith("/metar") -> """
                    [
                      {"icaoId":"KNUQ","obsTime":$nowSeconds,"temp":19.0,"dewp":15.0,
                       "wdir":360,"wspd":5,"visib":"10+","lat":37.4161,"lon":-122.0492,
                       "rawOb":"METAR KNUQ FRESH AUTO 36005KT 10SM CLR 19/15 A2992 RMK AO2"}
                    ]
                """.trimIndent()
                else -> "[]"
            }
            respond(
                content = content,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val nws = mockk<NwsApi>()
        val station = NwsApi.StationInfo(
            "KNUQ", "Moffett Field", 37.4161, -122.0492, StationType.OFFICIAL,
        )
        val grid = NwsApi.GridPointInfo("MTR", 80, 80, "http://dummy/forecast", "http://dummy/stations")
        val old = NwsApi.Observation(
            timestamp = java.time.Instant.ofEpochSecond(nowSeconds - 2 * 3600).toString(),
            temperatureCelsius = 17f,
            textDescription = "Cloudy",
        )
        coEvery { nws.getGridPoint(any(), any()) } returns grid
        coEvery { nws.getObservationStations(any()) } returns listOf(station)
        coEvery { nws.getObservations(any(), any(), any()) } returns listOf(old)
        coEvery { nws.getLatestObservationDetailedResult(any(), any()) } returns FetchOutcome.Success(old)
        coEvery { nws.getRecentObservationsResult(any(), any()) } returns
            FetchOutcome.Success(NwsApi.RecentObservations.of(listOf(old)))
        val service = DesktopWeatherService(
            latitude = 37.42,
            longitude = -122.08,
            weatherSource = WeatherSource.NWS.id,
            injectedHttpClient = HttpClient(recording),
            injectedNwsApi = nws,
        )
        try {
            val result = service.fetchObservationsOnly(recentOnly = true)
            val knuq = result.rawObservations.first { it.stationId == "KNUQ" && it.api == "NWS" }
            assertEquals((nowSeconds - 2 * 3600) * 1000L, knuq.timestamp)
            assertTrue(!knuq.isWebFallback)
            assertTrue(
                "the NWS path must not reach Aviation Weather; hit $hits",
                hits.none { it.contains("aviationweather") },
            )
            assertTrue("its web leg is NWS's own file; hit $hits", hits.any { it.startsWith("tgftp.nws.noaa.gov") })
        } finally {
            service.close()
        }
    }

    // Field names and types mirror the live feed: `id` (not icaoId) for stationinfo, and siteType
    // is an ARRAY. See AviationWeatherApiParseTest for the shapes these are checked against.
    private fun stationInfoJson() = """
        [
          {"id":"KNUQ","site":"Moffett Fed Airfld","lat":37.4161,"lon":-122.0492,"elev":11,"country":"US","siteType":["METAR"]},
          {"id":"KPAO","site":"Palo Alto Arpt","lat":37.4611,"lon":-122.1150,"elev":2,"country":"US","siteType":["METAR"]}
        ]
    """.trimIndent()

    private fun metarJson() = """
        [
          {"icaoId":"KNUQ","obsTime":1756008900,"temp":17.0,"dewp":15.0,"wdir":360,"wspd":5,
           "visib":"10+","lat":37.4161,"lon":-122.0492,
           "rawOb":"METAR KNUQ 241135Z AUTO 36005KT 10SM CLR 17/15 A2992 RMK AO2"}
        ]
    """.trimIndent()
}
