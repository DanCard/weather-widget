package com.weatherwidget.shared.graph

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.ForecastEvolutionGeometry.EvolutionPoint
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

@Category(ShortDuration::class)
class ForecastEvolutionCutoffTest {

    private val zone = ZoneId.of("America/Los_Angeles")
    private val oct8 = LocalDate.of(2026, 10, 8)

    private fun at(date: LocalDate, h: Int, m: Int = 0): Long =
        LocalDateTime.of(date, LocalTime.of(h, m)).atZone(zone).toInstant().toEpochMilli()

    private fun point(fetchedAt: Long, high: Float?, low: Float?) = EvolutionPoint(
        forecastDate = "2026-10-08",
        fetchedAt = fetchedAt,
        daysAhead = 0,
        highTemp = high,
        lowTemp = low,
        source = WeatherSource.OPEN_METEO,
    )

    private fun apply(points: List<EvolutionPoint>, highAt: Long?, lowAt: Long?) =
        ForecastEvolutionCutoff.apply(points, oct8, highAt, lowAt, zone)

    /** Fold 4, Oct 8, Open-Meteo: high reached 14:15, low 06:55. */
    @Test
    fun `fold oct 8 keeps only the pre-extreme fetches`() {
        val prior = point(at(oct8.minusDays(1), 17, 5), 77f, 58f)
        val early = point(at(oct8, 2, 29), 79.5f, 57.2f)
        val hindcast = point(at(oct8, 15, 50), 82.4f, 57.8f)
        val carried = point(at(oct8, 21, 4), 82.4f, 57.8f)

        val result = apply(listOf(prior, early, hindcast, carried), at(oct8, 14, 15), at(oct8, 6, 55))

        assertEquals(listOf(prior, early), result)
    }

    @Test
    fun `sides are cut independently`() {
        val afterLowBeforeHigh = point(at(oct8, 10), 81f, 57f)

        val result = apply(listOf(afterLowBeforeHigh), at(oct8, 14, 15), at(oct8, 6, 55))

        assertEquals(listOf(point(at(oct8, 10), 81f, null)), result)
    }

    @Test
    fun `fixed cutoff wins when the extreme came later - post-cutoff rows are carried copies`() {
        // Low reached 06:55; a 06:30 row's low is the writer's copy of the pre-06:00 value.
        val result = apply(listOf(point(at(oct8, 6, 30), 81f, 57f)), at(oct8, 14, 15), at(oct8, 6, 55))

        assertEquals(listOf(point(at(oct8, 6, 30), 81f, null)), result)
    }

    @Test
    fun `settled today high drops fetches after the peak but keeps earlier ones`() {
        val beforePeak = point(at(oct8, 12), 81f, null)
        val afterPeak = point(at(oct8, 15), 82f, null)

        val result = apply(listOf(beforePeak, afterPeak), at(oct8, 14, 15), null)

        assertEquals(listOf(beforePeak), result)
    }

    @Test
    fun `unknown extreme time falls back to the fixed cutoffs`() {
        val beforeLow = point(at(oct8, 5, 59), 80f, 56f)
        val midday = point(at(oct8, 12), 80f, 56f)
        val evening = point(at(oct8, 16), 80f, 56f)

        val result = apply(listOf(beforeLow, midday, evening), null, null)

        assertEquals(listOf(beforeLow, point(at(oct8, 12), 80f, null)), result)
    }

    @Test
    fun `a fetch at the exact extreme time is still a forecast`() {
        val atHigh = point(at(oct8, 14, 15), 82f, null)

        assertEquals(listOf(atHigh), apply(listOf(atHigh), at(oct8, 14, 15), null))
    }

    @Test
    fun `a future day is untouched`() {
        val points = listOf(point(at(oct8.minusDays(2), 21), 80f, 56f), point(at(oct8.minusDays(1), 22), 81f, 57f))

        assertEquals(points, apply(points, null, null))
    }

    @Test
    fun `points synthesizes a confirmation point when lastConfirmedAt is greater than fetchedAt`() {
        val row = ForecastEvolutionCutoff.Row(
            dateOfPredictionMs = oct8.minusDays(1).toEpochDay() * 86_400_000L,
            fetchedAt = at(oct8.minusDays(1), 10),
            highTemp = 80f,
            lowTemp = 55f,
            sourceId = WeatherSource.NWS.id,
            lastConfirmedAt = at(oct8.minusDays(1), 18),
        )

        val points = ForecastEvolutionCutoff.points(listOf(row), oct8, null, null, zone)

        assertEquals(2, points.size)
        assertEquals(at(oct8.minusDays(1), 10), points[0].fetchedAt)
        assertEquals(at(oct8.minusDays(1), 18), points[1].fetchedAt)
        assertEquals(80f, points[1].highTemp)
        assertEquals(55f, points[1].lowTemp)
    }

