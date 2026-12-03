package com.weatherwidget.desktop

import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.weatherwidget.test.category.LongDuration
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Compose UI test for SettingsWindow's cloud-cover measurement hour slider (8am–8pm) and
 * "Set to current hour" button (which may set any 0..23 hour).
 */
@Category(LongDuration::class)
class DesktopCloudCoverHourUiTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private val zone = ZoneId.systemDefault()

    private fun ms(hour: Int, minute: Int): Long =
        LocalDateTime.of(2026, 12, 3, hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `renders off-slider value label and current-hour button updates draft for daytime and nighttime`() {
        var nowMs = ms(13, 40) // 1:40 PM -> rounds to 2pm (14)
        var latestDraft = DesktopConfig(
            lat = 37.417,
            lon = -122.089,
            label = "Test",
            settings = DesktopSettings(cloudCoverHour = 22), // off-slider initial value (10pm)
        )
        composeTestRule.setContent {
            SettingsWindow(
                config = latestDraft,
                onClose = {},
                onSave = {},
                onExit = {},
                nowMsProvider = { nowMs },
                onDraftChanged = { latestDraft = it },
            )
        }
        composeTestRule.waitForIdle()

        // Initial off-slider label shows actual stored hour (10pm / 22:00), not clamped to 8pm.
        composeTestRule.onNodeWithTag("cloud_cover_hour_value")
            .assertTextEquals(formatDesktopCloudCoverHour(22))

        // Click button at 1:40 PM -> sets draft to 14 (2pm).
        composeTestRule.onNodeWithTag("cloud_cover_hour_current_btn").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assertEquals(14, latestDraft.settings.cloudCoverHour)
        composeTestRule.onNodeWithTag("cloud_cover_hour_value")
            .assertTextEquals(formatDesktopCloudCoverHour(14))

        // Click button at 11:45 PM -> sets draft to 0 (midnight), outside slider 8am..8pm.
        nowMs = ms(23, 45)
        composeTestRule.onNodeWithTag("cloud_cover_hour_current_btn").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assertEquals(0, latestDraft.settings.cloudCoverHour)
        composeTestRule.onNodeWithTag("cloud_cover_hour_value")
            .assertTextEquals(formatDesktopCloudCoverHour(0))

        // Click "Set to default (noon)" -> resets draft to 12 (noon).
        composeTestRule.onNodeWithTag("cloud_cover_hour_default_btn").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assertEquals(12, latestDraft.settings.cloudCoverHour)
        composeTestRule.onNodeWithTag("cloud_cover_hour_value")
            .assertTextEquals(formatDesktopCloudCoverHour(12))
    }
}
