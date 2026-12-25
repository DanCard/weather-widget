package com.weatherwidget.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.weatherwidget.desktop.theme.WeatherDarkColorScheme
import com.weatherwidget.desktop.theme.WeatherTypography
import com.weatherwidget.shared.graph.UpcomingRainfall
import com.weatherwidget.test.category.MediumDuration
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate

@Category(MediumDuration::class)
class DesktopUpcomingRainfallCardTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `renders rainy days with wettest star and click invokes onDayClick`() {
        val today = LocalDate.of(2026, 12, 25)
        val sat = today.plusDays(1)
        val wed = today.plusDays(5)
        var clicked: LocalDate? = null

        val rows = listOf(
            UpcomingRainfall.DaySummary(
                date = sat,
                medianMm = 0.85f * 25.4f,
                minMm = 0.61f * 25.4f,
                maxMm = 1.35f * 25.4f,
                coveringSources = 7,
                totalEnabledSources = 7,
                wetSources = 7,
                isWettest = false,
                barFraction = 0.40f,
                minBarFraction = 0.29f,
                maxBarFraction = 0.63f,
            ),
            UpcomingRainfall.DaySummary(
                date = wed,
                medianMm = 1.21f * 25.4f,
                minMm = 1.03f * 25.4f,
                maxMm = 2.14f * 25.4f,
                coveringSources = 5,
                totalEnabledSources = 7,
                wetSources = 5,
                isWettest = true,
                barFraction = 0.57f,
                minBarFraction = 0.48f,
                maxBarFraction = 1.0f,
            ),
        )

        rule.setContent {
            MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
                UpcomingRainfallCard(
                    rows = rows,
                    selectedDate = sat,
                    onDayClick = { clicked = it },
                    today = today,
                )
            }
        }

        rule.onNodeWithTag("upcoming_rainfall_card").assertIsDisplayed()
        rule.onNodeWithTag("upcoming_rainfall_header").assertIsDisplayed()
        rule.onNodeWithTag("upcoming_rainfall_row_$sat").assertIsDisplayed()
        rule.onNodeWithTag("upcoming_rainfall_row_$wed").assertIsDisplayed()
        rule.onNodeWithText("★ Wed 30").assertIsDisplayed()
        rule.onNodeWithTag("upcoming_rainfall_legend").assertIsDisplayed()

        rule.onNodeWithTag("upcoming_rainfall_row_$wed").performClick()
        assertEquals(wed, clicked)
    }

    @Test
    fun `renders nothing when upcoming rows list is empty`() {
        val today = LocalDate.of(2026, 12, 25)
        rule.setContent {
            MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
                UpcomingRainfallCard(
                    rows = emptyList(),
                    selectedDate = today,
                    onDayClick = {},
                    today = today,
                )
            }
        }

        rule.onNodeWithTag("upcoming_rainfall_card").assertDoesNotExist()
    }
}
