package com.weatherwidget.data.repository

import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestData
import com.weatherwidget.testutil.TestData.LAT
import com.weatherwidget.testutil.TestData.LON
import com.weatherwidget.testutil.TestDatabase
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Same-day low (07:00) and high (17:00) cutoffs on the Android writer: a fresh pre-cutoff forecast
 * is held; a hindcast stands in only when that prior is missing or stale (default guard age 6 h).
 * Desktop twin: DesktopWeatherDaoHindcastCutoffTest. plans/261113-no-hindcasts-unless-prior-missing.md
 */
@RunWith(RobolectricTestRunner::class)
@Category(LongDuration::class)
class ForecastSnapshotHindcastCutoffTest {
    private lateinit var db: WeatherDatabase
    private lateinit var repository: WeatherRepository

    private val zone: ZoneId = ZoneId.systemDefault()
    private val today: LocalDate = LocalDate.now(zone)
    private val todayStr = today.format(DateTimeFormatter.ISO_LOCAL_DATE)
    private val tomorrowStr = today.plusDays(1).format(DateTimeFormatter.ISO_LOCAL_DATE)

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
            mockk(relaxed = true),
        )
        repository = WeatherRepository(context, forecastRepo, currentRepo, db.forecastDao(), db.appLogDao(), mockk(relaxed = true))
    }

    @After
    fun tearDown() {
        unmockkAll()
        db.close()
    }

    private fun at(h: Int, m: Int = 0): Long =
        LocalDateTime.of(today, java.time.LocalTime.of(h, m))
            .atZone(zone).toInstant().toEpochMilli()

    private suspend fun latest() = db.forecastDao().getLatestForecastBySource("NWS", LAT, LON)!!

    @Test
    fun `before 7 am both low and high are stored`() = runTest {
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = todayStr, highTemp = 80f, lowTemp = 55f)),
            LAT, LON, "NWS",
            nowMs = at(6, 30),
        )
        val row = latest()
        assertEquals(80f, row.highTemp)
        assertEquals(55f, row.lowTemp)
    }

    @Test
    fun `after 7 am a fresh pre-7 am low is held while the high still updates`() = runTest {
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = todayStr, highTemp = 80f, lowTemp = 55f)),
            LAT, LON, "NWS",
            nowMs = at(6, 30),
        )
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = todayStr, highTemp = 82f, lowTemp = 50f)),
            LAT, LON, "NWS",
            nowMs = at(7, 30),
        )
        val row = latest()
        assertEquals(82f, row.highTemp)
        assertEquals("low keeps the 06:30 prediction, not the 07:30 hindcast", 55f, row.lowTemp)
        assertEquals(50f, row.hindcastLowTemp)
    }

    @Test
    fun `after 5 pm the high is frozen to the prior forecast`() = runTest {
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = todayStr, highTemp = 80f, lowTemp = 55f)),
            LAT, LON, "NWS",
            nowMs = at(6, 30),
        )
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = todayStr, highTemp = 82f, lowTemp = 50f)),
            LAT, LON, "NWS",
            nowMs = at(16, 0),
        )
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = todayStr, highTemp = 90f, lowTemp = 52f)),
            LAT, LON, "NWS",
            nowMs = at(17, 30),
        )
        val row = latest()
        assertEquals("high stays the pre-5 pm prediction", 82f, row.highTemp)
        assertEquals("low stays the pre-7 am prediction", 55f, row.lowTemp)
    }

    @Test
    fun `first write after 5 pm with no prior forecast stores both`() = runTest {
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = todayStr, highTemp = 90f, lowTemp = 52f)),
            LAT, LON, "NWS",
            nowMs = at(17, 30),
        )
        val row = latest()
        assertEquals("no prior: the first fetch after the cutoff stands in", 90f, row.highTemp)
        assertEquals(52f, row.lowTemp)
        assertNull(row.hindcastHighTemp)
        assertNull(row.hindcastLowTemp)
    }

    /**
     * Google 2026-10-06 was first fetched at 11:16 and its low used to go to hindcast only. With no
     * prior, the first fetch after 06:00 stands in for the low, and later hindcasts do not move it.
     */
    @Test
    fun `a source first fetched mid-day stores its low, and a later fetch does not replace it`() = runTest {
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = todayStr, highTemp = 81.9f, lowTemp = 60.4f)),
            LAT, LON, "NWS",
            nowMs = at(11, 16),
        )
        val first = latest()
        assertEquals(81.9f, first.highTemp)
        assertEquals(60.4f, first.lowTemp)
        assertNull(first.hindcastHighTemp)
        assertNull(first.hindcastLowTemp)

        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = todayStr, highTemp = 81.9f, lowTemp = 59.8f)),
            LAT, LON, "NWS",
            nowMs = at(11, 35),
        )
        assertEquals(60.4f, latest().lowTemp)
        assertEquals(59.8f, latest().hindcastLowTemp)
    }

    @Test
    fun `tomorrow is never gated`() = runTest {
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = tomorrowStr, highTemp = 80f, lowTemp = 55f)),
            LAT, LON, "NWS",
            nowMs = at(17, 0),
        )
        val row = latest()
        assertEquals(80f, row.highTemp)
        assertEquals(55f, row.lowTemp)
    }

    // ---- today's low when a fetch sends none (plans/261010-google-daily-low-filed-under-the-morning-it-ends.md) ----

    /** Google's today row carries no low (the night ending this morning is yesterday's Google day). */
    @Test
    fun `a fetch with no low for today keeps the stored low and stores its own high`() = runTest {
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = todayStr, highTemp = 67f, lowTemp = 58.2f, source = "GOOGLE_WEATHER")),
            LAT, LON, "GOOGLE_WEATHER",
            nowMs = at(5, 0),
        )
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = todayStr, highTemp = 68f, lowTemp = null, source = "GOOGLE_WEATHER")),
            LAT, LON, "GOOGLE_WEATHER",
            nowMs = at(9, 0),
        )
        val row = db.forecastDao().getLatestForecastBySource("GOOGLE_WEATHER", LAT, LON)!!
        assertEquals(68f, row.highTemp)
        assertEquals(58.2f, row.lowTemp)
    }

    @Test
    fun `a fetch with no low for a future day keeps none`() = runTest {
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = tomorrowStr, highTemp = 67f, lowTemp = 50f, source = "GOOGLE_WEATHER")),
            LAT, LON, "GOOGLE_WEATHER",
            nowMs = at(5, 0),
        )
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = tomorrowStr, highTemp = 68f, lowTemp = null, source = "GOOGLE_WEATHER")),
            LAT, LON, "GOOGLE_WEATHER",
            nowMs = at(9, 0),
        )
        val row = db.forecastDao().getLatestForecastBySource("GOOGLE_WEATHER", LAT, LON)!!
        assertEquals(68f, row.highTemp)
        assertNull(row.lowTemp)
    }

    /**
     * Pixel, 2026-10-10 11:36: after the v79 repair the latest stored row for today (the 11:12 fetch's
     * first day) had no low, so keeping "the latest row's low" kept nothing. The newest row that has
     * one — yesterday's fetch — is the one to keep.
     */
    @Test
    fun `today's low is kept from the newest row that has one, past a newer row without`() = runTest {
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = todayStr, highTemp = 67f, lowTemp = 58.2f, source = "GOOGLE_WEATHER")),
            LAT, LON, "GOOGLE_WEATHER",
            nowMs = at(5, 0),
        )
        val withLow = db.forecastDao().getLatestForecastBySource("GOOGLE_WEATHER", LAT, LON)!!
        db.forecastDao().insertAll(
            // 1 ms after the first fetch and before the next save (fetch times are the real clock): a
            // window thinning used to delete this row; every fetch's row is kept since 2026-10-24.
            listOf(withLow.copy(lowTemp = null, fetchedAt = withLow.fetchedAt + 1L, lastConfirmedAt = withLow.lastConfirmedAt + 1L)),
        )
        Thread.sleep(5) // fetchedAt is the real clock and part of the key: the next save must not share its millisecond
        repository.saveForecastSnapshot(
            listOf(TestData.forecast(targetDate = todayStr, highTemp = 68f, lowTemp = null, source = "GOOGLE_WEATHER")),
            LAT, LON, "GOOGLE_WEATHER",
            nowMs = at(9, 0),
        )
        val rows = db.forecastDao().getForecastsInRangeBySource(
            withLow.targetDate, withLow.targetDate, LAT, LON, "GOOGLE_WEATHER",
        )
        val newest = rows.maxBy { it.lastConfirmedAt }
        assertEquals(68f, newest.highTemp)
        assertEquals(58.2f, newest.lowTemp)
    }
}
