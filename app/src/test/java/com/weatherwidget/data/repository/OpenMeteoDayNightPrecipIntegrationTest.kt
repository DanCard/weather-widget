package com.weatherwidget.data.repository

import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.getForecastsInRange
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.data.remote.OpenMeteoApi
import com.weatherwidget.testutil.TestData.dateEpoch
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.widget.WidgetStateManager
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.ZoneId
import com.weatherwidget.test.category.LongDuration
import org.junit.experimental.categories.Category

@RunWith(RobolectricTestRunner::class)
@Category(LongDuration::class)
class OpenMeteoDayNightPrecipIntegrationTest {
    private lateinit var db: WeatherDatabase
    private lateinit var repository: ForecastRepository
    private val json = Json { ignoreUnknownKeys = true }
    private val testLat = 51.5074
    private val testLon = -0.1278

    private val today = LocalDate.now()
    private val tomorrow = today.plusDays(1)
    private val todayStr = today.format(DateTimeFormatter.ISO_LOCAL_DATE)
    private val tomorrowStr = tomorrow.format(DateTimeFormatter.ISO_LOCAL_DATE)
    private val zone = ZoneId.systemDefault()

    @Before
    fun setup() {
        db = TestDatabase.create()
    }

    @After
    fun tearDown() = db.close()

    private fun createRepository(mockResponse: String): ForecastRepository {
        val context = RuntimeEnvironment.getApplication()
        val mockEngine = MockEngine { request ->
            respond(
                content = mockResponse,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val httpClient = HttpClient(mockEngine)
        val openMeteoApi = OpenMeteoApi(httpClient, json)
        val nwsApi = mockk<NwsApi>()
        coEvery { nwsApi.getGridPoint(any(), any()) } throws Exception("NWS unavailable for integration test")
        
        val widgetStateManager = mockk<WidgetStateManager>(relaxed = true)
        every { widgetStateManager.isSourceVisible(any()) } returns true
        every { widgetStateManager.getVisibleSourcesOrder() } returns listOf(WeatherSource.OPEN_METEO)
        every { widgetStateManager.getPrimarySource() } returns WeatherSource.OPEN_METEO
        every { widgetStateManager.getActiveDisplaySourceIds() } returns setOf(WeatherSource.OPEN_METEO.id)

        return ForecastRepository(
            context = context,
            forecastDao = db.forecastDao(),
            hourlyForecastDao = db.hourlyForecastDao(),
            hourlyForecastHistoryDao = db.hourlyForecastHistoryDao(),
            appLogDao = db.appLogDao(),
            nwsApi = nwsApi,
            openMeteoApi = openMeteoApi,
            weatherApi = mockk(relaxed = true),
            silurianApi = mockk(relaxed = true),
            widgetStateManager = widgetStateManager,
            climateNormalDao = db.climateNormalDao(),
            observationDao = db.observationDao(),
            dailyHistoryDao = mockk(relaxed = true),
            observationRepository = mockk(relaxed = true),
            tomorrowIoApi = mockk(relaxed = true),
            openWeatherMapApi = mockk(relaxed = true),
            nwsForecastMapper = mockk(relaxed = true),
        ).apply {
            // Morning wall clock: after 16:00 the same-day cutoffs store no row for today, which failed
            // this test every evening (plans/261005-desktop-forecast-today-is-utc-date-after-5pm.md).
            clock = { java.time.LocalDate.now().atTime(5, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() }
        }
    }

    @Test
    fun `fetching from Open-Meteo extracts day and night precip probability from hourly`() = runTest {
        // Open-Meteo returns hourly.time in the requested `timezone` (UTC when `timezone=UTC`, or
        // local time when `timezone=${zone.id}`); use UTC consistently on both fields.
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")
        val hours = buildList {
            for (h in 20..23) add(today.minusDays(1).atTime(h, 0) to if (h == 22) 80 else 10)
            for (h in 0..7) add(today.atTime(h, 0) to if (h == 4) 50 else 10)
            for (h in 8..19) add(today.atTime(h, 0) to if (h == 10) 20 else 5)
        }
        val timesJson = hours.joinToString(",") { (t, _) ->
            "\"${t.atZone(zone).withZoneSameInstant(ZoneId.of("UTC")).format(fmt)}\""
        }
        val tempsJson = hours.joinToString(",") { "65.0" }
        val codesJson = hours.joinToString(",") { "1" }
        val popsJson = hours.joinToString(",") { (_, pop) -> pop.toString() }

        val mockResponse = """
            {
                "latitude": $testLat,
                "longitude": $testLon,
                "timezone": "UTC",
                "current": {
                    "time": "${todayStr}T12:00",
                    "temperature_2m": 70.0,
                    "weather_code": 1
                },
                "daily": {
                    "time": ["$todayStr"],
                    "temperature_2m_max": [75.0],
                    "temperature_2m_min": [55.0],
                    "weather_code": [1],
                    "precipitation_probability_max": [80]
                },
                "hourly": {
                    "time": [$timesJson],
                    "temperature_2m": [$tempsJson],
                    "weather_code": [$codesJson],
                    "precipitation_probability": [$popsJson]
                }
            }
        """.trimIndent()

        repository = createRepository(mockResponse)

        // Trigger full network fetch
        repository.getWeatherData(testLat, testLon, forceRefresh = true)

        // Query the 'forecasts' table
        val snapshots = db.forecastDao().getForecastsInRange(dateEpoch(todayStr), dateEpoch(tomorrowStr), testLat, testLon)
            .filter { it.source == "OPEN_METEO" }
        
        assertEquals(1, snapshots.size)
        val todaySnap = snapshots.first()

        assertEquals("Daytime probability should be max of 8AM-8PM (20)", 20, todaySnap.daytimePrecipProbability)
        assertEquals("Nighttime probability should be max of 8PM-8AM (80, 50)", 80, todaySnap.nighttimePrecipProbability)
        assertEquals("Daily probability should be preserved", 80, todaySnap.precipProbability)
    }
}
