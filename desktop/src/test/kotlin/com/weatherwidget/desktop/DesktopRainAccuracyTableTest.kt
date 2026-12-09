package com.weatherwidget.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.desktop.theme.WeatherDarkColorScheme
import com.weatherwidget.desktop.theme.WeatherTypography
import com.weatherwidget.shared.stats.RainAccuracyReport
import com.weatherwidget.shared.stats.RainSourceScore
import com.weatherwidget.test.category.MediumDuration
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate

@Category(MediumDuration::class)
class DesktopRainAccuracyTableTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `renders rain accuracy table with ranked rows, viewed-day line, and 1d-prior legend`() {
        val today = LocalDate.of(2026, 12, 8)
        val report = RainAccuracyReport(
            scores = listOf(
                RainSourceScore(
                    source = WeatherSource.OPEN_METEO,
                    countedDays = 20,
                    rainDays = 12,
                    meanAbsErrorMm = 2.54f,
                    biasMm = 0.508f,
                    hitRate = 0.85f,
                ),
                RainSourceScore(
                    source = WeatherSource.NWS,
                    countedDays = 18,
                    rainDays = 10,
                    meanAbsErrorMm = 3.81f,
                    biasMm = -0.762f,
                    hitRate = 0.80f,
                ),
            ),
            days = emptyList(),
            comparisons = emptyMap(),
            firstDate = today.minusDays(30),
            lastDate = today.minusDays(1),
        )

        rule.setContent {
            MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
                RainAccuracyTableView(
                    report = report,
                    viewedDate = today,
                    today = today,
                    viewedSource = WeatherSource.NWS,
                )
            }
        }

        rule.onNodeWithTag("rain_accuracy_card").assertIsDisplayed()
        rule.onNodeWithTag("rain_accuracy_header").assertIsDisplayed()
        rule.onNodeWithTag("rain_accuracy_row_0").assertIsDisplayed()
        rule.onNodeWithTag("rain_accuracy_row_1").assertIsDisplayed()
        rule.onNodeWithText("Meteo").assertIsDisplayed()
        rule.onNodeWithText("NWS").assertIsDisplayed()
        rule.onNodeWithText("85%").assertIsDisplayed()
        rule.onNodeWithTag("rain_accuracy_day")
            .assertIsDisplayed()
            .assertTextContains("Today: scored after midnight", substring = true)
        rule.onNodeWithTag("rain_accuracy_legend")
            .assertIsDisplayed()
            .assertTextContains("1d prior", substring = true)
            .assertTextContains("Bias", substring = true)
    }

    @Test
    fun `renders empty state when no source has scored rain days`() {
        val today = LocalDate.of(2026, 12, 8)
        val report = RainAccuracyReport(
            scores = listOf(RainSourceScore(WeatherSource.NWS, 0, 0, null, null, null)),
            days = emptyList(),
            comparisons = emptyMap(),
            firstDate = today.minusDays(30),
            lastDate = today.minusDays(1),
        )

        rule.setContent {
            MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
                RainAccuracyTableView(
                    report = report,
                    viewedDate = today,
                    today = today,
                    viewedSource = WeatherSource.NWS,
                )
            }
        }

        rule.onNodeWithTag("rain_accuracy_empty").assertIsDisplayed()
    }
}
