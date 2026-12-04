package com.weatherwidget.shared.observations

import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.radar.RadarArea
import com.weatherwidget.shared.radar.RadarFeed
import com.weatherwidget.shared.radar.RadarFrameList
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.shared.radar.RadarRain
import com.weatherwidget.shared.radar.SmallPng
import com.weatherwidget.shared.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readBytes
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.Instant

/**
 * The radar mosaic's pixel at a site when it was sampled ([RainNow]'s radar input).
 *
 * NOAA serves colours, not dBZ: GetLegendGraphic is blank, the style has no ColorMap and the
 * ImageServer legend lists only R/G/B bands (checked 2026-11-15). So [level] reads the colour
 * family by hue ([RainNowDrops.hueSaturation]), which survives NOAA retouching a shade:
 *  - alpha below half: no echo (the same cut as `RadarLoop.hasEchoes`);
 *  - greyish (saturation below [RainNowDrops.MIN_SATURATION]) or blue/cyan (hue ≥ [WEAK_MIN_HUE]):
 *    weak echo, often rain aloft that does not reach the ground (2026-11-15 17:04–17:55 `86,149,193`
 *    while KNUQ measured dry) → light. 2026-11-30 `154,160,181` read heavy under the old
 *    `red ≥ 150` test;
 *  - orange, red, magenta (hue below [HEAVY_MAX_HUE] or from [RainNowDrops.MAGENTA_MIN_HUE]): heavy;
 *  - teal, green, yellow: raining (2026-11-15 21:12 `14,214,20` with KNUQ `-RA`). Yellow was heavy
 *    until plans/261203-radar-gradient-drop-count.md.
 * The header draws [drops], the full gradient; this family feeds logs, `radar_frames` and the labels.
 */
data class RadarNowSample(
    val latitude: Double,
    val longitude: Double,
    val sampledAtMs: Long,
    val red: Int,
    val green: Int,
    val blue: Int,
    val alpha: Int,
    /** The read saw an echo within [com.weatherwidget.shared.radar.RadarArea.AREA_HALF_KM]: [RadarWatch] keeps reading. */
    val areaEcho: Boolean = false,
    /**
     * When the read ran. [sampledAtMs] is when the radar saw it, older when a stored frame
     * outranked the read ([RadarNowSampler.refresh]); [RadarWatch] paces from this one.
     */
    val checkedAtMs: Long = sampledAtMs,
) {
    fun level(): RainNow.Level? = levelOf(red, green, blue, alpha)

    /** The header's teardrop count for this pixel, 1–14 ([RainNowDrops.ofRadar]); null with no echo. */
    fun drops(): Int? = RainNowDrops.ofRadar(red, green, blue, alpha)

    fun rgbaText(): String = "$red,$green,$blue,$alpha"

    /** Store form: `lat,lon,ms,r,g,b,a,areaEcho,checkedAtMs` (older stores wrote the first seven). */
    fun encode(): String = "$latitude,$longitude,$sampledAtMs,$red,$green,$blue,$alpha,${if (areaEcho) 1 else 0},$checkedAtMs"

    companion object {
        const val ECHO_MIN_ALPHA = 0x80

        /** Hue from which a pixel is blue/cyan (weak echo): the old `blue ≥ green` cut when red is lowest. */
        const val WEAK_MIN_HUE = 180f

        /** Hue below which a pixel is orange or red (heavy); yellow (~55°) stays raining. */
        const val HEAVY_MAX_HUE = 40f

        /** The colour family rule above, for any pixel. */
        fun levelOf(red: Int, green: Int, blue: Int, alpha: Int): RainNow.Level? {
            if (alpha < ECHO_MIN_ALPHA) return null
            val (hue, saturation) = RainNowDrops.hueSaturation(red, green, blue)
            return when {
                saturation < RainNowDrops.MIN_SATURATION -> RainNow.Level.LIGHT
                hue >= RainNowDrops.MAGENTA_MIN_HUE || hue < HEAVY_MAX_HUE -> RainNow.Level.HEAVY
                hue >= WEAK_MIN_HUE -> RainNow.Level.LIGHT
                else -> RainNow.Level.RAINING
            }
        }

        /** [sample] when it was taken at this weather site, else null: a move must not carry rain along. */
        fun atSite(sample: RadarNowSample?, latitude: Double, longitude: Double): RadarNowSample? =
            sample?.takeIf { LocationMatch.sameWeatherSite(it.latitude, it.longitude, latitude, longitude) }

        fun decode(encoded: String?): RadarNowSample? {
            val p = encoded?.split(',')?.takeIf { it.size == 7 || it.size == 9 } ?: return null
            return runCatching {
                val sampledAt = p[2].toLong()
                RadarNowSample(
                    p[0].toDouble(), p[1].toDouble(), sampledAt, p[3].toInt(), p[4].toInt(), p[5].toInt(), p[6].toInt(),
                    areaEcho = p.getOrNull(7) == "1",
                    checkedAtMs = p.getOrNull(8)?.toLong() ?: sampledAt,
                )
            }.getOrNull()
        }
    }
}

