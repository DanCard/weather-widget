package com.weatherwidget.widget.handlers

import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.daily.PriorBarDiag
import com.weatherwidget.test.category.MediumDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.widget.DailyForecastGraphRenderer
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Integration test exercising [DailyViewLogic.prepareGraphDays] + shared `DailyColumnBuilder` +
 * [DailyRenderLogger.logDailyRenderSummary] against a real in-memory Room `AppLogDao`, reproducing
 * the 2026-12-04 Fold-4 OWM 33h-gap scenario.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(MediumDuration::class)
class DailyRenderPriorDiagRoboTest {

    private lateinit var db: WeatherDatabase
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.of(2026, 12, 4)

    @Before
    fun setUp() {
        db = TestDatabase.create()
        DailyRenderLogger.priorBarChangeLog.clear()
    }

    @After
    fun tearDown() {
        DailyRenderLogger.priorBarChangeLog.clear()
        db.close()
    }

    private fun localMs(date: LocalDate, h: Int, m: Int): Long =
        date.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

    private fun utcMidnight(date: LocalDate): Long =
        date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    private fun owmRow(
        target: LocalDate,
        high: Float,
        low: Float,
        fetchedAt: Long,
        confirmedAt: Long = fetchedAt,
        source: String = WeatherSource.OPEN_WEATHER_MAP.id,
        isClimateNormal: Boolean = false,
    ) = ForecastEntity(
        targetDate = utcMidnight(target),
        dateOfPrediction = utcMidnight(today),
        locationLat = 37.417,
        locationLon = -122.089,
        highTemp = high,
        lowTemp = low,
        condition = "Clear",
        isClimateNormal = isClimateNormal,
        source = source,
        fetchedAt = fetchedAt,
        lastConfirmedAt = confirmedAt,
    )

