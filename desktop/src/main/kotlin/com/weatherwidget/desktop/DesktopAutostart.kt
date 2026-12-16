package com.weatherwidget.desktop

import com.weatherwidget.shared.util.Log
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Manages the Linux XDG autostart desktop entry (`~/.config/autostart/weather-widget-desktop.desktop`)
 * for the Settings → Desktop & Startup "Start on login" toggle.
 */
internal class DesktopAutostart(
    private val autostartFile: Path,
    private val execPathProvider: () -> String?,
) {
    data class State(
        val enabled: Boolean,
        val canEnable: Boolean,
        val existingExec: String?,
        val filePath: Path,
    )

    fun readState(): State {
        val canEnable = !execPathProvider().isNullOrBlank()
        if (!Files.isRegularFile(autostartFile)) {
            return State(enabled = false, canEnable = canEnable, existingExec = null, filePath = autostartFile)
        }
        val lines = runCatching { Files.readAllLines(autostartFile, StandardCharsets.UTF_8) }
            .onFailure { Log.w(TAG, "Failed to read autostart entry $autostartFile: $it") }
            .getOrDefault(emptyList())

        var hidden = false
        var gnomeEnabled = true
        var execLine: String? = null
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            when (key) {
                "Hidden" -> hidden = value.equals("true", ignoreCase = true)
                "X-GNOME-Autostart-enabled" -> gnomeEnabled = !value.equals("false", ignoreCase = true)
                "Exec" -> execLine = value
            }
        }
        val enabled = !hidden && gnomeEnabled && !execLine.isNullOrBlank()
        return State(
            enabled = enabled,
            canEnable = canEnable,
            existingExec = execLine,
            filePath = autostartFile,
        )
    }

    fun setEnabled(enable: Boolean): Result<State> = runCatching {
        if (!enable) {
            Files.deleteIfExists(autostartFile)
            Log.i(TAG, "Disabled login autostart (removed $autostartFile)")
            return@runCatching readState()
        }
        val execPath = execPathProvider()?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException(
                "Autostart is available when running the installed app (.deb, AppImage, or distributable).",
            )
        autostartFile.parent?.let { Files.createDirectories(it) }
        val content = buildDesktopEntry(execPath)
        Files.writeString(autostartFile, content, StandardCharsets.UTF_8)
        Log.i(TAG, "Enabled login autostart ($autostartFile -> $execPath)")
        readState()
    }.onFailure { e ->
        Log.e(TAG, "Failed to update login autostart ($enable): ${e.message}", e)
    }

    companion object {
        private const val TAG = "DesktopAutostart"
        const val ENTRY_FILENAME = "weather-widget-desktop.desktop"

        fun default(): DesktopAutostart = DesktopAutostart(
            autostartFile = defaultAutostartFile(),
            execPathProvider = ::defaultExecPath,
        )

        fun defaultAutostartFile(
            xdgConfigHome: String? = System.getenv("XDG_CONFIG_HOME"),
            home: String? = System.getProperty("user.home"),
        ): Path {
            val configDir = if (!xdgConfigHome.isNullOrBlank()) {
                Path.of(xdgConfigHome)
            } else {
                Path.of(home ?: ".", ".config")
            }
            return configDir.resolve("autostart").resolve(ENTRY_FILENAME)
        }

        /**
         * Resolves the executable path to write into `Exec=`. Prefers `$APPIMAGE` (so an AppImage
         * doesn't record its ephemeral `/tmp/.mount_*` path), then `jpackage.app-path` (`.deb` or
         * repo-local distributable). Returns null when running unpackaged via `./gradlew :desktop:run`.
         */
        fun defaultExecPath(
            appImageEnv: String? = System.getenv("APPIMAGE"),
            jpackageAppPath: String? = System.getProperty("jpackage.app-path"),
        ): String? {
            if (!appImageEnv.isNullOrBlank() && Files.isRegularFile(Path.of(appImageEnv))) {
                return appImageEnv
            }
            if (!jpackageAppPath.isNullOrBlank() && Files.isRegularFile(Path.of(jpackageAppPath))) {
                return jpackageAppPath
            }
            return null
        }

        /**
         * Returns the cleanest command users should paste into their panel config: bare
         * `weather-widget-panel` when installed on `$PATH` (via `.deb`), otherwise the bundled
         * resource path beside the running distributable if present.
         */
        fun resolvePanelHelperCommand(
            jpackageAppPath: String? = System.getProperty("jpackage.app-path"),
            usrBinPanel: Path = Path.of("/usr/bin/weather-widget-panel"),
        ): String {
            if (Files.exists(usrBinPanel)) return "weather-widget-panel"
            if (!jpackageAppPath.isNullOrBlank()) {
                val bundled = Path.of(jpackageAppPath).parent?.parent
                    ?.resolve("lib/app/resources/weather-widget-panel")
                if (bundled != null && Files.isRegularFile(bundled)) {
                    return bundled.normalize().toString()
                }
            }
            return "weather-widget-panel"
        }

        internal fun buildDesktopEntry(execPath: String): String = buildString {
            appendLine("[Desktop Entry]")
            appendLine("Type=Application")
            appendLine("Name=Weather Widget")
            appendLine("Comment=Tray temperature + forecast accuracy")
            appendLine("Exec=${formatDesktopExec(execPath)}")
            appendLine("Icon=$LINUX_WM_CLASS")
            appendLine("X-GNOME-Autostart-enabled=true")
        }

        /**
         * Formats a single executable path for a `.desktop` `Exec=` key per the freedesktop
         * Desktop Entry Specification (quoting if whitespace or reserved characters appear, and
         * escaping `%` as `%%`).
         */
        internal fun formatDesktopExec(path: String): String {
            val escapedPercent = path.replace("%", "%%")
            val needsQuoting = escapedPercent.any { ch ->
                ch.isWhitespace() || ch in setOf('"', '\'', '\\', '>', '<', '~', '|', '&', ';', '$', '*', '?', '#', '(', ')', '`')
            }
            if (!needsQuoting) return escapedPercent
            val inner = buildString(escapedPercent.length + 4) {
                for (ch in escapedPercent) {
                    when (ch) {
                        '\\', '"', '$', '`' -> {
                            append('\\')
                            append(ch)
                        }
                        else -> append(ch)
                    }
                }
            }
            return "\"$inner\""
        }
    }
}
