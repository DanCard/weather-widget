package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.data.remote.AviationWeatherApi
import com.weatherwidget.shared.fog.TafRefreshRunner
import com.weatherwidget.shared.fog.TafSnapshot
import com.weatherwidget.shared.fog.TafStore
import com.weatherwidget.shared.observations.RadarNowSample
import com.weatherwidget.shared.observations.RadarNowSampler
import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.nio.file.Path

/**
 * Integration test over real SQLite [DesktopWeatherDatabase] + [DesktopWeatherRepository] +
 * [CurrentConditionsRun] + [RadarNowSampler] + [TafRefreshRunner]
 * (plans/261218-desktop-fast-actual-temp-after-resume.md).
 */
@Category(ShortDuration::class)
class DesktopObservationsAsyncEnrichmentIntegrationTest {
    private lateinit var tempDbPath: Path
    private lateinit var database: DesktopWeatherDatabase
    private lateinit var dao: DesktopWeatherDao
    private val weatherService = mockk<WeatherApiClient>()

    private val lat = 37.4220
    private val lon = -122.0841
    private val source = "NWS"

    @Before
    fun setup() {
        tempDbPath = Files.createTempFile("weather-async-enrich-test", ".db")
        database = DesktopWeatherDatabase(tempDbPath).apply { initialize() }
        dao = DesktopWeatherDao(database)
    }

    @After
    fun teardown() {
        database.getConnection().close()
        Files.deleteIfExists(tempDbPath)
    }

    @Test
    fun `refreshObservations returns fresh actual temp immediately while radar and TAF are deferred`() = runBlocking {
        val now = (System.currentTimeMillis() / 3600_000L) * 3600_000L
        dao.upsertHourlyForecasts(lat, lon, source, listOf(HourlyForecast(now, 60f, "Clear")))

        val radarGate = CompletableDeferred<Unit>()
        var radarHit = false
        val radarSampler = RadarNowSampler(
            httpClient = HttpClient(MockEngine {
                radarHit = true
                radarGate.await()
                respond(ByteArray(0), HttpStatusCode.InternalServerError)
            }),
            store = object : RadarNowSampler.Store {
                private var s: RadarNowSample? = null
                override fun read() = s
                override fun write(sample: RadarNowSample) { s = sample }
            },
            frames = null,
            nowMs = { now },
        )
        var savedTaf: TafSnapshot? = null
        val tafRunner = TafRefreshRunner(
            api = AviationWeatherApi(
                HttpClient(MockEngine {
                    val fromSec = now / 1000L
                    val toSec = fromSec + 21_600L
                    respond(
                        content = """[{"icaoId":"KSJC","lat":37.36,"lon":-121.93,"validTimeFrom":$fromSec,"validTimeTo":$toSec,"fcsts":[{"timeFrom":$fromSec,"timeTo":$toSec,"clouds":[{"cover":"CLR"}]}]}]""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }),
                Json { ignoreUnknownKeys = true },
            ),
            store = object : TafStore {
                override fun read() = savedTaf
                override fun write(snapshot: TafSnapshot) { savedTaf = snapshot }
            },
            clock = { now },
        )

        val repo = DesktopWeatherRepository(
            weatherService = weatherService,
            weatherDao = dao,
            latitude = lat,
            longitude = lon,
            weatherSource = source,
            currentTimeMillis = { now },
            radarNowSampler = radarSampler,
            tafRefreshRunner = tafRunner,
        )

        val freshObs = ObservationReading(
            stationId = "KNUQ",
            stationName = "Moffett",
            timestamp = now,
            temperature = 59.0f,
            condition = "Clear",
            locationLat = lat,
            locationLon = lon,
            api = "NWS",
        )
        coEvery { weatherService.fetchFeedObservations(any(), recentOnly = true) } returns RawFetch(
            rawObservations = listOf(freshObs),
            providerCurrentTemp = 59.0f,
            providerCurrentCondition = "Clear",
            providerCurrentObservedAt = now,
        )

        var deferredEnrichments: (suspend () -> Boolean)? = null
        val snapshot = repo.refreshObservations(
            reason = "obs_refresh",
            onEnrichmentsReady = { deferredEnrichments = it },
        )

        // Fresh actual temperature is already persisted and returned while radar hasn't even started.
        assertEquals(59.0f, snapshot.resolved.currentObservedTemp!!, 0.1f)
        assertFalse("stalling radar must not block actual temp publish", radarHit)
        assertNotNull(deferredEnrichments)

        radarGate.complete(Unit)
        val changed = deferredEnrichments!!.invoke()
        assertTrue("radar ran in deferred task", radarHit)
        assertTrue("TAF update should trigger follow-up publish", changed)
        assertEquals(1, savedTaf?.reports?.size)
    }
}
