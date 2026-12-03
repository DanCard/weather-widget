package com.weatherwidget.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.local.DailyHistoryEntity
import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.toDailyHistory
import com.weatherwidget.data.local.toEntity
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.HourlyHorizons
import com.weatherwidget.data.remote.HourlyOnDemand
import com.weatherwidget.shared.actuals.DailyHistoryRun
import com.weatherwidget.shared.graph.DaySourceComparison
import com.weatherwidget.shared.util.DailyHourlySummaries
import com.weatherwidget.shared.util.ForecastPersistRun
import com.weatherwidget.test.RobolectricTest
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.ui.RoomDaySourceComparisonHost
import com.weatherwidget.widget.WidgetConstants
import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.widget.handlers.DailyViewLogic
import com.weatherwidget.widget.handlers.GraphDayRequest
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

/**
 * End-to-end Android Room integration test for configurable daily cloud-cover measurement hour:
 * [WidgetStateManager] + [ForecastPersistRun] ([RoomForecastPersistHost]) + [DailyHistoryRun]
 * ([RoomDailyHistoryHost]) + [DaySourceComparison] ([RoomDaySourceComparisonHost]) + [DailyViewLogic].
 * Desktop twin: `DesktopCloudCoverHourIntegrationTest`.
 */
@Category(LongDuration::class)
class CloudCoverHourPersistenceIntegrationTest : RobolectricTest() {
    private lateinit var db: WeatherDatabase
    private lateinit var context: Context
    private lateinit var stateManager: WidgetStateManager
    private lateinit var hourlyStore: HourlyForecastStore

    private val lat = 37.417
    private val lon = -122.089
    private val qLat = LocationMatch.quantize(lat)
    private val qLon = LocationMatch.quantize(lon)
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.now(zone)
    private val yesterday = today.minusDays(1)
    private val farDay = today.plusDays(11) // past the 8-day hourly store

    private fun at(day: LocalDate, h: Int) = day.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

    /** Distinct cloud cover per hour: 9am=15%, noon=25%, 3pm=85%, 10pm=60%, others=40%. */
    private fun cloudForHour(h: Int): Int = when (h) {
        9 -> 15
        12 -> 25
        15 -> 85
        22 -> 60
        else -> 40
    }

    private fun buildDayHours(day: LocalDate, source: String, fetchedAt: Long): List<HourlyForecast> =
        (0..23).map { h ->
            HourlyForecast(
                dateTime = at(day, h),
                temperature = 65f,
                condition = "Partly Cloudy",
                precipProbability = 5,
                cloudCover = cloudForHour(h),
                source = source,
                fetchedAt = fetchedAt,
                locationLat = qLat,
                locationLon = qLon,
            )
        }

