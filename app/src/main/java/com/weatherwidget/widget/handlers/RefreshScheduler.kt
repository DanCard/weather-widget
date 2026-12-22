package com.weatherwidget.widget.handlers

import com.weatherwidget.data.remote.SourceQuotaBlocks

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.work.ExistingWorkPolicy
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.log
import com.weatherwidget.shared.util.RefreshNotice
import com.weatherwidget.widget.BatteryFetchStrategy
import com.weatherwidget.widget.CurrentTempUpdateScheduler
import com.weatherwidget.widget.WidgetWorkScheduler

object RefreshScheduler {
    private const val TAG = "RefreshScheduler"
    private const val STALE_REFRESH_DEBOUNCE_MS = 30 * 1000L

    @Volatile
    private var isRefreshDisabledForTesting = false

    @VisibleForTesting
    internal data class RefreshScheduleDecision(
        val shouldEnqueue: Boolean,
        val policy: ExistingWorkPolicy,
        val reason: String,
        val skipReason: String? = null,
    )

    /**
     * What the last suppressed [enqueueForcedRefresh] would have enqueued. Only recorded while
     * [isRefreshDisabledForTesting] is set, so tests can assert on targeting without a WorkManager
     * harness.
     */
    @VisibleForTesting
    internal data class ForcedRefreshRequest(
        val reason: String,
        val targetSourceId: String?,
    )

    @Volatile
    @VisibleForTesting
    internal var lastForcedRefreshForTesting: ForcedRefreshRequest? = null

    @VisibleForTesting
    fun setIsRefreshDisabledForTesting(disableRefreshFlag: Boolean) {
        isRefreshDisabledForTesting = disableRefreshFlag
        lastForcedRefreshForTesting = null
    }

    internal fun isRefreshDisabledForTesting(): Boolean = isRefreshDisabledForTesting

    @VisibleForTesting
    internal fun buildRefreshScheduleDecision(
        latestSuccessfulOrContentAtMs: Long?,
        nowMs: Long,
        reason: String,
        lastEnqueueForReasonMs: Long?,
    ): RefreshScheduleDecision {
        if (!BatteryFetchStrategy.shouldRefreshStaleData(latestSuccessfulOrContentAtMs, nowMs)) {
            return RefreshScheduleDecision(
                shouldEnqueue = false,
                policy = ExistingWorkPolicy.KEEP,
                reason = reason,
                skipReason = "fresh_data",
            )
        }

        if (reason == "manual_refresh") {
            return RefreshScheduleDecision(
                shouldEnqueue = true,
                // KEEP, not REPLACE: if a sync is already running it produces fresh data; cancelling it
                // to run a duplicate segfaults ART on debuggable builds (see
                // [[samsung_widget_dead_native_sigsegv]]).
                policy = ExistingWorkPolicy.KEEP,
                reason = reason,
            )
        }

        if (lastEnqueueForReasonMs != null && nowMs - lastEnqueueForReasonMs < STALE_REFRESH_DEBOUNCE_MS) {
            return RefreshScheduleDecision(
                shouldEnqueue = false,
                policy = ExistingWorkPolicy.KEEP,
                reason = reason,
                skipReason = "debounced",
            )
        }

        return RefreshScheduleDecision(
            shouldEnqueue = true,
            policy = ExistingWorkPolicy.KEEP,
            reason = reason,
        )
    }

    fun enqueueForcedRefresh(
        context: Context,
        reason: String = "manual_refresh",
        // KEEP by default so a new forced refresh never cancels a running WeatherWidgetWorker (that
        // cancellation segfaults ART on debuggable builds — see [[samsung_widget_dead_native_sigsegv]]).
        policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP,
        initialDelayMs: Long = 0L,
        // When null the repository forces every enabled source; set this to confine the forced
        // fetch to one provider (avoids burning quota on the key-based sources).
        targetSourceId: String? = null,
    ): RefreshNotice {
        if (isRefreshDisabledForTesting) {
            Log.d(TAG, "Skipping forced refresh in test mode (reason=$reason, target=$targetSourceId)")
            lastForcedRefreshForTesting = ForcedRefreshRequest(reason, targetSourceId)
            return RefreshNotice.Queued(RefreshNotice.Kind.FORECAST)
        }

        // Read before the enqueue: under KEEP a sync already pending or running for the same target
        // (its own unique name) absorbs the request — the toast must not claim a new refresh.
        val pending = if (policy == ExistingWorkPolicy.KEEP) WidgetWorkScheduler.pendingForcedSync(context, targetSourceId) else null
        WidgetWorkScheduler.enqueueForcedSync(
            context = context,
            reason = reason,
            policy = policy,
            initialDelayMs = initialDelayMs,
            targetSourceId = targetSourceId,
        )
        return pending?.let { RefreshNotice.NotQueued(it) } ?: RefreshNotice.Queued(RefreshNotice.Kind.FORECAST)
    }

    /**
     * A forecast refresh of one source that a tap started: fetched in this process at once, with a
     * WorkManager retry beside it ([com.weatherwidget.widget.AndroidTapForecastRefresher],
     * `:shared` [com.weatherwidget.shared.util.TapForecastRefreshRun]). The notice names the source.
     */
    fun requestTapForecastRefresh(
        context: Context,
        reason: String,
        targetSourceId: String,
        userRefresh: Boolean = false,
    ): RefreshNotice {
        val sourceName = com.weatherwidget.data.model.WeatherSource.fromId(targetSourceId).shortDisplayName
        if (isRefreshDisabledForTesting) {
            Log.d(TAG, "Skipping tap forecast refresh in test mode (reason=$reason, target=$targetSourceId)")
            lastForcedRefreshForTesting = ForcedRefreshRequest(reason, targetSourceId)
            return RefreshNotice.Queued(RefreshNotice.Kind.FORECAST, sourceName)
        }
        return tapForecastRequester(context, reason, targetSourceId, userRefresh)
    }

