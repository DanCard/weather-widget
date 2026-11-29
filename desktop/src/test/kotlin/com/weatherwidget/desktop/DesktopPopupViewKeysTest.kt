package com.weatherwidget.desktop

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.widget.ViewMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * Space in the main popup cycles daily → temperature → cloud → rain → daily (user, 2026-11-29;
 * `plans/261129-desktop-space-key-cycles-views.md`). Real Compose key dispatch through
 * [handlePopupPreviewKeyEvent] and [com.weatherwidget.shared.util.GraphSelector.nextWithDaily], with a
 * focused clickable standing in for a header button: Space must change the view, never click it.
 */
@Category(LongDuration::class)
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class DesktopPopupViewKeysTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `space cycles all four views and never clicks the focused header button`() {
        var config = DesktopConfig(lat = 37.417, lon = -122.089, label = "Mountain View", viewMode = ViewMode.DAILY)
        var buttonClicks = 0
        val focus = FocusRequester()

        composeTestRule.setContent {
            var state by remember { mutableStateOf(config) }
            Box(
                Modifier.onPreviewKeyEvent { event ->
                    handlePopupPreviewKeyEvent(event.key, event.type, state) { state = it; config = it }
                },
            ) {
                Box(
                    Modifier.size(40.dp).testTag("button").focusRequester(focus)
                        .clickable { buttonClicks++ },
                ) { Text(state.viewMode.name) }
            }
        }
        composeTestRule.runOnIdle { focus.requestFocus() }
        composeTestRule.onNodeWithTag("button").assertIsFocused()

        val seen = mutableListOf(config.viewMode)
        repeat(4) {
            composeTestRule.onNodeWithTag("button").performKeyInput { pressKey(Key.Spacebar) }
            composeTestRule.waitForIdle()
            seen += config.viewMode
        }
        println("DesktopPopupViewKeysTest views=$seen buttonClicks=$buttonClicks")

        assertEquals(
            listOf(ViewMode.DAILY, ViewMode.TEMPERATURE, ViewMode.CLOUD_COVER, ViewMode.PRECIPITATION, ViewMode.DAILY),
            seen,
        )
        assertEquals(0, buttonClicks)
    }

    @Test
    fun `t c r jump straight to temperature cloud and rain`() {
        var config = DesktopConfig(lat = 37.417, lon = -122.089, label = "Mountain View", viewMode = ViewMode.DAILY)
        var buttonClicks = 0
        val focus = FocusRequester()
        composeTestRule.setContent {
            var state by remember { mutableStateOf(config) }
            Box(
                Modifier.onPreviewKeyEvent { event ->
                    handlePopupPreviewKeyEvent(event.key, event.type, state) { state = it; config = it }
                },
            ) {
                Box(Modifier.size(40.dp).testTag("button").focusRequester(focus).clickable { buttonClicks++ })
            }
        }
        composeTestRule.runOnIdle { focus.requestFocus() }

        val seen = mutableListOf<ViewMode>()
        listOf(Key.R, Key.T, Key.C, Key.C, Key.R).forEach { key ->
            composeTestRule.onNodeWithTag("button").performKeyInput { pressKey(key) }
            composeTestRule.waitForIdle()
            seen += config.viewMode
        }
        println("DesktopPopupViewKeysTest letters views=$seen")
        assertEquals(
            listOf(ViewMode.PRECIPITATION, ViewMode.TEMPERATURE, ViewMode.CLOUD_COVER, ViewMode.CLOUD_COVER, ViewMode.PRECIPITATION),
            seen,
        )
        assertEquals(0, buttonClicks)
    }

    /** Control: why Space is taken in preview — without it, a focused header button eats Space as a click. */
    @Test
    fun `without the preview handler a focused button takes space as a click`() {
        var buttonClicks = 0
        val focus = FocusRequester()
        composeTestRule.setContent {
            Box(Modifier.size(40.dp).testTag("button").focusRequester(focus).clickable { buttonClicks++ })
        }
        composeTestRule.runOnIdle { focus.requestFocus() }
        composeTestRule.onNodeWithTag("button").performKeyInput { pressKey(Key.Spacebar) }
        composeTestRule.waitForIdle()
        println("DesktopPopupViewKeysTest control buttonClicks=$buttonClicks")
        assertEquals(1, buttonClicks)
    }
}