    @Test
    fun owmGapLogsOnceSuppressesTickSpamAndPersistsTransitionAfterCutoffCrosses() = runTest {
        val dec1At0442 = localMs(LocalDate.of(2026, 12, 1), 4, 42)
        val dec3At1357 = localMs(LocalDate.of(2026, 12, 3), 13, 57)
        val dec3At1636 = localMs(LocalDate.of(2026, 12, 3), 16, 36)
        val dec4At0542 = localMs(LocalDate.of(2026, 12, 4), 5, 42)

        val d3 = LocalDate.of(2026, 12, 3)
        val d4 = LocalDate.of(2026, 12, 4)
        val d5 = LocalDate.of(2026, 12, 5)
        val d6 = LocalDate.of(2026, 12, 6)
        val d7 = LocalDate.of(2026, 12, 7)
        val d8 = LocalDate.of(2026, 12, 8)
        val d9 = LocalDate.of(2026, 12, 9)

        val weatherByDate = mapOf(
            d4 to owmRow(d4, 54.3f, 46.7f, dec4At0542),
            d5 to owmRow(d5, 55.8f, 48.6f, dec4At0542),
            d6 to owmRow(d6, 56.7f, 47.7f, dec4At0542),
            d7 to owmRow(d7, 57.6f, 45.3f, dec4At0542),
            d8 to owmRow(d8, 59.5f, 48.8f, dec4At0542),
            d9 to owmRow(d9, 58.0f, 45.0f, dec4At0542, source = WeatherSource.GENERIC_GAP.id, isClimateNormal = true),
        )
        val snapshots = mapOf(
            d3 to listOf(owmRow(d3, 57.5f, 53.6f, dec1At0442)),
            d4 to listOf(
                owmRow(d4, 57.1f, 52.0f, dec1At0442),
                owmRow(d4, 58.0f, 50.2f, dec3At1357, dec3At1636),
                owmRow(d4, 54.3f, 46.7f, dec4At0542),
            ),
            d5 to listOf(
                owmRow(d5, 58.1f, 49.0f, dec1At0442),
                owmRow(d5, 58.2f, 47.3f, dec3At1357, dec3At1636),
                owmRow(d5, 55.8f, 48.6f, dec4At0542),
            ),
            d6 to listOf(
                owmRow(d6, 55.3f, 46.4f, dec1At0442),
                owmRow(d6, 57.2f, 48.7f, dec3At1357, dec3At1636),
                owmRow(d6, 56.7f, 47.7f, dec4At0542),
            ),
            d7 to listOf(
                owmRow(d7, 58.1f, 44.3f, dec3At1357, dec3At1636),
                owmRow(d7, 57.6f, 45.3f, dec4At0542),
            ),
            d8 to listOf(
                owmRow(d8, 59.2f, 48.4f, dec3At1357, dec3At1636),
                owmRow(d8, 59.5f, 48.8f, dec4At0542),
            ),
        )
        val actuals = mapOf(
            d3 to DailyHistory(
                date = utcMidnight(d3),
                source = WeatherSource.OPEN_WEATHER_MAP.id,
                locationLat = 37.417,
                locationLon = -122.089,
                computedHighTemp = 56.9f,
                computedLowTemp = 49.4f,
                condition = "Rain",
                updatedAt = dec4At0542,
                forecastHighTemp = 55.3f,
                forecastLowTemp = 53.3f,
                priorForecastHighTemp = 57.5f,
                priorForecastLowTemp = 53.6f,
            ),
        )

        suspend fun renderAt(now: LocalDateTime): List<DailyForecastGraphRenderer.DayData> {
            val days = DailyViewLogic.prepareGraphDays(
                GraphDayRequest(
                    now = now,
                    centerDate = today,
                    today = today,
                    weatherByDate = weatherByDate,
                    forecastSnapshots = snapshots,
                    numColumns = 7,
                    displaySource = WeatherSource.OPEN_WEATHER_MAP,
                    skipYesterday = false,
                    skipHistory = false,
                    hourlyForecasts = emptyList(),
                    dailyActuals = actuals,
                    todayLabel = "Today",
                    showFuturePriorBar = true,
                ),
            )
            DailyRenderLogger.logDailyRenderSummary(
                appLogDao = db.appLogDao(),
                appWidgetId = 392,
                dateOffset = 0,
                displaySource = WeatherSource.OPEN_WEATHER_MAP,
                numColumns = 7,
                numRows = 5,
                useGraph = true,
                skipYesterday = false,
                centerDate = today,
                visibleDates = days.map { it.date },
                cloudDays = days,
                hourlyForecasts = emptyList(),
                priorDays = days,
                showFuturePriorBar = true,
            )
            return days
        }

        // 1. First render at 05:45 — Dec 7 & 8 missing, Dec 5/6 dashed (Dec 1 04:42 is > 48h before cutoff).
        val days0545 = renderAt(today.atTime(5, 45))
        val rollup0545 = DailyRenderLogger.buildPriorBarDiagnostic(days0545, showFuturePriorBar = true)
        println("DailyRenderPriorDiagRoboTest 05:45 rollup=$rollup0545")
        assertEquals("prior=4/6(dashed=2,missing=2026-12-07(d3),2026-12-08(d4))", rollup0545)
        assertTrue(days0545.single { it.date == d7 }.priorBarDiag!!.contains("earliest=12-03T13:57>cutoff=12-03T05:45"))

        val logsAfterFirst = db.appLogDao().getRecentLogs(50).filter { it.tag == PriorBarDiag.LOG_TAG }
        assertEquals(1, logsAfterFirst.size)
        assertEquals("INFO", logsAfterFirst.single().level)
        assertTrue(logsAfterFirst.single().message.contains("widget=392 source=OPEN_WEATHER_MAP prior=4/6(dashed=2,missing=2026-12-07(d3),2026-12-08(d4))"))
        assertTrue(logsAfterFirst.single().message.contains("2026-12-07:none(earliest=12-03T13:57>cutoff=12-03T05:45)"))

        // 2. Repeat render 2 minutes later (05:47) — cutoff ticks, structural signature unchanged -> NO new app_logs row.
        renderAt(today.atTime(5, 47))
        val logsAfterSecond = db.appLogDao().getRecentLogs(50).filter { it.tag == PriorBarDiag.LOG_TAG }
        assertEquals("2-min repaint must not re-persist DAILY_PRIOR_BARS", 1, logsAfterSecond.size)

        // 3. Render at 14:00 — now - 24h crosses Dec 3 13:57, so Dec 5-8 all become solid!
        val days1400 = renderAt(today.atTime(14, 0))
        val rollup1400 = DailyRenderLogger.buildPriorBarDiagnostic(days1400, showFuturePriorBar = true)
        println("DailyRenderPriorDiagRoboTest 14:00 rollup=$rollup1400")
        assertEquals("prior=6/6", rollup1400)
        assertFalse(days1400.single { it.date == d7 }.snapshotIsStale)
        assertTrue(days1400.single { it.date == d7 }.futurePriorBarDrawn)

        val logsAfterTransition = db.appLogDao().getRecentLogs(50).filter { it.tag == PriorBarDiag.LOG_TAG }
        assertEquals("state transition must persist a second DAILY_PRIOR_BARS row", 2, logsAfterTransition.size)
        assertTrue(logsAfterTransition.first().message.contains("prior=6/6"))
    }
}
