package com.weatherwidget.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.unit.dp
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.DataStatus
import com.weatherwidget.data.model.ForecastSnapshot
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.data.model.ResolvedView
import com.weatherwidget.test.category.LongDuration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * Integrated test verifying the desktop header layout inside [WidgetPopup] across scaled window
 * dimensions:
 * 1. The daily date remains visible at scaled window sizes (preventing regression where a double-counted
 *    gap in rightCluster forced HeaderFit to drop the date).
 * 2. The source API label is centered symmetrically between the date and the gear icon.
 * 3. The source API label maintains identical horizontal coordinates across Daily and Hourly views (no jumping).
 */
@Category(LongDuration::class)
class DesktopHeaderDateIntegrationTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    // Dimensions reported by the user's desktop environment: 812dp x 701dp (uiScale ~ 2.19)
    private val windowWidth = 812.dp
    private val windowHeight = 701.dp

    private fun sampleForecast(): ForecastSnapshot {
        val zone = ZoneId.systemDefault()
        val hourStart = LocalDateTime.now().truncatedTo(ChronoUnit.HOURS)
        val hourly = (0..9).map { h ->
            HourlyForecast(
                dateTime = hourStart.plusHours(h.toLong()).atZone(zone).toInstant().toEpochMilli(),
                temperature = 71f,
                condition = "Cloudy",
                precipProbability = 0,
            )
        }
        val today = LocalDate.now()
        return ForecastSnapshot(
            sourceId = "NWS",
            raw = RawFetch(
                daily = listOf(
                    DailyForecast(today.toString(), 75f, 55f, "Cloudy", precipProbability = 0),
                    DailyForecast(today.plusDays(1).toString(), 78f, 58f, "Cloudy", precipProbability = 0),
                ),
                hourly = hourly,
            ),
            resolved = ResolvedView(currentTemp = 71f, currentCondition = "Cloudy", deltaFromYesterday = 2.2f),
        )
    }

    private val baseConfig = DesktopConfig(
        lat = 37.4166,
        lon = -122.0888,
        label = "Mountain View",
        settings = DesktopSettings(
            weatherSource = "NWS",
            visibleSources = listOf("NWS", "OPEN_METEO", "GOOGLE_WEATHER"),
            useCelsius = false,
        ),
        viewMode = ViewMode.DAILY,
    )

    private fun renderPopup(config: DesktopConfig) {
        composeTestRule.setContent {
            Box(Modifier.requiredSize(windowWidth, windowHeight)) {
                WidgetPopup(
                    config = config,
                    forecast = sampleForecast(),
                    dataStatus = DataStatus.Live(System.currentTimeMillis()),
                    resolvedCurrentTemp = 71f,
                    resolvedDeltaFromYesterday = 2.2f,
                    onUpdateLocation = {},
                    onUpdateConfig = {},
                    onOpenSettings = {},
                    onOpenCurrentObservations = {},
                    onOpenComparison = {},
                )
            }
        }
        composeTestRule.waitForIdle()
    }

    @Test
    fun dailyDateIsVisibleLeftOfButtonsAndSourceLabelSitsBesideGear() {
        renderPopup(baseConfig.copy(viewMode = ViewMode.DAILY))

        // 1. Date must be present and displayed
        val dateNode = composeTestRule.onAllNodesWithTag("header_date", useUnmergedTree = true)
            .fetchSemanticsNodes().singleOrNull()
        assertTrue("Daily header date must be visible in 812x701 window", dateNode != null)
        val dateBounds = dateNode!!.boundsInRoot

        // 2. Source API label and gear icon sit at the right edge
        val sourceBounds = composeTestRule.onAllNodesWithTag("header_source_label", useUnmergedTree = true)
            .fetchSemanticsNodes().single().boundsInRoot
        val gearBounds = composeTestRule.onAllNodesWithContentDescription("Settings", useUnmergedTree = true)
            .fetchSemanticsNodes().single().boundsInRoot
        val historyBounds = composeTestRule.onAllNodesWithTag("open_forecast_comparison_daily_icon", useUnmergedTree = true)
            .fetchSemanticsNodes().single().boundsInRoot

        assertTrue("Date ($dateBounds) sits left of buttons ($historyBounds)", dateBounds.right < historyBounds.left)
        assertTrue("Buttons ($historyBounds) sit left of source label ($sourceBounds)", historyBounds.right < sourceBounds.left)
        assertTrue("Source label ($sourceBounds) sits left of gear ($gearBounds)", sourceBounds.right < gearBounds.left)
    }

    @Test
    fun sourceLabelMaintainsHorizontalPositionWhenSwitchingToHourly() {
        // Daily
        renderPopup(baseConfig.copy(viewMode = ViewMode.DAILY))
        val dailySourceBounds = composeTestRule.onAllNodesWithTag("header_source_label", useUnmergedTree = true)
            .fetchSemanticsNodes().single().boundsInRoot

        // Hourly
        renderPopup(baseConfig.copy(viewMode = ViewMode.TEMPERATURE))
        val hourlySourceBounds = composeTestRule.onAllNodesWithTag("header_source_label", useUnmergedTree = true)
            .fetchSemanticsNodes().single().boundsInRoot

        assertEquals(
            "Source label must maintain identical horizontal position across Daily and Hourly views (no jump)",
            dailySourceBounds.left,
            hourlySourceBounds.left,
            1.5f,
        )
    }

    /**
     * The daily header prints today's date whatever the saved hourly pan. With `hourlyOffset = 27` it
     * printed tomorrow ("Thu 22" on Wed 21) because the date came from the hourly target hour.
     */
    @Test
    fun dailyDateIsTodayWhenTheHourlyViewIsPannedIntoTomorrow() {
        val formatter = java.time.format.DateTimeFormatter.ofPattern("EEE d", java.util.Locale.getDefault())
        val before = LocalDate.now().format(formatter)
        renderPopup(baseConfig.copy(viewMode = ViewMode.DAILY, hourlyOffset = 27))
        val after = LocalDate.now().format(formatter)

        val shown = composeTestRule.onAllNodesWithTag("header_date", useUnmergedTree = true)
            .fetchSemanticsNodes().single()
            .config[androidx.compose.ui.semantics.SemanticsProperties.Text].single().text
        println("DesktopHeaderDate: shown=$shown today=$before")
        // Two readings of today so a run across midnight cannot fail.
        assertTrue("daily header shows '$shown', today is '$before'", shown == before || shown == after)
    }

    @Test
    fun dailyDateRemainsVisibleWhenWindowIsMadeTaller() {
        // Taller window where uiScale grows to ~2.28 while width is 778dp
        composeTestRule.setContent {
            Box(Modifier.requiredSize(778.dp, 730.dp)) {
                WidgetPopup(
                    config = baseConfig.copy(viewMode = ViewMode.DAILY),
                    forecast = sampleForecast(),
                    dataStatus = DataStatus.Live(System.currentTimeMillis()),
                    resolvedCurrentTemp = 71f,
                    resolvedDeltaFromYesterday = 2.2f,
                    onUpdateLocation = {},
                    onUpdateConfig = {},
                    onOpenSettings = {},
                    onOpenCurrentObservations = {},
                    onOpenComparison = {},
                )
            }
        }
        composeTestRule.waitForIdle()

        val dateNode = composeTestRule.onAllNodesWithTag("header_date", useUnmergedTree = true)
            .fetchSemanticsNodes().singleOrNull()
        assertTrue("Daily header date must remain visible on tall 778x730 window (uiScale ~ 2.28)", dateNode != null)
    }

    @Test
    fun dailyDateRemainsVisibleOnTheUsersSquareWindow() {
        // 802×785 (uiScale ~ 2.45), 2026-10-26: reserving the widest temperature, delta and rain %
        // for the button line pushed the date out here.
        composeTestRule.setContent {
            Box(Modifier.requiredSize(802.dp, 785.dp)) {
                WidgetPopup(
                    config = baseConfig.copy(viewMode = ViewMode.DAILY),
                    forecast = sampleForecast(),
                    dataStatus = DataStatus.Live(System.currentTimeMillis()),
                    resolvedCurrentTemp = 71f,
                    resolvedDeltaFromYesterday = 2.2f,
                    onUpdateLocation = {},
                    onUpdateConfig = {},
                    onOpenSettings = {},
                    onOpenCurrentObservations = {},
                    onOpenComparison = {},
                )
            }
        }
        composeTestRule.waitForIdle()

        val dateNode = composeTestRule.onAllNodesWithTag("header_date", useUnmergedTree = true)
            .fetchSemanticsNodes().singleOrNull()
        assertTrue("Daily header date must remain visible on the 802x785 window (uiScale ~ 2.45)", dateNode != null)
    }

    @Test
    fun hourlyViewsShowDateLeftOfButtonsAndKeepBareSourceLabelPinnedWhenPanned() {
        renderPopup(baseConfig.copy(viewMode = ViewMode.DAILY))
        val dailySourceBounds = composeTestRule.onAllNodesWithTag("header_source_label", useUnmergedTree = true)
            .fetchSemanticsNodes().single().boundsInRoot
        val dailyHistoryRight = composeTestRule.onAllNodesWithTag("open_forecast_comparison_daily_icon", useUnmergedTree = true)
            .fetchSemanticsNodes().single().boundsInRoot.right

        val pannedHours = 24
        val expectedTomorrow = com.weatherwidget.shared.util.HeaderFormatter.formatHeaderDate(
            LocalDateTime.now().plusHours(pannedHours.toLong()).toLocalDate(),
        )
        for (mode in listOf(ViewMode.TEMPERATURE, ViewMode.CLOUD_COVER, ViewMode.PRECIPITATION)) {
            renderPopup(baseConfig.copy(viewMode = mode, hourlyOffset = pannedHours))

            val sourceNode = composeTestRule.onAllNodesWithTag("header_source_label", useUnmergedTree = true)
                .fetchSemanticsNodes().single()
            val sourceText = sourceNode.config[androidx.compose.ui.semantics.SemanticsProperties.Text].single().text
            assertEquals("$mode source label must be bare NWS", "NWS", sourceText)
            assertEquals("$mode source label stays pinned to daily x", dailySourceBounds.left, sourceNode.boundsInRoot.left, 1.5f)

            val dateNode = composeTestRule.onAllNodesWithTag("header_date", useUnmergedTree = true)
                .fetchSemanticsNodes().singleOrNull()
            assertTrue("$mode panned header date must be visible", dateNode != null)
            val dateText = dateNode!!.config[androidx.compose.ui.semantics.SemanticsProperties.Text].single().text
            assertEquals("$mode header date shows panned day", expectedTomorrow, dateText)

            val homeBounds = composeTestRule.onAllNodesWithTag("switch_to_daily_icon", useUnmergedTree = true)
                .fetchSemanticsNodes().single().boundsInRoot
            val historyBounds = composeTestRule.onAllNodesWithTag("open_forecast_comparison_icon", useUnmergedTree = true)
                .fetchSemanticsNodes().single().boundsInRoot
            assertTrue("$mode date (${dateNode.boundsInRoot}) sits strictly LEFT of buttons ($homeBounds)", dateNode.boundsInRoot.right < homeBounds.left)
            assertEquals("$mode rightmost button stays pinned to daily x", dailyHistoryRight, historyBounds.right, 1.5f)
        }
    }

    @Test
    fun dailyDateDoesNotJumpWhenTogglingAwayFromHomeApi() {
        // Home API (NWS): no HOME button.
        renderPopup(baseConfig.copy(viewMode = ViewMode.DAILY))
        val homeApiDate = composeTestRule.onAllNodesWithTag("header_date", useUnmergedTree = true)
            .fetchSemanticsNodes().single().boundsInRoot
        assertTrue(
            "No HOME button on preferred source",
            composeTestRule.onAllNodesWithTag("daily_home_button", useUnmergedTree = true).fetchSemanticsNodes().isEmpty(),
        )

        // Non-home API (GOOGLE_WEATHER): HOME button appears to the left of Observations.
        renderPopup(
            baseConfig.copy(
                viewMode = ViewMode.DAILY,
                settings = baseConfig.settings.copy(weatherSource = "GOOGLE_WEATHER"),
            ),
        )
        val nonHomeApiDate = composeTestRule.onAllNodesWithTag("header_date", useUnmergedTree = true)
            .fetchSemanticsNodes().single().boundsInRoot
        val homeButton = composeTestRule.onAllNodesWithTag("daily_home_button_icon", useUnmergedTree = true)
            .fetchSemanticsNodes().single().boundsInRoot

        assertEquals("Daily date left must not jump when HOME appears", homeApiDate.left, nonHomeApiDate.left, 1.5f)
        assertEquals("Daily date right must not jump when HOME appears", homeApiDate.right, nonHomeApiDate.right, 1.5f)
        assertTrue("Date ($nonHomeApiDate) clears HOME button ($homeButton)", nonHomeApiDate.right < homeButton.left)
    }
}
