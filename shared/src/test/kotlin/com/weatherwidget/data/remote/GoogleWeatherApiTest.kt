package com.weatherwidget.data.remote

import com.weatherwidget.data.model.ForecastParts
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * Replays responses recorded from the live API on 2026-10-06 (Mountain View, IMPERIAL) from
 * `src/test/resources/google-weather/`.
 */
@Category(ShortDuration::class)
class GoogleWeatherApiTest {

    // Synchronized: the client issues its requests concurrently, and a plain list lost one.
    private val requests: MutableList<HttpRequestData> = java.util.Collections.synchronizedList(mutableListOf())
    private var historyStatus = HttpStatusCode.OK
    private var hoursErrorBody: String? = null
    private var daysErrorBody: String? = null

    /** From this hour page on (1-based), answer [laterPageErrorBody] as a 429, or throw an IOException when null. */
    private var failFromPage: Int? = null
    private var laterPageErrorBody: String? = null
    private var clockMs = java.time.Instant.parse("2026-10-06T18:00:00Z").toEpochMilli()

    private fun fixture(name: String): String =
        requireNotNull(javaClass.classLoader.getResource("google-weather/$name.json")) { name }.readText()

    private fun nextPageToken(name: String): String? =
        Json.parseToJsonElement(fixture(name)).jsonObject["nextPageToken"]?.jsonPrimitive?.content

    private fun MockRequestHandleScope.route(request: HttpRequestData): HttpResponseData {
        requests += request
        val path = request.url.encodedPath
        val body = when {
            path.endsWith("currentConditions:lookup") -> fixture("current")
            path.endsWith("forecast/days:lookup") && daysErrorBody != null ->
                return respond(daysErrorBody!!, HttpStatusCode.TooManyRequests)
            path.endsWith("forecast/days:lookup") -> fixture("days")
            path.endsWith("history/hours:lookup") ->
                if (historyStatus == HttpStatusCode.OK) {
                    fixture("history")
                } else {
                    return respond("""{"error":{"code":429,"status":"RESOURCE_EXHAUSTED"}}""", historyStatus)
                }
            path.endsWith("forecast/hours:lookup") && hoursErrorBody != null ->
                return respond(hoursErrorBody!!, HttpStatusCode.TooManyRequests)
            // Pages 1-3 per fetch: page 1 has no token, 2 and 3 chain from the recorded tokens. Routed
            // by token, never by counting `requests`: hours runs beside current/days/history, and
            // iterating the list while they add can throw ConcurrentModificationException.
            path.endsWith("forecast/hours:lookup") -> {
                val pageName = when (val token = request.url.parameters["pageToken"]) {
                    null -> "hours1"
                    nextPageToken("hours1") -> "hours2"
                    nextPageToken("hours2") -> "hours3"
                    else -> error("unrecorded forecast/hours pageToken $token")
                }
                val failFrom = failFromPage
                if (failFrom != null && pageName.removePrefix("hours").toInt() >= failFrom) {
                    val body = laterPageErrorBody ?: throw java.io.IOException("connection reset on $pageName")
                    return respond(body, HttpStatusCode.TooManyRequests)
                }
                fixture(pageName)
            }
            else -> error("unexpected $path")
        }
        return respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
    }

    private fun api(key: String? = "test-key", engine: MockEngine = MockEngine { route(it) }) =
        GoogleWeatherApi(HttpClient(engine), Json { ignoreUnknownKeys = true }, nowMs = { clockMs }) { key }

    private fun historyCalls() = requests.count { it.url.encodedPath.endsWith("history/hours:lookup") }

    private fun hourPageCalls() = requests.count { it.url.encodedPath.endsWith("forecast/hours:lookup") }

    @org.junit.After
    fun clearQuotaBlocks() = SourceQuotaBlocks.reset()

    /** One full fetch as it would sit in the DB an hour later: its 72 forecast hours and its daily rows. */
    private class Stored(
        val hours: List<com.weatherwidget.data.model.HourlyForecast>,
        val days: Map<java.time.LocalDate, com.weatherwidget.shared.util.DailyForecastWrite.Values>,
        val lows: Map<String, Float?>,
    )

    private suspend fun storedAfterFullFetch(): Stored {
        val first = api().getForecast(37.422, -122.084, includeHistory = false)
        return Stored(
            hours = first.hourly.map { it.copy(fetchedAt = clockMs - 3_600_000L) },
            days = first.daily.associate { d ->
                java.time.LocalDate.parse(d.date) to com.weatherwidget.shared.util.DailyForecastWrite.Values(
                    d.highTemp, d.lowTemp, d.condition, d.iconToken, d.precipProbability, d.precipAmountMm,
                    d.daytimePrecipProbability, d.nighttimePrecipProbability, null, null,
                    com.weatherwidget.shared.util.DailyHourlySummaries.Summary(),
                )
            },
            lows = first.daily.associate { it.date to it.lowTemp },
        )
    }

    private fun Stored.withHigh(offsetDays: Int, delta: Float): Stored {
        val date = days.keys.sorted()[offsetDays]
        return Stored(hours, days + (date to days.getValue(date).let { it.copy(highTemp = it.highTemp!! - delta) }), lows)
    }

    @Test
    fun `unchanged daily forecast requests no hour page and keeps the lows it would have filed`() = runBlocking {
        val stored = storedAfterFullFetch()
        requests.clear()
        val google = api()

        val result = google.getForecast(37.422, -122.084, includeHistory = true, storedHours = stored.hours, storedDays = stored.days)

        assertEquals(0, hourPageCalls())
        assertEquals("history only rides an hour download", 0, historyCalls())
        assertTrue(result.hourlyConfirmedUnchanged)
        assertTrue(result.hourly.isEmpty())
        assertEquals(10, result.daily.size)
        assertEquals("lows filed from the stored hours, as the full fetch filed them", stored.lows, result.daily.associate { it.date to it.lowTemp })
        assertTrue(google.lastHoursPaging!!, google.lastHoursPaging!!.startsWith("pages=0 reason=unchanged"))
        println("GoogleWeatherApiTest: ${google.lastHoursPaging}")
    }

    @Test
    fun `a day that moved fetches every page`() = runBlocking {
        val stored = storedAfterFullFetch().withHigh(offsetDays = 2, delta = 2f)
        requests.clear()
        val google = api()

        val result = google.getForecast(37.422, -122.084, includeHistory = false, storedHours = stored.hours, storedDays = stored.days)

        assertEquals(3, hourPageCalls())
        assertEquals(72, result.hourly.size)
        assertFalse(result.hourlyConfirmedUnchanged)
        assertTrue(google.lastHoursPaging!!, google.lastHoursPaging!!.startsWith("pages=3 reason=daily_changed days=2"))
    }

