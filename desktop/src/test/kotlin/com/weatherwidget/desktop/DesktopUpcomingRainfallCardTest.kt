package com.weatherwidget.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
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

    private fun sampleRows(today: LocalDate): List<UpcomingRainfall.DaySummary> {
        val sat = today.plusDays(1)
        val wed = today.plusDays(5)
        return listOf(
            UpcomingRainfall.DaySummary(
                date = sat,
                medianMm = 0.85f * 25.4f,
                minMm = 0.61f * 25.4f,
                maxMm = 1.35f * 25.4f,
                dayMedianMm = 0.60f * 25.4f,
                nightMedianMm = 0.25f * 25.4f,
                coveringSources = 7,
                totalEnabledSources = 7,
                wetSources = 7,
                isWettest = false,
                isWettestDay = true,
                isWettestNight = false,
                barFraction = 0.40f,
                minBarFraction = 0.29f,
                maxBarFraction = 0.63f,
            ),
            UpcomingRainfall.DaySummary(
                date = wed,
                medianMm = 1.21f * 25.4f,
                minMm = 1.03f * 25.4f,
                maxMm = 2.14f * 25.4f,
                dayMedianMm = null,
                nightMedianMm = null,
                coveringSources = 5,
                totalEnabledSources = 7,
                wetSources = 5,
                isWettest = true,
                isWettestDay = false,
                isWettestNight = false,
                barFraction = 0.57f,
                minBarFraction = 0.48f,
                maxBarFraction = 1.0f,
            ),
        )
    }

    @Test
    fun `renders Day Night All columns together with no period selector, shows Range and bar legend on wide width, and clicks navigate`() {
        val today = LocalDate.of(2026, 12, 25)
        val sat = today.plusDays(1)
        val wed = today.plusDays(5)
        var clicked: LocalDate? = null
        val rows = sampleRows(today)

        rule.setContent {
            MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
                Box(Modifier.width(520.dp)) {
                    UpcomingRainfallCard(
                        rows = rows,
                        selectedDate = sat,
                        onDayClick = { clicked = it },
                        today = today,
                    )
                }
            }
        }

        rule.onNodeWithTag("upcoming_rainfall_card").assertIsDisplayed()
        rule.onNodeWithTag("upcoming_rainfall_period_selector").assertDoesNotExist()
        rule.onNodeWithTag("upcoming_rainfall_median_group").assertIsDisplayed()
        rule.onNodeWithText("Median").assertIsDisplayed()
        rule.onNodeWithTag("upcoming_rainfall_header").assertIsDisplayed()
        rule.onNodeWithText("Date").assertIsDisplayed()
        rule.onNodeWithText("Day").assertIsDisplayed()
        rule.onNodeWithText("Night").assertIsDisplayed()
        rule.onNodeWithText("All").assertIsDisplayed()
        rule.onNodeWithText("Range").assertIsDisplayed()
        rule.onNodeWithText("Src").assertIsDisplayed()
        rule.onNodeWithTag("upcoming_rainfall_row_$sat").assertIsDisplayed()
        rule.onNodeWithTag("upcoming_rainfall_row_$wed").assertIsDisplayed()
        rule.onNodeWithText("★ Wed 30").assertIsDisplayed()
        rule.onNodeWithTag("upcoming_rainfall_legend")
            .assertIsDisplayed()
            .assertTextContains("bar: solid = All, shaded = highest source", substring = true)

        rule.onNodeWithTag("upcoming_rainfall_row_$wed").performClick()
        assertEquals(wed, clicked)
    }

    @Test
    fun `drops Range first while keeping bar on medium width, then drops bar on narrow width`() {
        val today = LocalDate.of(2026, 12, 25)
        val sat = today.plusDays(1)
        val rows = sampleRows(today)

        rule.setContent {
            MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
                Box(Modifier.width(390.dp)) {
                    UpcomingRainfallCard(
                        rows = rows,
                        selectedDate = sat,
                        onDayClick = {},
                        today = today,
                    )
                }
            }
        }

        rule.onNodeWithTag("upcoming_rainfall_median_group").assertIsDisplayed()
        rule.onNodeWithText("Date").assertIsDisplayed()
        rule.onNodeWithText("Day").assertIsDisplayed()
        rule.onNodeWithText("Night").assertIsDisplayed()
        rule.onNodeWithText("All").assertIsDisplayed()
        rule.onNodeWithText("Src").assertIsDisplayed()
        rule.onNodeWithText("Range").assertDoesNotExist()
        rule.onNodeWithTag("upcoming_rainfall_legend")
            .assertIsDisplayed()
            .assertTextContains("bar: solid = All, shaded = highest source", substring = true)
    }

    @Test
    fun `drops bar and Range cleanly on narrow width and omits bar note from legend`() {
        val today = LocalDate.of(2026, 12, 25)
        val sat = today.plusDays(1)
        val rows = sampleRows(today)

        rule.setContent {
            MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
                Box(Modifier.width(300.dp)) {
                    UpcomingRainfallCard(
                        rows = rows,
                        selectedDate = sat,
                        onDayClick = {},
                        today = today,
                    )
                }
            }
        }

        rule.onNodeWithText("Date").assertIsDisplayed()
        rule.onNodeWithText("Day").assertIsDisplayed()
        rule.onNodeWithText("Night").assertIsDisplayed()
        rule.onNodeWithText("All").assertIsDisplayed()
        rule.onNodeWithText("Src").assertIsDisplayed()
        rule.onNodeWithText("Range").assertDoesNotExist()
        rule.onNodeWithTag("upcoming_rainfall_legend")
            .assertIsDisplayed()
            .assertTextContains("Day 8am–8pm, Night prev 8pm–8am, All 24h · click a day to inspect", substring = true)
    }

    @Test
    fun `renders nothing when rows are empty`() {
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
