package com.weatherwidget.data.repository

import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.testutil.TestData
import com.weatherwidget.testutil.TestData.LAT
import com.weatherwidget.testutil.TestData.LON
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.shared.util.TemperatureInterpolator
import io.mockk.*
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import com.weatherwidget.test.category.LongDuration
import org.junit.experimental.categories.Category

@RunWith(RobolectricTestRunner::class)
@Category(LongDuration::class)
class ForecastDeduplicationBugReproTest {
    private lateinit var db: WeatherDatabase
    private lateinit var repository: WeatherRepository

    private val tomorrow = LocalDate.now().plusDays(1).format(DateTimeFormatter.ISO_LOCAL_DATE)

    @Before
    fun setup() {
        db = TestDatabase.create()
        val context = RuntimeEnvironment.getApplication()
        val forecastRepo = ForecastRepository(
            context,
            db.forecastDao(),
            db.hourlyForecastDao(),
            db.hourlyForecastHistoryDao(),
            db.appLogDao(),
            mockk(),
            mockk(),
            mockk(),
            mockk(relaxed = true),
            mockk(relaxed = true),
            db.climateNormalDao(),
            db.observationDao(),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
        )
        val currentRepo = CurrentTempRepository(
            context,
            db.observationDao(),
            db.appLogDao(),
            mockk(),
            mockk(),
            mockk(),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true)
        )
        repository = WeatherRepository(context, forecastRepo, currentRepo, db.forecastDao(), db.appLogDao(), mockk(relaxed = true))
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `good forecast is not skipped after a regression`() = runTest {
        // Every changed fetch keeps its own row since 2026-10-24 (no 4 h / 12 h window thins them, as on
        // desktop). The bug this guards against is the GOOD forecast (Batch 3) being dropped by the dedup
        // comparison after a regression — so the key assertion is that the newest row carries the good
        // (non-null) high temp.

        // Each batch is a distinct fetch: fetchedAt (= nowMs) is part of the forecasts primary key, so two
        // saves in the same millisecond replaced each other and left 2 rows (seen 2026-12-01 once the
        // Long work-stealing order ran this class in a warm, fast JVM).
        val t0 = System.currentTimeMillis()

        // 1. Save a good forecast (Batch 1)
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = tomorrow, source = "NWS", highTemp = 80f, lowTemp = 54f)),
            LAT, LON, "NWS", lastConfirmedAt = 1000L, nowMs = t0
        )
        assertEquals(1, db.forecastDao().getCount())

        // 2. Save a regressed forecast (missing high) (Batch 2) — different, so it is a new row.
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = tomorrow, source = "NWS", highTemp = null, lowTemp = 54f)),
            LAT, LON, "NWS", lastConfirmedAt = 2000L, nowMs = t0 + 1
        )
        assertEquals(2, db.forecastDao().getCount())

        // 3. Save the good forecast again (Batch 3) — strictly better than the current latest, so the
        // dedup must NOT skip it.
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = tomorrow, source = "NWS", highTemp = 80f, lowTemp = 54f)),
            LAT, LON, "NWS", lastConfirmedAt = 3000L, nowMs = t0 + 2
        )

        val count = db.forecastDao().getCount()

        // getForecastsInRange returns the row with MAX lastConfirmedAt. If Batch 3 were wrongly skipped,
        // the surviving row would be the regressed Batch 2 (null high) — the real regression signal.
        val forecasts = repository.getForecastsInRange(
            LocalDate.now().toEpochDay() * 86400000L,
            LocalDate.now().plusDays(2).toEpochDay() * 86400000L,
            LAT, LON
        )
        val tomorrowForecast = forecasts.find { it.targetDate == TestData.dateEpoch(tomorrow) }

        assertNotNull("Tomorrow forecast should exist", tomorrowForecast)
        assertNotNull("High temp should NOT be null (good forecast must survive)", tomorrowForecast?.highTemp)
        assertEquals(80f, tomorrowForecast?.highTemp)
        // Batch 3 was saved, not skipped: one row per changed fetch.
        assertEquals(3, count)
    }
}
