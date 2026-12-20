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
    fun `picks same-day high and low independently using solar 5h-prior cutoffs`() {
        val d = LocalDate.of(2026, 12, 7)
        val dMinus1 = d.minusDays(1)
        val lowCut = AccuracyBreakdown.lowCutoffMs(d, zone, lat, lon)
        val highCut = AccuracyBreakdown.highCutoffMs(d, zone, lat, lon)
        val rows = listOf(
            // Yesterday evening: valid for both, superseded for low by exact lowCut
            forecast(d, dMinus1, high = 58f, low = 42f, fetchedAt = ms(dMinus1, 22, 0)),
            // Exact solar low cutoff (sunrise - 5h): wins low, valid for high
            forecast(d, d, high = 58.5f, low = 41f, fetchedAt = lowCut),
            // 1 min after low cutoff: ignored for low, valid for high
            forecast(d, d, high = 59f, low = 39f, fetchedAt = lowCut + 60_000L),
            // Exact solar high cutoff (sunset - 5h): wins high, ignored for low
            forecast(d, d, high = 60f, low = 38f, fetchedAt = highCut),
            // 1 min after high cutoff: ignored for high and low
            forecast(d, d, high = 64f, low = 37f, fetchedAt = highCut + 60_000L),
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
    fun `solar cutoffs shift with season and fall back to fixed 12-00 and 02-00 when polar or coordinates absent`() {
        val dec = LocalDate.of(2026, 12, 13)
        val jun = LocalDate.of(2026, 6, 21)

        val decHigh = AccuracyBreakdown.highCutoffLocalTime(dec, zone, lat, lon)
        val decLow = AccuracyBreakdown.lowCutoffLocalTime(dec, zone, lat, lon)
        val junHigh = AccuracyBreakdown.highCutoffLocalTime(jun, zone, lat, lon)
        val junLow = AccuracyBreakdown.lowCutoffLocalTime(jun, zone, lat, lon)
        println("Solar 5h cutoffs MV: Dec=($decHigh, $decLow) Jun=($junHigh, $junLow)")

        // Winter (Dec 13): sunrise ~07:14 -> low ~02:14; sunset ~16:51 -> high ~11:51
        assertEquals(11, decHigh.hour)
        assertTrue("Dec MV high cutoff should be ~11:48..11:55, got $decHigh", decHigh.minute in 48..55)
        assertEquals(2, decLow.hour)
        // Summer (Jun 21): sunrise ~05:48 -> low ~00:48; sunset ~20:32 -> high ~15:32
        assertEquals(15, junHigh.hour)
        assertTrue("Jun MV high cutoff should be ~15:28..15:36, got $junHigh", junHigh.minute in 28..36)
        assertEquals(0, junLow.hour)
        assertTrue("Summer high cutoff is ~3.5h later than winter", junHigh.toSecondOfDay() - decHigh.toSecondOfDay() > 12_000)
        assertTrue("Summer low cutoff is ~1.5h earlier than winter", decLow.toSecondOfDay() - junLow.toSecondOfDay() > 5_000)

        // Null coordinates -> fixed fallback 12:00 / 02:00
        assertEquals(java.time.LocalTime.of(12, 0), AccuracyBreakdown.highCutoffLocalTime(dec, zone, null, null))
        assertEquals(java.time.LocalTime.of(2, 0), AccuracyBreakdown.lowCutoffLocalTime(dec, zone, null, null))

        // Polar midnight sun (Tromsø 69.6°N in June) -> fixed fallback 12:00 / 02:00
        val oslo = ZoneId.of("Europe/Oslo")
        assertEquals(java.time.LocalTime.of(12, 0), AccuracyBreakdown.highCutoffLocalTime(jun, oslo, 69.6492, 18.9553))
        assertEquals(java.time.LocalTime.of(2, 0), AccuracyBreakdown.lowCutoffLocalTime(jun, oslo, 69.6492, 18.9553))
    }

    @Test
    fun `typicalHighInstant is sunset and highCutoffMs is sunset minus 5h symmetrically with sunrise`() {
        val cases = listOf(
            Triple(LocalDate.of(2026, 12, 14), 37.4166, -122.0889), // Mountain View winter
            Triple(LocalDate.of(2026, 10, 15), 37.4166, -122.0889), // Mountain View fall
            Triple(LocalDate.of(2026, 6, 21), 37.4166, -122.0889),  // Mountain View summer
            Triple(LocalDate.of(2026, 6, 21), 33.6452, -111.9113),  // Scottsdale summer
            Triple(LocalDate.of(2026, 12, 14), 47.6062, -122.3321), // Seattle winter
            Triple(LocalDate.of(2026, 6, 21), 47.6062, -122.3321),  // Seattle summer
        )
        for ((date, cLat, cLon) in cases) {
            val sunset = com.weatherwidget.util.SunPositionUtils.sunsetInstant(date, cLat, cLon)!!
            val sunrise = com.weatherwidget.util.SunPositionUtils.sunriseInstant(date, cLat, cLon)!!
            assertEquals("typicalHighInstant = sunset for $date @ $cLat,$cLon", sunset, AccuracyBreakdown.typicalHighInstant(date, cLat, cLon))
            assertEquals("typicalLowInstant = sunrise for $date @ $cLat,$cLon", sunrise, AccuracyBreakdown.typicalLowInstant(date, cLat, cLon))
            assertEquals("highCutoffMs = sunset - 5h for $date @ $cLat,$cLon", sunset.minusSeconds(5 * 3_600L).toEpochMilli(), AccuracyBreakdown.highCutoffMs(date, zone, cLat, cLon))
            assertEquals("lowCutoffMs = sunrise - 5h for $date @ $cLat,$cLon", sunrise.minusSeconds(5 * 3_600L).toEpochMilli(), AccuracyBreakdown.lowCutoffMs(date, zone, cLat, cLon))
        }

        // Dec 20 Mountain View: sunset ~16:53 -> sunset-5h ~11:53; sunrise ~07:18 -> sunrise-5h ~02:18.
        val dec20 = LocalDate.of(2026, 12, 20)
        val dec20HighCut = AccuracyBreakdown.highCutoffMs(dec20, zone, 37.417, -122.089)
        assertTrue("11:50 must be before Dec 20 MV sunset-5h cutoff", ms(dec20, 11, 50) <= dec20HighCut)
        assertTrue("12:00 must be after Dec 20 MV sunset-5h cutoff", ms(dec20, 12, 0) > dec20HighCut)
    }

    @Test
    fun `missing or stale prior over 8h before cutoff falls back symmetrically to earliest pre-extreme fetch`() {
        val d = LocalDate.of(2026, 12, 7)
        val dMinus1 = d.minusDays(1)
        val lowCut = AccuracyBreakdown.lowCutoffMs(d, zone, lat, lon)
        val highCut = AccuracyBreakdown.highCutoffMs(d, zone, lat, lon)
        val hourMs = 3_600_000L
        val rows = listOf(
            // Both pre-cutoff rows are > 8 h before their respective cutoffs (stale)
            forecast(d, dMinus1, high = 55f, low = 44f, fetchedAt = lowCut - 10 * hourMs),
            // Earliest post-low-cutoff pre-sunrise fetch (+1 h) and a later pre-sunrise fetch (+3 h)
            forecast(d, d, high = null, low = 41.5f, fetchedAt = lowCut + hourMs),
            forecast(d, d, high = null, low = 39.0f, fetchedAt = lowCut + 3 * hourMs),
            // Earliest post-high-cutoff pre-sunset fetch (+1 h) and a later pre-sunset fetch (+3 h)
            forecast(d, d, high = 61.5f, low = null, fetchedAt = highCut + hourMs),
            forecast(d, d, high = 64.0f, low = null, fetchedAt = highCut + 3 * hourMs),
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

        assertEquals("earliest pre-sunset fallback wins when high prior is > 8h stale", 61.5f, result.forecastHigh, 0.001f)
        assertEquals("earliest pre-sunrise fallback wins when low prior is > 8h stale", 41.5f, result.forecastLow, 0.001f)
    }

    @Test
    fun `fresh prior within 8h of cutoff blocks post-cutoff fallback symmetrically for high and low`() {
        val d = LocalDate.of(2026, 12, 7)
        val dMinus1 = d.minusDays(1)
        val lowCut = AccuracyBreakdown.lowCutoffMs(d, zone, lat, lon)
        val highCut = AccuracyBreakdown.highCutoffMs(d, zone, lat, lon)
        val hourMs = 3_600_000L
        val rows = listOf(
            // Fresh low prior (7h before lowCut <= 8h)
            forecast(d, dMinus1, high = 58f, low = 42f, fetchedAt = lowCut - 7 * hourMs),
            // Fresh high prior (7h before highCut <= 8h)
            forecast(d, d, high = 60f, low = 39f, fetchedAt = highCut - 7 * hourMs),
            // Post-cutoff pre-extreme fetches must be ignored because fresh priors exist
            forecast(d, d, high = 65f, low = 37f, fetchedAt = highCut + hourMs),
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
        assertEquals(42f, result.forecastLow, 0.001f)
    }

    @Test
    fun `post-extreme hindcasts are never accepted even when pre-cutoff data is missing`() {
        val d = LocalDate.of(2026, 12, 7)
        val rows = listOf(
            // 08:30 is AFTER sunrise (~07:10), so it is a post-sunrise low hindcast (rejected)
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

        assertTrue("Day with only a post-sunrise low hindcast must be skipped", result.isEmpty())
    }

    @Test
    fun `ignores climate normals, degenerate high==low rows, and rows older than 48h`() {
        val d = LocalDate.of(2026, 12, 7)
        val dMinus1 = d.minusDays(1)
        val dMinus4 = d.minusDays(4)
        val rows = listOf(
            // Too old (>48h before low cutoff) and not re-confirmed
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
    fun `DST spring-forward day anchors solar 5h-prior cutoffs cleanly`() {
        val springForward = LocalDate.of(2026, 3, 8) // 23-hour local day in America/Los_Angeles
        val prev = springForward.minusDays(1)
        val lowCut = AccuracyBreakdown.lowCutoffMs(springForward, zone, lat, lon)
        val highCut = AccuracyBreakdown.highCutoffMs(springForward, zone, lat, lon)
        val rows = listOf(
            forecast(springForward, prev, high = 65f, low = 46f, fetchedAt = ms(prev, 23, 30)),
            forecast(springForward, springForward, high = 65.5f, low = 45f, fetchedAt = lowCut),
            forecast(springForward, springForward, high = 67f, low = 44f, fetchedAt = highCut - 60_000L),
            forecast(springForward, springForward, high = 72f, low = 43f, fetchedAt = highCut + 60_000L),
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
