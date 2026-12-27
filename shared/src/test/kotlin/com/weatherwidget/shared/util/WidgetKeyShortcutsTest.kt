package com.weatherwidget.shared.util

import com.weatherwidget.test.category.ShortDuration
import com.weatherwidget.widget.ViewMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class WidgetKeyShortcutsTest {

    @Test
    fun `space cycles all four views and t c r jump directly`() {
        val cycle = mutableListOf(ViewMode.DAILY)
        var current = ViewMode.DAILY
        repeat(4) {
            val action = WidgetKeyShortcuts.resolveMain(WidgetKeyShortcuts.Key.SPACE, current)
                as WidgetKeyShortcuts.MainAction.SetView
            assertEquals("space", action.keyName)
            current = action.mode
            cycle += current
        }
        assertEquals(
            listOf(ViewMode.DAILY, ViewMode.TEMPERATURE, ViewMode.CLOUD_COVER, ViewMode.PRECIPITATION, ViewMode.DAILY),
            cycle,
        )

        assertEquals(
            WidgetKeyShortcuts.MainAction.SetView(ViewMode.TEMPERATURE, "t"),
            WidgetKeyShortcuts.resolveMain(WidgetKeyShortcuts.Key.T, ViewMode.DAILY),
        )
        assertEquals(
            WidgetKeyShortcuts.MainAction.SetView(ViewMode.CLOUD_COVER, "c"),
            WidgetKeyShortcuts.resolveMain(WidgetKeyShortcuts.Key.C, ViewMode.DAILY),
        )
        assertEquals(
            WidgetKeyShortcuts.MainAction.SetView(ViewMode.PRECIPITATION, "r"),
            WidgetKeyShortcuts.resolveMain(WidgetKeyShortcuts.Key.R, ViewMode.DAILY),
        )
    }

    @Test
    fun `main window resolves esc home arrows and suppresses modifier combos`() {
        assertEquals(
            WidgetKeyShortcuts.MainAction.Close,
            WidgetKeyShortcuts.resolveMain(WidgetKeyShortcuts.Key.ESCAPE, ViewMode.DAILY),
        )
        assertEquals(
            WidgetKeyShortcuts.MainAction.Home,
            WidgetKeyShortcuts.resolveMain(WidgetKeyShortcuts.Key.HOME, ViewMode.TEMPERATURE),
        )
        assertEquals(
            WidgetKeyShortcuts.MainAction.Pan(left = true),
            WidgetKeyShortcuts.resolveMain(WidgetKeyShortcuts.Key.LEFT, ViewMode.DAILY),
        )
        assertEquals(
            WidgetKeyShortcuts.MainAction.Pan(left = false),
            WidgetKeyShortcuts.resolveMain(WidgetKeyShortcuts.Key.RIGHT, ViewMode.DAILY),
        )
        assertEquals(
            WidgetKeyShortcuts.MainAction.CycleSource(forward = true),
            WidgetKeyShortcuts.resolveMain(WidgetKeyShortcuts.Key.DOWN, ViewMode.DAILY),
        )
        assertEquals(
            WidgetKeyShortcuts.MainAction.CycleSource(forward = false),
            WidgetKeyShortcuts.resolveMain(WidgetKeyShortcuts.Key.UP, ViewMode.DAILY),
        )
        for (k in WidgetKeyShortcuts.Key.entries) {
            assertNull("Modifier combo must not be intercepted for $k", WidgetKeyShortcuts.resolveMain(k, ViewMode.DAILY, hasModifier = true))
        }
    }

    @Test
    fun `source window resolves esc up down and optional horizontal arrows`() {
        assertEquals(
            WidgetKeyShortcuts.SourceWindowAction.Close,
            WidgetKeyShortcuts.resolveSourceWindow(WidgetKeyShortcuts.Key.ESCAPE, allowHorizontal = false),
        )
        assertEquals(
            WidgetKeyShortcuts.SourceWindowAction.CycleSource(forward = true),
            WidgetKeyShortcuts.resolveSourceWindow(WidgetKeyShortcuts.Key.DOWN, allowHorizontal = false),
        )
        assertEquals(
            WidgetKeyShortcuts.SourceWindowAction.CycleSource(forward = false),
            WidgetKeyShortcuts.resolveSourceWindow(WidgetKeyShortcuts.Key.UP, allowHorizontal = false),
        )
        assertNull(WidgetKeyShortcuts.resolveSourceWindow(WidgetKeyShortcuts.Key.LEFT, allowHorizontal = false))
        assertNull(WidgetKeyShortcuts.resolveSourceWindow(WidgetKeyShortcuts.Key.RIGHT, allowHorizontal = false))
        assertEquals(
            WidgetKeyShortcuts.SourceWindowAction.StepHorizontal(left = true),
            WidgetKeyShortcuts.resolveSourceWindow(WidgetKeyShortcuts.Key.LEFT, allowHorizontal = true),
        )
        assertEquals(
            WidgetKeyShortcuts.SourceWindowAction.StepHorizontal(left = false),
            WidgetKeyShortcuts.resolveSourceWindow(WidgetKeyShortcuts.Key.RIGHT, allowHorizontal = true),
        )
        assertNull(WidgetKeyShortcuts.resolveSourceWindow(WidgetKeyShortcuts.Key.SPACE, allowHorizontal = true))
        assertNull(WidgetKeyShortcuts.resolveSourceWindow(WidgetKeyShortcuts.Key.DOWN, allowHorizontal = true, hasModifier = true))
    }

    @Test
    fun `nextSourceIndex wraps cleanly forward and backward`() {
        assertNull(WidgetKeyShortcuts.nextSourceIndex(0, size = 0, forward = true))
        assertNull(WidgetKeyShortcuts.nextSourceIndex(0, size = 1, forward = true))
        assertEquals(1, WidgetKeyShortcuts.nextSourceIndex(0, size = 3, forward = true))
        assertEquals(0, WidgetKeyShortcuts.nextSourceIndex(2, size = 3, forward = true))
        assertEquals(2, WidgetKeyShortcuts.nextSourceIndex(0, size = 3, forward = false))
        assertEquals(1, WidgetKeyShortcuts.nextSourceIndex(2, size = 3, forward = false))
        // Out-of-range currentIndex falls back to 0 before stepping
        assertEquals(1, WidgetKeyShortcuts.nextSourceIndex(-1, size = 3, forward = true))
        assertEquals(2, WidgetKeyShortcuts.nextSourceIndex(-1, size = 3, forward = false))
    }
}
