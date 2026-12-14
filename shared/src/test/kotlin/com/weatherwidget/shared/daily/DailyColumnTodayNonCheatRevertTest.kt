package com.weatherwidget.shared.daily

import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.DailyForecastSnapshot
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Today's forecast (right/yellow) bar keeps live up-to-the-minute values while each extreme is
 * ahead, then reverts per side to the non-cheating solar 5h-prior forecast (with 8 h staleness
 * fallback) once today's low settles (`TodayLowSettle` / 09:00) and once today's high settles at
 * 17:00 (`DailyDayValueResolver.isHighSettled`).
 * See plans/261210-today-column-revert-to-non-cheat-after-extremes.md and
 * plans/261213-solar-5h-prior-cutoffs-and-audit.md.
 */
@Category(ShortDuration::class)
class DailyColumnTodayNonCheatRevertTest {
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.of(2026, 12, 10)
    private val todayMs = today.toEpochDay() * 86_400_000L
    private val lat = 37.4166
    private val lon = -122.0889

    private fun at(date: LocalDate, hour: Int, minute: Int = 0): Long =
        date.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun snap(
        fetchedAt: Long,
        high: Float?,
        low: Float?,
        lastConfirmedAt: Long = fetchedAt,
    ) = DailyForecastSnapshot(
        date = today.toString(),
        highTemp = high,
        lowTemp = low,
        condition = "Clear",
        fetchedAt = fetchedAt,
        lastConfirmedAt = lastConfirmedAt,
    )

    private fun liveForecast(
        fetchedAt: Long,
        high: Float?,
        low: Float?,
        lastConfirmedAt: Long = fetchedAt,
    ) = DailyForecast(
        date = today.toString(),
        highTemp = high,
        lowTemp = low,
        condition = "Clear",
        source = WeatherSource.OPEN_METEO.id,
        fetchedAt = fetchedAt,
        lastConfirmedAt = lastConfirmedAt,
    )

    private fun actualRow(high: Float = 57f, low: Float = 41f) = DailyHistory(
        date = todayMs,
        source = WeatherSource.OPEN_METEO.id,
        locationLat = lat,
        locationLon = lon,
        computedHighTemp = high,
        computedLowTemp = low,
        condition = "Clear",
        updatedAt = 1L,
    )

    private val typicalSnapshots = listOf(
        // Fresh 5h-prior low (D-1 22:00, well before Dec solar low cutoff ~02:18)
        snap(at(today.minusDays(1), 22, 0), high = 55.0f, low = 40.4f),
        // Early-morning cheating low update (04:30)
        snap(at(today, 4, 30), high = 55.5f, low = 39.9f),
        // Fresh 5h-prior high (08:30, before Dec solar high cutoff ~09:51)
        snap(at(today, 8, 30), high = 56.0f, low = 39.9f),
        // Midday cheating high update (12:30)
        snap(at(today, 12, 30), high = 58.2f, low = 39.9f),
    )

    private fun buildAt(
        now: LocalDateTime,
        forecast: DailyForecast = liveForecast(at(today, 12, 30), high = 58.2f, low = 39.9f),
        snapshots: List<DailyForecastSnapshot> = typicalSnapshots,
        actual: DailyHistory? = actualRow(),
    ): DailyColumn = DailyColumnBuilder.build(
        date = today,
        label = "Today",
        today = today,
        now = now,
        forecast = forecast,
        actual = actual,
        snapshots = snapshots,
        hourly = emptyList(),
        currentTemp = 52f,
        displaySourceId = WeatherSource.OPEN_METEO.id,
        centerLat = lat,
        centerLon = lon,
    )

    @Test
    fun `before low settles today keeps live up-to-the-minute high and low`() {
        val col = buildAt(
            now = today.atTime(5, 0),
            forecast = liveForecast(at(today, 4, 30), high = 55.5f, low = 39.9f),
            snapshots = typicalSnapshots.take(2),
        )
        assertEquals(55.5f, col.forecastHigh)
        assertEquals(39.9f, col.forecastLow)
    }

    @Test
    fun `after low settles and before 5pm today reverts low to 5h-prior while keeping live high`() {
        val col = buildAt(now = today.atTime(12, 45))
        assertEquals(true, col.lowSettled)
        assertEquals("live high before 5pm", 58.2f, col.forecastHigh)
        assertEquals("non-cheat 5h-prior low after low settles", 40.4f, col.forecastLow)
    }

    @Test
    fun `at and after 5pm today reverts both high and low to 5h-prior non-cheat`() {
        val col = buildAt(now = today.atTime(17, 0))
        assertEquals("non-cheat 5h-prior high at 5pm", 56.0f, col.forecastHigh)
        assertEquals("non-cheat 5h-prior low at 5pm", 40.4f, col.forecastLow)
    }

    @Test
    fun `stale pre-cutoff prior over 8h old falls back to earliest pre-extreme post-cutoff fetch`() {
        val staleSnapshots = listOf(
            // > 8 h before both solar 5h-prior cutoffs -> stale
            snap(at(today.minusDays(1), 14, 0), high = 54.0f, low = 42.0f),
            // Earliest post-low-cutoff pre-07:00 low (02:30)
            snap(at(today, 2, 30), high = null, low = 40.8f),
            snap(at(today, 4, 45), high = null, low = 39.5f),
            // Earliest post-high-cutoff pre-17:00 high (10:15)
            snap(at(today, 10, 15), high = 56.8f, low = null),
            snap(at(today, 13, 30), high = 59.0f, low = null),
        )
        val col = buildAt(
            now = today.atTime(17, 30),
            forecast = liveForecast(at(today, 13, 30), high = 59.0f, low = 39.5f),
            snapshots = staleSnapshots,
        )
        assertEquals(56.8f, col.forecastHigh)
        assertEquals(40.8f, col.forecastLow)
    }

    @Test
    fun `forecast-only source without actuals still reverts low at 09_00 and high at 17_00`() {
        val morning = buildAt(now = today.atTime(10, 0), actual = null)
        assertEquals(58.2f, morning.forecastHigh)
        assertEquals(40.4f, morning.forecastLow)

        val evening = buildAt(now = today.atTime(17, 5), actual = null)
        assertEquals(56.0f, evening.forecastHigh)
        assertEquals(40.4f, evening.forecastLow)
    }

    @Test
    fun `missing snapshots keep live values rather than blanking today bar`() {
        val col = buildAt(
            now = today.atTime(18, 0),
            forecast = liveForecast(at(today, 17, 30), high = 58.2f, low = 39.9f),
            snapshots = emptyList(),
        )
        assertEquals(58.2f, col.forecastHigh)
        assertEquals(39.9f, col.forecastLow)
    }
}
