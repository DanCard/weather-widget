package com.weatherwidget.shared.graph

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.ForecastEvolutionGeometry.EvolutionPoint
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class ForecastEvolutionRainTest {

    @Test
    fun `resolveRainChances prefers hourly max for Silurian and preserves night`() {
        val (day, night) = ForecastEvolutionGeometry.resolveRainChances(
            sourceId = WeatherSource.SILURIAN.id,
            hourlyDayPrecipMax = 45,
            hourlyNightPrecipMax = 25,
            hourlyDayPrecipCombined = 94,
            hourlyNightPrecipCombined = 50,
            daytimePrecipProbability = 45,
            nighttimePrecipProbability = 25,
            precipProbability = 60,
        )
        assertEquals(45, day)
        assertEquals(25, night)
    }

    @Test
    fun `resolveRainChances applies CombinedRainChance for Google at or above threshold`() {
        val (dayAbove, nightAbove) = ForecastEvolutionGeometry.resolveRainChances(
            sourceId = WeatherSource.GOOGLE_WEATHER.id,
            hourlyDayPrecipMax = 85,
            hourlyNightPrecipMax = 85,
            hourlyDayPrecipCombined = 99,
            hourlyNightPrecipCombined = 96,
            daytimePrecipProbability = 85,
            nighttimePrecipProbability = 85,
            precipProbability = 85,
        )
        assertEquals(99, dayAbove)
        assertEquals(96, nightAbove)

        val (dayBelow, nightBelow) = ForecastEvolutionGeometry.resolveRainChances(
            sourceId = WeatherSource.GOOGLE_WEATHER.id,
            hourlyDayPrecipMax = 40,
            hourlyNightPrecipMax = 20,
            hourlyDayPrecipCombined = 88,
            hourlyNightPrecipCombined = 60,
            daytimePrecipProbability = 40,
            nighttimePrecipProbability = 20,
            precipProbability = 40,
        )
        assertEquals(40, dayBelow)
        assertEquals(20, nightBelow)
    }

    @Test
    fun `resolveRainChances falls back to daytime then daily precipProbability when hourly absent`() {
        val (fromDaytime, nightFromPeriod) = ForecastEvolutionGeometry.resolveRainChances(
            sourceId = WeatherSource.NWS.id,
            hourlyDayPrecipMax = null,
            hourlyNightPrecipMax = null,
            hourlyDayPrecipCombined = null,
            hourlyNightPrecipCombined = null,
            daytimePrecipProbability = 30,
            nighttimePrecipProbability = 15,
            precipProbability = 50,
        )
        assertEquals(30, fromDaytime)
        assertEquals(15, nightFromPeriod)

        val (fromDaily, noNight) = ForecastEvolutionGeometry.resolveRainChances(
            sourceId = WeatherSource.TOMORROW_IO.id,
            hourlyDayPrecipMax = null,
            hourlyNightPrecipMax = null,
            hourlyDayPrecipCombined = null,
            hourlyNightPrecipCombined = null,
            daytimePrecipProbability = null,
            nighttimePrecipProbability = null,
            precipProbability = 55,
        )
        assertEquals(55, fromDaily)
        assertEquals(null, noNight)
    }

    @Test
    fun `resolveRainChances clamps out of range values to 0 through 100`() {
        val (day, night) = ForecastEvolutionGeometry.resolveRainChances(
            sourceId = WeatherSource.OPEN_METEO.id,
            hourlyDayPrecipMax = 120,
            hourlyNightPrecipMax = -5,
            hourlyDayPrecipCombined = null,
            hourlyNightPrecipCombined = null,
            daytimePrecipProbability = null,
            nighttimePrecipProbability = null,
            precipProbability = null,
        )
        assertEquals(100, day)
        assertEquals(0, night)
    }

    @Test
    fun `rainSeries bucketizes day and night independently in 4-hour buckets`() {
        val hourMs = ForecastEvolutionGeometry.MILLIS_PER_HOUR
        val base = 1_700_000_000_000L - (1_700_000_000_000L % (4 * hourMs))
        val points = listOf(
            EvolutionPoint("2026-12-01", base + 1 * hourMs, 3, 60f, 45f, WeatherSource.SILURIAN, dayRainChance = 40, nightRainChance = 0),
            EvolutionPoint("2026-12-01", base + 2 * hourMs, 3, 60f, 45f, WeatherSource.SILURIAN, dayRainChance = 55, nightRainChance = null),
            EvolutionPoint("2026-12-02", base + 6 * hourMs, 2, 58f, 46f, WeatherSource.SILURIAN, dayRainChance = 80, nightRainChance = 10),
        )
        val series = ForecastEvolutionGeometry.rainSeries(points)
        assertTrue(series.hasAny)
        assertEquals(listOf(55, 80), series.day.sortedBy { it.fetchedAt }.map { it.dayRainChance })
        assertEquals(listOf(0, 10), series.night.sortedBy { it.fetchedAt }.map { it.nightRainChance })
        assertEquals(listOf(base + 1 * hourMs, base + 2 * hourMs, base + 6 * hourMs, base + 6 * hourMs), series.allTimestamps)
    }

    @Test
    fun `rain chance axis and percent formatting match fixed 0 to 100 scale`() {
        val axis = ForecastEvolutionGeometry.RAIN_CHANCE_AXIS
        assertEquals(0f, axis.niceMin, 0.001f)
        assertEquals(100f, axis.niceMax, 0.001f)
        assertEquals(listOf(0f, 25f, 50f, 75f, 100f), axis.ticks)
        assertEquals(listOf("0%", "25%", "50%", "75%", "100%"), axis.ticks.map { ForecastEvolutionGeometry.formatPercentLabel(it) })
    }

    @Test
    fun `rainSeries trims points older than 7 days before the latest rain snapshot`() {
        val dayMs = 24L * ForecastEvolutionGeometry.MILLIS_PER_HOUR
        val latest = 1_700_000_000_000L
        val points = listOf(
            // 13 days before latest -> trimmed.
            EvolutionPoint("2026-11-21", latest - 13 * dayMs, 13, 60f, 42f, WeatherSource.SILURIAN, dayRainChance = 5, nightRainChance = 95),
            // Just over 7 days before latest -> trimmed.
            EvolutionPoint("2026-11-26", latest - 7 * dayMs - 1_000L, 8, 60f, 42f, WeatherSource.SILURIAN, dayRainChance = 0, nightRainChance = 0),
            // Exactly 7 days before latest -> kept.
            EvolutionPoint("2026-11-26", latest - 7 * dayMs, 7, 59f, 44f, WeatherSource.SILURIAN, dayRainChance = 15, nightRainChance = 0),
            // 2 days before latest -> kept.
            EvolutionPoint("2026-12-01", latest - 2 * dayMs, 2, 57f, 46f, WeatherSource.SILURIAN, dayRainChance = 65, nightRainChance = 5),
            // Latest -> kept.
            EvolutionPoint("2026-12-03", latest, 1, 56f, 46f, WeatherSource.SILURIAN, dayRainChance = 80, nightRainChance = 0),
        )
        val series = ForecastEvolutionGeometry.rainSeries(points)
        assertEquals(listOf(15, 65, 80), series.day.sortedBy { it.fetchedAt }.map { it.dayRainChance })
        assertEquals(listOf(0, 5, 0), series.night.sortedBy { it.fetchedAt }.map { it.nightRainChance })
    }

    @Test
    fun `rainSeries keeps recent fetches even for a target day more than 7 days in the future`() {
        val dayMs = 24L * ForecastEvolutionGeometry.MILLIS_PER_HOUR
        val latest = 1_700_000_000_000L
        val points = listOf(
            EvolutionPoint("2026-12-01", latest - 2 * dayMs, 12, 60f, 45f, WeatherSource.SILURIAN, dayRainChance = 20, nightRainChance = 0),
            EvolutionPoint("2026-12-03", latest, 10, 58f, 44f, WeatherSource.SILURIAN, dayRainChance = 45, nightRainChance = 10),
        )
        val series = ForecastEvolutionGeometry.rainSeries(points)
        assertEquals(listOf(20, 45), series.day.sortedBy { it.fetchedAt }.map { it.dayRainChance })
        assertEquals(listOf(0, 10), series.night.sortedBy { it.fetchedAt }.map { it.nightRainChance })
    }

    @Test
    fun `shouldShowRainEvolution is true only in Evolution mode with rain data`() {
        assertTrue(ForecastComparisonViewLogic.shouldShowRainEvolution(isErrorMode = false, hasRainPoints = true))
        assertFalse(ForecastComparisonViewLogic.shouldShowRainEvolution(isErrorMode = true, hasRainPoints = true))
        assertFalse(ForecastComparisonViewLogic.shouldShowRainEvolution(isErrorMode = false, hasRainPoints = false))
        assertFalse(ForecastComparisonViewLogic.shouldShowRainEvolution(isErrorMode = true, hasRainPoints = false))
    }

    @Test
    fun `rain legend and night span labels show preceding evening through morning`() {
        val fri = java.time.LocalDate.of(2026, 12, 25)
        assertEquals("Day (Fri 8a–8p)", ForecastEvolutionGeometry.rainDayLegendLabel(fri, use24HourClock = false, locale = java.util.Locale.US))
        assertEquals("Night (Thu 8p–Fri 8a)", ForecastEvolutionGeometry.rainNightLegendLabel(fri, use24HourClock = false, locale = java.util.Locale.US))
        assertEquals("Thu 8pm–Fri 8am", ForecastEvolutionGeometry.nightWindowSpanLabel(fri, use24HourClock = false, locale = java.util.Locale.US))

        assertEquals("Day (Fri 08:00–20:00)", ForecastEvolutionGeometry.rainDayLegendLabel(fri, use24HourClock = true, locale = java.util.Locale.UK))
        assertEquals("Night (Thu 20:00–Fri 08:00)", ForecastEvolutionGeometry.rainNightLegendLabel(fri, use24HourClock = true, locale = java.util.Locale.UK))
        assertEquals("Thu 20:00–Fri 08:00", ForecastEvolutionGeometry.nightWindowSpanLabel(fri, use24HourClock = true, locale = java.util.Locale.UK))
    }
}
