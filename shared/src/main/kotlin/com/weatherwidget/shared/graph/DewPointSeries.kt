package com.weatherwidget.shared.graph

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.actuals.ObservedPrecip
import com.weatherwidget.shared.actuals.TomorrowIoActuals
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.observations.MetarDecoder
import com.weatherwidget.shared.observations.NwsBlend
import com.weatherwidget.shared.util.TempUtils
import kotlin.math.abs

/**
 * Shared dew-point curve geometry and saturation spans for the Hourly Temperature graph on both
 * Android and desktop (`plans/261227-dew-point-and-dense-fog-header-icon.md`).
 *
 * The curve is always clipped to the Temperature graph's own Y-axis (never stretching `minTemp`
 * downward) so dry days stay clean while foggy/frosty/muggy hours rise naturally into view.
 * Wherever `T - Td <= 1.0 °C` (`1.8 °F`), [saturationRuns] mark contiguous spans for a soft glow
 * behind the overlapping temperature/dew-point curves (teal when above frost threshold, icy blue
 * at or below [DewPointMath.FROST_TEMP_F]).
 */
object DewPointSeries {

    /** Muted cyan/teal for dew-point curves — distinct from white forecast and rose-pink actuals. */
    const val LINE_ARGB: Int = 0xFF4DD0E1.toInt()
    const val OBSERVED_ALPHA: Float = 0.68f
    const val FORECAST_ALPHA: Float = 0.56f
    const val OBSERVED_STROKE_DP: Float = 1.3f
    const val FORECAST_STROKE_DP: Float = 1.15f

    /** Soft halo behind overlapping curves when `T - Td <= 1.0 °C` (`1.8 °F`). */
    const val SATURATION_HALO_ARGB: Int = 0xFF4DD0E1.toInt()
    const val SATURATION_HALO_ALPHA: Float = 0.30f

    /** Icy-blue halo tint when saturated and `T <= 34 °F` (surface frost risk). */
    const val FROST_HALO_ARGB: Int = 0xFF80D8FF.toInt()
    const val FROST_HALO_ALPHA: Float = 0.36f
    const val HALO_STROKE_DP: Float = 5.5f

    /** Observed gap limit matching [ActualTemperatureLineSegments.MAX_BRIDGE_MS] (3 hours). */
    const val MAX_OBSERVED_GAP_MS: Long = ActualTemperatureLineSegments.MAX_BRIDGE_MS

    /** Forecast gap limit matching standard hourly spacing tolerance (3 hours). */
    const val MAX_FORECAST_GAP_MS: Long = 3 * 3_600_000L

    /** Secondary station rows only fill gaps wider than this around the primary station's reports. */
    private const val SECONDARY_FILL_GAP_MS: Long = 75 * 60_000L

    /** Lookback/lookahead padding around the visible window so edge segments enter cleanly. */
    private const val EDGE_PAD_MS: Long = 3 * 3_600_000L

    data class Point(
        val timeMs: Long,
        val dewPointF: Float,
        val tempF: Float,
    ) {
        val isSaturated: Boolean get() = DewPointMath.isSaturated(tempF, dewPointF)
        val isFrost: Boolean get() = DewPointMath.isFrostRisk(tempF, dewPointF)
    }

    /** A contiguous run of saturated points sharing one frost classification (`>= 1` point). */
    data class SaturationRun(
        val points: List<Point>,
        val isFrost: Boolean,
    )

    data class Series(
        val observedSegments: List<List<Point>>,
        val forecastSegments: List<List<Point>>,
        val saturationRuns: List<SaturationRun>,
        val latestObservedMs: Long?,
    ) {
        val isEmpty: Boolean get() = observedSegments.isEmpty() && forecastSegments.isEmpty()

        companion object {
            val EMPTY = Series(emptyList(), emptyList(), emptyList(), null)
        }
    }

