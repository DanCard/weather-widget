package com.weatherwidget.desktop

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.desktop.theme.WeatherDarkColorScheme
import com.weatherwidget.desktop.theme.WeatherTypography
import com.weatherwidget.shared.stats.AccuracyPure
import com.weatherwidget.shared.stats.TemperatureAccuracyTable
import com.weatherwidget.test.category.MediumDuration
import androidx.compose.material3.MaterialTheme
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(MediumDuration::class)
class DesktopTemperatureAccuracyTableTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `renders temperature accuracy table with High and Low groups and 5h-prior legend`() {
        val rows = listOf(
            TemperatureAccuracyTable.Row(
                WeatherSource.NWS,
                AccuracyPure.AccuracyStatistics(
                    source = WeatherSource.NWS.displayName,
                    avgHighError = 1.8,
                    avgLowError = 1.7,
                    highBias = -0.4,
                    lowBias = 0.3,
                    avgError = 1.75,
                    maxError = 3.0,
                    percentWithin3Degrees = 75.0,
                    accuracyScore = 4.6,
                    totalForecasts = 28,
                    periodDays = 30,
                ),
            ),
            TemperatureAccuracyTable.Row(WeatherSource.OPEN_METEO, null),
        )

        rule.setContent {
            MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
                TemperatureAccuracyTableView(
                    rows = rows,
                    viewedSource = WeatherSource.NWS,
                    useCelsius = false,
                    use24HourClock = false,
                )
            }
        }

        rule.onNodeWithTag("temp_accuracy_card").assertIsDisplayed()
        rule.onNodeWithTag("temp_accuracy_group_row").assertIsDisplayed()
        rule.onNodeWithText("High").assertIsDisplayed()
        rule.onNodeWithText("Low").assertIsDisplayed()
        rule.onNodeWithTag("temp_accuracy_header").assertIsDisplayed()
        rule.onNodeWithTag("temp_accuracy_row_0").assertIsDisplayed()
        rule.onNodeWithTag("temp_accuracy_row_1").assertIsDisplayed()
        rule.onNodeWithText("NWS").assertIsDisplayed()
        rule.onNodeWithText("75%").assertIsDisplayed()
        rule.onNodeWithText("28").assertIsDisplayed()
        rule.onNodeWithText("Meteo").assertIsDisplayed()
        rule.onNodeWithTag("temp_accuracy_legend")
            .assertIsDisplayed()
            .assertTextContains("Cutoff", substring = true)
            .assertTextContains("5 h before typical extremes", substring = true)
            .assertTextContains("10am for high, 2am for low", substring = true)
            .assertTextContains("11am change to today's high is ignored", substring = true)
    }

    @Test
    fun `renders solar cutoff labels in legend when location coordinates are provided`() {
        val rows = listOf(
            TemperatureAccuracyTable.Row(
                WeatherSource.NWS,
                AccuracyPure.AccuracyStatistics(
                    source = WeatherSource.NWS.displayName,
                    avgHighError = 1.8, avgLowError = 1.7, highBias = -0.4, lowBias = 0.3,
                    avgError = 1.75, maxError = 3.0, percentWithin3Degrees = 75.0,
                    accuracyScore = 4.6, totalForecasts = 28, periodDays = 30,
                ),
            ),
        )
        val dec = java.time.LocalDate.of(2026, 12, 13)
        val (expHigh, expLow) = TemperatureAccuracyTable.cutoffTimeLabels(
            use24HourClock = false, date = dec, lat = 37.417, lon = -122.089,
        )
        rule.setContent {
            MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
                TemperatureAccuracyTableView(
                    rows = rows,
                    viewedSource = WeatherSource.NWS,
                    useCelsius = false,
                    use24HourClock = false,
                    lat = 37.417,
                    lon = -122.089,
                    date = dec,
                )
            }
        }
        rule.onNodeWithTag("temp_accuracy_legend")
            .assertIsDisplayed()
            .assertTextContains("5 h before typical extremes ($expHigh for high, $expLow for low)", substring = true)
    }

    @Test
    fun `renders empty state when no source has accuracy data`() {
        rule.setContent {
            MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
                TemperatureAccuracyTableView(
                    rows = listOf(TemperatureAccuracyTable.Row(WeatherSource.NWS, null)),
                    viewedSource = WeatherSource.NWS,
                    useCelsius = false,
                )
            }
        }

        rule.onNodeWithTag("temp_accuracy_empty").assertIsDisplayed()
    }

    @Test
    fun `today cutoff warning banner shows for today and hides for past and future days`() {
        val today = java.time.LocalDate.of(2026, 12, 10)
        var targetDate = today
        rule.setContent {
            MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
                TodayCutoffWarningBanner(targetDate = targetDate, today = today, use24HourClock = false)
            }
        }

        rule.onNodeWithTag("today_cutoff_warning")
            .assertIsDisplayed()
            .assertTextContains("Today bar", substring = true)
            .assertTextContains("10am high / 2am low", substring = true)
    }

    @Test
    fun `today cutoff warning banner does not render for yesterday`() {
        val today = java.time.LocalDate.of(2026, 12, 10)
        rule.setContent {
            MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
                TodayCutoffWarningBanner(targetDate = today.minusDays(1), today = today, use24HourClock = false)
            }
        }

        rule.onNodeWithTag("today_cutoff_warning").assertDoesNotExist()
    }
}
