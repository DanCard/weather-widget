package com.weatherwidget.shared.graph

import com.weatherwidget.shared.radar.ObservedRainTimeline
import com.weatherwidget.shared.radar.RadarRain
import com.weatherwidget.shared.util.DailyRainLabels
import java.time.ZoneId

/**
 * Places compact 2-line inline callouts above each past [ObservedRainTimeline.ShowerSpan] in the
 * upper headroom freed by deprioritizing past rain-chance `%` labels
 * (`plans/261231-rainfall-first-hourly-precip-graph.md`).
 *
 * ```
 *  12:12–1:08p          muted white, 0.80× scale
 *  mod · .01in          peak tier color + orange gauge amount
 * ```
 *
 * Shared layout engine: both desktop Compose and Android `Canvas` only measure and paint the runs.
 */
object RainShowerLabels {
    const val TIME_LINE_SCALE = 0.82f
    const val SUMMARY_LINE_SCALE = 0.88f
    const val TIME_LINE_ARGB: Long = 0xD8E8EAED
    const val GAP_ABOVE_BAR_DP = 4f
    const val COLLISION_PAD_DP = 3f
    const val WORD_GAP_EM = 0.25f

    enum class Role { TIME, INTENSITY, STATION_AMOUNT }

    data class Run(val text: String, val scale: Float, val role: Role, val argb: Long)

    data class PlacedRun(val run: Run, val x: Float, val baseline: Float)

    data class PlacedCallout(
        val shower: ObservedRainTimeline.ShowerSpan,
        val bounds: GraphRect,
        val runs: List<PlacedRun>,
    ) {
        val text: String get() = runs.joinToString(" ") { it.run.text }
    }

    interface Measure {
        fun width(text: String, scale: Float): Float
        fun ascent(scale: Float): Float
        fun descent(scale: Float): Float
    }