    @Test
    fun `the hour pages wait for the daily reply when it decides`() = runBlocking {
        val stored = storedAfterFullFetch().withHigh(offsetDays = 1, delta = 2f)
        requests.clear()

        api().getForecast(37.422, -122.084, includeHistory = false, storedHours = stored.hours, storedDays = stored.days)

        val order = requests.map { it.url.encodedPath.substringAfterLast('/') }
        assertTrue(order.toString(), order.indexOf("forecast/days:lookup".substringAfterLast('/')) < order.indexOf("hours:lookup"))
    }

    @Test
    fun `without stored hours every page is fetched`() = runBlocking {
        val google = api()
        google.getForecast(37.422, -122.084, includeHistory = false)
        assertEquals(3, hourPageCalls())
        assertEquals("pages=3 reason=no_stored_hours_given", google.lastHoursPaging)
    }

    @Test
    fun `a NEAR fetch asks 48 h and takes two pages when a day moved`() = runBlocking {
        val stored = storedAfterFullFetch().withHigh(offsetDays = 0, delta = 2f)
        requests.clear()
        val google = api()

        google.getForecast(37.422, -122.084, includeHistory = false, storedHours = stored.hours, hoursAhead = 48, storedDays = stored.days)

        val pages = requests.filter { it.url.encodedPath.endsWith("forecast/hours:lookup") }
        assertTrue(pages.all { it.url.parameters["hours"] == "48" })
        assertEquals(2, pages.size)
        assertTrue(google.lastHoursPaging!!, google.lastHoursPaging!!.startsWith("pages=2 reason=daily_changed"))
    }

    @Test
    fun `an unchanged NEAR fetch takes no page`() = runBlocking {
        val stored = storedAfterFullFetch()
        requests.clear()
        val google = api()

        google.getForecast(37.422, -122.084, includeHistory = false, storedHours = stored.hours, hoursAhead = 48, storedDays = stored.days)

        assertEquals(0, hourPageCalls())
        assertTrue(google.lastHoursPaging!!, google.lastHoursPaging!!.startsWith("pages=0 reason=unchanged"))
    }

    @Test
    fun `a LONG fetch past the stored hours takes every page`() = runBlocking {
        val stored = storedAfterFullFetch()
        requests.clear()
        val google = api()

        google.getForecast(37.422, -122.084, includeHistory = false, storedHours = stored.hours, hoursAhead = 192, storedDays = stored.days)

        val pages = requests.filter { it.url.encodedPath.endsWith("forecast/hours:lookup") }
        assertTrue(pages.all { it.url.parameters["hours"] == "192" })
        assertEquals("the recording's token chain ends at page 3", 3, pages.size)
        assertTrue(google.lastHoursPaging!!, google.lastHoursPaging!!.startsWith("pages=3 reason=tail_short"))
        assertTrue(google.lastHoursPaging!!, google.lastHoursPaging!!.endsWith("hours=192"))
    }

    @Test
    fun `a deeper on-demand horizon past the stored hours takes every page`() = runBlocking {
        val stored = storedAfterFullFetch()
        requests.clear()
        val google = api()

        // An unchanged daily reply would skip a routine fetch; a tapped day past the stored hours needs them.
        google.getForecast(37.422, -122.084, includeHistory = false, storedHours = stored.hours, hoursAhead = 120, storedDays = stored.days)

        val pages = requests.filter { it.url.encodedPath.endsWith("forecast/hours:lookup") }
        assertTrue(pages.all { it.url.parameters["hours"] == "120" })
        assertEquals("the recording's token chain ends at page 3", 3, pages.size)
        assertTrue(google.lastHoursPaging!!, google.lastHoursPaging!!.startsWith("pages=3 reason=tail_short"))
    }

    @Test
    fun `a daily-only fetch makes no hour or history call and keeps the daily forecast`() = runBlocking {
        val google = api()
        val result = google.getForecast(37.422, -122.084, includeHistory = true, parts = ForecastParts.DAILY)

        assertEquals(0, hourPageCalls())
        assertEquals(0, historyCalls())
        assertEquals(10, result.daily.size)
        assertTrue(result.hourly.isEmpty())
        assertEquals("pages=0 reason=hourly_not_due", google.lastHoursPaging)
    }

    @Test
    fun `an hourly-only fetch makes no daily or current call and keeps the hours`() = runBlocking {
        val google = api()
        val result = google.getForecast(37.422, -122.084, includeHistory = false, parts = ForecastParts.HOURLY)

        assertEquals(0, requests.count { it.url.encodedPath.endsWith("forecast/days:lookup") })
        assertEquals(0, requests.count { it.url.encodedPath.endsWith("currentConditions:lookup") })
        assertTrue(hourPageCalls() > 0)
        assertTrue(result.daily.isEmpty())
        assertTrue(result.hourly.isNotEmpty())
    }

    @Test
    fun `every billed request is reported once with its endpoint and status`() = runBlocking {
        val reported = mutableListOf<String>()
        val google = GoogleWeatherApi(
            HttpClient(MockEngine { route(it) }),
            Json { ignoreUnknownKeys = true },
            nowMs = { clockMs },
            onRequest = { reported += it },
        ) { "test-key" }

        google.getForecast(37.422, -122.084, includeHistory = false)

        assertEquals(requests.size, reported.size)
        assertEquals(3, reported.count { it.startsWith("endpoint=forecast/hours status=200 ms=") })
        assertEquals(1, reported.count { it.startsWith("endpoint=forecast/days status=200 ms=") })
        assertEquals(1, reported.count { it.startsWith("endpoint=currentConditions status=200 ms=") })
    }

    @Test
    fun `parses ten daily rows in fahrenheit with day and night rain chance`() = runBlocking {
        val result = api().getForecast(37.422, -122.084)

        assertEquals(10, result.daily.size)
        val today = result.daily.first()
        assertEquals("2026-10-06", today.date)
        assertEquals(81.9f, today.highTemp!!, 0.01f)
        // history/hours covers this morning, but elapsed hours are what happened, not a forecast low.
        assertNull("today's morning low began yesterday: not in this response", today.lowTemp)
        assertTrue("low is °F, not °C", result.daily[1].lowTemp!! > 45f)
        assertEquals(WeatherSource.GOOGLE_WEATHER.id, today.source)
        assertEquals("CLEAR", today.iconToken)
        assertEquals("Clear", today.condition)
        assertNotNull(today.daytimePrecipProbability)
        assertNull("today's preceding night began yesterday: not in this response", today.nighttimePrecipProbability)
        assertNotNull(result.daily[1].nighttimePrecipProbability)
        assertEquals(result.daily.map { it.date }.distinct(), result.daily.map { it.date })
    }

