package com.weatherwidget.widget

import android.graphics.Path
import com.weatherwidget.shared.graph.ActualTemperatureLineSegments
import com.weatherwidget.shared.graph.ForecastDeltaLine
import com.weatherwidget.shared.graph.HourData
import com.weatherwidget.shared.graph.HourlyTimelineGeometry
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs

internal object TemperatureGraphSeriesResolver {
    private const val X_COORDINATE_MATCH_TOLERANCE = 0.5f
    private const val MIN_INTERPOLATION_SPAN = 0.0001f
    private const val TRANSITION_CLIP_EXTRA_DP = 1f
    private const val SECONDS_PER_HOUR = 3600f

    data class Input(
        val hours: List<HourData>,
        val minTemp: Float,
        val tempRange: Float,
        val graphTop: Float,
        val graphHeight: Float,
        val graphBottom: Float,
        val hourWidth: Float,
        val minTimeEpoch: Long,
        val currentTime: LocalDateTime,
        val appliedDelta: Float?,
        val observedAt: Long?,
        val lastObservedTemp: Float?,
        val widthPx: Int,
        val job: Job?,
        val onPointsResolved: ((PointsDebug) -> Unit)?,
    )

    fun resolve(input: Input): TemperatureGraphSeriesGeometry {
        input.job?.ensureActive()
        val points = resolvePoints(input)
        val (expectedPath, expectedFillPath) =
            AndroidCurvePathBuilder.buildSmoothCurveAndFillPaths(
                points.expected,
                input.graphBottom,
            )
        val forecastSegmentPaths =
            AndroidCurvePathBuilder.buildPerSegmentPaths(points.forecast)
        val timeline = resolveTimeline(input, points.original)
        val actual =
            resolveActualSeries(
                input = input,
                originalPoints = points.original,
                fetchTime = timeline.fetchTime,
                fetchDotX = timeline.fetchDotX,
                nowX = timeline.nowX,
            )

        return TemperatureGraphSeriesGeometry(
            forecastTemps = points.forecastTemps,
            expectedTemps = points.expectedTemps,
            originalPoints = points.original,
            forecastPoints = points.forecast,
            expectedPoints = points.expected,
            actualPath = actual.path,
            actualVisiblePoints = actual.visiblePoints,
            expectedPath = expectedPath,
            expectedFillPath = expectedFillPath,
            forecastSegmentPaths = forecastSegmentPaths,
            nowX = timeline.nowX,
            nowIndicatorVisible = timeline.nowIndicatorVisible,
            fetchTime = timeline.fetchTime,
            fetchDotX = timeline.fetchDotX,
            transitionX = actual.transitionX,
            effectiveActualEndIndex = actual.effectiveEndIndex,
        )
    }

    private fun resolvePoints(
        input: Input,
    ): PointSets {
        val effectiveDelta = ForecastDeltaLine.effectiveDelta(input.appliedDelta)
        val forecastTemps = input.hours.map { it.temperature }
        val actualTemps =
            input.hours.map { it.actualTemperature ?: (it.temperature + effectiveDelta) }
        val expectedTemps = ForecastDeltaLine.expectedTemps(forecastTemps, input.appliedDelta)
        val originalPoints = mutableListOf<Pair<Float, Float>>()
        val forecastPoints = mutableListOf<Pair<Float, Float>>()
        val expectedPoints = mutableListOf<Pair<Float, Float>>()
        input.hours.indices.forEach { index ->
            input.job?.ensureActive()
            val pointEpoch = input.hours[index].dateTime.toEpochSecond(ZoneOffset.UTC)
            val x = ((pointEpoch - input.minTimeEpoch) / SECONDS_PER_HOUR) * input.hourWidth
            originalPoints += input.toPoint(x, actualTemps[index])
            forecastPoints += input.toPoint(x, forecastTemps[index])
            expectedPoints += input.toPoint(x, expectedTemps[index])
        }
        input.onPointsResolved?.invoke(
            PointsDebug(originalPoints, forecastPoints, expectedPoints),
        )
        return PointSets(
            forecastTemps = forecastTemps,
            expectedTemps = expectedTemps,
            original = originalPoints,
            forecast = forecastPoints,
            expected = expectedPoints,
        )
    }

