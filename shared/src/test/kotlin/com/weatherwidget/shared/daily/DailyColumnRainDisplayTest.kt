package com.weatherwidget.shared.daily

import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.DailyForecastSnapshot
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.DaySourceComparison
import com.weatherwidget.shared.util.DailyHourlySummaries
import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

/**
 * Every source reports its raw 8am–8pm / 8pm–8am hourly maximum everywhere (no per-source
 * combined-chance boosting), and the daily bar swaps `%` for the forecast amount strictly under
 * the tiered [DailyRainLabels.shouldShowForecastAmount] rule
 * (`plans/261229-remove-combined-rain-chance-and-amount-tiers.md`).
 */
@Category(ShortDuration::class)
class DailyColumnRainDisplayTest {
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.of(2026, 12, 29)
    private val tomorrow = today.plusDays(1)
    private val now = today.atTime(7, 0)
    private val google = WeatherSource.GOOGLE_WEATHER.id
    private val nws = WeatherSource.NWS.id
    private val wapi = WeatherSource.WEATHER_API.id
    private val tio = WeatherSource.TOMORROW_IO.id
    private val lat = 37.422
    private val lon = -122.084
    private val hour = 3_600_000L

    private fun at(day: LocalDate, h: Int) = day.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

    /** Preceding evening `(day - 1) 20:00` through `day 23:00`. */
    private fun hours(day: LocalDate, source: String, chance: (Int) -> Pair<Int, Float>) =
        generateSequence(at(day.minusDays(1), 20)) { it + hour }.takeWhile { it < at(day.plusDays(1), 0) }.map { ms ->
            val local = java.time.Instant.ofEpochMilli(ms).atZone(zone)
            val (p, mm) = if (local.toLocalDate() == day) chance(local.hour) else 10 to 0f
            HourlyForecast(
                dateTime = ms, temperature = 54f, condition = "Rain", precipProbability = p, precipAmountMm = mm,
                source = source, locationLat = lat, locationLon = lon,
            )
        }.toList()

    private fun row(source: String, hourly: List<HourlyForecast>, date: LocalDate = tomorrow) =
        DailyForecast(
            date = date.toString(), highTemp = 56f, lowTemp = 48f, condition = "Rain",
            precipProbability = 95, precipAmountMm = 30f, source = source,
            daytimePrecipProbability = 90, nighttimePrecipProbability = 10,
        ).withHourlySummary(DailyHourlySummaries.forDate(hourly, date, source, zone))

    private fun column(forecast: DailyForecast, hourly: List<HourlyForecast>, source: String, date: LocalDate = tomorrow, at: LocalDateTime = now) =
        DailyColumnBuilder.build(
            date = date, label = "x", today = at.toLocalDate(), now = at, forecast = forecast,
            actual = null, snapshots = emptyList(), hourly = hourly, currentTemp = null,
            displaySourceId = source, centerLat = lat, centerLon = lon, use24HourClock = false,
        ).also {
            println("$source $date: day=${it.dayPrecipProbability} label=${it.dailyRainLabelText} peak=${it.dailyRainPeakLabelText} night=${it.nightPrecipProbability}")
        }

    @Test
    fun `Tomorrow_io today keeps raw 90 percent in column and All sources while daily bar shows amount above 0_25 in`() {
        Locale.setDefault(Locale.US)
        // Exact Tue 2026-12-29 Tomorrow.io day hours: peak 90% at 7pm, total 7.87 mm (0.31 in > 0.25 in).
        val tioDay = mapOf(
            8 to (0 to 0f), 9 to (40 to 0f), 10 to (0 to 0f), 11 to (0 to 0f),
            12 to (55 to 0f), 13 to (65 to 0.254f), 14 to (70 to 0.508f), 15 to (50 to 0.508f),
            16 to (65 to 0.508f), 17 to (70 to 0.762f), 18 to (85 to 1.778f), 19 to (90 to 3.556f),
        )
        val hourly = hours(today, tio) { h -> tioDay[h] ?: (0 to 0f) }
        val r = row(tio, hourly, date = today)
        val c = column(r, hourly, source = tio, date = today)
        assertEquals("day chance is raw hourly max, not combined 100%", 90, c.dayPrecipProbability)
        assertEquals("90% >= 85% and 0.31in > 0.25in -> shows amount", ".31in", c.dailyRainLabelText)
        assertEquals("7pm", c.dailyRainPeakLabelText)

        val nowMs = now.atZone(zone).toInstant().toEpochMilli()
        val storedRow = DaySourceComparison.StoredRow(
            forecast = r.copy(fetchedAt = nowMs - hour, lastConfirmedAt = nowMs - hour),
            snapshot = DailyForecastSnapshot(r.date, r.highTemp, r.lowTemp, r.condition, precipProbability = r.precipProbability, fetchedAt = nowMs - hour, lastConfirmedAt = nowMs - hour),
            lat = lat, lon = lon,
        )
        val compared = DaySourceComparison.build(
            date = today, now = now, lat = lat, lon = lon,
            sources = listOf(WeatherSource.TOMORROW_IO),
            stored = listOf(storedRow), history = emptyList(), hourly = hourly,
            use24HourClock = false, zone = zone,
        ).single()
        assertEquals("All sources Day matches hourly peak 90%", 90, compared.dayRainPercent)
        assertEquals("7pm", compared.dayPeakLabel)
    }

