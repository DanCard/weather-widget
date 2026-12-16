package com.weatherwidget.desktop

import com.weatherwidget.data.model.DataStatus
import com.weatherwidget.shared.util.Log
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Serves weather panel output over Unix Domain Sockets:
 * - `weather.sock`: backward-compatible XFCE genmon socket (writes Pango markup immediately on accept).
 * - `weather-panel.sock`: multi-format socket (reads a short format line `genmon|waybar|polybar|plain|json`
 *   with a bounded timeout and replies immediately from the cached [PanelRenderBundle]).
 */
class PanelIpcServer private constructor(
    private val appDataDir: Path,
    private val bundleSource: BundleSource,
) {
    private class BundleSource(val render: PanelIpcServer.() -> PanelRenderBundle)

    /** Primary constructor used by callers that supply only XFCE genmon markup (and existing tests). */
    constructor(
        appDataDir: Path,
        markupProvider: PanelIpcServer.() -> String,
    ) : this(
        appDataDir = appDataDir,
        bundleSource = BundleSource { PanelRenderBundle.fromGenmonOnly(markupProvider()) },
    )

    private val running = AtomicBoolean(false)
    private var legacyServerThread: Thread? = null
    private var multiFormatServerThread: Thread? = null
    @Volatile private var legacyServerChannel: ServerSocketChannel? = null
    @Volatile private var multiFormatServerChannel: ServerSocketChannel? = null

    private var cachedPluginId: String? = null
    private var lastLookupAttemptMs = 0L

    /**
     * Last rendered bundle, served verbatim to the next panel connect.
     *
     * Computing the snapshot can touch SQLite/blend state, so serving the cached bundle keeps
     * the accept path effectively instant and re-renders for the next poll off the timed path.
     */
    private val cachedBundle = AtomicReference<PanelRenderBundle?>(null)

    fun start() {
        if (!running.compareAndSet(false, true)) return

        legacyServerThread = thread(isDaemon = true, name = "PanelIpcServer") {
            serveLegacyGenmonSocket()
        }
        multiFormatServerThread = thread(isDaemon = true, name = "PanelIpcMultiServer") {
            serveMultiFormatSocket()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { legacyServerChannel?.close() }
        runCatching { multiFormatServerChannel?.close() }
        legacyServerThread?.interrupt()
        multiFormatServerThread?.interrupt()
        runCatching { Files.deleteIfExists(appDataDir.resolve(LEGACY_SOCKET_NAME)) }
        runCatching { Files.deleteIfExists(appDataDir.resolve(MULTI_FORMAT_SOCKET_NAME)) }
    }

    private fun serveLegacyGenmonSocket() {
        try {
            Files.createDirectories(appDataDir)
            val socketPath = appDataDir.resolve(LEGACY_SOCKET_NAME)
            Files.deleteIfExists(socketPath)

            val address = UnixDomainSocketAddress.of(socketPath)
            val serverChannel = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(address)
            legacyServerChannel = serverChannel

            Log.i(TAG, "Panel IPC server listening on $socketPath")

            while (running.get() && !Thread.interrupted()) {
                try {
                    val clientChannel = serverChannel.accept()
                    val bundle = cachedBundle.get() ?: renderBundle()
                    writeAllAndClose(clientChannel, bundle.genmon)
                    renderBundle()
                } catch (e: Exception) {
                    if (!running.get() || Thread.interrupted()) break
                    Log.e(TAG, "Error accepting legacy IPC connection: $e")
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.e(TAG, "Panel IPC server failed: $e")
            }
        }
    }

    private fun serveMultiFormatSocket() {
        try {
            Files.createDirectories(appDataDir)
            val socketPath = appDataDir.resolve(MULTI_FORMAT_SOCKET_NAME)
            Files.deleteIfExists(socketPath)

            val address = UnixDomainSocketAddress.of(socketPath)
            val serverChannel = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(address)
            multiFormatServerChannel = serverChannel

            Log.i(TAG, "Multi-format panel IPC server listening on $socketPath")

            while (running.get() && !Thread.interrupted()) {
                try {
                    val clientChannel = serverChannel.accept()
                    val format = readRequestedFormat(clientChannel)
                    val bundle = cachedBundle.get() ?: renderBundle()
                    writeAllAndClose(clientChannel, bundle.forFormat(format))
                    renderBundle()
                } catch (e: Exception) {
                    if (!running.get() || Thread.interrupted()) break
                    Log.e(TAG, "Error accepting multi-format IPC connection: $e")
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.e(TAG, "Multi-format panel IPC server failed: $e")
            }
        }
    }

    private fun readRequestedFormat(clientChannel: SocketChannel): PanelFormat {
        val raw = runCatching {
            clientChannel.configureBlocking(false)
            val buf = ByteBuffer.allocate(64)
            val deadlineNs = System.nanoTime() + FORMAT_READ_TIMEOUT_MS * 1_000_000L
            Selector.open().use { selector ->
                clientChannel.register(selector, SelectionKey.OP_READ)
                while (buf.hasRemaining()) {
                    val remainingMs = (deadlineNs - System.nanoTime()) / 1_000_000L
                    if (remainingMs <= 0L) break
                    if (selector.select(remainingMs) <= 0) break
                    selector.selectedKeys().clear()
                    val n = clientChannel.read(buf)
                    if (n <= 0) break
                    // Stop as soon as a newline terminates the short format word.
                    if ((0 until buf.position()).any { buf.get(it) == '\n'.code.toByte() }) break
                }
            }
            clientChannel.configureBlocking(true)
            buf.flip()
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            String(bytes, StandardCharsets.UTF_8)
        }.getOrNull()
        return PanelFormat.parse(raw) ?: PanelFormat.GENMON
    }

    private fun writeAllAndClose(clientChannel: SocketChannel, payload: String) {
        try {
            clientChannel.configureBlocking(true)
            val buffer = ByteBuffer.wrap(payload.toByteArray(StandardCharsets.UTF_8))
            while (buffer.hasRemaining()) {
                clientChannel.write(buffer)
            }
        } finally {
            runCatching { clientChannel.close() }
        }
    }

    private fun triggerPanelRefresh() {
        val now = System.currentTimeMillis()
        if (cachedPluginId == null && now - lastLookupAttemptMs >= LOOKUP_RETRY_INTERVAL_MS) {
            lastLookupAttemptMs = now
            cachedPluginId = findGenmonPluginId()
            if (cachedPluginId != null) {
                Log.i(TAG, "Discovered XFCE Genmon plugin ID: $cachedPluginId")
            }
        }

        val id = cachedPluginId ?: return
        try {
            ProcessBuilder("xfce4-panel", "--plugin-event=genmon-$id:refresh:bool:true").start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send refresh signal to xfce4-panel: $e")
        }
    }

    /**
     * Re-renders all formats into [cachedBundle]. Returns the fresh bundle, or — when the
     * provider throws — the previously cached bundle, falling back to the unavailable bundle only
     * when nothing has ever rendered.
     */
    private fun renderBundle(): PanelRenderBundle = try {
        bundleSource.render(this).also { cachedBundle.set(it) }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to render panel output: $e")
        cachedBundle.get() ?: unavailableBundle()
    }

    fun triggerRefresh() {
        val previous = cachedBundle.get()
        val current = renderBundle()

        // Poking xfce4-panel costs a fork/exec chain. Skip when genmon markup is byte-identical.
        if (previous != null && previous.genmon == current.genmon) {
            Log.v(TAG, "Panel markup unchanged — skipping xfce4-panel refresh.")
            return
        }
        triggerPanelRefresh()
    }

    fun generateBundle(
        observedAtMs: Long?,
        currentTemp: Float?,
        deltaFromYesterday: Float?,
        dataStatus: DataStatus,
        config: DesktopConfig?,
    ): PanelRenderBundle {
        val input = buildStatusInput(
            observedAtMs = observedAtMs,
            currentTemp = currentTemp,
            deltaFromYesterday = deltaFromYesterday,
            dataStatus = dataStatus,
            config = config,
        )
        return PanelOutputFormatter.renderAll(input)
    }

    fun generateMarkup(
        observedAtMs: Long?,
        currentTemp: Float?,
        deltaFromYesterday: Float?,
        dataStatus: DataStatus,
        config: DesktopConfig?,
    ): String = generateBundle(
        observedAtMs = observedAtMs,
        currentTemp = currentTemp,
        deltaFromYesterday = deltaFromYesterday,
        dataStatus = dataStatus,
        config = config,
    ).genmon

    private fun buildStatusInput(
        observedAtMs: Long?,
        currentTemp: Float?,
        deltaFromYesterday: Float?,
        dataStatus: DataStatus,
        config: DesktopConfig?,
    ): PanelStatusInput {
        val useCelsius = config?.settings?.useCelsius
            ?: com.weatherwidget.shared.util.UnitDefaults.defaultUseCelsius(Locale.getDefault())
        val unit = if (useCelsius) "C" else "F"
        val displayTemp = if (useCelsius && currentTemp != null) {
            com.weatherwidget.shared.util.TempUtils.fahrenheitToCelsius(currentTemp)
        } else {
            currentTemp
        }
        val body = if (displayTemp != null) String.format(Locale.US, "%.1f°", displayTemp) else "--"

        val screenHeight = DisplayResolutionDetector.currentScreenHeight()
        val (tempSize, deltaSize) = DisplayResolutionDetector.resolveGenmonFontSizes(screenHeight)

        if (isUiLauncherMissing()) {
            return missingLauncherInput(body, displayTemp?.toDouble(), unit, tempSize, deltaSize)
        }

        val isStale = dataStatus is DataStatus.Stale
        val state = when {
            displayTemp == null -> PanelDisplayState.UNAVAILABLE
            isStale -> PanelDisplayState.STALE
            else -> PanelDisplayState.LIVE
        }

        // Mirror the popup header (Main.kt): show the delta from yesterday, formatted "%+.1f"
        // (no degree symbol), only when it is non-trivial.
        val displayDelta = deltaFromYesterday
            ?.takeIf { kotlin.math.abs(it) >= 0.1f }
            ?.let { if (useCelsius) it / 1.8f else it }
        val deltaText = displayDelta?.let { String.format(Locale.US, "%+.1f", it) }

        val detail = when {
            observedAtMs != null && (System.currentTimeMillis() - observedAtMs) <= 30 * 60 * 1000L -> "measured"
            observedAtMs != null -> "interpolated"
            config == null -> "not configured"
            else -> "no data"
        }

        val ageStr = when (dataStatus) {
            is DataStatus.Live -> "just now"
            is DataStatus.Stale -> formatRelativeTime(dataStatus.updatedAt)
            else -> "unknown"
        }

        val tooltip = "Weather Widget — $detail $ageStr"
        val showTrigger = appDataDir.resolve(".show").toAbsolutePath().toString()
        val clickCmd = "touch $showTrigger"

        return PanelStatusInput(
            tempValue = displayTemp?.toDouble(),
            unit = unit,
            tempText = body,
            deltaValue = displayDelta?.toDouble(),
            deltaText = deltaText,
            state = state,
            detail = detail,
            age = ageStr,
            tooltip = tooltip,
            clickCmd = clickCmd,
            tempFontSize = tempSize,
            deltaFontSize = deltaSize,
        )
    }

    private fun formatRelativeTime(epochMs: Long): String {
        val elapsed = System.currentTimeMillis() - epochMs
        val minutes = elapsed / 60_000
        return when {
            minutes < 1 -> "just now"
            minutes < 60 -> "${minutes}m ago"
            minutes < 1440 -> "${minutes / 60}h ago"
            else -> "${minutes / 1440}d ago"
        }
    }

    companion object {
        private const val TAG = "PanelIpcServer"
        private const val LOOKUP_RETRY_INTERVAL_MS = 60_000L
        private const val FORMAT_READ_TIMEOUT_MS = 200L

        const val LEGACY_SOCKET_NAME = "weather.sock"
        const val MULTI_FORMAT_SOCKET_NAME = "weather-panel.sock"

        const val LIVE_COLOR = "#FFD500"   // high-contrast yellow, matches the tray icon
        const val STALE_COLOR = "#888888"  // grayed when data is stale / missing
        const val DELTA_COLOR = "#FF6B35"  // orange, matches the popup header delta
        const val WARN_COLOR = "#FF3333"   // red, for "app files removed — restart needed"

        const val DEFAULT_TEMP_FONT_SIZE = 22
        const val DEFAULT_DELTA_FONT_SIZE = 20

        /** Factory for multi-format servers that render a full [PanelRenderBundle] on each tick. */
        fun forBundles(
            appDataDir: Path,
            bundleProvider: PanelIpcServer.() -> PanelRenderBundle,
        ): PanelIpcServer = PanelIpcServer(appDataDir, BundleSource(bundleProvider))

        internal fun isWeatherPanelCommand(cmdVal: String): Boolean =
            cmdVal.contains("genmon-weather-bin") || cmdVal.contains("weather-widget-panel")

        internal fun unavailableBundle(
            tempFontSize: Int? = null,
            deltaFontSize: Int? = null,
        ): PanelRenderBundle {
            val (tempSize, deltaSize) = resolveFontPair(tempFontSize, deltaFontSize)
            return PanelOutputFormatter.renderAll(
                PanelStatusInput(
                    tempValue = null,
                    unit = "F",
                    tempText = "--",
                    deltaValue = null,
                    deltaText = null,
                    state = PanelDisplayState.UNAVAILABLE,
                    detail = "no data",
                    age = "unknown",
                    tooltip = "Weather Widget: no data",
                    clickCmd = "#",
                    tempFontSize = tempSize,
                    deltaFontSize = deltaSize,
                ),
            )
        }

        internal fun unavailableMarkup(
            tempFontSize: Int? = null,
            deltaFontSize: Int? = null,
        ): String = unavailableBundle(tempFontSize, deltaFontSize).genmon

        internal fun missingLauncherInput(
            body: String,
            tempValue: Double? = null,
            unit: String = "F",
            tempFontSize: Int? = null,
            deltaFontSize: Int? = null,
        ): PanelStatusInput {
            val (tempSize, deltaSize) = resolveFontPair(tempFontSize, deltaFontSize)
            return PanelStatusInput(
                tempValue = tempValue,
                unit = unit,
                tempText = "$body ⚠",
                deltaValue = null,
                deltaText = null,
                state = PanelDisplayState.LAUNCHER_MISSING,
                detail = "launcher missing",
                age = "unknown",
                tooltip = "Weather Widget: app files were removed — rebuild and restart " +
                    "(scripts/buildStart-desktop.sh)",
                clickCmd = "notify-send -u critical -a 'Weather Widget' 'Weather Widget' " +
                    "'App files were removed. Rebuild and restart: scripts/buildStart-desktop.sh'",
                tempFontSize = tempSize,
                deltaFontSize = deltaSize,
            )
        }

        internal fun missingLauncherMarkup(
            body: String,
            tempFontSize: Int? = null,
            deltaFontSize: Int? = null,
        ): String = PanelOutputFormatter.renderGenmon(
            missingLauncherInput(body = body, tempFontSize = tempFontSize, deltaFontSize = deltaFontSize),
        )

        private fun resolveFontPair(tempFontSize: Int?, deltaFontSize: Int?): Pair<Int, Int> =
            if (tempFontSize != null && deltaFontSize != null) {
                tempFontSize to deltaFontSize
            } else {
                DisplayResolutionDetector.resolveGenmonFontSizes(DisplayResolutionDetector.currentScreenHeight())
            }

        /**
         * Builds the genmon Pango markup. Pure (no I/O) so the delta logic is unit-testable.
         * When [deltaText] is non-null a second smaller orange span is appended next to the
         * temperature; the click handler MUST be <txtclick> (fires on the text, not an <img>).
         */
        internal fun buildPanelMarkup(
            body: String,
            color: String,
            deltaText: String?,
            tooltip: String,
            clickCmd: String,
            tempFontSize: Int = DEFAULT_TEMP_FONT_SIZE,
            deltaFontSize: Int = DEFAULT_DELTA_FONT_SIZE,
        ): String {
            val deltaSpan = if (deltaText != null) {
                "<span font='Sans Bold $deltaFontSize' foreground='$DELTA_COLOR' line_height='0.6'> $deltaText</span>"
            } else ""
            return """
                <txt><span font='Sans Bold $tempFontSize' foreground='$color' line_height='0.6'>$body</span>$deltaSpan</txt>
                <tool>$tooltip</tool>
                <txtclick>$clickCmd</txtclick>
            """.trimIndent()
        }

        private fun findGenmonPluginId(): String? {
            try {
                val listProcess = ProcessBuilder("xfconf-query", "-c", "xfce4-panel", "-l").start()
                val reader = listProcess.inputStream.bufferedReader()
                val lines = reader.readLines()
                listProcess.waitFor()

                for (line in lines) {
                    val trimmed = line.trim()
                    if (trimmed.startsWith("/plugins/plugin-") && trimmed.endsWith("/command")) {
                        val queryProcess = ProcessBuilder("xfconf-query", "-c", "xfce4-panel", "-p", trimmed).start()
                        val valReader = queryProcess.inputStream.bufferedReader()
                        val cmdVal = valReader.readLine()?.trim() ?: ""
                        queryProcess.waitFor()

                        if (isWeatherPanelCommand(cmdVal)) {
                            val parts = trimmed.split("/")
                            if (parts.size >= 3) {
                                val pluginPart = parts[2] // "plugin-XX"
                                return pluginPart.substringAfter("plugin-")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error looking up XFCE Genmon plugin ID: $e")
            }
            return null
        }
    }
}
