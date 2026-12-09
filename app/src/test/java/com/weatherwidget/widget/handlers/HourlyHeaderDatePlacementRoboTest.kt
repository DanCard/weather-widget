package com.weatherwidget.widget.handlers

import android.app.Application
import android.appwidget.AppWidgetManager
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.HeaderFormatter
import com.weatherwidget.test.RobolectricTest
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.widget.ViewMode
import com.weatherwidget.widget.WidgetStateManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * Integration test for Android hourly widget header date placement (`TemperatureViewHandler`,
 * `CloudCoverViewHandler`, `PrecipViewHandler`): verifies on a Fold-4-width (662 dp) widget that
 * the date sits strictly to the LEFT of the action buttons (`header_date_center`), the API label
 * stays bare ("NWS", never "Wednesday • NWS"), and action buttons stay right-pinned across pans.
 */
@Category(LongDuration::class)
@Config(sdk = [34])
class HourlyHeaderDatePlacementRoboTest : RobolectricTest() {

    private val context: Application get() = ApplicationProvider.getApplicationContext()
    private val appWidgetId = 392
    private val zoneId = ZoneId.systemDefault()
    private val fold4WidthDp = 662
    private val fold4HeightDp = 465

    @Before
    fun setUp() {
        val stateManager = WidgetStateManager(context)
        stateManager.clearWidgetState(appWidgetId)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.GOOGLE_WEATHER))
        stateManager.setCurrentDisplaySource(appWidgetId, WeatherSource.NWS)
    }

    private fun fold4Options(): Bundle = Bundle().apply {
        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, fold4WidthDp)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, fold4WidthDp)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, fold4HeightDp)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, fold4HeightDp)
    }

    private fun sampleHourly(center: LocalDateTime): List<HourlyForecastEntity> {
        val start = center.truncatedTo(ChronoUnit.HOURS).minusHours(36)
        return (0..96).map { offset ->
            val t = start.plusHours(offset.toLong())
            HourlyForecastEntity(
                dateTime = t.atZone(zoneId).toInstant().toEpochMilli(),
                temperature = 52f + (offset % 10),
                condition = "Mostly Cloudy",
                precipProbability = 0,
                cloudCover = 55,
                source = WeatherSource.NWS.id,
                fetchedAt = System.currentTimeMillis(),
                locationLat = 37.422,
                locationLon = -122.084,
            )
        }
    }

    private fun inflateAndLayout(views: RemoteViews): View {
        val density = context.resources.displayMetrics.density
        val widthPx = (fold4WidthDp * density).toInt()
        val heightPx = (fold4HeightDp * density).toInt()
        val applied = views.apply(context, FrameLayout(context))
        applied.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
        )
        applied.layout(0, 0, widthPx, heightPx)
        return applied
    }

    private fun rectInRoot(root: View, child: View): Rect {
        val rect = Rect(0, 0, child.width, child.height)
        var current: View? = child
        while (current != null && current !== root) {
            rect.offset(current.left, current.top)
            current = current.parent as? View
        }
        return rect
    }

    private fun mockWidgetManager(): Pair<AppWidgetManager, io.mockk.CapturingSlot<RemoteViews>> {
        val appWidgetManager = mockk<AppWidgetManager>()
        every { appWidgetManager.getAppWidgetOptions(appWidgetId) } returns fold4Options()
        val viewsSlot = slot<RemoteViews>()
        every { appWidgetManager.updateAppWidget(appWidgetId, capture(viewsSlot)) } returns Unit
        return appWidgetManager to viewsSlot
    }

    private suspend fun renderHourly(mode: ViewMode, centerTime: LocalDateTime): View {
        val stateManager = WidgetStateManager(context)
        stateManager.setViewMode(appWidgetId, mode)
        val (mgr, viewsSlot) = mockWidgetManager()
        val hourly = sampleHourly(centerTime)
        val now = LocalDateTime.now()
        val nowHourly = sampleHourly(now)
        when (mode) {
            ViewMode.TEMPERATURE -> TemperatureViewHandler.updateWidget(
                context = context,
                appWidgetManager = mgr,
                appWidgetId = appWidgetId,
                hourlyForecasts = hourly,
                currentTempHourlyForecasts = nowHourly,
                centerTime = centerTime,
                displaySource = WeatherSource.NWS,
                precipProbability = 0,
                lastObservedTemp = 54.0f,
                observedAt = now.atZone(zoneId).toInstant().toEpochMilli(),
            )
            ViewMode.CLOUD_COVER -> CloudCoverViewHandler.updateWidget(
                context = context,
                appWidgetManager = mgr,
                appWidgetId = appWidgetId,
                hourlyForecasts = hourly,
                currentTempHourlyForecasts = nowHourly,
                centerTime = centerTime,
                displaySource = WeatherSource.NWS,
                precipProbability = 0,
            )
            ViewMode.PRECIPITATION -> PrecipViewHandler.updateWidget(
                context = context,
                appWidgetManager = mgr,
                appWidgetId = appWidgetId,
                hourlyForecasts = hourly,
                currentTempHourlyForecasts = nowHourly,
                centerTime = centerTime,
                precipProbability = 0,
            )
            ViewMode.DAILY -> error("Hourly test only")
        }
        return inflateAndLayout(viewsSlot.captured)
    }

    @Test
    fun `Fold-4 hourly temperature, cloud, and precip place date left of buttons and keep bare source label`() = runBlocking {
        val now = LocalDateTime.now().truncatedTo(ChronoUnit.HOURS)
        val tomorrow = now.plusHours(24)
        val expectedToday = HeaderFormatter.formatHeaderDate(now.toLocalDate())
        val expectedTomorrow = HeaderFormatter.formatHeaderDate(tomorrow.toLocalDate())

        for (mode in listOf(ViewMode.TEMPERATURE, ViewMode.CLOUD_COVER, ViewMode.PRECIPITATION)) {
            val todayRoot = renderHourly(mode, now)
            val tomorrowRoot = renderHourly(mode, tomorrow)

            for ((label, root, expectedDate) in listOf(
                Triple("$mode today", todayRoot, expectedToday),
                Triple("$mode tomorrow", tomorrowRoot, expectedTomorrow),
            )) {
                val apiView = root.findViewById<TextView>(R.id.api_source)
                assertEquals("$label api_source must be bare source name", "NWS", apiView.text.toString())

                val dateView = root.findViewById<TextView>(R.id.header_date_center)
                assertEquals("$label header_date_center must be VISIBLE", View.VISIBLE, dateView.visibility)
                assertEquals("$label header_date_center text", expectedDate, dateView.text.toString())
                assertEquals("$label header_date_right stays GONE", View.GONE, root.findViewById<View>(R.id.header_date_right).visibility)

                val leftRect = rectInRoot(root, root.findViewById(R.id.current_weather_container))
                val dateRect = rectInRoot(root, dateView)
                val buttonsRect = rectInRoot(root, root.findViewById(R.id.hourly_center_header_container))
                val rightRect = rectInRoot(root, root.findViewById(R.id.top_right_header_container))

                println("$label: left=$leftRect date=$dateRect buttons=$buttonsRect right=$rightRect")
                assertFalse("$label: date $dateRect must not overlap left cluster $leftRect", Rect.intersects(leftRect, dateRect))
                assertTrue("$label: date ($dateRect) sits right of left cluster ($leftRect)", dateRect.left >= leftRect.right)
                assertTrue("$label: date ($dateRect) sits strictly LEFT of buttons ($buttonsRect)", dateRect.right <= buttonsRect.left)
                assertTrue("$label: buttons ($buttonsRect) sit left of right cluster ($rightRect)", buttonsRect.right <= rightRect.left)
            }

            // Rightmost button edge stays pinned across pans (no "Wednesday • " bloating rightCluster).
            val todayButtonsRight = rectInRoot(todayRoot, todayRoot.findViewById(R.id.hourly_center_header_container)).right
            val tomorrowButtonsRight = rectInRoot(tomorrowRoot, tomorrowRoot.findViewById(R.id.hourly_center_header_container)).right
            assertEquals("$mode buttons right edge stays pinned when panning off today", todayButtonsRight, tomorrowButtonsRight)
        }
    }
}
