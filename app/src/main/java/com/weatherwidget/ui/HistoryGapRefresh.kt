package com.weatherwidget.ui

import android.content.Context
import android.util.Log
import androidx.work.ExistingWorkPolicy
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.widget.WidgetWorkScheduler

/**
 * The Forecast Comparison screen's background fetch for a source whose recent days still lack
 * daily_history after a local recompute.
 *
 * Targeted at that source alone: an untargeted forced sync refetches every metered source, and only
 * Settings → Refresh data refreshes all of them. Tablet 2026-11-27: two untargeted
 * `history_missing_extremes_TOMORROW_IO` syncs 22 s apart each spent 8 Google forecast/hours pages
 * (16 of the project's 100/day) to fill a Tomorrow.io gap. One request per screen and source per
 * [COOLDOWN_MS], keyed like the widget's missing-data refreshes: a gap the provider cannot fill
 * (Tomorrow.io keeps 24 h of history) would otherwise be re-asked on every summary load.
 */
internal object HistoryGapRefresh {
    private const val TAG = "HistoryGapRefresh"

    /** [WidgetStateManager.shouldRefreshMissingData]'s refresh type for this screen's requests. */
    const val REFRESH_TYPE = "comparison_history_gap"

    /** The widget's missing-data cooldown (`MissingDataRefreshHelper`). */
    const val COOLDOWN_MS = 5 * 60 * 1000L

    fun reason(source: WeatherSource): String = "history_missing_extremes_${source.id}"

    /** Enqueues a forced sync of [source] alone unless one was asked within [COOLDOWN_MS]; returns whether it did. */
    fun request(
        context: Context,
        stateManager: WidgetStateManager,
        widgetId: Int,
        source: WeatherSource,
    ): Boolean {
        if (!stateManager.shouldRefreshMissingData(widgetId, source.id, REFRESH_TYPE, COOLDOWN_MS)) {
            Log.d(TAG, "skip source=${source.id} widget=$widgetId reason=cooldown")
            return false
        }
        // KEEP joins a pending sync for this source; one forced for another source would never
        // fetch this one, so enqueueForcedSync queues a follow-up behind it instead.
        val enqueue = WidgetWorkScheduler.enqueueForcedSync(
            context = context,
            reason = reason(source),
            policy = ExistingWorkPolicy.KEEP,
            targetSourceId = source.id,
        )
        stateManager.markMissingDataRefreshRequested(widgetId, source.id, REFRESH_TYPE)
        Log.d(TAG, "enqueued source=${source.id} widget=$widgetId followUp=${enqueue.followUp}")
        return true
    }
}