    @Test
    fun `Google and WeatherAPI keep raw 85 and 88 percent and only show amount when total exceeds 0_25 in`() {
        Locale.setDefault(Locale.US)
        // Heavy 85% Google storm (5 x 5 mm = 25 mm > 6.35 mm): raw 85%, label shows amount.
        val googleHeavy = hours(tomorrow, google) { h -> if (h in 8..12) 85 to 5f else 10 to 0f }
        val gHeavyCol = column(row(google, googleHeavy), googleHeavy, source = google)
        assertEquals(85, gHeavyCol.dayPrecipProbability)
        assertEquals(DailyRainLabels.formatPrecipAmount(25f), gHeavyCol.dailyRainLabelText)
        assertEquals("8am", gHeavyCol.dailyRainPeakLabelText)

        // Light 85% Google day (5 x 1 mm = 5 mm <= 6.35 mm): raw 85%, label stays "85%".
        val googleLight = hours(tomorrow, google) { h -> if (h in 8..12) 85 to 1f else 10 to 0f }
        val gLightCol = column(row(google, googleLight), googleLight, source = google)
        assertEquals(85, gLightCol.dayPrecipProbability)
        assertEquals("85%", gLightCol.dailyRainLabelText)

        // Heavy 88% WeatherAPI day (8 x 2 mm = 16 mm > 6.35 mm): raw 88%, label shows amount.
        val wapiHeavy = hours(tomorrow, wapi) { h -> if (h in 8..15) 88 to 2f else 20 to 0f }
        val wHeavyCol = column(row(wapi, wapiHeavy), wapiHeavy, source = wapi)
        assertEquals(88, wHeavyCol.dayPrecipProbability)
        assertEquals(DailyRainLabels.formatPrecipAmount(16f), wHeavyCol.dailyRainLabelText)

        // Same rule applies uniformly to NWS (no source-specific exceptions).
        val nwsHeavy = googleHeavy.map { it.copy(source = nws) }
        val nwsCol = column(row(nws, nwsHeavy), nwsHeavy, source = nws)
        assertEquals(85, nwsCol.dayPrecipProbability)
        assertEquals(DailyRainLabels.formatPrecipAmount(25f), nwsCol.dailyRainLabelText)
    }

    @Test
    fun `beyond stored hours the daily row keeps raw max without combining`() {
        val googleHeavy = hours(tomorrow, google) { h -> if (h in 8..12) 85 to 5f else 10 to 0f }
        val c = column(row(google, googleHeavy), hourly = emptyList(), source = google)
        assertEquals(85, c.dayPrecipProbability)
        assertEquals("85%", c.dailyRainLabelText)
    }

    @Test
    fun `today forecast amount never sets dailyRainMeasuredMm even when actual precipDayMm matches it`() {
        Locale.setDefault(Locale.US)
        // Reproduces desktop 2026-12-29 Tomorrow.io: actual.precipDayMm == 7.874 mm (".31in") from
        // forecast fallback used to match dailyRainLabelText and shrink Today's .31in + 7pm to 0.57x.
        val tioDay = mapOf(
            8 to (0 to 0f), 9 to (40 to 0f), 10 to (0 to 0f), 11 to (0 to 0f),
            12 to (55 to 0f), 13 to (65 to 0.254f), 14 to (70 to 0.508f), 15 to (50 to 0.508f),
            16 to (65 to 0.508f), 17 to (70 to 0.762f), 18 to (85 to 1.778f), 19 to (90 to 3.556f),
        )
        val hourly = hours(today, tio) { h -> tioDay[h] ?: (0 to 0f) }
        val todayActualWithSameMm = com.weatherwidget.data.model.DailyHistory(
            date = today.toEpochDay() * 86_400_000L,
            source = tio,
            locationLat = lat,
            locationLon = lon,
            computedHighTemp = 50f,
            computedLowTemp = 47f,
            condition = "Rain",
            updatedAt = now.atZone(zone).toInstant().toEpochMilli(),
            precipAmountMm = 7.874f,
            precipDayMm = 7.874f,
            precipNightMm = 7.874f,
        )
        val c = DailyColumnBuilder.build(
            date = today, label = "Today", today = today, now = now,
            forecast = row(tio, hourly, date = today), actual = todayActualWithSameMm,
            snapshots = emptyList(), hourly = hourly, currentTemp = 49f,
            displaySourceId = tio, centerLat = lat, centerLon = lon, use24HourClock = false,
        )
        assertEquals(".31in", c.dailyRainLabelText)
        assertEquals("7pm", c.dailyRainPeakLabelText)
        assertEquals("today forecast label must never be sized as a measured gauge reading", null, c.dailyRainMeasuredMm)
        assertEquals("in-progress night before 8am must never be sized as a measured gauge reading", null, c.nightRainMeasuredMm)

        val host = com.weatherwidget.shared.graph.DailyRainLabelLayout.Host { text, _, fontScale ->
            com.weatherwidget.shared.graph.DailyRainLabelLayout.TextSize(text.length * 10f * fontScale, 20f * fontScale, 16f * fontScale)
        }
        val placed = com.weatherwidget.shared.graph.DailyRainLabelLayout.layoutDay(
            host,
            com.weatherwidget.shared.graph.DailyRainLabelLayout.DayInput(
                date = today.toString(),
                rainText = c.dailyRainLabelText!!,
                peakText = c.dailyRainPeakLabelText,
                probability = c.dayPrecipProbability,
                isPast = c.isPast,
                daysFromToday = c.daysFromToday,
                centerX = 100f,
                highLabelTop = 150f,
                snapshotBarTop = null,
                ceiling = 0f,
                pxPerDp = 1f,
                measuredMm = c.dailyRainMeasuredMm,
            ),
            "test",
        )!!
        val expectedForecastScale = DailyRainLabels.rainLabelFontScale(false, 90, 0) * DailyRainLabels.DAY_AMOUNT_FONT_SCALE
        assertEquals(expectedForecastScale, placed.rain.fontScale, 1e-4f)
        assertEquals(expectedForecastScale * DailyRainLabels.RAIN_PEAK_FONT_SCALE, placed.peak!!.fontScale, 1e-4f)
    }
}
