package com.weatherwidget.data.remote

import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.ZoneId

/**
 * Integration tests verifying dew-point extraction across every supporting API client's Ktor
 * pipeline (`plans/261227-dew-point-and-dense-fog-header-icon.md`).
 */
@Category(ShortDuration::class)
class DewPointApiIntegrationTest {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

    private fun client(handler: (String) -> String): HttpClient = HttpClient(
        MockEngine { req ->
            respond(handler(req.url.toString()), HttpStatusCode.OK, jsonHeaders)
        },
    )

    @Test
    fun `NWS hourly and gridpoints parse dewpoint into Fahrenheit`() = runTest {
        val nws = NwsApi(
            client { url ->
                when {
                    url.endsWith("/forecast/hourly") -> """
                        {
                          "properties": {
                            "updateTime": "2026-12-27T11:30:00+00:00",
                            "periods": [{
                              "startTime": "2026-12-27T04:00:00-08:00",
                              "temperature": 48,
                              "temperatureUnit": "F",
                              "shortForecast": "Patchy Fog",
                              "dewpoint": {"unitCode": "wmoUnit:degC", "value": 8.8889},
                              "probabilityOfPrecipitation": {"value": 0}
                            }]
                          }
                        }
                    """.trimIndent()
                    else -> """
                        {
                          "properties": {
                            "updateTime": "2026-12-27T11:30:00+00:00",
                            "skyCover": {"values": []},
                            "quantitativePrecipitation": {"values": []},
                            "maxTemperature": {"values": []},
                            "minTemperature": {"values": []},
                            "temperature": {"uom": "wmoUnit:degC", "values": [{"validTime": "2026-12-27T11:00:00+00:00/PT1H", "value": 9.0}]},
                            "dewpoint": {"uom": "wmoUnit:degC", "values": [{"validTime": "2026-12-27T11:00:00+00:00/PT1H", "value": 8.5}]}
                          }
                        }
                    """.trimIndent()
                }
            },
            json,
        )
        val grid = NwsApi.GridPointInfo("MTR", 93, 86, "")
        val hourly = nws.getHourlyForecast(grid)
        assertEquals(1, hourly.size)
        assertEquals(48.0f, hourly[0].dewPointF!!, 0.1f)

        val bundle = nws.getGridpointsBundle(grid)
        assertEquals(1, bundle.dewPointByHour.size)
        assertEquals(47.3f, bundle.dewPointByHour.values.single(), 0.1f)
    }

    @Test
    fun `Open-Meteo requests and parses dew_point_2m for hourly and minutely_15`() = runTest {
        var seenUrl = ""
        val api = OpenMeteoApi(
            client { url ->
                seenUrl = url
                """
                    {
                      "timezone": "America/Los_Angeles",
                      "current": {"time": "2026-12-27T04:15", "temperature_2m": 48.0, "weather_code": 45},
                      "daily": {"time": ["2026-12-27"], "temperature_2m_max": [60.0], "temperature_2m_min": [45.0], "weather_code": [45]},
                      "hourly": {
                        "time": ["2026-12-27T04:00"],
                        "temperature_2m": [48.2],
                        "dew_point_2m": [48.1],
                        "weather_code": [45],
                        "visibility": [100.0]
                      },
                      "minutely_15": {
                        "time": ["2026-12-27T04:00"],
                        "temperature_2m": [48.2],
                        "dew_point_2m": [48.0],
                        "weather_code": [45]
                      }
                    }
                """.trimIndent()
            },
            json,
        )
        val raw = api.getForecast(37.417, -122.089, days = 1)
        assertTrue("Expected dew_point_2m in query: $seenUrl", "dew_point_2m" in seenUrl)
        assertEquals(48.1f, raw.hourly.single().dewPointF!!, 0.01f)
        assertEquals(48.0f, raw.subHourly.single().dewPointF!!, 0.01f)
    }

    @Test
    fun `OpenWeatherMap derives dew point from humidity and interpolates across 3-hour gap`() = runTest {
        val api = OpenWeatherMapApi(
            httpClient = client { url ->
                if ("/weather" in url) {
                    """{"dt": 1798372800, "main": {"temp": 48.0}, "weather": [{"main": "Clouds"}]}"""
                } else {
                    """
                        {
                          "city": {"timezone": -28800},
                          "list": [
                            {"dt": 1798372800, "main": {"temp": 48.0, "humidity": 100}, "weather": [{"main": "Clouds"}], "clouds": {"all": 100}, "visibility": 55},
                            {"dt": 1798383600, "main": {"temp": 54.0, "humidity": 70}, "weather": [{"main": "Clouds"}], "clouds": {"all": 80}, "visibility": 5000}
                          ]
                        }
                    """.trimIndent()
                }
            },
            json = json,
            apiKeyProvider = { "test-key" },
        )
        val raw = api.getForecast(37.417, -122.089)
        assertEquals(4, raw.hourly.size)
        assertEquals(48.0f, raw.hourly[0].dewPointF!!, 0.1f)
        assertNotNull(raw.hourly[1].dewPointF)
        assertNotNull(raw.hourly[2].dewPointF)
        assertTrue(raw.hourly[1].dewPointF!! <= raw.hourly[1].temperature)
        assertEquals(44.4f, raw.hourly[3].dewPointF!!, 0.4f)
    }

