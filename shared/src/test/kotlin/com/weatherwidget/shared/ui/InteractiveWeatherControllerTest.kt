package com.weatherwidget.shared.ui

import com.weatherwidget.shared.graph.HourlyZoomCurve
import com.weatherwidget.shared.graph.ZoomStage
import com.weatherwidget.shared.months.MonthsSpan
import com.weatherwidget.shared.months.MonthsZoomAction
import com.weatherwidget.shared.util.HeaderTapRouting
import com.weatherwidget.shared.util.PreferredSourceHome
import com.weatherwidget.test.category.ShortDuration
import com.weatherwidget.util.NavigationUtils
import com.weatherwidget.widget.ViewMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate

@Category(ShortDuration::class)
class InteractiveWeatherControllerTest {

    @Test
    fun `hourly pan clamps to navigation bounds and navHourly steps by zoom navJump`() {
        val base = InteractiveWeatherState(viewMode = ViewMode.TEMPERATURE, hourlyOffset = 0)
        val jump = HourlyZoomCurve.navJumpHours(base.zoomFactor)
        assertEquals(jump, InteractiveWeatherController.navHourly(base, 1).hourlyOffset)
        assertEquals(-jump, InteractiveWeatherController.navHourly(base, -1).hourlyOffset)

        val clampedMin = InteractiveWeatherController.panHourly(base, -10_000)
        assertEquals(NavigationUtils.MIN_HOURLY_OFFSET, clampedMin.hourlyOffset)
        val clampedMax = InteractiveWeatherController.panHourly(base, 10_000)
        assertEquals(NavigationUtils.MAX_HOURLY_OFFSET, clampedMax.hourlyOffset)
    }

    @Test
    fun `hourly continuous zoom re-centers on anchor when zooming in and preserves center when zooming out`() {
        val base = InteractiveWeatherState(viewMode = ViewMode.TEMPERATURE, hourlyOffset = 2, zoomFactor = 0.4f)
        val zoomedIn = InteractiveWeatherController.zoomHourly(base, deltaZoom = -0.1f, anchorOffsetHours = 8)
        assertEquals(0.3f, zoomedIn.zoomFactor, 0.001f)
        assertEquals(8, zoomedIn.hourlyOffset)

        val zoomedOut = InteractiveWeatherController.zoomHourly(base, deltaZoom = 0.1f, anchorOffsetHours = 8)
        assertEquals(0.5f, zoomedOut.zoomFactor, 0.001f)
        assertEquals(2, zoomedOut.hourlyOffset)
    }

    @Test
    fun `toggleHourlyZoomStage cycles WIDE to NARROW to TWO_DAY and back to WIDE`() {
        val wide = InteractiveWeatherState(
            viewMode = ViewMode.TEMPERATURE,
            zoomFactor = HourlyZoomCurve.zoomFactorForStage(ZoomStage.WIDE),
        )
        val narrow = InteractiveWeatherController.toggleHourlyZoomStage(wide, tappedOffsetHours = 5)
        assertEquals(ZoomStage.NARROW, HourlyZoomCurve.nearestStage(narrow.zoomFactor))
        assertEquals(4, HourlyZoomCurve.totalSpanHoursFor(narrow.zoomFactor))
        assertEquals(5, narrow.hourlyOffset)

        val twoDay = InteractiveWeatherController.toggleHourlyZoomStage(narrow, tappedOffsetHours = 5)
        assertEquals(ZoomStage.TWO_DAY, HourlyZoomCurve.nearestStage(twoDay.zoomFactor))
        assertEquals(48, HourlyZoomCurve.totalSpanHoursFor(twoDay.zoomFactor))

        val backToWide = InteractiveWeatherController.toggleHourlyZoomStage(twoDay, tappedOffsetHours = 5)
        assertEquals(ZoomStage.WIDE, HourlyZoomCurve.nearestStage(backToWide.zoomFactor))
    }