    private fun resolveTimeline(
        input: Input,
        originalPoints: List<Pair<Float, Float>>,
    ): Timeline {
        val fetchTime =
            input.observedAt?.let {
                Instant
                    .ofEpochMilli(it)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDateTime()
            }
        val nowX =
            HourlyTimelineGeometry.computeNowX(
                input.hours,
                originalPoints,
                input.currentTime,
                input.hourWidth,
                { it.isCurrentHour },
                { it.dateTime },
            )
        val fetchDotX =
            fetchTime?.let {
                HourlyTimelineGeometry.computeXForTime(
                    it,
                    input.hours,
                    originalPoints,
                    input.hourWidth,
                ) { hour ->
                    hour.dateTime
                }
            }
        return Timeline(
            fetchTime = fetchTime,
            nowX = nowX,
            nowIndicatorVisible = nowX != null && nowX in 0f..input.widthPx.toFloat(),
            fetchDotX = fetchDotX,
        )
    }

    private fun resolveActualSeries(
        input: Input,
        originalPoints: List<Pair<Float, Float>>,
        fetchTime: LocalDateTime?,
        fetchDotX: Float?,
        nowX: Float?,
    ): ActualSeries {
        val lastObservedActualIndex = input.hours.indexOfLast { it.isObservedActual }
        val lastObservedActualX =
            originalPoints.getOrNull(lastObservedActualIndex)?.first
        val lastActualIndex = input.hours.indexOfLast { it.isActual }
        val rawTransitionX =
            when {
                fetchDotX != null -> fetchDotX
                lastObservedActualX != null -> lastObservedActualX
                lastActualIndex >= 0 -> originalPoints[lastActualIndex].first
                else -> null
            }
        val transitionX =
            rawTransitionX?.let {
                listOfNotNull(it, nowX, fetchDotX).min()
            }
        val effectiveActualEndIndex =
            if (transitionX != null) {
                originalPoints
                    .indexOfLast { it.first <= transitionX + TRANSITION_CLIP_EXTRA_DP }
                    .takeIf { it >= 0 } ?: lastActualIndex
            } else {
                -1
            }
        val timedActualPoints =
            buildAnchoredActualPoints(
                hours = input.hours,
                originalPoints = originalPoints,
                transitionX = transitionX,
                fetchTime = fetchTime,
                fetchDotX = fetchDotX,
                lastObservedTemp = input.lastObservedTemp,
                minTemp = input.minTemp,
                tempRange = input.tempRange,
                graphTop = input.graphTop,
                graphHeight = input.graphHeight,
                job = input.job,
            )
        val actualSegments = ActualTemperatureLineSegments.split(timedActualPoints, { it.first })
        val actualPath =
            AndroidCurvePathBuilder.buildSegmentedSmoothCurvePath(
                actualSegments.map { segment -> segment.map { it.second } },
            )
        return ActualSeries(
            path = actualPath,
            visiblePoints = timedActualPoints.map { it.second },
            transitionX = transitionX,
            effectiveEndIndex = effectiveActualEndIndex,
        )
    }

    private fun Input.toPoint(
        x: Float,
        temperature: Float,
    ): Pair<Float, Float> =
        x to
            tempToY(
                temperature,
                graphTop,
                graphHeight,
                minTemp,
                tempRange,
            )

    fun interpolateYAtX(
        points: List<Pair<Float, Float>>,
        targetX: Float,
    ): Float {
        val exact =
            points.firstOrNull {
                abs(it.first - targetX) <= X_COORDINATE_MATCH_TOLERANCE
            }
        if (exact != null) return exact.second

        val afterIndex = points.indexOfFirst { it.first > targetX }
        return when {
            afterIndex <= 0 -> points.first().second
            else -> {
                val before = points[afterIndex - 1]
                val after = points[afterIndex]
                val span =
                    (after.first - before.first).coerceAtLeast(MIN_INTERPOLATION_SPAN)
                val fraction =
                    ((targetX - before.first) / span).coerceIn(0f, 1f)
                before.second + (after.second - before.second) * fraction
            }
        }
    }

