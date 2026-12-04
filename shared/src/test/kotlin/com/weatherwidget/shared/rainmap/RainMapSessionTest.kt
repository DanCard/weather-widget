package com.weatherwidget.shared.rainmap

import com.weatherwidget.test.category.ShortDuration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.rules.TemporaryFolder

/**
 * Integration tests for shared [RainMapSession] wired to a real [RainGridRepository]
 * (Ktor MockEngine + disk cache).
 */
@Category(ShortDuration::class)
class RainMapSessionTest {
    @get:Rule val tmp = TemporaryFolder()

    private val baseTimeSec = 1_800_000_000L
    private val lat = 37.4166
    private val lon = -122.0888

    private fun jsonBody(pointCount: Int = 225, mmHour0: Float = 1.0f, mmHour1: Float = 2.0f, mmHour2: Float = 3.0f): String =
        (0 until pointCount).joinToString(",", "[", "]") {
            """{"latitude":0,"longitude":0,"hourly":{"time":[$baseTimeSec,${baseTimeSec + 3600},${baseTimeSec + 7200}],""" +
                """"precipitation":[$mmHour0,$mmHour1,$mmHour2],"precipitation_probability":[20,50,80]}}"""
        }

    @Test
    fun `initial load starts at now, playback wraps back to now, and layer switching updates state`() = runBlocking {
        val repo = RainGridRepository(
            HttpClient(MockEngine { respond(jsonBody(), HttpStatusCode.OK) }),
            tmp.root,
            nowMs = { baseTimeSec * 1000L + 1_800_000L },
        )
        val session = RainMapSession(repo, nowMs = { baseTimeSec * 1000L + 1_800_000L })

        assertTrue(session.load(lat, lon))
        val loaded = session.state.value
        assertNotNull(loaded.grid)
        assertFalse(loaded.loading)
        assertNull(loaded.error)
        assertEquals(0.5, loaded.nowPos, 1e-6)
        assertEquals(0.5, loaded.pos, 1e-6)

        // Advance past the last hour (2.0) — must wrap back to nowPos (0.5), never 0.0.
        session.seekTo(1.99)
        session.advanceTick(tickMs = 1_000L)
        assertEquals(0.5, session.state.value.pos, 1e-6)

        // Pausing holds position.
        session.togglePlay()
        assertFalse(session.state.value.playing)
        session.advanceTick(tickMs = 1_000L)
        assertEquals(0.5, session.state.value.pos, 1e-6)

        // Layer selection switches cleanly.
        session.selectLayer(RainLayer.TOTAL)
        assertEquals(RainLayer.TOTAL, session.state.value.layer)
    }

    @Test
    fun `zoom switch preserves timeline position and reverts zoom flag when detail fetch fails`() = runBlocking {
        var calls = 0
        var failDetail = false
        val repo = RainGridRepository(
            HttpClient(MockEngine {
                calls++
                if (failDetail) respond("rate limited", HttpStatusCode.TooManyRequests)
                else respond(jsonBody(), HttpStatusCode.OK)
            }),
            tmp.root,
            nowMs = { baseTimeSec * 1000L },
        )
        val session = RainMapSession(repo, nowMs = { baseTimeSec * 1000L })

        // First load (WIDE) succeeds.
        assertTrue(session.load(lat, lon))
        session.seekTo(1.4)
        assertFalse(session.state.value.detail)

        // Zoom in fails: keeps the WIDE grid on screen, records RATE_LIMITED, and reverts detail to false.
        failDetail = true
        assertFalse(session.toggleZoom(lat, lon))
        val afterFail = session.state.value
        assertNotNull("previous grid stays on screen", afterFail.grid)
        assertFalse("zoom button reverts to match displayed WIDE grid", afterFail.detail)
        assertEquals(RainLoopLoadError.Kind.RATE_LIMITED, afterFail.error?.kind)
        assertEquals(1.4, afterFail.pos, 1e-6)

        // Retry zoom in succeeds: switches to DETAIL and preserves pos = 1.4.
        failDetail = false
        assertTrue(session.toggleZoom(lat, lon))
        val afterDetail = session.state.value
        assertTrue(afterDetail.detail)
        assertNull(afterDetail.error)
        assertEquals(1.4, afterDetail.pos, 1e-6)
        assertEquals(3, calls)
    }

    @Test
    fun `initial failure sets error and subsequent retry recovers`() = runBlocking {
        var fail = true
        val repo = RainGridRepository(
            HttpClient(MockEngine {
                if (fail) respond("down", HttpStatusCode.ServiceUnavailable)
                else respond(jsonBody(), HttpStatusCode.OK)
            }),
            tmp.root,
            nowMs = { baseTimeSec * 1000L },
        )
        val session = RainMapSession(repo, nowMs = { baseTimeSec * 1000L })

        assertFalse(session.load(lat, lon))
        assertNull(session.state.value.grid)
        assertEquals(RainLoopLoadError.Kind.HTTP, session.state.value.error?.kind)
        assertEquals(503, session.state.value.error?.status)

        fail = false
        assertTrue(session.load(lat, lon))
        assertNotNull(session.state.value.grid)
        assertNull(session.state.value.error)
    }
}
