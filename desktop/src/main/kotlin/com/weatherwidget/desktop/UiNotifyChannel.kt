package com.weatherwidget.desktop

import com.weatherwidget.shared.util.Log
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Daemon → UI push notification over a dedicated Unix Domain Socket (`ui-notify.sock`).
 *
 * This is the non-lossy counterpart to the `.data-updated` file trigger: file-touch + Java
 * `WatchService` coalesces/drops events (especially across suspend) and the watcher can die on a
 * failed `key.reset()`, so the file path alone let the popup go stale-forever. A live socket the UI
 * holds open is inherently reliable — and a dropped connection (daemon restart, post-resume) forces
 * the client to reconnect, which is itself a reload point. The file trigger stays in place as a
 * belt-and-suspenders fallback; this just adds a second, more reliable signal.
 *
 * Distinct from [PanelIpcServer]/`weather.sock`, which serves the XFCE genmon panel (pull-based),
 * not the Compose UI process.
 *
 * Protocol: the server writes a single byte per data-change event; the client treats every received
 * byte (and every successful connect) as "reload the cache". No payload — the UI re-reads the DB via
 * `loadCached()`, so the socket only needs to carry the *fact* that something changed.
 */
const val UI_NOTIFY_SOCKET = "ui-notify.sock"

private const val NOTIFY_BYTE: Byte = 'U'.code.toByte()

/** A daemon refresh a click started (a source switch), for the popup's notice. Each byte also reloads. */
enum class SwitchRefreshSignal(val byte: Byte) {
    QUEUED('Q'.code.toByte()),
    REFRESHED('R'.code.toByte()),
    FAILED('F'.code.toByte()),
    ;

    companion object {
        fun of(byte: Byte): SwitchRefreshSignal? = entries.firstOrNull { it.byte == byte }
    }
}

/** A location-change refresh ended ([DesktopLocationRefreshResult]). Also reloads, as every byte does. */
internal const val LOCATION_REFRESH_BYTE: Byte = 'L'.code.toByte()

/**
 * The daemon received a system resume signal (`logind` `PrepareForSleep (false)` or heartbeat jump)
 * and refreshed `current_status` locally. Re-syncs the UI's frozen `STATUS_TICK_MS` clock and status
 * readout immediately without triggering a full observation-table reload before the catch-up fetch.
 */
internal const val WAKE_BYTE: Byte = 'W'.code.toByte()

/**
 * The daemon committed a fresh `current_status` snapshot (periodic `STATUS_TICK_MS` tick or
 * source-switch cache load). The UI advances its wall clock and re-reads the single
 * `current_status` row without triggering a full observation/forecast `loadCached()` reload.
 */
internal const val STATUS_TICK_BYTE: Byte = 'S'.code.toByte()

/** Daemon side: accepts UI connections and pushes a byte on each data change. */
class UiNotifyServer(private val appDataDir: Path) {
    private val clients = CopyOnWriteArrayList<SocketChannel>()
    private var serverChannel: ServerSocketChannel? = null
    private var serverThread: Thread? = null

