package com.weatherwidget.ui

import android.content.Context
import android.view.KeyEvent
import android.widget.Button
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.shared.util.WidgetKeyShortcuts
import com.weatherwidget.test.category.MediumDuration
import com.weatherwidget.widget.ViewMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@Category(MediumDuration::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidKeyShortcutsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `dispatches desktop-parity main window keys and consumes key-up to prevent focused button click`() {
        val focusedButton = Button(context)
        var mode = ViewMode.DAILY
        val actions = mutableListOf<WidgetKeyShortcuts.MainAction>()

        fun press(keyCode: Int, meta: Int = 0): Pair<Boolean, Boolean> {
            val down = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, keyCode, 0, meta)
            val up = KeyEvent(0L, 0L, KeyEvent.ACTION_UP, keyCode, 0, meta)
            val downHandled = AndroidKeyShortcuts.dispatch(
                event = down,
                currentFocus = focusedButton,
                resolveAction = { k, mod -> WidgetKeyShortcuts.resolveMain(k, mode, mod) },
                onAction = { a ->
                    actions += a
                    if (a is WidgetKeyShortcuts.MainAction.SetView) mode = a.mode
                    true
                },
            )
            val upHandled = AndroidKeyShortcuts.dispatch(
                event = up,
                currentFocus = focusedButton,
                resolveAction = { k, mod -> WidgetKeyShortcuts.resolveMain(k, mode, mod) },
                onAction = { true },
            )
            return downHandled to upHandled
        }

        // Space cycles all 4 views and consumes both DOWN and UP so focusedButton never clicks
        assertEquals(true to true, press(KeyEvent.KEYCODE_SPACE))
        assertEquals(ViewMode.TEMPERATURE, mode)
        assertEquals(true to true, press(KeyEvent.KEYCODE_SPACE))
        assertEquals(ViewMode.CLOUD_COVER, mode)
        assertEquals(true to true, press(KeyEvent.KEYCODE_SPACE))
        assertEquals(ViewMode.PRECIPITATION, mode)
        assertEquals(true to true, press(KeyEvent.KEYCODE_SPACE))
        assertEquals(ViewMode.DAILY, mode)

        // Direct view jumps t / c / r
        assertEquals(true to true, press(KeyEvent.KEYCODE_T))
        assertEquals(ViewMode.TEMPERATURE, mode)
        assertEquals(true to true, press(KeyEvent.KEYCODE_C))
        assertEquals(ViewMode.CLOUD_COVER, mode)
        assertEquals(true to true, press(KeyEvent.KEYCODE_R))
        assertEquals(ViewMode.PRECIPITATION, mode)

        // Arrows, Home, Escape
        assertEquals(true to true, press(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(true to true, press(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(true to true, press(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(true to true, press(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(true to true, press(KeyEvent.KEYCODE_MOVE_HOME))
        assertEquals(true to true, press(KeyEvent.KEYCODE_ESCAPE))

        // Ctrl+R / Alt+Left pass through unconsumed
        assertEquals(false to false, press(KeyEvent.KEYCODE_R, KeyEvent.META_CTRL_ON))
        assertEquals(false to false, press(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.META_ALT_ON))

        assertEquals(WidgetKeyShortcuts.MainAction.Pan(left = true), actions[7])
        assertEquals(WidgetKeyShortcuts.MainAction.Pan(left = false), actions[8])
        assertEquals(WidgetKeyShortcuts.MainAction.CycleSource(forward = true), actions[9])
        assertEquals(WidgetKeyShortcuts.MainAction.CycleSource(forward = false), actions[10])
        assertEquals(WidgetKeyShortcuts.MainAction.Home, actions[11])
        assertEquals(WidgetKeyShortcuts.MainAction.Close, actions[12])
    }

    @Test
    fun `skips interception when an EditText has focus and respects non-repeating keys`() {
        val editText = EditText(context)
        var fired = 0
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_T)
        val handledInEdit = AndroidKeyShortcuts.dispatch(
            event = down,
            currentFocus = editText,
            resolveAction = { k, mod -> WidgetKeyShortcuts.resolveMain(k, ViewMode.DAILY, mod) },
            onAction = { fired++; true },
        )
        assertFalse(handledInEdit)
        assertEquals(0, fired)

        // Held Space repeat (repeatCount > 0) is consumed without re-triggering view cycle
        val repeatSpace = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, 1, 0)
        val handledRepeat = AndroidKeyShortcuts.dispatch(
            event = repeatSpace,
            currentFocus = null,
            resolveAction = { k, mod -> WidgetKeyShortcuts.resolveMain(k, ViewMode.DAILY, mod) },
            allowRepeat = { it is WidgetKeyShortcuts.MainAction.Pan },
            onAction = { fired++; true },
        )
        assertTrue(handledRepeat)
        assertEquals(0, fired)
    }
}
