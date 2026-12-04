package com.weatherwidget.shared.rainmap

import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.rules.TemporaryFolder
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** Open-Meteo grid repository and [RainLoopLoadError] classifier together against a mock host. */
@Category(ShortDuration::class)
class RainLoopLoadErrorTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun answering(status: HttpStatusCode, body: String = "nope") = MockEngine { respond(body, status) }

    private fun throwing(e: Throwable) = MockEngine { throw e }

    private fun gridError(engine: MockEngine): RainLoopLoadError = runBlocking {
        val repo = RainGridRepository(HttpClient(engine), tmp.root, RainGridSpec(size = 3, halfSpanLatDeg = 1.0, forecastHours = 2))
        val failure = repo.load(37.4, -122.1).exceptionOrNull()!!
        RainLoopLoadError.of(failure, RainGridRepository.HOST)
    }

    @Test
    fun `goneStatuses marks 404 and 410 as GONE with no retry`() {
        for (status in listOf(404, 410)) {
            val e = RainLoopLoadError.of(RainLoopHttpException(status, "map"), "example.com", goneStatuses = setOf(404, 410))
            assertEquals(RainLoopLoadError.Kind.GONE, e.kind)
            assertEquals(status, e.status)
            assertEquals("example.com", e.host)
            assertFalse(e.retryable)
        }
    }

    @Test
    fun `HTTP statuses, timeouts, offline and bad JSON each get their own kind and keep Retry`() {
        val cases = listOf(
            answering(HttpStatusCode.ServiceUnavailable) to RainLoopLoadError.Kind.HTTP,
            answering(HttpStatusCode.TooManyRequests) to RainLoopLoadError.Kind.RATE_LIMITED,
            answering(HttpStatusCode.OK, "<html>not json</html>") to RainLoopLoadError.Kind.BAD_DATA,
            throwing(SocketTimeoutException("read timed out")) to RainLoopLoadError.Kind.TIMEOUT,
            throwing(UnknownHostException("api.open-meteo.com")) to RainLoopLoadError.Kind.OFFLINE,
            throwing(ConnectException("refused")) to RainLoopLoadError.Kind.OFFLINE,
        )
        for ((engine, kind) in cases) {
            val e = gridError(engine)
            assertEquals(kind, e.kind)
            assertEquals(RainGridRepository.HOST, e.host)
            assertTrue("$kind is retryable", e.retryable)
        }
        assertEquals(503, gridError(answering(HttpStatusCode.ServiceUnavailable)).status)
    }

    @Test
    fun `Open-Meteo grid - a 404 is a plain HTTP error, never GONE, and names api open-meteo com`() {
        val e = gridError(answering(HttpStatusCode.NotFound))
        assertEquals(RainLoopLoadError.Kind.HTTP, e.kind)
        assertEquals(404, e.status)
        assertEquals("api.open-meteo.com", e.host)
        assertTrue(e.retryable)
    }

    @Test
    fun `no frames carries the count`() {
        val e = RainLoopLoadError.noFrames("tiles.example.gov", 100)
        assertEquals(100, e.frameCount)
        assertTrue(e.logFields(), e.logFields().contains("kind=NO_FRAMES") && e.logFields().contains("frames=100"))
    }
}
