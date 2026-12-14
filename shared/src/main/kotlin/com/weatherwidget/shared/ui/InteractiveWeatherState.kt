package com.weatherwidget.shared.ui

import com.weatherwidget.shared.graph.HourlyZoomCurve
import com.weatherwidget.shared.graph.HourlyZoomRules
import com.weatherwidget.shared.graph.ZoomStage
import com.weatherwidget.shared.months.MonthsDailyJump
import com.weatherwidget.shared.months.MonthsSpan
import com.weatherwidget.shared.months.MonthsViewport
import com.weatherwidget.shared.months.MonthsZoomAction
import com.weatherwidget.shared.months.MonthsZoomController
import com.weatherwidget.shared.util.GraphSelector
import com.weatherwidget.shared.util.HeaderTapRouting
import com.weatherwidget.shared.util.PreferredSourceHome
import com.weatherwidget.util.NavigationUtils
import com.weatherwidget.widget.ViewMode
import java.time.LocalDate

/**
 * Shared interactive viewport state owned by `:shared` and driven by both Desktop's `WidgetPopup`
 * and Android's `FullscreenWidgetActivity`.
 */
data class InteractiveWeatherState(
    val viewMode: ViewMode = ViewMode.DAILY,
    val monthsView: Boolean = false,
    val monthsSpan: MonthsSpan = MonthsSpan.DEFAULT,
    val monthsEnd: LocalDate? = null,
    val dateOffset: Int = 0,
    val dailyExtraHistory: Int = 0,
    val hourlyOffset: Int = 0,
    val zoomFactor: Float = HourlyZoomCurve.DEFAULT_ZOOM_FACTOR,
) {
    val isHourly: Boolean get() = viewMode.isHourly
    val isMonths: Boolean get() = viewMode == ViewMode.DAILY && monthsView
}

/**
 * Pure state-transition controller for the interactive weather viewport.
 *
 * Centralizes pan/zoom/stage/day-tap/months/header-tap/home rules so Desktop and Android full-screen
 * share identical navigation semantics without duplicating logic in platform UI code.
 */
object InteractiveWeatherController {
    /** Days stepped by nav arrows or keyboard arrows in the Months view. */
    const val MONTHS_KEY_PAN_DAYS = 7

    /** Upper bound on extra history days prepended by daily zoom-out. */
    const val DAILY_MAX_EXTRA_HISTORY = 14

    /** Clamped hourly pan by [deltaHours]. */
    fun panHourly(state: InteractiveWeatherState, deltaHours: Int): InteractiveWeatherState {
        val nextOffset = (state.hourlyOffset + deltaHours)
            .coerceIn(NavigationUtils.MIN_HOURLY_OFFSET, NavigationUtils.MAX_HOURLY_OFFSET)
        return if (nextOffset == state.hourlyOffset) state else state.copy(hourlyOffset = nextOffset)
    }

    /** Steps hourly view left (`direction < 0`) or right (`direction > 0`) by [HourlyZoomCurve.navJumpHours]. */
    fun navHourly(state: InteractiveWeatherState, direction: Int): InteractiveWeatherState {
        if (direction == 0) return state
        val jump = HourlyZoomCurve.navJumpHours(state.zoomFactor)
        return panHourly(state, if (direction < 0) -jump else jump)
    }

    /**
     * Continuous hourly zoom (desktop scroll wheel or Android pinch).
     * Zooming in (`deltaZoom < 0`) re-centers on [anchorOffsetHours]; zooming out keeps the current center.
     */
    fun zoomHourly(
        state: InteractiveWeatherState,
        deltaZoom: Float,
        anchorOffsetHours: Int,
    ): InteractiveWeatherState {
        val nextFactor = (state.zoomFactor + deltaZoom).coerceIn(0f, 1f)
        if (nextFactor == state.zoomFactor) return state
        val nextOffset = if (deltaZoom < 0f) {
            anchorOffsetHours.coerceIn(NavigationUtils.MIN_HOURLY_OFFSET, NavigationUtils.MAX_HOURLY_OFFSET)
        } else {
            state.hourlyOffset
        }
        return state.copy(zoomFactor = nextFactor, hourlyOffset = nextOffset)
    }

