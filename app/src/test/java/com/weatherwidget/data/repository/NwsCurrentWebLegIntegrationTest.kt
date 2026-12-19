package com.weatherwidget.data.repository

import com.weatherwidget.shared.actuals.InMemoryReducedSignatureStore
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.FetchOutcome
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.data.remote.NwsMetarTextApi
import com.weatherwidget.data.remote.SynopticApi
import com.weatherwidget.test.RobolectricTest
import com.weatherwidget.test.category.LongDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Collections

/**
 * The Android NWS web leg end to end: [NwsCurrentObservationUpdater] + [NwsObservationSource] +
 * shared NwsMetarTextWeb + the real [NwsMetarTextApi] over a mock HTTP engine + Room.
 *
 * KNUQ, 2026-10-15: api.weather.gov lagged at 11:55 while NWS's own METAR text file had 12:35. The
 * stored KNUQ row must be the text file's, filed as NWS's. With no Synoptic fallback injected,
 * stations without a METAR file keep their API reading and no third-party host is asked. A second
 * end-to-end case covers the user-approved stale-station Synoptic fallback (2026-10-23).
 */
@Category(LongDuration::class)
class NwsCurrentWebLegIntegrationTest : RobolectricTest() {
    private lateinit var db: WeatherDatabase
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val lat = 37.4168
    private val lon = -122.0891

