package com.weatherwidget.desktop

import com.weatherwidget.data.model.DataStatus
import com.weatherwidget.test.category.ShortDuration
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * End-to-end integration test exercising the real compiled C `weather-widget-panel` helper binary
 * against a live [PanelIpcServer] listening on both `weather.sock` and `weather-panel.sock`.
 */
@Category(ShortDuration::class)
class PanelIpcSocketIntegrationTest {

    private fun panelHelperBinary(): Path {
        val prop = System.getProperty("weatherwidget.panelHelperPath")
        require(!prop.isNullOrBlank()) { "weatherwidget.panelHelperPath system property not set" }
        val bin = Path.of(prop)
        assertTrue("Compiled panel helper must exist at $bin", Files.isExecutable(bin))
        return bin
    }

    private fun runHelper(xdgDataHome: Path, vararg args: String): Pair<Int, String> {
        val pb = ProcessBuilder(listOf(panelHelperBinary().toString()) + args)
        pb.environment()["XDG_DATA_HOME"] = xdgDataHome.toAbsolutePath().toString()
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val output = proc.inputStream.bufferedReader().readText()
        assertTrue("panel helper timed out", proc.waitFor(5, TimeUnit.SECONDS))
        return proc.exitValue() to output
    }

    private fun awaitSocket(path: Path) {
        val deadline = System.currentTimeMillis() + 3_000L
        while (!Files.exists(path) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertTrue("socket did not appear at $path", Files.exists(path))
    }

    @Test
    fun `compiled helper reads all formats from live PanelIpcServer sockets and triggers show`() {
        val xdgDataHome = Files.createTempDirectory("panel-ipc-int")
        val appDir = xdgDataHome.resolve("weather-widget")
        val config = DesktopConfig(
            lat = 37.4220,
            lon = -122.0841,
            label = "Test",
            settings = DesktopSettings(useCelsius = false),
        )
        val server = PanelIpcServer.forBundles(appDir) {
            generateBundle(
                observedAtMs = System.currentTimeMillis() - 60_000L,
                currentTemp = 68.4f,
                deltaFromYesterday = -1.5f,
                dataStatus = DataStatus.Live(System.currentTimeMillis()),
                config = config,
            )
        }
        try {
            server.start()
            awaitSocket(appDir.resolve(PanelIpcServer.LEGACY_SOCKET_NAME))
            awaitSocket(appDir.resolve(PanelIpcServer.MULTI_FORMAT_SOCKET_NAME))

            // 1. Default (no args) → legacy weather.sock XFCE genmon markup
            val (genmonCode, genmonOut) = runHelper(xdgDataHome)
            assertEquals(0, genmonCode)
            assertTrue("genmon output missing temp: $genmonOut", genmonOut.contains("68.4°"))
            assertTrue("genmon output missing delta: $genmonOut", genmonOut.contains("-1.5"))
            assertTrue("genmon output missing <txtclick>: $genmonOut", genmonOut.contains("<txtclick>"))

            // 2. Waybar JSON over weather-panel.sock
            val (waybarCode, waybarOut) = runHelper(xdgDataHome, "--format", "waybar")
            assertEquals(0, waybarCode)
            val waybarJson = Json.parseToJsonElement(waybarOut).jsonObject
            assertEquals("68.4° -1.5", waybarJson["text"]?.jsonPrimitive?.content)
            assertEquals("live", waybarJson["class"]?.jsonPrimitive?.content)
            assertTrue(waybarJson["tooltip"]?.jsonPrimitive?.content.orEmpty().contains("measured"))

            // 3. Polybar markup over weather-panel.sock (--format=polybar syntax)
            val (polyCode, polyOut) = runHelper(xdgDataHome, "--format=polybar")
            assertEquals(0, polyCode)
            assertEquals("68.4° %{F${PanelIpcServer.DELTA_COLOR}}-1.5%{F-}\n", polyOut)

            // 4. Plain text over weather-panel.sock
            val (plainCode, plainOut) = runHelper(xdgDataHome, "--format", "plain")
            assertEquals(0, plainCode)
            assertEquals("68.4° -1.5\n", plainOut)

            // 5. Structured JSON over weather-panel.sock
            val (jsonCode, jsonOut) = runHelper(xdgDataHome, "--format", "json")
            assertEquals(0, jsonCode)
            val structured = Json.parseToJsonElement(jsonOut).jsonObject
            assertEquals("live", structured["status"]?.jsonPrimitive?.content)
            assertEquals(68.4, structured["temp"]?.jsonPrimitive?.doubleOrNull)
            assertEquals("F", structured["unit"]?.jsonPrimitive?.content)
            assertEquals(-1.5, structured["delta"]?.jsonPrimitive?.doubleOrNull)

            // 6. --show creates the .show trigger file inside XDG_DATA_HOME/weather-widget
            val showFile = appDir.resolve(SHOW_TRIGGER)
            Files.deleteIfExists(showFile)
            val (showCode, _) = runHelper(xdgDataHome, "--show")
            assertEquals(0, showCode)
            assertTrue(".show trigger must be created", Files.exists(showFile))
        } finally {
            server.stop()
            xdgDataHome.toFile().deleteRecursively()
        }
    }

    @Test
    fun `compiled helper emits format-valid offline fallback when daemon is not running`() {
        val xdgDataHome = Files.createTempDirectory("panel-ipc-offline")
        try {
            val (waybarCode, waybarOut) = runHelper(xdgDataHome, "--format", "waybar")
            assertEquals(0, waybarCode)
            val waybarJson = Json.parseToJsonElement(waybarOut).jsonObject
            assertEquals("--", waybarJson["text"]?.jsonPrimitive?.content)
            assertEquals("disconnected", waybarJson["class"]?.jsonPrimitive?.content)

            val (jsonCode, jsonOut) = runHelper(xdgDataHome, "--format", "json")
            assertEquals(0, jsonCode)
            val structured = Json.parseToJsonElement(jsonOut).jsonObject
            assertEquals("disconnected", structured["status"]?.jsonPrimitive?.content)

            val (polyCode, polyOut) = runHelper(xdgDataHome, "--format", "polybar")
            assertEquals(0, polyCode)
            assertEquals("%{F#888888}--%{F-}\n", polyOut)

            val (plainCode, plainOut) = runHelper(xdgDataHome, "--format", "plain")
            assertEquals(0, plainCode)
            assertEquals("--\n", plainOut)

            val (badCode, _) = runHelper(xdgDataHome, "--format", "bogus")
            assertEquals(2, badCode)
        } finally {
            xdgDataHome.toFile().deleteRecursively()
        }
    }
}