    /**
     * Lays out inline callouts for [showers] (heaviest/widest first so the biggest storm never loses
     * its label to a tiny isolated echo), avoiding [initialCollisions] (`NOW`, day labels, window
     * blocks, pills). Callouts that cannot fit cleanly without overlapping are omitted rather than
     * crowding small widgets.
     */
    fun place(
        showers: List<ObservedRainTimeline.ShowerSpan>,
        xAtTime: (Long) -> Float,
        widthPx: Float,
        graphTop: Float,
        graphBottom: Float,
        graphHeight: Float,
        pxPerDp: Float,
        measure: Measure,
        initialCollisions: List<GraphRect>,
        zone: ZoneId = ZoneId.systemDefault(),
        bars: List<ObservedRainTimeline.IntensityBar> = emptyList(),
    ): List<PlacedCallout> {
        if (showers.isEmpty() || widthPx <= 0f || graphHeight <= 0f) return emptyList()
        val padPx = COLLISION_PAD_DP * pxPerDp
        val gapAboveBarPx = GAP_ABOVE_BAR_DP * pxPerDp
        val collisions = initialCollisions.map { it.inflate(padPx) }.toMutableList()
        // Keep callout text clear of taller neighboring intensity bars too.
        val barPadPx = 2f * pxPerDp
        for (bar in bars) {
            val l = xAtTime(bar.startMs)
            val r = xAtTime(bar.endMs)
            if (r < 0f || l > widthPx) continue
            val h = RainIntensityScale.barHeightPx(bar.heightFraction, graphHeight).coerceAtLeast(2f * pxPerDp)
            collisions += GraphRect(
                left = l.coerceAtLeast(0f) - barPadPx,
                top = (graphBottom - h) - barPadPx,
                right = maxOf(r.coerceAtMost(widthPx), l.coerceAtLeast(0f) + 1.5f * pxPerDp) + barPadPx,
                bottom = graphBottom,
            )
        }
        val wordGap = (measure.ascent(SUMMARY_LINE_SCALE) + measure.descent(SUMMARY_LINE_SCALE)) * WORD_GAP_EM

        // Place stronger / longer showers first so major events always win space over tiny traces.
        val prioritized = showers.sortedWith(
            compareByDescending<ObservedRainTimeline.ShowerSpan> { it.peakTier.ordinal }
                .thenByDescending { it.endMs - it.startMs },
        )

        val placed = mutableListOf<PlacedCallout>()
        for (shower in prioritized) {
            val leftX = xAtTime(shower.startMs)
            val rightX = xAtTime(shower.endMs)
            if (rightX < 0f || leftX > widthPx) continue
            val centerX = ((maxOf(0f, leftX) + minOf(widthPx, rightX)) / 2f)
            val barTopY = graphBottom - RainIntensityScale.barHeightPx(shower.maxHeightFraction, graphHeight)

            // Match the exact radar frame span (e.g. 12:12–1:08p) rather than the trailing 10-min bar edge.
            val labelStartMs = if (shower.radarFrames.isNotEmpty()) shower.radarFrames.first().frameTimeMs else shower.startMs
            val labelEndMs = if (shower.radarFrames.isNotEmpty()) shower.radarFrames.last().frameTimeMs else shower.endMs
            val spanText = RadarRain.spanText(labelStartMs, labelEndMs, zone)
            val line1 = listOf(Run(spanText, TIME_LINE_SCALE, Role.TIME, TIME_LINE_ARGB))
            val line2 = buildSummaryLine(shower)

            val lines = listOf(line1, line2)
            data class LaidLine(val runs: List<Run>, val width: Float, val ascent: Float, val descent: Float)
            val laid = lines.map { runs ->
                val w = runs.sumOf { measure.width(it.text, it.scale).toDouble() }.toFloat() +
                    wordGap * (runs.size - 1).coerceAtLeast(0)
                LaidLine(runs, w, runs.maxOf { measure.ascent(it.scale) }, runs.maxOf { measure.descent(it.scale) })
            }
            val boxW = laid.maxOf { it.width }
            val boxH = laid.sumOf { (it.ascent + it.descent).toDouble() }.toFloat()
            if (boxW > widthPx * 0.9f || boxH > graphHeight * 0.6f) continue

            // Try directly above the shower's peak bar first (centered, then slight horizontal nudges
            // to clear a taller neighbor bar), then step upward to graphTop if needed.
            val minCx = boxW / 2f + 2f * pxPerDp
            val maxCx = (widthPx - boxW / 2f - 2f * pxPerDp).coerceAtLeast(minCx)
            val baseCx = centerX.coerceIn(minCx, maxCx)
            val candidateCxs = listOf(
                baseCx,
                (baseCx + boxW * 0.35f).coerceIn(minCx, maxCx),
                (baseCx - boxW * 0.35f).coerceIn(minCx, maxCx),
            ).distinct()
            val preferredTop = (barTopY - gapAboveBarPx - boxH).coerceIn(graphTop, (graphBottom - boxH).coerceAtLeast(graphTop))
            val candidateTops = buildList {
                add(preferredTop)
                val step = (boxH * 0.55f).coerceAtLeast(8f * pxPerDp)
                var y = preferredTop - step
                while (y >= graphTop) {
                    add(y)
                    y -= step
                }
                if (graphTop !in this) add(graphTop)
            }

            var chosen: Pair<Float, Float>? = null
            outer@ for (top in candidateTops) {
                for (cx in candidateCxs) {
                    val candidate = GraphRect(cx - boxW / 2f, top, cx + boxW / 2f, top + boxH)
                    if (collisions.none { it.intersects(candidate) }) {
                        chosen = cx to top
                        break@outer
                    }
                }
            }
            val (chosenCx, chosenTop) = chosen ?: continue

            val box = GraphRect(chosenCx - boxW / 2f, chosenTop, chosenCx + boxW / 2f, chosenTop + boxH)
            collisions += box.inflate(padPx)

            var yCursor = box.top
            val placedRuns = laid.flatMap { l ->
                val baseline = yCursor + l.ascent
                var xCursor = chosenCx - l.width / 2f
                yCursor += l.ascent + l.descent
                l.runs.map { run ->
                    PlacedRun(run, xCursor, baseline).also { xCursor += measure.width(run.text, run.scale) + wordGap }
                }
            }
            placed += PlacedCallout(shower, box, placedRuns)
        }
        return placed.sortedBy { it.shower.startMs }
    }

    private fun buildSummaryLine(shower: ObservedRainTimeline.ShowerSpan): List<Run> {
        val runs = mutableListOf<Run>()
        runs += Run(
            text = shower.peakTier.shortLabel,
            scale = SUMMARY_LINE_SCALE,
            role = Role.INTENSITY,
            argb = shower.peakTier.argb,
        )
        val gaugeMm = shower.stationSummary?.gaugeMm
        val wx = shower.stationSummary?.wxCode
        if (gaugeMm != null && gaugeMm > 0f) {
            runs += Run(
                text = "· ${DailyRainLabels.formatObservedPrecipAmount(gaugeMm)}",
                scale = SUMMARY_LINE_SCALE,
                role = Role.STATION_AMOUNT,
                argb = RainIntensityScale.COLOR_STATION_RAIL_ARGB,
            )
        } else if (wx != null) {
            runs += Run(
                text = "· $wx",
                scale = SUMMARY_LINE_SCALE,
                role = Role.STATION_AMOUNT,
                argb = RainIntensityScale.COLOR_STATION_RAIL_ARGB,
            )
        }
        return runs
    }
}
