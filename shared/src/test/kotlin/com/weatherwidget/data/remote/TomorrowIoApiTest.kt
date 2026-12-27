package com.weatherwidget.data.remote

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class TomorrowIoApiTest {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private fun createMockClient(hourlyJson: String, dailyJson: String): HttpClient {
        val hourlyTimeline = json.parseToJsonElement(hourlyJson).jsonObject["data"]!!
            .jsonObject["timelines"]!!.jsonArray.single()
        val dailyTimeline = json.parseToJsonElement(dailyJson).jsonObject["data"]!!
            .jsonObject["timelines"]!!.jsonArray.single()
        // Daily first on purpose: production parsing must select by timestep, not array position.
        val combinedJson = buildJsonObject {
            put("data", buildJsonObject {
                put("timelines", JsonArray(listOf(dailyTimeline, hourlyTimeline)))
            })
        }.toString()
        val engine = MockEngine { request ->
            respond(
                content = combinedJson,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        return HttpClient(engine) {
            install(ContentNegotiation) {
                json(json)
            }
        }
    }

    @Test
    fun `getForecast parses hourly and daily data correctly`() = runBlocking {
        val hourlyResponse = """
            {
              "data": {
                "timelines": [
                  {
                    "timestep": "1h",
                    "intervals": [
                      {
                        "startTime": "2026-04-14T18:00:00Z",
                        "values": {
                          "cloudCover": 88.34,
                          "temperature": 65.5,
                          "weatherCode": 1001,
                          "precipitationProbability": 10,
                          "precipitationAccumulation": 0.01
                        }
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        val dailyResponse = """
            {
              "data": {
                "timelines": [
                  {
                    "timestep": "1d",
                    "intervals": [
                      {
                        "startTime": "2026-04-14T00:00:00Z",
                        "values": {
                          "temperatureMax": 70.0,
                          "temperatureMin": 55.0,
                          "weatherCode": 1101,
                          "precipitationProbability": 5,
                          "precipitationAccumulation": 0.2
                        }
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        val mockClient = createMockClient(hourlyResponse, dailyResponse)
        val api = TomorrowIoApi(mockClient, json) { "test-key" }

        val result = api.getForecast(37.4220, -122.0841)

        assertNotNull(result)
        assertNull(result.providerCurrentTemp)
        assertNull(result.providerCurrentCondition)
        assertNull(result.providerCurrentObservedAt)
        
        assertEquals(1, result.hourly.size)
        assertEquals(65.5f, result.hourly[0].temperature, 0.1f)
        assertEquals(88, result.hourly[0].cloudCover!!) // Int conversion
        assertEquals(10, result.hourly[0].precipProbability)
        // precipAmountMm comes from precipitationAccumulation (inches) × 25.4, NOT intensity.
        assertEquals(0.01f * 25.4f, result.hourly[0].precipAmountMm!!, 0.001f)

        assertEquals(1, result.daily.size)
        assertEquals(70.0f, result.daily[0].highTemp!!, 0.1f)
        assertEquals(55.0f, result.daily[0].lowTemp!!, 0.1f)
        assertEquals("2026-04-14", result.daily[0].date)
        assertEquals(5, result.daily[0].precipProbability)
        assertEquals(0.2f * 25.4f, result.daily[0].precipAmountMm!!, 0.001f)
    }

    @Test
    fun `getForecast discounts high-altitude and mid-altitude cloud base decks`() = runBlocking {
        val hourlyResponse = """
            {
              "data": {
                "timelines": [
                  {
                    "timestep": "1h",
                    "intervals": [
                      {
                        "startTime": "2026-10-27T18:00:00Z",
                        "values": {
                          "cloudCover": 99.0,
                          "cloudBase": 9.94,
                          "temperature": 61.0,
                          "weatherCode": 1001
                        }
                      },
                      {
                        "startTime": "2026-10-27T19:00:00Z",
                        "values": {
                          "cloudCover": 78.0,
                          "cloudBase": 3.0,
                          "temperature": 63.0,
                          "weatherCode": 1101
                        }
                      },
                      {
                        "startTime": "2026-10-27T20:00:00Z",
                        "values": {
                          "cloudCover": 90.0,
                          "cloudBase": 1.0,
                          "temperature": 65.0,
                          "weatherCode": 1001
                        }
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        val dailyResponse = """{"data":{"timelines":[{"timestep":"1d","intervals":[]}]}}"""
        val mockClient = createMockClient(hourlyResponse, dailyResponse)
        val api = TomorrowIoApi(mockClient, json) { "test-key" }

        val result = api.getForecast(37.4220, -122.0841)

        assertEquals(3, result.hourly.size)
        // 9.94 miles = 15,997 meters (>= 8,000m) -> 66% discount (x0.34): 99 * 0.34 = 34%
        assertEquals(34, result.hourly[0].cloudCover)
        assertEquals(15_997, result.hourly[0].cloudEnvelopeBaseMeters)

        // 3.0 miles = 4,828 meters (3,000–8,000m) -> 33% discount (x0.67): 78 * 0.67 = 52%
        assertEquals(52, result.hourly[1].cloudCover)
        assertEquals(4_828, result.hourly[1].cloudEnvelopeBaseMeters)

        // 1.0 mile = 1,609 meters (< 3,000m) -> 0% discount: 90%
        assertEquals(90, result.hourly[2].cloudCover)
        assertEquals(1_609, result.hourly[2].cloudEnvelopeBaseMeters)
    }

    /**
     * Every `precipitationProbability` Tomorrow.io has ever sent is an integer multiple of 5, so
     * this guards a provider change rather than a live defect. It matters because the old
     * `jsonPrimitive.intOrNull` read returned null for a fractional value, and a null rain chance
     * renders exactly like a confident 0% — the failure would look like a dry forecast, not a bug.
     */
    @Test
    fun `fractional percentages are rounded rather than dropped`() = runBlocking {
        val hourlyResponse = """
            {
              "data": {
                "timelines": [
                  {
                    "timestep": "1h",
                    "intervals": [
                      {
                        "startTime": "2026-04-14T18:00:00Z",
                        "values": {
                          "cloudCover": 88.34,
                          "temperature": 65.5,
                          "weatherCode": 1001,
                          "precipitationProbability": 4.9,
                          "precipitationAccumulation": 0.01
                        }
                      },
                      {
                        "startTime": "2026-04-14T19:00:00Z",
                        "values": {
                          "temperature": 66.0,
                          "weatherCode": 1001,
                          "precipitationProbability": 0.4,
                          "precipitationAccumulation": 0.0
                        }
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        val dailyResponse = """
            {
              "data": {
                "timelines": [
                  {
                    "timestep": "1d",
                    "intervals": [
                      {
                        "startTime": "2026-04-14T00:00:00Z",
                        "values": {
                          "temperatureMax": 70.0,
                          "temperatureMin": 55.0,
                          "weatherCode": 1101,
                          "precipitationProbability": 32.5,
                          "precipitationAccumulation": 0.2
                        }
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        val api = TomorrowIoApi(createMockClient(hourlyResponse, dailyResponse), json) { "test-key" }

        val result = api.getForecast(37.4220, -122.0841)

        // Rounded, not null. Under the old parse all three of these were null.
        assertEquals(5, result.hourly[0].precipProbability)
        assertEquals(0, result.hourly[1].precipProbability)
        assertEquals(33, result.daily[0].precipProbability)
    }

    @Test
    fun `getForecast throws ApiAccessException when remote returns 429`() = runBlocking {
        val engine = MockEngine { request ->
            respond(
                content = """{"code":429001,"type":"Too Many Calls","message":"The request limit... has been reached..."}""",
                status = HttpStatusCode.TooManyRequests,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val mockClient = HttpClient(engine) {
            install(ContentNegotiation) {
                json(json)
            }
        }
        val api = TomorrowIoApi(mockClient, json) { "test-key" }

        try {
            api.getForecast(37.4220, -122.0841)
            org.junit.Assert.fail("Expected ApiAccessException to be thrown")
        } catch (e: ApiAccessException) {
            assertEquals(HttpStatusCode.TooManyRequests.value, e.statusCode)
            assertEquals(com.weatherwidget.data.model.WeatherSource.TOMORROW_IO, e.source)
        }
    }

    @Test
    fun `hourly request asks for a lookback covering the whole elapsed local day`() = runBlocking {
        var capturedStartTime: String? = null
        var requestCount = 0
        var capturedTimesteps = emptyList<String>()
        val emptyTimeline = """{"data":{"timelines":[{"timestep":"1d","intervals":[]},{"timestep":"1h","intervals":[]}]}}"""
        val engine = MockEngine { request ->
            requestCount++
            capturedStartTime = request.url.parameters["startTime"]
            capturedTimesteps = request.url.parameters.getAll("timesteps").orEmpty()
            respond(
                content = emptyTimeline,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val mockClient = HttpClient(engine) {
            install(ContentNegotiation) { json(json) }
        }
        val api = TomorrowIoApi(mockClient, json) { "test-key" }

        api.getForecast(37.4220, -122.0841)

        // 23 h, not 6: a site fetched for the FIRST time must still receive today's overnight
        // minimum, otherwise its "daily low" is just the earliest hour since it was promoted
        // (Samsung 2026-08-22 — a noon-onward window reported the noon reading as the day's low).
        // 23 rather than 24 because the plan rejects startTime more than 24 h back (403/403003).
        assertEquals(1, requestCount)
        assertEquals(listOf("1h", "1d"), capturedTimesteps)
        assertEquals("nowMinus23h", capturedStartTime)
    }

    @Test
    fun `getFiveMinuteHistory requests elapsed window and preserves native timestamps`() = runBlocking {
        var capturedPath: String? = null
        var capturedStart: String? = null
        var capturedEnd: String? = null
        var capturedUnits: String? = null
        var capturedFields: String? = null
        var capturedTimesteps = emptyList<String>()
        val engine = MockEngine { request ->
            capturedPath = request.url.encodedPath
            capturedStart = request.url.parameters["startTime"]
            capturedEnd = request.url.parameters["endTime"]
            capturedUnits = request.url.parameters["units"]
            capturedFields = request.url.parameters["fields"]
            capturedTimesteps = request.url.parameters.getAll("timesteps").orEmpty()
            respond(
                content = """
                    {
                      "data": {
                        "timelines": [{
                          "timestep": "5m",
                          "intervals": [
                            {"startTime":"2026-08-21T21:10:00Z","values":{"temperature":68.8,"weatherCode":1101,"cloudCover":55.1}},
                            {"startTime":"not-a-time","values":{"temperature":99.0}},
                            {"startTime":"2026-08-21T21:12:00Z","values":{}},
                            {"startTime":"2026-08-21T21:15:00Z","values":{"temperature":69.1,"dewPoint":60.4,"weatherCode":1101,"cloudCover":56.4,"cloudBase":1.0,"cloudCeiling":3.0}}
                          ]
                        }]
                      }
                    }
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val api = TomorrowIoApi(
            HttpClient(engine) { install(ContentNegotiation) { json(json) } },
            json,
            Clock.fixed(Instant.parse("2026-08-21T21:17:42Z"), ZoneOffset.UTC),
        ) { "test-key" }

        val result = api.getFiveMinuteHistory(37.4220, -122.0841, lookbackHours = 1)

        assertEquals("/v4/timelines", capturedPath)
        assertEquals("2026-08-21T20:15:00Z", capturedStart)
        assertEquals("2026-08-21T21:15:00Z", capturedEnd)
        assertEquals("imperial", capturedUnits)
        assertEquals(listOf("5m"), capturedTimesteps)
        assertEquals("temperature,dewPoint,weatherCode,cloudCover,cloudBase,cloudCeiling", capturedFields)
        assertEquals(2, result.subHourly.size)
        assertEquals(1787346600000L, result.subHourly[0].dateTime)
        assertEquals(1787346900000L, result.subHourly[1].dateTime)
        assertEquals(60.4f, result.subHourly[1].dewPointF!!, 0.01f)
        assertEquals(69.1f, result.providerCurrentTemp!!, 0.01f)
        assertEquals("Partly Cloudy", result.providerCurrentCondition)
        assertEquals(56, result.providerCurrentCloudCover)
        assertEquals(1787346900000L, result.providerCurrentObservedAt)
        assertEquals(1_609, result.subHourly[1].cloudEnvelopeBaseMeters)
        assertEquals(4_828, result.subHourly[1].cloudEnvelopeTopMeters)
        assertEquals(null, result.subHourly[1].precipAmountMm)
    }

    @Test
    fun `getForecast aligns daily lows to each day's own 00-09 hourly minimum and sends timezone`() = runBlocking {
        // Recorded Fold 7 shape (2026-12-19): Tomorrow.io's 1d interval runs 06:00 D -> 06:00 D+1,
        // so day D's temperatureMin was day D+1's pre-dawn low (Dec 20: 42.1 from Dec 21 03:00;
        // Dec 21: 38.4 from Dec 22 05:00) instead of day D's own morning low (45.3 and 42.0).
        val zone = ZoneId.of("America/Los_Angeles")
        var capturedTimezone: String? = null

        fun hourlyInterval(localIso: String, temp: Float): String {
            val zdt = LocalDateTime.parse(localIso).atZone(zone)
            return """{"startTime":"${zdt.toOffsetDateTime()}","values":{"temperature":$temp,"weatherCode":1000}}"""
        }

        val dec20Hours = (0..23).map { h ->
            val temp = when (h) {
                2 -> 45.3f
                14 -> 59.4f
                else -> 48.0f
            }
            hourlyInterval("2026-12-20T${"%02d".format(h)}:00:00", temp)
        }
        val dec21Hours = (0..23).map { h ->
            val temp = when (h) {
                3 -> 42.1f
                8 -> 42.0f
                14 -> 51.2f
                else -> 46.0f
            }
            hourlyInterval("2026-12-21T${"%02d".format(h)}:00:00", temp)
        }
        val dec22Hours = (0..12).map { h ->
            val temp = when (h) {
                5 -> 38.4f
                7 -> 37.0f
                else -> 41.0f
            }
            hourlyInterval("2026-12-22T${"%02d".format(h)}:00:00", temp)
        }
        val body = """
            {
              "data": {
                "timelines": [
                  {
                    "timestep": "1d",
                    "intervals": [
                      {"startTime":"2026-12-20T06:00:00-08:00","values":{"temperatureMax":59.4,"temperatureMin":42.1,"weatherCode":1000}},
                      {"startTime":"2026-12-21T06:00:00-08:00","values":{"temperatureMax":51.2,"temperatureMin":38.4,"weatherCode":1000}},
                      {"startTime":"2026-12-22T06:00:00-08:00","values":{"temperatureMax":50.5,"temperatureMin":37.0,"weatherCode":1000}},
                      {"startTime":"2026-12-23T06:00:00-08:00","values":{"temperatureMax":51.7,"temperatureMin":35.9,"weatherCode":1000}}
                    ]
                  },
                  {
                    "timestep": "1h",
                    "intervals": [${(dec20Hours + dec21Hours + dec22Hours).joinToString(",")}]
                  }
                ]
              }
            }
        """.trimIndent()

        val engine = MockEngine { request ->
            capturedTimezone = request.url.parameters["timezone"]
            respond(
                content = body,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val api = TomorrowIoApi(
            httpClient = HttpClient(engine) { install(ContentNegotiation) { json(json) } },
            json = json,
            zoneId = { zone },
        ) { "test-key" }

        val result = api.getForecast(37.4168, -122.0889)

        assertEquals("America/Los_Angeles", capturedTimezone)
        val byDate = result.daily.associateBy { it.date }
        assertEquals(45.3f, byDate["2026-12-20"]!!.lowTemp!!, 0.01f)
        assertEquals(42.0f, byDate["2026-12-21"]!!.lowTemp!!, 0.01f)
        assertEquals(37.0f, byDate["2026-12-22"]!!.lowTemp!!, 0.01f)
        // Dec 23 has no hourly coverage -> keeps provider temperatureMin fallback.
        assertEquals(35.9f, byDate["2026-12-23"]!!.lowTemp!!, 0.01f)
    }

    @Test
    fun `alignDailyToCalendarDay falls back to provider values when morning window is incomplete`() {
        val zone = ZoneId.of("America/Los_Angeles")
        val api = TomorrowIoApi(HttpClient(MockEngine { respond("") }), json, zoneId = { zone }) { "test-key" }
        val day = com.weatherwidget.data.model.DailyForecast("2026-12-20", highTemp = 59.4f, lowTemp = 42.1f, condition = "Clear")
        // Starts at 05:00 -> misses 00:00..04:00, so neither full day nor morning window is covered.
        val partialHourly = (5..12).map { h ->
            com.weatherwidget.data.model.HourlyForecast(
                dateTime = LocalDate.of(2026, 12, 20).atTime(h, 0).atZone(zone).toInstant().toEpochMilli(),
                temperature = 49.0f,
                condition = "Clear",
            )
        }

        val aligned = api.alignDailyToCalendarDay(listOf(day), partialHourly, zone)
        assertEquals(59.4f, aligned.single().highTemp!!, 0.01f)
        assertEquals(42.1f, aligned.single().lowTemp!!, 0.01f)
    }

    /**
     * Fold 7 2026-12-25 (Sat Dec 26 cold front): warm overnight plateau (`04:00 = 56.77°`,
     * `07:00 = 56.12°`, `09:00 = 56.44°`) followed by rain and cooling down to `46.63°` at `23:00`.
     * Full-day hourly coverage must set `56.77 / 46.63` rather than `56.44 / 56.12`.
     */
    @Test
    fun `alignDailyToCalendarDay uses full calendar day extremes on daytime cold front and avoids next-morning leak`() {
        val zone = ZoneId.of("America/Los_Angeles")
        val api = TomorrowIoApi(HttpClient(MockEngine { respond("") }), json, zoneId = { zone }) { "test-key" }
        fun hour(date: LocalDate, h: Int, temp: Float) = com.weatherwidget.data.model.HourlyForecast(
            dateTime = date.atTime(h, 0).atZone(zone).toInstant().toEpochMilli(),
            temperature = temp,
            condition = "Cloudy",
        )

        val sat = LocalDate.of(2026, 12, 26)
        val sun = LocalDate.of(2026, 12, 27)
        val mon = LocalDate.of(2026, 12, 28)

        val satHourly = (0..23).map { h ->
            val temp = when (h) {
                4 -> 56.77f
                7 -> 56.12f
                9 -> 56.44f
                23 -> 46.63f
                else -> if (h < 10) 56.3f else 55.0f - (h - 10) * 0.6f
            }
            hour(sat, h, temp)
        }
        // Sun is cool (max 52.0°), then Mon warms to 58.0° at 04:00 — Sun's 06:00→06:00 1d high would
        // leak Mon 04:00 (58.0°), while Mon only has 00:00..12:00 covered (morning-only fallback).
        val sunHourly = (0..23).map { h ->
            hour(sun, h, when (h) { 6 -> 39.1f; 14 -> 52.0f; else -> 46.0f })
        }
        val monHourly = (0..12).map { h ->
            hour(mon, h, when (h) { 4 -> 58.0f; 7 -> 48.2f; else -> 51.0f })
        }

        val rawDays = listOf(
            // Provider 1d (06:00..06:00): Sat high 56.44 (09:00), min 40.4 (Sun pre-dawn).
            com.weatherwidget.data.model.DailyForecast("2026-12-26", highTemp = 56.44f, lowTemp = 40.4f, condition = "Rain"),
            // Provider 1d (06:00..06:00): Sun high 58.0 (leaked Mon 04:00), min 48.2.
            com.weatherwidget.data.model.DailyForecast("2026-12-27", highTemp = 58.0f, lowTemp = 48.2f, condition = "Fog"),
            // Mon partial day (00:00..12:00 covered): low falls back to morningLow (48.2), high keeps 1d (64.5).
            com.weatherwidget.data.model.DailyForecast("2026-12-28", highTemp = 64.5f, lowTemp = 41.0f, condition = "Clear"),
        )

        val aligned = api.alignDailyToCalendarDay(rawDays, satHourly + sunHourly + monHourly, zone)
            .associateBy { it.date }

        assertEquals(56.77f, aligned["2026-12-26"]!!.highTemp!!, 0.01f)
        assertEquals(46.63f, aligned["2026-12-26"]!!.lowTemp!!, 0.01f)
        assertEquals(52.0f, aligned["2026-12-27"]!!.highTemp!!, 0.01f)
        assertEquals(39.1f, aligned["2026-12-27"]!!.lowTemp!!, 0.01f)
        assertEquals(64.5f, aligned["2026-12-28"]!!.highTemp!!, 0.01f)
        assertEquals(48.2f, aligned["2026-12-28"]!!.lowTemp!!, 0.01f)
    }

    @Test
    fun `weatherCodeToCondition maps codes correctly`() {
        val api = TomorrowIoApi(HttpClient(MockEngine { respond("") }), json) { "test-key" }
        
        assertEquals("Clear", api.weatherCodeToCondition(1000))
        assertEquals("Mostly Clear", api.weatherCodeToCondition(1100))
        assertEquals("Cloudy", api.weatherCodeToCondition(1001))
        assertEquals("Fog", api.weatherCodeToCondition(2000))
        assertEquals("Thunderstorm", api.weatherCodeToCondition(8000))
        assertEquals("Unknown", api.weatherCodeToCondition(9999))
    }
}