    /**
     * Body-tap zoom toggle across all hourly graphs: advances one [ZoomStage]
     * (`WIDE → NARROW → TWO_DAY → WIDE`) and re-centers on [tappedOffsetHours].
     */
    fun toggleHourlyZoomStage(
        state: InteractiveWeatherState,
        tappedOffsetHours: Int,
    ): InteractiveWeatherState {
        val current = HourlyZoomCurve.nearestStage(state.zoomFactor)
        val next = current.next()
        return state.copy(
            zoomFactor = HourlyZoomCurve.zoomFactorForStage(next),
            hourlyOffset = tappedOffsetHours.coerceIn(
                NavigationUtils.MIN_HOURLY_OFFSET,
                NavigationUtils.MAX_HOURLY_OFFSET,
            ),
        )
    }

    /** Earliest visible hours back from now — drives on-demand deep history fetching. */
    fun earliestVisibleHoursBack(state: InteractiveWeatherState): Int =
        HourlyZoomCurve.backHoursFor(state.zoomFactor) - state.hourlyOffset

    /** Direction-gated daily pan by [steps] columns. */
    fun panDaily(
        state: InteractiveWeatherState,
        steps: Int,
        canNavigateLeft: Boolean,
        canNavigateRight: Boolean,
        clampedDateOffset: Int,
    ): InteractiveWeatherState {
        if (steps == 0) return state
        val blocked = (steps < 0 && !canNavigateLeft) || (steps > 0 && !canNavigateRight)
        if (blocked) return state
        val target = clampedDateOffset + steps
        return if (target == state.dateOffset) state else state.copy(dateOffset = target)
    }

    /**
     * Result of a daily zoom step: either an updated [InteractiveWeatherState] directly, or a
     * [MonthsZoomAction.OpenMonths] transition when zooming out past the densest daily view.
     */
    sealed class DailyZoomResult {
        data class Updated(val state: InteractiveWeatherState) : DailyZoomResult()
        data class OpenMonths(val action: MonthsZoomAction.OpenMonths) : DailyZoomResult()
    }

    fun zoomDaily(
        state: InteractiveWeatherState,
        delta: Int,
        graphWidthDp: Float,
        columns: Int,
        canZoomOut: Boolean,
        canZoomIn: Boolean,
        clampedExtraHistory: Int,
        rightEdge: LocalDate,
    ): DailyZoomResult {
        if (delta == 0) return DailyZoomResult.Updated(state)
        if (delta > 0) {
            val action = MonthsZoomController.dailyZoomOut(
                graphWidthDp = graphWidthDp,
                columns = columns,
                canAddColumn = canZoomOut,
                rightEdge = rightEdge,
            )
            if (action is MonthsZoomAction.OpenMonths) {
                return DailyZoomResult.OpenMonths(action)
            }
        }
        val blocked = delta < 0 && !canZoomIn
        if (blocked) return DailyZoomResult.Updated(state)
        val target = (clampedExtraHistory + delta).coerceIn(0, DAILY_MAX_EXTRA_HISTORY)
        return DailyZoomResult.Updated(
            if (target == state.dailyExtraHistory) state else state.copy(dailyExtraHistory = target),
        )
    }

    /**
     * Applies a shared [MonthsZoomAction] to [state], asking [columnsAt] for the daily column count
     * at each candidate offset (matching Desktop's `DesktopMonthsModel.apply`).
     */
    fun applyMonthsAction(
        state: InteractiveWeatherState,
        action: MonthsZoomAction,
        today: LocalDate,
        skipYesterday: Boolean,
        columnsAt: (extraHistory: Int, offset: Int) -> Int,
    ): InteractiveWeatherState = when (action) {
        MonthsZoomAction.None, MonthsZoomAction.AddHistoryColumn -> state
        is MonthsZoomAction.OpenMonths -> state.copy(
            viewMode = ViewMode.DAILY,
            monthsView = true,
            monthsSpan = action.span,
            monthsEnd = action.endDate,
        )
        is MonthsZoomAction.SetSpan -> state.copy(monthsSpan = action.span)
        is MonthsZoomAction.BackToDaily -> state.copy(
            viewMode = ViewMode.DAILY,
            monthsView = false,
            dateOffset = MonthsDailyJump.offsetWithRightEdge(
                action.rightEdge,
                today,
                skipYesterday,
            ) { offset -> columnsAt(state.dailyExtraHistory, offset) },
        )
        is MonthsZoomAction.OpenDaily -> state.copy(
            viewMode = ViewMode.DAILY,
            monthsView = false,
            dailyExtraHistory = 0,
            dateOffset = MonthsDailyJump.offsetCentring(
                action.date,
                today,
                skipYesterday,
            ) { offset -> columnsAt(0, offset) },
        )
    }

