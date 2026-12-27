package com.weatherwidget.ui

import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import com.weatherwidget.shared.util.WidgetKeyShortcuts

/**
 * Thin Android [KeyEvent] adapter over shared [WidgetKeyShortcuts]
 * (`plans/261227-android-keyboard-shortcuts.md`).
 *
 * Ignores modifier combinations (`Ctrl`/`Alt`/`Meta`) and skips interception whenever an [EditText]
 * has focus so text entry and OS/window-manager shortcuts are never swallowed.
 */
internal object AndroidKeyShortcuts {

    fun toSharedKey(keyCode: Int): WidgetKeyShortcuts.Key? = when (keyCode) {
        KeyEvent.KEYCODE_ESCAPE -> WidgetKeyShortcuts.Key.ESCAPE
        KeyEvent.KEYCODE_SPACE -> WidgetKeyShortcuts.Key.SPACE
        KeyEvent.KEYCODE_T -> WidgetKeyShortcuts.Key.T
        KeyEvent.KEYCODE_C -> WidgetKeyShortcuts.Key.C
        KeyEvent.KEYCODE_R -> WidgetKeyShortcuts.Key.R
        KeyEvent.KEYCODE_MOVE_HOME -> WidgetKeyShortcuts.Key.HOME
        KeyEvent.KEYCODE_DPAD_LEFT -> WidgetKeyShortcuts.Key.LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> WidgetKeyShortcuts.Key.RIGHT
        KeyEvent.KEYCODE_DPAD_UP -> WidgetKeyShortcuts.Key.UP
        KeyEvent.KEYCODE_DPAD_DOWN -> WidgetKeyShortcuts.Key.DOWN
        else -> null
    }

    fun hasDisqualifyingModifier(event: KeyEvent): Boolean =
        event.isCtrlPressed || event.isAltPressed || event.isMetaPressed

    fun isTextInputFocused(currentFocus: View?): Boolean = currentFocus is EditText

    /**
     * Dispatches [event] against [resolveAction]. When an action matches:
     * - on [KeyEvent.ACTION_DOWN] (`repeatCount == 0` for non-repeating actions, or any press for
     *   panning/cycling) executes [onAction] and returns `true`;
     * - on [KeyEvent.ACTION_UP] also returns `true` so a focused header button never treats the
     *   release half of `Space` or D-pad navigation as a click.
     */
    inline fun <A : Any> dispatch(
        event: KeyEvent,
        currentFocus: View?,
        resolveAction: (WidgetKeyShortcuts.Key?, Boolean) -> A?,
        allowRepeat: (A) -> Boolean = { false },
        onAction: (A) -> Boolean,
    ): Boolean {
        if (isTextInputFocused(currentFocus)) return false
        val key = toSharedKey(event.keyCode) ?: return false
        val action = resolveAction(key, hasDisqualifyingModifier(event)) ?: return false
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount > 0 && !allowRepeat(action)) true else onAction(action)
            }
            KeyEvent.ACTION_UP -> true
            else -> false
        }
    }
}
