package com.weatherwidget.shared.graph

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.actuals.BlendBreakdown
import com.weatherwidget.shared.observations.ObservationSourceMatcher
import com.weatherwidget.shared.observations.StationsList
import kotlin.math.sqrt

/**
 * Shared hit-testing and station-selection rules for the hourly temperature graph's interactive
 * overlays (Now-dot nearest station card and Fetch-dot staleness age explanation).
 */
object TemperatureOverlayLogic {
    /** Default mouse hover slop around the painted now dot (px). */
    const val MOUSE_DOT_SLOP_PX = 7f

    /** Default mouse hover slop around the painted fetch-dot age label (px). */
    const val MOUSE_AGE_SLOP_PX = 4f

    /** Default mouse hover slop around the painted forecast-delta label (px). */
    const val MOUSE_DELTA_SLOP_PX = 4f

    /** Default touch slop around the painted now dot (dp) — generous ~56dp+ finger target. */
    const val TOUCH_DOT_SLOP_DP = 24f

    /** Default touch slop around the painted fetch-dot age label (dp) — generous ~56–64dp finger target. */
    const val TOUCH_AGE_SLOP_DP = 24f

    /** Default touch slop around the painted forecast-delta label (dp). */
    const val TOUCH_DELTA_SLOP_DP = 24f

    /** Nearest official station glance cap. */
    const val MAX_STATION_CARD_ROWS = 1

    enum class Target {
        NONE,
        NOW_DOT,
        FETCH_DOT_AGE,
        FORECAST_DELTA,
    }

    data class DotGeometry(
        val centerX: Float,
        val centerY: Float,
        val radius: Float,
    )

    data class AgeLabelGeometry(
        val bounds: GraphRect,
        val observedAtMs: Long,
    )

    data class DeltaLabelGeometry(
        val bounds: GraphRect,
    )

    data class NowDotStationSelection(
        val officialOnly: Boolean,
        val shown: List<ObservationReading>,
        val remaining: Int,
    )

    fun hitNowDot(dot: DotGeometry?, x: Float, y: Float, slopPx: Float): Boolean {
        if (dot == null) return false
        val dx = x - dot.centerX
        val dy = y - dot.centerY
        return sqrt(dx * dx + dy * dy) <= dot.radius + slopPx
    }

    fun hitAgeLabel(age: AgeLabelGeometry?, x: Float, y: Float, slopPx: Float): Boolean {
        val rect = age?.bounds ?: return false
        return x >= rect.left - slopPx &&
            x <= rect.right + slopPx &&
            y >= rect.top - slopPx &&
            y <= rect.bottom + slopPx
    }

    fun hitDeltaLabel(delta: DeltaLabelGeometry?, x: Float, y: Float, slopPx: Float): Boolean {
        val rect = delta?.bounds ?: return false
        return x >= rect.left - slopPx &&
            x <= rect.right + slopPx &&
            y >= rect.top - slopPx &&
            y <= rect.bottom + slopPx
    }

