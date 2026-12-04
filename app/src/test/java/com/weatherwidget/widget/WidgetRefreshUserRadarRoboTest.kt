package com.weatherwidget.widget

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.FetchMetadata
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.shared.util.RefreshNotice
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.widget.handlers.RefreshScheduler
import com.weatherwidget.widget.handlers.WidgetIntentRouter
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies [WidgetRefreshCoordinator.refresh] triggers a non-blocking user radar check on
 * user-initiated refreshes — both when forecasts are allowed and when forecasts are 10-minute
 * rate-limited — and never on passive/UI-only repaints
 * (plans/261203-radar-refresh-live-priority-and-user-trigger.md).
 */
@Category(LongDuration::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WidgetRefreshUserRadarRoboTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: WeatherDatabase
    private lateinit var stateManager: WidgetStateManager
    private val widgetId by lazy { com.weatherwidget.test.BoundTestWidget.create() }
    private val lat = 37.417
    private val lon = -122.089
    private val realTapRequester = RefreshScheduler.tapForecastRequester
    private val radarTriggers = mutableListOf<String>()
    private val tapRequests = mutableListOf<String>()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor { _ -> }.setTaskExecutor(SynchronousExecutor()).build(),
        )
        WeatherDatabase.setIsTesting(true)
        db = TestDatabase.create()
        WeatherDatabase.setDatabaseForTesting(db)
        stateManager = WidgetStateManager(context)
        stateManager.clearWidgetState(widgetId)
        stateManager.setViewMode(widgetId, ViewMode.DAILY)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS))
        ActiveLocationResolver.persist(context, lat, lon)
        context.getSharedPreferences("widget_refresh", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("weather_fetch_metadata", Context.MODE_PRIVATE).edit().clear().commit()
        RefreshToast.resetForTesting()
        RefreshScheduler.setIsRefreshDisabledForTesting(false)
        RefreshScheduler.tapForecastRequester = { _, reason, source, _ ->
            tapRequests += "$reason:$source"
            RefreshNotice.Queued(RefreshNotice.Kind.FORECAST, WeatherSource.fromId(source).shortDisplayName)
        }
        AndroidUserRadarRefresh.triggerHook = { _, reason -> radarTriggers += reason }
        mockkObject(WidgetIntentRouter)
        coEvery { WidgetIntentRouter.renderWidgetFromCache(any(), any(), any()) } returns null
        coEvery { WidgetIntentRouter.renderAllWidgetsFromCache(any(), any()) } returns null
    }

    @After
    fun tearDown() {
        AndroidUserRadarRefresh.triggerHook = null
        RefreshScheduler.tapForecastRequester = realTapRequester
        unmockkAll()
        stateManager.clearWidgetState(widgetId)
        RefreshToast.resetForTesting()
        WeatherDatabase.resetInstanceForTesting()
        WeatherDatabase.setIsTesting(false)
    }

    @Test
    fun `user refresh triggers free radar check when allowed AND when forecast-throttled`() = runBlocking {
        val repo = mockk<WeatherRepository>(relaxed = true)

        // 1. First user refresh: forecast allowed AND radar check triggered.
        WidgetRefreshCoordinator.refresh(
            context = context,
            uiOnly = false,
            repository = repo,
            requestedWidgetId = widgetId,
            userInitiated = true,
        )
        assertEquals(1, tapRequests.size)
        assertEquals(listOf("user_refresh:widget"), radarTriggers)

        // 2. Immediate second user refresh: forecast 10-min throttled, but free radar check STILL triggers.
        val stampKey = SettingsRefreshPartitionLoader.userRefreshKey(WeatherSource.NWS.id, lat to lon)
        FetchMetadata.setLastUserRefreshTime(context, System.currentTimeMillis(), stampKey)
        WidgetRefreshCoordinator.refresh(
            context = context,
            uiOnly = false,
            repository = repo,
            requestedWidgetId = widgetId,
            userInitiated = true,
        )
        assertEquals("forecast stayed throttled", 1, tapRequests.size)
        assertEquals(listOf("user_refresh:widget", "user_refresh:widget"), radarTriggers)

        // 3. Passive UI-only repaint never triggers user radar refresh.
        WidgetRefreshCoordinator.refresh(
            context = context,
            uiOnly = true,
            repository = repo,
            requestedWidgetId = widgetId,
            userInitiated = false,
        )
        assertEquals(2, radarTriggers.size)
    }
}