    @Test
    fun `follows exactly three hour pages and merges history without duplicate hours`() = runBlocking {
        val result = api().getForecast(37.422, -122.084)

        val hourPages = requests.filter { it.url.encodedPath.endsWith("forecast/hours:lookup") }
        assertEquals(3, hourPages.size)
        assertEquals(null, hourPages[0].url.parameters["pageToken"])
        assertNotNull(hourPages[1].url.parameters["pageToken"])
        // current + days + 3 hour pages + history: the billed cost of one full fetch.
        assertEquals(6, requests.size)

        val times = result.hourly.map { it.dateTime }
        assertEquals(times.distinct(), times)
        assertEquals(times.sorted(), times)
        // 24 elapsed hours from history + 72 forecast hours, contiguous.
        assertEquals(96, result.hourly.size)
        assertTrue(times.zipWithNext().all { (a, b) -> b - a == 3_600_000L })
        assertTrue(result.hourly.all { it.source == WeatherSource.GOOGLE_WEATHER.id })
        assertTrue(result.hourly.all { it.temperature in 30f..110f })
    }

    @Test
    fun `current conditions and no observations`() = runBlocking {
        val result = api().getForecast(37.422, -122.084)
        assertEquals(73.4f, result.providerCurrentTemp!!, 0.01f)
        assertEquals("Clear", result.providerCurrentCondition)
        assertNotNull(result.providerCurrentObservedAt)
        // Forecast-only source: the client itself never produces observation rows.
        assertTrue(result.rawObservations.isEmpty())
    }

    @Test
    fun `getCurrent costs exactly one request`() = runBlocking {
        val result = api().getCurrent(37.422, -122.084)
        assertEquals(1, requests.size)
        assertTrue(requests.single().url.encodedPath.endsWith("currentConditions:lookup"))
        assertEquals(73.4f, result.providerCurrentTemp!!, 0.01f)
        assertTrue(result.daily.isEmpty() && result.hourly.isEmpty())
    }

    @Test
    fun `key travels in the header, never the url`() = runBlocking {
        api(key = "SECRET123").getForecast(37.422, -122.084)
        assertTrue(requests.all { it.headers["X-Goog-Api-Key"] == "SECRET123" })
        assertFalse(requests.any { "SECRET123" in it.url.toString() })
        assertTrue(requests.all { it.url.parameters["unitsSystem"] == "IMPERIAL" })
    }

    @Test
    fun `missing key makes no request`() = runBlocking {
        try {
            api(key = " ").getForecast(37.422, -122.084)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("GOOGLE_WEATHER_API_KEY"))
        }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `http error surfaces as ApiAccessException for this source`() = runBlocking {
        val engine = MockEngine {
            respond("""{"error":{"code":403,"status":"PERMISSION_DENIED"}}""", HttpStatusCode.Forbidden)
        }
        try {
            api(engine = engine).getForecast(37.422, -122.084)
            fail("expected ApiAccessException")
        } catch (e: ApiAccessException) {
            assertEquals(WeatherSource.GOOGLE_WEATHER, e.source)
            assertEquals(403, e.statusCode)
        }
    }

    // history/hours has a small per-project daily quota (default 10; 20 since 2026-10-06), so it is optional and best-effort.

    @Test
    fun `a fetch that does not need history makes no history call`() = runBlocking {
        val result = api().getForecast(37.422, -122.084, includeHistory = false)
        assertEquals(0, historyCalls())
        assertEquals(5, requests.size)
        assertEquals(72, result.hourly.size)
    }

    @Test
    fun `a history 429 keeps the forecast and blocks history until the quota resets`() = runBlocking {
        historyStatus = HttpStatusCode.TooManyRequests
        val api = api()

        val first = api.getForecast(37.422, -122.084)
        assertEquals(10, first.daily.size)
        assertEquals("forecast hours survive; only the elapsed hours are lost", 72, first.hourly.size)
        assertEquals(1, historyCalls())

        api.getForecast(37.422, -122.084)
        assertEquals("no second call into an exhausted quota", 1, historyCalls())

        // Midnight Pacific (07:00Z in October) resets the quota.
        clockMs = java.time.Instant.parse("2026-10-07T07:00:01Z").toEpochMilli()
        historyStatus = HttpStatusCode.OK
        api.getForecast(37.422, -122.084)
        assertEquals(2, historyCalls())
    }

    @Test
    fun `history is needed only for a site with no history hours in the last day`() {
        val now = clockMs
        assertTrue(GoogleWeatherApi.needsHistory(emptyList(), now))
        assertTrue("hours older than a day do not count", GoogleWeatherApi.needsHistory(listOf(now - 30 * 3_600_000L), now))
        assertFalse(GoogleWeatherApi.needsHistory(listOf(now - 5 * 3_600_000L), now))
    }

    // forecast/hours has a per-project daily quota (60 on 2026-10-06). The hours are not optional, so
    // after a daily 429 nothing can succeed until midnight Pacific.

    private fun quota429(unit: String, metric: String = "forecast/hours") = """
        {"error":{"code":429,"status":"RESOURCE_EXHAUSTED","details":[{
          "@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"RATE_LIMIT_EXCEEDED",
          "metadata":{"quota_unit":"$unit","quota_limit":"QueriesPerDay",
                      "quota_metric":"weather.googleapis.com/$metric"}}]}}
    """.trimIndent()

    // forecast/hours and forecast/days each have their own per-project daily quota. Refusing one must
    // not cost the other (user, 2026-10-07: the daily view said "quota used" when only hours was).

    private fun hoursCalls() = requests.count { it.url.encodedPath.endsWith("forecast/hours:lookup") }
    private fun daysCalls() = requests.count { it.url.encodedPath.endsWith("forecast/days:lookup") }
    private val resetMs = java.time.Instant.parse("2026-10-07T07:00:00Z").toEpochMilli()

