package com.weatherwidget.desktop

import com.weatherwidget.shared.fog.TafSnapshot
import com.weatherwidget.shared.fog.TafStore
import com.weatherwidget.shared.util.Log
import java.io.File

/**
 * Desktop's [TafStore]: the latest Aviation TAF snapshot in one small JSON cache file, atomically
 * replaced so the daemon writes while the UI process reads (`plans/261217-aviation-taf-fog-lift.md`),
 * mirroring [FileRadarNowStore].
 */
class FileTafStore(private val file: File) : TafStore {
    override fun read(): TafSnapshot? =
        runCatching { if (file.exists()) TafSnapshot.decode(file.readText()) else null }
            .onFailure { Log.w("TAF_STORE_FAIL", "store read ${file.path}: ${it.message}") }
            .getOrNull()

    override fun write(snapshot: TafSnapshot) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(snapshot.encode())
            if (!tmp.renameTo(file)) {
                file.writeText(snapshot.encode())
                tmp.delete()
            }
        }.onFailure { Log.w("TAF_STORE_FAIL", "store write ${file.path}: ${it.message}") }
    }
}

object DesktopTaf {
    val store: TafStore by lazy {
        val cacheHome = System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }
            ?: "${System.getProperty("user.home")}/.cache"
        FileTafStore(File(cacheHome, "weather-widget/taf-cache.json"))
    }
}
