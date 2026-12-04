package com.weatherwidget.shared.rainmap

import com.weatherwidget.shared.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

private const val TAG = "RainMapSession"

/** Active data source inside the unified Sim Loop rain map viewer. */
enum class RainMapSource { HRRR, OPEN_METEO }

/**
 * Immutable UI state for the unified rain map loop viewer (HRRR 3 km + Open-Meteo 48 h),
 * shared between Android and desktop.
 */
data class RainMapState(
    val source: RainMapSource = RainMapSource.OPEN_METEO,
    val hrrrAvailable: Boolean = false,
    val hrrrLoop: HrrrLoop? = null,
    val hrrrProduct: HrrrProduct = HrrrProduct.RADAR,
    val grid: RainGrid? = null,
    val layer: RainLayer = RainLayer.AMOUNT,
    val detail: Boolean = false,
    val pos: Double = 0.0,
    val nowPos: Double = 0.0,
    val playing: Boolean = true,
    val secondsPerHour: Float = RainLoopSpeed.DEFAULT_SECONDS,
    val loading: Boolean = false,
    val error: RainLoopLoadError? = null,
) {
    val spec: RainGridSpec get() = if (detail) RainGridSpec.DETAIL else RainGridSpec.WIDE

    val hasActiveContent: Boolean
        get() = when (source) {
            RainMapSource.HRRR -> hrrrLoop != null
            RainMapSource.OPEN_METEO -> grid != null
        }

    val maxPos: Double
        get() = when (source) {
            RainMapSource.HRRR -> ((hrrrLoop?.frames?.size ?: 1) - 1).coerceAtLeast(0).toDouble()
            RainMapSource.OPEN_METEO -> ((grid?.times?.size ?: 1) - 1).coerceAtLeast(0).toDouble()
        }

    val hrrrFrameIndex: Int get() = hrrrLoop?.frameIndexAt(pos) ?: 0

    /** Epoch ms of the current scrub/playback position, or null before the active source loads. */
    val currentEpochMs: Long?
        get() = when (source) {
            RainMapSource.HRRR -> hrrrLoop?.takeIf { it.frames.isNotEmpty() }?.let { it.frames[it.frameIndexAt(pos)].validEpochMs }
            RainMapSource.OPEN_METEO -> grid?.takeIf { it.times.isNotEmpty() }?.let { it.times[0] + (pos * RainGrid.HOUR_MS).toLong() }
        }

    /** Advance one [RainMapSession.TICK_MS] step when playing; loops from the end back to [nowPos]. */
    fun advanceTick(tickMs: Long = RainMapSession.TICK_MS): RainMapState {
        if (!playing || !hasActiveContent) return this
        val limit = maxPos
        if (limit <= 0.0) return this
        var next = pos + RainLoopSpeed.hoursPerTick(tickMs, secondsPerHour)
        if (next > limit) next = nowPos.coerceIn(0.0, limit)
        return copy(pos = next)
    }

    fun seekTo(targetPos: Double): RainMapState = copy(pos = targetPos.coerceIn(0.0, maxPos))

    fun jumpToNow(): RainMapState = copy(pos = nowPos.coerceIn(0.0, maxPos))

    fun togglePlay(): RainMapState = copy(playing = !playing)

    fun selectLayer(target: RainLayer): RainMapState = copy(layer = target)

    fun setSpeed(seconds: Float): RainMapState = copy(secondsPerHour = RainLoopSpeed.clamp(seconds))
}

/**
 * Shared playback, source switching (HRRR 3 km ↔ Open-Meteo 48 h), zoom, layer, and loading
 * controller for both Android (`OpenMeteoRainLoopActivity`) and desktop (`OpenMeteoRainLoopWindow`).
 *
 * Platforms keep only lifecycle/ticker plumbing, Canvas/Compose drawing, and localized strings.
 */
