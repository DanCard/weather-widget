package com.weatherwidget.data.remote

import com.weatherwidget.test.category.ShortDuration
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Protocol
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket

/**
 * Verifies [HttpPhaseEventListener]'s stalled reused HTTP/2 pool-eviction trigger
 * (plans/261218-desktop-fast-actual-temp-after-resume.md).
 */
@Category(ShortDuration::class)
class HttpPhaseEventListenerEvictionTest {

    private fun fakeCall(): Call {
        val req = Request.Builder().url("https://api.weather.gov/stations/LOAC1/observations").build()
        return object : Call {
            override fun request(): Request = req
            override fun execute() = throw UnsupportedOperationException()
            override fun enqueue(responseCallback: okhttp3.Callback) = throw UnsupportedOperationException()
            override fun cancel() = Unit
            override fun isExecuted(): Boolean = true
            override fun isCanceled(): Boolean = false
            override fun timeout() = okio.Timeout.NONE
            override fun clone(): Call = this
        }
    }

    private fun fakeConnection(protocol: Protocol): Connection = object : Connection {
        private val sock = Socket()
        override fun route() = throw UnsupportedOperationException()
        override fun socket(): Socket = sock
        override fun handshake() = null
        override fun protocol(): Protocol = protocol
    }

    @Test
    fun `pure predicate evicts only reused h2 calls with no ttfb hanging at least 4s`() {
        assertTrue(HttpPhaseEventListener.shouldEvictStalledH2(reused = true, protocol = "h2", ttfbMs = -1L, totalMs = 4_000L))
        assertTrue(HttpPhaseEventListener.shouldEvictStalledH2(reused = true, protocol = "h2", ttfbMs = -1L, totalMs = 15_000L))
        assertFalse("fresh connection", HttpPhaseEventListener.shouldEvictStalledH2(reused = false, protocol = "h2", ttfbMs = -1L, totalMs = 15_000L))
        assertFalse("http/1.1", HttpPhaseEventListener.shouldEvictStalledH2(reused = true, protocol = "http/1.1", ttfbMs = -1L, totalMs = 15_000L))
        assertFalse("headers already received", HttpPhaseEventListener.shouldEvictStalledH2(reused = true, protocol = "h2", ttfbMs = 120L, totalMs = 15_000L))
        assertFalse("fast cancel under threshold", HttpPhaseEventListener.shouldEvictStalledH2(reused = true, protocol = "h2", ttfbMs = -1L, totalMs = 1_500L))
    }

    @Test
    fun `listener invokes onStalledReusedH2 on reused h2 stall and skips on fresh or post-ttfb failure`() {
        var clockNs = 1_000_000_000L
        var evictions = 0
        val call = fakeCall()

        // 1. Reused H2 connection hanging 15 s with zero response bytes -> evicts.
        val reusedListener = HttpPhaseEventListener(
            onStalledReusedH2 = { evictions++ },
            nanoTime = { clockNs },
        )
        reusedListener.callStart(call)
        reusedListener.connectionAcquired(call, fakeConnection(Protocol.HTTP_2))
        reusedListener.requestHeadersStart(call)
        reusedListener.requestHeadersEnd(call, call.request())
        clockNs += 15_000_000_000L
        reusedListener.callFailed(call, IOException("Canceled"))
        assertEquals(1, evictions)

        // 2. Fresh H2 connection hanging 15 s -> does NOT fire reused-H2 eviction.
        val freshListener = HttpPhaseEventListener(
            onStalledReusedH2 = { evictions++ },
            nanoTime = { clockNs },
        )
        freshListener.callStart(call)
        freshListener.connectStart(call, InetSocketAddress(InetAddress.getLoopbackAddress(), 443), Proxy.NO_PROXY)
        freshListener.connectEnd(call, InetSocketAddress(InetAddress.getLoopbackAddress(), 443), Proxy.NO_PROXY, Protocol.HTTP_2)
        freshListener.connectionAcquired(call, fakeConnection(Protocol.HTTP_2))
        clockNs += 15_000_000_000L
        freshListener.callFailed(call, IOException("timeout"))
        assertEquals(1, evictions)

        // 3. Reused H2 connection that already received response headers -> does NOT evict.
        val postTtfbListener = HttpPhaseEventListener(
            onStalledReusedH2 = { evictions++ },
            nanoTime = { clockNs },
        )
        postTtfbListener.callStart(call)
        postTtfbListener.connectionAcquired(call, fakeConnection(Protocol.HTTP_2))
        postTtfbListener.requestHeadersEnd(call, call.request())
        clockNs += 50_000_000L
        postTtfbListener.responseHeadersStart(call)
        clockNs += 15_000_000_000L
        postTtfbListener.callFailed(call, IOException("EOF"))
        assertEquals(1, evictions)
    }
}
