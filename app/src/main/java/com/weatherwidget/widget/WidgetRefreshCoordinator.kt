package com.weatherwidget.widget

import android.content.Context
import android.os.PowerManager
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.log
import com.weatherwidget.data.repository.FetchMetadata
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.shared.util.RefreshNotice
import com.weatherwidget.shared.util.UserRefreshThrottle
import com.weatherwidget.widget.handlers.RefreshScheduler
import com.weatherwidget.widget.handlers.WidgetIntentRouter
import kotlinx.coroutines.CancellationException

/** Owns cache repaint, freshness decisions, and widget heartbeat recovery. */
internal object WidgetRefreshCoordinator {
    suspend fun refresh(
        context: Context,
        uiOnly: Boolean,
        repository: WeatherRepository,
        requestedWidgetId: Int? = null,
        userInitiated: Boolean = !uiOnly,
    ) {
        restartHeartbeats(context)
        val snapshot = BatterySnapshotProvider.snapshot(context)
        val isCharging = snapshot.isCharging
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val isDataStale = DataFreshness.isDataStale(context)
        val freshnessSummary = DataFreshness.getVisibleSourceFreshnessSummary(context)
        WeatherDatabase.getDatabase(context).appLogDao().log(
            "REFRESH_DECISION",
            "uiOnlyRequested=$uiOnly userInitiated=$userInitiated charging=$isCharging interactive=${powerManager.isInteractive} " +
                "isDataStale=$isDataStale targetWidget=${requestedWidgetId ?: "all"} $freshnessSummary",
            "INFO",
        )
        val syncNotice = if (userInitiated) {
            // Free, non-blocking radar check (2-min throttle) even when forecasts are rate-limited
            // (plans/261203-radar-refresh-live-priority-and-user-trigger.md).
            AndroidUserRadarRefresh.trigger(context, reason = "user_refresh:widget")
            val nowMs = System.currentTimeMillis()
            val stateManager = WidgetStateManager(context)
            val displaySource = requestedWidgetId?.let { stateManager.getCurrentDisplaySource(it) } ?: stateManager.getPrimarySource()
            val sourceId = displaySource.id
            val location = ActiveLocationResolver.current(context)
            val stampKey = SettingsRefreshPartitionLoader.userRefreshKey(sourceId, location)
            val lastUserRefreshMs = FetchMetadata.getLastUserRefreshTime(context, stampKey)
            val lastFetchMs = SettingsRefreshPartitionLoader.lastFetchMs(context, stateManager, sourceId, location)
            when (val decision = UserRefreshThrottle.check(lastUserRefreshMs, nowMs, lastFetchMs)) {
                is UserRefreshThrottle.Decision.Throttled -> {
                    WeatherDatabase.getDatabase(context).appLogDao().log(
                        "USER_REFRESH_THROTTLED",
                        "source=$sourceId elapsedMin=${decision.elapsedMinutes} waitMin=${decision.remainingMinutes}",
                        "INFO",
                    )
                    RefreshNotice.NotQueued(
                        RefreshNotice.Reason.RATE_LIMITED,
                        sourceName = displaySource.name,
                        elapsedMinutes = decision.elapsedMinutes,
                        remainingMinutes = decision.remainingMinutes,
                    )
                }
                is UserRefreshThrottle.Decision.Allowed -> {
                    FetchMetadata.setLastUserRefreshTime(context, nowMs, stampKey)
                    // One source (user, 2026-11-01): only Settings' Refresh data covers them all. So
                    // "completed" names the source "queued" did. Others still fetch when due. Fetched
                    // in-process at once (plans/261130-tap-forecast-refresh-survives-samsung-job-stop.md).
                    RefreshScheduler.requestTapForecastRefresh(
                        context = context,
                        reason = SyncDoneNotice.WIDGET_TAP_REASON,
                        targetSourceId = sourceId,
                        userRefresh = true,
                    )
                }
            }
        } else if (WidgetRefreshPolicy.shouldTriggerNetworkFetchAfterRefresh(uiOnly, isDataStale)) {
            val pending = WidgetWorkScheduler.pendingForcedSync(context, targetSourceId = null)
            // Not forced: "stale" now means some source is due under the cadence, and a normal sync
            // fetches exactly the due sources. Forcing refetched every source, fresh or not.
            WidgetWorkScheduler.enqueueRedundantImmediateSync(
                context = context,
                forceRefresh = false,
                reason = "refresh_action_stale",
            )
            pending?.let { RefreshNotice.NotQueued(it) } ?: RefreshNotice.Queued(RefreshNotice.Kind.FORECAST)
        } else {
            null
        }
        // "Tap to refresh" is the user asking for data, so it says what happened either way, and at
        // once: the repaint below took 4.5 s for one widget on the Fold 4 (2026-11-01). The ui-only
        // repaints app screens send on close stay silent.
        val noticeIds = if (userInitiated) {
            requestedWidgetId?.let { intArrayOf(it) } ?: SyncDoneNotice.widgetIds(context)
        } else {
            null
        }
        // A notice naming the tapped widget's source speaks for that source only (SourceBanner).
        val syncNoticeOwner = (syncNotice as? RefreshNotice.Queued)?.sourceName?.let {
            requestedWidgetId?.let { id -> WidgetStateManager(context).getCurrentDisplaySource(id).id }
        }
        if (noticeIds != null && syncNotice != null) {
            RefreshToast.show(context, "widget_tap_to_refresh", syncNotice, noticeIds, ownerSourceId = syncNoticeOwner)
        }
        val cacheNotice = repaintFromCache(context, repository, requestedWidgetId)
        Log.d(
            TAG,
            "Direct cache repaint target=${requestedWidgetId ?: "all"} uiOnly=$uiOnly userInitiated=$userInitiated stale=$isDataStale",
        )
        // A rate-limited tap can still queue from the repaint's own stale check: that is what happened.
        if (noticeIds != null && cacheNotice is RefreshNotice.Queued && syncNotice !is RefreshNotice.Queued) {
            RefreshToast.show(context, "widget_tap_to_refresh", cacheNotice, noticeIds)
        }
        if (userInitiated) {
            if (syncNotice !is RefreshNotice.NotQueued) {
                enqueueHistoryGapFill(context)
            }
        } else if (WidgetRefreshPolicy.shouldRunHistoryGapFillAfterRefresh(uiOnly, isDataStale)) {
            enqueueHistoryGapFill(context)
        }
    }