    /** Pans the Months view by [days], clamped to [bounds]. */
    fun panMonths(
        state: InteractiveWeatherState,
        currentWindowEnd: LocalDate,
        days: Int,
        bounds: ClosedRange<LocalDate>?,
    ): InteractiveWeatherState {
        val nextEnd = MonthsViewport.pan(currentWindowEnd, days, state.monthsSpan, bounds)
        return if (nextEnd == currentWindowEnd) state else state.copy(monthsEnd = nextEnd)
    }

    /** Switches view via header left-cluster tap ([HeaderTapRouting]). */
    fun applyHeaderLeftTap(
        state: InteractiveWeatherState,
        zone: HeaderTapRouting.Zone,
        isRainingNow: Boolean,
    ): InteractiveWeatherState {
        val nextView = HeaderTapRouting.target(zone, state.viewMode, isRainingNow)
        return state.copy(
            viewMode = nextView,
            monthsView = false,
            hourlyOffset = if (nextView.isHourly && !state.viewMode.isHourly) 0 else state.hourlyOffset,
        )
    }

    /** Cycles the hourly graph selector (`TEMPERATURE → CLOUD_COVER → PRECIPITATION → TEMPERATURE`). */
    fun cycleGraphSelector(state: InteractiveWeatherState): InteractiveWeatherState =
        state.copy(viewMode = GraphSelector.next(state.viewMode), monthsView = false)

    /** Cycles views including Daily (`DAILY → TEMPERATURE → CLOUD_COVER → PRECIPITATION → DAILY`). */
    fun cycleViewWithDaily(state: InteractiveWeatherState): InteractiveWeatherState =
        state.copy(viewMode = GraphSelector.nextWithDaily(state.viewMode), monthsView = false)

    /**
     * Header Home button action:
     * - From any hourly view: returns to Daily (exiting Months if somehow set).
     * - From Months view: returns to today's Daily view (`dateOffset = 0`, `dailyExtraHistory = 0`).
     * - From Daily view: applies [PreferredSourceHome.HomeAction] (recenter to [homeDateOffset] or
     *   switch to the primary source), or signals [HomeOutcome.exitFullscreen] when already at
     *   today's Daily view on the primary source.
     */
    data class HomeOutcome(
        val state: InteractiveWeatherState,
        val switchToSourceId: String? = null,
        val exitFullscreen: Boolean = false,
    )

    fun homeAction(
        state: InteractiveWeatherState,
        homeDateOffset: Int,
        preferredSourceAction: PreferredSourceHome.HomeAction?,
        preferredSourceId: String? = null,
    ): HomeOutcome {
        if (state.isHourly) {
            return HomeOutcome(state.copy(viewMode = ViewMode.DAILY, monthsView = false))
        }
        if (state.monthsView) {
            return HomeOutcome(
                state.copy(viewMode = ViewMode.DAILY, monthsView = false, dateOffset = 0, dailyExtraHistory = 0),
            )
        }
        return when (preferredSourceAction) {
            null -> HomeOutcome(state = state, exitFullscreen = true)
            PreferredSourceHome.HomeAction.RECENTER_TODAY -> HomeOutcome(state.copy(dateOffset = homeDateOffset))
            PreferredSourceHome.HomeAction.RESET_SOURCE -> HomeOutcome(
                state = state,
                switchToSourceId = preferredSourceId,
            )
        }
    }

    /** Opens a tapped day's hourly view (`DayClickResolver` target view + offset + zoom). */
    fun openDayHourly(
        state: InteractiveWeatherState,
        targetView: ViewMode,
        hourlyOffset: Int,
        zoomFactor: Float,
    ): InteractiveWeatherState = state.copy(
        viewMode = targetView,
        monthsView = false,
        hourlyOffset = hourlyOffset.coerceIn(NavigationUtils.MIN_HOURLY_OFFSET, NavigationUtils.MAX_HOURLY_OFFSET),
        zoomFactor = zoomFactor.coerceIn(0f, 1f),
    )

    /**
     * Android Back navigation inside the full-screen viewer:
     * - Months → Daily (home-screen widgets have no inline Months view)
     * - Hourly or Daily → null (close Activity and sync the active mode back to the widget;
     *   header Home button / temp tap still return Hourly → Daily inside Fullscreen)
     */
    fun backAction(state: InteractiveWeatherState): InteractiveWeatherState? = when {
        state.monthsView -> state.copy(monthsView = false)
        else -> null
    }
}
