package com.weatherwidget.desktop

import com.weatherwidget.data.model.ForecastParts
import com.weatherwidget.data.remote.ForecastHorizonCadence
import com.weatherwidget.shared.util.ForecastSyncOrder

/**
 * One desktop forecast fetch, as every daemon call site describes it to
 * [DaemonRuntime.runForecastSync] — the single desktop entry point for a forecast fetch
 * (plans/261128-uniform-forecast-sync.md). It carries only facts about the request; whether someone is
 * looking is read when the sync runs, and the order is `:shared` [ForecastSyncOrder]'s.
 */
internal data class DesktopSyncRequest(
    val reason: String,
    /** The sources the paint-first tail serves (it adds the visible ones). */
    val servedSourceIds: Set<String>,
    val forceRefresh: Boolean = false,
    val targetSourceId: String? = null,
    val allSources: Boolean = false,
    val userLocationChange: Boolean = false,
    val userRefresh: Boolean = false,
    /** Settings "Refresh data": fill NWS history for every visible source before the one publish. */
    val fillObservationHistory: Boolean = false,
    /** Fetch only the recent observation window; the history fill follows (the tail, or Settings' fill). */
    val deferObservationWindow: Boolean = false,
    /** A scheduled fetch's planned parts and horizon; null = both / judge now. */
    val parts: ForecastParts? = null,
    val horizon: ForecastHorizonCadence.Horizon? = null,
) {
    fun trigger(someoneLooking: Boolean): ForecastSyncOrder.SyncTrigger =
        ForecastSyncOrder.trigger(forceRefresh, targetSourceId, allSources, userLocationChange, someoneLooking)

    /** A user-asked fetch: counts as a user sync, so the post-sync tail yields to it. */
    val userInitiated: Boolean get() = forceRefresh || userLocationChange

    companion object {
        /** A popup/CLI `FORECAST` request: one source, unless it is Settings "Refresh data" (`observationWindow`). */
        fun forFetchRequest(request: FetchRequest, effectiveSources: Collection<String>) = DesktopSyncRequest(
            reason = request.reason,
            servedSourceIds = if (request.observationWindow) effectiveSources.toSet() else setOf(request.sourceId),
            forceRefresh = true,
            targetSourceId = if (request.observationWindow) null else request.sourceId,
            allSources = request.observationWindow,
            userLocationChange = request.userLocationChange,
            userRefresh = request.userRefresh,
            fillObservationHistory = request.observationWindow,
        )

        /** Settings "Refresh data" for one of the other sources: forced, every source, no history fill of its own. */
        fun forSettingsOtherSource(sourceId: String, reason: String, userRefresh: Boolean) = DesktopSyncRequest(
            reason = reason,
            servedSourceIds = setOf(sourceId),
            forceRefresh = true,
            allSources = true,
            userRefresh = userRefresh,
        )

        /**
         * A launch refresh's fetch: a source switch (the displayed source, forced), a picker move, or a
         * startup/resume/network refresh, which is watched only if someone is looking when it runs.
         */
        fun forLaunch(reason: String, displaySourceId: String, effectiveSources: Collection<String>): DesktopSyncRequest {
            val switch = reason == SOURCE_CYCLE_REASON
            return DesktopSyncRequest(
                reason = "launch:$reason",
                servedSourceIds = if (switch) setOf(displaySourceId) else effectiveSources.toSet(),
                forceRefresh = switch,
                targetSourceId = displaySourceId.takeIf { switch },
                userLocationChange = reason == LOCATION_CHANGE_REASON,
                deferObservationWindow = true,
            )
        }

        /** A source retry is a forced fetch of that one source, as on Android. */
        fun forSourceRetry(sourceId: String, reason: String) = DesktopSyncRequest(
            reason = reason,
            servedSourceIds = setOf(sourceId),
            forceRefresh = true,
            targetSourceId = sourceId,
        )

        /** The forecast loop's cadence fetch of [sourceId] (displayed or not). */
        fun forCadence(
            sourceId: String,
            reason: String,
            parts: ForecastParts? = null,
            horizon: ForecastHorizonCadence.Horizon? = null,
        ) = DesktopSyncRequest(
            reason = reason,
            servedSourceIds = setOf(sourceId),
            parts = parts,
            horizon = horizon,
        )
    }
}