    /**
     * Builds the observed (past) and forecast (future) dew-point curves and saturation spans for
     * the hourly window `[windowStartMs, windowEndMs]`.
     *
     * [hourly] should already be the displayed source's selected hourly series sorted by `dateTime`.
     */
    fun build(
        hourly: List<HourlyForecast>,
        observations: List<ObservationReading>,
        displaySourceId: String,
        nowMs: Long,
        windowStartMs: Long,
        windowEndMs: Long,
    ): Series {
        if (windowEndMs <= windowStartMs) return Series.EMPTY
        val queryStart = windowStartMs - EDGE_PAD_MS
        val queryEnd = windowEndMs + EDGE_PAD_MS

        val observedPoints = buildObservedPoints(
            observations = observations,
            displaySourceId = displaySourceId,
            windowStartMs = queryStart,
            maxTimeMs = minOf(nowMs, queryEnd),
        )
        val observedSegments = splitByGap(observedPoints, MAX_OBSERVED_GAP_MS)
        val latestObservedMs = observedPoints.lastOrNull()?.timeMs

        val rawForecastPoints = hourly
            .asSequence()
            .filter { it.dateTime in queryStart..queryEnd }
            .mapNotNull { row ->
                val dew = DewPointMath.clampDewPointF(row.dewPointF, row.temperature) ?: return@mapNotNull null
                Point(timeMs = row.dateTime, dewPointF = dew, tempF = row.temperature)
            }
            .sortedBy { it.timeMs }
            .distinctBy { it.timeMs }
            .toList()

        val forecastPoints = if (latestObservedMs != null) {
            val future = rawForecastPoints.filter { it.timeMs >= latestObservedMs }
            val hasExact = future.firstOrNull()?.timeMs == latestObservedMs
            val interpolatedAtObs = if (!hasExact) {
                interpolateForecastAt(rawForecastPoints, latestObservedMs)
            } else {
                null
            }
            if (interpolatedAtObs != null) listOf(interpolatedAtObs) + future else future
        } else {
            rawForecastPoints
        }
        val forecastSegments = splitByGap(forecastPoints, MAX_FORECAST_GAP_MS)

        val saturationRuns = buildList {
            for (seg in observedSegments) {
                addAll(extractSaturationRuns(seg))
            }
            for (seg in forecastSegments) {
                addAll(extractSaturationRuns(seg))
            }
        }

        return Series(
            observedSegments = observedSegments,
            forecastSegments = forecastSegments,
            saturationRuns = saturationRuns,
            latestObservedMs = latestObservedMs,
        )
    }

    /**
     * Interpolates the dew-point reading at [timeMs] (used by desktop hover readout). Prefers the
     * observed curve when [timeMs] falls inside an observed segment, else the forecast curve.
     */
    fun pointAt(series: Series, timeMs: Long): Point? {
        interpolateInSegments(series.observedSegments, timeMs)?.let { return it }
        return interpolateInSegments(series.forecastSegments, timeMs)
    }

    private fun interpolateForecastAt(points: List<Point>, timeMs: Long): Point? {
        if (points.size < 2) return null
        val nextIdx = points.indexOfFirst { it.timeMs > timeMs }
        if (nextIdx <= 0) return null
        val prev = points[nextIdx - 1]
        val next = points[nextIdx]
        val span = next.timeMs - prev.timeMs
        if (span <= 0L || span > MAX_FORECAST_GAP_MS) return null
        val t = ((timeMs - prev.timeMs).toFloat() / span.toFloat()).coerceIn(0f, 1f)
        val temp = prev.tempF + (next.tempF - prev.tempF) * t
        val dew = (prev.dewPointF + (next.dewPointF - prev.dewPointF) * t).coerceAtMost(temp)
        return Point(timeMs = timeMs, dewPointF = dew, tempF = temp)
    }

