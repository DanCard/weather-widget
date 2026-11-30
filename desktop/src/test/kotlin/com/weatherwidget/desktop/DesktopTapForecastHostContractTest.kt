package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.shared.contract.TapForecastRefreshHostContract
import com.weatherwidget.test.category.ShortDuration
import org.junit.After
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.nio.file.Path

/**
 * Desktop SQLite half of [TapForecastRefreshHostContract], with the real request builder and a daemon
 * that answers in-process; the Android half is `AndroidTapForecastHostContractTest` (`:app`).
 */
@Category(ShortDuration::class)
class DesktopTapForecastHostContractTest : TapForecastRefreshHostContract() {
    private val paths = mutableListOf<Path>()

    override fun open(): Fixture {
        val path = Files.createTempFile("weather_contract", ".db").also { paths.add(it) }
        val dao = DesktopWeatherDao(DesktopWeatherDatabase(path).apply { initialize() })
        val sent = mutableListOf<FetchRequest>()
        var failNext = false
        val host = DesktopTapForecastHost(
            weatherDao = dao,
            request = { sourceId, reason ->
                DesktopRefreshRequests.displayedForecast(sourceId, LAT, LON, "contract", allSources = false, reason = reason)
            },
            send = { request ->
                sent += request
                if (failNext) {
                    failNext = false
                    // As DaemonFetchClient reports a failed fetch.
                    throw DaemonFetchException("SocketTimeoutException", "timeout")
                }
                FetchResponse(ok = true)
            },
        )
        return object : Fixture(host) {
            override fun fetchedSources(): List<String> {
                println("sent=$sent")
                check(sent.all { it.kind == FetchRequest.Kind.FORECAST && it.userRefresh }) { "not a forced user forecast request: $sent" }
                return sent.map { it.sourceId }
            }

            override fun failNextFetch() {
                failNext = true
            }

            override suspend fun logRows() = dao.getRecentLogs(200).map { "${it.tag}|${it.message}" }
        }
    }

    @After
    fun deleteFiles() = paths.forEach { it.toFile().deleteRecursively() }
}
