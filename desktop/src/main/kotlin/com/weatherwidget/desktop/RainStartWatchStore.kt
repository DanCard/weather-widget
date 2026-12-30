package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.toReading
import com.weatherwidget.shared.notify.RainStartWatchDecision
import com.weatherwidget.shared.notify.RainStartWatchRunner
import com.weatherwidget.shared.notify.RainStartWatchState
import com.weatherwidget.shared.observations.RadarNowSample
import com.weatherwidget.shared.observations.RadarNowSampler
import com.weatherwidget.shared.observations.RainNow
import com.weatherwidget.shared.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Persistence for the one-shot rain-starting alert, kept in its own file outside [DesktopConfig]
 * for the same reason as [DominantTempWatchStore]: the daemon disarms it on fire while the UI
 * process does not watch `config.json`, so keeping it separate prevents Settings auto-save from
 * resurrecting a spent watch.
 */
class RainStartWatchStore(
    private val path: Path = appDataDir().resolve(FILE_NAME),
    private val json: Json = Json { ignoreUnknownKeys = true; prettyPrint = true },
) {
    @Serializable
    private data class Persisted(
        val armed: Boolean = false,
        val waitingForDry: Boolean = false,
    )

    /** A missing or unreadable file reads as disarmed — the safe direction: nothing fires. */
    fun load(): RainStartWatchState {
        if (!path.exists()) return RainStartWatchState.DISARMED
        return runCatching {
            val p = json.decodeFromString(Persisted.serializer(), path.readText())
            RainStartWatchState(
                armed = p.armed,
                waitingForDry = p.armed && p.waitingForDry,
            )
        }.getOrElse {
            Log.w(TAG, "Unreadable rain-start watch state at $path (${it.message}); treating as disarmed.")
            RainStartWatchState.DISARMED
        }
    }

    fun save(state: RainStartWatchState) {
        runCatching {
            path.parent?.createDirectories()
            path.writeText(
                json.encodeToString(
                    Persisted.serializer(),
                    Persisted(
                        armed = state.armed,
                        waitingForDry = state.armed && state.waitingForDry,
                    ),
                ),
            )
        }.onFailure { Log.w(TAG, "Failed to persist rain-start watch state to $path: ${it.message}") }
    }

    fun isArmed(): Boolean = load().armed

    /** Arms or disarms, always resetting `waitingForDry` so arm-time priming starts clean. */
    fun setArmed(armed: Boolean) {
        save(RainStartWatchState(armed = armed))
    }

    companion object {
        const val FILE_NAME = "rain-start-watch.json"
        const val SOUND_RESOURCE = "/sounds/rain_starting.ogg"
        private const val TAG = "RainStartWatchStore"
    }
}

/**
 * Persisted dismissible banner shown at the top of the desktop widget popup after the one-shot
 * rain-starting alert fires (`plans/261230-desktop-rain-start-dismissible-banner.md`).
 */
@Serializable
data class RainStartBanner(
    val title: String,
    val body: String,
    val details: String,
    val detectedAtMs: Long,
)

/**
 * Cross-process file store for [RainStartBanner]: the daemon writes it when [RainStartWatchRunner]
 * fires, and the UI process displays it until the user clicks Dismiss (which deletes the file).
 */
class RainStartBannerStore(
    private val path: Path = appDataDir().resolve(FILE_NAME),
    private val json: Json = Json { ignoreUnknownKeys = true; prettyPrint = true },
) {
    fun load(): RainStartBanner? {
        if (!path.exists()) return null
        return runCatching {
            json.decodeFromString(RainStartBanner.serializer(), path.readText())
        }.getOrElse {
            Log.w(TAG, "Unreadable rain-start banner at $path (${it.message}); ignoring.")
            null
        }
    }

    fun save(banner: RainStartBanner) {
        runCatching {
            path.parent?.createDirectories()
            val tmp = path.resolveSibling("${path.fileName}.tmp")
            tmp.writeText(json.encodeToString(RainStartBanner.serializer(), banner))
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { Log.w(TAG, "Failed to persist rain-start banner to $path: ${it.message}") }
    }

    fun clear() {
        runCatching { Files.deleteIfExists(path) }
            .onFailure { Log.w(TAG, "Failed to clear rain-start banner at $path: ${it.message}") }
    }

    companion object {
        const val FILE_NAME = "rain-start-banner.json"
        private const val TAG = "RainStartBannerStore"
    }
}

/**
 * Desktop adapter for [RainStartWatchRunner], shared by daemon evaluation and Settings arm-time
 * priming so both read the exact same SQLite observations and radar file.
 */
class DesktopRainStartWatchHost(
    private val store: RainStartWatchStore,
    private val weatherDao: DesktopWeatherDao,
    private val displaySourceId: String,
    private val radarStore: RadarNowSampler.Store = DesktopRadarNow.store,
    private val bannerStore: RainStartBannerStore? = RainStartBannerStore(),
    private val onBannerSaved: () -> Unit = {},
    private val notify: (title: String, body: String) -> String = { title, body ->
        notifyDesktop(
            summary = title,
            body = body,
            soundResource = RainStartWatchStore.SOUND_RESOURCE,
        )
    },
    private val logWriter: (tag: String, message: String, level: String) -> Unit = { tag, message, level ->
        weatherDao.log(tag, message, level)
    },
) : RainStartWatchRunner.Host {
    override fun loadState(): RainStartWatchState = store.load()

    override fun saveState(state: RainStartWatchState) = store.save(state)

    override suspend fun resolveRainVerdict(lat: Double, lon: Double, nowMs: Long): RainNow.Verdict {
        val readings = weatherDao.getObservationsInRange(
            nowMs - RainNow.STATION_MAX_AGE_MS,
            nowMs + RainNow.FUTURE_SKEW_MS + 1L,
            lat,
            lon,
        ).map { it.toReading() }
        return RainNow.resolve(
            readings = readings,
            radar = RadarNowSample.atSite(radarStore.read(), lat, lon),
            displaySourceId = displaySourceId,
            nowMs = nowMs,
        )
    }

    override fun notifyUser(title: String, body: String): String = notify(title, body)

    override fun notifyUser(decision: RainStartWatchDecision.Fire, detectedAtMs: Long): String {
        bannerStore?.let {
            it.save(
                RainStartBanner(
                    title = decision.title,
                    body = decision.body,
                    details = decision.details,
                    detectedAtMs = detectedAtMs,
                ),
            )
            onBannerSaved()
        }
        return notify(decision.title, decision.body)
    }

    override suspend fun log(tag: String, message: String, level: String) {
        logWriter(tag, message, level)
    }
}
