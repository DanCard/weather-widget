package com.weatherwidget.ui

import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.remote.QuotaScope
import com.weatherwidget.shared.util.RefreshOutcome
import com.weatherwidget.test.RobolectricTest
import com.weatherwidget.test.category.LongDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * The History Refresh message names a refused part, and Android's English strings say exactly what
 * desktop's [RefreshOutcome.text] says (plans/261016-history-refresh-outcome-shared-desktop-parity.md).
 */
@Category(LongDuration::class)
class ForecastComparisonRefreshTextTest : RobolectricTest() {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    private val now = 1_792_220_400_000L - 61_000L

    private val outcomes = listOf(
        RefreshOutcome.Failed(),
        RefreshOutcome.Failed("TIMEOUT"),
        RefreshOutcome.Failed("TIMEOUT", 1_792_220_400_000L),
        RefreshOutcome.Failed("HTTP_503", now + 20_000L),
        RefreshOutcome.Failed("HTTP_503", now + 60 * 60_000L),
        RefreshOutcome.Refreshed,
        RefreshOutcome.Refused(QuotaScope.HOURLY_FORECAST, 1_792_220_400_000L),
        RefreshOutcome.Refused(QuotaScope.DAILY_FORECAST, 1_792_220_400_000L),
        RefreshOutcome.Refused(QuotaScope.SOURCE, 1_792_220_400_000L),
        RefreshOutcome.HourlyIncomplete,
    )

    @Test
    fun `android text matches the shared English text for every outcome`() {
        val androidTime = { ms: Long -> android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(ms)) }
        for (outcome in outcomes) {
            assertEquals(
                outcome.toString(),
                RefreshOutcome.text(outcome, "Google", androidTime, nowMs = now),
                ForecastComparisonActivity.refreshOutcomeText(context, outcome, "Google", nowMs = now),
            )
        }
    }

    @Test
    fun `timeout names the reason and the wait until the retry`() {
        val text = ForecastComparisonActivity.refreshOutcomeText(context, RefreshOutcome.Failed("TIMEOUT", 1_792_220_400_000L), "Meteo", nowMs = now)
        println("timeout text: $text")
        assertEquals("Meteo: Timed Out · retrying in 1 min", text)
    }

    @Test
    fun `hourly quota names the hourly forecast and its reset`() {
        val text = ForecastComparisonActivity.refreshOutcomeText(context, RefreshOutcome.Refused(QuotaScope.HOURLY_FORECAST, 1_792_220_400_000L), "Google")
        assertEquals(true, text.startsWith("Google refreshed · Hourly forecast quota used · resets "))
    }
}
