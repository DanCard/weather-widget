package com.weatherwidget.data.remote

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.time.OffsetDateTime
import org.junit.Before
import org.junit.Test
import com.weatherwidget.test.category.ShortDuration
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class OpenWeatherMapApiTest {
    private lateinit var json: Json

    @Before
    fun setup() {
        json =
            Json {
                ignoreUnknownKeys = true
                isLenient = true
            }
    }

    private fun createMockClient(
        currentJson: String,
        forecastJson: String,
        status: HttpStatusCode = HttpStatusCode.OK,
    ): HttpClient {
        return HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    val path = request.url.encodedPath
                    val content = if (path.contains("/weather")) currentJson else forecastJson
                    respond(
                        content = content,
                        status = status,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            }
            install(ContentNegotiation) {
                json(json)
            }
        }
    }

    @Test
    fun `getForecast parses 2_5 weather and forecast responses`() =
        runBlocking {
            val currentWeatherJson =
                """
                {
                  "coord": { "lon": -122.08, "lat": 37.42 },
                  "weather": [
                    { "id": 804, "main": "Clouds", "description": "overcast clouds", "icon": "04d" }
                  ],
                  "main": {
                    "temp": 67.4,
                    "feels_like": 67.0,
                    "temp_min": 65.0,
                    "temp_max": 70.0,
                    "pressure": 1014,
                    "humidity": 60
                  },
                  "dt": 1771894800,
                  "timezone": -25200,
                  "id": 5375480,
                  "name": "Mountain View",
                  "cod": 200
                }
                """.trimIndent()

            val forecastJson =
                """
                {
                  "cod": "200",
                  "message": 0,
                  "cnt": 2,
                  "city": {
                    "id": 5375480,
                    "name": "Mountain View",
                    "coord": { "lat": 37.42, "lon": -122.08 },
                    "country": "US",
                    "timezone": -43200
                  },
                  "list": [
                    {
                      "dt": 1771894800,
                      "main": { "temp": 67.4, "temp_min": 65.0, "temp_max": 68.0 },
                      "weather": [ { "id": 500, "main": "Rain", "description": "light rain", "icon": "10d" } ],
                      "clouds": { "all": 64 },
                      "pop": 0.3,
                      "rain": { "3h": 1.2 },
                      "dt_txt": "2026-02-23 13:00:00"
                    },
                    {
                      "dt": 1771905600,
                      "main": { "temp": 70.8, "temp_min": 68.0, "temp_max": 72.0 },
                      "weather": [ { "id": 800, "main": "Clear", "description": "clear sky", "icon": "01d" } ],
                      "clouds": { "all": 10 },
                      "pop": 0.0,
                      "dt_txt": "2026-02-23 16:00:00"
                    }
                  ]
                }
                """.trimIndent()

            val api = OpenWeatherMapApi(createMockClient(currentWeatherJson, forecastJson), json) { "test-key" }
            val forecast = api.getForecast(37.42, -122.08)

            assertEquals(67.4f, forecast.providerCurrentTemp!!, 0.001f)
            assertEquals("Clouds", forecast.providerCurrentCondition)
            assertEquals(1771894800000L, forecast.providerCurrentObservedAt)

            assertEquals(1, forecast.daily.size)
            assertEquals("2026-02-23", forecast.daily[0].date)
            assertEquals(70.8f, forecast.daily[0].highTemp!!, 0.001f)
            assertNull("afternoon-only slots (13:00, 16:00) do not cover the morning low", forecast.daily[0].lowTemp)
            assertEquals(30, forecast.daily[0].precipProbability)
            assertEquals(1.2f, forecast.daily[0].precipAmountMm!!, 0.001f)

            // Hourly forecasts include 3h entries + interpolated intermediate hours
            assertEquals(4, forecast.hourly.size)
            assertEquals(1771894800000L, forecast.hourly[0].dateTime)
            assertEquals(67.4f, forecast.hourly[0].temperature, 0.001f)
            assertEquals("Rain", forecast.hourly[0].condition)
            assertEquals(30, forecast.hourly[0].precipProbability)
            assertEquals(64, forecast.hourly[0].cloudCover)

            // Intermediate hour +1
            assertEquals(1771894800000L + 3600_000L, forecast.hourly[1].dateTime)
            assertEquals(67.4f + (70.8f - 67.4f) * (1f / 3f), forecast.hourly[1].temperature, 0.01f)

            // Intermediate hour +2
            assertEquals(1771894800000L + 7200_000L, forecast.hourly[2].dateTime)
            assertEquals(67.4f + (70.8f - 67.4f) * (2f / 3f), forecast.hourly[2].temperature, 0.01f)

            // Hour +3 (the second 3h point)
            assertEquals(1771905600000L, forecast.hourly[3].dateTime)
            assertEquals(70.8f, forecast.hourly[3].temperature, 0.001f)
            assertEquals("Clear", forecast.hourly[3].condition)
        }

    @Test
    fun `getForecast handles missing optional fields`() =
        runBlocking {
            val currentWeatherJson =
                """
                {
                  "main": {},
                  "weather": []
                }
                """.trimIndent()

            val forecastJson =
                """
                {
                  "cod": "200",
                  "city": { "timezone": 0 },
                  "list": [
                    {
                      "dt": 1771909200,
                      "main": { "temp": 65.0 },
                      "weather": [ { "main": "Clear" } ]
                    }
                  ]
                }
                """.trimIndent()

            val api = OpenWeatherMapApi(createMockClient(currentWeatherJson, forecastJson), json) { "test-key" }
            val forecast = api.getForecast(37.42, -122.08)

            assertNull(forecast.providerCurrentTemp)
            assertNull(forecast.providerCurrentCondition)
            assertNull(forecast.providerCurrentObservedAt)

            assertEquals(1, forecast.daily.size)
            assertEquals(1, forecast.hourly.size)
            assertNull(forecast.daily[0].precipProbability)
            assertEquals(0f, forecast.daily[0].precipAmountMm!!, 0.001f)
            assertNull(forecast.hourly[0].precipProbability)
            assertEquals(0f, forecast.hourly[0].precipAmountMm!!, 0.001f)
            assertNull(forecast.hourly[0].cloudCover)
        }

    @Test
    fun `getForecast throws ApiAccessException for 401 error`() =
        runBlocking {
            val responseJson =
                """
                {
                  "cod": 401,
                  "message": "Invalid API key. Please see https://openweathermap.org/faq#error401 for more info."
                }
                """.trimIndent()

            val api = OpenWeatherMapApi(createMockClient(responseJson, responseJson, HttpStatusCode.Unauthorized), json) { "test-key" }

            val exception =
                try {
                    api.getForecast(37.42, -122.08)
                    throw AssertionError("Expected ApiAccessException")
                } catch (e: ApiAccessException) {
                    e
                }

            assertEquals(401, exception.statusCode)
            assertEquals(responseJson, exception.detail)
            assertEquals(
                "OpenWeatherMap fetch failed: status 401. Detail: $responseJson",
                exception.message,
            )
        }

    // --- Interpolation, day grouping and request shape ------------------------------------------

    /** Epoch seconds of a local time in the city's zone (UTC-7), as OpenWeatherMap's `dt`. */
    private fun dt(day: Int, hour: Int) = OffsetDateTime.parse("2026-02-%02dT%02d:00:00-07:00".format(day, hour)).toEpochSecond()

    // Three periods three hours apart, a twelve-hour gap, then two more.
    private val fivePeriodsJson =
        """
        {
          "city": { "timezone": -25200 },
          "list": [
            { "dt": ${dt(23, 19)}, "main": { "temp": 60.0 }, "weather": [ { "main": "Clear", "icon": "01n" } ],
              "clouds": { "all": 20 }, "pop": 0.1, "visibility": 10000 },
            { "dt": ${dt(23, 22)}, "main": { "temp": 54.0 }, "weather": [ { "main": "Rain", "icon": "10n" } ],
              "clouds": { "all": 80 }, "pop": 0.7, "visibility": 4000, "rain": { "3h": 3.0 }, "snow": { "3h": 0.6 } },
            { "dt": ${dt(24, 1)}, "main": { "temp": 51.0 }, "weather": [ { "main": "Clouds", "icon": "04n" } ] },
            { "dt": ${dt(24, 13)}, "main": { "temp": 66.0 }, "weather": [ { "main": "Clear" } ],
              "clouds": { "all": 5 }, "pop": 0.0 },
            { "dt": ${dt(24, 16)}, "main": { "temp": 70.0 }, "weather": [ { "main": "Clouds", "icon": "04d" } ], "pop": 0.2 },
            { "main": { "temp": 99.0 }, "weather": [ { "main": "Clear" } ] }
          ]
        }
        """.trimIndent()

    private fun fivePeriods() = runBlocking {
        OpenWeatherMapApi(createMockClient("{}", fivePeriodsJson), json) { "test-key" }.getForecast(37.42, -122.08)
    }

    @Test
    fun `the two hours between three-hourly periods are interpolated, and a longer gap is left open`() {
        val start = dt(23, 19) * 1000L
        val rows = fivePeriods().hourly.map {
            "+${(it.dateTime - start) / 3_600_000L}h %.1f %s pop=%s mm=%.1f cloud=%s".format(
                it.temperature, it.condition, it.precipProbability, it.precipAmountMm, it.cloudCover,
            )
        }
        assertEquals(
            listOf(
                "+0h 60.0 Clear pop=10 mm=0.0 cloud=20",
                "+1h 58.0 Clear pop=30 mm=0.0 cloud=40",
                // Two thirds of the way to a rainy period the condition is already the next one's.
                "+2h 56.0 Rain pop=50 mm=0.0 cloud=60",
                // 3.0 mm rain + 0.6 mm snow over three hours is 1.2 mm in each hour.
                "+3h 54.0 Rain pop=70 mm=1.2 cloud=80",
                // The next period has no rain chance or cloud, so the last known values carry.
                "+4h 53.0 Rain pop=70 mm=1.2 cloud=80",
                "+5h 52.0 Rain pop=70 mm=1.2 cloud=80",
                "+6h 51.0 Clouds pop=null mm=0.0 cloud=null",
                // Twelve hours to the next period: nothing is invented in between.
                "+18h 66.0 Clear pop=0 mm=0.0 cloud=5",
                // A third of the way from 0% to 20% is 6.67%, which rounds to 7.
                "+19h 67.3 Clear pop=7 mm=0.0 cloud=5",
                "+20h 68.7 Clouds pop=13 mm=0.0 cloud=5",
                "+21h 70.0 Clouds pop=20 mm=0.0 cloud=null",
            ),
            rows,
        )
        assertTrue(fivePeriods().hourly.all { it.source == com.weatherwidget.data.model.WeatherSource.OPEN_WEATHER_MAP.id })
    }

    @Test
    fun `an interpolated hour never reports clearer air than its foggier neighbour`() {
        val vis = fivePeriods().hourly.map { it.visibilityMi }
        val clear = vis[0]!!
        val foggy = vis[3]!!
        assertTrue(foggy < clear)
        // +1h keeps the earlier period's value; +2h takes the lower of the two neighbours.
        assertEquals(listOf(clear, clear, foggy, foggy, foggy, foggy, null), vis.take(7))
    }

    @Test
    fun `daily rows group periods by the city's local date and take the condition nearest 1 pm`() {
        val daily = fivePeriods().daily.map {
            "${it.date} high=${it.highTemp} low=${it.lowTemp} ${it.condition} icon=${it.iconToken} " +
                "pop=${it.precipProbability} mm=%.1f".format(it.precipAmountMm)
        }
        assertEquals(
            listOf(
                // Day 23 has only evening periods (19:00, 22:00) -> omitted by OwmDailyCoverage.
                // Day 24 spans 01:00..16:00 (FULL); the 13:00 period has no icon, so the condition stands in.
                "2026-02-24 high=70.0 low=51.0 Clear icon=Clear pop=20 mm=0.0",
            ),
            daily,
        )
    }

    @Test
    fun `a missing or blank API key fails before any request is made`() {
        var requests = 0
        val client = HttpClient(MockEngine) {
            engine { addHandler { requests++; respond("{}", HttpStatusCode.OK) } }
        }
        for (key in listOf(null, "", "  ")) {
            val error = try {
                runBlocking { OpenWeatherMapApi(client, json) { key }.getForecast(37.42, -122.08) }
                null
            } catch (e: IllegalStateException) {
                e
            }
            assertEquals("OPEN_WEATHER_MAP_API_KEY is missing.", error?.message)
        }
        assertEquals(0, requests)
    }

    @Test
    fun `both requests carry the coordinates, the key and imperial units`() {
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    seen += request.url.encodedPath + "?" + request.url.parameters.entries()
                        .sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value.single()}" }
                    respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
        }
        runBlocking { OpenWeatherMapApi(client, json) { "test-key" }.getForecast(37.42, -122.08) }
        assertEquals(
            listOf(
                "/data/2.5/forecast?appid=test-key&lat=37.42&lon=-122.08&units=imperial",
                "/data/2.5/weather?appid=test-key&lat=37.42&lon=-122.08&units=imperial",
            ),
            seen.sorted(),
        )
    }

    private fun forecastOf(vararg periods: String) = runBlocking {
        val body = """{ "city": { "timezone": 0 }, "list": [ ${periods.joinToString(",")} ] }"""
        OpenWeatherMapApi(createMockClient("{}", body), json) { "test-key" }.getForecast(37.42, -122.08)
    }

    @Test
    fun `rain chance is rounded to the nearest percent, not truncated`() {
        // As 32-bit floats 0.53 * 100 and 0.59 * 100 land just under 53 and 59.
        val forecast = forecastOf(
            """{ "dt": 1771902000, "main": { "temp": 65.0 }, "weather": [ { "main": "Rain" } ], "pop": 0.53 }""",
            """{ "dt": 1771945200, "main": { "temp": 65.0 }, "weather": [ { "main": "Rain" } ], "pop": 0.59 }""",
            """{ "dt": 1771988400, "main": { "temp": 65.0 }, "weather": [ { "main": "Rain" } ], "pop": 0.996 }""",
        )
        assertEquals(listOf(53, 59, 100), forecast.hourly.map { it.precipProbability })
    }

    @Test
    fun `a period with no temperature is dropped and the gap it leaves is not interpolated`() {
        val t = 1771902000L
        val forecast = forecastOf(
            """{ "dt": $t, "main": { "temp": 60.0 }, "weather": [ { "main": "Clear" } ] }""",
            """{ "dt": ${t + 10800}, "main": {}, "weather": [ { "main": "Clear" } ] }""",
            """{ "dt": ${t + 21600}, "main": { "temp": 66.0 }, "weather": [ { "main": "Clear" } ] }""",
        )
        assertEquals(listOf(t * 1000 to 60f, (t + 21600) * 1000 to 66f), forecast.hourly.map { it.dateTime to it.temperature })
        assertEquals(listOf(null to 60f), forecast.daily.map { it.highTemp to it.lowTemp })
    }

    // --- Cut-off later days (OwmDailyCoverage). plans/261124-partial-high-days-shared-row-choice-claude.md

    /** The desktop fetch that drew Sunday 2026-11-29's 57.5° high at the Scottsdale site: 08:35 MST. */
    private val sundayFetch = com.weatherwidget.shared.contract.OwmForecastFixture(
        fetchedAt = java.time.Instant.parse("2026-11-24T15:35:00Z"),
        offsetSeconds = -7 * 3600,
        pop = { at -> if (at.toLocalDate().toString() == "2026-11-29") 0.05 else 0.0 },
    )

    @Test
    fun `a later day cut off before the afternoon keeps its low and rain chance but no high`() = runBlocking {
        val daily = sundayFetch.api().getForecast(33.645, -111.911).daily.associateBy { it.date }
        val sundaySlots = sundayFetch.slotTimes.map(sundayFetch::local).filter { it.toLocalDate().toString() == "2026-11-29" }
        println("Sunday slots: ${sundaySlots.map { "${it.hour}h=${"%.1f".format(com.weatherwidget.shared.contract.OwmForecastFixture.diurnal(it))}" }}")
        println("daily: ${daily.values.map { "${it.date} ${it.highTemp}/${it.lowTemp} pop=${it.precipProbability}" }}")

        assertEquals("the window ends at 08:00 Sunday", 8, sundaySlots.maxOf { it.hour })
        val sunday = daily.getValue("2026-11-29")
        assertNull("no afternoon slot: no high (was the pre-dawn max)", sunday.highTemp)
        assertEquals(sundaySlots.minOf { com.weatherwidget.shared.contract.OwmForecastFixture.diurnal(it) }.toFloat(), sunday.lowTemp!!, 0.01f)
        assertEquals("the rain chance is kept as parsed (user, 2026-11-24)", 5, sunday.precipProbability)
        assertTrue("earlier days are complete", (25..28).all { daily.getValue("2026-11-$it").highTemp != null })
    }

    @Test
    fun `a reported high or low is the whole day's, for every slot alignment and cut-off`() = runBlocking {
        // UTC-6, -7, -8 put the 3 h grid on local hours 0/3/…, 2/5/…, 1/4/… — the three alignments.
        for (offsetHours in listOf(-6, -7, -8)) {
            for (slots in 1..40) {
                val fixture = com.weatherwidget.shared.contract.OwmForecastFixture(
                    fetchedAt = java.time.Instant.parse("2026-11-24T15:35:00Z"),
                    offsetSeconds = offsetHours * 3600,
                    slots = slots,
                )
                val daily = fixture.api().getForecast(0.0, 0.0).daily
                val firstDate = fixture.local(fixture.slotTimes.first()).toLocalDate().toString()
                for (day in daily.filter { it.date != firstDate }) {
                    // The day's full set of slots in this alignment: what an uncut window holds.
                    val firstHour = fixture.slotTimes.map(fixture::local).first().hour % 3
                    val full = (firstHour until 24 step 3).map {
                        com.weatherwidget.shared.contract.OwmForecastFixture.diurnal(java.time.LocalDate.parse(day.date).atTime(it, 0))
                    }
                    val where = "offset=$offsetHours slots=$slots date=${day.date} ${day.highTemp}/${day.lowTemp}"
                    day.highTemp?.let { assertEquals(where, full.max().toFloat(), it, 0.01f) }
                    assertNotNull(where, day.lowTemp)
                    assertEquals(where, full.min().toFloat(), day.lowTemp!!, 0.01f)
                }
            }
        }
    }

    @Test
    fun `coverage tiers by the day's latest local slot hour`() {
        assertEquals(
            listOf("OMIT", "OMIT", "LOW_ONLY", "LOW_ONLY", "LOW_ONLY", "FULL", "FULL"),
            listOf(2, 4, 5, 7, 14, 15, 17).map { OwmDailyCoverage.classify(it).name },
        )
    }

    @Test
    fun `coverage tiers classify both head-cut and tail-cut slot spans`() {
        // Head-cut today (ends at 21/22/23):
        assertEquals(OwmDailyCoverage.Coverage.FULL, OwmDailyCoverage.classify(minHour = 1, maxHour = 22))
        assertEquals(OwmDailyCoverage.Coverage.FULL, OwmDailyCoverage.classify(minHour = 4, maxHour = 22))
        assertEquals(OwmDailyCoverage.Coverage.FULL, OwmDailyCoverage.classify(minHour = 5, maxHour = 23))
        assertEquals(OwmDailyCoverage.Coverage.FULL, OwmDailyCoverage.classify(minHour = 6, maxHour = 21))
        assertEquals(OwmDailyCoverage.Coverage.HIGH_ONLY, OwmDailyCoverage.classify(minHour = 7, maxHour = 22))
        assertEquals(OwmDailyCoverage.Coverage.HIGH_ONLY, OwmDailyCoverage.classify(minHour = 8, maxHour = 23))
        assertEquals(OwmDailyCoverage.Coverage.HIGH_ONLY, OwmDailyCoverage.classify(minHour = 13, maxHour = 22))
        assertEquals(OwmDailyCoverage.Coverage.HIGH_ONLY, OwmDailyCoverage.classify(minHour = 16, maxHour = 22))
        assertEquals(OwmDailyCoverage.Coverage.HIGH_ONLY, OwmDailyCoverage.classify(minHour = 17, maxHour = 23))
        assertEquals(OwmDailyCoverage.Coverage.OMIT, OwmDailyCoverage.classify(minHour = 18, maxHour = 21))
        assertEquals(OwmDailyCoverage.Coverage.OMIT, OwmDailyCoverage.classify(minHour = 19, maxHour = 22))
        assertEquals(OwmDailyCoverage.Coverage.OMIT, OwmDailyCoverage.classify(minHour = 22, maxHour = 22))
        // Tail-cut future day starting at 01:00 still covers morning low once 07:00 is reached:
        assertEquals(OwmDailyCoverage.Coverage.LOW_ONLY, OwmDailyCoverage.classify(minHour = 1, maxHour = 7))
        // Middle-only span missing both low (minHour <= 6 && maxHour >= 5) and high (15..17):
        assertEquals(OwmDailyCoverage.Coverage.OMIT, OwmDailyCoverage.classify(minHour = 10, maxHour = 13))
    }

    @Test
    fun `positive temp_kf inflation is stripped via temp_min while negative, zero, and absent temp_kf keep temp`() {
        // Live Mountain View 2026-12-08 shapes: positive temp_kf on slots 0..2 inflates main.temp
        // above the unshifted model forecast in temp_min; negative temp_kf (e.g. Warsaw) has
        // temp == temp_min < temp_max and keeps the cooler temp; absent temp_kf keeps temp.
        val body =
            """
            {
              "city": { "timezone": -28800 },
              "list": [
                { "dt": ${OffsetDateTime.parse("2026-12-08T01:00:00-08:00").toEpochSecond()},
                  "main": { "temp": 47.3, "temp_min": 45.8, "temp_max": 47.3, "temp_kf": 0.83 },
                  "weather": [ { "main": "Clear" } ] },
                { "dt": ${OffsetDateTime.parse("2026-12-08T04:00:00-08:00").toEpochSecond()},
                  "main": { "temp": 45.2, "temp_min": 43.8, "temp_max": 45.2, "temp_kf": 0.78 },
                  "weather": [ { "main": "Clear" } ] },
                { "dt": ${OffsetDateTime.parse("2026-12-08T07:00:00-08:00").toEpochSecond()},
                  "main": { "temp": 48.7, "temp_min": 44.5, "temp_max": 48.7, "temp_kf": 2.33 },
                  "weather": [ { "main": "Clear" } ] },
                { "dt": ${OffsetDateTime.parse("2026-12-08T10:00:00-08:00").toEpochSecond()},
                  "main": { "temp": 52.5, "temp_min": 52.5, "temp_max": 53.7, "temp_kf": -0.67 },
                  "weather": [ { "main": "Clear" } ] },
                { "dt": ${OffsetDateTime.parse("2026-12-08T13:00:00-08:00").toEpochSecond()},
                  "main": { "temp": 61.0, "temp_min": 61.0, "temp_max": 61.0, "temp_kf": 0.0 },
                  "weather": [ { "main": "Clear" } ] },
                { "dt": ${OffsetDateTime.parse("2026-12-08T16:00:00-08:00").toEpochSecond()},
                  "main": { "temp": 62.5, "temp_min": 60.0, "temp_max": 64.0 },
                  "weather": [ { "main": "Clear" } ] },
                { "dt": ${OffsetDateTime.parse("2026-12-08T19:00:00-08:00").toEpochSecond()},
                  "main": { "temp": 59.81, "temp_min": 50.94, "temp_max": 59.81, "temp_kf": 4.93 },
                  "weather": [ { "main": "Clear" } ] }
              ]
            }
            """.trimIndent()
        val forecast = runBlocking {
            OpenWeatherMapApi(createMockClient("{}", body), json) { "test-key" }.getForecast(37.42, -122.08)
        }
        val slotTemps = forecast.hourly
            .filter {
                val h = java.time.Instant.ofEpochMilli(it.dateTime).atOffset(java.time.ZoneOffset.ofHours(-8)).hour
                h in listOf(1, 4, 7, 10, 13, 16, 19)
            }
            .map { it.temperature }
        assertEquals(
            listOf(45.8f, 43.8f, 44.5f, 52.5f, 61.0f, 62.5f, 50.94f),
            slotTemps,
        )
        val day = forecast.daily.single()
        assertEquals(43.8f, day.lowTemp!!, 0.01f)
        assertEquals(62.5f, day.highTemp!!, 0.01f)
    }

    @Test
    fun `today's head-cut slots emit FULL, HIGH_ONLY or OMIT across all fetch hours and 3h alignments`() = runBlocking {
        // Sweep every fetch hour of the day across all three 3 h UTC alignments (-6, -7, -8).
        for (offsetHours in listOf(-6, -7, -8)) {
            val offset = java.time.ZoneOffset.ofHours(offsetHours)
            val date = java.time.LocalDate.of(2026, 12, 7)
            for (fetchHour in 0..23) {
                val fetchInstant = date.atTime(fetchHour, 30).toInstant(offset)
                val fixture = com.weatherwidget.shared.contract.OwmForecastFixture(
                    fetchedAt = fetchInstant,
                    offsetSeconds = offsetHours * 3600,
                )
                val todaySlots = fixture.slotTimes.map(fixture::local).filter { it.toLocalDate() == date }
                val todayRow = fixture.api().getForecast(37.417, -122.089).daily.firstOrNull { it.date == date.toString() }
                if (todaySlots.isEmpty()) {
                    assertNull("offset=$offsetHours fetchHour=$fetchHour no slots", todayRow)
                    continue
                }
                val minHour = todaySlots.minOf { it.hour }
                val maxHour = todaySlots.maxOf { it.hour }
                val slotTemps = todaySlots.map {
                    com.weatherwidget.shared.contract.OwmForecastFixture.diurnal(it)
                }
                val where = "offset=$offsetHours fetch=$fetchHour:30 slots=${todaySlots.map { it.hour }} row=$todayRow"
                when (OwmDailyCoverage.classify(minHour, maxHour)) {
                    OwmDailyCoverage.Coverage.OMIT -> assertNull(where, todayRow)
                    OwmDailyCoverage.Coverage.HIGH_ONLY -> {
                        assertNotNull(where, todayRow)
                        assertEquals(where, slotTemps.max().toFloat(), todayRow!!.highTemp!!, 0.01f)
                        assertNull("must not emit evening/afternoon min as today's low: $where", todayRow.lowTemp)
                    }
                    OwmDailyCoverage.Coverage.FULL -> {
                        assertNotNull(where, todayRow)
                        assertEquals(where, slotTemps.max().toFloat(), todayRow!!.highTemp!!, 0.01f)
                        assertEquals(where, slotTemps.min().toFloat(), todayRow.lowTemp!!, 0.01f)
                    }
                    OwmDailyCoverage.Coverage.LOW_ONLY -> error("40-slot window cannot tail-cut today: $where")
                }
            }
        }
    }
}
