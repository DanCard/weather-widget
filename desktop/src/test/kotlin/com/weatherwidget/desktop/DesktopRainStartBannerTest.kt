package com.weatherwidget.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.weatherwidget.test.category.LongDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.time.ZoneId

@Category(LongDuration::class)
class DesktopRainStartBannerTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun bannerDisplaysDetectionDetailsAndClearsStoreOnDismiss() {
        val tmp = Files.createTempDirectory("rain-start-banner-ui")
        try {
            val store = RainStartBannerStore(tmp.resolve(RainStartBannerStore.FILE_NAME))
            val initial = RainStartBanner(
                title = "Rain starting",
                body = "Light rain at KNUQ",
                details = "KNUQ (3.8 km): -RA · Radar: clear",
                detectedAtMs = 1_798_664_700_000L, // 2026-12-30 13:05:00 PST
            )
            store.save(initial)
            var bannerState by mutableStateOf<RainStartBanner?>(store.load())
            var dismissClicks = 0

            composeTestRule.setContent {
                bannerState?.let { b ->
                    RainStartAlertBanner(
                        banner = b,
                        uiScale = 1f,
                        onDismiss = {
                            dismissClicks++
                            store.clear()
                            bannerState = null
                        },
                        zoneId = ZoneId.of("America/Los_Angeles"),
                    )
                }
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("rain_start_banner").assertIsDisplayed()
            composeTestRule.onNodeWithText("Rain starting · Light rain at KNUQ (1:05 PM)").assertIsDisplayed()
            composeTestRule.onNodeWithText("KNUQ (3.8 km): -RA · Radar: clear").assertIsDisplayed()

            composeTestRule.onNodeWithTag("rain_start_banner_dismiss").performClick()
            composeTestRule.waitForIdle()

            assertEquals(1, dismissClicks)
            assertNull("dismiss must delete rain-start-banner.json", store.load())
            composeTestRule.onNodeWithTag("rain_start_banner").assertDoesNotExist()
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }
}