    private val stations = listOf(
        NwsApi.StationInfo("AW020", "AW020", 37.43, -122.08, StationType.PERSONAL),
        NwsApi.StationInfo("KNUQ", "Moffett", 37.41, -122.05, StationType.OFFICIAL),
        NwsApi.StationInfo("KPAO", "Palo Alto", 37.46, -122.12, StationType.OFFICIAL),
        NwsApi.StationInfo("LOAC1", "LOAC1", 37.36, -122.03, StationType.RAWS),
        NwsApi.StationInfo("KSJC", "San Jose", 37.36, -121.93, StationType.OFFICIAL),
    )

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(context, WeatherDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun teardown() = db.close()

    private val now: ZonedDateTime = ZonedDateTime.now(ZoneOffset.UTC).withSecond(0).withNano(0)
    private fun minutesAgo(m: Long) = now.minusMinutes(m)
    private fun iso(t: ZonedDateTime) = DateTimeFormatter.ISO_INSTANT.format(t.toInstant())

    /** NWS's file for [id] reported [m] minutes ago at [tempC] (T-group tenths). */
    private fun metarFile(id: String, m: Long, tempC: Float): String {
        val t = minutesAgo(m)
        val tenths = String.format("%04d", Math.round(tempC * 10))
        return t.format(DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm")) + "\n" +
            "$id ${t.format(DateTimeFormatter.ofPattern("ddHHmm"))}Z AUTO 00000KT 9SM CLR 23/03 A3011 RMK AO2 T0${tenths.drop(1)}0030\n"
    }

    @Test
    fun `KNUQ's newer NWS text report is stored as NWS's, others keep the API, no third-party host`() = runBlocking {
        val api = mockk<NwsApi>()
        coEvery { api.getGridPoint(any(), any()) } returns NwsApi.GridPointInfo(
            gridId = "MTR", gridX = 1, gridY = 1,
            forecastUrl = "https://example.invalid/forecast",
            observationStationsUrl = "https://example.invalid/stations",
        )
        coEvery { api.getObservationStations(any()) } returns stations
        // The API: every station 40 minutes behind.
        coEvery { api.getRecentObservationsResult(any(), any()) } answers {
            FetchOutcome.Success(
                NwsApi.RecentObservations.of(
                    listOf(
                        NwsApi.Observation(timestamp = iso(minutesAgo(45)), temperatureCelsius = 22f, textDescription = "Clear"),
                    ),
                ),
            )
        }

        val files = mapOf(
            "KNUQ" to metarFile("KNUQ", 5, 23.0f),
            // KPAO's file is older than its API reading: the API keeps it.
            "KPAO" to metarFile("KPAO", 70, 21.0f),
        )
        val requested = Collections.synchronizedList(mutableListOf<String>())
        val http = HttpClient(MockEngine { request ->
            requested += request.url.toString()
            val id = request.url.encodedPath.substringAfterLast('/').removeSuffix(".TXT")
            val body = files[id]
            if (request.url.host == "tgftp.nws.noaa.gov" && body != null) {
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/plain"))
            } else {
                respondError(HttpStatusCode.NotFound)
            }
        }) { followRedirects = false }

        val dailyStore = DailyActualsStore(
            db.observationDao(), db.dailyHistoryDao(), db.appLogDao(), db.hourlyForecastDao(),
            PersonalStationWeightProvider { 1.0 }, InMemoryReducedSignatureStore(),
        )
        val source = NwsObservationSource(context, api, db.appLogDao(), metarTextApi = null)
        val updater = NwsCurrentObservationUpdater(
            source, db.observationDao(), db.dailyHistoryDao(), db.appLogDao(), dailyStore,
            NwsMetarTextApi(http), PersonalStationWeightProvider { 1.0 },
        )

        updater.fetchNwsCurrent(lat, lon)

        val rows = db.observationDao().getRecentObservations(0L).filter { it.api == WeatherSource.NWS.id }
        val knuq = rows.filter { it.stationId == "KNUQ" }.maxBy { it.timestamp }
        assertEquals(minutesAgo(5).toInstant().toEpochMilli(), knuq.timestamp)
        assertEquals(73.4f, knuq.temperature, 0.05f)
        assertTrue(knuq.isWebFallback)
        assertTrue(knuq.isMetar)

        val kpao = rows.filter { it.stationId == "KPAO" }.maxBy { it.timestamp }
        assertFalse("KPAO's API reading is newer than its file", kpao.isWebFallback)
        val loac1 = rows.single { it.stationId == "LOAC1" }
        assertFalse("no METAR file for a RAWS station", loac1.isWebFallback)

        assertTrue(requested.toString(), requested.all { it.startsWith(NwsMetarTextApi.BASE_URL + "/") })
        val expectedRequested = stations.filter { it.type != StationType.PERSONAL && it.type != StationType.RAWS }.map { it.id }.toSet()
        assertEquals(expectedRequested, requested.map { it.substringAfterLast('/').removeSuffix(".TXT") }.toSet())

        val deltas = db.appLogDao().getLogsByTag("OBS_WEB_API_DELTA", 20).map { it.message }
        assertTrue(deltas.toString(), deltas.any { "station=KNUQ" in it && "transport=nws_metar_text" in it && "chosen=web" in it })
        Unit
    }

    @Test
    fun `stale personal NWS station stores fresher Synoptic fallback`() = runBlocking {
        val api = mockk<NwsApi>()
        coEvery { api.getGridPoint(any(), any()) } returns NwsApi.GridPointInfo(
            gridId = "MTR", gridX = 1, gridY = 1,
            forecastUrl = "https://example.invalid/forecast",
            observationStationsUrl = "https://example.invalid/stations",
        )
        coEvery { api.getObservationStations(any()) } returns listOf(stations.first())
        val stale = NwsApi.Observation(
            timestamp = iso(minutesAgo(240)), temperatureCelsius = 10f, textDescription = "Clear",
        )
        coEvery { api.getRecentObservationsResult(any(), any()) } returns
            FetchOutcome.Success(NwsApi.RecentObservations.of(listOf(stale)))
        coEvery { api.getObservations(any(), any(), any()) } returns listOf(stale)

        val requested = mutableListOf<String>()
        val synoptic = SynopticApi(
            HttpClient(MockEngine { request ->
                requested += request.url.toString()
                respond(
                    """{"SUMMARY":{"RESPONSE_CODE":1},"STATION":[{"STID":"AW020","NAME":"AW020","OBSERVATIONS":{"date_time":["${iso(minutesAgo(5))}"],"air_temp_set_1":[14.4]}}]}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }),
            kotlinx.serialization.json.Json { ignoreUnknownKeys = true },
            tokenProvider = { "configured-token" },
        )
        val dailyStore = DailyActualsStore(
            db.observationDao(), db.dailyHistoryDao(), db.appLogDao(), db.hourlyForecastDao(),
            PersonalStationWeightProvider { 1.0 }, InMemoryReducedSignatureStore(),
        )
        val source = NwsObservationSource(context, api, db.appLogDao(), synopticApi = synoptic)
        val updater = NwsCurrentObservationUpdater(source, db.observationDao(), db.dailyHistoryDao(), db.appLogDao(), dailyStore)

        updater.fetchNwsCurrent(lat, lon)

        val row = db.observationDao().getRecentObservations(0L)
            .filter { it.stationId == "AW020" }
            .maxBy { it.timestamp }
        assertEquals(minutesAgo(5).toInstant().toEpochMilli(), row.timestamp)
        assertEquals(57.92f, row.temperature, 0.05f)
        assertTrue(row.isWebFallback)
        assertTrue(requested.isNotEmpty())
        assertTrue(requested.all { it.contains("api.synopticdata.com") && it.contains("STID=AW020") })
        assertTrue(db.appLogDao().getLogsByTag("OBS_SYNOPTIC_FALLBACK", 10).isNotEmpty())
    }

    @Test
    fun `tgftp failure rescues KNUQ via Synoptic even when api weather gov is under 60 min old`() = runBlocking {
        // 2026-12-06 desktop vs Fold 4 regression: KNUQ's api.weather.gov reading was 39 min old
        // (42.8°F) while KNUQ's tgftp METAR text timed out. Synoptic must rescue KNUQ with its
        // newer 44.6°F reading even though the API reading is under the 60-min stale threshold.
        val api = mockk<NwsApi>()
        coEvery { api.getGridPoint(any(), any()) } returns NwsApi.GridPointInfo(
            gridId = "MTR", gridX = 1, gridY = 1,
            forecastUrl = "https://example.invalid/forecast",
            observationStationsUrl = "https://example.invalid/stations",
        )
        coEvery { api.getObservationStations(any()) } returns listOf(stations[0], stations[1]) // AW020, KNUQ
        coEvery { api.getRecentObservationsResult("AW020", any()) } returns FetchOutcome.Success(
            NwsApi.RecentObservations.of(
                listOf(NwsApi.Observation(timestamp = iso(minutesAgo(35)), temperatureCelsius = 5.0f, textDescription = "Clear")),
            ),
        )
        coEvery { api.getRecentObservationsResult("KNUQ", any()) } returns FetchOutcome.Success(
            NwsApi.RecentObservations.of(
                listOf(NwsApi.Observation(timestamp = iso(minutesAgo(39)), temperatureCelsius = 6.0f, textDescription = "Clear")),
            ),
        )

        val tgftpHttp = HttpClient(MockEngine {
            respondError(HttpStatusCode.ServiceUnavailable)
        }) { followRedirects = false }

        val synopticRequested = Collections.synchronizedList(mutableListOf<String>())
        val synoptic = SynopticApi(
            HttpClient(MockEngine { request ->
                synopticRequested += request.url.toString()
                respond(
                    """{"SUMMARY":{"RESPONSE_CODE":1},"STATION":[{"STID":"KNUQ","NAME":"Moffett","OBSERVATIONS":{"date_time":["${iso(minutesAgo(19))}"],"air_temp_set_1":[7.0]}}]}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }),
            kotlinx.serialization.json.Json { ignoreUnknownKeys = true },
            tokenProvider = { "configured-token" },
        )

        val dailyStore = DailyActualsStore(
            db.observationDao(), db.dailyHistoryDao(), db.appLogDao(), db.hourlyForecastDao(),
            PersonalStationWeightProvider { 1.0 }, InMemoryReducedSignatureStore(),
        )
        val source = NwsObservationSource(context, api, db.appLogDao(), synopticApi = synoptic)
        val updater = NwsCurrentObservationUpdater(
            source, db.observationDao(), db.dailyHistoryDao(), db.appLogDao(), dailyStore,
            NwsMetarTextApi(tgftpHttp), PersonalStationWeightProvider { 1.0 },
        )

        updater.fetchNwsCurrent(lat, lon)

        val knuq = db.observationDao().getRecentObservations(0L)
            .filter { it.stationId == "KNUQ" && it.api == WeatherSource.NWS.id }
            .maxBy { it.timestamp }
        assertEquals(minutesAgo(19).toInstant().toEpochMilli(), knuq.timestamp)
        assertEquals(44.6f, knuq.temperature, 0.05f)
        assertTrue(knuq.isWebFallback)

        // AW020 returned NoData (non-METAR) with a 35-min-old API reading, so only KNUQ called Synoptic.
        assertEquals(1, synopticRequested.size)
        assertTrue(synopticRequested.single().contains("STID=KNUQ"))

        val fallbackLogs = db.appLogDao().getLogsByTag("OBS_SYNOPTIC_FALLBACK", 10).map { it.message }
        assertTrue(fallbackLogs.toString(), fallbackLogs.any { "station=KNUQ" in it && "trigger=primary_failed" in it && "outcome=success" in it })
        val deltaLogs = db.appLogDao().getLogsByTag("OBS_WEB_API_DELTA", 10).map { it.message }
        assertTrue(deltaLogs.toString(), deltaLogs.any { "station=KNUQ" in it && "chosen=web" in it })
    }
}
