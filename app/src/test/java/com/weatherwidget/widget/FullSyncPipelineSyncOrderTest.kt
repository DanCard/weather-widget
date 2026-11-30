package com.weatherwidget.widget

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.shared.util.ForecastSyncOrder
import com.weatherwidget.shared.util.TargetedForecastSyncRun
import com.weatherwidget.test.category.MediumDuration
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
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

/**
 * Android's side of `:shared` [ForecastSyncOrder] (plans/261128-uniform-forecast-sync.md): a sync that
 * runs while the screen is interactive is watched, so it paints before its observation backfills and
 * leaves them to the post-sync tail, as desktop's resume refresh does — decided at run time, whatever
 * queued it. Screen-off routine syncs and Settings "Refresh data" stay inline. Real [FullSyncPipeline], `:shared` runner, [AndroidTargetedSyncHost] and a test WorkManager.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(MediumDuration::class)
class FullSyncPipelineSyncOrderTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var weatherRepository: WeatherRepository
    private lateinit var painter: WidgetPaintCoordinator
    private lateinit var hourlyForecastLoader: HourlyForecastLoader
    private lateinit var dataBundleLoader: WidgetDataBundleLoader
    private val appLogDao: AppLogDao = mockk(relaxed = true)
    private val logs = mutableListOf<Pair<String, String>>()

    private val lat = 37.4166
    private val lon = -122.0889

    @Before
    fun setUp() {
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build(),
        )
        WidgetTargetedSync.run.resetForTesting()
        ActiveLocationResolver.persist(context, lat, lon)
        weatherRepository = mockk(relaxed = true)
        painter = mockk(relaxed = true)
        hourlyForecastLoader = mockk(relaxed = true)
        dataBundleLoader = mockk(relaxed = true)
        coEvery { weatherRepository.getWeatherData(any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(listOf(forecastRow()))
        every { hourlyForecastLoader.currentDisplaySourceIds() } returns listOf(WeatherSource.NWS.id)
        every { hourlyForecastLoader.hourlySourceIds() } returns listOf(WeatherSource.NWS.id)
        coEvery { hourlyForecastLoader.load(any(), any(), any()) } returns emptyList<HourlyForecastEntity>()
        coEvery { dataBundleLoader.fetchForecastSnapshots(any(), any()) } returns emptyMap()
        coEvery { appLogDao.insert(any()) } answers {
            val entity = firstArg<com.weatherwidget.data.local.AppLogEntity>()
            logs += entity.tag to entity.message
            println("[${entity.level}] ${entity.tag} ${entity.message}")
            Unit
        }
    }

    @After
    fun tearDown() {
        WeatherDatabase.resetInstanceForTesting()
    }

    private fun pipeline() = FullSyncPipeline(
        context = context,
        weatherRepository = weatherRepository,
        widgetStateManager = mockk(relaxed = true),
        appLogDao = appLogDao,
        gpsResampler = mockk(relaxed = true),
        hourlyForecastLoader = hourlyForecastLoader,
        dataBundleLoader = dataBundleLoader,
        painter = painter,
        metarRefresher = mockk<MetarObservationRefresher>(relaxed = true).also {
            coEvery { it.refreshIfDue(any(), any(), any(), any(), any()) } just Runs
        },
    )

    /**
     * The side-agent case (2026-11-28): a routine due wake queued while the screen was off, with no
     * label, runs after the screen comes on. It is watched because the screen is on now.
     */
    @Test
    fun `a routine due wake that runs with the screen on paints before any backfill and arms the tail`() = runBlocking {
        pipeline().run(input(), device(screenOn = true), stopReason = { 0 })

        coVerifyOrder {
            weatherRepository.getWeatherData(any(), any(), any(), any(), any(), any(), any())
            painter.updateAllWidgets(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { weatherRepository.backfillNwsObservationsIfNeeded(any(), any(), any(), any()) }
        coVerify(exactly = 0) { dataBundleLoader.fetchDailyActuals(any(), any(), any(), any(), recompute = true, lookbackDays = any()) }
        assertEquals(TargetedForecastSyncRun.TailState.PENDING, WidgetWorkScheduler.postSyncActualsState(context))
        assertTrue(logs.toString(), logs.any { it.first == ForecastSyncOrder.TAG && it.second.startsWith("trigger=watched order=paint_first") })
    }

    @Test
    fun `screen off routine, and Settings refresh data even with the screen on, stay inline - backfill before paint, no tail`() = runBlocking {
        val cases = listOf(input() to false, input(force = true, allSources = true) to true)
        for ((input, screenOn) in cases) {
            io.mockk.clearMocks(weatherRepository, painter, answers = false, recordedCalls = true, childMocks = false, verificationMarks = true, exclusionRules = false)
            pipeline().run(input, device(screenOn = screenOn), stopReason = { 0 })
            coVerifyOrder {
                weatherRepository.backfillNwsObservationsIfNeeded(any(), any(), any(), any())
                painter.updateAllWidgets(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            }
        }
        assertEquals(TargetedForecastSyncRun.TailState.NONE, WidgetWorkScheduler.postSyncActualsState(context))
        assertTrue(logs.toString(), logs.any { it.second.startsWith("trigger=routine order=inline") })
        assertTrue(logs.toString(), logs.any { it.second.startsWith("trigger=user_all_sources order=inline") })
    }

    private fun forecastRow() = ForecastEntity(
        targetDate = System.currentTimeMillis(),
        dateOfPrediction = System.currentTimeMillis(),
        highTemp = 70f,
        lowTemp = 50f,
        condition = "Clear",
        source = WeatherSource.NWS.id,
        locationLat = lat,
        locationLon = lon,
    )

    private fun device(screenOn: Boolean) =
        DeviceContext(isCharging = true, batteryLevel = 96, isScreenInteractive = screenOn, lastFullFetchAgeSeconds = 900L)

    private fun input(force: Boolean = false, allSources: Boolean = false) = WorkInput(
        uiOnlyRefresh = false,
        forceRefresh = force,
        candidateLocationRefresh = false,
        currentTempOnly = false,
        nonPrimaryCurrentTempOnly = false,
        opportunisticCurrentTemp = false,
        currentTempReason = "due_wake",
        targetSourceId = null,
        userInteraction = false,
        observationBackfillMode = false,
        backfillLat = Double.NaN,
        backfillLon = Double.NaN,
        backfillHours = 0L,
        backfillReason = "",
        allSources = allSources,
    )
}