    @Test
    fun `an hours daily-quota 429 still returns the daily forecast and blocks only hours`() = runBlocking {
        hoursErrorBody = quota429("1/d/{project}", "forecast/hours")
        val api = api()

        val first = api.getForecast(37.422, -122.084, includeHistory = false)
        assertEquals(10, first.daily.size)
        assertTrue(first.hourly.isEmpty())
        assertEquals(mapOf(com.weatherwidget.data.model.ForecastProduct.HOURLY to resetMs), first.quotaRefused.mapValues { it.value.untilMs })
        assertTrue("carries the 429 body for the error page", GoogleQuota.isDailyQuotaExhausted(429, first.quotaRefused.values.single().detail))
        assertEquals(resetMs, SourceQuotaBlocks.blockedUntil(WeatherSource.GOOGLE_WEATHER.id, com.weatherwidget.data.model.ForecastProduct.HOURLY, clockMs))
        assertFalse("days still answer, so the source is not fully blocked", SourceQuotaBlocks.isFullyBlocked(WeatherSource.GOOGLE_WEATHER.id, clockMs))

        val hoursBefore = hoursCalls()
        val daysBefore = daysCalls()
        val second = api.getForecast(37.422, -122.084, includeHistory = false)
        assertEquals("no request into the exhausted hours quota", hoursBefore, hoursCalls())
        assertEquals("days keep being fetched", daysBefore + 1, daysCalls())
        assertEquals(10, second.daily.size)
        assertEquals(setOf(com.weatherwidget.data.model.ForecastProduct.HOURLY), second.quotaRefused.keys)

        // Midnight Pacific resets it.
        clockMs = resetMs + 1_000L
        hoursErrorBody = null
        requests.clear() // the mock picks hour pages by counting prior hour requests
        val reset = api.getForecast(37.422, -122.084, includeHistory = false)
        assertEquals(72, reset.hourly.size)
        assertTrue(reset.quotaRefused.isEmpty())
    }

    @Test
    fun `a days daily-quota 429 still returns the hourly forecast and blocks only days`() = runBlocking {
        daysErrorBody = quota429("1/d/{project}", "forecast/days")
        val api = api()

        val result = api.getForecast(37.422, -122.084, includeHistory = false)
        assertEquals(72, result.hourly.size)
        assertTrue(result.daily.isEmpty())
        assertEquals(setOf(com.weatherwidget.data.model.ForecastProduct.DAILY), result.quotaRefused.keys)
    }

    @Test
    fun `both quotas refused fails the fetch, then skips it without a request`() = runBlocking {
        hoursErrorBody = quota429("1/d/{project}", "forecast/hours")
        daysErrorBody = quota429("1/d/{project}", "forecast/days")
        val api = api()

        val first = runCatching { api.getForecast(37.422, -122.084, includeHistory = false) }.exceptionOrNull()
        assertTrue("$first", first is GoogleDailyQuotaException)
        assertTrue(SourceQuotaBlocks.isFullyBlocked(WeatherSource.GOOGLE_WEATHER.id, clockMs))
        val before = requests.size

        val second = runCatching { api.getForecast(37.422, -122.084, includeHistory = false) }.exceptionOrNull()
        assertTrue("$second", second is GoogleDailyQuotaException)
        assertEquals("no request while both are exhausted", before, requests.size)
        assertEquals(resetMs, (second as GoogleDailyQuotaException).resetAtMs)
        assertTrue("carries the original body for classification", GoogleQuota.isDailyQuotaExhausted(second))

        // Current conditions has its own quota and keeps working.
        api.getCurrent(37.422, -122.084)
        assertEquals(before + 1, requests.size)
    }

    @Test
    fun `quota product comes from the 429's quota metric`() {
        assertEquals(com.weatherwidget.data.model.ForecastProduct.HOURLY, GoogleQuota.forecastProductOf(quota429("1/d/{project}", "forecast/hours")))
        assertEquals(com.weatherwidget.data.model.ForecastProduct.DAILY, GoogleQuota.forecastProductOf(quota429("1/d/{project}", "forecast/days")))
        assertEquals(null, GoogleQuota.forecastProductOf(quota429("1/d/{project}", "history/hours")))
        assertEquals(null, GoogleQuota.forecastProductOf("no body"))
        // The real 2026-10-06 days body, pretty-printed.
        assertEquals(
            com.weatherwidget.data.model.ForecastProduct.DAILY,
            GoogleQuota.forecastProductOf(""" "quota_metric": "weather.googleapis.com/forecast/days", """),
        )
    }

    @Test
    fun `a per-minute 429 on hours does not block the next fetch`() = runBlocking {
        hoursErrorBody = quota429("1/min/{project}")
        val api = api()
        val first = runCatching { api.getForecast(37.422, -122.084) }.exceptionOrNull()
        assertTrue(first is ApiAccessException)
        assertFalse(GoogleQuota.isDailyQuotaExhausted(first))

        hoursErrorBody = null
        requests.clear() // the mock picks hour pages by counting prior hour requests
        assertEquals(72, api.getForecast(37.422, -122.084, includeHistory = false).hourly.size)
    }

    // plans/261016-google-hour-pages-kept-when-a-later-page-fails.md
    @Test
    fun `a per-minute 429 on a later hour page keeps the pages that arrived`() = runBlocking {
        failFromPage = 3
        laterPageErrorBody = quota429("1/min/{project}/{user}")
        val api = api()

        val result = api.getForecast(37.422, -122.084, includeHistory = false, hoursAhead = 192)

        assertEquals("pages 1-2", 48, result.hourly.size)
        assertEquals(10, result.daily.size)
        assertNotNull("current conditions unaffected", result.providerCurrentTemp)
        assertTrue("a per-minute limit blocks nothing", result.quotaRefused.isEmpty())
        assertFalse(SourceQuotaBlocks.isFullyBlocked(WeatherSource.GOOGLE_WEATHER.id, clockMs))
        assertEquals("pages=2 reason=no_stored_hours_given hours=192 partial=429", api.lastHoursPaging)
        assertTrue("reported for the banner", result.partialRateLimitDetail!!.contains("1/min/"))

        failFromPage = null
        requests.clear()
        assertEquals("the next fetch tries every page again", 72, api.getForecast(37.422, -122.084, includeHistory = false).hourly.size)
    }

    @Test
    fun `a daily-quota 429 on a later hour page keeps the pages and blocks hours`() = runBlocking {
        failFromPage = 3
        laterPageErrorBody = quota429("1/d/{project}")
        val api = api()

        val result = api.getForecast(37.422, -122.084, includeHistory = false, hoursAhead = 192)

        assertEquals(48, result.hourly.size)
        assertEquals(setOf(com.weatherwidget.data.model.ForecastProduct.HOURLY), result.quotaRefused.keys)
        assertNull("a daily quota is the quota notice, not a rate limit", result.partialRateLimitDetail)
        val before = hoursCalls()
        api.getForecast(37.422, -122.084, includeHistory = false)
        assertEquals("no request into the exhausted hours quota", before, hoursCalls())
    }

