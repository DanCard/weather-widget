package com.weatherwidget.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.toDailyForecast
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.GoogleWeatherApi
import com.weatherwidget.shared.daily.DailyColumnBuilder
import com.weatherwidget.shared.graph.DaySourceComparison
import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.test.RobolectricTest
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.ui.RoomDaySourceComparisonHost
import com.weatherwidget.util.DailyForecastIconResolver
import com.weatherwidget.widget.WidgetConstants
import com.weatherwidget.widget.WidgetStateManager
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

/**
 * Integration test: [ForecastFetchCoordinator] + [ForecastSnapshotStore] + Room +
 * [DailyColumnBuilder] + [RoomDaySourceComparisonHost].
 *
 * Verifies that Google rows store and display their raw hourly max (never combined to 100%) across
 * the daily widget and "All sources", while the daily bar shows the forecast amount iff the tiered
 * [DailyRainLabels.shouldShowForecastAmount] rule is satisfied
 * (`plans/261229-remove-combined-rain-chance-and-amount-tiers.md`).
 */
@Category(LongDuration::class)
class DailyRainAmountTiersStorageIntegrationTest : RobolectricTest() {
    private lateinit var db: WeatherDatabase
    private lateinit var coordinator: ForecastFetchCoordinator
    private lateinit var snapshotStore: ForecastSnapshotStore
    private lateinit var widgetStateManager: WidgetStateManager
    private val googleApi = mockk<GoogleWeatherApi>(relaxed = true)
    private val google = WeatherSource.GOOGLE_WEATHER
    private val lat = 37.417
    private val lon = -122.089
    private val hour = 3_600_000L
    private val zone = ZoneId.systemDefault()
    private val clockMs = (System.currentTimeMillis() / hour) * hour + 10 * 60_000L
    private val today = LocalDate.now(zone)
    private val days = (0 until 10).map { today.plusDays(it.toLong()) }

