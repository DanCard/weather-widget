package com.weatherwidget.shared.graph

import com.weatherwidget.shared.radar.RadarRain
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime

/**
 * One block per day/night window (plans/261129-rain-graph-grouped-window-labels.md). Fixture: the
 * emulator's 2026-11-29 evening — Pred .13 / Act .11 by day, Pred .02 / Act .02 by night.
 */
@Category(ShortDuration::class)
class RainWindowLabelsTest {
    private val inch = 25.4f

    private fun hour(h: Int, pred: Float?, act: Float?, radar: RadarRain.Summary? = null) = RainPeriodSelection.RainHour(
        dateTime = LocalDateTime.of(2026, 11, 29, 0, 0).plusHours(h.toLong()),
        precipAmountMm = pred, actualPrecipAmountMm = act, radar = radar,
    )

    /** 12p–6a next day; now is 9pm (actuals null from 21:00). */
    private val hours = (12..30).map { h ->
        hour(
            h,
            pred = when (h) { 17 -> 0.13f * inch; 21 -> 0.02f * inch; else -> 0f },
            act = when { h >= 21 -> null; h == 19 -> 0.11f * inch; h == 20 -> 0.02f * inch; else -> 0f },
        )
    }

    private fun lines(block: RainWindowLabels.Block) = block.lines.map { line -> line.runs.joinToString(" ") { it.text } }

    @Test
    fun `each window is one block - heading, then Pred, then Act`() {
        val periods = RainPeriodSelection.selectPeriods(hours, RainPeriodSelection.Mode.DAY_NIGHT, 10f)
        val blocks = RainWindowLabels.blocks(hours, periods)
        println("RainWindowLabelsTest blocks=${blocks.map(::lines)}")
        assertEquals(
            listOf(
                listOf("8a–8p", "Pred .13in", "Act .11in"),
                listOf("8p–8a", "Pred .02in", "Act .02in"),
            ),
            blocks.map(::lines),
        )
        assertEquals(listOf(RainWindowLabels.SMALL_SCALE, 1f), blocks[0].lines[1].runs.map { it.scale })
        assertEquals(RainWindowLabels.Role.ACT, blocks[0].lines[2].runs[1].role)
    }

    @Test
    fun `a future night has no Act line, and radar joins its window's block`() {
        val radarDay = hours.map {
            if (it.dateTime.hour == 15) it.copy(radar = RadarRain.Summary(RadarRain.Kind.SPRINKLES, 30)) else it
        }.map { if (it.dateTime.hour in 19..20) it.copy(actualPrecipAmountMm = 0f) else it }
        val blocks = RainWindowLabels.blocks(radarDay, RainPeriodSelection.selectPeriods(radarDay, RainPeriodSelection.Mode.DAY_NIGHT, 10f))
        println("RainWindowLabelsTest radar blocks=${blocks.map(::lines)}")
        assertEquals(listOf("8a–8p", "Pred .13in", "Act 0 · radar sprinkles"), lines(blocks[0]))
        assertEquals(listOf("8p–8a", "Pred .02in"), lines(blocks[1]))
    }

    @Test
    fun `placement stacks the lines, centres them, and keeps blocks apart`() {
        val periods = RainPeriodSelection.selectPeriods(hours, RainPeriodSelection.Mode.DAY_NIGHT, 50f)
        val measure = object : RainWindowLabels.Measure {
            override fun width(text: String, scale: Float) = text.length * 6f * scale
            override fun ascent(scale: Float) = 10f * scale
            override fun descent(scale: Float) = 3f * scale
        }
        val placed = RainWindowLabels.place(
            RainWindowLabels.blocks(hours, periods), measure, widthPx = 900f, graphTop = 0f, graphBottom = 400f,
            graphHeight = 400f, initialCollisions = emptyList(), curvePoints = emptyList(), paddingPx = 4f,
        )
        println("RainWindowLabelsTest placed=${placed.map { "${it.text} ${it.bounds}" }}")
        assertEquals(2, placed.size)
        val day = placed[0]
        // Heading (13×0.7) + two full-size lines (13 each).
        assertEquals(13f * 0.7f + 26f, day.bounds.bottom - day.bounds.top, 0.01f)
        val baselines = day.runs.map { it.baseline }.distinct()
        assertEquals(3, baselines.size)
        assertTrue(baselines.zipWithNext().all { (a, b) -> b > a })
        // "Pred" then its amount on one baseline, left to right.
        val pred = day.runs.filter { it.run.role == RainWindowLabels.Role.PRED }
        assertTrue(pred[1].x > pred[0].x)
        assertTrue(!placed[0].bounds.intersects(placed[1].bounds))
    }

    @Test
    fun `DAY_NIGHT heading style labels windows Day and Night`() {
        val periods = RainPeriodSelection.selectPeriods(hours, RainPeriodSelection.Mode.DAY_NIGHT, 10f)
        val blocks = RainWindowLabels.blocks(hours, periods, RainWindowLabels.HeadingStyle.DAY_NIGHT)
        println("RainWindowLabelsTest day/night blocks=${blocks.map(::lines)}")
        assertEquals(
            listOf(
                listOf("Day", "Pred .13in", "Act .11in"),
                listOf("Night", "Pred .02in", "Act .02in"),
            ),
            blocks.map(::lines),
        )
    }

    @Test
    fun `headingStyleAt alternates every 3 minutes and LocalDateTime matches epoch ms`() {
        val step = RainWindowLabels.HEADING_ALTERNATE_MS
        assertEquals(RainWindowLabels.HeadingStyle.HOURS, RainWindowLabels.headingStyleAt(0L))
        assertEquals(RainWindowLabels.HeadingStyle.HOURS, RainWindowLabels.headingStyleAt(step - 1L))
        assertEquals(RainWindowLabels.HeadingStyle.DAY_NIGHT, RainWindowLabels.headingStyleAt(step))
        assertEquals(RainWindowLabels.HeadingStyle.DAY_NIGHT, RainWindowLabels.headingStyleAt(2L * step - 1L))
        assertEquals(RainWindowLabels.HeadingStyle.HOURS, RainWindowLabels.headingStyleAt(2L * step))

        val zone = java.time.ZoneOffset.UTC
        val t0 = LocalDateTime.of(2026, 11, 29, 21, 0)
        val t3 = t0.plusMinutes(3)
        val t6 = t0.plusMinutes(6)
        assertEquals(RainWindowLabels.HeadingStyle.HOURS, RainWindowLabels.headingStyleAt(t0, zone))
        assertEquals(RainWindowLabels.HeadingStyle.DAY_NIGHT, RainWindowLabels.headingStyleAt(t3, zone))
        assertEquals(RainWindowLabels.HeadingStyle.HOURS, RainWindowLabels.headingStyleAt(t6, zone))
    }
}