    suspend fun restartHeartbeats(context: Context) {
        UIUpdateScheduler(context).scheduleNextUpdate()
        val snapshot = BatterySnapshotProvider.snapshot(context)
        val isCharging = snapshot.isCharging
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (
            CurrentTempFetchPolicy.shouldScheduleChargingLoop(
                isCharging,
                powerManager.isInteractive,
                snapshot.batteryLevel,
            )
        ) {
            CurrentTempUpdateScheduler.scheduleNextChargingUpdate(
                context,
                isScreenInteractive = powerManager.isInteractive,
            )
        }
    }

    /**
     * Fresh-data Refresh: the daily NWS gap fill alone. The worker runs the shared
     * [com.weatherwidget.shared.observations.NwsGapFillRun.dailyForSources], which owns the "does a
     * visible source read NWS?" gate, so it is not repeated here. Best-effort: the toast already
     * reflects the repaint.
     */
    private suspend fun enqueueHistoryGapFill(context: Context) {
        val appLogDao = WeatherDatabase.getDatabase(context).appLogDao()
        try {
            val (lat, lon) = ActiveLocationResolver.resolve(
                context, WidgetStateManager(context), WeatherDatabase.getDatabase(context).forecastDao(),
            ) ?: return
            WidgetWorkScheduler.enqueueHistoryGapFill(context, lat, lon, reason = "user_refresh:widget")
            appLogDao.log("OBS_DAILY_GAP_FILL_ENQUEUE", "reason=user_refresh:widget", "INFO")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "History gap-fill enqueue failed", e)
            appLogDao.log("OBS_DAILY_GAP_FILL_ENQUEUE_FAIL", "${e.javaClass.simpleName}: ${e.message}", "ERROR")
        }
    }

    @VisibleForTesting
    internal suspend fun repaintFromCache(
        context: Context,
        repository: WeatherRepository,
        requestedWidgetId: Int?,
    ): RefreshNotice? =
        if (requestedWidgetId == null) {
            WidgetIntentRouter.renderAllWidgetsFromCache(context, repository)
        } else {
            WidgetIntentRouter.renderWidgetFromCache(context, requestedWidgetId, repository)
        }

    private const val TAG = "WidgetRefreshCoordinator"
}
