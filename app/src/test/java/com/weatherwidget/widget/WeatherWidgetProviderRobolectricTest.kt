package com.weatherwidget.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.weatherwidget.test.category.LongDuration
import org.junit.experimental.categories.Category



@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class WeatherWidgetProviderRobolectricTest {

    private lateinit var context: Context
    private lateinit var stateManager: WidgetStateManager
    private lateinit var provider: WeatherWidgetProvider
    private lateinit var actionReceiver: WidgetActionReceiver
    private val widgetId = 9011

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        stateManager = WidgetStateManager(context)
        provider = WeatherWidgetProvider()
        actionReceiver = WidgetActionReceiver()
        stateManager.clearWidgetState(widgetId)
    }

    @Test
    fun `onDeleted clears widget state`() {
        stateManager.setViewMode(widgetId, ViewMode.PRECIPITATION)
        stateManager.setHourlyOffset(widgetId, 24)
        stateManager.setDateOffset(widgetId, 5)
        stateManager.setZoomLevel(widgetId, ZoomStage.NARROW)
        stateManager.setTransientMessage(widgetId, "stale", Long.MAX_VALUE)
        stateManager.markMissingDataRefreshRequested(widgetId, "NWS", "hourly_gaps")
        stateManager.setWidgetLocations(intArrayOf(widgetId), 37.42, -122.08)

        provider.onDeleted(context, intArrayOf(widgetId))

        assertEquals(ViewMode.DAILY, stateManager.getViewMode(widgetId))
        assertEquals(0, stateManager.getHourlyOffset(widgetId))
        assertEquals(0, stateManager.getDateOffset(widgetId))
        assertEquals(ZoomStage.WIDE, stateManager.getZoomStage(widgetId))
        assertNull(stateManager.getActiveTransientMessage(widgetId))
        assertNull(stateManager.getStoredWidgetLocation(widgetId))
        assertTrue(stateManager.shouldRefreshMissingData(widgetId, "NWS", "hourly_gaps", Long.MAX_VALUE))
    }

    @Test
    fun `onReceive with invalid widget id navigation keeps state unchanged`() {
        stateManager.setDateOffset(widgetId, 2)

        val intent = Intent(WidgetActions.ACTION_NAV_LEFT).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        }

        actionReceiver.onReceive(context, intent)

        assertEquals(2, stateManager.getDateOffset(widgetId))
    }

    @Test
    fun `malformed set-view action is rejected without changing widget state`() {
        stateManager.setViewMode(widgetId, ViewMode.TEMPERATURE)
        val intent =
            Intent(WidgetActions.ACTION_SET_VIEW).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                putExtra(WidgetActions.EXTRA_TARGET_VIEW, "not-a-view")
            }

        actionReceiver.onReceive(context, intent)

        assertEquals(ViewMode.TEMPERATURE, stateManager.getViewMode(widgetId))
    }

    @Test
    fun `zoneIndexToOffset maps edge zones correctly`() {
        // WIDE spans -9..+9 around the center hour:
        // the left edge is the window's oldest hour, the right edge its newest.
        assertEquals(-9, HourlyTouchZoneMapper.zoneIndexToOffset(0, 0))
        assertEquals(9, HourlyTouchZoneMapper.zoneIndexToOffset(12, 0))
        assertEquals(0, HourlyTouchZoneMapper.zoneIndexToOffset(6, 0))
        assertEquals(-1, HourlyTouchZoneMapper.zoneIndexToOffset(5, 0))
    }

    @Test
    fun `zoneIndexToOffset maps TWO_DAY asymmetric window`() {
        // TWO_DAY spans 36h back / 12h forward (48h). The visual-center zone (6) sits at
        // (12-36)/2 = -12h, and the edges land exactly on the window bounds.
        assertEquals(-36, HourlyTouchZoneMapper.zoneIndexToOffset(0, 0, ZoomStage.TWO_DAY.window()))
        assertEquals(-12, HourlyTouchZoneMapper.zoneIndexToOffset(6, 0, ZoomStage.TWO_DAY.window()))
        assertEquals(12, HourlyTouchZoneMapper.zoneIndexToOffset(12, 0, ZoomStage.TWO_DAY.window()))
        // Base offset is added through.
        assertEquals(-26, HourlyTouchZoneMapper.zoneIndexToOffset(0, 10, ZoomStage.TWO_DAY.window()))
    }

    @Test
    fun `zoneIndexToOffset edges and center match fixed 4-hour narrow span`() {
        val zoom = ZoomStage.NARROW.window()
        assertEquals(-2, HourlyTouchZoneMapper.zoneIndexToOffset(0, 0, zoom))
        assertEquals(0, HourlyTouchZoneMapper.zoneIndexToOffset(6, 0, zoom))
        assertEquals(2, HourlyTouchZoneMapper.zoneIndexToOffset(12, 0, zoom))
    }
}
