package com.weatherwidget.shared.graph

import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.shared.util.HourLabelFormatter
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The rain graph's day/night labels as one block per window, both platforms
 * (plans/261129-rain-graph-grouped-window-labels.md):
 *
 * ```
 *   8a–8p (or Day) heading, small — alternates every 3 min
 *  Pred .13in      "Pred" small, amount full size
 *  Act  .11in      "Act" small, amount full size
 *  radar sprinkles radar no gauge measured
 * ```
 *
 * Built from [RainPeriodSelection.selectPeriods]' three series in [RainPeriodSelection.Mode.DAY_NIGHT],
 * grouped by the day (8a–8p) or night (8p–8a) run each period sits in. Lines with nothing to show are
 * left out. Placed as one box by [RainAmountLabelPlacer.placeBox]; the platforms measure and draw runs.
 */
object RainWindowLabels {
    /** Heading and the words "Pred"/"Act", relative to the amount size. */
    const val SMALL_SCALE = 0.7f

    /** The radar note: smaller than an amount, as it is no measurement. */
    const val RADAR_SCALE = 0.85f

    /** Alternation period for [headingStyleAt]: 3 min (coprime to Android's 2-min charger UI tick). */
    const val HEADING_ALTERNATE_MS = 3L * 60_000L

    /** Gap between a run's word and its amount, in px per amount-size px of text height. */
    private const val WORD_GAP_EM = 0.25f

    /** Whether the window heading shows hours ("8a–8p" / "8p–8a") or "Day" / "Night". */
    enum class HeadingStyle { HOURS, DAY_NIGHT }

    /** Alternates [HeadingStyle.HOURS] and [HeadingStyle.DAY_NIGHT] every [HEADING_ALTERNATE_MS]. */
    fun headingStyleAt(nowMs: Long): HeadingStyle =
        if (Math.floorDiv(nowMs, HEADING_ALTERNATE_MS) % 2L == 0L) HeadingStyle.HOURS else HeadingStyle.DAY_NIGHT

    /** Local-time overload for renderers holding a [LocalDateTime] instead of epoch ms. */
    fun headingStyleAt(time: LocalDateTime, zone: ZoneId = ZoneId.systemDefault()): HeadingStyle =
        headingStyleAt(time.atZone(zone).toInstant().toEpochMilli())

    /** What colour a run takes; each platform maps it to its paint. */
    enum class Role { HEADING, PRED, ACT, RADAR }

    data class Run(val text: String, val scale: Float, val role: Role)

    data class Line(val runs: List<Run>)

    data class Block(val isDay: Boolean, val lines: List<Line>, val anchorX: Float)

    /** Each window's block, in time order; windows with no Pred, Act or radar line are absent. */
    fun blocks(
        hours: List<RainPeriodSelection.RainHour>,
        periods: RainPeriodSelection.RainPeriods,
        headingStyle: HeadingStyle = HeadingStyle.HOURS,
    ): List<Block> {
        val runs = RainPeriodSelection.dayNightRuns(hours)
        fun runOf(period: RainPeriodSelection.RainPeriod) =
            runs.indexOfFirst { period.startIndex in it.startIndex..it.endIndex }
        val byRun = (periods.forecast.map { it to Role.PRED } + periods.actual.map { it to Role.ACT } + periods.radar.map { it to Role.RADAR })
            .groupBy { (period, _) -> runOf(period) }
            .filterKeys { it >= 0 }
        return byRun.toSortedMap().map { (runIndex, entries) ->
            val run = runs[runIndex]
            val lines = mutableListOf(Line(listOf(Run(heading(run.isDay, headingStyle), SMALL_SCALE, Role.HEADING))))
            entries.firstOrNull { it.second == Role.PRED }?.first?.let {
                lines += Line(listOf(Run("Pred", SMALL_SCALE, Role.PRED), Run(DailyRainLabels.formatPrecipAmount(it.totalAmountMm), 1f, Role.PRED)))
            }
            entries.firstOrNull { it.second == Role.ACT }?.first?.let {
                lines += Line(listOf(Run("Act", SMALL_SCALE, Role.ACT), Run(DailyRainLabels.formatObservedPrecipAmount(it.totalAmountMm), 1f, Role.ACT)))
            }
            entries.firstOrNull { it.second == Role.RADAR }?.first?.text?.let {
                lines += Line(listOf(Run(it, RADAR_SCALE, Role.RADAR)))
            }
            // With an Act line the block sits over the window's elapsed hours, where Act anchors, never
            // past NOW (plans/261118-actual-rain-label-anchor-elapsed-hours.md); else Pred's centre, else radar's.
            val anchor = listOf(Role.ACT, Role.PRED, Role.RADAR)
                .firstNotNullOfOrNull { role -> entries.firstOrNull { it.second == role }?.first?.anchorX }
                ?: run.centerX(0f)
            Block(run.isDay, lines, anchor)
        }
    }

