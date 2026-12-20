package com.weatherwidget.shared.observations

import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.Instant
import java.time.format.DateTimeFormatter

/**
 * Integration test over real [NwsApi] + [NwsStationLatestFetcher] + [NwsStationHistoryFetcher] +
 * [NwsStationBundles] backed by Ktor [MockEngine]
 * (plans/261218-desktop-fast-actual-temp-after-resume.md).
 */
@Category(ShortDuration::class)
class NwsStationBundlesRecentBatchIntegrationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val now = Instant.parse("2026-12-18T21:08:00Z")
    private fun iso(minutesAgo: Long) = DateTimeFormatter.ISO_INSTANT.format(now.minusSeconds(minutesAgo * 60))

    private val knuq = NwsApi.StationInfo("KNUQ", "Moffett", 37.41, -122.05, StationType.OFFICIAL)
    private val loac1 = NwsApi.StationInfo("LOAC1", "Los Altos", 37.36, -122.14, StationType.RAWS)
    private val dense = NwsApi.StationInfo("DENSE", "1-Min Station", 37.42, -122.08, StationType.PERSONAL)

    private class RecordingHost : NwsStationBundles.Host {
        val touched = mutableListOf<String>()
        val logs = mutableListOf<String>()
        override suspend fun touchLatest(stationId: String) { touched += stationId }
        override suspend fun log(tag: String, message: String, level: String) { logs += "$tag $message" }
    }

    private fun featureCollection(entries: List<Pair<Long, Double>>): String {
        val features = entries.joinToString(",") { (minsAgo, tempC) ->
            """{"properties":{"timestamp":"${iso(minsAgo)}","temperature":{"value":$tempC},"textDescription":"Clear"}}"""
        }
        return """{"features":[$features]}"""
    }

    @Test
    fun `recentOnly uses single limit=20 request per station with zero start-end requests when batch covers 90m`() = runBlocking {
        val requestedUrls = mutableListOf<String>()
        val engine = MockEngine { request ->
            val url = request.url.toString()
            requestedUrls += url
            val body = when {
                "/stations/KNUQ/observations" in url -> featureCollection(
                    listOf(10L to 15.0, 40L to 14.5, 70L to 14.0, 120L to 13.0),
                )
                // Stale station (like LOAC1 on Dec 18 13:08): newest API row is 297 min old.
                "/stations/LOAC1/observations" in url -> featureCollection(
                    listOf(297L to 12.2, 357L to 11.8),
                )
                else -> error("unexpected request: $url")
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/geo+json"))
        }
        val nwsApi = NwsApi(HttpClient(engine), json)
        val host = RecordingHost()
        val bundles = NwsStationBundles.fetch(
            stations = listOf(knuq, loac1),
            latitude = 37.4168,
            longitude = -122.0891,
            latestFetcher = NwsStationLatestFetcher(
                latestObservation = { nwsApi.getLatestObservationDetailedResult(it) },
                log = { t, m, l -> host.log(t, m, l) },
                nowMs = { now.toEpochMilli() },
                recentObservations = { nwsApi.getRecentObservationsResult(it) },
            ),
            historyFetcher = NwsStationHistoryFetcher(
                observations = { st, s, e -> nwsApi.getObservations(st.id, s, e) },
                log = { t, m, l -> host.log(t, m, l) },
                nowMs = { now.toEpochMilli() },
            ),
            metarTextApi = null,
            windowStart = now.minusSeconds(NwsStationBundles.RECENT_WINDOW_MINUTES * 60),
            windowEnd = now,
            recentOnly = true,
            host = host,
        )

        assertEquals("exactly one HTTP call per station", 2, requestedUrls.size)
        assertTrue(
            "expected only limit=${NwsApi.RECENT_OBSERVATIONS_LIMIT} queries, got $requestedUrls",
            requestedUrls.all { "limit=${NwsApi.RECENT_OBSERVATIONS_LIMIT}" in it && "start=" !in it },
        )

        val knuqBundle = bundles.first { it.station.id == "KNUQ" }
        assertNotNull(knuqBundle.latest)
        assertEquals(
            "retains all valid rows from the already-fetched limit=20 batch (including 120m-old row for free gap fill)",
            4,
            knuqBundle.historical.size,
        )

        val loac1Bundle = bundles.first { it.station.id == "LOAC1" }
        assertNotNull("stale station still carries its latest reading on recentOnly", loac1Bundle.latest)
        assertEquals(
            "stale station retains its recent-horizon API rows from the limit=20 batch",
            2,
            loac1Bundle.historical.size,
        )
    }

    @Test
    fun `recentOnly drops rows older than 3-day backfill horizon from dead stations while keeping recent rows`() = runBlocking {
        val engine = MockEngine { request ->
            val url = request.url.toString()
            val body = when {
                "/stations/KNUQ/observations" in url -> featureCollection(
                    listOf(10L to 15.0, 120L to 14.0, 5_000L to 10.0), // 5000m > 72h (4320m)
                )
                else -> error("unexpected request: $url")
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/geo+json"))
        }
        val nwsApi = NwsApi(HttpClient(engine), json)
        val host = RecordingHost()
        val bundles = NwsStationBundles.fetch(
            stations = listOf(knuq),
            latitude = 37.4168,
            longitude = -122.0891,
            latestFetcher = NwsStationLatestFetcher(
                latestObservation = { nwsApi.getLatestObservationDetailedResult(it) },
                log = { t, m, l -> host.log(t, m, l) },
                nowMs = { now.toEpochMilli() },
                recentObservations = { nwsApi.getRecentObservationsResult(it) },
            ),
            historyFetcher = NwsStationHistoryFetcher(
                observations = { st, s, e -> nwsApi.getObservations(st.id, s, e) },
                log = { t, m, l -> host.log(t, m, l) },
                nowMs = { now.toEpochMilli() },
            ),
            metarTextApi = null,
            windowStart = now.minusSeconds(NwsStationBundles.RECENT_WINDOW_MINUTES * 60),
            windowEnd = now,
            recentOnly = true,
            host = host,
        )

        val knuqBundle = bundles.single()
        assertEquals("only rows within 72h backfill horizon retained (10m, 120m)", 2, knuqBundle.historical.size)
    }

    @Test
    fun `recentOnly falls back to start-end query when full limit=20 batch does not reach windowStart`() = runBlocking {
        val requestedUrls = mutableListOf<String>()
        // 20 observations spaced 2 min apart cover only 38 min (< 90 min window).
        val denseBatch = (1..NwsApi.RECENT_OBSERVATIONS_LIMIT).map { (it * 2L) to (16.0 - it * 0.05) }
        val engine = MockEngine { request ->
            val url = request.url.toString()
            requestedUrls += url
            val body = if ("start=" in url) {
                featureCollection(listOf(10L to 15.8, 50L to 15.0, 85L to 14.2))
            } else {
                featureCollection(denseBatch)
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/geo+json"))
        }
        val nwsApi = NwsApi(HttpClient(engine), json)
        val host = RecordingHost()
        val bundles = NwsStationBundles.fetch(
            stations = listOf(dense),
            latitude = 37.4168,
            longitude = -122.0891,
            latestFetcher = NwsStationLatestFetcher(
                latestObservation = { nwsApi.getLatestObservationDetailedResult(it) },
                log = { t, m, l -> host.log(t, m, l) },
                nowMs = { now.toEpochMilli() },
                recentObservations = { nwsApi.getRecentObservationsResult(it) },
            ),
            historyFetcher = NwsStationHistoryFetcher(
                observations = { st, s, e -> nwsApi.getObservations(st.id, s, e) },
                log = { t, m, l -> host.log(t, m, l) },
                nowMs = { now.toEpochMilli() },
            ),
            metarTextApi = null,
            windowStart = now.minusSeconds(NwsStationBundles.RECENT_WINDOW_MINUTES * 60),
            windowEnd = now,
            recentOnly = true,
            host = host,
        )

        assertEquals(2, requestedUrls.size)
        assertTrue(requestedUrls.any { "limit=${NwsApi.RECENT_OBSERVATIONS_LIMIT}" in it })
        assertTrue(requestedUrls.any { "start=" in it })
        assertEquals(3, bundles.single().historical.size)
    }

    @Test
    fun `recentOnly does not issue second NWS call when limit=20 fails and does not touch fetchedAt`() = runBlocking {
        val requestedUrls = mutableListOf<String>()
        val engine = MockEngine { request ->
            requestedUrls += request.url.toString()
            throw java.net.SocketTimeoutException("simulated timeout")
        }
        val nwsApi = NwsApi(HttpClient(engine), json)
        val host = RecordingHost()
        val bundles = NwsStationBundles.fetch(
            stations = listOf(knuq),
            latitude = 37.4168,
            longitude = -122.0891,
            latestFetcher = NwsStationLatestFetcher(
                latestObservation = { nwsApi.getLatestObservationDetailedResult(it) },
                log = { t, m, l -> host.log(t, m, l) },
                nowMs = { now.toEpochMilli() },
                recentObservations = { nwsApi.getRecentObservationsResult(it) },
            ),
            historyFetcher = NwsStationHistoryFetcher(
                observations = { st, s, e -> nwsApi.getObservations(st.id, s, e) },
                log = { t, m, l -> host.log(t, m, l) },
                nowMs = { now.toEpochMilli() },
            ),
            metarTextApi = null,
            windowStart = now.minusSeconds(NwsStationBundles.RECENT_WINDOW_MINUTES * 60),
            windowEnd = now,
            recentOnly = true,
            host = host,
        )

        assertEquals("failed recent batch must not issue a second ?start=&end= call", 1, requestedUrls.size)
        assertTrue(bundles.isEmpty())
        assertTrue("failed upstream must leave fetchedAt untouched", host.touched.isEmpty())
    }

    @Test
    fun `non-recentOnly full history pull still issues the start-end window request`() = runBlocking {
        val requestedUrls = mutableListOf<String>()
        val engine = MockEngine { request ->
            val url = request.url.toString()
            requestedUrls += url
            respond(
                featureCollection(listOf(10L to 15.0, 200L to 12.0)),
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/geo+json"),
            )
        }
        val nwsApi = NwsApi(HttpClient(engine), json)
        val host = RecordingHost()
        NwsStationBundles.fetch(
            stations = listOf(knuq),
            latitude = 37.4168,
            longitude = -122.0891,
            latestFetcher = NwsStationLatestFetcher(
                latestObservation = { nwsApi.getLatestObservationDetailedResult(it) },
                log = { t, m, l -> host.log(t, m, l) },
                nowMs = { now.toEpochMilli() },
                recentObservations = { nwsApi.getRecentObservationsResult(it) },
            ),
            historyFetcher = NwsStationHistoryFetcher(
                observations = { st, s, e -> nwsApi.getObservations(st.id, s, e) },
                log = { t, m, l -> host.log(t, m, l) },
                nowMs = { now.toEpochMilli() },
            ),
            metarTextApi = null,
            windowStart = now.minusSeconds(7 * 86_400L),
            windowEnd = now,
            recentOnly = false,
            host = host,
        )

        assertEquals(2, requestedUrls.size)
        assertTrue(requestedUrls.any { "start=" in it })
    }
}