    private fun buildAnchoredActualPoints(
        hours: List<HourData>,
        originalPoints: List<Pair<Float, Float>>,
        transitionX: Float?,
        fetchTime: LocalDateTime?,
        fetchDotX: Float?,
        lastObservedTemp: Float?,
        minTemp: Float,
        tempRange: Float,
        graphTop: Float,
        graphHeight: Float,
        job: Job?,
    ): List<Pair<Long, Pair<Float, Float>>> {
        job?.ensureActive()
        if (transitionX == null || originalPoints.isEmpty()) return emptyList()

        // Only real actual samples belong on the solid actual curve — never substitute
        // forecast + effectiveDelta over hours with no observations (matching Desktop's
        // `point.isActual && point.actualTemp != null` filter; plans/261220-official-dominant-and-actual-line-gaps.md).
        val allActualTimed =
            hours.indices.mapNotNull { index ->
                val hour = hours[index]
                if (!hour.isActual || hour.actualTemperature == null) {
                    null
                } else {
                    (hour.dateTime.toEpochSecond(ZoneOffset.UTC) * 1000L) to originalPoints[index]
                }
            }

        val anchoredToFetchDot =
            fetchDotX != null &&
                abs(fetchDotX - transitionX) <= X_COORDINATE_MATCH_TOLERANCE &&
                lastObservedTemp != null

        val before =
            allActualTimed.filter { it.second.first < transitionX - X_COORDINATE_MATCH_TOLERANCE }

        if (anchoredToFetchDot) {
            val terminalY =
                tempToY(
                    lastObservedTemp,
                    graphTop,
                    graphHeight,
                    minTemp,
                    tempRange,
                )
            val terminalMs =
                fetchTime?.toEpochSecond(ZoneOffset.UTC)?.times(1000L)
                    ?: before.lastOrNull()?.first
                    ?: 0L
            return before + (terminalMs to (transitionX to terminalY))
        }

        val exact =
            allActualTimed.firstOrNull {
                abs(it.second.first - transitionX) <= X_COORDINATE_MATCH_TOLERANCE
            }
        if (exact != null) return before + exact

        val after =
            allActualTimed.firstOrNull { it.second.first > transitionX + X_COORDINATE_MATCH_TOLERANCE }
        if (before.isNotEmpty() && after != null) {
            val prev = before.last()
            val spanMs = after.first - prev.first
            if (spanMs <= ActualTemperatureLineSegments.MAX_BRIDGE_MS) {
                val xSpan = (after.second.first - prev.second.first).coerceAtLeast(MIN_INTERPOLATION_SPAN)
                val fraction = ((transitionX - prev.second.first) / xSpan).coerceIn(0f, 1f)
                val y = prev.second.second + (after.second.second - prev.second.second) * fraction
                val interpMs = prev.first + (spanMs * fraction).toLong()
                return before + (interpMs to (transitionX to y))
            }
        }
        return before
    }

    private fun tempToY(
        temp: Float,
        graphTop: Float,
        graphHeight: Float,
        minTemp: Float,
        tempRange: Float,
    ): Float =
        TemperatureGraphStyle.tempToY(
            temp,
            graphTop,
            graphHeight,
            minTemp,
            tempRange,
        )
}

private data class PointSets(
    val forecastTemps: List<Float>,
    val expectedTemps: List<Float>,
    val original: List<Pair<Float, Float>>,
    val forecast: List<Pair<Float, Float>>,
    val expected: List<Pair<Float, Float>>,
)

private data class Timeline(
    val fetchTime: LocalDateTime?,
    val nowX: Float?,
    val nowIndicatorVisible: Boolean,
    val fetchDotX: Float?,
)

private data class ActualSeries(
    val path: Path,
    val visiblePoints: List<Pair<Float, Float>>,
    val transitionX: Float?,
    val effectiveEndIndex: Int,
)

data class TemperatureGraphSeriesGeometry(
    val forecastTemps: List<Float>,
    val expectedTemps: List<Float>,
    val originalPoints: List<Pair<Float, Float>>,
    val forecastPoints: List<Pair<Float, Float>>,
    val expectedPoints: List<Pair<Float, Float>>,
    val actualPath: Path,
    val actualVisiblePoints: List<Pair<Float, Float>>,
    val expectedPath: Path,
    val expectedFillPath: Path,
    val forecastSegmentPaths: List<AndroidCurvePathBuilder.IndexedCurvePath>,
    val nowX: Float?,
    val nowIndicatorVisible: Boolean,
    val fetchTime: LocalDateTime?,
    val fetchDotX: Float?,
    val transitionX: Float?,
    val effectiveActualEndIndex: Int,
)