    private fun at(day: LocalDate, h: Int) = day.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        db = TestDatabase.create()
        val context = ApplicationProvider.getApplicationContext<Context>()
        widgetStateManager = WidgetStateManager(context)
        widgetStateManager.setVisibleSourcesOrder(listOf(google))
        val appLogDao = db.appLogDao()
        snapshotStore = ForecastSnapshotStore(
            forecastDao = db.forecastDao(),
            appLogDao = appLogDao,
            widgetStateManager = widgetStateManager,
            gapFiller = ClimateGapFiller(db.climateNormalDao()),
            clock = { clockMs },
        )
        val hourlyStore = HourlyForecastStore(
            hourlyForecastDao = db.hourlyForecastDao(),
            hourlyForecastHistoryDao = db.hourlyForecastHistoryDao(),
            observationDao = db.observationDao(),
            widgetStateManager = widgetStateManager,
            clock = { clockMs },
            appLogDao = appLogDao,
            dailyHistoryDao = db.dailyHistoryDao(),
        )
        coordinator = ForecastFetchCoordinator(
            context = context,
            appLogDao = appLogDao,
            openMeteoApi = mockk(relaxed = true),
            weatherApi = mockk(relaxed = true),
            silurianApi = mockk(relaxed = true),
            widgetStateManager = widgetStateManager,
            tomorrowIoApi = null,
            openWeatherMapApi = null,
            googleWeatherApi = googleApi,
            nwsForecastMapper = mockk(relaxed = true),
            snapshotStore = snapshotStore,
            hourlyStore = hourlyStore,
            weatherApiHistoryBackfiller = mockk(relaxed = true),
            nwsApiDailyActualsFetcher = null,
            clock = { clockMs },
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun download(): List<HourlyForecast> {
        val heavyDay = today.plusDays(1) // 85% with 5 x 4 mm = 20 mm (> 0.25 in) -> shows amount
        val lightDay = today.plusDays(2) // 85% with 5 x 1 mm = 5 mm (<= 0.25 in) -> keeps "85%"
        val farStorm = today.plusDays(5) // 85% beyond 72h store -> raw 85% from stored summary
        return generateSequence(at(today, 0)) { it + hour }.takeWhile { it < at(today.plusDays(9), 0) }.map { ms ->
            val local = java.time.Instant.ofEpochMilli(ms).atZone(zone)
            val d = local.toLocalDate()
            val (prob, mm) = when {
                d == heavyDay && local.hour in 8..12 -> 85 to 4f
                d == lightDay && local.hour in 8..12 -> 85 to 1f
                d == farStorm && local.hour in 8..12 -> 85 to 4f
                else -> 10 to 0f
            }
            HourlyForecast(dateTime = ms, temperature = 58f, condition = "Rain", precipProbability = prob, precipAmountMm = mm)
        }.toList()
    }

    private suspend fun rows(): Map<LocalDate, ForecastEntity> =
        snapshotStore.getCachedDataBySource(lat, lon, google)
            .filter { it.source == google.id }
            .associateBy { LocalDate.ofEpochDay(it.targetDate / WidgetConstants.MS_IN_A_DAY) }

    @Test
    fun `Google keeps raw 85 percent in Room, All sources, and DailyColumn while daily label uses tiered amount rule`() = runTest {
        Locale.setDefault(Locale.US)
        val daily = days.map { DailyForecast(it.toString(), 60f, 50f, "Rain", precipProbability = 85) }
        coEvery { googleApi.getForecast(any(), any(), any(), any(), any(), any(), any()) } returns RawFetch(daily = daily, hourly = download())
        coordinator.fetchFromAllApis(lat, lon, setOf(google))

        val storedRows = rows()
        val storedHourly = db.hourlyForecastDao()
            .getHourlyForecastsBySource(at(today, 0), at(today.plusDays(4), 0), lat, lon, google.id)
            .map {
                HourlyForecast(
                    dateTime = it.dateTime, temperature = it.temperature, condition = it.condition,
                    precipProbability = it.precipProbability, precipAmountMm = it.precipAmountMm,
                    source = it.source, fetchedAt = it.fetchedAt, locationLat = it.locationLat, locationLon = it.locationLon,
                )
            }

        val heavyDay = today.plusDays(1)
        val lightDay = today.plusDays(2)
        val farStorm = today.plusDays(5)

        listOf(heavyDay, lightDay, farStorm).forEach { day ->
            val row = storedRows.getValue(day)
            assertEquals("stored max is raw 85", 85, row.hourlyDayPrecipMax)
            assertNull("dormant combined column is not written", row.hourlyDayPrecipCombined)
            val resolved = DailyForecastIconResolver.resolveDailyLabelPrecip(
                weather = row, hourlyForecasts = emptyList(), targetDate = day, isPast = false,
                displaySource = google, centerLat = lat, centerLon = lon,
            )
            assertEquals("resolved chance stays raw 85", 85, resolved.dayPrecip)
        }

        val heavyCol = DailyColumnBuilder.build(
            date = heavyDay, label = "x", today = today, now = LocalDateTime.now(zone),
            forecast = storedRows.getValue(heavyDay).toDailyForecast(heavyDay), actual = null,
            snapshots = emptyList(), hourly = storedHourly, currentTemp = null,
            displaySourceId = google.id, centerLat = lat, centerLon = lon, use24HourClock = false,
        )
        assertEquals(85, heavyCol.dayPrecipProbability)
        assertEquals(DailyRainLabels.formatPrecipAmount(20f), heavyCol.dailyRainLabelText)

        val lightCol = DailyColumnBuilder.build(
            date = lightDay, label = "x", today = today, now = LocalDateTime.now(zone),
            forecast = storedRows.getValue(lightDay).toDailyForecast(lightDay), actual = null,
            snapshots = emptyList(), hourly = storedHourly, currentTemp = null,
            displaySourceId = google.id, centerLat = lat, centerLon = lon, use24HourClock = false,
        )
        assertEquals(85, lightCol.dayPrecipProbability)
        assertEquals("85%", lightCol.dailyRainLabelText)

        val host = RoomDaySourceComparisonHost(
            forecastDao = db.forecastDao(),
            dailyHistoryDao = db.dailyHistoryDao(),
            hourlyHistoryDao = db.hourlyForecastHistoryDao(),
            observationDao = db.observationDao(),
            sources = listOf(google),
        )
        val compared = DaySourceComparison.load(
            host = host, date = heavyDay, lat = lat, lon = lon, now = LocalDateTime.now(zone), zone = zone,
        ).single()
        assertEquals("All sources shows raw 85%, never combined 100%", 85, compared.dayRainPercent)
        assertEquals(20f, compared.amountMm!!, 0.01f)
    }
}
