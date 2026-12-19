package com.weatherwidget.data.remote

import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.net.SocketTimeoutException

/**
 * Verifies [SynopticApi]'s fallback timeout caps and token-refetch gating
 * (plans/261218-desktop-fast-actual-temp-after-resume.md).
 */
@Category(ShortDuration::class)
class SynopticApiFallbackTimeoutTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `fallback timeout constants match tight NwsMetarTextApi budget`() {
        assertEquals(NwsMetarTextApi.CONNECT_TIMEOUT_MS, SynopticApi.CONNECT_TIMEOUT_MS)
        assertEquals(NwsMetarTextApi.SOCKET_TIMEOUT_MS, SynopticApi.SOCKET_TIMEOUT_MS)
        assertEquals(NwsMetarTextApi.REQUEST_TIMEOUT_MS, SynopticApi.REQUEST_TIMEOUT_MS)
        assertEquals(NwsMetarTextApi.MAX_RETRIES, SynopticApi.MAX_RETRIES)
    }

    @Test
    fun `transport timeout does NOT trigger token refetch and second retry round`() = runBlocking {
        var tokenRequests = 0
        var synopticRequests = 0
        val engine = MockEngine { request ->
            val url = request.url.toString()
            when {
                "weather.gov" in url -> {
                    tokenRequests++
                    val tok = "${tokenRequests}123456789abcdef0123456789abcdef"
                    respond(
                        content = """var mesoToken = '$tok';""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "text/javascript"),
                    )
                }
                "synopticdata.com" in url -> {
                    synopticRequests++
                    throw SocketTimeoutException("simulated hang")
                }
                else -> error("unexpected url: $url")
            }
        }
        val client = HttpClient(engine) {
            WeatherHttpClientDefaults.install(this, json, retryDelay = {})
        }
        val api = SynopticApi(
            httpClient = client,
            json = json,
            mesoTokenApi = MesoTokenApi(client),
            retryDelay = {},
        )

        val outcome = api.fetchSynopticObservations("LOAC1", recentMinutes = 180)
        assertTrue("expected Failed, got $outcome", outcome is FetchOutcome.Failed)
        assertEquals("token must not be refetched on transport timeout", 1, tokenRequests)
        assertEquals("initial + MAX_RETRIES=1 only (no second token-refetch round)", 2, synopticRequests)
    }

    @Test
    fun `API rejection RESPONSE_CODE != 1 still refetches token and retries once`() = runBlocking {
        var tokenRequests = 0
        var synopticRequests = 0
        var seenTimeout: HttpTimeout.HttpTimeoutCapabilityConfiguration? = null
        val engine = MockEngine { request ->
            val url = request.url.toString()
            when {
                "weather.gov" in url -> {
                    tokenRequests++
                    val tok = "${tokenRequests}123456789abcdef0123456789abcdef"
                    respond(
                        content = """var mesoToken = '$tok';""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "text/javascript"),
                    )
                }
                "synopticdata.com" in url -> {
                    synopticRequests++
                    seenTimeout = request.getCapabilityOrNull(HttpTimeout)
                    val body = if (synopticRequests == 1) {
                        """{"SUMMARY":{"RESPONSE_CODE":2,"RESPONSE_MESSAGE":"Invalid token"}}"""
                    } else {
                        """{"SUMMARY":{"RESPONSE_CODE":1},"STATION":[{"NAME":"Los Altos","OBSERVATIONS":{"date_time":["2026-12-18T20:00:00Z"],"air_temp_set_1":[15.0]}}]}"""
                    }
                    respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
                else -> error("unexpected url: $url")
            }
        }
        val client = HttpClient(engine) {
            WeatherHttpClientDefaults.install(this, json, retryDelay = {})
        }
        val api = SynopticApi(
            httpClient = client,
            json = json,
            mesoTokenApi = MesoTokenApi(client),
            retryDelay = {},
        )

        val outcome = api.fetchSynopticObservations("LOAC1", recentMinutes = 180)
        assertTrue("expected Success after token refresh, got $outcome", outcome is FetchOutcome.Success)
        assertEquals(2, tokenRequests)
        assertEquals(2, synopticRequests)
        assertEquals(SynopticApi.SOCKET_TIMEOUT_MS, seenTimeout?.socketTimeoutMillis)
        assertEquals(SynopticApi.REQUEST_TIMEOUT_MS, seenTimeout?.requestTimeoutMillis)
    }
}
