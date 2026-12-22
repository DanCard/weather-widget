package com.weatherwidget.widget

import android.content.Context
import android.util.Log
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.log
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.FetchMetadata
import com.weatherwidget.shared.util.ViewingActualsRefresh
import kotlinx.coroutines.CancellationException

/**
 * Android's host for the shared [ViewingActualsRefresh]: keeps the viewed source's actual
 * temperature / recent observations fresh on real widget interactions or data-screen opens,
 * following the unified battery rule (charging 10 min, battery ≥ 70 % 20 min, battery 36–69 %
 * 60 min, battery ≤ 35 % none). Silent and targeted to the viewed source alone.
 */
internal object ViewingActualsRefresher {
    private const val TAG = "ViewingActualsRefresher"

    class AndroidHost(
        private val stateManager: WidgetStateManager,
        private val viewedSource: WeatherSource,
        override val isCharging: Boolean,
        override val batteryLevel: Int,
        private val lat: Double,
        private val lon: Double,
        private val nowMs: Long,
        /** Last successful observation fetch for [feedId] at ([lat], [lon]); 0 when never. */
        private val lastFeedSuccessMs: (String) -> Long,
        private val appLogDao: AppLogDao,
        private val fetchSource: suspend (String) -> Unit,
    ) : ViewingActualsRefresh.Host {
        override fun viewedSourceIds(): List<String> =
            ViewingActualsRefresh.eligibleViewedSources(listOf(viewedSource.id), lat, lon, nowMs)

        override fun feedIdFor(sourceId: String): String =
            ViewingActualsRefresh.feedIdFor(sourceId, lat, lon) ?: sourceId

        override fun lastFetchMs(sourceId: String): Long? {
            val feedId = ViewingActualsRefresh.feedIdFor(sourceId, lat, lon) ?: return null
            return lastFeedSuccessMs(feedId).takeIf { it > 0L }
        }

        override fun lastRequestMs(feedId: String): Long? =
            stateManager.getViewingActualsRequest(feedId)

        override fun markRequested(feedId: String, atMs: Long) =
            stateManager.markViewingActualsRequest(feedId, atMs)

        override suspend fun fetch(sourceId: String) = fetchSource(sourceId)

        override suspend fun log(tag: String, message: String) = appLogDao.log(tag, message, "INFO")
    }

    /**
     * Runs post-paint on real widget interactions (`Origin.USER_INTERACTION` only): refresh
     * repaints and resizes are not user looks.
     */
    suspend fun onRender(context: Context, appWidgetId: Int, origin: WidgetPushDispatcher.Origin) {
        if (origin != WidgetPushDispatcher.Origin.USER_INTERACTION) return
        val (lat, lon) = ActiveLocationResolver.current(context) ?: return
        val source = WidgetStateManager(context).getCurrentDisplaySource(appWidgetId)
        check(context, source, lat, lon, "widget_tap") { sourceId ->
            CurrentTempUpdateScheduler.enqueueImmediateUpdate(
                context = context,
                reason = "viewing_actuals:widget_tap",
                opportunistic = false,
                force = true,
                targetSourceId = sourceId,
                userInteraction = true,
            )
        }
    }

    /** Forecast Comparison or Observations opened on [source]. */
    suspend fun onScreenOpen(
        context: Context,
        source: WeatherSource,
        lat: Double,
        lon: Double,
        trigger: String,
        fetch: suspend (String) -> Unit = { sourceId ->
            CurrentTempUpdateScheduler.enqueueImmediateUpdate(
                context = context,
                reason = "viewing_actuals:$trigger",
                opportunistic = false,
                force = true,
                targetSourceId = sourceId,
                userInteraction = true,
            )
        },
    ) = check(context, source, lat, lon, trigger, fetch)

    private suspend fun check(
        context: Context,
        source: WeatherSource,
        lat: Double,
        lon: Double,
        trigger: String,
        fetchSource: suspend (String) -> Unit,
    ) {
        if (com.weatherwidget.widget.handlers.RefreshScheduler.isRefreshDisabledForTesting()) {
            Log.d(TAG, "Skipping viewing actuals check in test mode (trigger=$trigger, source=${source.id})")
            return
        }
        try {
            val battery = BatterySnapshotProvider.snapshot(context)
            val nowMs = System.currentTimeMillis()
            val host = AndroidHost(
                stateManager = WidgetStateManager(context),
                viewedSource = source,
                isCharging = battery.isCharging,
                batteryLevel = battery.batteryLevel,
                lat = lat,
                lon = lon,
                nowMs = nowMs,
                lastFeedSuccessMs = { feedId ->
                    FetchMetadata.getLastCurrentTempFeedSuccessTime(context, feedId, lat, lon)
                },
                appLogDao = WeatherDatabase.getDatabase(context).appLogDao(),
                fetchSource = fetchSource,
            )
            ViewingActualsRefresh.run(host, trigger, nowMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Viewing actuals check failed", e)
        }
    }
}
