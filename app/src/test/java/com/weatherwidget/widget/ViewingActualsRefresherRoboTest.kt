package com.weatherwidget.widget

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.FetchMetadata
import com.weatherwidget.shared.util.RefreshNotice
import com.weatherwidget.shared.util.ViewingActualsRefresh
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.widget.handlers.RefreshScheduler
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Integration tests for [ViewingActualsRefresher] (Android host + Room app_logs + FetchMetadata +
 * WidgetStateManager) and [RefreshScheduler.refreshIfStale]'s unified > 35 % battery gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class ViewingActualsRefresherRoboTest {
    private lateinit var context: Context
    private val lat = 37.42
    private val lon = -122.08
    private val widgetId = 7101
    private val minute = 60_000L

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        WeatherDatabase.setDatabaseForTesting(TestDatabase.create())
        context.getSharedPreferences("weather_fetch_metadata", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(WidgetStateManager.getPrefsNameForTesting(), Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("widget_refresh", Context.MODE_PRIVATE).edit().clear().commit()
        ActiveLocationResolver.persist(context, lat, lon)
        val manager = WidgetStateManager(context)
        manager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.GOOGLE_WEATHER, WeatherSource.TOMORROW_IO))
        manager.setCurrentDisplaySource(widgetId, WeatherSource.NWS)
        manager.setWidgetLocations(intArrayOf(widgetId), lat, lon)
        mockkObject(BatterySnapshotProvider)
        mockkObject(CurrentTempUpdateScheduler)
        every { CurrentTempUpdateScheduler.enqueueImmediateUpdate(any(), any(), any(), any(), any(), any(), any()) } just runs
    }

    @After
    fun teardown() {
        unmockkObject(CurrentTempUpdateScheduler)
        unmockkObject(BatterySnapshotProvider)
        RefreshScheduler.setIsRefreshDisabledForTesting(false)
        WeatherDatabase.setIsTesting(false)
    }

    private fun viewingLogs() = runBlocking {
        WeatherDatabase.getDatabase(context).appLogDao().getLogsByTag(ViewingActualsRefresh.LOG_TAG, 10).map { it.message }
    }

    @Test
    fun `widget tap at 50 percent battery fetches viewed source only once hourly and logs`() = runBlocking {
        val now = System.currentTimeMillis()
        every { BatterySnapshotProvider.snapshot(any()) } returns BatterySnapshot(isCharging = false, batteryLevel = 50)

        // Fresh (30 min old): no fetch.
        FetchMetadata.setLastCurrentTempFeedSuccessTime(context, WeatherSource.NWS.id, lat, lon, now - 30 * minute)
        ViewingActualsRefresher.onRender(context, widgetId, WidgetPushDispatcher.Origin.USER_INTERACTION)
        verify(exactly = 0) { CurrentTempUpdateScheduler.enqueueImmediateUpdate(any(), any(), any(), any(), any(), any(), any()) }

        // Stale (61 min old): enqueues targeted fetch for viewed source alone.
        FetchMetadata.setLastCurrentTempFeedSuccessTime(context, WeatherSource.NWS.id, lat, lon, now - 61 * minute)
        ViewingActualsRefresher.onRender(context, widgetId, WidgetPushDispatcher.Origin.USER_INTERACTION)
        verify(exactly = 1) {
            CurrentTempUpdateScheduler.enqueueImmediateUpdate(
                context = context,
                reason = "viewing_actuals:widget_tap",
                opportunistic = false,
                force = true,
                targetSourceId = WeatherSource.NWS.id,
                userInteraction = true,
                expedited = false,
            )
        }
        val logs = viewingLogs()
        assertEquals(1, logs.size)
        assertTrue("expected limitMin=60 battery=50 in ${logs.single()}", logs.single().contains("limitMin=60") && logs.single().contains("battery=50"))

        // Second tap within 15 min cooldown does not double-fetch.
        ViewingActualsRefresher.onRender(context, widgetId, WidgetPushDispatcher.Origin.USER_INTERACTION)
        verify(exactly = 1) { CurrentTempUpdateScheduler.enqueueImmediateUpdate(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `widget tap at 35 percent battery does not fetch actuals`() = runBlocking {
        every { BatterySnapshotProvider.snapshot(any()) } returns BatterySnapshot(isCharging = false, batteryLevel = 35)
        ViewingActualsRefresher.onRender(context, widgetId, WidgetPushDispatcher.Origin.USER_INTERACTION)
        verify(exactly = 0) { CurrentTempUpdateScheduler.enqueueImmediateUpdate(any(), any(), any(), any(), any(), any(), any()) }
        assertTrue(viewingLogs().isEmpty())
    }

    @Test
    fun `non-interaction renders do not trigger viewing actuals refresh`() = runBlocking {
        every { BatterySnapshotProvider.snapshot(any()) } returns BatterySnapshot(isCharging = false, batteryLevel = 50)
        for (origin in listOf(
            WidgetPushDispatcher.Origin.WORKER_CACHE,
            WidgetPushDispatcher.Origin.UI_ONLY,
            WidgetPushDispatcher.Origin.RESIZE,
            WidgetPushDispatcher.Origin.ACTION_REFRESH,
        )) {
            ViewingActualsRefresher.onRender(context, widgetId, origin)
        }
        verify(exactly = 0) { CurrentTempUpdateScheduler.enqueueImmediateUpdate(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `screen open shares feed freshness across sources borrowing NWS while refreshing separate feed`() = runBlocking {
        val now = System.currentTimeMillis()
        every { BatterySnapshotProvider.snapshot(any()) } returns BatterySnapshot(isCharging = false, batteryLevel = 50)
        FetchMetadata.setLastCurrentTempFeedSuccessTime(context, WeatherSource.NWS.id, lat, lon, now - 10 * minute)

        // Google Weather borrows NWS in the US: NWS was fetched 10 min ago -> no fetch.
        var fetched = mutableListOf<String>()
        ViewingActualsRefresher.onScreenOpen(context, WeatherSource.GOOGLE_WEATHER, lat, lon, "history_open") { fetched += it }
        assertEquals(emptyList<String>(), fetched)

        // Tomorrow.io uses its own feed (not fetched yet) -> fetches Tomorrow.io alone.
        ViewingActualsRefresher.onScreenOpen(context, WeatherSource.TOMORROW_IO, lat, lon, "history_open") { fetched += it }
        assertEquals(listOf(WeatherSource.TOMORROW_IO.id), fetched)
    }

    @Test
    fun `RefreshScheduler refreshIfStale gates current temp on battery above 35 percent and targets viewed source`() = runBlocking {
        val prevRequester = RefreshScheduler.tapForecastRequester
        RefreshScheduler.tapForecastRequester = { _, _, sourceId, _ ->
            RefreshNotice.Queued(RefreshNotice.Kind.FORECAST, WeatherSource.fromId(sourceId).shortDisplayName)
        }
        try {
            val db = WeatherDatabase.getDatabase(context)
            // At 35% battery: forecast still refreshes, but current temp does NOT enqueue.
            every { BatterySnapshotProvider.snapshot(any()) } returns BatterySnapshot(isCharging = false, batteryLevel = 35)
            val lowNotice = RefreshScheduler.refreshIfStale(context, 0L, "toggle_api", db.appLogDao(), WeatherSource.NWS.id)
            assertEquals(RefreshNotice.Queued(RefreshNotice.Kind.FORECAST, "NWS"), lowNotice)
            verify(exactly = 0) { CurrentTempUpdateScheduler.enqueueImmediateUpdate(any(), any(), any(), any(), any(), any(), any()) }

            // At 36% battery: forecast + targeted current temp for the viewed source.
            every { BatterySnapshotProvider.snapshot(any()) } returns BatterySnapshot(isCharging = false, batteryLevel = 36)
            val okNotice = RefreshScheduler.refreshIfStale(context, 0L, "toggle_api", db.appLogDao(), WeatherSource.TOMORROW_IO.id)
            assertEquals(RefreshNotice.Queued(RefreshNotice.Kind.BOTH, WeatherSource.TOMORROW_IO.shortDisplayName), okNotice)
            verify(exactly = 1) {
                CurrentTempUpdateScheduler.enqueueImmediateUpdate(
                    context = context,
                    reason = "stale_on_toggle_api",
                    opportunistic = false,
                    force = false,
                    targetSourceId = WeatherSource.TOMORROW_IO.id,
                    userInteraction = true,
                    expedited = false,
                )
            }
        } finally {
            RefreshScheduler.tapForecastRequester = prevRequester
        }
    }
}
