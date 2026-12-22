package com.weatherwidget.shared.daily

import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.test.category.ShortDuration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * A future day's day and night rain amounts split the hours between them. Silurian Fri 2026-11-13
 * (desktop, fetched 2026-11-06): the day label printed the row's midnight-to-midnight .26in and the
 * night label the 8pm–8am .24in, so 8pm–midnight (.146in) was counted twice; 8am–8pm was .10in.
 * (plans/261106-day-rain-amount-daytime-window.md)
 */
@Category(ShortDuration::class)
class DailyColumnDayRainAmountTest {
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.of(2026, 11, 6)
    private val friday = LocalDate.of(2026, 11, 13)
    private val source = "SILURIAN"
    private val lat = 37.417
    private val lon = -122.089
    private lateinit var savedLocale: Locale

    @Before fun setUp() { savedLocale = Locale.getDefault(); Locale.setDefault(Locale.US) }
    @After fun tearDown() { Locale.setDefault(savedLocale) }

    private fun at(day: LocalDate, h: Int) = day.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

    /** Thursday 20:00 → Friday 20:00: preceding night (6.10 mm = .24in) + daytime (2.60 mm = .1in). */
    private fun mm(day: LocalDate, h: Int): Float = when {
        day == friday.minusDays(1) -> 0.925f     // 3.70 mm Thu 8pm–midnight
        h < 8 -> 0.3f                            // 2.40 mm Fri 00–08 (total night = 6.10 mm = .24in)
        h < 20 -> 0.2167f                        // 2.60 mm Fri daytime (.10in)
        else -> 0.0425f                          // Fri 8pm–midnight (belongs to Sat's night)
    }

    private val hourly = buildList {
        for (h in 20..23) add(friday.minusDays(1) to h)
        for (h in 0..23) add(friday to h)
    }.map { (day, h) ->
        HourlyForecast(
            dateTime = at(day, h), temperature = 55f, condition = "Rain", precipProbability = 100,
            precipAmountMm = mm(day, h), source = source, locationLat = lat, locationLon = lon,
        )
    }

    private val row = DailyForecast(
        date = friday.toString(), highTemp = 58f, lowTemp = 50f, condition = "Rain",
        precipProbability = 100, precipAmountMm = 6.64f, source = source,
        daytimePrecipProbability = 100, nighttimePrecipProbability = 100,
    )

    @Test
    fun `friday's day label holds only the daytime rain`() {
        val c = DailyColumnBuilder.build(
            date = friday, label = "Fri", today = today, now = today.atTime(19, 0), forecast = row,
            actual = null, snapshots = emptyList(), hourly = hourly, currentTemp = null,
            displaySourceId = source, centerLat = lat, centerLon = lon, use24HourClock = false,
        )
        println("Fri column: day=${c.dailyRainLabelText} night=${c.nightRainLabelText} row total=${row.precipAmountMm}mm")
        assertEquals(".1in", c.dailyRainLabelText)
        assertEquals(".24in", c.nightRainLabelText)
    }

    @Test
    fun `without complete daytime hours the day label falls back to the chance, not the day total`() {
        val c = DailyColumnBuilder.build(
            date = friday, label = "Fri", today = today, now = today.atTime(19, 0), forecast = row,
            actual = null, snapshots = emptyList(), hourly = hourly.filter { it.dateTime < at(friday, 8) },
            currentTemp = null, displaySourceId = source, centerLat = lat, centerLon = lon, use24HourClock = false,
        )
        println("Fri column, night hours only: day=${c.dailyRainLabelText} night=${c.nightRainLabelText}")
        assertEquals("100%", c.dailyRainLabelText)
    }
}