    private fun interpolateInSegments(segments: List<List<Point>>, timeMs: Long): Point? {
        for (seg in segments) {
            if (seg.isEmpty()) continue
            if (seg.size == 1) {
                if (abs(seg[0].timeMs - timeMs) <= 30 * 60_000L) return seg[0]
                continue
            }
            if (timeMs < seg.first().timeMs || timeMs > seg.last().timeMs) continue
            val idx = seg.indexOfFirst { it.timeMs >= timeMs }
            if (idx <= 0) return seg.first()
            val prev = seg[idx - 1]
            val next = seg[idx]
            val span = (next.timeMs - prev.timeMs).coerceAtLeast(1L)
            val t = ((timeMs - prev.timeMs).toFloat() / span.toFloat()).coerceIn(0f, 1f)
            val temp = prev.tempF + (next.tempF - prev.tempF) * t
            val dew = (prev.dewPointF + (next.dewPointF - prev.dewPointF) * t).coerceAtMost(temp)
            return Point(timeMs = timeMs, dewPointF = dew, tempF = temp)
        }
        return null
    }

    /**
     * Extracts observed dew points from the displayed source's actuals provider:
     * - For station feeds (NWS / METAR): picks the nearest official station (within 25 km) that
     *   carries dew-point readings (preferring stored [ObservationReading.dewPointF] with fallback
     *   to `MetarDecoder.decode(rawMetar)` for pre-migration rows), and fills any gaps wider than
     *   [SECONDARY_FILL_GAP_MS] from the next-nearest stations so the line stays smooth without
     *   zig-zagging between overlapping airport schedules.
     * - For provider-native actuals (Open-Meteo, Tomorrow.io, WeatherAPI): uses that provider's
     *   own observation rows when they carry `dewPointF`, falling back to station METARs otherwise
     *   when the source borrows station actuals.
     */
    private fun buildObservedPoints(
        observations: List<ObservationReading>,
        displaySourceId: String,
        windowStartMs: Long,
        maxTimeMs: Long,
    ): List<Point> {
        if (observations.isEmpty() || maxTimeMs < windowStartMs) return emptyList()
        val providerApi = ActualsProviderResolver.providerIdFor(WeatherSource.fromId(displaySourceId))
        val isStationProvider = WeatherSource.fromId(providerApi).historicalDataKind ==
            com.weatherwidget.data.model.HistoricalDataKind.STATION_OBSERVATION

        val candidates = observations.asSequence()
            .filter { obs ->
                !obs.qcFailed &&
                    obs.timestamp in windowStartMs..maxTimeMs &&
                    obs.stationId != NwsBlend.STATION_ID &&
                    when {
                        isStationProvider -> obs.api == providerApi &&
                            obs.distanceKm <= ObservedPrecip.MAX_STATION_KM
                        providerApi == WeatherSource.TOMORROW_IO.id -> obs.api == providerApi &&
                            TomorrowIoActuals.isAllowedStation(obs.stationId)
                        else -> obs.api == providerApi
                    }
            }
            .mapNotNull { obs ->
                val dewF = resolveObservationDewPointF(obs) ?: return@mapNotNull null
                Candidate(
                    stationId = obs.stationId,
                    isOfficial = obs.stationType == StationType.OFFICIAL,
                    distanceKm = obs.distanceKm,
                    point = Point(timeMs = obs.timestamp, dewPointF = dewF, tempF = obs.temperature),
                )
            }
            .toList()

        if (candidates.isEmpty()) return emptyList()

        // Group by station, preferring official stations first then nearest distance.
        val rankedStations = candidates
            .groupBy { it.stationId }
            .entries
            .sortedWith(
                compareByDescending<Map.Entry<String, List<Candidate>>> { entry ->
                    entry.value.any { it.isOfficial }
                }.thenBy { entry ->
                    entry.value.minOf { it.distanceKm }
                },
            )

        val primary = rankedStations.first().value
            .sortedBy { it.point.timeMs }
            .distinctBy { it.point.timeMs }
            .map { it.point }
            .toMutableList()

        if (rankedStations.size > 1) {
            for (secondaryEntry in rankedStations.drop(1)) {
                val secondaryPoints = secondaryEntry.value
                    .sortedBy { it.point.timeMs }
                    .distinctBy { it.point.timeMs }
                    .map { it.point }
                for (pt in secondaryPoints) {
                    val hasNearer = primary.any { abs(it.timeMs - pt.timeMs) <= SECONDARY_FILL_GAP_MS }
                    if (!hasNearer) {
                        primary.add(pt)
                    }
                }
                primary.sortBy { it.timeMs }
            }
        }
        return primary
    }

