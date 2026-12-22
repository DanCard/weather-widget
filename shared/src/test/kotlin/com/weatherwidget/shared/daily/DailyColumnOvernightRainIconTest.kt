package com.weatherwidget.shared.daily

import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.shared.util.WeatherConditionResolver as R
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

/**
 * Rain-icon tier selection in [com.weatherwidget.shared.util.DailyIconName.resolve] uses the day's
 * own 8am–8pm and 8pm–8am chances when known, rather than the provider's midnight-to-midnight daily
 * max. Overnight rain (00:00–07:00) belongs to the previous night, not the following day
 * (Silurian 2026-12-01: 85% at midnight beside 5% daytime / 0% night showed the 3-drop rain icon).
 */
@Category(ShortDuration::class)
class DailyColumnOvernightRainIconTest {
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.of(2026, 11, 30)
    private val tomorrow = LocalDate.of(2026, 12, 1)
    private val source = "SILURIAN"
    private val lat = 37.417
    private val lon = -122.089

    private fun at(day: LocalDate, h: Int) = day.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

    private fun hourlyForTomorrow(dayPeak: Int, nightPeak: Int): List<HourlyForecast> {
        val overnight = listOf(85, 80, 80, 70, 60, 35, 20, 10)
        return buildList {
            // 00:00–07:00 of tomorrow belongs to tonight's 8pm–8am window, not tomorrow's day.
            overnight.forEachIndexed { h, pop ->
                add(
                    HourlyForecast(
                        dateTime = at(tomorrow, h), temperature = 54f, condition = "Rain",
                        precipProbability = pop, cloudCover = 95, source = source,
                        locationLat = lat, locationLon = lon,
                    ),
                )
            }
            // 08:00–19:00 daytime window of tomorrow.
            for (h in 8..19) {
                val pop = if (h <= 12) dayPeak else 0
                add(
                    HourlyForecast(
                        dateTime = at(tomorrow, h), temperature = 59f,
                        condition = if (pop > 0) "Rain" else "Partly Cloudy",
                        precipProbability = pop, cloudCover = 83, source = source,
                        locationLat = lat, locationLon = lon,
                    ),
                )
            }
            // 20:00–23:00 of tomorrow + 00:00–07:00 of day after = tomorrow's night window.
            for (h in 20..23) {
                add(
                    HourlyForecast(
                        dateTime = at(tomorrow, h), temperature = 54f,
                        condition = if (nightPeak > 0) "Rain" else "Clear",
                        precipProbability = nightPeak, cloudCover = if (nightPeak > 0) 90 else 15,
                        source = source, locationLat = lat, locationLon = lon,
                    ),
                )
            }
        }
    }

    private fun buildTomorrow(dayPeak: Int, nightPeak: Int, withHourly: Boolean = true): DailyColumn {
        val forecast = DailyForecast(
            date = tomorrow.toString(),
            highTemp = 61f,
            lowTemp = 54f,
            condition = "Rain",
            iconToken = "Rain",
            precipProbability = 85,
            source = source,
            noonCloudPercent = 83,
            hourlyDayPrecipMax = if (withHourly) dayPeak else null,
            hourlyNightPrecipMax = if (withHourly) nightPeak else null,
        )
        return DailyColumnBuilder.build(
            date = tomorrow,
            label = "Tue",
            today = today,
            now = today.atTime(21, 30),
            forecast = forecast,
            actual = null,
            snapshots = emptyList(),
            hourly = if (withHourly) hourlyForTomorrow(dayPeak, nightPeak) else emptyList(),
            currentTemp = null,
            displaySourceId = source,
            centerLat = lat,
            centerLon = lon,
            use24HourClock = false,
        ).also { println("tomorrow dayPeak=$dayPeak nightPeak=$nightPeak withHourly=$withHourly -> icon=${it.iconName}") }
    }

    @Test
    fun `overnight 85 percent with 5 percent daytime and 0 percent night shows cloud not 3-drop rain`() {
        val column = buildTomorrow(dayPeak = 5, nightPeak = 0)
        assertEquals(R.IC_MOSTLY_CLOUDY, column.iconName)
    }

    @Test
    fun `overnight 85 percent with 25 percent daytime shows slight chance rain not 3-drop rain`() {
        val column = buildTomorrow(dayPeak = 25, nightPeak = 0)
        assertEquals(R.IC_CLOUDY_SLIGHT_CHANCE_RAIN, column.iconName)
    }

    @Test
    fun `85 percent overnight rain with dry daytime suppresses column icon to cloud`() {
        // Overnight rain belongs to the night label between columns, not the daytime column icon.
        val column = buildTomorrow(dayPeak = 5, nightPeak = 85)
        assertEquals(R.IC_MOSTLY_CLOUDY, column.iconName)
    }

    @Test
    fun `far day without day or night chances falls back to daily precipProbability`() {
        val column = buildTomorrow(dayPeak = 0, nightPeak = 0, withHourly = false)
        assertEquals(R.IC_RAIN, column.iconName)
    }
}
