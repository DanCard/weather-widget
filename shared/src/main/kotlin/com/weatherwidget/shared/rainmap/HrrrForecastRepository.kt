package com.weatherwidget.shared.rainmap

import com.weatherwidget.shared.radar.ArgbImage
import com.weatherwidget.shared.radar.RadarBox
import com.weatherwidget.shared.radar.RadarImageDecoder
import com.weatherwidget.shared.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.plugins.retry
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.statement.readBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.Locale
import kotlin.math.abs

private const val TAG = "HrrrForecast"

/**
 * Simulated future radar products from NOAA's 3 km HRRR model via Iowa Environmental Mesonet (IEM).
 * Verified live 2026-12-04 (`plans/261204-sim-loop-hrrr-highres-maps.md`).
 */
enum class HrrrProduct(val id: String, val cgi: String) {
    /** Simulated radar reflectivity (1,000 m AGL, dBZ intensity). */
    RADAR("refd", "refd.cgi"),

    /** Simulated radar reflectivity colored by precipitation type (rain, snow, mix, ice). */
    PRECIP_TYPE("refp", "refp.cgi"),
}

/** Contiguous US domain covered by HRRR (`LatLonBoundingBox` -126..-66 lon, 24..50 lat). */
object HrrrCoverage {
    const val MIN_LAT = 24.5
    const val MAX_LAT = 49.5
    const val MIN_LON = -125.5
    const val MAX_LON = -66.5

    fun contains(lat: Double, lon: Double): Boolean = lat in MIN_LAT..MAX_LAT && lon in MIN_LON..MAX_LON
}

/** One decoded 3 km HRRR frame spanning [HrrrLoop.box] in equirectangular `EPSG:4326`. */
class HrrrFrame(
    val leadMinutes: Int,
    val validEpochMs: Long,
    val image: ArgbImage,
)

class HrrrLoop(
    val product: HrrrProduct,
    val box: RadarBox,
    /** Model initialization timestamp (UTC epoch ms). */
    val runInitMs: Long,
    /** Chronological (earliest lead first). */
    val frames: List<HrrrFrame>,
    val fetchedAtMs: Long,
) {
    fun frameIndexAt(pos: Double): Int {
        if (frames.isEmpty()) return 0
        return pos.toInt().coerceIn(0, frames.lastIndex)
    }

    /** Frame whose valid time is closest to [epochMs], used to preserve timeline position across switches. */
    fun frameIndexClosestTo(epochMs: Long): Int {
        if (frames.isEmpty()) return 0
        var bestIdx = 0
        var bestDiff = Long.MAX_VALUE
        for (i in frames.indices) {
            val diff = abs(frames[i].validEpochMs - epochMs)
            if (diff < bestDiff) {
                bestDiff = diff
                bestIdx = i
            }
        }
        return bestIdx
    }
}

/** Every HRRR frame download failed without a more specific network/HTTP error. */
class NoHrrrFramesException(override val asked: Int) :
    java.io.IOException("no HRRR frames ($asked asked)"),
    RainLoopNoFramesException

/**
 * Loads an 18-hour hourly 3 km HRRR simulated radar loop from Iowa Environmental Mesonet (IEM):
 * 1. Fetches the 113-byte run metadata JSON (`refd_0000.json` / `refp_0000.json`) for `model_init_utc`.
 * 2. Fetches `400×400` transparent `EPSG:4326` WMS `GetMap` PNGs for hourly lead times 0..18 h
 *    (skipping frames more than 30 min in the past), decoded through [RadarImageDecoder].
 * 3. Caches decoded PNGs on disk keyed by `(product, runInitMs, bbox, leadMin)` so reopening
 *    within the model run costs zero network traffic. Corrupt bytes are never cached.
 */