    fun start() {
        if (serverThread != null) return
        serverThread = thread(isDaemon = true, name = "UiNotifyServer") {
            try {
                val socketPath = appDataDir.resolve(UI_NOTIFY_SOCKET)
                Files.deleteIfExists(socketPath)
                val channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                    .bind(UnixDomainSocketAddress.of(socketPath))
                serverChannel = channel
                Log.i(TAG, "UI notify server listening on $socketPath")
                while (!Thread.interrupted()) {
                    try {
                        val client = channel.accept()
                        clients.add(client)
                        Log.i(TAG, "UI notify client connected (${clients.size} total)")
                    } catch (e: Exception) {
                        if (Thread.interrupted()) break
                        Log.e(TAG, "UI notify accept failed: $e")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "UI notify server failed: $e")
            }
        }
    }

    /** Writes a single notify byte to every connected UI client, dropping any that have died. */
    fun pushDataUpdated() = push(NOTIFY_BYTE)

    fun pushSwitchRefresh(signal: SwitchRefreshSignal) = push(signal.byte)

    fun pushLocationRefresh() = push(LOCATION_REFRESH_BYTE)

    fun pushWake() = push(WAKE_BYTE)

    fun pushStatusUpdated() = push(STATUS_TICK_BYTE)

    private fun push(byte: Byte) {
        if (clients.isEmpty()) return
        val dead = mutableListOf<SocketChannel>()
        for (client in clients) {
            try {
                client.write(ByteBuffer.wrap(byteArrayOf(byte)))
            } catch (e: Exception) {
                dead.add(client)
            }
        }
        for (client in dead) {
            clients.remove(client)
            runCatching { client.close() }
        }
    }

    fun close() {
        serverThread?.interrupt()
        runCatching { serverChannel?.close() }
        clients.forEach { runCatching { it.close() } }
        clients.clear()
    }

    companion object {
        private const val TAG = "UiNotifyServer"
    }
}

/**
 * UI side: holds a connection to [UiNotifyServer] open and calls [onNotify] whenever the daemon
 * signals a data change — and once on every (re)connect, so a change that landed while we were
 * disconnected (daemon restart, suspend) is never missed. Reconnects with a fixed backoff.
 */
class UiNotifyClient(
    private val appDataDir: Path,
    private val onSwitchRefresh: (SwitchRefreshSignal) -> Unit = {},
    private val onLocationRefresh: () -> Unit = {},
    private val onWake: () -> Unit = {},
    private val onStatusUpdated: () -> Unit = {},
    private val onConnectionChanged: (Boolean) -> Unit = {},
    private val onNotify: (reason: String) -> Unit,
) {
    @Volatile private var running = false
    private var clientThread: Thread? = null

    fun start() {
        if (clientThread != null) return
        running = true
        clientThread = thread(isDaemon = true, name = "UiNotifyClient") {
            val socketPath = appDataDir.resolve(UI_NOTIFY_SOCKET)
            val buf = ByteBuffer.allocate(16)
            while (running) {
                var channel: SocketChannel? = null
                var connected = false
                try {
                    channel = SocketChannel.open(UnixDomainSocketAddress.of(socketPath))
                    connected = true
                    onConnectionChanged(true)
                    Log.i(TAG, "Connected to UI notify server")
                    // A change may have landed while we were disconnected — reload on connect.
                    onNotify("connect")
                    while (running) {
                        buf.clear()
                        val n = channel.read(buf)
                        if (n < 0) break // server closed → reconnect
                        if (n > 0) {
                            var needsDataReload = false
                            var needsStatusUpdate = false
                            for (i in 0 until n) {
                                when (val b = buf.get(i)) {
                                    WAKE_BYTE -> onWake()
                                    STATUS_TICK_BYTE -> needsStatusUpdate = true
                                    LOCATION_REFRESH_BYTE -> {
                                        onLocationRefresh()
                                        needsDataReload = true
                                    }
                                    else -> {
                                        SwitchRefreshSignal.of(b)?.let(onSwitchRefresh)
                                        needsDataReload = true
                                    }
                                }
                            }
                            if (needsStatusUpdate) onStatusUpdated()
                            if (needsDataReload) onNotify("push")
                        }
                    }
                } catch (e: Exception) {
                    // Socket missing (daemon not up yet) or dropped — retry after a pause.
                } finally {
                    if (connected) onConnectionChanged(false)
                    runCatching { channel?.close() }
                }
                if (running) Thread.sleep(RECONNECT_DELAY_MS)
            }
        }
    }

    fun close() {
        running = false
        clientThread?.interrupt()
    }

    companion object {
        private const val TAG = "UiNotifyClient"
        private const val RECONNECT_DELAY_MS = 3_000L
    }
}
