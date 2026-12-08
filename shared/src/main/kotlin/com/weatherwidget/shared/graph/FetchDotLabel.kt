package com.weatherwidget.shared.graph

import com.weatherwidget.shared.util.AgeFormatter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Platform-free formatting for the fetch-dot staleness age label, shared by the Android widget
 * (`TemperatureGraphStyle.formatAgeLabel`) and the desktop graph (`TemperatureGraph`).
 *
 * Shows the age for any non-negative value, but only when the visible window is narrow enough that
 * freshness is meaningful — so it appears in the zoomed-in view and hides in the wide view. Returns
 * null when it should not be drawn. Format: "17m", "1h 5m".
 *
 * Negative ages (clock skew) return null; the Android caller additionally logs a warning before
 * delegating here.
 */
object FetchDotLabel {
    const val AGE_LABEL_MAX_HOURS_SPAN = 12L
    const val DEFAULT_MAX_DISPLACEMENT_STEPS = 15
    const val DEFAULT_LEADER_LINE_MIN_STEPS = 2

    /**
     * Placement of the fetch-dot staleness age label (`30m`). Carries both coordinate conventions
     * (matching [NowIndicatorGeometry.NowLabelPlacement]):
     *  - Android `Canvas.drawText(text, centerX, baselineY, paint)` with `Align.CENTER`
     *  - Compose `drawText(layout, topLeft = Offset(bounds.left, bounds.top))`
     */
    data class AgePlacement(
        val centerX: Float,
        val baselineY: Float,
        val bounds: GraphRect,
        val placeAbove: Boolean,
        val displacementSteps: Int,
        val drawLeaderLine: Boolean,
        val leaderStartY: Float,
        val leaderEndY: Float,
    )

    /**
     * Horizontal gap between the fetch dot's edge and the adjacent temperature value label (`62.6°`)
     * so the value label clears the centered staleness age label (`30m`, `1h 30m`) without touching
     * its corner on either platform.
     */
    fun valueSideGapPx(
        baseSideGapPx: Float,
        dotRadiusPx: Float,
        ageLabelWidthPx: Float?,
        clearancePx: Float,
    ): Float {
        val ageSeparation = ageLabelWidthPx?.let { it / 2f - dotRadiusPx + clearancePx } ?: 0f
        return maxOf(baseSideGapPx, ageSeparation)
    }

    /**
     * Places the fetch-dot staleness age label using the canonical **above-first** rule shared by
     * Android and Desktop:
     *  1. Try centered **above** the dot (`dotY - dotRadius - padding - descent`).
     *  2. Flip **below** (`dotY + dotRadius + padding - ascent`) when above clips [topLimit] or
     *     collides with [existingBounds], provided below stays within [bottomLimit] and is clear
     *     (or when above clips [topLimit] while below stays within [bottomLimit]).
     *  3. When [bumpStepPx] > 0 and a collision remains on the chosen side, step outward up to
     *     [maxDisplacementSteps] without leaving `[topLimit, bottomLimit]`, marking
     *     [AgePlacement.drawLeaderLine] when displaced beyond [leaderLineMinSteps].
     *
     * [ascent] is negative and [descent] is positive (font-metrics convention). Compose callers
     * pass `ascent = -height, descent = 0f`, matching [NowIndicatorGeometry.computeNowLabel].
     */
    fun placeAgeLabel(
        centerX: Float,
        dotY: Float,
        dotRadius: Float,
        padding: Float,
        labelWidth: Float,
        ascent: Float,
        descent: Float,
        bottomLimit: Float,
        existingBounds: List<GraphRect> = emptyList(),
        topLimit: Float = GraphLabelArea.TOP,
        minorOverlapThreshold: Float = 0f,
        collisionMarginPx: Float = 0f,
        bumpStepPx: Float = 0f,
        maxDisplacementSteps: Int = DEFAULT_MAX_DISPLACEMENT_STEPS,
        leaderLineMinSteps: Int = DEFAULT_LEADER_LINE_MIN_STEPS,
    ): AgePlacement {
        val halfWidth = labelWidth / 2f
        fun boxFor(baselineY: Float): GraphRect =
            GraphRect(
                left = centerX - halfWidth,
                top = baselineY + ascent,
                right = centerX + halfWidth,
                bottom = baselineY + descent,
            )

        fun collides(box: GraphRect): Boolean {
            if (existingBounds.isEmpty()) return false
            val tested = if (collisionMarginPx > 0f) box.inflate(collisionMarginPx) else box
            return GraphLabelPlacementUtils.maxVerticalOverlap(tested, existingBounds) > minorOverlapThreshold
        }

        val aboveBaselineY = dotY - dotRadius - padding - descent
        val aboveBounds = boxFor(aboveBaselineY)
        val belowBaselineY = dotY + dotRadius + padding - ascent
        val belowBounds = boxFor(belowBaselineY)

        val aboveClipped = aboveBounds.top < topLimit
        val aboveCollides = collides(aboveBounds)
        val belowClipped = belowBounds.bottom > bottomLimit
        val belowCollides = collides(belowBounds)

        val placeAbove = when {
            !aboveClipped && !aboveCollides -> true
            !belowClipped && !belowCollides -> false
            aboveClipped && !belowClipped -> false
            belowClipped && !aboveClipped -> true
            else -> true
        }

        var baselineY = if (placeAbove) aboveBaselineY else belowBaselineY
        var bounds = if (placeAbove) aboveBounds else belowBounds
        var step = 0
        if (bumpStepPx > 0f) {
            while (collides(bounds) && step < maxDisplacementSteps) {
                val nextBaselineY = baselineY + if (placeAbove) -bumpStepPx else bumpStepPx
                val nextBounds = boxFor(nextBaselineY)
                val outOfBounds = if (placeAbove) {
                    nextBounds.top < topLimit
                } else {
                    nextBounds.bottom > bottomLimit
                }
                if (outOfBounds) break
                step++
                baselineY = nextBaselineY
                bounds = nextBounds
            }
        }

        val leaderStartY = if (placeAbove) dotY - dotRadius else dotY + dotRadius
        val leaderEndY = if (placeAbove) bounds.bottom else bounds.top
        return AgePlacement(
            centerX = centerX,
            baselineY = baselineY,
            bounds = bounds,
            placeAbove = placeAbove,
            displacementSteps = step,
            drawLeaderLine = step > leaderLineMinSteps,
            leaderStartY = leaderStartY,
            leaderEndY = leaderEndY,
        )
    }

