package com.weatherwidget.shared.stats

import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

@Category(ShortDuration::class)
class AccuracyBreakdownTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val lat = 37.417
    private val lon = -122.089

    private fun ms(date: LocalDate, hour: Int, minute: Int = 0): Long =
        date.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun epoch(date: LocalDate): Long = date.toEpochDay() * AccuracyBreakdown.MS_IN_A_DAY

    private fun actual(date: LocalDate, high: Float, low: Float) = DailyHistory(
        date = epoch(date),
        source = WeatherSource.NWS.id,
        locationLat = lat,
        locationLon = lon,
        computedHighTemp = high,
        computedLowTemp = low,
        condition = "Clear",
        updatedAt = ms(date, 23, 59),
    )

    private fun forecast(
        target: LocalDate,
        predictedOn: LocalDate,
        high: Float?,
        low: Float?,
        fetchedAt: Long,
        lastConfirmedAt: Long = fetchedAt,
        isClimateNormal: Boolean = false,
    ) = AccuracyBreakdown.ForecastRow(
        targetDate = epoch(target),
        dateOfPrediction = epoch(predictedOn),
        highTemp = high,
        lowTemp = low,
        fetchedAt = fetchedAt,
        lastConfirmedAt = lastConfirmedAt,
        isClimateNormal = isClimateNormal,
    )

    @Test
    fun `picks same-day morning high at or before 9am and low at or before 1am independently`() {
        val d = LocalDate.of(2026, 12, 7)
        val dMinus1 = d.minusDays(1)
        val rows = listOf(
            // Yesterday evening: valid for both, superseded for low by 01:00
            forecast(d, dMinus1, high = 58f, low = 42f, fetchedAt = ms(dMinus1, 22, 0)),
            // Same-day 01:00: exact low cutoff (wins low), valid for high
            forecast(d, d, high = 58.5f, low = 41f, fetchedAt = ms(d, 1, 0)),
            // Same-day 01:01: after 01:00 (ignored for low), before 09:00 (valid for high)
            forecast(d, d, high = 59f, low = 39f, fetchedAt = ms(d, 1, 1)),
            // Same-day 09:00: exact high cutoff (wins high), ignored for low
            forecast(d, d, high = 60f, low = 38f, fetchedAt = ms(d, 9, 0)),
            // Same-day 09:01: after 09:00 cutoff (ignored for high and low)
            forecast(d, d, high = 64f, low = 37f, fetchedAt = ms(d, 9, 1)),
        )

        val result = AccuracyBreakdown.compute(
            startDate = d,
            endDate = d,
            allExtremes = listOf(actual(d, high = 62f, low = 40f)),
            forecasts = rows,
            gradedSource = WeatherSource.NWS,
            orderedVisibleSources = listOf(WeatherSource.NWS),
            baselineField = AccuracyBaselineField.BLENDED_LOCATION,
            lat = lat,
            lon = lon,
            zone = zone,
        ).single()

        assertEquals(60f, result.forecastHigh, 0.001f)
        assertEquals(41f, result.forecastLow, 0.001f)
        assertEquals(2f, result.highError, 0.001f)
        assertEquals(-1f, result.lowError, 0.001f)
    }

    @Test
    fun `skips day when only post-cutoff forecasts exist`() {
        val d = LocalDate.of(2026, 12, 7)
        val rows = listOf(
            // After 01:00 so low has no pre-cutoff forecast even though high is before 09:00
            forecast(d, d, high = 60f, low = 40f, fetchedAt = ms(d, 8, 30)),
        )

        val result = AccuracyBreakdown.compute(
            startDate = d,
            endDate = d,
            allExtremes = listOf(actual(d, high = 62f, low = 40f)),
            forecasts = rows,
            gradedSource = WeatherSource.NWS,
            orderedVisibleSources = listOf(WeatherSource.NWS),
            baselineField = AccuracyBaselineField.BLENDED_LOCATION,
            lat = lat,
            lon = lon,
            zone = zone,
        )

        assertTrue("Day without a pre-1am low forecast must be skipped", result.isEmpty())
    }

    @Test
    fun `ignores climate normals, degenerate high==low rows, and rows older than 48h`() {
        val d = LocalDate.of(2026, 12, 7)
        val dMinus1 = d.minusDays(1)
        val dMinus4 = d.minusDays(4)
        val rows = listOf(
            // Too old (>48h before midnight cutoff) and not re-confirmed
            forecast(d, dMinus4, high = 55f, low = 35f, fetchedAt = ms(dMinus4, 12, 0)),
            // Climate normal: ignored
            forecast(d, dMinus1, high = 70f, low = 50f, fetchedAt = ms(dMinus1, 20, 0), isClimateNormal = true),
            // Degenerate high == low: ignored
            forecast(d, dMinus1, high = 50f, low = 50f, fetchedAt = ms(dMinus1, 21, 0)),
        )

        val result = AccuracyBreakdown.compute(
            startDate = d,
            endDate = d,
            allExtremes = listOf(actual(d, high = 62f, low = 40f)),
            forecasts = rows,
            gradedSource = WeatherSource.NWS,
            orderedVisibleSources = listOf(WeatherSource.NWS),
            baselineField = AccuracyBaselineField.BLENDED_LOCATION,
            lat = lat,
            lon = lon,
            zone = zone,
        )

        assertTrue(result.isEmpty())
    }

    @Test
    fun `accepts stable forecast first fetched over 48h earlier when re-confirmed within 48h of cutoff`() {
        val d = LocalDate.of(2026, 12, 7)
        val dMinus4 = d.minusDays(4)
        val dMinus1 = d.minusDays(1)
        val rows = listOf(
            forecast(
                target = d,
                predictedOn = dMinus4,
                high = 61f,
                low = 42f,
                fetchedAt = ms(dMinus4, 12, 0),
                lastConfirmedAt = ms(dMinus1, 18, 0),
            ),
        )

        val result = AccuracyBreakdown.compute(
            startDate = d,
            endDate = d,
            allExtremes = listOf(actual(d, high = 62f, low = 40f)),
            forecasts = rows,
            gradedSource = WeatherSource.NWS,
            orderedVisibleSources = listOf(WeatherSource.NWS),
            baselineField = AccuracyBaselineField.BLENDED_LOCATION,
            lat = lat,
            lon = lon,
            zone = zone,
        ).single()

        assertEquals(61f, result.forecastHigh, 0.001f)
        assertEquals(42f, result.forecastLow, 0.001f)
    }

    @Test
    fun `DST spring-forward day still anchors cutoffs at local 09-00 and 01-00`() {
        val springForward = LocalDate.of(2026, 3, 8) // 23-hour local day in America/Los_Angeles
        val prev = springForward.minusDays(1)
        val rows = listOf(
            forecast(springForward, prev, high = 65f, low = 46f, fetchedAt = ms(prev, 23, 30)),
            forecast(springForward, springForward, high = 65.5f, low = 45f, fetchedAt = ms(springForward, 1, 0)),
            forecast(springForward, springForward, high = 67f, low = 44f, fetchedAt = ms(springForward, 8, 59)),
            forecast(springForward, springForward, high = 72f, low = 43f, fetchedAt = ms(springForward, 9, 1)),
        )

        val result = AccuracyBreakdown.compute(
            startDate = springForward,
            endDate = springForward,
            allExtremes = listOf(actual(springForward, high = 68f, low = 46f)),
            forecasts = rows,
            gradedSource = WeatherSource.NWS,
            orderedVisibleSources = listOf(WeatherSource.NWS),
            baselineField = AccuracyBaselineField.BLENDED_LOCATION,
            lat = lat,
            lon = lon,
            zone = zone,
        ).single()

        assertEquals(67f, result.forecastHigh, 0.001f)
        assertEquals(45f, result.forecastLow, 0.001f)
    }
}
