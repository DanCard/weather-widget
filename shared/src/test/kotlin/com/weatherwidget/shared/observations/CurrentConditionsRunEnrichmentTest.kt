package com.weatherwidget.shared.observations

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.AviationWeatherApi
import com.weatherwidget.shared.fog.TafRefreshRunner
import com.weatherwidget.shared.fog.TafSnapshot
import com.weatherwidget.shared.fog.TafStore
import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * Verifies [CurrentConditionsRun]'s post-publish deferred radar & TAF enrichment path
 * (plans/261218-desktop-fast-actual-temp-after-resume.md).
 */
@Category(ShortDuration::class)
class CurrentConditionsRunEnrichmentTest {
    private val lat = 37.4166
    private val lon = -122.0889
    private val now = 1_797_628_000_000L

    private inner class FakeHost : CurrentConditionsRun.Host {
        var lastRun = 0L
        val logs = mutableListOf<String>()
        override fun visibleSources() = listOf(WeatherSource.NWS)
        override fun displayedSourceIds() = setOf(WeatherSource.NWS.id)
        override fun lastRunMs(latitude: Double, longitude: Double) = lastRun
        override fun setLastRunMs(latitude: Double, longitude: Double, ms: Long) { lastRun = ms }
        override fun lastAttemptMs(feedId: String) = 0L
        override fun markAttempt(feedId: String, ms: Long) = Unit
        override suspend fun fetch(feed: WeatherSource, latitude: Double, longitude: Double) =
            CurrentConditionsRun.Reading(feed, 59f, "Clear", now - 60_000L)
        override fun recordSuccess(feed: WeatherSource) = Unit
        override fun recordFailure(feed: WeatherSource, error: Exception) = Unit
        override suspend fun log(tag: String, message: String, level: String) { logs += "$tag $message" }
        override fun actualsPreference(source: WeatherSource): WeatherSource? = null
    }

    @Test
    fun `onEnrichmentsReady defers slow radar and TAF until caller runs them after publish`() = runBlocking {
        val radarGate = CompletableDeferred<Unit>()
        var radarStarted = false
        var tafStarted = false

        val radarClient = HttpClient(MockEngine {
            radarStarted = true
            radarGate.await()
            respond(ByteArray(0), HttpStatusCode.InternalServerError)
        })
        val radarStore = object : RadarNowSampler.Store {
            private var s: RadarNowSample? = null
            override fun read() = s
            override fun write(sample: RadarNowSample) { s = sample }
        }
        val tafClient = HttpClient(MockEngine {
            tafStarted = true
            val fromSec = now / 1000L
            val toSec = fromSec + 21_600L
            respond(
                content = """[{"icaoId":"KSJC","lat":37.36,"lon":-121.93,"validTimeFrom":$fromSec,"validTimeTo":$toSec,"fcsts":[{"timeFrom":$fromSec,"timeTo":$toSec,"clouds":[{"cover":"CLR"}]}]}]""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        })
        val tafStore = object : TafStore {
            private var snap: TafSnapshot? = null
            override fun read() = snap
            override fun write(snapshot: TafSnapshot) { snap = snapshot }
        }
        val runner = CurrentConditionsRun(
            host = FakeHost(),
            radarNow = RadarNowSampler(radarClient, radarStore, frames = null, nowMs = { now }),
            tafRefresh = TafRefreshRunner(AviationWeatherApi(tafClient, Json { ignoreUnknownKeys = true }), tafStore, clock = { now }),
            nowMs = { now },
        )

        var deferred: (suspend () -> Boolean)? = null
        val res = runner.run(
            latitude = lat,
            longitude = lon,
            source = WeatherSource.NWS,
            reason = "obs_refresh",
            force = true,
            onEnrichmentsReady = { deferred = it },
        )

        assertTrue(res.isSuccess)
        assertFalse("radar must not start before actual temp returns", radarStarted)
        assertFalse("TAF must not start before actual temp returns", tafStarted)
        assertNotNull("deferred enrichment callback must be handed to caller", deferred)

        val enrichJob = async { deferred!!.invoke() }
        // Even while radar is blocked on radarGate, TAF runs concurrently and completes.
        repeat(50) { if (!radarStarted || !tafStarted) delay(10) }
        assertTrue("radar should run in deferred task", radarStarted)
        assertTrue("TAF should run in parallel with radar", tafStarted)
        radarGate.complete(Unit)
        assertTrue("TAF update should report changed=true so caller repaints", enrichJob.await())
    }
}
