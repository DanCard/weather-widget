package com.weatherwidget.desktop

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import java.nio.file.Files
import com.weatherwidget.test.category.LongDuration
import org.junit.Rule
import com.weatherwidget.shared.settings.Platform
import com.weatherwidget.shared.settings.SettingsSection
import org.junit.Test
import org.junit.Assert.assertTrue
import org.junit.experimental.categories.Category

/**
 * Pins the SettingsWindow refactor (Phase 3 of the desktop settings parity plan): the seven
 * section titles still render after the body was rewritten to use [com.weatherwidget.desktop.theme.SettingsCard]
 * instead of inline Text + Spacer boilerplate.
 *
 * Compose UI tests are LongDuration on :desktop (full Compose harness startup; arch/testing-strategy.md),
 * so this is bucketed accordingly. Assertions on sections below the scroll fold use
 * [assertExists] (semantics tree) rather than [assertIsDisplayed] (on-screen) so the test
 * doesn't depend on the window's pixel height vs. the form's natural length.
 */
@Category(LongDuration::class)
class SettingsWindowSectionsTest {

    /**
     * The shared catalogue's on-screen order for this platform. Android's Robolectric test reads the
     * same enum, so a section added to one screen without deciding about the other fails a test on
     * whichever side lacks it.
     */
    private val SECTION_ORDER = SettingsSection.forPlatform(Platform.DESKTOP).map { it.title }

    @get:Rule
    val composeTestRule = createComposeRule()

    private val sampleConfig = DesktopConfig(
lat = 0.0,
lon = 0.0,
label = "Test Location",
)

    @Test
    fun allSectionTitlesArePresentAsCards() {
        composeTestRule.setContent {
            SettingsWindow(
                config = sampleConfig,
                onClose = {},
                onSave = {},
                onExit = {},
            )
        }
        composeTestRule.waitForIdle()

        // Every SettingsCard title, each rendering exactly once. Titles are Android's
        // strings.xml values verbatim. "Icon gallery" lives inside "How to Use", and
        // "Diagnostics" is deliberately absent: Android has no Observations entry in Settings.
        SECTION_ORDER.forEach { title ->
            composeTestRule.onAllNodesWithText(title).assertCountEquals(1)
        }
        composeTestRule.onAllNodesWithText("Icon gallery").assertCountEquals(0)
        composeTestRule.onAllNodesWithText("Diagnostics").assertCountEquals(0)
    }

    @Test
    fun sectionOrderMatchesAndroid() {
        composeTestRule.setContent {
            SettingsWindow(
                config = sampleConfig,
                onClose = {},
                onSave = {},
                onExit = {},
            )
        }
        composeTestRule.waitForIdle()

        // positionInRoot, not boundsInRoot: boundsInRoot is clipped by the scroll viewport and
        // collapses to zero for a section below the fold, which would invert this comparison as
        // the form grows. Ordering is what's under test, not visibility.
        val order = SECTION_ORDER
        val tops = order.associateWith { title ->
            composeTestRule.onNodeWithText(title).fetchSemanticsNode().positionInRoot.y
        }

        // Pin the FULL section order to Android's activity_settings.xml. Notifications and
        // Personal Weather Stations were once swapped on both platforms together, and API Keys sat
        // under Weather Data Sources here while Android had it after Feedback; this assertion is
        // what keeps the two forms from drifting apart again.
        order.zipWithNext().forEach { (upper, lower) ->
            assertTrue(
                "\"$upper\" should precede \"$lower\", matching Android",
                tops.getValue(upper) < tops.getValue(lower),
            )
        }
    }

    @Test
    fun headerButtonsArePresentAfterRefactor() {
        composeTestRule.setContent {
            SettingsWindow(
                config = sampleConfig,
                onClose = {},
                onSave = {},
                onExit = {},
            )
        }
        composeTestRule.waitForIdle()

        // Header chrome retained through the refactor.
        composeTestRule.onNodeWithText("Settings").assertIsDisplayed()
        composeTestRule.onNodeWithText("Refresh Data").assertIsDisplayed()
        composeTestRule.onNodeWithText("View App Logs").assertIsDisplayed()
        // Footer chrome retained too.
        composeTestRule.onNodeWithText("Save").assertIsDisplayed()
        composeTestRule.onNodeWithText("Exit app").assertIsDisplayed()
    }