    @Test
    fun `a dropped connection on page 2 keeps page 1`() = runBlocking {
        failFromPage = 2
        laterPageErrorBody = null
        val api = api()

        val result = api.getForecast(37.422, -122.084, includeHistory = false, hoursAhead = 192)

        assertEquals(24, result.hourly.size)
        assertTrue(api.lastHoursPaging!!.endsWith("partial=io"))
        assertNull("not a quota refusal", result.partialRateLimitDetail)
    }

    @Test
    fun `a failure on page 1 still fails the hours`() = runBlocking {
        failFromPage = 1
        laterPageErrorBody = quota429("1/min/{project}/{user}")
        val failure = runCatching { api().getForecast(37.422, -122.084, includeHistory = false) }.exceptionOrNull()
        assertTrue("$failure", failure is ApiAccessException && !GoogleQuota.isDailyQuotaExhausted(failure))
    }

    @Test
    fun `daily quota detection reads the ErrorInfo quota unit`() {
        assertTrue(GoogleQuota.isDailyQuotaExhausted(429, quota429("1/d/{project}")))
        assertFalse(GoogleQuota.isDailyQuotaExhausted(429, quota429("1/min/{project}")))
        assertFalse("status must be 429", GoogleQuota.isDailyQuotaExhausted(403, quota429("1/d/{project}")))
        assertFalse(GoogleQuota.isDailyQuotaExhausted(429, "No error body"))
        assertFalse(GoogleQuota.isDailyQuotaExhausted(429, null))
        // The literal Fold body shape: pretty-printed with spaces after the colon.
        assertTrue(GoogleQuota.isDailyQuotaExhausted(429, """ "quota_unit": "1/d/{project}", """))
    }

    // ---- daily low filed under the morning it ends (plans/261010-google-daily-low-filed-under-the-morning-it-ends.md) ----

    /**
     * Raw reply, 2026-10-10: each day's interval is 07:00 → 07:00 PDT and its min is the next
     * morning's (Oct 10 min 49.2 = Oct 11 05:00). Row D pairs D's high with D−1's min.
     */
    @Test
    fun `each day's low is the previous Google day's min, the night ending that morning`() {
        val days = kotlinx.serialization.json.Json.parseToJsonElement(fixture("days-3-2026-10-10")).jsonObject
        val daily = api().parse(current = null, days = days, forecastHours = emptyList(), historyHours = emptyList()).daily

        assertEquals(listOf("2026-10-10", "2026-10-11", "2026-10-12"), daily.map { it.date })
        assertEquals(listOf(68.7f, 69.3f, 69.9f), daily.map { it.highTemp })
        assertEquals(listOf(null, 49.2f, 50.1f), daily.map { it.lowTemp })
    }

    @Test
    fun `daytime rain stays on its own day while nighttime rain shifts to the morning it ends`() {
        fun day(d: Int, min: Int, dayPop: Int, nightPop: Int) = """
            {"displayDate": {"year": 2026, "month": 10, "day": $d},
             "maxTemperature": {"degrees": 70}, "minTemperature": {"degrees": $min},
             "daytimeForecast": {"precipitation": {"probability": {"percent": $dayPop}}},
             "nighttimeForecast": {"precipitation": {"probability": {"percent": $nightPop}}}}
        """
        val days = Json.parseToJsonElement("""{"forecastDays": [${day(10, 49, 10, 20)}, ${day(11, 50, 30, 40)}]}""").jsonObject
        val daily = api().parse(current = null, days = days, forecastHours = emptyList(), historyHours = emptyList()).daily
        assertEquals(listOf(10, 30), daily.map { it.daytimePrecipProbability })
        assertEquals(listOf(null, 20), daily.map { it.nighttimePrecipProbability })
        assertEquals(listOf(null, 49f), daily.map { it.lowTemp })
    }

    @Test
    fun `a gap in the days lends no low across it`() {
        fun day(date: String, low: Float) = com.weatherwidget.data.model.DailyForecast(date, 70f, low, "Clear")
        val shifted = api().lowsFiledUnderTheirMorning(listOf(day("2026-10-10", 49f), day("2026-10-12", 48f), day("2026-10-13", 47f)))
        assertEquals(listOf(null, null, 48f), shifted.map { it.lowTemp })
    }

    // ---- daily low from Google's own hourly morning (plans/261021-google-daily-low-from-hourly-morning.md) ----

    private val pacific = java.time.ZoneId.of("America/Los_Angeles")

    private fun lowDay(date: String, min: Float) = com.weatherwidget.data.model.DailyForecast(date, 70f, min, "Clear")

    /** Hourly rows from [from] (local, [zone]) one per hour, temperatures from [temps]. */
    private fun hours(from: String, temps: List<Float>, zone: java.time.ZoneId = pacific) =
        temps.mapIndexed { i, t ->
            com.weatherwidget.data.model.HourlyForecast(
                dateTime = java.time.LocalDateTime.parse(from).plusHours(i.toLong()).atZone(zone).toInstant().toEpochMilli(),
                temperature = t,
                condition = "Clear",
                source = WeatherSource.GOOGLE_WEATHER.id,
            )
        }

    /**
     * Emulator 2026-10-21: Google day Tue (07:00 → 07:00) min 51 was Tue 07:00 itself (50.9); the
     * night to Wed bottomed at 57.5. The shift filed 51 under Wed; the hourly morning says 57.5.
     */
    @Test
    fun `a cold start of Google's day is not filed as the next morning's low`() {
        // Tue 07:00 50.9, warming to 66, cooling overnight to 57.5 at Wed 04:00, then on to Thu 09:00.
        val tue07ToWed09 = listOf(50.9f, 54f, 58f, 62f, 65f, 66f, 66f, 65f, 64f, 63f, 62f, 61f, 60f, 59.5f, 59f, 58.6f,
            58.3f, 58f, 57.8f, 57.6f, 57.5f, 58f, 59f, 60f, 61f, 63f)
        val wed09ToThu09 = List(15) { 64f } + listOf(60f, 59f, 58.4f, 58f, 57.6f, 57.3f, 57f, 57.2f, 58f, 60f)
        val daily = api().lowsFiledUnderTheirMorning(
            listOf(lowDay("2026-10-20", 51f), lowDay("2026-10-21", 57f), lowDay("2026-10-22", 56f)),
            hours("2026-10-20T07:00", tue07ToWed09 + wed09ToThu09),
            pacific,
        )
        assertEquals(listOf(null, 57.5f, 57f), daily.map { it.lowTemp })
    }

