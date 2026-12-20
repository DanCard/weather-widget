package com.weatherwidget.shared.graph

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.ForecastEvolutionGeometry.EvolutionPoint
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    /** Fold 4, Oct 8, Open-Meteo (fallback cutoffs without coords: 12:00 high, 02:00 low). */
    @Test
    fun `fold oct 8 keeps only pre-5h-cutoff fetches when fresh prior exists (02_00 low, 12_00 high fallback)`() {
        val prior = point(at(oct8.minusDays(1), 20, 5), 77f, 58f) // 5h55m before 02:00 (fresh <= 8h)
        val early = point(at(oct8, 2, 29), 79.5f, 57.2f)
        val morning = point(at(oct8, 10, 30), 81.5f, 57.5f) // before 12:00 fallback high cutoff
        val postHigh = point(at(oct8, 12, 30), 82.0f, 57.7f) // after 12:00 fallback high cutoff
        val hindcast = point(at(oct8, 15, 50), 82.4f, 57.8f)

        val result = apply(listOf(prior, early, morning, postHigh, hindcast), at(oct8, 14, 15), at(oct8, 6, 55))

        assertEquals(
            listOf(
                prior,
                early.copy(lowTemp = null), // 02:29 is after 02:00 low cutoff, before 12:00 high cutoff
                morning.copy(lowTemp = null), // 10:30 is before 12:00 high cutoff
            ),
            result,
        )
    }

    @Test
    fun `sides are cut independently at 02_00 low and 12_00 high fallback`() {
        val betweenCutoffs = point(at(oct8, 7), 81f, 57f)

        val result = apply(listOf(betweenCutoffs), at(oct8, 14, 15), at(oct8, 6, 55))

        assertEquals(listOf(point(at(oct8, 7), 81f, null)), result)
    }

    @Test
    fun `fixed cutoff wins when the extreme came later and a fresh prior exists`() {
        val freshLowPrior = point(at(oct8.minusDays(1), 21, 0), 79f, 56f)
        val lateLow = point(at(oct8, 6, 30), 81f, 57f)
        val result = apply(listOf(freshLowPrior, lateLow), at(oct8, 14, 15), at(oct8, 6, 55))

        assertEquals(listOf(freshLowPrior, point(at(oct8, 6, 30), 81f, null)), result)
    }

    @Test
    fun `missing or stale prior over 8h before cutoff includes single earliest pre-extreme post-cutoff point`() {
        // Stale prior at D-1 17:00 is 9h before 02:00 low cutoff and 19h before 12:00 high cutoff.
        val stalePrior = point(at(oct8.minusDays(1), 17, 0), 77f, 58f)
        val firstAfterLow = point(at(oct8, 3, 0), 79f, 57.2f) // earliest pre-06:55 low stand-in; also fresh high prior? (9h before 12:00 -> stale!)
        val secondAfterLow = point(at(oct8, 5, 0), null, 56.5f) // later pre-06:55 low -> dropped!
        val firstAfterHigh = point(at(oct8, 13, 0), 81.5f, null) // earliest pre-14:15 high stand-in -> kept!
        val secondAfterHigh = point(at(oct8, 14, 0), 82.0f, null) // later pre-14:15 high -> dropped!
        val postExtreme = point(at(oct8, 15, 0), 83.0f, 55.0f) // after both extremes -> dropped!

        val result = apply(
            listOf(stalePrior, firstAfterLow, secondAfterLow, firstAfterHigh, secondAfterHigh, postExtreme),
            highAt = at(oct8, 14, 15),
            lowAt = at(oct8, 6, 55),
        )

        assertEquals(
            listOf(
                stalePrior,
                firstAfterLow, // both high (<=12:00) and low (earliest pre-extreme fallback) survive
                firstAfterHigh, // earliest pre-extreme high fallback survives
            ),
            result,
        )
    }

    @Test
    fun `points treats pre-cutoff row re-confirmed within 8h of cutoff as fresh and drops post-cutoff updates`() {
        val reconfirmedPrior = ForecastEvolutionCutoff.Row(
            dateOfPredictionMs = oct8.minusDays(1).toEpochDay() * 86_400_000L,
            fetchedAt = at(oct8.minusDays(1), 16, 0), // 10h before 02:00, 20h before 12:00
            highTemp = 78f,
            lowTemp = 56f,
            sourceId = WeatherSource.OPEN_METEO.id,
            lastConfirmedAt = at(oct8, 4, 0), // confirmed across 02:00 cutoff & within 8h of 12:00
        )
        val postLow = ForecastEvolutionCutoff.Row(
            dateOfPredictionMs = oct8.toEpochDay() * 86_400_000L,
            fetchedAt = at(oct8, 5, 0),
            highTemp = null,
            lowTemp = 54f,
            sourceId = WeatherSource.OPEN_METEO.id,
        )
        val postHigh = ForecastEvolutionCutoff.Row(
            dateOfPredictionMs = oct8.toEpochDay() * 86_400_000L,
            fetchedAt = at(oct8, 13, 0),
            highTemp = 82f,
            lowTemp = null,
            sourceId = WeatherSource.OPEN_METEO.id,
        )

        val result = ForecastEvolutionCutoff.points(
            listOf(reconfirmedPrior, postLow, postHigh),
            oct8,
            highReachedAt = at(oct8, 14, 15),
            lowReachedAt = at(oct8, 6, 55),
            zone = zone,
        )

        assertEquals(2, result.size)
        // p1 at D-1 16:00 keeps both high & low; p2 at 04:00 keeps high (<= 12:00) and drops low (> 02:00)
        assertEquals(at(oct8.minusDays(1), 16, 0), result[0].fetchedAt)
        assertEquals(78f, result[0].highTemp)
        assertEquals(56f, result[0].lowTemp)
        assertEquals(at(oct8, 4, 0), result[1].fetchedAt)
        assertEquals(78f, result[1].highTemp)
        assertEquals(null, result[1].lowTemp)
    }

    @Test
    fun `today cuts off cheating hours even when extreme times are null`() {
        val beforeTwoAm = point(at(oct8, 1, 59), 80f, 56f)
        val atTwoAm = point(at(oct8, 2, 0), 80.5f, 56.5f)
        val afterTwoAm = point(at(oct8, 2, 1), 80.7f, 56.7f)
        val noon = point(at(oct8, 12, 0), 81f, 57f)
        val afterNoon = point(at(oct8, 12, 1), 82f, 58f)

        val result = apply(listOf(beforeTwoAm, atTwoAm, afterTwoAm, noon, afterNoon), null, null)

        assertEquals(
            listOf(
                beforeTwoAm,
                atTwoAm,
                afterTwoAm.copy(lowTemp = null),
                noon.copy(lowTemp = null),
            ),
            result,
        )
    }

    @Test
    fun `solar coordinates shift temperature evolution cutoffs with season`() {
        val mvLat = 37.417
        val mvLon = -122.089
        val dec = LocalDate.of(2026, 12, 13)
        val decHighCut = com.weatherwidget.shared.stats.AccuracyBreakdown.highCutoffMs(dec, zone, mvLat, mvLon)
        val decLowCut = com.weatherwidget.shared.stats.AccuracyBreakdown.lowCutoffMs(dec, zone, mvLat, mvLon)
        val atLow = point(decLowCut, 55f, 40f).copy(forecastDate = dec.toString())
        val afterLow = point(decLowCut + 60_000L, 56f, 39f).copy(forecastDate = dec.toString())
        val atHigh = point(decHighCut, 57f, 38f).copy(forecastDate = dec.toString())
        val afterHigh = point(decHighCut + 60_000L, 58f, 37f).copy(forecastDate = dec.toString())

        val result = ForecastEvolutionCutoff.apply(
            listOf(atLow, afterLow, atHigh, afterHigh),
            targetDate = dec,
            highReachedAt = null,
            lowReachedAt = null,
            zone = zone,
            lat = mvLat,
            lon = mvLon,
        )
        assertEquals(listOf(atLow, afterLow.copy(lowTemp = null), atHigh.copy(lowTemp = null)), result)
    }

    @Test
    fun `early morning high before 10_00 drops fetches after the peak`() {
        val beforePeak = point(at(oct8, 4), 81f, null)
        val afterPeak = point(at(oct8, 7), 82f, null)

        val result = apply(listOf(beforePeak, afterPeak), at(oct8, 5, 30), null)

        assertEquals(listOf(beforePeak), result)
    }

    @Test
    fun `a fetch at the exact 10_00 fallback high cutoff is still a forecast`() {
        val atCutoff = point(at(oct8, 10, 0), 82f, null)

        assertEquals(listOf(atCutoff), apply(listOf(atCutoff), at(oct8, 14, 15), null))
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
    fun `points drops confirmation point when lastConfirmedAt is after 12_00 fallback high cutoff`() {
        val row = ForecastEvolutionCutoff.Row(
            dateOfPredictionMs = oct8.toEpochDay() * 86_400_000L,
            fetchedAt = at(oct8, 8),
            highTemp = 80f,
            lowTemp = null,
            sourceId = WeatherSource.NWS.id,
            lastConfirmedAt = at(oct8, 13), // after 12:00 fallback high cutoff
        )

        val points = ForecastEvolutionCutoff.points(listOf(row), oct8, null, null, zone)

        assertEquals(1, points.size)
        assertEquals(at(oct8, 8), points.single().fetchedAt)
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
            fetchedAt = at(oct8, 8),
            highTemp = 72f,
            lowTemp = 54f,
            sourceId = WeatherSource.SILURIAN.id,
            hourlyDayPrecipMax = 65,
            hourlyNightPrecipMax = 20,
        )
        val afterHighBeforeDayRain = ForecastEvolutionCutoff.Row(
            dateOfPredictionMs = oct8.toEpochDay() * 86_400_000L,
            fetchedAt = at(oct8, 13, 0),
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
        // 08:00: high + dayRain + nightRain survive; low cut off (after 07:00 fallback sunrise).
        assertEquals(72f, result[0].highTemp)
        assertEquals(null, result[0].lowTemp)
        assertEquals(65, result[0].dayRainChance)
        assertEquals(20, result[0].nightRainChance)
        // 13:00: high cut off at 12:00 (08:00 is a fresh prior <= 8h before 12:00), both rain chances still open.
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

    @Test
    fun `today cutoff warning shows only for today`() {
        assertTrue(ForecastComparisonViewLogic.shouldShowTodayCutoffWarning(oct8, today = oct8))
        assertFalse(ForecastComparisonViewLogic.shouldShowTodayCutoffWarning(oct8.minusDays(1), today = oct8))
        assertFalse(ForecastComparisonViewLogic.shouldShowTodayCutoffWarning(oct8.plusDays(1), today = oct8))
    }
}