    @Test
    fun `points drops confirmation point when lastConfirmedAt is after extreme cutoff`() {
        val row = ForecastEvolutionCutoff.Row(
            dateOfPredictionMs = oct8.toEpochDay() * 86_400_000L,
            fetchedAt = at(oct8, 14),
            highTemp = 80f,
            lowTemp = null,
            sourceId = WeatherSource.NWS.id,
            lastConfirmedAt = at(oct8, 18), // after 16:00 high cutoff
        )

        val points = ForecastEvolutionCutoff.points(listOf(row), oct8, null, null, zone)

        assertEquals(1, points.size)
        assertEquals(at(oct8, 14), points.single().fetchedAt)
    }

    @Test
    fun `points does not duplicate when lastConfirmedAt is null or equal to fetchedAt`() {
        val rowNull = ForecastEvolutionCutoff.Row(
            dateOfPredictionMs = oct8.minusDays(1).toEpochDay() * 86_400_000L,
            fetchedAt = at(oct8.minusDays(1), 10),
            highTemp = 80f,
            lowTemp = 55f,
            sourceId = WeatherSource.NWS.id,
            lastConfirmedAt = null,
        )
        val rowEqual = rowNull.copy(lastConfirmedAt = at(oct8.minusDays(1), 10))

        val pointsNull = ForecastEvolutionCutoff.points(listOf(rowNull), oct8, null, null, zone)
        val pointsEqual = ForecastEvolutionCutoff.points(listOf(rowEqual), oct8, null, null, zone)

        assertEquals(1, pointsNull.size)
        assertEquals(1, pointsEqual.size)
    }

    @Test
    fun `day rain chance cuts off at 20_00 while night rain chance survives past 20_00`() {
        val beforeHigh = ForecastEvolutionCutoff.Row(
            dateOfPredictionMs = oct8.toEpochDay() * 86_400_000L,
            fetchedAt = at(oct8, 12),
            highTemp = 72f,
            lowTemp = 54f,
            sourceId = WeatherSource.SILURIAN.id,
            hourlyDayPrecipMax = 65,
            hourlyNightPrecipMax = 20,
        )
        val afterHighBeforeDayRain = ForecastEvolutionCutoff.Row(
            dateOfPredictionMs = oct8.toEpochDay() * 86_400_000L,
            fetchedAt = at(oct8, 17, 30),
            highTemp = 73f,
            lowTemp = 54f,
            sourceId = WeatherSource.SILURIAN.id,
            hourlyDayPrecipMax = 75,
            hourlyNightPrecipMax = 30,
        )
        val afterDayRain = ForecastEvolutionCutoff.Row(
            dateOfPredictionMs = oct8.toEpochDay() * 86_400_000L,
            fetchedAt = at(oct8, 20, 15),
            highTemp = 73f,
            lowTemp = 54f,
            sourceId = WeatherSource.SILURIAN.id,
            hourlyDayPrecipMax = 80,
            hourlyNightPrecipMax = 40,
        )

        val result = ForecastEvolutionCutoff.points(
            listOf(beforeHigh, afterHighBeforeDayRain, afterDayRain),
            oct8,
            highReachedAt = null,
            lowReachedAt = null,
            zone = zone,
        )

        assertEquals(3, result.size)
        // 12:00: high + dayRain + nightRain survive; low cut off at 06:00.
        assertEquals(72f, result[0].highTemp)
        assertEquals(null, result[0].lowTemp)
        assertEquals(65, result[0].dayRainChance)
        assertEquals(20, result[0].nightRainChance)
        // 17:30: temp cut off at 16:00, both rain chances still open.
        assertEquals(null, result[1].highTemp)
        assertEquals(null, result[1].lowTemp)
        assertEquals(75, result[1].dayRainChance)
        assertEquals(30, result[1].nightRainChance)
        // 20:15: day rain cut off at 20:00, night rain still open until next 08:00.
        assertEquals(null, result[2].highTemp)
        assertEquals(null, result[2].dayRainChance)
        assertEquals(40, result[2].nightRainChance)
    }

    @Test
    fun `lastConfirmedAt trailing point carries resolved rain chances`() {
        val row = ForecastEvolutionCutoff.Row(
            dateOfPredictionMs = oct8.minusDays(1).toEpochDay() * 86_400_000L,
            fetchedAt = at(oct8.minusDays(1), 10),
            highTemp = 60f,
            lowTemp = 48f,
            sourceId = WeatherSource.SILURIAN.id,
            lastConfirmedAt = at(oct8.minusDays(1), 16),
            hourlyDayPrecipMax = 80,
            hourlyNightPrecipMax = 10,
        )

        val result = ForecastEvolutionCutoff.points(listOf(row), oct8, null, null, zone)

        assertEquals(2, result.size)
        assertEquals(80, result[0].dayRainChance)
        assertEquals(10, result[0].nightRainChance)
        assertEquals(80, result[1].dayRainChance)
        assertEquals(10, result[1].nightRainChance)
    }
}
