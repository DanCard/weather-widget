package com.weatherwidget.desktop

import com.weatherwidget.shared.util.FetchScheduleSnapshot
import com.weatherwidget.shared.util.Log
import java.io.File

/**
 * Atomic file store sharing the daemon's planned next observation and forecast fetch instants with
 * the ephemeral desktop UI process (same pattern as [FileRadarNowStore]).
 *
 * Updates are synchronized per store instance so the observation loop and forecast loop can each
 * update their own half without clobbering the other.
 */
class FileFetchScheduleStore(private val file: File) {
    private val lock = Any()

    fun read(): FetchScheduleSnapshot? =
        runCatching { if (file.exists()) FetchScheduleSnapshot.decode(file.readText()) else null }
            .onFailure { Log.w("FETCH_SCHEDULE", "store read ${file.path}: ${it.message}") }
            .getOrNull()

    fun write(snapshot: FetchScheduleSnapshot) {
        synchronized(lock) {
            writeLocked(snapshot)
        }
    }

    fun updateObservation(
        nextAtMs: Long?,
        paused: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): FetchScheduleSnapshot = synchronized(lock) {
        val current = read() ?: FetchScheduleSnapshot()
        val updated = current.copy(
            observationNextAtMs = nextAtMs,
            observationPaused = paused,
            updatedAtMs = nowMs,
        )
        writeLocked(updated)
        updated
    }

    fun updateForecast(
        nextAtMs: Long?,
        nextSourceId: String?,
        bySourceMs: Map<String, Long>,
        nowMs: Long = System.currentTimeMillis(),
    ): FetchScheduleSnapshot = synchronized(lock) {
        val current = read() ?: FetchScheduleSnapshot()
        val updated = current.copy(
            forecastNextAtMs = nextAtMs,
            forecastNextSourceId = nextSourceId,
            forecastNextBySourceMs = bySourceMs,
            updatedAtMs = nowMs,
        )
        writeLocked(updated)
        updated
    }

    private fun writeLocked(snapshot: FetchScheduleSnapshot) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(snapshot.encode())
            if (!tmp.renameTo(file)) {
                file.writeText(snapshot.encode())
                tmp.delete()
            }
        }.onFailure { Log.w("FETCH_SCHEDULE", "store write ${file.path}: ${it.message}") }
    }
}

object DesktopFetchSchedule {
    val store: FileFetchScheduleStore by lazy {
        val cacheHome = System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }
            ?: "${System.getProperty("user.home")}/.cache"
        FileFetchScheduleStore(File(cacheHome, "weather-widget/fetch-schedule.txt"))
    }
}