    @Test
    fun bodyInteriorsSurviveRefactor() {
        composeTestRule.setContent {
            SettingsWindow(
                config = sampleConfig,
                onClose = {},
                onSave = {},
                onExit = {},
            )
        }
        composeTestRule.waitForIdle()

        // Body-interior content that lived inside the now-card-wrapped sections. Use assertExists
        // for items below the scroll fold (Icon gallery onward) so the test is independent
        // of the window's pixel height vs. the form's natural length.
        composeTestRule.onNodeWithText("Use Celsius").assertExists()
        composeTestRule.onNodeWithText("Set Location…").assertExists()
        composeTestRule.onNodeWithText("Widget Location: Test Location", substring = true).assertExists()
        composeTestRule.onNodeWithText("View Icon Gallery").assertExists()
        composeTestRule.onNodeWithText("Watch Video Guide").assertExists()
        composeTestRule.onNodeWithText("Submit Bug Report").assertExists()
        // Data Usage holds only the door to the Usage stats window (its numbers moved there).
        composeTestRule.onNodeWithText("Usage stats…").assertExists()
    }

    @Test
    fun getKeyButtonsRenderForEachKeyRequiringSource() {
        // Phase 4 item 2: each keyed source gets a "Get key…" button. Verify the count matches
        // ApiKeySignupUrls.sourcesRequiringKeys (4: TOMORROW_IO, SILURIAN, WEATHER_API,
        // OPEN_WEATHER_MAP).
        composeTestRule.setContent {
            SettingsWindow(
                config = sampleConfig,
                onClose = {},
                onSave = {},
                onExit = {},
            )
        }
        composeTestRule.waitForIdle()

        composeTestRule.onAllNodesWithText("Get key…").assertCountEquals(
            com.weatherwidget.shared.util.ApiKeySignupUrls.sourcesRequiringKeys.size,
        )
    }

    @Test
    fun desktopStartupSectionTogglesAutostartAndDisplaysPanelCommand() {
        val tmp = Files.createTempDirectory("settings-autostart-ui")
        try {
            val autostartFile = tmp.resolve("autostart").resolve(DesktopAutostart.ENTRY_FILENAME)
            val autostart = DesktopAutostart(
                autostartFile = autostartFile,
                execPathProvider = { "/opt/weather-widget-desktop/bin/weather-widget-desktop" },
            )
            composeTestRule.setContent {
                SettingsWindow(
                    config = sampleConfig,
                    onClose = {},
                    onSave = {},
                    onExit = {},
                    autostart = autostart,
                )
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithText("Start on login").assertExists()
            composeTestRule.onNodeWithTag("panel_command_text").assertExists()
            composeTestRule.onNodeWithTag("copy_panel_cmd_btn").assertExists()

            val toggle = composeTestRule.onNodeWithTag("autostart_switch")
            toggle.assertIsOff()
            toggle.performScrollTo().performClick()
            composeTestRule.waitForIdle()

            toggle.assertIsOn()
            assertTrue("enabling toggle should write autostart file", Files.isRegularFile(autostartFile))

            toggle.performClick()
            composeTestRule.waitForIdle()

            toggle.assertIsOff()
            assertTrue("disabling toggle should remove autostart file", !Files.exists(autostartFile))
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun rainStartNotificationToggleArmsStoreAndInvokesPrimeCallback() {
        val tmp = Files.createTempDirectory("settings-rain-start-ui")
        try {
            val rainStore = RainStartWatchStore(tmp.resolve(RainStartWatchStore.FILE_NAME))
            var armedCallbacks = 0
            composeTestRule.setContent {
                SettingsWindow(
                    config = sampleConfig,
                    onClose = {},
                    onSave = {},
                    onExit = {},
                    rainStartWatchStore = rainStore,
                    onRainStartWatchArmed = { armedCallbacks++ },
                )
            }
            composeTestRule.waitForIdle()

            val toggle = composeTestRule.onNodeWithTag("notify_rain_start_switch")
            toggle.assertIsOff()
            toggle.performScrollTo().performClick()
            composeTestRule.waitForIdle()

            toggle.assertIsOn()
            assertTrue("enabling rain-start toggle must persist armed state", rainStore.isArmed())
            assertTrue("enabling rain-start toggle must trigger arm-time prime", armedCallbacks == 1)

            toggle.performClick()
            composeTestRule.waitForIdle()

            toggle.assertIsOff()
            assertTrue("disabling rain-start toggle must clear armed state", !rainStore.isArmed())
            assertTrue("disabling must not trigger arm-time prime", armedCallbacks == 1)
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }
}
