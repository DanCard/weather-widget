package com.weatherwidget.shared.graph

import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.shared.radar.RadarRain
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The hourly rain graph's radar marks (plans/261130-hourly-radar-drops-and-detail.md), replaying
 * 2026-11-30's frames at the site: 6:34 blue, 6:54 green, 7:04–7:23 blue-teal, 8:53 green.
 */
@Category(ShortDuration::class)
class RadarMarksTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val day = LocalDateTime.of(2026, 11, 30, 0, 0)
    private fun ms(h: Int, m: Int) = day.withHour(h).withMinute(m).atZone(zone).toInstant().toEpochMilli()
    private fun frame(h: Int, m: Int, r: Int, g: Int, b: Int, station: Boolean = false) =
        RadarFrameRow(37.417, -122.089, ms(h, m), r, g, b, 255, stationRain = station, fetchedAt = 0L)

    private val morning = listOf(
        frame(6, 34, 70, 102, 164),
        frame(6, 54, 83, 210, 167),
        frame(7, 4, 94, 173, 207),
        frame(7, 13, 83, 106, 164),
        frame(7, 23, 91, 165, 202),
        frame(8, 53, 55, 214, 105),
    )

    /** Hours 6–9, as the graph builds them: radar per hour with its frames. */
    private fun hours() = (6..9).map { h ->
        val t = day.withHour(h)
        RainPeriodSelection.RainHour(t, radar = RadarRain.hourly(morning, zone)[t], label = "${h}a")
    }

    @Test
    fun `each frame is marked in its own slot, coloured by strength`() {
        val marks = RadarTicks.build(hours(), { it * 60f }, 60f, pxPerDp = 1f, zone = zone)
        println("RadarMarksTest marks=${marks.map { "${it.left}-${it.right} ${it.kind} ${it.shape} ${"%08X".format(it.argb)}" }}")
        assertEquals(6, marks.size)
        // 6:34 in hour 0 (x 0..60): slot starts at 34 px, 10 px wide.
        assertEquals(34f, marks[0].left, 0.01f)
        assertEquals(44f, marks[0].right, 0.01f)
        // 8:53 in hour 2 (x 120..180): its slot runs past the hour's end, so the drop keeps its width.
        assertEquals(173f, marks[5].left, 0.01f)
        assertEquals(183f, marks[5].right, 0.01f)
        assertEquals(
            listOf(RadarRain.Kind.LIGHT_ECHO, RadarRain.Kind.RAIN, RadarRain.Kind.LIGHT_ECHO, RadarRain.Kind.LIGHT_ECHO, RadarRain.Kind.LIGHT_ECHO, RadarRain.Kind.RAIN),
            marks.map { it.kind },
        )
        assertEquals(RadarRain.tickArgb(RadarRain.Kind.RAIN), marks[1].argb)
        assertTrue(marks.all { it.shape == RadarTicks.Shape.DROP })
        assertEquals(RadarTicks.DROP_RAIN_DP, marks[1].heightDp)
        assertEquals(RadarTicks.DROP_LIGHT_DP, marks[0].heightDp)
    }

    @Test
    fun `narrow slots draw ticks, heavy echoes yellow and tallest`() {
        // 12 px per hour = 2 px per slot, under DROP_MIN_SLOT_DP at 1 px/dp.
        val narrow = RadarTicks.build(hours(), { it * 12f }, 12f, pxPerDp = 1f, zone = zone)
        assertTrue(narrow.all { it.shape == RadarTicks.Shape.TICK })
        assertEquals(RadarTicks.SOLID_HEIGHT_DP, narrow[1].heightDp)
        assertEquals(RadarTicks.THIN_HEIGHT_DP, narrow[0].heightDp)
        // The same 12 px hour at 0.5 px/dp is 4 dp per slot: drops.
        assertTrue(RadarTicks.build(hours(), { it * 12f }, 12f, pxPerDp = 0.5f, zone = zone).all { it.shape == RadarTicks.Shape.DROP })
        // A phone's 18 h view, ≈3 dp slots: skinny drops, full height, at most 1.4 slots wide.
        val phone = RadarTicks.build(hours(), { it * 18f }, 18f, pxPerDp = 1f, zone = zone)
        assertTrue(phone.all { it.shape == RadarTicks.Shape.DROP })
        val rain = phone[1]
        assertEquals(RadarTicks.DROP_RAIN_DP, rain.heightDp)
        assertEquals(3f * RadarTicks.DROP_MAX_SLOT_FRACTION, RadarTicks.dropWidthPx(rain, rain.heightDp), 0.01f)
        // Desktop's default 18 h view on 2026-11-30: 14 px slots at 2.5 px/dp (5.6 dp) draw drops.
        assertTrue(RadarTicks.build(hours(), { it * 84f }, 84f, pxPerDp = 2.5f, zone = zone).all { it.shape == RadarTicks.Shape.DROP })

        // Red is heavy; yellow is raining since plans/261203-radar-gradient-drop-count.md.
        val heavy = frame(7, 0, 230, 0, 0)
        val t = day.withHour(7)
        val marks = RadarTicks.build(listOf(RainPeriodSelection.RainHour(t, radar = RadarRain.hourly(listOf(heavy), zone)[t])), { 0f }, 60f, zone = zone)
        assertEquals(RadarRain.HEAVY_ARGB, marks.single().argb)
        assertEquals(RadarTicks.DROP_HEAVY_DP, marks.single().heightDp)
    }

    @Test
    fun `the drop outline is point up, round end on the bottom, within its box`() {
        val pts = RadarDrop.outline(cx = 50f, bottom = 100f, width = 6f, height = 9f)
        val xs = pts.map { it.first }
        val ys = pts.map { it.second }
        println("RadarMarksTest drop x=${xs.min()}..${xs.max()} y=${ys.min()}..${ys.max()}")
        assertEquals(91f, ys.min(), 0.01f) // apex at the top
        assertEquals(100f, ys.max(), 0.01f) // resting on the bottom edge
        assertEquals(50f, pts.first().first, 0.01f) // apex centred
        assertTrue(xs.max() - xs.min() <= 6.01f)
        assertTrue(xs.max() - xs.min() >= 5.5f)
        // Widest below the middle: a drop, not a diamond.
        val widest = pts.maxBy { it.first }
        assertTrue(widest.second > 95.5f)
    }

    @Test
    fun `the label and the detail say when radar saw rain`() {
        assertEquals("6:34–7:23a", RadarRain.spanText(ms(6, 34), ms(7, 23), zone))
        assertEquals("11:54a–12:13p", RadarRain.spanText(ms(11, 54), ms(12, 13), zone))
        assertEquals("8:53a", RadarRain.spanText(ms(8, 53), ms(8, 53), zone))
        val detail = RadarRain.detailText(morning, zone)
        println("RadarMarksTest detail=$detail")
        assertEquals("Radar 6:34a echo · 6:54a rain · 7:04–7:23a echo · 8:53a rain", detail)
        assertEquals(listOf(5, 1), RadarRain.stretches(morning).map { it.size })
    }
}
