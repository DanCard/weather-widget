package com.weatherwidget.shared.fog

import com.weatherwidget.data.local.LocationMatch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * One forecast period from an `aviationweather.gov/api/data/taf` JSON payload
 * (`plans/261217-aviation-taf-fog-lift.md`).
 *
 * [changeType] is `null` for the initial prevailing group, `"FM"` or `"BECMG"` for prevailing
 * changes, or `"TEMPO"` / `"PROB"` for transient overlays. [ceilingFeet] is the lowest `BKN`,
 * `OVC`, or `VV`/`vertVis` base in feet (`null` when the sky has no ceiling).
 */
@Serializable
data class TafPeriod(
    val timeFromMs: Long,
    val timeToMs: Long,
    val changeType: String? = null,
    val visibilityMi: Float? = null,
    val wxString: String? = null,
    val ceilingFeet: Int? = null,
)

/** One airport's decoded Terminal Aerodrome Forecast (TAF). */
@Serializable
data class TafReport(
    val icaoId: String,
    val latitude: Double,
    val longitude: Double,
    val issuedAtMs: Long,
    val validFromMs: Long,
    val validToMs: Long,
    val periods: List<TafPeriod>,
    val rawTaf: String? = null,
)

/**
 * Cached TAFs fetched around one weather site. Persisted in SharedPreferences on Android and an
 * atomic cache file on desktop (mirroring [com.weatherwidget.shared.observations.RadarNowSample]).
 */
@Serializable
data class TafSnapshot(
    val latitude: Double,
    val longitude: Double,
    val fetchedAtMs: Long,
    val reports: List<TafReport>,
) {
    fun encode(): String = format.encodeToString(this)

    companion object {
        private val format = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

        fun decode(encoded: String?): TafSnapshot? {
            val raw = encoded?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return runCatching { format.decodeFromString<TafSnapshot>(raw) }.getOrNull()
        }

        /** [snapshot] when it belongs to this weather site, else `null` (a move drops old TAFs). */
        fun atSite(snapshot: TafSnapshot?, latitude: Double, longitude: Double): TafSnapshot? =
            snapshot?.takeIf { LocationMatch.sameWeatherSite(it.latitude, it.longitude, latitude, longitude) }
    }
}

/** Platform store for the latest [TafSnapshot] (SharedPreferences on Android, cache file on desktop). */
interface TafStore {
    fun read(): TafSnapshot?
    fun write(snapshot: TafSnapshot)
}
