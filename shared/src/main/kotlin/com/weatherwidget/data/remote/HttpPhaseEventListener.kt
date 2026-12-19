package com.weatherwidget.data.remote

import com.weatherwidget.shared.util.AppLog
import com.weatherwidget.shared.util.Log
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * Shared per-call OkHttp [EventListener] (Android `AppModule` + Desktop `DesktopHttpClient`).
 * Records nanosecond phase timings and emits one [HttpPhaseTiming.LOG_TAG] warning to both [Log]
 * and persistent [AppLog] only when a call fails or times out (zero logs on success).
 */
class HttpPhaseEventListener(
    private val onPhaseFail: ((String) -> Unit)? = null,
    /**
     * Invoked when a reused HTTP/2 call stalls with zero response bytes (`ttfbMs < 0`) for at
     * least [STALLED_H2_EVICT_MS] before failing/cancelling, so the platform can evict dead idle
     * H2 sockets from its `ConnectionPool` instead of letting retries or coalesced hosts
     * (e.g. `opengeo.ncep.noaa.gov` sharing an Akamai IP with `api.weather.gov`) pile onto the
     * same blackholed socket (plans/261218-desktop-fast-actual-temp-after-resume.md).
     */
    private val onStalledReusedH2: (() -> Unit)? = null,
    private val nanoTime: () -> Long = System::nanoTime,
) : EventListener() {
    private var callStartNs = -1L
    private var dnsStartNs = -1L
    private var dnsMs = -1L
    private var connectStartNs = -1L
    private var connectMs = -1L
    private var tlsStartNs = -1L
    private var tlsMs = -1L
    private var reqHeadersStartNs = -1L
    private var reqHeadersMs = -1L
    private var ttfbStartNs = -1L
    private var ttfbMs = -1L
    private var remoteIp: String? = null
    private var protocol: String? = null
    private var connected = false
    private var reused = false

    private fun elapsedMs(startNs: Long): Long =
        if (startNs >= 0L) (nanoTime() - startNs) / 1_000_000L else -1L

    override fun callStart(call: Call) {
        callStartNs = nanoTime()
    }

    override fun dnsStart(call: Call, domainName: String) {
        dnsStartNs = nanoTime()
    }

    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
        dnsMs = elapsedMs(dnsStartNs)
    }

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        connectStartNs = nanoTime()
        remoteIp = inetSocketAddress.address?.hostAddress
    }

    override fun secureConnectStart(call: Call) {
        tlsStartNs = nanoTime()
    }

    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        tlsMs = elapsedMs(tlsStartNs)
    }

    override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
        connectMs = elapsedMs(connectStartNs)
        this.protocol = protocol?.toString()
        connected = true
    }

    override fun connectFailed(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy,
        protocol: Protocol?,
        ioe: IOException,
    ) {
        connectMs = elapsedMs(connectStartNs)
        this.protocol = protocol?.toString()
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        if (!connected) reused = true
        if (remoteIp == null) remoteIp = connection.socket().inetAddress?.hostAddress
        if (protocol == null) protocol = connection.protocol().toString()
    }

    override fun requestHeadersStart(call: Call) {
        reqHeadersStartNs = nanoTime()
    }

    override fun requestHeadersEnd(call: Call, request: Request) {
        reqHeadersMs = elapsedMs(reqHeadersStartNs)
        ttfbStartNs = nanoTime()
    }

    override fun responseHeadersStart(call: Call) {
        ttfbMs = elapsedMs(ttfbStartNs)
    }

    override fun responseHeadersEnd(call: Call, response: Response) {
        if (ttfbMs < 0L) ttfbMs = elapsedMs(ttfbStartNs)
    }

    override fun callFailed(call: Call, ioe: IOException) {
        val totalMs = elapsedMs(callStartNs)
        val url = call.request().url
        val line = HttpPhaseTiming(
            host = url.host,
            scheme = url.scheme,
            remoteIp = remoteIp,
            protocol = protocol,
            dnsMs = dnsMs,
            connectMs = connectMs,
            tlsMs = tlsMs,
            reqHeadersMs = reqHeadersMs,
            ttfbMs = ttfbMs,
            totalMs = totalMs,
            reused = reused,
            error = "${ioe::class.simpleName}:${ioe.message ?: ""}".take(120),
        ).formatLine()
        Log.w(HttpPhaseTiming.LOG_TAG, line)
        AppLog.w(HttpPhaseTiming.LOG_TAG, line)
        onPhaseFail?.invoke(line)
        if (shouldEvictStalledH2(reused = reused, protocol = protocol, ttfbMs = ttfbMs, totalMs = totalMs)) {
            onStalledReusedH2?.invoke()
        }
    }

    companion object {
        /** Minimum pre-TTFB hang duration on a reused HTTP/2 socket before evicting idle pool sockets. */
        const val STALLED_H2_EVICT_MS = 4_000L

        fun shouldEvictStalledH2(
            reused: Boolean,
            protocol: String?,
            ttfbMs: Long,
            totalMs: Long,
        ): Boolean =
            reused &&
                protocol == Protocol.HTTP_2.toString() &&
                ttfbMs < 0L &&
                totalMs >= STALLED_H2_EVICT_MS
    }
}
