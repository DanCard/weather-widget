package com.weatherwidget.shared.util

/**
 * The one rule, for both platforms, for what a forecast sync does between its fetch and its paint
 * (plans/261128-shared-forecast-sync-order.md).
 *
 * - [Order.INLINE]: fetch → observation fill → actuals recompute → paint. For syncs nobody is looking
 *   at ([SyncTrigger.ROUTINE]) and for Settings "Refresh data" ([SyncTrigger.USER_ALL_SOURCES]),
 *   whose one paint shows everything it refreshed.
 * - [Order.PAINT_FIRST]: fetch → `DailyHistoryRun.afterFetch` → paint → the debounced
 *   [TargetedForecastSyncRun] tail (observation fill with its unreachable retry, station network,
 *   recompute, repaint if changed). For a one-source user refresh, a user's location change, and any
 *   other sync while someone is looking ([SyncTrigger.WATCHED]).
 *
 * "Someone is looking" is read when the sync runs, never stamped on queued work: a screen-on label on
 * Android's due-wake work was lost whenever an earlier wake was already planned, and that wake ran
 * inline (plans/261128-uniform-forecast-sync.md). Each platform only supplies the facts ([trigger]);
 * the order is decided here.
 */
object ForecastSyncOrder {

    enum class Order { INLINE, PAINT_FIRST }

    enum class SyncTrigger {
        /** Nobody is looking: the cadence (or any unforced sync) with the screen off / user away. */
        ROUTINE,

        /** Settings "Refresh data": every source and its history. */
        USER_ALL_SOURCES,

        /** The user forced one source (toggle, viewing-stale tap, tap to refresh, source retry, source switch). */
        USER_TARGETED,

        /** The user picked a new location (setup screen / picker). */
        USER_LOCATION_CHANGE,

        /**
         * Someone is looking when the sync runs: Android screen interactive; desktop screen on and the
         * user not away. Covers the screen-on and resume catch-ups and a cadence sync while in use.
         */
        WATCHED,
    }

    fun of(trigger: SyncTrigger): Order = when (trigger) {
        SyncTrigger.ROUTINE, SyncTrigger.USER_ALL_SOURCES -> Order.INLINE
        SyncTrigger.USER_TARGETED, SyncTrigger.USER_LOCATION_CHANGE, SyncTrigger.WATCHED -> Order.PAINT_FIRST
    }

    /**
     * Classifies a fetching sync from what both platforms know about it. A location change wins (it
     * may also be forced); a forced sync with a target is [SyncTrigger.USER_TARGETED]; a forced
     * all-sources sync is Settings; otherwise whether [someoneLooking] (read at run time) decides.
     */
    fun trigger(
        forceRefresh: Boolean,
        targetSourceId: String?,
        allSources: Boolean,
        userLocationChange: Boolean,
        someoneLooking: Boolean,
    ): SyncTrigger = when {
        userLocationChange -> SyncTrigger.USER_LOCATION_CHANGE
        forceRefresh && targetSourceId != null -> SyncTrigger.USER_TARGETED
        forceRefresh && allSources -> SyncTrigger.USER_ALL_SOURCES
        someoneLooking -> SyncTrigger.WATCHED
        else -> SyncTrigger.ROUTINE
    }

    /** [of] ∘ [trigger]; a paint-only run (no fetch) never asks. */
    fun orderFor(
        forceRefresh: Boolean,
        targetSourceId: String?,
        allSources: Boolean,
        userLocationChange: Boolean,
        someoneLooking: Boolean,
    ): Order = of(trigger(forceRefresh, targetSourceId, allSources, userLocationChange, someoneLooking))

    /** The `SYNC_ORDER` line both platforms write once per fetching sync. */
    const val TAG = "SYNC_ORDER"

    fun line(trigger: SyncTrigger, reason: String): String =
        "trigger=${trigger.name.lowercase()} order=${of(trigger).name.lowercase()} reason=$reason"
}
