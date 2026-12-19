package com.weatherwidget.shared.util

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.SourceQuotaBlocks

/**
 * Keeps the viewed source's actual temperature / recent observations fresh when the user interacts
 * with the widget or popup — ONE battery-aware rule for Android and desktop:
 *
 * | Power | Staleness threshold | Scope |
 * |---|---|---|
 * | Charging (plugged in) | 10 minutes | Viewed source only |
 * | Battery ≥ 70 % | 20 minutes | Viewed source only |
 * | Battery 36–69 % (> 35 %) | 60 minutes (1 hour) | Viewed source only |
 * | Battery ≤ 35 % | None | — |
 *
 * Unlike [CurrentTempCadence] (background loops), this adds no timer or background wake: each
 * platform invokes [run] only on a known user interaction (Android widget tap, Forecast Comparison
 * or Observations open; desktop panel click, popup open, Forecast Comparison or Observations open).
 * On 36–69 % battery it fills the gap where background loops are off (≤ 65 %) or sparse (66–69 %),
 * fetching at most once per hour for the viewed source alone.
 *
 * A request blocks another for that source for [ViewingRefreshPolicy.ACTUALS_RETRY_COOLDOWN_MS]
 * (15 min) so a failing provider is not retried on every tap.
 */
object ViewingActualsRefresh {
    const val LOG_TAG = "VIEWING_ACTUALS"

    /** Resolves the actuals feed ID serving [sourceId] at ([latitude], [longitude]), or null when none serves here. */
    fun feedIdFor(sourceId: String, latitude: Double, longitude: Double): String? =
        ActualsFeedPolicy.feedFor(WeatherSource.fromDisplaySource(sourceId), latitude, longitude)?.id

    /** Filters viewed sources down to those eligible to refresh actuals here (excludes gaps, quota blocks, and uncovered feeds). */
    fun eligibleViewedSources(
        sourceIds: List<String>,
        latitude: Double,
        longitude: Double,
        nowMs: Long,
    ): List<String> = sourceIds.mapNotNull { id ->
        val source = WeatherSource.fromDisplaySource(id)
        if (source == WeatherSource.GENERIC_GAP) return@mapNotNull null
        if (SourceQuotaBlocks.isFullyBlocked(source.id, nowMs)) return@mapNotNull null
        if (ActualsFeedPolicy.feedFor(source, latitude, longitude) == null) return@mapNotNull null
        source.id
    }

    interface Host {
        val isCharging: Boolean
        val batteryLevel: Int

        /** Viewed source(s) eligible to refresh now (empty when none or quota-blocked). */
        fun viewedSourceIds(): List<String>

        /**
         * Resolves the actuals feed ID for [sourceId] at this site so display sources sharing a
         * feed share both freshness and the 15-minute request cooldown. Defaults to [sourceId].
         */
        fun feedIdFor(sourceId: String): String = sourceId

        /**
         * Last successful observation/actuals fetch for [sourceId]'s feed at this site;
         * null = never fetched here, which counts as stale.
         */
        fun lastFetchMs(sourceId: String): Long?

        /** Last viewing-actuals request time for [feedId]; null = never. */
        fun lastRequestMs(feedId: String): Long?

        fun markRequested(feedId: String, atMs: Long)

        suspend fun fetch(sourceId: String)

        suspend fun log(tag: String, message: String)
    }

    /** Requests an observation refresh for each viewed source past the battery-aware limit; returns requested source IDs. */
    suspend fun run(host: Host, trigger: String, nowMs: Long): List<String> {
        val limitMs = ViewingRefreshPolicy.actualsStaleWhileViewingMs(host.isCharging, host.batteryLevel)
            ?: return emptyList()
        val requested = mutableListOf<String>()
        val requestedFeeds = mutableSetOf<String>()
        for (id in host.viewedSourceIds()) {
            val feedId = host.feedIdFor(id)
            if (feedId in requestedFeeds) continue
            val last = host.lastFetchMs(id)
            val lastReq = host.lastRequestMs(feedId)
            val isStale = last == null || nowMs - last >= limitMs
            val cooledDown = lastReq == null || nowMs - lastReq >= ViewingRefreshPolicy.ACTUALS_RETRY_COOLDOWN_MS
            if (!isStale || !cooledDown) continue
            requestedFeeds += feedId
            requested += id
            host.markRequested(feedId, nowMs) // Before the fetch: a second trigger racing this one must not double it.
            val ageMin = last?.let { "${(nowMs - it) / 60_000L}" } ?: "none"
            val limitMin = limitMs / 60_000L
            host.log(
                LOG_TAG,
                "source=$id trigger=$trigger ageMin=$ageMin limitMin=$limitMin battery=${host.batteryLevel} charging=${host.isCharging} feed=$feedId",
            )
            host.fetch(id)
        }
        return requested
    }
}