    /**
     * Structured, locale-formatted facts behind the fetch-dot staleness age label (`20m`).
     * User-facing prose templates live at each platform boundary (desktop English, Android
     * `strings.xml`) rather than in `:shared`.
     */
    data class AgeDetails(
        val ageMinutes: Long,
        val ageLabel: String,
        val nowTimeText: String,
        val observedTimeText: String,
        val fetchedTimeText: String?,
        val newestStations: List<String>,
    )

    fun formatAgeLabel(
        ageMinutes: Long,
        spanHours: Long,
        maxSpanHours: Long = AGE_LABEL_MAX_HOURS_SPAN,
    ): String? = AgeFormatter.formatFetchDotLabel(ageMinutes, spanHours, maxSpanHours)

    /**
     * Resolves the timing and station facts behind the fetch-dot age label (e.g. `20m` above the
     * observation dot): system clock time, observation timestamp (including seconds whenever
     * sub-minute truncation would otherwise make the minute subtraction look off by one), optional
     * last-fetched time, and distinct newest station IDs.
     *
     * Returns null when [observedAtMs] is invalid or in the future relative to [nowMs], mirroring
     * [formatAgeLabel].
     */
    fun ageDetails(
        observedAtMs: Long,
        nowMs: Long,
        newestStations: List<String> = emptyList(),
        fetchedAtMs: Long? = null,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): AgeDetails? {
        if (observedAtMs <= 0L) return null
        val ageMinutes = (nowMs - observedAtMs) / 60_000L
        val ageLabel = formatAgeLabel(ageMinutes, spanHours = 0L) ?: return null

        fun formatClock(ms: Long, pattern: String): String {
            val zoned = Instant.ofEpochMilli(ms).atZone(zoneId)
            val clock = zoned.format(DateTimeFormatter.ofPattern(pattern, locale))
            val amPm = zoned.format(DateTimeFormatter.ofPattern("a", locale)).lowercase(locale)
            return "$clock $amPm"
        }

        val times = runCatching {
            val wholeMinuteDiff = (nowMs / 60_000L) - (observedAtMs / 60_000L)
            val pattern = if (wholeMinuteDiff != ageMinutes) "h:mm:ss" else "h:mm"
            formatClock(nowMs, pattern) to formatClock(observedAtMs, pattern)
        }.getOrNull() ?: return null
        val (nowTimeText, obsTimeText) = times

        val fetchedTimeText = fetchedAtMs?.takeIf { it > 0L }?.let { ms ->
            runCatching { formatClock(ms, "h:mm") }.getOrNull()
        }

        val stations = newestStations.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return AgeDetails(
            ageMinutes = ageMinutes,
            ageLabel = ageLabel,
            nowTimeText = nowTimeText,
            observedTimeText = obsTimeText,
            fetchedTimeText = fetchedTimeText,
            newestStations = stations,
        )
    }
}
