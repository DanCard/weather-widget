package com.weatherwidget.data.remote

import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.ForecastParts
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

@Category(ShortDuration::class)
class ForecastHorizonCoverageTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val today = LocalDate.of(2026, 12, 31)
    private val twelveSecPastMidnightMs = today.atTime(0, 0, 12).atZone(zone).toInstant().toEpochMilli()

    private fun days(vararg dates: LocalDate) =
        dates.map { DailyForecast(date = it.toString(), highTemp = 56f, lowTemp = 45f, condition = "Cloudy") }

    @Test
    fun `WeatherAPI midnight rollover lag returning yesterday through tomorrow is flagged`() {
        val shortfall = ForecastHorizonCoverage.shortfall(
            daily = days(today.minusDays(1), today, today.plusDays(1)),
            parts = ForecastParts.BOTH,
            nowMs = twelveSecPastMidnightMs,
            zone = zone,
        )
        assertEquals(
            ForecastHorizonCoverage.Shortfall(
                minDate = LocalDate.of(2026, 12, 30),
                maxDate = LocalDate.of(2027, 1, 1),
                expectedMaxDate = LocalDate.of(2027, 1, 2),
                reason = ForecastHorizonCoverage.REASON_MIDNIGHT_ROLLOVER,
            ),
            shortfall,
        )
        assertEquals(
            "source=WEATHER_API min=2026-12-30 max=2027-01-01 expectedMinMax=2027-01-02 reason=midnight_rollover",
            ForecastHorizonCoverage.logMessage("WEATHER_API", shortfall!!),
        )
    }

    @Test
    fun `rolled-over 3-day WeatherAPI reply covering today through today+2 passes`() {
        assertNull(
            ForecastHorizonCoverage.shortfall(
                daily = days(today, today.plusDays(1), today.plusDays(2)),
                parts = ForecastParts.BOTH,
                nowMs = twelveSecPastMidnightMs,
                zone = zone,
            ),
        )
    }

    @Test
    fun `short horizon starting today with only 2 days is flagged as short_horizon`() {
        val shortfall = ForecastHorizonCoverage.shortfall(
            daily = days(today, today.plusDays(1)),
            parts = ForecastParts.DAILY,
            nowMs = twelveSecPastMidnightMs,
            zone = zone,
        )
        assertEquals(ForecastHorizonCoverage.REASON_SHORT_HORIZON, shortfall?.reason)
        assertEquals(today, shortfall?.minDate)
        assertEquals(today.plusDays(1), shortfall?.maxDate)
    }

    @Test
    fun `Open-Meteo reply with past_days=7 and 14 future days passes`() {
        val omDays = (-7L..14L).map { today.plusDays(it) }.toTypedArray()
        assertNull(
            ForecastHorizonCoverage.shortfall(
                daily = days(*omDays),
                parts = ForecastParts.BOTH,
                nowMs = twelveSecPastMidnightMs,
                zone = zone,
            ),
        )
    }

    @Test
    fun `hourly-only fetch or empty daily list returns null`() {
        assertNull(
            ForecastHorizonCoverage.shortfall(
                daily = days(today.minusDays(1), today, today.plusDays(1)),
                parts = ForecastParts.HOURLY,
                nowMs = twelveSecPastMidnightMs,
                zone = zone,
            ),
        )
        assertNull(
            ForecastHorizonCoverage.shortfall(
                daily = emptyList(),
                parts = ForecastParts.BOTH,
                nowMs = twelveSecPastMidnightMs,
                zone = zone,
            ),
        )
    }
}