    /** Resolved through Hilt at call time; a test seam for the in-process fetch. */
    @Volatile
    @VisibleForTesting
    internal var tapForecastRequester: (Context, String, String, Boolean) -> RefreshNotice = { context, reason, sourceId, userRefresh ->
        dagger.hilt.android.EntryPointAccessors
            .fromApplication(context.applicationContext, com.weatherwidget.di.RepositoryEntryPoint::class.java)
            .tapForecastRefresher()
            .request(sourceId, reason, userRefresh)
    }

    /**
     * Returns what it did, for the user's toast ([RefreshNotice]): the forced sync plus the current-temp
     * update (BOTH), only the latter when a pending sync absorbed the former, or why nothing was queued.
     * Null in test mode.
     */
    suspend fun refreshIfStale(
        context: Context,
        latestSuccessfulOrContentAtMs: Long?,
        reason: String,
        appLogDao: AppLogDao? = null,
        targetSourceId: String? = null,
    ): RefreshNotice? {
        if (isRefreshDisabledForTesting) {
            return null
        }
        val nowMs = System.currentTimeMillis()
        val staleReason = "stale_on_$reason"
        // A source refused until a known time stays stale until then; retrying it on every tap only
        // re-fetched everything else (2026-10-07: five sources, four times in 28 minutes).
        targetSourceId?.let { SourceQuotaBlocks.fullyBlockedUntil(it, nowMs) }?.let { until ->
            appLogDao?.log(
                "STALE_REFRESH_SKIP",
                "reason=$staleReason skip=quota_blocked source=$targetSourceId until=$until",
            )
            return RefreshNotice.NotQueued(
                RefreshNotice.Reason.QUOTA,
                sourceName = sourceName(targetSourceId),
                untilMs = until,
            )
        }
        val prefs = context.getSharedPreferences("widget_refresh", Context.MODE_PRIVATE)
        // Per source: one source's tap must not debounce the next source's (Fold 4 2026-11-30: a
        // Silurian toggle 22 s after an NWS toggle was skipped as "debounced").
        val debounceKey = debounceKey(staleReason, targetSourceId)
        val lastEnqueueMs = prefs.getLong(debounceKey, -1L).takeIf { it >= 0L }
        val decision = buildRefreshScheduleDecision(
            latestSuccessfulOrContentAtMs = latestSuccessfulOrContentAtMs,
            nowMs = nowMs,
            reason = staleReason,
            lastEnqueueForReasonMs = lastEnqueueMs,
        )
        if (!decision.shouldEnqueue) {
            appLogDao?.let {
                it.log(
                    "STALE_REFRESH_SKIP",
                    "reason=${decision.reason} skip=${decision.skipReason}",
                )
            }
            return if (decision.skipReason == "fresh_data") {
                RefreshNotice.NotQueued(
                    RefreshNotice.Reason.UP_TO_DATE,
                    sourceName = sourceName(targetSourceId),
                    ageMs = latestSuccessfulOrContentAtMs?.let { nowMs - it },
                )
            } else {
                RefreshNotice.NotQueued(RefreshNotice.Reason.ALREADY_QUEUED)
            }
        }
        val ageMin = (nowMs - (latestSuccessfulOrContentAtMs ?: 0L)) / 1000 / 60
        prefs.edit().putLong(debounceKey, nowMs).apply()
        val forecast = if (targetSourceId != null) {
            requestTapForecastRefresh(context, reason = decision.reason, targetSourceId = targetSourceId)
        } else {
            enqueueForcedRefresh(
                context,
                reason = decision.reason,
                policy = decision.policy,
            )
        }
        // The full sync above fetches weather/hourly, not current observations. Refresh the viewed
        // source's current temperature too when the unified viewing battery rule allows it (> 35%
        // or charging; unknown battery level < 0 in battery-less / test contexts also allowed).
        val battery = com.weatherwidget.widget.BatterySnapshotProvider.snapshot(context)
        val allowActuals = battery.batteryLevel < 0 ||
            com.weatherwidget.shared.util.ViewingRefreshPolicy.actualsStaleWhileViewingMs(
                isCharging = battery.isCharging,
                batteryLevel = battery.batteryLevel,
            ) != null
        if (allowActuals) {
            CurrentTempUpdateScheduler.enqueueImmediateUpdate(
                context = context,
                reason = decision.reason,
                opportunistic = false,
                targetSourceId = targetSourceId,
                userInteraction = true,
            )
        }
        appLogDao?.let {
            it.log(
                "STALE_REFRESH_ENQUEUE",
                "reason=${decision.reason} policy=${decision.policy.name} ageMin=$ageMin target=${targetSourceId ?: "all"} actuals=$allowActuals",
            )
        }
        return if (allowActuals) {
            RefreshNotice.merge(forecast, RefreshNotice.Queued(RefreshNotice.Kind.OBSERVATIONS))
        } else {
            forecast
        }
    }

    @VisibleForTesting
    internal fun debounceKey(staleReason: String, targetSourceId: String?): String =
        "last_enqueue_$staleReason" + (targetSourceId?.let { ":$it" } ?: "")

    private fun sourceName(sourceId: String?): String? =
        sourceId?.let { com.weatherwidget.data.model.WeatherSource.fromId(it).shortDisplayName }
}