    /** "8a–8p" / "8p–8a" (in the hourly footer's hour format) or "Day" / "Night". */
    fun heading(isDay: Boolean, style: HeadingStyle = HeadingStyle.HOURS): String = when (style) {
        HeadingStyle.HOURS -> {
            val day = HourLabelFormatter.hourLabel(DayNightHours.DAY_START_HOUR)
            val night = HourLabelFormatter.hourLabel(DayNightHours.DAY_END_HOUR)
            if (isDay) "$day–$night" else "$night–$day"
        }
        HeadingStyle.DAY_NIGHT -> if (isDay) "Day" else "Night"
    }

    /** One run where to draw it: left edge [x], [baseline]. */
    data class PlacedRun(val run: Run, val x: Float, val baseline: Float)

    data class PlacedBlock(val block: Block, val bounds: GraphRect, val runs: List<PlacedRun>) {
        val text: String get() = block.lines.joinToString(" / ") { line -> line.runs.joinToString(" ") { it.text } }
    }

    /** Text metrics at a scale of the amount size, from the platform's paint. */
    interface Measure {
        fun width(text: String, scale: Float): Float

        /** Distance from the line's top to its baseline. */
        fun ascent(scale: Float): Float

        /** Distance from the baseline to the line's bottom. */
        fun descent(scale: Float): Float
    }

    /**
     * Lays out and places [blocks] in order, each clear of [initialCollisions] and the blocks before
     * it ([RainAmountLabelPlacer.placeBox]). Lines are centred in their block; a line's runs sit side
     * by side on one baseline.
     */
    fun place(
        blocks: List<Block>,
        measure: Measure,
        widthPx: Float,
        graphTop: Float,
        graphBottom: Float,
        graphHeight: Float,
        initialCollisions: List<GraphRect>,
        curvePoints: List<Pair<Float, Float>>,
        paddingPx: Float,
    ): List<PlacedBlock> {
        val collisions = initialCollisions.toMutableList()
        val gap = (measure.ascent(1f) + measure.descent(1f)) * WORD_GAP_EM
        return blocks.mapNotNull { block ->
            data class Laid(val line: Line, val width: Float, val ascent: Float, val descent: Float)
            val laid = block.lines.map { line ->
                val width = line.runs.sumOf { measure.width(it.text, it.scale).toDouble() }.toFloat() + gap * (line.runs.size - 1)
                Laid(line, width, line.runs.maxOf { measure.ascent(it.scale) }, line.runs.maxOf { measure.descent(it.scale) })
            }
            val width = laid.maxOf { it.width }
            val height = laid.sumOf { (it.ascent + it.descent).toDouble() }.toFloat()
            val box = RainAmountLabelPlacer.placeBox(
                width, -height / 2f, height / 2f, listOf(block.anchorX), widthPx, graphTop, graphBottom, graphHeight,
                collisions, curvePoints, paddingPx,
            ) ?: return@mapNotNull null
            collisions += box.bounds.inflate(paddingPx)
            var top = box.bounds.top
            val placedRuns = laid.flatMap { l ->
                val baseline = top + l.ascent
                var x = box.x - l.width / 2f
                top += l.ascent + l.descent
                l.line.runs.map { run ->
                    PlacedRun(run, x, baseline).also { x += measure.width(run.text, run.scale) + gap }
                }
            }
            PlacedBlock(block, box.bounds, placedRuns)
        }
    }
}
