package com.weatherwidget.shared.util

import kotlinx.coroutines.CompletableDeferred

/**
 * Coordinates the single post-fetch widget paint when multiple concurrent syncs coalesce onto one
 * completed network fetch (`NET_FETCH_COALESCED reason=satisfied_under_lock`).
 *
 * The coroutine that actually ran the network fetch owns the [PaintSession] and runs one paint
 * covering all widgets (each reading its current display source), then calls [PaintSession.complete]
 * with `true` (or `false` in `finally` if it failed or was cancelled before finishing). Coalesced
 * waiters skip redundant DB loads and repaints, await [PaintSession.awaitPainted], and fall through
 * to paint themselves only if the owner did not finish (`false`).
 */
object FetchPaintCoalescer {
    const val LOG_TAG = "SYNC_PAINT_COALESCED"

    class PaintSession(
        val completedAtMs: Long,
        val fetchedSourceIds: Set<String>,
    ) {
        private val paintDone = CompletableDeferred<Boolean>()

        /** Idempotent: the first completion wins (`true` after paint succeeds, `false` in `finally`). */
        fun complete(painted: Boolean): Boolean = paintDone.complete(painted)

        /** Suspends until the owning coroutine finishes painting or exits without painting. */
        suspend fun awaitPainted(): Boolean = paintDone.await()
    }

    /**
     * Whether a caller whose fetch coalesced under the lock may wait on the owner's paint instead
     * of running its own full post-fetch pipeline. A run carrying a location-change banner always
     * runs its own paint/banner path, and UI-only runs never coalesce a network fetch.
     */
    fun shouldSkipPaint(
        coalescedSession: PaintSession?,
        hasLocationBanner: Boolean,
        uiOnly: Boolean,
    ): Boolean = coalescedSession != null && !hasLocationBanner && !uiOnly

    fun logMessage(targetSourceId: String?, fetchedSourceIds: Set<String>, ownerPainted: Boolean): String =
        "target=${targetSourceId ?: "all"} fetched=${fetchedSourceIds.joinToString(",")} ownerPainted=$ownerPainted"
}