class RainMapSession(
    private val repo: RainGridRepository,
    private val hrrrRepo: HrrrForecastRepository? = null,
    initialSecondsPerHour: Float = RainLoopSpeed.DEFAULT_SECONDS,
    private val nowMs: () -> Long = repo.clockMs,
) {
    private val _state = MutableStateFlow(RainMapState(secondsPerHour = RainLoopSpeed.clamp(initialSecondsPerHour)))
    val state: StateFlow<RainMapState> = _state.asStateFlow()

    private var loadGen = 0
    private var initialized = false

    fun advanceTick(tickMs: Long = TICK_MS) {
        _state.update { it.advanceTick(tickMs) }
    }

    fun seekTo(pos: Double) {
        _state.update { it.seekTo(pos) }
    }

    fun jumpToNow() {
        _state.update { it.jumpToNow() }
    }

    fun togglePlay() {
        _state.update { it.togglePlay() }
    }

    fun selectLayer(layer: RainLayer) {
        _state.update { it.selectLayer(layer) }
    }

    fun setSpeed(secondsPerHour: Float) {
        _state.update { it.setSpeed(secondsPerHour) }
    }

    /**
     * Loads the active (or requested) source at [lat], [lon]. On the very first load, defaults to
     * [RainMapSource.HRRR] when [hrrrRepo] is provided and [HrrrCoverage.contains] matches; otherwise
     * [RainMapSource.OPEN_METEO].
     */
    suspend fun load(
        lat: Double,
        lon: Double,
        targetDetail: Boolean = _state.value.detail,
        targetSource: RainMapSource? = null,
        targetHrrrProduct: HrrrProduct = _state.value.hrrrProduct,
    ): Boolean {
        val gen = ++loadGen
        val canUseHrrr = hrrrRepo != null && HrrrCoverage.contains(lat, lon)
        val effectiveSource = when {
            targetSource == RainMapSource.HRRR && canUseHrrr -> RainMapSource.HRRR
            targetSource == RainMapSource.OPEN_METEO -> RainMapSource.OPEN_METEO
            !initialized -> if (canUseHrrr) RainMapSource.HRRR else RainMapSource.OPEN_METEO
            _state.value.source == RainMapSource.HRRR && canUseHrrr -> RainMapSource.HRRR
            else -> RainMapSource.OPEN_METEO
        }
        initialized = true

        val prev = _state.value
        val previousEpochMs = prev.currentEpochMs
        val hadActiveContent = prev.hasActiveContent && prev.source == effectiveSource
        _state.update {
            it.copy(
                source = effectiveSource,
                hrrrAvailable = canUseHrrr,
                detail = targetDetail,
                hrrrProduct = targetHrrrProduct,
                loading = true,
                error = null,
            )
        }

        return when (effectiveSource) {
            RainMapSource.HRRR -> loadHrrr(
                gen = gen,
                lat = lat,
                lon = lon,
                product = targetHrrrProduct,
                targetDetail = targetDetail,
                prev = prev,
                previousEpochMs = previousEpochMs,
                hadActiveContent = hadActiveContent,
            )
            RainMapSource.OPEN_METEO -> loadOpenMeteo(
                gen = gen,
                lat = lat,
                lon = lon,
                targetDetail = targetDetail,
                prev = prev,
                previousEpochMs = previousEpochMs,
                hadActiveContent = hadActiveContent,
            )
        }
    }

    private suspend fun loadHrrr(
        gen: Int,
        lat: Double,
        lon: Double,
        product: HrrrProduct,
        targetDetail: Boolean,
        prev: RainMapState,
        previousEpochMs: Long?,
        hadActiveContent: Boolean,
    ): Boolean {
        val repository = hrrrRepo ?: return false
        return repository.load(lat, lon, product, targetDetail).fold(
            onSuccess = { loaded ->
                if (gen != loadGen) return@fold false
                val nowIdx = loaded.frameIndexClosestTo(nowMs()).toDouble()
                val nextPos = if (previousEpochMs != null) {
                    loaded.frameIndexClosestTo(previousEpochMs).toDouble()
                } else {
                    nowIdx
                }
                _state.update { current ->
                    current.copy(
                        source = RainMapSource.HRRR,
                        hrrrLoop = loaded,
                        hrrrProduct = product,
                        detail = targetDetail,
                        nowPos = nowIdx,
                        pos = nextPos,
                        loading = false,
                        error = null,
                    )
                }
                true
            },
            onFailure = { failure ->
                if (gen != loadGen) return@fold false
                val err = RainLoopLoadError.of(failure, HrrrForecastRepository.HOST)
                Log.w(TAG, "SIM_LOOP_ERROR ${err.logFields()} source=hrrr product=${product.id} zoom=${if (targetDetail) "detail" else "wide"}")
                _state.update { current ->
                    val restoredDetail = if (hadActiveContent && targetDetail != prev.detail) prev.detail else targetDetail
                    val restoredProduct = if (hadActiveContent && product != prev.hrrrProduct) prev.hrrrProduct else product
                    current.copy(
                        detail = restoredDetail,
                        hrrrProduct = restoredProduct,
                        loading = false,
                        error = err,
                    )
                }
                false
            },
        )
    }

    private suspend fun loadOpenMeteo(
        gen: Int,
        lat: Double,
        lon: Double,
        targetDetail: Boolean,
        prev: RainMapState,
        previousEpochMs: Long?,
        hadActiveContent: Boolean,
    ): Boolean {
        val spec = if (targetDetail) RainGridSpec.DETAIL else RainGridSpec.WIDE
        return repo.load(lat, lon, spec).fold(
            onSuccess = { loaded ->
                if (gen != loadGen) return@fold false
                val now = loaded.hourPosition(nowMs())
                val maxIdx = (loaded.times.size - 1).coerceAtLeast(0).toDouble()
                val nextPos = when {
                    hadActiveContent -> prev.pos.coerceIn(0.0, maxIdx)
                    previousEpochMs != null -> loaded.hourPosition(previousEpochMs).coerceIn(0.0, maxIdx)
                    else -> now
                }
                _state.update { current ->
                    current.copy(
                        source = RainMapSource.OPEN_METEO,
                        grid = loaded,
                        detail = targetDetail,
                        nowPos = now,
                        pos = nextPos,
                        loading = false,
                        error = null,
                    )
                }
                true
            },
            onFailure = { failure ->
                if (gen != loadGen) return@fold false
                val err = RainLoopLoadError.of(failure, RainGridRepository.HOST)
                Log.w(TAG, "SIM_LOOP_ERROR ${err.logFields()} source=open_meteo zoom=${if (targetDetail) "detail" else "wide"}")
                _state.update { current ->
                    val restoredDetail = if (hadActiveContent && targetDetail != prev.detail) prev.detail else targetDetail
                    current.copy(
                        detail = restoredDetail,
                        loading = false,
                        error = err,
                    )
                }
                false
            },
        )
    }

    /** Switches between [RainMapSource.HRRR] and [RainMapSource.OPEN_METEO]. */
    suspend fun selectSource(lat: Double, lon: Double, source: RainMapSource): Boolean =
        load(lat, lon, targetSource = source)

    /** Switches HRRR between [HrrrProduct.RADAR] (`REFD`) and [HrrrProduct.PRECIP_TYPE] (`REFP`). */
    suspend fun selectHrrrProduct(lat: Double, lon: Double, product: HrrrProduct): Boolean =
        load(lat, lon, targetSource = RainMapSource.HRRR, targetHrrrProduct = product)

    /** Convenience for the Zoom in / Zoom out button (works for both HRRR and Open-Meteo). */
    suspend fun toggleZoom(lat: Double, lon: Double): Boolean =
        load(lat, lon, targetDetail = !_state.value.detail)

    companion object {
        const val TICK_MS = 35L
    }
}
