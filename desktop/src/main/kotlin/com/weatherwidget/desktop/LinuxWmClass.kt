package com.weatherwidget.desktop

import com.weatherwidget.shared.util.Log
import java.awt.GraphicsEnvironment
import java.awt.Toolkit

private const val TAG = "LinuxWmClass"

/**
 * The X11 `WM_CLASS` every UI window carries. AWT otherwise derives it from the main class
 * (`com-weatherwidget-desktop-MainKt`), which no `.desktop` entry matches, so panels can't tie the
 * windows to the app. Matches the jpackage package name and the autostart entry's basename/`Icon=`.
 */
internal const val LINUX_WM_CLASS = "weather-widget-desktop"

/**
 * JVM option that lets [applyLinuxWmClass] write XToolkit's private field. Every launch path of the UI
 * process passes it: the packaged launcher (compose `jvmArgs`), `:desktop:run`/`runUi`, and the
 * daemon's dev-mode `java -cp` spawn in [launchUiProcess].
 */
internal const val AWT_X11_ADD_OPENS = "--add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED"

/**
 * Sets [LINUX_WM_CLASS] on AWT's X11 toolkit before any window exists. AWT has no public API for
 * this; `XToolkit.awtAppClassName` is read when each window's peer is created. Best effort: a
 * non-X11 toolkit is left alone, and a missing `--add-opens` is logged, not fatal.
 */
internal fun applyLinuxWmClass() {
    if (GraphicsEnvironment.isHeadless()) return
    val toolkit = Toolkit.getDefaultToolkit()
    if (toolkit.javaClass.name != "sun.awt.X11.XToolkit") return
    runCatching {
        val field = toolkit.javaClass.getDeclaredField("awtAppClassName")
        field.isAccessible = true
        field.set(null, LINUX_WM_CLASS)
    }.onSuccess {
        Log.i(TAG, "WM_CLASS set to $LINUX_WM_CLASS")
    }.onFailure { e ->
        Log.w(TAG, "Could not set WM_CLASS (needs $AWT_X11_ADD_OPENS): $e")
    }
}