    @Test
    fun `daily zoom adds extra history and opens Months past max density`() {
        val today = LocalDate.of(2026, 12, 6)
        val base = InteractiveWeatherState(viewMode = ViewMode.DAILY, dailyExtraHistory = 0)
        val added = InteractiveWeatherController.zoomDaily(
            state = base,
            delta = 1,
            graphWidthDp = 500f,
            columns = 6,
            canZoomOut = true,
            canZoomIn = false,
            clampedExtraHistory = 0,
            rightEdge = today.plusDays(4),
        )
        assertTrue(added is InteractiveWeatherController.DailyZoomResult.Updated)
        assertEquals(1, (added as InteractiveWeatherController.DailyZoomResult.Updated).state.dailyExtraHistory)

        val openedMonths = InteractiveWeatherController.zoomDaily(
            state = base.copy(dailyExtraHistory = 14),
            delta = 1,
            graphWidthDp = 360f,
            columns = 20,
            canZoomOut = false,
            canZoomIn = true,
            clampedExtraHistory = 14,
            rightEdge = today.plusDays(4),
        )
        assertTrue(openedMonths is InteractiveWeatherController.DailyZoomResult.OpenMonths)
        val action = (openedMonths as InteractiveWeatherController.DailyZoomResult.OpenMonths).action
        val monthsState = InteractiveWeatherController.applyMonthsAction(
            state = base,
            action = action,
            today = today,
            skipYesterday = false,
        ) { _, _ -> 6 }
        assertTrue(monthsState.isMonths)
        assertEquals(MonthsSpan.ONE, monthsState.monthsSpan)
    }

    @Test
    fun `header left tap, homeAction, and backAction route cleanly across views`() {
        val daily = InteractiveWeatherState(viewMode = ViewMode.DAILY)
        val toTemp = InteractiveWeatherController.applyHeaderLeftTap(daily, HeaderTapRouting.Zone.TEMP_AND_DELTA, isRainingNow = false)
        assertEquals(ViewMode.TEMPERATURE, toTemp.viewMode)

        val toPrecip = InteractiveWeatherController.applyHeaderLeftTap(daily, HeaderTapRouting.Zone.ICON, isRainingNow = true)
        assertEquals(ViewMode.PRECIPITATION, toPrecip.viewMode)

        // Back from hourly or daily -> null (close and sync mode to widget); back from months -> daily
        assertNull(InteractiveWeatherController.backAction(toTemp))
        assertNull(InteractiveWeatherController.backAction(toPrecip))
        val months = daily.copy(monthsView = true)
        assertFalse(InteractiveWeatherController.backAction(months)!!.monthsView)
        assertNull(InteractiveWeatherController.backAction(daily))

        // Home on daily with RESET_SOURCE returns preferred source id without exiting
        val reset = InteractiveWeatherController.homeAction(
            state = daily,
            homeDateOffset = 0,
            preferredSourceAction = PreferredSourceHome.HomeAction.RESET_SOURCE,
            preferredSourceId = "NWS",
        )
        assertEquals("NWS", reset.switchToSourceId)
        assertFalse(reset.exitFullscreen)

        // Home on daily with RECENTER_TODAY recenters without exiting
        val recenter = InteractiveWeatherController.homeAction(
            state = daily.copy(dateOffset = 4),
            homeDateOffset = 0,
            preferredSourceAction = PreferredSourceHome.HomeAction.RECENTER_TODAY,
            preferredSourceId = "NWS",
        )
        assertEquals(0, recenter.state.dateOffset)
        assertFalse(recenter.exitFullscreen)

        // Home from hourly or months returns to daily without exiting
        val fromHourly = InteractiveWeatherController.homeAction(
            state = toTemp,
            homeDateOffset = 0,
            preferredSourceAction = null,
            preferredSourceId = "NWS",
        )
        assertEquals(ViewMode.DAILY, fromHourly.state.viewMode)
        assertFalse(fromHourly.exitFullscreen)

        val fromMonths = InteractiveWeatherController.homeAction(
            state = months,
            homeDateOffset = 0,
            preferredSourceAction = null,
            preferredSourceId = "NWS",
        )
        assertFalse(fromMonths.state.monthsView)
        assertFalse(fromMonths.exitFullscreen)

        // Home on daily when already on primary API with today in view signals exitFullscreen
        val exit = InteractiveWeatherController.homeAction(
            state = daily,
            homeDateOffset = 0,
            preferredSourceAction = null,
            preferredSourceId = "NWS",
        )
        assertTrue(exit.exitFullscreen)
        assertNull(exit.switchToSourceId)
    }
}