    /**
     * Arbitrates between the now dot, the staleness age label (`20m`), and the forecast-delta label
     * (`+1.2 from forecast`).
     *
     * Exact hits inside the age label or forecast-delta label's painted bounds take priority first.
     * When [preferNearestOnOverlap] is true (touch mode with generous finger slops), hits inside
     * multiple expanded targets pick whichever target's center is closer so taps aren't hijacked by
     * an adjacent target's touch slop or dropped through to zoom.
     */
    fun resolveTarget(
        dot: DotGeometry?,
        age: AgeLabelGeometry?,
        x: Float,
        y: Float,
        dotSlopPx: Float = MOUSE_DOT_SLOP_PX,
        ageSlopPx: Float = MOUSE_AGE_SLOP_PX,
        preferNearestOnOverlap: Boolean = false,
        delta: DeltaLabelGeometry? = null,
        deltaSlopPx: Float = MOUSE_DELTA_SLOP_PX,
    ): Target {
        if (hitAgeLabel(age, x, y, slopPx = 0f)) return Target.FETCH_DOT_AGE
        if (hitDeltaLabel(delta, x, y, slopPx = 0f)) return Target.FORECAST_DELTA
        val dotHit = hitNowDot(dot, x, y, slopPx = dotSlopPx)
        val ageHit = hitAgeLabel(age, x, y, slopPx = ageSlopPx)
        val deltaHit = hitDeltaLabel(delta, x, y, slopPx = deltaSlopPx)
        if (preferNearestOnOverlap) {
            val hits = buildList {
                if (ageHit && age != null) {
                    val cx = (age.bounds.left + age.bounds.right) / 2f
                    val cy = (age.bounds.top + age.bounds.bottom) / 2f
                    add(Target.FETCH_DOT_AGE to ((x - cx) * (x - cx) + (y - cy) * (y - cy)))
                }
                if (deltaHit && delta != null) {
                    val cx = (delta.bounds.left + delta.bounds.right) / 2f
                    val cy = (delta.bounds.top + delta.bounds.bottom) / 2f
                    add(Target.FORECAST_DELTA to ((x - cx) * (x - cx) + (y - cy) * (y - cy)))
                }
                if (dotHit && dot != null) {
                    add(Target.NOW_DOT to ((x - dot.centerX) * (x - dot.centerX) + (y - dot.centerY) * (y - dot.centerY)))
                }
            }
            if (hits.size >= 2) {
                return hits.minBy { it.second }.first
            }
        }
        return when {
            dotHit -> Target.NOW_DOT
            ageHit -> Target.FETCH_DOT_AGE
            deltaHit -> Target.FORECAST_DELTA
            else -> Target.NONE
        }
    }

    /** Shared station selection identical to the Current Observations screen's Observations tab. */
    fun visibleStationRows(
        observations: List<ObservationReading>,
        source: WeatherSource,
    ): List<ObservationReading> =
        StationsList.select(
            observations,
            source,
            { it.stationId },
            { it.api },
            { it.timestamp },
            { it.distanceKm },
        )

    /**
     * Real (non-synthetic, non-QC-failed) station IDs whose latest reading matches [observedAtMs],
     * ordered nearest-first via [visibleStationRows].
     */
    fun newestStationsAt(
        observedAtMs: Long,
        observations: List<ObservationReading>,
        source: WeatherSource,
    ): List<String> =
        visibleStationRows(observations.filterNot { it.qcFailed }, source)
            .filter { it.timestamp == observedAtMs }
            .map { it.stationId }

    /**
     * Most recent `fetchedAt` timestamp among observations belonging to [source]'s actuals provider,
     * or null when none carry a positive fetch time.
     */
    fun lastObservationFetchedAtMs(
        observations: List<ObservationReading>,
        source: WeatherSource,
    ): Long? =
        observations
            .asSequence()
            .filter { it.fetchedAt > 0L && ObservationSourceMatcher.matchesActualSource(it.stationId, it.api, source) }
            .maxOfOrNull { it.fetchedAt }

    /**
     * Selects the nearest official station card(s) to explain the now dot (falling back to all
     * visible stations only in PWS-only locations). Returns null when there is no blended point or
     * no matching station rows.
     */
    fun selectNowDotStations(
        breakdowns: List<BlendBreakdown>,
        observations: List<ObservationReading>,
        source: WeatherSource,
        maxRows: Int = MAX_STATION_CARD_ROWS,
    ): NowDotStationSelection? {
        val newest = breakdowns.firstOrNull() ?: return null
        if (newest.contributions.isEmpty()) return null
        val all = visibleStationRows(observations, source)
        if (all.isEmpty()) return null
        val official = all.filter { it.stationType == StationType.OFFICIAL }
        val officialOnly = official.isNotEmpty()
        val rows = if (officialOnly) official else all
        return NowDotStationSelection(
            officialOnly = officialOnly,
            shown = rows.take(maxRows),
            remaining = (rows.size - maxRows).coerceAtLeast(0),
        )
    }
}
