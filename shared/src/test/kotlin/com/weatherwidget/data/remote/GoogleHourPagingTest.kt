package com.weatherwidget.data.remote

import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.shared.util.DailyForecastWrite
import com.weatherwidget.shared.util.DailyHourlySummaries
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

/**
 * Google's daily reply decides whether any hour page is worth requesting: when no day from today
 * through the hourly horizon moved and the stored hours are recent and long enough, none is
 * (plans/261128-google-hour-pages-skip-when-daily-unchanged.md).
 */
@Category(ShortDuration::class)
class GoogleHourPagingTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val hour = 3_600_000L
    private val today = LocalDate.of(2026, 11, 28)
    private val now = today.atTime(14, 0).atZone(zone).toInstant().toEpochMilli()
    private val horizonEnd = now + 192 * hour

    private fun hours(until: Int = 192, fetchedAt: Long = now - 8 * hour) =
        (0..until).map { HourlyForecast(now + it * hour, 60f, "Clear", precipProbability = 10, fetchedAt = fetchedAt) }

    private fun day(offset: Int, high: Float = 70f, low: Float? = 50f, dayPop: Int? = 10, nightPop: Int? = 20, condition: String = "Clear") =
        DailyForecast(
            date = today.plusDays(offset.toLong()).toString(),
            highTemp = high,
            lowTemp = low,
            condition = condition,
            daytimePrecipProbability = dayPop,
            nighttimePrecipProbability = nightPop,
        )

    private fun values(d: DailyForecast) = DailyForecastWrite.Values(
        d.highTemp, d.lowTemp, d.condition, null, null, null, d.daytimePrecipProbability, d.nighttimePrecipProbability,
        null, null, DailyHourlySummaries.Summary(),
    )

    private val storedDaysList = (0..9).map { day(it) }
    private val storedDays = storedDaysList.associate { LocalDate.parse(it.date) to values(it) }

    private fun decide(days: List<DailyForecast>, stored: List<HourlyForecast> = hours(), storedDays: Map<LocalDate, DailyForecastWrite.Values> = this.storedDays) =
        GoogleHourPaging.decide(days, storedDays, stored, now, horizonEnd, zone)
            .also { println("GoogleHourPagingTest: fetch=${it.fetchHours} ${it.reason}") }

    private fun with(offset: Int, changed: DailyForecast) = storedDaysList.map { if (it.date == changed.date) changed else it }
        .also { require(it.any { d -> d.date == today.plusDays(offset.toLong()).toString() }) }

    @Test
    fun `unchanged days with recent full hours skip every page`() {
        val d = decide(storedDaysList)
        assertFalse(d.reason, d.fetchHours)
        assertTrue(d.reason, d.reason.startsWith("unchanged days=9"))
    }

    @Test
    fun `a later day's high moved 1 degree fetches`() {
        val d = decide(with(5, day(5, high = 71f)))
        assertTrue(d.reason, d.fetchHours)
        assertEquals("daily_changed days=5", d.reason.substringBefore(" tailAgeMin"))
    }

    @Test
    fun `under 1 degree and under 10 points stand`() {
        assertFalse(decide(with(3, day(3, high = 70.9f, low = 49.2f, dayPop = 19, nightPop = 11))).fetchHours)
    }

    @Test
    fun `rain chance up 10 points fetches`() {
        assertTrue(decide(with(2, day(2, nightPop = 30))).fetchHours)
    }

    @Test
    fun `a different condition alone fetches (user, 2026-11-28)`() {
        assertTrue(decide(with(4, day(4, condition = "Rain"))).fetchHours)
    }

    @Test
    fun `a change to today alone fetches - page 1 no longer checks the next 24 h`() {
        val d = decide(with(0, day(0, high = 74f)))
        assertTrue(d.reason, d.fetchHours)
        assertEquals("daily_changed days=0", d.reason.substringBefore(" tailAgeMin"))
    }

    @Test
    fun `a day missing from storage fetches`() {
        assertTrue(decide(storedDaysList, storedDays = storedDays - today.plusDays(6)).fetchHours)
    }

    @Test
    fun `a value the reply does not send cannot have moved`() {
        // Today's low: Google's first day has none from a fetch (its night began yesterday).
        assertFalse(decide(with(0, day(0, low = null))).fetchHours)
    }

    @Test
    fun `days past the hourly horizon are not compared`() {
        assertFalse(decide(with(9, day(9, high = 90f))).fetchHours)
    }

    @Test
    fun `stored hours 20 h old stand, 25 h old fetch`() {
        assertFalse(decide(storedDaysList, stored = hours(fetchedAt = now - 20 * hour)).fetchHours)
        val old = decide(storedDaysList, stored = hours(fetchedAt = now - 25 * hour))
        assertTrue(old.reason, old.fetchHours)
        assertTrue(old.reason, old.reason.startsWith("tail_old"))
    }

    @Test
    fun `stored hours short of the horizon fetch, and none at all fetch`() {
        assertTrue(decide(storedDaysList, stored = hours(until = 150)).reason.startsWith("tail_short"))
        assertTrue(decide(storedDaysList, stored = emptyList()).reason.startsWith("no_cache"))
    }

    @Test
    fun `no daily reply fetches`() {
        assertEquals("no_days", decide(emptyList()).reason)
    }
}