    internal fun resolveObservationDewPointF(obs: ObservationReading): Float? {
        val rawDew = obs.dewPointF ?: obs.rawMetar
            ?.takeIf { it.isNotBlank() }
            ?.let(MetarDecoder::decode)
            ?.bestDewpointCelsius
            ?.let(TempUtils::celsiusToFahrenheit)
        return DewPointMath.clampDewPointF(rawDew, obs.temperature)
    }

    private fun splitByGap(points: List<Point>, maxGapMs: Long): List<List<Point>> =
        ActualTemperatureLineSegments.split(points, Point::timeMs, maxBridgeMs = maxGapMs)

    private fun extractSaturationRuns(segment: List<Point>): List<SaturationRun> {
        if (segment.isEmpty()) return emptyList()
        val runs = mutableListOf<SaturationRun>()
        var current = mutableListOf<Point>()
        var currentFrost = false

        fun flush() {
            if (current.isNotEmpty()) {
                runs.add(SaturationRun(points = current.toList(), isFrost = currentFrost))
                current = mutableListOf()
            }
        }

        for (pt in segment) {
            if (!pt.isSaturated) {
                flush()
                continue
            }
            val frost = pt.isFrost
            if (current.isNotEmpty() && frost != currentFrost) {
                // Share the transition vertex so frost/teal halos meet smoothly without a visual break.
                val bridge = current.last()
                flush()
                current.add(bridge)
            }
            currentFrost = frost
            current.add(pt)
        }
        flush()
        return runs
    }

    data class CubicSegment(
        val x0: Float,
        val y0: Float,
        val cp1x: Float,
        val cp1y: Float,
        val cp2x: Float,
        val cp2y: Float,
        val x1: Float,
        val y1: Float,
    )

    /**
     * Fritsch-Carlson monotone cubic Bezier segments through [coords] (strictly non-decreasing X).
     * Unlike uniform Catmull-Rom, this handles uneven observation intervals (e.g. 60-min + 20-min
     * METARs) with zero horizontal loops and zero vertical overshoot past neighboring points.
     */
    fun monotoneCubics(coords: List<Pair<Float, Float>>): List<CubicSegment> {
        if (coords.size < 2) return emptyList()
        val n = coords.size
        val dx = FloatArray(n - 1)
        val slope = FloatArray(n - 1)
        for (i in 0 until n - 1) {
            val d = coords[i + 1].first - coords[i].first
            dx[i] = d
            slope[i] = if (d > 1e-4f) (coords[i + 1].second - coords[i].second) / d else 0f
        }
        val m = FloatArray(n)
        m[0] = slope[0]
        m[n - 1] = slope[n - 2]
        for (i in 1 until n - 1) {
            val s0 = slope[i - 1]
            val s1 = slope[i]
            m[i] = if (s0 * s1 <= 0f) {
                0f
            } else {
                // Weighted harmonic mean (Fritsch-Butland) preserves monotonicity on uneven spacing.
                val w1 = 2f * dx[i] + dx[i - 1]
                val w2 = dx[i] + 2f * dx[i - 1]
                (w1 + w2) / (w1 / s0 + w2 / s1)
            }
        }
        return (0 until n - 1).map { i ->
            val (x0, y0) = coords[i]
            val (x1, y1) = coords[i + 1]
            val d = dx[i]
            val yMin = minOf(y0, y1)
            val yMax = maxOf(y0, y1)
            CubicSegment(
                x0 = x0,
                y0 = y0,
                cp1x = x0 + d / 3f,
                cp1y = (y0 + m[i] * d / 3f).coerceIn(yMin, yMax),
                cp2x = x1 - d / 3f,
                cp2y = (y1 - m[i + 1] * d / 3f).coerceIn(yMin, yMax),
                x1 = x1,
                y1 = y1,
            )
        }
    }

    private data class Candidate(
        val stationId: String,
        val isOfficial: Boolean,
        val distanceKm: Float,
        val point: Point,
    )
}
