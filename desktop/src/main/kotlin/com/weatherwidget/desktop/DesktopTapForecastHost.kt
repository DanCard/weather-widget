package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.shared.util.TapForecastRefreshRun

/**
 * Desktop's host for `:shared` [TapForecastRefreshRun] (a source refresh from the popup or History):
 * the fetch is a daemon request ([request] builds it, [send] waits for the reply and throws on a failed
 * fetch), with no deferred retry — the daemon process is not frozen the way Android's is. [finished]
 * is the window's follow-up: reload, the "refreshed" notice, the in-flight flag.
 */
internal class DesktopTapForecastHost(
    private val weatherDao: DesktopWeatherDao,
    private val request: (sourceId: String, reason: String) -> FetchRequest,
    private val send: suspend (FetchRequest) -> FetchResponse,
    private val finished: suspend (sourceId: String, ok: Boolean, error: Throwable?) -> Unit = { _, _, _ -> },
) : TapForecastRefreshRun.Host {
    override fun armFallback(sourceId: String, reason: String) =
        TapForecastRefreshRun.Fallback(TapForecastRefreshRun.Fallback.State.NONE)

    override suspend fun fetch(sourceId: String, reason: String): Boolean {
        send(request(sourceId, reason))
        return true
    }

    override suspend fun onFinished(sourceId: String, ok: Boolean, elapsedMs: Long, error: Throwable?) =
        finished(sourceId, ok, error)

    override fun log(tag: String, message: String, level: String) = weatherDao.log(tag, message, level)
}