class HrrrForecastRepository(
    private val httpClient: HttpClient,
    private val cacheDir: File,
    private val decoder: RadarImageDecoder,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    internal val clockMs: () -> Long get() = nowMs

    suspend fun load(
        lat: Double,
        lon: Double,
        product: HrrrProduct = HrrrProduct.RADAR,
        detail: Boolean = false,
    ): Result<HrrrLoop> = runCatching {
        val started = nowMs()
        pruneCache(started)
        val halfSpan = if (detail) RainGridSpec.DETAIL.halfSpanLatDeg else RainGridSpec.WIDE.halfSpanLatDeg
        val box = RadarBox.around(lat, lon, halfLatDeg = halfSpan)
        val runInitMs = loadRunInitMs(product, started)
        val leads = selectLeadMinutes(runInitMs, started)
        val stats = Stats(asked = leads.size)
        val bbox = String.format(Locale.US, "%.4f,%.4f,%.4f,%.4f", box.minLon, box.minLat, box.maxLon, box.maxLat)

        val frames = coroutineScope {
            val gate = Semaphore(PARALLEL)
            leads.map { leadMin ->
                async {
                    gate.withPermit {
                        val layer = String.format(Locale.US, "%s_%04d", product.id, leadMin)
                        val url = "$WMS_BASE/${product.cgi}?SERVICE=WMS&VERSION=1.1.1&REQUEST=GetMap" +
                            "&LAYERS=$layer&STYLES=&SRS=EPSG:4326&BBOX=$bbox&WIDTH=$SIZE_PX&HEIGHT=$SIZE_PX" +
                            "&FORMAT=image/png&TRANSPARENT=TRUE"
                        val cacheKey = "${product.id}|$runInitMs|$bbox|$leadMin"
                        val image = loadImage(url, cacheKey, stats) ?: return@withPermit null
                        HrrrFrame(leadMin, runInitMs + leadMin * 60_000L, image)
                    }
                }
            }.awaitAll().filterNotNull()
        }

        Log.i(
            TAG,
            "HRRR_FETCH product=${product.id} run=${Instant.ofEpochMilli(runInitMs)} " +
                "zoom=${if (detail) "detail" else "wide"} frames=${frames.size} " +
                "downloaded=${stats.downloaded} cached=${stats.cached} failed=${stats.failed} ms=${nowMs() - started}",
        )
        if (frames.isEmpty()) throw stats.firstError ?: NoHrrrFramesException(stats.asked)
        HrrrLoop(product, box, runInitMs, frames, started)
    }.onFailure {
        if (it is CancellationException) throw it
        Log.w(TAG, "HRRR_FETCH outcome=failed error=${it::class.simpleName}: ${it.message?.substringBefore(" [url=")?.take(160)}")
    }

    private class Stats(val asked: Int) {
        var downloaded = 0
        var cached = 0
        var failed = 0
        var firstError: Throwable? = null
    }

    private suspend fun loadRunInitMs(product: HrrrProduct, now: Long): Long {
        val file = File(cacheDir, "${CACHE_PREFIX}meta_${product.id}.json")
        if (file.exists() && now - file.lastModified() in 0 until META_MAX_AGE_MS) {
            runCatching { parseRunInitMs(file.readText()) }.getOrNull()?.let { return it }
            file.delete()
        }
        val url = "$META_BASE/${product.id}_0000.json"
        val text = get(url).decodeToString()
        // Parse before caching so corrupt HTTP 200 bodies never poison the metadata cache.
        val initMs = parseRunInitMs(text)
        cacheDir.mkdirs()
        file.writeText(text)
        file.setLastModified(now)
        return initMs
    }

    private suspend fun loadImage(url: String, cacheKey: String, stats: Stats): ArgbImage? {
        val file = File(cacheDir, CACHE_PREFIX + sha1(cacheKey) + ".png")
        if (file.exists()) {
            val decoded = decoder.decode(file.readBytes())
            if (decoded != null) {
                synchronized(stats) { stats.cached++ }
                return decoded
            }
            file.delete()
        }
        val bytes = try {
            get(url)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            synchronized(stats) {
                stats.failed++
                if (stats.firstError == null) stats.firstError = e
            }
            return null
        }
        val decoded = decoder.decode(bytes)
        if (decoded == null) {
            synchronized(stats) {
                stats.failed++
                if (stats.firstError == null) stats.firstError = SerializationException("undecodable HRRR PNG")
            }
            return null
        }
        cacheDir.mkdirs()
        file.writeBytes(bytes)
        synchronized(stats) { stats.downloaded++ }
        return decoded
    }

    private suspend fun get(url: String): ByteArray {
        val response = httpClient.get(url) {
            if (httpClient.pluginOrNull(HttpTimeout) != null) {
                timeout {
                    requestTimeoutMillis = REQUEST_TIMEOUT_MS
                    socketTimeoutMillis = REQUEST_TIMEOUT_MS
                }
            }
            retry { noRetry() }
        }
        val status = response.status.value
        if (status !in 200..299) throw RainLoopHttpException(status, "HRRR")
        return response.readBytes()
    }

    private fun pruneCache(now: Long) {
        cacheDir.listFiles { f -> f.name.startsWith(CACHE_PREFIX) && now - f.lastModified() > CACHE_MAX_AGE_MS }?.forEach { it.delete() }
    }

    companion object {
        const val BASE_URL = "https://mesonet.agron.iastate.edu"
        const val META_BASE = "$BASE_URL/data/gis/images/4326/hrrr"
        const val WMS_BASE = "$BASE_URL/cgi-bin/wms/hrrr"
        val HOST: String = RainLoopLoadError.hostOf(BASE_URL)

        const val SIZE_PX = 400
        const val PARALLEL = 4
        const val REQUEST_TIMEOUT_MS = 20_000L
        const val META_MAX_AGE_MS = 10L * 60 * 1000
        const val CACHE_MAX_AGE_MS = 3L * 60 * 60 * 1000
        const val MAX_LEAD_HOURS = 18
        private const val PAST_GRACE_MS = 30L * 60 * 1000
        private const val CACHE_PREFIX = "hrrr_"

        private val json = Json { ignoreUnknownKeys = true }

        internal fun parseRunInitMs(text: String): Long {
            val element = json.parseToJsonElement(text)
            val obj = element as? kotlinx.serialization.json.JsonObject
                ?: throw SerializationException("expected JSON object")
            val iso = obj["model_init_utc"]?.jsonPrimitive?.content
                ?: throw SerializationException("missing model_init_utc")
            return runCatching { Instant.parse(iso).toEpochMilli() }
                .getOrElse { throw SerializationException("invalid model_init_utc: $iso") }
        }

        /** Hourly lead minutes 0..1080 (0..18 h), dropping hours already > 30 min in the past. */
        internal fun selectLeadMinutes(runInitMs: Long, nowMs: Long): List<Int> {
            val all = (0..MAX_LEAD_HOURS).map { it * 60 }
            val upcoming = all.filter { runInitMs + it * 60_000L >= nowMs - PAST_GRACE_MS }
            return upcoming.ifEmpty { all }
        }

        private fun sha1(s: String): String =
            MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