    @Before
    fun setUp() {
        db = TestDatabase.create()
        context = ApplicationProvider.getApplicationContext()
        stateManager = WidgetStateManager(context)
        hourlyStore = HourlyForecastStore(
            hourlyForecastDao = db.hourlyForecastDao(),
            hourlyForecastHistoryDao = db.hourlyForecastHistoryDao(),
            observationDao = db.observationDao(),
            widgetStateManager = stateManager,
            clock = { at(today, 10) },
            appLogDao = db.appLogDao(),
            dailyHistoryDao = db.dailyHistoryDao(),
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `persists, freezes, and renders cloud cover at configured hour and switches live hours immediately`() = runTest {
        val source = WeatherSource.OPEN_METEO
        val nowMs = at(today, 10) + 15 * 60_000L

        // Configure 3pm (15) before persisting and freezing.
        stateManager.setCloudCoverHour(15)

        // Seed yesterday's hourly rows (fetched pre-hour so SettledForecastPick selects them) + an existing daily_history row.
        val yestHours = buildDayHours(yesterday, source.id, fetchedAt = at(yesterday, 0) - 3_600_000L)
        db.hourlyForecastDao().insertAll(yestHours.map { it.toEntity(qLat, qLon) })
        db.dailyHistoryDao().insertAll(
            listOf(
                DailyHistoryEntity(
                    date = yesterday.toEpochDay() * WidgetConstants.MS_IN_A_DAY,
                    source = source.id,
                    locationLat = qLat,
                    locationLon = qLon,
                    computedHighTemp = 70f,
                    computedLowTemp = 50f,
                    condition = "Partly Cloudy",
                    updatedAt = nowMs,
                ),
                DailyHistoryEntity(
                    date = today.toEpochDay() * WidgetConstants.MS_IN_A_DAY,
                    source = source.id,
                    locationLat = qLat,
                    locationLon = qLon,
                    computedHighTemp = 68f,
                    computedLowTemp = 52f,
                    condition = "Partly Cloudy",
                    updatedAt = nowMs,
                ),
            ),
        )

        // Persist a 12-day fetch (today..farDay) with 8-day hourly trim via ForecastPersistRun.
        val allDays = (0L..11L).map { today.plusDays(it) }
        val payloadHourly = allDays.flatMap { buildDayHours(it, source.id, fetchedAt = nowMs) }
        val payloadDaily = allDays.map { DailyForecast(it.toString(), 72f, 52f, "Partly Cloudy", precipProbability = 10) }
        val keepUntil = HourlyOnDemand.KeepUntil(
            DailyHourlySummaries.keepUntilMs(nowMs, HourlyHorizons.LONG_HOURS),
        )
        ForecastPersistRun(
            hourlyStore.forecastPersistHost(
                db.forecastDao(),
                db.appLogDao(),
                source.id,
                lat,
                lon,
                cloudCoverHour = stateManager.getCloudCoverHour(),
            ),
        ).persist(
            ForecastPersistRun.Fetch(
                hourly = payloadHourly,
                daily = payloadDaily,
                keep = keepUntil,
            ),
            nowMs = nowMs,
            zone = zone,
        )

        // 1. Far day (>8d, beyond hourly trim) stored 3pm cloud cover (85%) in forecasts.noonCloudPercent, not noon (25%).
        val farEpoch = farDay.toEpochDay() * WidgetConstants.MS_IN_A_DAY
        val farRow = db.forecastDao().getAllForecastsInRange(farEpoch, farEpoch, lat, lon).firstOrNull { it.source == source.id }
        assertNotNull("far-day forecast row must exist", farRow)
        assertEquals("far-day forecasts.noonCloudPercent stores 3pm (85%)", 85, farRow!!.noonCloudPercent)

        // 2. DailyHistoryRun freezes 3pm cloud cover (85%) into daily_history.noonCloudPercent.
        val historyHost = RoomDailyHistoryHost(
            context,
            db.forecastDao(),
            db.hourlyForecastDao(),
            db.hourlyForecastHistoryDao(),
            db.dailyHistoryDao(),
            db.appLogDao(),
        )
        DailyHistoryRun(historyHost, zoneId = { zone }).snapshotDisplayedRainChance(lat, lon, nowMs)
        val todayHistory = db.dailyHistoryDao().getExtremesInRange(
            today.toEpochDay() * WidgetConstants.MS_IN_A_DAY,
            today.toEpochDay() * WidgetConstants.MS_IN_A_DAY,
            lat,
            lon,
        ).first { it.source == source.id }
        assertEquals("daily_history.noonCloudPercent freezes 3pm (85%)", 85, todayHistory.noonCloudPercent)

        // 3. DaySourceComparison & DailyViewLogic resolve 3pm (85%) for today.
        val compareHost = RoomDaySourceComparisonHost(
            db.forecastDao(),
            db.dailyHistoryDao(),
            db.hourlyForecastHistoryDao(),
            listOf(source),
            bias = { _, _, _ -> emptyMap() },
        )
        val compare3pm = DaySourceComparison.load(
            host = compareHost,
            date = today,
            lat = lat,
            lon = lon,
            now = today.atTime(10, 15),
            zone = zone,
            cloudCoverHour = stateManager.getCloudCoverHour(),
        ).single()
        assertEquals(85, compare3pm.noonCloudPercent)

        val storedHourly = db.hourlyForecastDao().getHourlyForecastsBySource(
            at(yesterday, 0),
            at(today.plusDays(4), 0),
            lat,
            lon,
            source.id,
        )
        val weatherByDate = db.forecastDao().getLatestForecastsInRangeAllSites(
            yesterday.toEpochDay() * WidgetConstants.MS_IN_A_DAY,
            farEpoch,
            lat,
            lon,
        ).filter { it.source == source.id }.associateBy { LocalDate.ofEpochDay(it.targetDate / WidgetConstants.MS_IN_A_DAY) }
        val actualsMap = db.dailyHistoryDao().getExtremesInRange(
            yesterday.toEpochDay() * WidgetConstants.MS_IN_A_DAY,
            today.toEpochDay() * WidgetConstants.MS_IN_A_DAY,
            lat,
            lon,
        ).filter { it.source == source.id }.associate { LocalDate.ofEpochDay(it.date / WidgetConstants.MS_IN_A_DAY) to it.toDailyHistory() }

        fun renderedRatios(): Map<LocalDate, Float?> = DailyViewLogic.prepareGraphDays(
            GraphDayRequest(
                now = today.atTime(10, 15),
                centerDate = today,
                today = today,
                weatherByDate = weatherByDate,
                forecastSnapshots = emptyMap(),
                numColumns = 4,
                displaySource = source,
                skipYesterday = false,
                skipHistory = false,
                hourlyForecasts = storedHourly,
                stateManager = stateManager,
                dailyActuals = actualsMap,
                todayLabel = "Today",
                centerLat = lat,
                centerLon = lon,
            ),
        ).associate { it.date to it.cloudCoverRatioOverride }

        val at3pm = renderedRatios()
        println("Android integration 3pm ratios=$at3pm")
        assertEquals(0.85f, at3pm[yesterday])
        assertEquals(0.85f, at3pm[today])
        assertEquals(0.85f, at3pm[today.plusDays(1)])

        // 4. Changing setting to 9am (9) updates yesterday/today/tomorrow immediately without re-fetching.
        stateManager.setCloudCoverHour(9)
        val at9am = renderedRatios()
        println("Android integration 9am ratios=$at9am")
        assertEquals(0.15f, at9am[yesterday])
        assertEquals(0.15f, at9am[today])
        assertEquals(0.15f, at9am[today.plusDays(1)])

        // Off-slider 10pm (22) also works end-to-end.
        stateManager.setCloudCoverHour(22)
        val compare10pm = DaySourceComparison.load(
            host = compareHost,
            date = today,
            lat = lat,
            lon = lon,
            now = today.atTime(10, 15),
            zone = zone,
            cloudCoverHour = stateManager.getCloudCoverHour(),
        ).single()
        assertEquals(60, compare10pm.noonCloudPercent)
    }
}
