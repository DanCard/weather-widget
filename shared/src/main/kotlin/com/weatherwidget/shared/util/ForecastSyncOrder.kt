package com.weatherwidget.shared.util

/**
 * The one rule, for both platforms, for what a forecast sync does between its fetch and its paint
 * (plans/261128-shared-forecast-sync-order.md).
 *
 * - [Order.INLINE]: fetch → observation fill → actuals recompute → paint. For syncs nobody is waiting
 *   on ([SyncTrigger.ROUTINE]) and for Settings "Refresh data" ([SyncTrigger.USER_ALL_SOURCES]),
 *   whose one paint shows everything it refreshed.
 * - [Order.PAINT_FIRST]: fetch → `DailyHistoryRun.afterFetch` → paint → the debounced
 *   [TargetedForecastSyncRun] tail (observation fill with its unreachable retry, station network,
 *   recompute, repaint if changed). For syncs someone is looking at: a one-source user refresh, a
 *   user's location change, and the catch-up when the screen comes on (Android) or the desktop
 *   resumes, reconnects or starts.
 *
 * Each platform only says which [SyncTrigger] it is running ([trigger]); the order is decided here.
 * Desktop once had its own third order for catch-up (publish → inline fill → publish, with its own
 * retry loop), and Android's location change backfilled for 52 s before its first paint because the
 * desktop fix never reached it (2026-11-28).
 */
object ForecastSyncOrder {

    enum class Order { INLINE, PAINT_FIRST }

    enum class SyncTrigger {
        /** The cadence: a due source, nobody necessarily looking. */
        ROUTINE,

        /** Settings "Refresh data": every source and its history. */
        USER_ALL_SOURCES,

        /** The user forced one source (toggle, viewing-stale tap, tap to refresh, source retry, source switch). */
        USER_TARGETED,

        /** The user picked a new location (setup screen / picker). */
        USER_LOCATION_CHANGE,

        /** Someone is about to look: Android screen-on due-time sync; desktop resume, network, startup. */
        CATCH_UP,
    }

    fun of(trigger: SyncTrigger): Order = when (trigger) {
        SyncTrigger.ROUTINE, SyncTrigger.USER_ALL_SOURCES -> Order.INLINE
        SyncTrigger.USER_TARGETED, SyncTrigger.USER_LOCATION_CHANGE, SyncTrigger.CATCH_UP -> Order.PAINT_FIRST
    }

    /**
     * Classifies a fetching sync from what both platforms know about it. A location change wins (it
     * may also be forced); a forced sync with a target is [SyncTrigger.USER_TARGETED]; a forced
     * all-sources sync is Settings; otherwise a catch-up or the cadence.
     */
    fun trigger(
        forceRefresh: Boolean,
        targetSourceId: String?,
        allSources: Boolean,
        userLocationChange: Boolean,
        catchUp: Boolean,
    ): SyncTrigger = when {
        userLocationChange -> SyncTrigger.USER_LOCATION_CHANGE
        forceRefresh && targetSourceId != null -> SyncTrigger.USER_TARGETED
        forceRefresh && allSources -> SyncTrigger.USER_ALL_SOURCES
        catchUp -> SyncTrigger.CATCH_UP
        else -> SyncTrigger.ROUTINE
    }

    /** [of] ∘ [trigger]; a paint-only run (no fetch) never asks. */
    fun orderFor(
        forceRefresh: Boolean,
        targetSourceId: String?,
        allSources: Boolean,
        userLocationChange: Boolean,
        catchUp: Boolean,
    ): Order = of(trigger(forceRefresh, targetSourceId, allSources, userLocationChange, catchUp))

    /** The `SYNC_ORDER` line both platforms write once per fetching sync. */
    const val TAG = "SYNC_ORDER"

    fun line(trigger: SyncTrigger, reason: String): String =
        "trigger=${trigger.name.lowercase()} order=${of(trigger).name.lowercase()} reason=$reason"
}