    @Test
    fun `a cooling night gives the same low as the shifted day minimum`() {
        // The 261010 shape: Oct 10's Google min 49.2 is Oct 11 05:00.
        val oct10_07ToOct11_09 = List(22) { 56f - it * 0.3f } + listOf(49.2f, 49.4f, 50f, 52f, 54f)
        val daily = api().lowsFiledUnderTheirMorning(
            listOf(lowDay("2026-10-10", 49.2f), lowDay("2026-10-11", 50.1f)),
            hours("2026-10-10T07:00", oct10_07ToOct11_09),
            pacific,
        )
        assertEquals(listOf(null, 49.2f), daily.map { it.lowTemp })
    }

    @Test
    fun `days past the hourly reach keep the shifted day minimum`() {
        val daily = api().lowsFiledUnderTheirMorning(
            listOf(lowDay("2026-10-21", 51f), lowDay("2026-10-22", 57f), lowDay("2026-10-23", 56f), lowDay("2026-10-24", 49f)),
            hours("2026-10-21T00:00", List(24) { 60f } + List(18) { 58f }), // to Oct 22 17:00
            pacific,
        )
        assertEquals("Oct 22 from hourly; 23, 24 shifted", listOf(60f, 58f, 57f, 56f), daily.map { it.lowTemp })
    }

    @Test
    fun `a morning only partly in the download gives no hourly low`() {
        // Fetched at 05:57: today's hours start at 05:00, so 00:00–04:00 are missing.
        val daily = api().lowsFiledUnderTheirMorning(
            listOf(lowDay("2026-10-21", 57f), lowDay("2026-10-22", 56f)),
            hours("2026-10-21T05:00", List(4) { 62f } + List(24) { 59f }),
            pacific,
        )
        assertEquals("today none (partial-today completes it); tomorrow from hourly", listOf(null, 59f), daily.map { it.lowTemp })
    }

    @Test
    fun `parse takes the hourly morning low from the forecast hours`() {
        val zone = java.time.ZoneId.systemDefault()
        fun hour(local: java.time.LocalDateTime, t: Float) = """
            {"interval": {"startTime": "${local.atZone(zone).toInstant()}"}, "temperature": {"degrees": $t}}
        """
        val start = java.time.LocalDateTime.parse("2026-10-20T17:00")
        val temps = List(11) { 62f - it * 0.4f } + listOf(57.5f, 58f, 58.5f, 59f, 59.5f, 60f, 61f) // to Wed 10:00
        val hoursJson = temps.mapIndexed { i, t -> Json.parseToJsonElement(hour(start.plusHours(i.toLong()), t)).jsonObject }
        fun day(d: Int, min: Int) = """
            {"displayDate": {"year": 2026, "month": 10, "day": $d},
             "maxTemperature": {"degrees": 67}, "minTemperature": {"degrees": $min}}
        """
        val days = Json.parseToJsonElement("""{"forecastDays": [${day(20, 51)}, ${day(21, 57)}]}""").jsonObject

        val daily = api().parse(current = null, days = days, forecastHours = hoursJson, historyHours = emptyList()).daily

        assertEquals(listOf(null, 57.5f), daily.map { it.lowTemp })
    }

    /**
     * Fold 7 2026-12-25 (Sat Dec 26 cold front): Google's 00:00–09:00 min is 53.9° (00:00) while
     * the evening drops to 46.2° (22:00). Full calendar-day hourly coverage must set lowTemp = 46.2°,
     * keeping highTemp from Google's maxTemperature; a partial last day (00:00–15:00) falls back to
     * morningLow (00:00–09:00).
     */
    @Test
    fun `full calendar day takes evening cold-front low while partial horizon day falls back to morning low`() {
        val satTemps = listOf(
            53.9f, 54.8f, 55.8f, 56.7f, 57.1f, 56.6f, 57.2f, 57.9f, 58.5f, 58.6f,
            58.2f, 57.9f, 57.2f, 56.8f, 56.7f, 56.8f, 56.5f, 54.4f, 52.4f, 50.4f,
            48.7f, 47.3f, 46.2f, 46.8f,
        )
        // Sun 00:00..15:00 only: full day uncovered, morning (00:00–09:00) covered -> min 41.7° (07:00).
        val sunPartialTemps = listOf(
            45.5f, 44.8f, 44.0f, 43.2f, 42.5f, 42.1f, 41.9f, 41.7f, 42.4f, 44.0f,
            46.5f, 49.0f, 52.0f, 55.0f, 57.0f, 58.0f,
        )
        val daily = api().lowsFiledUnderTheirMorning(
            listOf(
                com.weatherwidget.data.model.DailyForecast("2026-12-26", highTemp = 58.6f, lowTemp = 41.7f, condition = "Rain"),
                com.weatherwidget.data.model.DailyForecast("2026-12-27", highTemp = 59.2f, lowTemp = 38.0f, condition = "Clear"),
                com.weatherwidget.data.model.DailyForecast("2026-12-28", highTemp = 60.0f, lowTemp = 40.0f, condition = "Clear"),
            ),
            hours("2026-12-26T00:00", satTemps + sunPartialTemps),
            pacific,
        )

        assertEquals(listOf(58.6f, 59.2f, 60.0f), daily.map { it.highTemp })
        assertEquals(listOf(46.2f, 41.7f, 38.0f), daily.map { it.lowTemp })
    }

    // ---- Field-level parsing: handwritten replies, exact values ----

    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun ms(instant: String) = java.time.Instant.parse(instant).toEpochMilli()

    private fun hour(start: String, temp: Float, rest: String = "") =
        obj("""{"interval": {"startTime": "$start"}, "temperature": {"degrees": $temp}$rest}""")

