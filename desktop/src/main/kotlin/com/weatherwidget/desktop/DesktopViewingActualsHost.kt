package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.shared.util.ViewingActualsRefresh

/** Desktop's host for the shared [ViewingActualsRefresh]: the displayed source at this site; request cooldowns kept in-process. */
internal class DesktopViewingActualsHost(
    private val dao: DesktopWeatherDao,
    private val displaySource: String,
    private val latitude: Double,
    private val longitude: Double,
    power: PowerDetector.PowerState,
    private val requests: MutableMap<String, Long>,
    private val nowMs: Long = System.currentTimeMillis(),
    private val fetchActuals: suspend () -> Unit,
) : ViewingActualsRefresh.Host {
    override val isCharging = power.isCharging
    override val batteryLevel = power.batteryLevel

    override fun viewedSourceIds(): List<String> =
        ViewingActualsRefresh.eligibleViewedSources(listOf(displaySource), latitude, longitude, nowMs)

    override fun feedIdFor(sourceId: String): String =
        ViewingActualsRefresh.feedIdFor(sourceId, latitude, longitude) ?: sourceId

    override fun lastFetchMs(sourceId: String): Long? {
        val feedId = ViewingActualsRefresh.feedIdFor(sourceId, latitude, longitude) ?: return null
        return listOfNotNull(
            dao.getLastObservationFeedFetch(feedId, latitude, longitude),
            dao.getLatestObservationFetchedAt(latitude, longitude, feedId),
        ).maxOrNull()
    }

    override fun lastRequestMs(feedId: String): Long? = requests[feedId]

    override fun markRequested(feedId: String, atMs: Long) {
        requests[feedId] = atMs
    }

    override suspend fun fetch(sourceId: String) = fetchActuals()

    override suspend fun log(tag: String, message: String) = dao.log(tag, message, "INFO")
}
