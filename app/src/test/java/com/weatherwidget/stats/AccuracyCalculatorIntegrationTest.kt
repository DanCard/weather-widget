package com.weatherwidget.stats

import com.weatherwidget.data.local.DailyHistoryEntity
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.testutil.TestData.dateEpoch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import com.weatherwidget.test.category.LongDuration
import org.junit.experimental.categories.Category



/**
 * Integration tests for AccuracyCalculator using a real in-memory Room database.
 *
 * Each test inserts DailyHistoryEntity (actuals) and ForecastEntity (1-day-ahead snapshot),
 * then verifies that getDailyAccuracyBreakdown() and calculateAccuracy() return correct values.
 */
@RunWith(RobolectricTestRunner::class)
@Category(LongDuration::class)
class AccuracyCalculatorIntegrationTest {

    private lateinit var db: WeatherDatabase
    private lateinit var calculator: AccuracyCalculator

    private val lat = 37.42
    private val lon = -122.08
    private val today = LocalDate.now()

    @Before
    fun setup() {
        db = TestDatabase.create()
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        calculator = AccuracyCalculator(
            db.forecastDao(),
            db.dailyHistoryDao(),
            com.weatherwidget.widget.WidgetStateManager(context),
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private fun dateStr(daysAgo: Int): String =
        today.minusDays(daysAgo.toLong()).format(DateTimeFormatter.ISO_LOCAL_DATE)

    private suspend fun insertExtreme(
        date: String,
        source: WeatherSource,
        computedHighTemp: Float,
        computedLowTemp: Float,
        condition: String = "Clear",
    ) {
        db.dailyHistoryDao().insertAll(
            listOf(
                DailyHistoryEntity(
                    date = dateEpoch(date),
                    source = source.id,
                    locationLat = lat,
                    locationLon = lon,
                    computedHighTemp = computedHighTemp,
                    computedLowTemp = computedLowTemp,
                    condition = condition,
                    updatedAt = System.currentTimeMillis(),
                ),
            ),
        )
    }

    /**
     * Inserts a forecast snapshot. [targetDate] is the day being predicted, [forecastDate] is the
     * day the snapshot was captured. Defaults [fetchedAt] to 18:00 local on [forecastDate] so
     * D−1 snapshots sit before both the solar 5h-prior low and high cutoffs on [targetDate].
     */
    private suspend fun insertForecastSnapshot(
        targetDate: String,
        forecastDate: String,
        source: WeatherSource,
        highTemp: Float,
        lowTemp: Float,
        fetchedAt: Long = LocalDate.parse(forecastDate)
            .atTime(18, 0)
            .atZone(java.time.ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli(),
        lastConfirmedAt: Long = fetchedAt,
    ) {
        db.forecastDao().insertAll(
            listOf(
                ForecastEntity(
                    targetDate = dateEpoch(targetDate),
                    dateOfPrediction = dateEpoch(forecastDate),
                    locationLat = lat,
                    locationLon = lon,
                    highTemp = highTemp,
                    lowTemp = lowTemp,
                    condition = "Clear",
                    source = source.id,
                    fetchedAt = fetchedAt,
                    lastConfirmedAt = lastConfirmedAt,
                ),
            ),
        )
    }

    // ── tests ────────────────────────────────────────────────────────────────

    @Test
    fun `forecast-only daily_history rows never serve as an accuracy baseline`() = runTest {
        // plans/260822-daily-history-forecast-only-rows.md: a FORECAST_ONLY_ROW row carries the
        // forecast itself in the overlay columns with NULL computed*. Scoring a source's forecast
        // against that row would be a 0° self-comparison — the day must be excluded entirely.
        val target = dateStr(1)
        val forecastMade = dateStr(2)
        db.dailyHistoryDao().insertAll(
            listOf(
                DailyHistoryEntity(
                    date = dateEpoch(target),
                    source = WeatherSource.OPEN_METEO.id,
                    locationLat = lat,
                    locationLon = lon,
                    computedHighTemp = null,
                    computedLowTemp = null,
                    condition = "Clear",
                    updatedAt = System.currentTimeMillis(),
                    forecastHighTemp = 68f,
                    forecastLowTemp = 48f,
                    lastWriter = "forecast_only_row",
                ),
            ),
        )
        insertForecastSnapshot(target, forecastMade, WeatherSource.OPEN_METEO, highTemp = 68f, lowTemp = 48f)

        val result = calculator.getDailyAccuracyBreakdown(WeatherSource.OPEN_METEO, lat, lon, 30)
        assertTrue("Forecast-only rows must be skipped, not scored 0° error", result.isEmpty())
    }

    @Test
    fun `getDailyAccuracyBreakdown returns empty when no data`() = runTest {
        val result = calculator.getDailyAccuracyBreakdown(WeatherSource.NWS, lat, lon, 30)
        assertTrue("Expected empty list when DB is empty", result.isEmpty())
    }

    @Test
    fun `getDailyAccuracyBreakdown returns empty when extremes exist but no forecast snapshot`() = runTest {
        insertExtreme(dateStr(1), WeatherSource.NWS, computedHighTemp = 70f, computedLowTemp = 50f)

        val result = calculator.getDailyAccuracyBreakdown(WeatherSource.NWS, lat, lon, 30)
        assertTrue("No snapshot means no accuracy data", result.isEmpty())
    }

    @Test
    fun `getDailyAccuracyBreakdown returns empty when forecast snapshot exists but no extremes`() = runTest {
        val target = dateStr(1)
        val forecastMade = dateStr(2)
        insertForecastSnapshot(target, forecastMade, WeatherSource.NWS, highTemp = 68f, lowTemp = 48f)

        val result = calculator.getDailyAccuracyBreakdown(WeatherSource.NWS, lat, lon, 30)
        assertTrue("No extremes means no accuracy data", result.isEmpty())
    }

    @Test
    fun `getDailyAccuracyBreakdown computes correct errors for single day`() = runTest {
        val target = dateStr(1) // yesterday
        val forecastMade = dateStr(2) // day before yesterday

        insertExtreme(target, WeatherSource.NWS, computedHighTemp = 72f, computedLowTemp = 50f)
        insertForecastSnapshot(target, forecastMade, WeatherSource.NWS, highTemp = 68f, lowTemp = 53f)

        val result = calculator.getDailyAccuracyBreakdown(WeatherSource.NWS, lat, lon, 30)

        assertEquals(1, result.size)
        val day = result[0]
        assertEquals(target, day.date)
        assertEquals(72f, day.computedHighTemp, 0.001f)
        assertEquals(50f, day.computedLowTemp, 0.001f)
        assertEquals(68f, day.forecastHigh, 0.001f)
        assertEquals(53f, day.forecastLow, 0.001f)
        assertEquals(4f, day.highError, 0.001f)  // actual - forecast = 72 - 68
        assertEquals(-3f, day.lowError, 0.001f)   // actual - forecast = 50 - 53
    }

    @Test
    fun `getDailyAccuracyBreakdown selects latest snapshot when multiple exist for same day`() = runTest {
        val target = dateStr(1)
        val forecastMade = dateStr(2)
        val zone = java.time.ZoneId.systemDefault()
        val olderTs = LocalDate.parse(forecastMade).atTime(15, 0).atZone(zone).toInstant().toEpochMilli()
        val newerTs = LocalDate.parse(forecastMade).atTime(21, 0).atZone(zone).toInstant().toEpochMilli()

        insertForecastSnapshot(target, forecastMade, WeatherSource.NWS, highTemp = 60f, lowTemp = 40f, fetchedAt = olderTs)
        insertForecastSnapshot(target, forecastMade, WeatherSource.NWS, highTemp = 65f, lowTemp = 45f, fetchedAt = newerTs)
        insertExtreme(target, WeatherSource.NWS, computedHighTemp = 70f, computedLowTemp = 50f)

        val result = calculator.getDailyAccuracyBreakdown(WeatherSource.NWS, lat, lon, 30)

        assertEquals(1, result.size)
        // Latest snapshot (65/45) should be used, not the older one (60/40)
        assertEquals(65f, result[0].forecastHigh, 0.001f)
        assertEquals(45f, result[0].forecastLow, 0.001f)
        assertEquals(5f, result[0].highError, 0.001f)
        assertEquals(5f, result[0].lowError, 0.001f)
    }

    @Test
    fun `getDailyAccuracyBreakdown uses solar 5h-prior cutoffs independently for high and low via Room`() = runTest {
        val target = dateStr(1)
        val prevDay = dateStr(2)
        val zone = java.time.ZoneId.systemDefault()
        val targetLocal = LocalDate.parse(target)
        val lowCut = com.weatherwidget.shared.stats.AccuracyBreakdown.lowCutoffMs(targetLocal, zone, lat, lon)
        val highCut = com.weatherwidget.shared.stats.AccuracyBreakdown.highCutoffMs(targetLocal, zone, lat, lon)

        // Prior evening: valid pre-cutoff low, superseded by exact lowCut
        insertForecastSnapshot(
            target, prevDay, WeatherSource.NWS, highTemp = 63f, lowTemp = 49f,
            fetchedAt = lowCut - 3 * 3_600_000L,
        )
        // Exact solar low cutoff (sunrise - 5h): wins low
        insertForecastSnapshot(
            target, target, WeatherSource.NWS, highTemp = 64f, lowTemp = 46f,
            fetchedAt = lowCut,
        )
        // 1 min after low cutoff: ignored for low, valid for high
        insertForecastSnapshot(
            target, target, WeatherSource.NWS, highTemp = 66f, lowTemp = 44f,
            fetchedAt = lowCut + 60_000L,
        )
        // Exact solar high cutoff (sunset - 5h): wins high, ignored for low
        insertForecastSnapshot(
            target, target, WeatherSource.NWS, highTemp = 68f, lowTemp = 43f,
            fetchedAt = highCut,
        )
        // 1 min after solar high cutoff: ignored for both
        insertForecastSnapshot(
            target, target, WeatherSource.NWS, highTemp = 75f, lowTemp = 42f,
            fetchedAt = highCut + 60_000L,
        )
        insertExtreme(target, WeatherSource.NWS, computedHighTemp = 70f, computedLowTemp = 48f)

        val day = calculator.getDailyAccuracyBreakdown(WeatherSource.NWS, lat, lon, 30).single()
        assertEquals(68f, day.forecastHigh, 0.001f)
        assertEquals(46f, day.forecastLow, 0.001f)
        assertEquals(2f, day.highError, 0.001f)
        assertEquals(2f, day.lowError, 0.001f)
    }

    @Test
    fun `getDailyAccuracyBreakdown handles multiple days`() = runTest {
        for (daysAgo in 1..3) {
            val target = dateStr(daysAgo)
            val forecastMade = dateStr(daysAgo + 1)
            insertExtreme(target, WeatherSource.NWS, computedHighTemp = 70f, computedLowTemp = 50f)
            insertForecastSnapshot(target, forecastMade, WeatherSource.NWS, highTemp = 68f, lowTemp = 52f)
        }

        val result = calculator.getDailyAccuracyBreakdown(WeatherSource.NWS, lat, lon, 30)

        assertEquals(3, result.size)
        // Results are sorted by date ascending
        assertTrue(result[0].date < result[1].date)
        assertTrue(result[1].date < result[2].date)
        result.forEach { day ->
            assertEquals(2f, day.highError, 0.001f)
            assertEquals(-2f, day.lowError, 0.001f)
        }
    }

    /**
     * Behaviour changed 2026-08-08. A source with a forecast snapshot but no actuals row of its own
     * used to be dropped; it now borrows a baseline via [ActualsBaselineResolver], because the
     * alternative for a forecast-only source was being scored against its own forecast. The
     * borrowed baseline is recorded on the row so the UI can disclose it.
     * See plans/260808-nws-actuals-forecast-contamination.md.
     */
    @Test
    fun `a source with no actual of its own borrows a baseline and records the provenance`() = runTest {
        val target = dateStr(1)
        val forecastMade = dateStr(2)

        insertExtreme(target, WeatherSource.NWS, computedHighTemp = 72f, computedLowTemp = 50f)
        insertForecastSnapshot(target, forecastMade, WeatherSource.OPEN_METEO, highTemp = 68f, lowTemp = 48f)

        val nwsResult = calculator.getDailyAccuracyBreakdown(WeatherSource.NWS, lat, lon, 30)
        val meteoResult = calculator.getDailyAccuracyBreakdown(WeatherSource.OPEN_METEO, lat, lon, 30)

        // Still empty: there is no NWS snapshot to score, and an actual alone scores nothing.
        assertTrue("NWS should have no result without NWS snapshot", nwsResult.isEmpty())

        // Open-Meteo is scored against NWS's actual rather than dropped.
        assertEquals(1, meteoResult.size)
        val day = meteoResult.single()
        assertEquals(72f, day.computedHighTemp, 0.001f)
        assertEquals(4f, day.highError, 0.001f)
        assertEquals(
            "the borrowed baseline must be named, or the error misstates what it measured",
            WeatherSource.NWS.id,
            day.baselineSourceId,
        )
    }

    @Test
    fun `a source scored against its own actual records no borrowed baseline`() = runTest {
        val target = dateStr(1)
        val forecastMade = dateStr(2)

        insertExtreme(target, WeatherSource.NWS, computedHighTemp = 72f, computedLowTemp = 50f)
        insertForecastSnapshot(target, forecastMade, WeatherSource.NWS, highTemp = 70f, lowTemp = 52f)

        val day = calculator.getDailyAccuracyBreakdown(WeatherSource.NWS, lat, lon, 30).single()

        assertNull(day.baselineSourceId)
    }

    @Test
    fun `getDailyAccuracyBreakdown ignores data outside 30-day window`() = runTest {
        val target = dateStr(35) // outside 30-day window
        val forecastMade = dateStr(36)

        insertExtreme(target, WeatherSource.NWS, computedHighTemp = 70f, computedLowTemp = 50f)
        insertForecastSnapshot(target, forecastMade, WeatherSource.NWS, highTemp = 68f, lowTemp = 52f)

        val result = calculator.getDailyAccuracyBreakdown(WeatherSource.NWS, lat, lon, 30)
        assertTrue("Data older than 30 days should be excluded", result.isEmpty())
    }

    @Test
    fun `calculateAccuracy returns null when no data`() = runTest {
        val result = calculator.calculateAccuracy(WeatherSource.NWS, lat, lon, 30)
        assertNull(result)
    }

    @Test
    fun `calculateAccuracy returns correct statistics for perfect forecast`() = runTest {
        for (daysAgo in 1..5) {
            val target = dateStr(daysAgo)
            val forecastMade = dateStr(daysAgo + 1)
            insertExtreme(target, WeatherSource.NWS, computedHighTemp = 72f, computedLowTemp = 50f)
            insertForecastSnapshot(target, forecastMade, WeatherSource.NWS, highTemp = 72f, lowTemp = 50f)
        }

        val stats = calculator.calculateAccuracy(WeatherSource.NWS, lat, lon, 30)

        assertNotNull(stats)
        assertEquals(5.0, stats!!.accuracyScore, 0.001)
        assertEquals(0.0, stats.avgHighError, 0.001)
        assertEquals(0.0, stats.avgLowError, 0.001)
        assertEquals(0.0, stats.highBias, 0.001)
        assertEquals(0.0, stats.lowBias, 0.001)
        assertEquals(100.0, stats.percentWithin3Degrees, 0.001)
        assertEquals(5, stats.totalForecasts)
    }

    @Test
    fun `calculateAccuracy computes bias sign correctly`() = runTest {
        // Forecast consistently runs 3° high (actual is lower than forecast → negative bias)
        for (daysAgo in 1..3) {
            val target = dateStr(daysAgo)
            val forecastMade = dateStr(daysAgo + 1)
            insertExtreme(target, WeatherSource.NWS, computedHighTemp = 65f, computedLowTemp = 45f)
            insertForecastSnapshot(target, forecastMade, WeatherSource.NWS, highTemp = 68f, lowTemp = 48f)
        }

        val stats = calculator.calculateAccuracy(WeatherSource.NWS, lat, lon, 30)!!

        // highError = actual(65) - forecast(68) = -3 each day → bias = -3.0 (forecast runs high)
        assertEquals(-3.0, stats.highBias, 0.001)
        assertEquals(-3.0, stats.lowBias, 0.001)
        assertEquals(3.0, stats.avgHighError, 0.001)
        assertEquals(3.0, stats.avgLowError, 0.001)
    }

    @Test
    fun `calculateAccuracy percentWithin3 counts correctly`() = runTest {
        // 2 days within ±3°, 1 day outside
        val daysData = listOf(
            Triple(70f, 68f, 50f), // |high error|=2, within
            Triple(70f, 67f, 50f), // |high error|=3, within (boundary)
            Triple(70f, 74f, 50f), // |high error|=4, outside
        )
        daysData.forEachIndexed { i, (actual, forecast, low) ->
            val daysAgo = i + 1
            insertExtreme(dateStr(daysAgo), WeatherSource.NWS, computedHighTemp = actual, computedLowTemp = low)
            insertForecastSnapshot(dateStr(daysAgo), dateStr(daysAgo + 1), WeatherSource.NWS, highTemp = forecast, lowTemp = low)
        }

        val stats = calculator.calculateAccuracy(WeatherSource.NWS, lat, lon, 30)!!

        // 2 of 3 days within ±3° for both high AND low
        assertEquals(2.0 / 3.0 * 100.0, stats.percentWithin3Degrees, 0.01)
        assertEquals(3, stats.totalForecasts)
    }

    @Test
    fun `calculateComparison scores every configurable source and keys stats by source`() = runTest {
        val target = dateStr(2)
        insertExtreme(target, WeatherSource.OPEN_METEO, computedHighTemp = 70f, computedLowTemp = 50f)
        insertForecastSnapshot(target, dateStr(3), WeatherSource.OPEN_METEO, highTemp = 73f, lowTemp = 49f)

        val comparison = calculator.calculateComparison(lat, lon, 30)

        // A source added to ALL_CONFIGURABLE must reach the stats screens without editing them.
        assertEquals(
            com.weatherwidget.shared.util.WeatherSourceOrdering.ALL_CONFIGURABLE.toSet(),
            comparison.bySource.keys,
        )
        val meteo = comparison.statsFor(WeatherSource.OPEN_METEO)
        assertNotNull(meteo)
        assertEquals(calculator.calculateAccuracy(WeatherSource.OPEN_METEO, lat, lon, 30), meteo)
        assertEquals(1, meteo!!.totalForecasts)
    }

    /**
     * Google is forecast-only ([com.weatherwidget.data.model.HistoricalDataKind.NONE]), so — like
     * Silurian — it is never graded against its own `daily_history` row; [ActualsBaselineResolver]
     * picks the best measured source instead, and the comparison reaches it with no screen listing it.
     */
    @Test
    fun `Google Weather is scored in the comparison against a measured baseline`() = runTest {
        val target = dateStr(1)
        insertExtreme(target, WeatherSource.NWS, computedHighTemp = 74f, computedLowTemp = 55f)
        // Its own row would be circular and must be ignored: a wildly wrong value proves it is.
        insertExtreme(target, WeatherSource.GOOGLE_WEATHER, computedHighTemp = 99f, computedLowTemp = 99f)
        insertForecastSnapshot(target, dateStr(2), WeatherSource.GOOGLE_WEATHER, highTemp = 76f, lowTemp = 54f)

        val stats = calculator.calculateComparison(lat, lon, 30).statsFor(WeatherSource.GOOGLE_WEATHER)
        val day = calculator.getDailyAccuracyBreakdown(WeatherSource.GOOGLE_WEATHER, lat, lon, 30).single()

        assertNotNull("Google must appear in the comparison without any screen listing it", stats)
        assertEquals(1, stats!!.totalForecasts)
        assertEquals(WeatherSource.NWS.id, day.baselineSourceId)
        assertEquals(-2f, day.highError, 0.001f) // actual − forecast, as elsewhere in this file
    }

    @Test
    fun `accuracy always uses native actual even if legacy blended baseline pref exists`() = runTest {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        com.weatherwidget.util.SharedPreferencesUtil.getPrefs(context, "weather_prefs")
            .edit()
            .putString("accuracy_baseline_field", "blended_location")
            .commit()

        val target = dateStr(1)
        db.dailyHistoryDao().insertAll(
            listOf(
                DailyHistoryEntity(
                    date = dateEpoch(target),
                    source = WeatherSource.NWS.id,
                    locationLat = lat,
                    locationLon = lon,
                    computedHighTemp = 90f,
                    computedLowTemp = 70f,
                    apiHighTemp = 74f,
                    apiLowTemp = 54f,
                    condition = "Clear",
                    updatedAt = System.currentTimeMillis(),
                ),
            ),
        )
        insertForecastSnapshot(target, dateStr(2), WeatherSource.NWS, highTemp = 72f, lowTemp = 52f)

        val day = calculator.getDailyAccuracyBreakdown(WeatherSource.NWS, lat, lon, 30).single()
        assertEquals("Should score against native apiHighTemp, ignoring legacy blended pref", 74f, day.computedHighTemp, 0.001f)
        assertEquals("Should score against native apiLowTemp, ignoring legacy blended pref", 54f, day.computedLowTemp, 0.001f)
        assertEquals(2f, day.highError, 0.001f)
        assertEquals(2f, day.lowError, 0.001f)
    }

    @Test
    fun `accuracy uses sunset-5h high cutoff and 8h missing-prior pre-extreme fallback via Room`() = runTest {
        val targetDate = today.minusDays(1)
        val target = dateStr(1)
        val prev = dateStr(2)
        val zone = java.time.ZoneId.systemDefault()
        val hourMs = 3_600_000L
        val highCut = com.weatherwidget.shared.stats.AccuracyBreakdown.highCutoffMs(targetDate, zone, lat, lon)
        val lowCut = com.weatherwidget.shared.stats.AccuracyBreakdown.lowCutoffMs(targetDate, zone, lat, lon)

        insertExtreme(target, WeatherSource.NWS, computedHighTemp = 70f, computedLowTemp = 48f)
        // Stale prior (> 8 h before lowCut and highCut)
        insertForecastSnapshot(target, prev, WeatherSource.NWS, highTemp = 64f, lowTemp = 52f, fetchedAt = lowCut - 10 * hourMs)
        // Earliest pre-sunrise post-low-cutoff fetch (+1 h) and later pre-sunrise fetch (+2 h)
        insertForecastSnapshot(target, target, WeatherSource.NWS, highTemp = 65f, lowTemp = 49f, fetchedAt = lowCut + hourMs)
        insertForecastSnapshot(target, target, WeatherSource.NWS, highTemp = 66f, lowTemp = 47f, fetchedAt = lowCut + 2 * hourMs)
        // Earliest pre-sunset post-high-cutoff fetch (+1 h) and later pre-sunset fetch (+2 h)
        // Note: lowCut + 2h is still > 8 h before highCut in winter, or if within 8 h let's test missing high prior explicitly via highCut - 10h below
        val day = calculator.getDailyAccuracyBreakdown(WeatherSource.NWS, lat, lon, 30).single()
        assertEquals("earliest pre-sunrise fallback wins when low prior is > 8h stale", 49f, day.forecastLow, 0.001f)

        // Now verify high fallback on a second day with stale high prior (> 8h before highCut) + fresh low prior
        val target2Date = today.minusDays(2)
        val target2 = dateStr(2)
        val prev2 = dateStr(3)
        val highCut2 = com.weatherwidget.shared.stats.AccuracyBreakdown.highCutoffMs(target2Date, zone, lat, lon)
        val lowCut2 = com.weatherwidget.shared.stats.AccuracyBreakdown.lowCutoffMs(target2Date, zone, lat, lon)
        insertExtreme(target2, WeatherSource.NWS, computedHighTemp = 72f, computedLowTemp = 46f)
        insertForecastSnapshot(target2, prev2, WeatherSource.NWS, highTemp = 65f, lowTemp = 47f, fetchedAt = minOf(lowCut2 - 2 * hourMs, highCut2 - 10 * hourMs))
        insertForecastSnapshot(target2, target2, WeatherSource.NWS, highTemp = 71f, lowTemp = 45f, fetchedAt = highCut2 + hourMs)
        insertForecastSnapshot(target2, target2, WeatherSource.NWS, highTemp = 74f, lowTemp = 44f, fetchedAt = highCut2 + 2 * hourMs)

        val day2 = calculator.getDailyAccuracyBreakdown(WeatherSource.NWS, lat, lon, 30)
            .single { it.date == target2 }
        assertEquals("earliest pre-sunset fallback wins when high prior is > 8h stale", 71f, day2.forecastHigh, 0.001f)
        assertEquals("fresh pre-sunrise-5h low prior blocks post-cutoff updates", 47f, day2.forecastLow, 0.001f)
    }
}