    @Test
    fun `an hour keeps its fields, with rain in mm, visibility in miles and percentages bounded`() {
        val result = api().parse(
            current = null,
            days = null,
            forecastHours = listOf(
                hour(
                    "2026-10-21T15:00:00Z", 61.5f,
                    """, "weatherCondition": {"type": "RAIN"}, "cloudCover": 54.6,
                       "precipitation": {"probability": {"percent": 130}, "qpf": {"quantity": 0.1, "unit": "INCHES"}},
                       "visibility": {"distance": 16.09344, "unit": "KILOMETERS"}""",
                ),
                hour(
                    "2026-10-21T16:00:00Z", 60.0f,
                    """, "weatherCondition": {"type": "CLEAR"}, "cloudCover": 3,
                       "precipitation": {"probability": {"percent": -4}, "qpf": {"quantity": 1.5, "unit": "MILLIMETERS"}},
                       "visibility": {"distance": 6, "unit": "MILES"}""",
                ),
            ),
            historyHours = emptyList(),
        )

        val (first, second) = result.hourly
        assertEquals(ms("2026-10-21T15:00:00Z"), first.dateTime)
        assertEquals(61.5f, first.temperature)
        assertEquals("Rain", first.condition)
        assertEquals(100, first.precipProbability)
        assertEquals(2.54f, first.precipAmountMm!!, 0.0001f)
        assertEquals(55, first.cloudCover)
        assertEquals(10.0f, first.visibilityMi!!, 0.0001f)
        assertEquals("GOOGLE_WEATHER", first.source)

        assertEquals("Clear", second.condition)
        assertEquals(0, second.precipProbability)
        assertEquals(1.5f, second.precipAmountMm)
        assertEquals(3, second.cloudCover)
        assertEquals(6.0f, second.visibilityMi)
    }

    @Test
    fun `an hour without a start, a readable time or a temperature is dropped, and a bare hour has no extras`() {
        val result = api().parse(
            current = null,
            days = null,
            forecastHours = listOf(
                obj("""{"temperature": {"degrees": 60.0}}"""),
                hour("three o'clock", 60.0f),
                obj("""{"interval": {"startTime": "2026-10-21T15:00:00Z"}}"""),
                hour("2026-10-21T16:00:00Z", 59.0f, """, "precipitation": {"qpf": {"unit": "INCHES"}}, "visibility": {"unit": "MILES"}"""),
            ),
            historyHours = emptyList(),
        )

        val only = result.hourly.single()
        assertEquals(ms("2026-10-21T16:00:00Z"), only.dateTime)
        assertEquals("Unknown", only.condition)
        assertNull(only.precipProbability)
        assertNull(only.precipAmountMm)
        assertNull(only.cloudCover)
        assertNull(only.visibilityMi)
    }

    @Test
    fun `history fills only the hours before the forecast starts, in time order`() {
        val forecast = listOf(hour("2026-10-21T16:00:00Z", 62f), hour("2026-10-21T15:00:00Z", 61f))
        val history = listOf(
            hour("2026-10-21T15:00:00Z", 99f), // the boundary hour: the forecast's copy is kept
            hour("2026-10-21T14:00:00Z", 58f),
            hour("2026-10-21T13:00:00Z", 57f),
        )

        val merged = api().parse(null, null, forecast, history).hourly
        assertEquals(listOf(57f, 58f, 61f, 62f), merged.map { it.temperature })
        assertEquals(
            listOf("13", "14", "15", "16").map { ms("2026-10-21T$it:00:00Z") },
            merged.map { it.dateTime },
        )

        // With no forecast hours every history hour is kept.
        assertEquals(listOf(57f, 58f, 99f), api().parse(null, null, emptyList(), history).hourly.map { it.temperature })
    }

    @Test
    fun `a day takes the larger rain chance, the sum of day and night rain, and the daytime condition first`() {
        val days = obj(
            """
            {"forecastDays": [
              {"displayDate": {"year": 2026, "month": 10, "day": 21},
               "maxTemperature": {"degrees": 70.5}, "minTemperature": {"degrees": 50.5},
               "daytimeForecast": {"weatherCondition": {"type": "RAIN"},
                 "precipitation": {"probability": {"percent": 30}, "qpf": {"quantity": 0.1, "unit": "INCHES"}}},
               "nighttimeForecast": {"weatherCondition": {"type": "CLEAR"},
                 "precipitation": {"probability": {"percent": 60}, "qpf": {"quantity": 0.2, "unit": "INCHES"}}}},
              {"displayDate": {"year": 2026, "month": 10, "day": 22},
               "maxTemperature": {"degrees": 71.5}, "minTemperature": {"degrees": 51.5},
               "nighttimeForecast": {"weatherCondition": {"type": "CLOUDY"},
                 "precipitation": {"qpf": {"quantity": 2.0, "unit": "MILLIMETERS"}}}},
              {"displayDate": {"year": 2026, "month": 10, "day": 23}, "maxTemperature": {"degrees": 72.5}},
              {"displayDate": {"year": 2026, "day": 24}, "maxTemperature": {"degrees": 73.5}},
              {"maxTemperature": {"degrees": 74.5}}
            ]}
            """.trimIndent(),
        )

        val daily = api().parse(null, days, emptyList(), emptyList()).daily

        assertEquals(listOf("2026-10-21", "2026-10-22", "2026-10-23"), daily.map { it.date })
        assertEquals(listOf(70.5f, 71.5f, 72.5f), daily.map { it.highTemp })
        // Each low is the previous Google day's minimum; the first day has none.
        assertEquals(listOf(null, 50.5f, 51.5f), daily.map { it.lowTemp })
        assertEquals(listOf("Rain", "Cloudy", "Unknown"), daily.map { it.condition })
        assertEquals(listOf("RAIN", "CLOUDY", null), daily.map { it.iconToken })
        assertEquals(listOf(30, 60, null), daily.map { it.precipProbability })
        assertEquals(listOf(30, null, null), daily.map { it.daytimePrecipProbability })
        assertEquals(listOf(null, 60, null), daily.map { it.nighttimePrecipProbability })
        assertEquals(7.62f, daily[0].precipAmountMm!!, 0.0001f)
        assertEquals(2.0f, daily[1].precipAmountMm)
        assertNull(daily[2].precipAmountMm)
        assertEquals(listOf("GOOGLE_WEATHER", "GOOGLE_WEATHER", "GOOGLE_WEATHER"), daily.map { it.source })
    }

