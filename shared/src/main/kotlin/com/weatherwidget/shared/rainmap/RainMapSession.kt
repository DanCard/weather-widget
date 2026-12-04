package com.weatherwidget.shared.rainmap

import com.weatherwidget.shared.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

private const val TAG = "RainMapSession"

/**
 * Immutable UI state for the Open-Meteo rain map loop viewer, shared between Android and desktop.
 */
data class RainMapState(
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

    val maxPos: Double get() = ((grid?.times?.size ?: 1) - 1).coerceAtLeast(0).toDouble()

    /** Epoch ms of the current scrub/playback position, or null before the first grid loads. */
    val currentEpochMs: Long?
        get() = grid?.takeIf { it.times.isNotEmpty() }?.let { it.times[0] + (pos * RainGrid.HOUR_MS).toLong() }

    /** Advance one [RainMapSession.TICK_MS] step when playing; loops from the end back to [nowPos]. */
    fun advanceTick(tickMs: Long = RainMapSession.TICK_MS): RainMapState {
        val g = grid
        if (!playing || g == null || g.times.size <= 1) return this
        var next = pos + RainLoopSpeed.hoursPerTick(tickMs, secondsPerHour)
        if (next > g.times.size - 1) next = nowPos
        return copy(pos = next)
    }

    fun seekTo(targetPos: Double): RainMapState = copy(pos = targetPos.coerceIn(0.0, maxPos))

    fun jumpToNow(): RainMapState = copy(pos = nowPos.coerceIn(0.0, maxPos))

    fun togglePlay(): RainMapState = copy(playing = !playing)

    fun selectLayer(target: RainLayer): RainMapState = copy(layer = target)

    fun setSpeed(seconds: Float): RainMapState = copy(secondsPerHour = RainLoopSpeed.clamp(seconds))
}

/**
 * Shared playback, zoom, layer, and loading controller for both Android (`OpenMeteoRainLoopActivity`)
 * and desktop (`OpenMeteoRainLoopWindow`).
 *
 * Platforms keep only lifecycle/ticker plumbing, Canvas/Compose drawing, and localized strings.
 */
class RainMapSession(
    private val repo: RainGridRepository,
    initialSecondsPerHour: Float = RainLoopSpeed.DEFAULT_SECONDS,
    private val nowMs: () -> Long = repo.clockMs,
) {
    private val _state = MutableStateFlow(RainMapState(secondsPerHour = RainLoopSpeed.clamp(initialSecondsPerHour)))
    val state: StateFlow<RainMapState> = _state.asStateFlow()

    private var loadGen = 0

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

    /** Loads the grid at [lat], [lon] for the current zoom (or switches zoom when [targetDetail] differs). */
    suspend fun load(lat: Double, lon: Double, targetDetail: Boolean = _state.value.detail): Boolean {
        val gen = ++loadGen
        val previousDetail = _state.value.detail
        val hadGrid = _state.value.grid != null
        _state.update { it.copy(detail = targetDetail, loading = true, error = null) }

        val spec = if (targetDetail) RainGridSpec.DETAIL else RainGridSpec.WIDE
        return repo.load(lat, lon, spec).fold(
            onSuccess = { loaded ->
                if (gen != loadGen) return@fold false
                val now = loaded.hourPosition(nowMs())
                _state.update { current ->
                    val firstLoad = current.grid == null
                    val nextPos = if (firstLoad) now else current.pos.coerceIn(0.0, (loaded.times.size - 1).coerceAtLeast(0).toDouble())
                    current.copy(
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
                Log.w(TAG, "SIM_LOOP_ERROR ${err.logFields()} zoom=${if (targetDetail) "detail" else "wide"}")
                _state.update { current ->
                    // A failed zoom switch keeps the previous grid on screen; revert the zoom flag to match it.
                    val restoredDetail = if (hadGrid && targetDetail != previousDetail) previousDetail else targetDetail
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

    /** Convenience for the Zoom in / Zoom out button. */
    suspend fun toggleZoom(lat: Double, lon: Double): Boolean = load(lat, lon, targetDetail = !_state.value.detail)

    companion object {
        const val TICK_MS = 35L
    }
}