    @Test
    fun `TomorrowIo, WeatherApi, and GoogleWeather parse hourly dew points`() = runTest {
        // Tomorrow.io
        var tmrwUrl = ""
        val tmrw = TomorrowIoApi(
            httpClient = client { url ->
                tmrwUrl = url
                """
                    {
                      "data": {
                        "timelines": [{
                          "timestep": "1h",
                          "intervals": [{
                            "startTime": "2026-12-27T04:00:00-08:00",
                            "values": {"temperature": 48.3, "dewPoint": 48.1, "weatherCode": 2000, "visibility": 0.2}
                          }]
                        }]
                      }
                    }
                """.trimIndent()
            },
            json = json,
            apiKeyProvider = { "test-key" },
            zoneId = { ZoneId.of("America/Los_Angeles") },
        )
        val tmrwFetch = tmrw.getForecast(37.417, -122.089)
        assertTrue("dewPoint" in tmrwUrl)
        assertEquals(48.1f, tmrwFetch.hourly.single().dewPointF!!, 0.01f)

        // WeatherAPI
        val wapi = WeatherApi(
            httpClient = client {
                """
                    {
                      "current": {"temp_f": 48.0, "last_updated_epoch": 1798372800, "condition": {"text": "Mist"}},
                      "forecast": {
                        "forecastday": [{
                          "date": "2026-12-27",
                          "day": {"maxtemp_f": 60.0, "mintemp_f": 44.0, "condition": {"text": "Mist"}},
                          "hour": [{
                            "time_epoch": 1798372800,
                            "temp_f": 48.0,
                            "dewpoint_f": 47.6,
                            "condition": {"text": "Mist"},
                            "cloud": 93,
                            "vis_miles": 1.0
                          }]
                        }]
                      }
                    }
                """.trimIndent()
            },
            json = json,
            apiKeyProvider = { "test-key" },
        )
        assertEquals(47.6f, wapi.getForecast(37.417, -122.089).hourly.single().dewPointF!!, 0.01f)

        // Google Weather
        val gapi = GoogleWeatherApi(
            httpClient = client { url ->
                when {
                    "currentConditions" in url -> """{"currentTime": "2026-12-27T12:00:00Z", "temperature": {"degrees": 48.0, "unit": "FAHRENHEIT"}, "weatherCondition": {"type": "CLOUDY"}}"""
                    "days:lookup" in url -> """{"forecastDays": []}"""
                    else -> """
                        {
                          "forecastHours": [{
                            "interval": {"startTime": "2026-12-27T12:00:00Z"},
                            "temperature": {"degrees": 48.0, "unit": "FAHRENHEIT"},
                            "dewPoint": {"degrees": 47.2, "unit": "FAHRENHEIT"},
                            "weatherCondition": {"type": "CLOUDY"},
                            "cloudCover": 87
                          }]
                        }
                    """.trimIndent()
                }
            },
            json = json,
            apiKeyProvider = { "test-key" },
        )
        assertEquals(47.2f, gapi.getForecast(37.417, -122.089, parts = com.weatherwidget.data.model.ForecastParts.HOURLY).hourly.single().dewPointF!!, 0.01f)

        // Silurian
        val silurian = SilurianApi(
            httpClient = client {
                """
                    {
                      "utc_offset": -28800,
                      "hourly": [
                        {
                          "timestamp": "2026-12-27T05:00:00",
                          "temperature": 46.5,
                          "dewpoint_temperature": 45.4,
                          "humidity": 96,
                          "weather_code": "partly-cloudy-night"
                        },
                        {
                          "timestamp": "2026-12-27T06:00:00",
                          "temperature": 47.0,
                          "humidity": 95,
                          "weather_code": "partly-cloudy-night"
                        }
                      ]
                    }
                """.trimIndent()
            },
            json = json,
            apiKeyProvider = { "test-key" },
        )
        val silHourly = silurian.getForecast(37.417, -122.089, parts = com.weatherwidget.data.model.ForecastParts.HOURLY).hourly
        assertEquals(2, silHourly.size)
        assertEquals(45.4f, silHourly[0].dewPointF!!, 0.01f)
        assertNotNull(silHourly[1].dewPointF)
        assertEquals(45.7f, silHourly[1].dewPointF!!, 0.4f)
    }
}
