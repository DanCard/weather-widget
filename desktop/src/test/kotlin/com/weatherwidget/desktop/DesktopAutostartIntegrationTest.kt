package com.weatherwidget.desktop

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files

/**
 * Integration tests for [DesktopAutostart] against a real temporary XDG autostart directory.
 */
@Category(ShortDuration::class)
class DesktopAutostartIntegrationTest {

    @Test
    fun `enable writes valid desktop entry and disable removes it`() {
        val tmp = Files.createTempDirectory("autostart-test")
        try {
            val autostartFile = tmp.resolve("autostart").resolve(DesktopAutostart.ENTRY_FILENAME)
            val fakeBin = "/opt/weather-widget-desktop/bin/weather-widget-desktop"
            val manager = DesktopAutostart(autostartFile = autostartFile, execPathProvider = { fakeBin })

            val initial = manager.readState()
            assertFalse(initial.enabled)
            assertTrue(initial.canEnable)
            assertNull(initial.existingExec)

            val enabled = manager.setEnabled(true).getOrThrow()
            assertTrue(enabled.enabled)
            assertEquals(fakeBin, enabled.existingExec)
            assertTrue(Files.isRegularFile(autostartFile))

            val contents = Files.readString(autostartFile)
            assertTrue(contents.contains("[Desktop Entry]"))
            assertTrue(contents.contains("Exec=$fakeBin"))
            assertTrue(contents.contains("Icon=$LINUX_WM_CLASS"))
            assertTrue(contents.contains("X-GNOME-Autostart-enabled=true"))

            val disabled = manager.setEnabled(false).getOrThrow()
            assertFalse(disabled.enabled)
            assertFalse(Files.exists(autostartFile))
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun `Hidden=true and X-GNOME-Autostart-enabled=false are treated as disabled`() {
        val tmp = Files.createTempDirectory("autostart-flags")
        try {
            val autostartFile = tmp.resolve(DesktopAutostart.ENTRY_FILENAME)
            val manager = DesktopAutostart(autostartFile = autostartFile, execPathProvider = { "/opt/app" })

            Files.writeString(
                autostartFile,
                """
                [Desktop Entry]
                Type=Application
                Name=Weather Widget
                Exec=/opt/app
                Hidden=true
                """.trimIndent(),
            )
            assertFalse("Hidden=true must read as disabled", manager.readState().enabled)

            Files.writeString(
                autostartFile,
                """
                [Desktop Entry]
                Type=Application
                Name=Weather Widget
                Exec=/opt/app
                X-GNOME-Autostart-enabled=false
                """.trimIndent(),
            )
            assertFalse("X-GNOME-Autostart-enabled=false must read as disabled", manager.readState().enabled)
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun `enable fails cleanly when no packaged executable is available`() {
        val tmp = Files.createTempDirectory("autostart-unpackaged")
        try {
            val autostartFile = tmp.resolve(DesktopAutostart.ENTRY_FILENAME)
            val manager = DesktopAutostart(autostartFile = autostartFile, execPathProvider = { null })

            assertFalse(manager.readState().canEnable)
            val result = manager.setEnabled(true)
            assertTrue(result.isFailure)
            assertFalse(Files.exists(autostartFile))
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun `formatDesktopExec quotes whitespace and escapes percent and quotes`() {
        assertEquals(
            "/opt/weather-widget-desktop/bin/weather-widget-desktop",
            DesktopAutostart.formatDesktopExec("/opt/weather-widget-desktop/bin/weather-widget-desktop"),
        )
        assertEquals(
            "\"/home/user/My Apps/weather-widget\"",
            DesktopAutostart.formatDesktopExec("/home/user/My Apps/weather-widget"),
        )
        assertEquals(
            "\"/tmp/100%% \\\"quoted\\\"\"",
            DesktopAutostart.formatDesktopExec("/tmp/100% \"quoted\""),
        )
    }

    @Test
    fun `defaultExecPath prefers APPIMAGE over jpackage app-path`() {
        val tmp = Files.createTempDirectory("autostart-exec")
        try {
            val appImage = Files.createFile(tmp.resolve("WeatherWidget.AppImage"))
            val jpkg = Files.createFile(tmp.resolve("weather-widget-desktop"))
            assertEquals(
                appImage.toString(),
                DesktopAutostart.defaultExecPath(appImageEnv = appImage.toString(), jpackageAppPath = jpkg.toString()),
            )
            assertEquals(
                jpkg.toString(),
                DesktopAutostart.defaultExecPath(appImageEnv = null, jpackageAppPath = jpkg.toString()),
            )
            assertNull(DesktopAutostart.defaultExecPath(appImageEnv = null, jpackageAppPath = null))
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun `resolvePanelHelperCommand prefers usr bin then bundled distributable helper`() {
        val tmp = Files.createTempDirectory("panel-resolve")
        try {
            val missingUsrBin = tmp.resolve("no-usr-bin")
            val appRoot = tmp.resolve("app")
            val appBin = appRoot.resolve("bin/weather-widget-desktop")
            val bundledPanel = appRoot.resolve("lib/app/resources/weather-widget-panel")
            Files.createDirectories(appBin.parent)
            Files.createDirectories(bundledPanel.parent)
            Files.createFile(appBin)
            Files.createFile(bundledPanel)

            assertEquals(
                bundledPanel.normalize().toString(),
                DesktopAutostart.resolvePanelHelperCommand(
                    jpackageAppPath = appBin.toString(),
                    usrBinPanel = missingUsrBin,
                ),
            )

            val presentUsrBin = Files.createFile(tmp.resolve("weather-widget-panel"))
            assertEquals(
                "weather-widget-panel",
                DesktopAutostart.resolvePanelHelperCommand(
                    jpackageAppPath = appBin.toString(),
                    usrBinPanel = presentUsrBin,
                ),
            )
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }
}