    @Test
    fun `current conditions keep temperature, condition, time and cloud, and are absent without a reply`() {
        val current = obj(
            """{"temperature": {"degrees": 58.4}, "weatherCondition": {"type": "MOSTLY_CLOUDY"},
                "currentTime": "2026-10-21T15:07:00Z", "cloudCover": 72}""",
        )
        val parsed = api().parse(current, null, emptyList(), emptyList())
        assertEquals(58.4f, parsed.providerCurrentTemp)
        assertEquals("Mostly Cloudy", parsed.providerCurrentCondition)
        assertEquals(ms("2026-10-21T15:07:00Z"), parsed.providerCurrentObservedAt)
        assertEquals(72, parsed.providerCurrentCloudCover)

        val unreadable = api().parse(obj("""{"currentTime": "just now"}"""), null, emptyList(), emptyList())
        assertNull(unreadable.providerCurrentObservedAt)
        assertNull(unreadable.providerCurrentTemp)
        assertNull(unreadable.providerCurrentCondition)

        val none = api().parse(null, null, emptyList(), emptyList())
        assertNull(none.providerCurrentTemp)
        assertNull(none.providerCurrentObservedAt)
        assertNull(none.providerCurrentCloudCover)
    }

    @Test
    fun `visibility is absent without a distance and never negative`() {
        assertNull(api().visibilityMiles(obj("""{}""")))
        assertNull(api().visibilityMiles(obj("""{"visibility": {"unit": "MILES"}}""")))
        assertNull(api().visibilityMiles(obj("""{"visibility": {"distance": -1, "unit": "MILES"}}""")))
        // No unit means kilometres.
        assertEquals(1.0f, api().visibilityMiles(obj("""{"visibility": {"distance": 1.609344}}"""))!!, 0.0001f)
    }

    @Test
    fun `the history window is the last 24 hours up to one hour ago`() {
        val now = clockMs
        val hour = 3_600_000L
        assertEquals((now - 24 * hour)..(now - hour - 1), GoogleWeatherApi.historyWindow(now))

        assertFalse("24 h ago is inside", GoogleWeatherApi.needsHistory(listOf(now - 24 * hour), now))
        assertTrue("a millisecond older is outside", GoogleWeatherApi.needsHistory(listOf(now - 24 * hour - 1), now))
        assertTrue("one hour ago is outside", GoogleWeatherApi.needsHistory(listOf(now - hour), now))
        assertFalse("a millisecond before that is inside", GoogleWeatherApi.needsHistory(listOf(now - hour - 1), now))
    }

    // ---- Request shape and block boundaries ----

    @Test
    fun `every request carries the location and imperial units, and each endpoint its own size`() = runBlocking {
        api().getForecast(37.422, -122.084)

        fun params(endpoint: String) = requests.filter { it.url.encodedPath.endsWith(endpoint) }.map { it.url.parameters }
        requests.forEach { request ->
            assertEquals("37.422", request.url.parameters["location.latitude"])
            assertEquals("-122.084", request.url.parameters["location.longitude"])
            assertEquals("IMPERIAL", request.url.parameters["unitsSystem"])
            assertEquals("GET", request.method.value)
        }
        val days = params("forecast/days:lookup").single()
        assertEquals("10", days["days"])
        assertEquals("10", days["pageSize"])
        val history = params("history/hours:lookup").single()
        assertEquals("24", history["hours"])
        assertEquals("24", history["pageSize"])
        val hours = params("forecast/hours:lookup")
        assertEquals(listOf("72", "72", "72"), hours.map { it["hours"] })
        assertEquals(listOf("24", "24", "24"), hours.map { it["pageSize"] })
        assertNull(params("currentConditions:lookup").single()["pageSize"])
    }

    @Test
    fun `the hour pages line is the last fetch's paging, marked for a tapped day`() = runBlocking {
        val api = api()
        assertEquals("", api.hoursPagesLine(onDemandDay = false))

        api.getForecast(37.422, -122.084, includeHistory = false)
        assertEquals("pages=3 reason=no_stored_hours_given", api.hoursPagesLine(onDemandDay = false))
        assertEquals("pages=3 reason=no_stored_hours_given trigger=on_demand_day", api.hoursPagesLine(onDemandDay = true))

        api.getForecast(37.422, -122.084, parts = com.weatherwidget.data.model.ForecastParts.DAILY)
        assertEquals("pages=0 reason=hourly_not_due", api.hoursPagesLine(onDemandDay = false))
    }

    @Test
    fun `a history failure that is not a 429 keeps the forecast and is tried again next fetch`() = runBlocking {
        historyStatus = HttpStatusCode.InternalServerError
        val api = api()

        val first = api.getForecast(37.422, -122.084)
        assertEquals(72, first.hourly.size)
        assertEquals(1, historyCalls())

        requests.clear()
        api.getForecast(37.422, -122.084)
        assertEquals("only a 429 blocks history", 1, historyCalls())
    }

    @Test
    fun `history and a blocked product come back at the reset instant, not after it`() = runBlocking {
        historyStatus = HttpStatusCode.TooManyRequests
        hoursErrorBody = quota429("1/d/{project}", "forecast/hours")
        val api = api()
        api.getForecast(37.422, -122.084)
        assertEquals(1, historyCalls())

        historyStatus = HttpStatusCode.OK
        hoursErrorBody = null
        clockMs = resetMs - 1
        requests.clear()
        val blocked = api.getForecast(37.422, -122.084)
        assertEquals(0, hoursCalls())
        assertEquals(0, historyCalls())
        assertTrue(blocked.hourly.isEmpty())

        clockMs = resetMs
        requests.clear()
        val open = api.getForecast(37.422, -122.084)
        assertEquals(3, hoursCalls())
        assertEquals(1, historyCalls())
        assertTrue(open.quotaRefused.isEmpty())
        assertTrue("history adds elapsed hours before the 72 forecast hours", open.hourly.size > 72)
    }

    @Test
    fun `with hours blocked a daily-only fetch still runs and an hourly-only fetch fails without a request`() = runBlocking {
        hoursErrorBody = quota429("1/d/{project}", "forecast/hours")
        val api = api()
        api.getForecast(37.422, -122.084, includeHistory = false)
        hoursErrorBody = null
        requests.clear()

        val dailyOnly = api.getForecast(37.422, -122.084, parts = com.weatherwidget.data.model.ForecastParts.DAILY)
        assertEquals(10, dailyOnly.daily.size)
        assertEquals(1, daysCalls())
        assertEquals(0, hoursCalls())

        requests.clear()
        val hourlyOnly = runCatching {
            api.getForecast(37.422, -122.084, parts = com.weatherwidget.data.model.ForecastParts.HOURLY)
        }.exceptionOrNull()
        assertTrue("$hourlyOnly", hourlyOnly is GoogleDailyQuotaException)
        assertEquals(resetMs, (hourlyOnly as GoogleDailyQuotaException).resetAtMs)
        assertEquals(0, requests.size)
    }
}
