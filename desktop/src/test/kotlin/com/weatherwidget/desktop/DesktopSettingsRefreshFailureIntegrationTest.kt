package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.CurrentTempStatusLog
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.local.desktop.SourceRetryLog
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.RefreshOutcome
import com.weatherwidget.shared.util.SettingsRefreshAllSources
import com.weatherwidget.shared.util.UserRefreshStampKey
import com.weatherwidget.shared.util.UserRefreshThrottle
import com.weatherwidget.test.category.ShortDuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Path

/**
 * End-to-end integration test over real SQLite and a real Unix domain socket
 * ([DaemonFetchServer] / [DaemonFetchClient]) verifying that `OTHER_SOURCES` returns
 * `failedSourceIds`, clearing the pre-stamped user-refresh timestamp for failed sources lets
 * subsequent Settings or Forecast Comparison refreshes retry immediately while keeping succeeded
 * sources throttled, and the Settings outcome text names the failed source + retry wait
 * (`plans/261204-desktop-failure-banner-and-refresh-fixes.md`).
 */
@Category(ShortDuration::class)
class DesktopSettingsRefreshFailureIntegrationTest {
    private lateinit var dir: Path
    private lateinit var dbPath: Path
    private lateinit var dao: DesktopWeatherDao
    private val daemonScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: DaemonFetchServer? = null

    private val lat = 37.4166
    private val lon = -122.0889
    private val config = DesktopConfig(
        lat = lat,
        lon = lon,
        label = "Mountain View",
        settings = DesktopSettings(
            weatherSource = WeatherSource.SILURIAN.id,
            visibleSources = listOf(WeatherSource.SILURIAN.id, WeatherSource.NWS.id, WeatherSource.OPEN_METEO.id),
        ),
    )

    @Before
    fun setUp() {
        dir = Files.createTempDirectory(Path.of("/tmp"), "srf")
        dbPath = Files.createTempFile("settings-refresh-fail", ".db")
        dao = DesktopWeatherDao(DesktopWeatherDatabase(dbPath).apply { initialize() })
    }

    @After
    fun tearDown() {
        server?.close()
        daemonScope.cancel()
        dir.toFile().deleteRecursively()
        Files.deleteIfExists(dbPath)
    }

    @Test
    fun `OTHER_SOURCES reports failedSourceIds so failed sources are unthrottled and named in outcome`() = runBlocking {
        val nowMs = System.currentTimeMillis()
        val retryAtMs = nowMs + 20_000L

        // Daemon handles OTHER_SOURCES through SettingsRefreshAllSources.refreshOthers, just as DaemonRuntime does.
        server = DaemonFetchServer(dir, daemonScope, { _, _, _ -> }) { req ->
            if (req.kind == FetchRequest.Kind.OTHER_SOURCES) {
                val outcome = SettingsRefreshAllSources.refreshOthers(
                    displayedId = req.sourceId,
                    sourceIds = req.sourceIds.orEmpty(),
                    refresh = { id ->
                        if (id == WeatherSource.OPEN_METEO.id) {
                            val err = SocketTimeoutException("Request timeout has expired")
                            dao.log(CurrentTempStatusLog.TAG, CurrentTempStatusLog.failure(id, err), "WARN")
                            dao.log(SourceRetryLog.TAG, SourceRetryLog.armed(id, retryAtMs, 20_000L, attempt = 1), "INFO")
                            throw err
                        }
                        dao.log(
                            DesktopWeatherDao.FORECAST_FETCH_MARKER_TAG,
                            DesktopWeatherDao.forecastFetchMarkerPrefix(id, lat, lon),
                            "INFO",
                        )
                    },
                    log = dao::log,
                )
                FetchResponse(ok = true, failedSourceIds = outcome.failed.keys.toList())
            } else {
                dao.log(
                    DesktopWeatherDao.FORECAST_FETCH_MARKER_TAG,
                    DesktopWeatherDao.forecastFetchMarkerPrefix(req.sourceId, lat, lon),
                    "INFO",
                )
                FetchResponse(ok = true)
            }
        }.apply { start() }
        val socket = dir.resolve(FETCH_REQUEST_SOCKET)
        val deadline = System.currentTimeMillis() + 5_000
        while (!Files.exists(socket) && System.currentTimeMillis() < deadline) Thread.sleep(10)

        // Pre-stamp all stale sources at click time, as DesktopUiApplication does.
        val stamps = mutableMapOf<String, Long>()
        val firstPartition = desktopSettingsRefreshPartition(dao, config, { stamps[it] }, nowMs)
        assertEquals(listOf("SILURIAN", "NWS", "OPEN_METEO"), firstPartition.fetch)
        firstPartition.fetch.forEach { stamps[UserRefreshStampKey.of(it, lat, lon)] = nowMs }

        val client = DaemonFetchClient(dir)
        client.send(DesktopRefreshRequests.displayedForecast("SILURIAN", lat, lon, "settings", allSources = true))
        val othersResponse = client.send(
            DesktopRefreshRequests.otherSources("SILURIAN", lat, lon, "settings", listOf("NWS", "OPEN_METEO")),
        )

        assertTrue(othersResponse.ok)
        assertEquals(listOf("OPEN_METEO"), othersResponse.failedSourceIds)

        // Clear stamps for failed sources, as DesktopUiApplication does on completion.
        othersResponse.failedSourceIds.forEach { id ->
            val key = UserRefreshStampKey.of(id, lat, lon)
            if (stamps[key] == nowMs) stamps.remove(key)
        }

        val laterMs = nowMs + 43_000L
        // 43 s later: Settings Refresh must retry OPEN_METEO and skip SILURIAN & NWS.
        val secondPartition = desktopSettingsRefreshPartition(dao, config, { stamps[it] }, laterMs)
        println("second partition: ${secondPartition.logLine()}")
        assertEquals(listOf("OPEN_METEO"), secondPartition.fetch)
        assertEquals(setOf("SILURIAN", "NWS"), secondPartition.fresh.keys)

        // Single-source Forecast Comparison Refresh on OPEN_METEO must also be Allowed (not rate-limited).
        val meteoDecision = UserRefreshThrottle.check(
            stamps[UserRefreshStampKey.of("OPEN_METEO", lat, lon)],
            laterMs,
            dao.getLastSuccessfulFetch("OPEN_METEO", lat, lon),
        )
        assertTrue("Failed OPEN_METEO must not be rate-limited", meteoDecision is UserRefreshThrottle.Decision.Allowed)

        // Settings ending notice must surface Meteo's timeout + retry wait alongside the other successes.
        val failed = failedOutcome(dao, "OPEN_METEO", nowMs)
        val noticeText = SettingsRefreshAllSources.outcomeText(
            failedSourceIds = othersResponse.failedSourceIds,
            succeededCount = 2,
            shortName = { WeatherSource.fromId(it).shortDisplayName },
            singleFailedText = { id ->
                RefreshOutcome.text(failed, WeatherSource.fromId(id).shortDisplayName, ::formatClockTime, nowMs = nowMs)
            },
        )
        println("settings outcome text: $noticeText")
        assertEquals("Refresh complete · Meteo: Timed Out · retrying in 20 sec", noticeText)
    }
}