/**
 * Samples the NWS radar mosaic at a site once per current-conditions run ([CurrentConditionsRun]),
 * the same GeoServer the Radar view animates ([RadarFeed.Nws], `{workspace}_bref_qcd`): one small
 * `GetMap` image around the site's quantized point, read by [RadarArea] (strongest echo within 2 km,
 * any echo within 10 km; plans/261130-rain-now-misses-real-rain.md). Outside NWS coverage
 * (RainViewer serves only tiles) there is no sample. A failure keeps the stored sample; it ages out
 * of [RainNow] after [RainNow.RADAR_MAX_AGE_MS].
 */
class RadarNowSampler(
    private val httpClient: HttpClient,
    private val store: Store,
    /**
     * Where past frames are kept ([fillHistory]); null keeps only the rain-now sample. Required so
     * neither platform forgets it (Android: Room, desktop: its SQLite DAO).
     */
    private val frames: FrameStore?,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    /** The last sample; Android keeps it in prefs (the renderer is not the worker), desktop in memory. */
    interface Store {
        fun read(): RadarNowSample?
        fun write(sample: RadarNowSample)
    }

    /**
     * `radar_frames` and the station reports that confirm them, per platform. Coordinates passed in
     * are already [LocationMatch.quantize]d; reads match the site with [LocationMatch.sameSite]'s box.
     */
    interface FrameStore {
        suspend fun newestFrameMs(latitude: Double, longitude: Double): Long?

        /** An existing (site, frame time) is kept: a frame is read once. */
        suspend fun insertFrames(rows: List<RadarFrameRow>)

        /** Wet frames only (alpha ≥ [RadarNowSample.ECHO_MIN_ALPHA]): every reader needs only those. */
        suspend fun wetFramesInRange(latitude: Double, longitude: Double, startMs: Long, endMs: Long): List<RadarFrameRow>

        /** Stored station readings for the site in `[startMs, endMs)`, every api ([RadarRain.stationReportsRain] filters). */
        suspend fun stationReadings(latitude: Double, longitude: Double, startMs: Long, endMs: Long): List<ObservationReading>

        suspend fun markStationRain(latitude: Double, longitude: Double, frameTimesMs: List<Long>)
    }

    /** One [fillHistory]: frames read and stored, how many were wet, and newly confirmed by a station. */
    data class HistoryResult(
        val available: Int,
        val stored: Int,
        val wet: Int,
        val corroborated: Int,
        val failed: Int,
        val spanText: String,
        /** The newest frame fetched in this pass, if any (fallback when live [read] fails). */
        val newestFrame: RadarFrameRow? = null,
    ) {
        val noteworthy: Boolean get() = wet > 0 || corroborated > 0 || failed > 0
        fun describe(reason: String) =
            "reason=$reason available=$available stored=$stored wet=$wet corroborated=$corroborated failed=$failed span=$spanText"
    }

    /** The stored sample wherever it was taken ([RadarWatch.mayBeDue]'s cheap check before a location lookup). */
    fun latest(): RadarNowSample? = store.read()

    /** The stored sample when it was taken at this site, else null. */
    fun current(latitude: Double, longitude: Double): RadarNowSample? =
        RadarNowSample.atSite(store.read(), latitude, longitude)

    /** Fetch and store a sample; null outside NWS coverage or on failure. Never throws except on cancellation. */
    suspend fun sample(latitude: Double, longitude: Double, reason: String): RadarNowSample? =
        read(latitude, longitude, reason)?.also(store::write)

    /** [sample] without storing it: [refresh] stores once, after deciding between the read and a frame. */
    private suspend fun read(latitude: Double, longitude: Double, reason: String): RadarNowSample? {
        val feed = RadarFeed.forLocation(latitude, longitude) as? RadarFeed.Nws ?: return null
        val started = nowMs()
        return try {
            // The site's quantized point, as fillHistory's frames: 40 m apart the two read different
            // pixels at a shower's edge (2026-11-30 08:56: raw point dry, site point green).
            val read = area(feed, LocationMatch.quantize(latitude), LocationMatch.quantize(longitude), frameTimeMs = null)
            val sample = RadarNowSample(
                LocationMatch.quantize(latitude), LocationMatch.quantize(longitude), nowMs(),
                read.red, read.green, read.blue, read.alpha, areaEcho = read.areaEcho,
            )
            Log.v(
                TAG,
                "reason=$reason feed=${feed.logName} rgba=${sample.rgbaText()} level=${sample.level() ?: "none"}" +
                    " siteEchoKm=${read.siteEchoKm?.let { "%.1f".format(it) }} areaEcho=${read.areaEcho}" +
                    " nearestEchoKm=${read.nearestEchoKm?.let { "%.1f".format(it) }} ms=${nowMs() - started}",
            )
            sample
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(FAIL_TAG, "reason=$reason feed=${feed.logName} error=${e.javaClass.simpleName}:${e.message} ms=${nowMs() - started}")
            null
        }
    }

    /** One [refresh]: the level/drops before and after, the read itself, and the history pass. */
    data class Refresh(
        val before: RainNow.Level?,
        /** What [RainNow] reads now; null when nothing could be read and nothing was stored. */
        val after: RadarNowSample?,
        val history: HistoryResult?,
        /** A history frame filled in after a live [read] failure ([after] carries the frame's time). */
        val fromFrame: Boolean,
        val beforeDrops: Int? = null,
    ) {
        /** True when the header's rain-now level or drop count moved (drives logs and repaints). */
        val changed: Boolean get() = after?.level() != before || after?.drops() != beforeDrops
    }

    /**
     * A live read, the frames since the last one ([fillHistory]), then the radar input [RainNow]
     * reads, stored once. Both [read] and [fillHistory] query the same ±2 km quantized [RadarArea],
     * so a successful live [read] is always NOAA's newest mosaic frame and is stored directly — an
     * older stored frame never overrides a fresher live read (2026-12-03 15:52: desktop's 15:44
     * green frame outranked its 15:52 live blue read while Fold 4 showed blue;
     * plans/261203-radar-refresh-live-priority-and-user-trigger.md). When live [read] fails (e.g.
     * a NOAA timeout), a fresher frame fetched by [fillHistory] in the same pass fills in instead.
     * Never throws except on cancellation.
     */
    suspend fun refresh(latitude: Double, longitude: Double, reason: String): Refresh {
        val previous = current(latitude, longitude)
        val before = previous?.level()
        val beforeDrops = previous?.drops()
        val read = read(latitude, longitude, reason)
        val history = fillHistory(latitude, longitude, reason)
        if (read != null) {
            store.write(read)
            return Refresh(before, read, history, fromFrame = false, beforeDrops = beforeDrops)
        }
        val now = nowMs()
        val freshFrame = history?.newestFrame?.takeIf {
            now - it.frameTimeMs in -RainNow.FUTURE_SKEW_MS..RainNow.RADAR_MAX_AGE_MS &&
                (previous == null || it.frameTimeMs > previous.sampledAtMs)
        }
        if (freshFrame == null) {
            return Refresh(before, previous, history, fromFrame = false, beforeDrops = beforeDrops)
        }
        val promoted = RadarNowSample(
            freshFrame.locationLat, freshFrame.locationLon, freshFrame.frameTimeMs,
            freshFrame.red, freshFrame.green, freshFrame.blue, freshFrame.alpha,
            areaEcho = freshFrame.isWet || (previous?.areaEcho == true),
            checkedAtMs = now,
        )
        store.write(promoted)
        Log.v(
            TAG,
            "reason=$reason frame fallback after read failure: frame=${Instant.ofEpochMilli(freshFrame.frameTimeMs)} " +
                "rgba=${promoted.rgbaText()} level=${promoted.level() ?: "none"} prev=${previous?.rgbaText()}",
        )
        return Refresh(before, promoted, history, fromFrame = true, beforeDrops = beforeDrops)
    }

    /**
     * Reads the mosaic frames since the last stored one (at most [RadarRain.WINDOW_MS] back, one per
     * [RadarRain.STEP_MS]) into [frames], then marks wet frames of the last
     * [RadarRain.CORROBORATION_LOOKBACK_MS] that a nearby station's rain report confirms. Null outside
     * NWS coverage, without a [FrameStore], or when the frame list cannot be read. Never throws
     * except on cancellation; a frame that fails is skipped (and read on a later run while listed).
     */
    suspend fun fillHistory(latitude: Double, longitude: Double, reason: String): HistoryResult? {
        val frameStore = frames ?: return null
        val feed = RadarFeed.forLocation(latitude, longitude) as? RadarFeed.Nws ?: return null
        val lat = LocationMatch.quantize(latitude)
        val lon = LocationMatch.quantize(longitude)
        val started = nowMs()
        return try {
            val caps = httpClient.get(feed.owsUrl) {
                parameter("service", "WMS")
                parameter("version", "1.3.0")
                parameter("request", "GetCapabilities")
            }
            if (!caps.status.isSuccess()) error("capabilities HTTP ${caps.status.value}")
            val available = RadarFrameList.parseNwsCapabilities(caps.bodyAsText())
            val wanted = RadarRain.framesToFetch(available, frameStore.newestFrameMs(lat, lon))
            val failed = java.util.concurrent.atomic.AtomicInteger()
            val rows = coroutineScope {
                val gate = Semaphore(PARALLEL)
                wanted.map { t ->
                    async {
                        gate.withPermit {
                            try {
                                val p = area(feed, lat, lon, frameTimeMs = t)
                                RadarFrameRow(lat, lon, t, p.red, p.green, p.blue, p.alpha, fetchedAt = nowMs())
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                failed.incrementAndGet()
                                Log.w(HISTORY_FAIL_TAG, "reason=$reason frame=${Instant.ofEpochMilli(t)} error=${e.javaClass.simpleName}:${e.message}")
                                null
                            }
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            if (rows.isNotEmpty()) frameStore.insertFrames(rows)
            val corroborated = corroborate(frameStore, lat, lon)
            HistoryResult(
                available = available.size,
                stored = rows.size,
                wet = rows.count { it.isWet },
                corroborated = corroborated,
                failed = failed.get(),
                spanText = if (rows.isEmpty()) "none" else "${Instant.ofEpochMilli(rows.first().frameTimeMs)}..${Instant.ofEpochMilli(rows.last().frameTimeMs)}",
                newestFrame = rows.maxByOrNull { it.frameTimeMs },
            ).also { Log.v(HISTORY_TAG, it.describe(reason) + " ms=${nowMs() - started}") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(HISTORY_FAIL_TAG, "reason=$reason feed=${feed.logName} error=${e.javaClass.simpleName}:${e.message} ms=${nowMs() - started}")
            null
        }
    }

    /** Marks wet frames a station report confirms; returns how many. */
    private suspend fun corroborate(frameStore: FrameStore, lat: Double, lon: Double): Int {
        val now = nowMs()
        val recent = frameStore.wetFramesInRange(lat, lon, now - RadarRain.CORROBORATION_LOOKBACK_MS, now + 1)
        val open = recent.filter { it.isWet && !it.stationRain }
        if (open.isEmpty()) return 0
        val readings = frameStore.stationReadings(
            lat, lon,
            open.minOf { it.frameTimeMs } - RadarRain.CORROBORATION_WINDOW_MS,
            open.maxOf { it.frameTimeMs } + RadarRain.CORROBORATION_WINDOW_MS + 1,
        )
        val confirmed = RadarRain.corroboratedFrameTimes(open, readings)
        if (confirmed.isNotEmpty()) frameStore.markStationRain(lat, lon, confirmed)
        return confirmed.size
    }

    /** One `GetMap` around the site, read by [RadarArea]: the current frame, or the one at [frameTimeMs]. Throws on failure. */
    private suspend fun area(feed: RadarFeed.Nws, latitude: Double, longitude: Double, frameTimeMs: Long?): RadarArea.Reading {
        val response = httpClient.get(feed.owsUrl) {
            parameter("service", "WMS")
            parameter("version", "1.3.0")
            parameter("request", "GetMap")
            parameter("layers", feed.layer)
            parameter("styles", "")
            parameter("crs", "EPSG:4326")
            // WMS 1.3.0 EPSG:4326 axis order is lat,lon.
            parameter("bbox", RadarArea.bbox(latitude, longitude))
            parameter("width", RadarArea.GRID.toString())
            parameter("height", RadarArea.GRID.toString())
            parameter("format", "image/png")
            parameter("transparent", "true")
            if (frameTimeMs != null) parameter("time", Instant.ofEpochMilli(frameTimeMs).toString())
        }
        if (!response.status.isSuccess()) error("HTTP ${response.status.value}")
        val type = response.headers["Content-Type"].orEmpty()
        // GeoServer answers a bad request with an XML exception and HTTP 200.
        if (!type.startsWith("image/")) error("not an image: $type ${response.bodyAsText().take(200)}")
        return RadarArea.read(SmallPng.decode(response.readBytes()), latitude)
    }

    companion object {
        const val TAG = "RADAR_NOW"
        const val FAIL_TAG = "RADAR_NOW_FAIL"
        const val HISTORY_TAG = "RADAR_HISTORY"
        const val HISTORY_FAIL_TAG = "RADAR_HISTORY_FAIL"

        /** Frame reads at once, as the Radar view's downloads. */
        private const val PARALLEL = 3
    }
}
