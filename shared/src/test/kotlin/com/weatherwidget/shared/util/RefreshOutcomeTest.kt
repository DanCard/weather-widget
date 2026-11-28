package com.weatherwidget.shared.util

import com.weatherwidget.data.remote.QuotaScope
import com.weatherwidget.shared.util.RefreshOutcome.Failed
import com.weatherwidget.shared.util.RefreshOutcome.HourlyIncomplete
import com.weatherwidget.shared.util.RefreshOutcome.Refreshed
import com.weatherwidget.shared.util.RefreshOutcome.Refused
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category

/** plans/261016-history-refresh-outcome-shared-desktop-parity.md */
@Category(ShortDuration::class)
class RefreshOutcomeTest {
    private val start = 1_000_000L

    private fun outcome(
        ok: Boolean = true,
        hourly: Long? = null,
        daily: Long? = null,
        rateLimitAt: Long? = null,
    ) = RefreshOutcome.of(ok, hourly, daily, rateLimitAt, start)

    @Test
    fun `failed fetch - Failed even with blocks`() {
        assertEquals(Failed(), outcome(ok = false, hourly = 5L))
    }

    @Test
    fun `failed fetch carries its code and retry time`() {
        assertEquals(
            Failed("TIMEOUT", 9L),
            RefreshOutcome.of(false, null, null, null, start, failureCode = "TIMEOUT", retryAtMs = 9L),
        )
        assertEquals(" code=TIMEOUT retryAt=9", RefreshOutcome.logDetail(Failed("TIMEOUT", 9L)))
    }

    @Test
    fun `nothing refused - Refreshed`() {
        assertEquals(Refreshed, outcome())
    }

    @Test
    fun `hourly quota-blocked - Refused hourly forecast`() {
        assertEquals(Refused(QuotaScope.HOURLY_FORECAST, 9L), outcome(hourly = 9L))
    }

    @Test
    fun `daily quota-blocked - Refused daily forecast`() {
        assertEquals(Refused(QuotaScope.DAILY_FORECAST, 9L), outcome(daily = 9L))
    }

    @Test
    fun `both blocked - Refused source with earliest reset`() {
        assertEquals(Refused(QuotaScope.SOURCE, 7L), outcome(hourly = 9L, daily = 7L))
    }

    @Test
    fun `partial rate limit during refresh - HourlyIncomplete`() {
        assertEquals(HourlyIncomplete, outcome(rateLimitAt = start + 1))
    }

    @Test
    fun `partial rate limit from before the tap - Refreshed`() {
        assertEquals(Refreshed, outcome(rateLimitAt = start - 1))
    }

    @Test
    fun `quota outranks a partial rate limit`() {
        assertEquals(Refused(QuotaScope.HOURLY_FORECAST, 9L), outcome(hourly = 9L, rateLimitAt = start + 1))
    }

    @Test
    fun `text - every outcome's English line`() {
        val time = { _: Long -> "12 AM" }
        assertEquals("Google refreshed", RefreshOutcome.text(Refreshed, "Google", time))
        assertEquals("Couldn't refresh Google", RefreshOutcome.text(Failed(), "Google", time))
        assertEquals("Google: Timed Out", RefreshOutcome.text(Failed("TIMEOUT"), "Google", time))
        assertEquals("Google: Timed Out · retrying in 1 min", RefreshOutcome.text(Failed("TIMEOUT", 61_000L), "Google", time, nowMs = 1_000L))
        assertEquals("Couldn't refresh Google · retrying in 20 sec", RefreshOutcome.text(Failed(null, 21_000L), "Google", time, nowMs = 1_000L))
        assertEquals("NWS: 503 Server Error", RefreshOutcome.text(Failed("HTTP_503"), "NWS", time))
        assertEquals(
            "Google refreshed · Hourly forecast quota used · resets 12 AM",
            RefreshOutcome.text(Refused(QuotaScope.HOURLY_FORECAST, 0L), "Google", time),
        )
        assertEquals(
            "Google refreshed · Daily forecast quota used · resets 12 AM",
            RefreshOutcome.text(Refused(QuotaScope.DAILY_FORECAST, 0L), "Google", time),
        )
        assertEquals(
            "Google refreshed · Daily quota used · resets 12 AM",
            RefreshOutcome.text(Refused(QuotaScope.SOURCE, 0L), "Google", time),
        )
        assertEquals("Google refreshed · Hourly forecast incomplete", RefreshOutcome.text(HourlyIncomplete, "Google", time))
    }

    @Test
    fun `retry wait - every SourceRetry delay reads as itself, a moment after arming`() {
        val expected = listOf("20 sec", "1 min", "2 min", "5 min", "10 min", "30 min", "1 hr")
        val now = 1_000_000L
        SourceRetry.DELAYS_MS.zip(expected).forEach { (delay, text) ->
            // The notice is composed a little after the retry was armed.
            val shown = RetryWait.of(retryAtMs = now + delay, nowMs = now + 1_500L).englishText()
            println("retry wait: delay=${delay}ms -> $shown")
            assertEquals(text, shown)
        }
    }

    @Test
    fun `retry wait - edges round sensibly`() {
        assertEquals("5 sec", RetryWait.of(0L, 0L).englishText())
        assertEquals("5 sec", RetryWait.of(-10_000L, 0L).englishText())
        assertEquals("55 sec", RetryWait.of(54_000L, 0L).englishText())
        assertEquals("1 min", RetryWait.of(55_000L, 0L).englishText())
        assertEquals("59 min", RetryWait.of(59 * 60_000L, 0L).englishText())
        assertEquals("1 hr", RetryWait.of(60 * 60_000L - 10_000L, 0L).englishText())
        assertEquals("2 hr", RetryWait.of(100 * 60_000L, 0L).englishText())
    }

    @Test
    fun `logDetail - names the refused part`() {
        assertEquals(" refused=HOURLY_FORECAST until=9", RefreshOutcome.logDetail(outcome(hourly = 9L)))
        assertEquals(" refused=HOURLY_PARTIAL", RefreshOutcome.logDetail(HourlyIncomplete))
        assertEquals("", RefreshOutcome.logDetail(Refreshed))
        assertEquals("", RefreshOutcome.logDetail(Failed()))
    }
}
