package com.weatherwidget.shared.util

import com.weatherwidget.widget.ViewMode

/**
 * Shared hardware-keyboard shortcut routing for both desktop windows (`DesktopWindowHosts`) and
 * Android activities (`FullscreenWidgetActivity`, `ForecastComparisonActivity`,
 * `CurrentObservationsActivity`; `plans/261227-android-keyboard-shortcuts.md`).
 *
 * Platform adapters translate native key events (Compose `Key` or Android `KeyEvent`) into [Key],
 * pass modifier state via [hasModifier], and execute the returned action.
 */
object WidgetKeyShortcuts {

    enum class Key {
        ESCAPE,
        SPACE,
        T,
        C,
        R,
        HOME,
        LEFT,
        RIGHT,
        UP,
        DOWN,
    }

    sealed class MainAction {
        data object Close : MainAction()
        data class Pan(val left: Boolean) : MainAction()
        data class CycleSource(val forward: Boolean) : MainAction()
        data class SetView(val mode: ViewMode, val keyName: String) : MainAction()
        data object Home : MainAction()
    }

    sealed class SourceWindowAction {
        data object Close : SourceWindowAction()
        data class CycleSource(val forward: Boolean) : SourceWindowAction()
        data class StepHorizontal(val left: Boolean) : SourceWindowAction()
    }

    /**
     * Resolves a key press in the main weather view (desktop popup or Android fullscreen).
     * Modifier combos (`Ctrl`, `Alt`, `Meta`) return null so OS/window-manager shortcuts pass through.
     */
    fun resolveMain(
        key: Key?,
        currentView: ViewMode,
        hasModifier: Boolean = false,
    ): MainAction? {
        if (key == null || hasModifier) return null
        return when (key) {
            Key.ESCAPE -> MainAction.Close
            Key.SPACE -> MainAction.SetView(GraphSelector.nextWithDaily(currentView), "space")
            Key.T -> GraphSelector.forKey('t')?.let { MainAction.SetView(it, "t") }
            Key.C -> GraphSelector.forKey('c')?.let { MainAction.SetView(it, "c") }
            Key.R -> GraphSelector.forKey('r')?.let { MainAction.SetView(it, "r") }
            Key.HOME -> MainAction.Home
            Key.LEFT -> MainAction.Pan(left = true)
            Key.RIGHT -> MainAction.Pan(left = false)
            Key.DOWN -> MainAction.CycleSource(forward = true)
            Key.UP -> MainAction.CycleSource(forward = false)
        }
    }

    /**
     * Resolves a key press in a source-switching detail screen (Forecast Comparison or Current
     * Observations). [allowHorizontal] is true when left/right step days (Forecast Comparison) and
     * false when horizontal arrows have no binding (Current Observations).
     */
    fun resolveSourceWindow(
        key: Key?,
        allowHorizontal: Boolean,
        hasModifier: Boolean = false,
    ): SourceWindowAction? {
        if (key == null || hasModifier) return null
        return when (key) {
            Key.ESCAPE -> SourceWindowAction.Close
            Key.DOWN -> SourceWindowAction.CycleSource(forward = true)
            Key.UP -> SourceWindowAction.CycleSource(forward = false)
            Key.LEFT -> if (allowHorizontal) SourceWindowAction.StepHorizontal(left = true) else null
            Key.RIGHT -> if (allowHorizontal) SourceWindowAction.StepHorizontal(left = false) else null
            else -> null
        }
    }

    /**
     * Next index when cycling through [size] visible sources forward (`↓`) or backward (`↑`),
     * wrapping around at both ends. Returns null when fewer than 2 sources exist.
     */
    fun nextSourceIndex(currentIndex: Int, size: Int, forward: Boolean): Int? {
        if (size <= 1) return null
        val cur = if (currentIndex in 0 until size) currentIndex else 0
        val step = if (forward) 1 else -1
        return (cur + step + size) % size
    }

    /** Logs a `VIEW_KEY` view-switch transition from one shared callsite across Android and desktop. */
    fun logViewSwitch(tag: String, keyName: String, from: ViewMode, to: ViewMode) {
        Log.d(tag, "VIEW_KEY $keyName $from -> $to")
    }

    /** Logs a `VIEW_KEY home` shortcut from one shared callsite across Android and desktop. */
    fun logHomeKey(tag: String, viewMode: ViewMode, dateOffset: Int, sourceId: String) {
        Log.d(tag, "VIEW_KEY home $viewMode dateOffset=$dateOffset source=$sourceId")
    }
}
