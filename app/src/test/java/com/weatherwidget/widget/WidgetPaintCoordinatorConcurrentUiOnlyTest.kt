package com.weatherwidget.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.test.RobolectricTest
import com.weatherwidget.test.category.LongDuration
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.robolectric.Shadows

/**
 * Regression test for Fold-4 2026-12-04 07:06:52:
 * A fresh-data `BACKGROUND_SYNC` (`uiOnly=false`) paint for a DAILY widget was cancelled mid-render
 * by an overlapping `UI_PAINT` (`uiOnly=true`, `clear_refresh_notice` / `prior_day_cloud`), which
 * then skipped the DAILY widget (`skipped_ui_only`), leaving the widget stranded on pre-fetch data
 * (13% instead of the newly fetched 19%).
 */
@Category(LongDuration::class)
class WidgetPaintCoordinatorConcurrentUiOnlyTest : RobolectricTest() {

    private lateinit var context: Context
    private lateinit var stateManager: WidgetStateManager
    private lateinit var appWidgetManager: AppWidgetManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        stateManager = WidgetStateManager(context)
        WidgetUpdateTracker.clearForTesting()
        appWidgetManager = mockk(relaxed = true)
        every { appWidgetManager.getAppWidgetIds(any<ComponentName>()) } returns intArrayOf(392)
        mockkStatic(AppWidgetManager::class)
        every { AppWidgetManager.getInstance(any()) } returns appWidgetManager
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        Shadows.shadowOf(powerManager).setIsInteractive(true)
        mockkObject(WidgetRenderer)
    }

    @After
    fun tearDown() {
        WidgetUpdateTracker.clearForTesting()
        unmockkObject(WidgetRenderer)
        unmockkStatic(AppWidgetManager::class)
    }

    private fun newCoordinator(): WidgetPaintCoordinator = WidgetPaintCoordinator(
        context = context,
        weatherRepository = mockk<WeatherRepository>(relaxed = true),
        widgetStateManager = stateManager,
        appLogDao = mockk<AppLogDao>(relaxed = true),
        hourlyForecastLoader = mockk(relaxed = true),
        dataBundleLoader = mockk(relaxed = true),
        gpsResampler = mockk(relaxed = true),
    )

    private val sampleRow = ForecastEntity(
        targetDate = 1_796_342_400_000L,
        dateOfPrediction = 1_796_342_400_000L,
        locationLat = 37.417,
        locationLon = -122.089,
        highTemp = 56f,
        lowTemp = 44f,
        condition = "Cloudy",
        isClimateNormal = false,
        source = "OPEN_METEO",
        precipProbability = 24,
        daytimePrecipProbability = 19,
        fetchedAt = 1_796_396_808_000L,
    )

    @Test
    fun `overlapping uiOnly paint does not cancel an in-flight background sync paint`() = runBlocking {
        val syncEnteredRender = CompletableDeferred<Unit>()
        val allowSyncToFinish = CompletableDeferred<Unit>()
        var syncCompleted = false
        var syncCancelled = false
        var uiOnlyRan = false

        coEvery {
            WidgetRenderer.updateWidgetWithData(
                context = any(),
                appWidgetManager = any(),
                appWidgetId = eq(392),
                weatherList = any(),
                forecastSnapshots = any(),
                hourlyForecasts = any(),
                currentTemps = any(),
                dailyActualsBySource = any(),
                repository = any(),
                uiOnly = eq(false),
                partialPush = any(),
                origin = any(),
                paintOwed = any(),
            )
        } coAnswers {
            syncEnteredRender.complete(Unit)
            try {
                allowSyncToFinish.await()
                syncCompleted = true
            } catch (e: kotlinx.coroutines.CancellationException) {
                syncCancelled = true
                throw e
            }
        }

        coEvery {
            WidgetRenderer.updateWidgetWithData(
                context = any(),
                appWidgetManager = any(),
                appWidgetId = eq(392),
                weatherList = any(),
                forecastSnapshots = any(),
                hourlyForecasts = any(),
                currentTemps = any(),
                dailyActualsBySource = any(),
                repository = any(),
                uiOnly = eq(true),
                partialPush = any(),
                origin = any(),
                paintOwed = any(),
            )
        } coAnswers {
            uiOnlyRan = true
        }

        val syncCoordinator = newCoordinator()
        val uiOnlyCoordinator = newCoordinator()

        val syncCall = async {
            syncCoordinator.updateAllWidgets(
                weatherList = listOf(sampleRow),
                forecastSnapshots = emptyMap(),
                hourlyForecasts = emptyList(),
                jobType = WidgetUpdateTracker.JobType.BACKGROUND_SYNC,
                uiOnly = false,
                origin = WidgetPushDispatcher.Origin.WORKER_FETCH,
            )
        }

        syncEnteredRender.await()

        // A second worker's uiOnly=true repaint (e.g. clear_refresh_notice) arrives mid-render.
        uiOnlyCoordinator.updateAllWidgets(
            weatherList = listOf(sampleRow),
            forecastSnapshots = emptyMap(),
            hourlyForecasts = emptyList(),
            jobType = WidgetUpdateTracker.JobType.UI_PAINT,
            uiOnly = true,
            origin = WidgetPushDispatcher.Origin.UI_ONLY,
        )

        allowSyncToFinish.complete(Unit)
        syncCall.await()

        assertTrue("uiOnly paint should have executed", uiOnlyRan)
        assertFalse("Fresh-data BACKGROUND_SYNC paint must not be cancelled by UI_PAINT", syncCancelled)
        assertTrue("Fresh-data BACKGROUND_SYNC paint must complete", syncCompleted)
    }

    @Test
    fun `back-to-back paints on a shared coordinator both render`() = runBlocking {
        // Pixel 7 Pro 2026-12-22 02:28:05..28: AndroidTapForecastRefresher reuses one
        // WidgetPaintCoordinator across inline tap refreshes. After WEATHER_API painted widget 88,
        // TOMORROW_IO (8s later) and OPEN_METEO (23s later) finished fetching but were silently
        // dropped by a 30s per-widget throttle, leaving stale pre-refresh rows on screen behind a
        // "Refreshed" toast.
        val paintedSources = mutableListOf<String>()
        coEvery {
            WidgetRenderer.updateWidgetWithData(
                context = any(),
                appWidgetManager = any(),
                appWidgetId = eq(392),
                weatherList = any(),
                forecastSnapshots = any(),
                hourlyForecasts = any(),
                currentTemps = any(),
                dailyActualsBySource = any(),
                repository = any(),
                uiOnly = eq(false),
                partialPush = any(),
                origin = any(),
                paintOwed = any(),
            )
        } coAnswers {
            val rows = arg<List<ForecastEntity>>(3)
            paintedSources.add(rows.single().source)
        }

        val sharedCoordinator = newCoordinator()
        sharedCoordinator.updateAllWidgets(
            weatherList = listOf(sampleRow.copy(source = "WEATHER_API")),
            forecastSnapshots = emptyMap(),
            hourlyForecasts = emptyList(),
            jobType = WidgetUpdateTracker.JobType.BACKGROUND_SYNC,
            uiOnly = false,
            origin = WidgetPushDispatcher.Origin.WORKER_FETCH,
        )
        sharedCoordinator.updateAllWidgets(
            weatherList = listOf(sampleRow.copy(source = "OPEN_METEO")),
            forecastSnapshots = emptyMap(),
            hourlyForecasts = emptyList(),
            jobType = WidgetUpdateTracker.JobType.BACKGROUND_SYNC,
            uiOnly = false,
            origin = WidgetPushDispatcher.Origin.WORKER_FETCH,
        )

        assertEquals(
            "Both back-to-back refreshes on a shared coordinator must paint",
            listOf("WEATHER_API", "OPEN_METEO"),
            paintedSources,
        )
    }
}
