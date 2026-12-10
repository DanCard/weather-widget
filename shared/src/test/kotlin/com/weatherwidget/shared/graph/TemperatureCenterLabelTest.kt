package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime

@Category(ShortDuration::class)
class TemperatureCenterLabelTest {

    @Test
    fun `center label uses actual value when actual line covers temporal midpoint`() {
        val start = LocalDateTime.of(2026, 9, 7, 12, 0)
        val times = listOf(0L, 15L, 60L, 90L, 120L, 180L, 240L)
        val hours = times.mapIndexed { index, minutes ->
            HourData(
                dateTime = start.plusMinutes(minutes),
                temperature = 75f + index,
                label = start.plusMinutes(minutes).toLocalTime().toString(),
                isActual = true,
                actualTemperature = 70f + index / 10f,
            )
        }

        val candidates = candidates(hours, effectiveActualEndIndex = hours.lastIndex)
        val center = candidates.single { it.isCenter }

        assertEquals(start.plusHours(2), hours[center.index].dateTime)
        assertEquals(70.4f, center.labelTemps[center.index], 0.001f)
        assertFalse(center.forceForecastSeries)
    }

    @Test
    fun `center label falls back to forecast when actual line stops before midpoint`() {
        val start = LocalDateTime.of(2026, 9, 8, 12, 0)
        val hours = (0L..4L).map { offset ->
            HourData(
                dateTime = start.plusHours(offset),
                temperature = 80f + offset,
                label = "${offset + 12}",
                isActual = offset < 2,
                actualTemperature = if (offset < 2) 70f + offset else null,
            )
        }

        val candidates = candidates(hours, effectiveActualEndIndex = 1)
        val center = candidates.single { it.isCenter }

        assertEquals(2, center.index)
        assertEquals(82f, center.labelTemps[center.index], 0.001f)
        assertTrue(center.forceForecastSeries)
    }

    @Test
    fun `center label is sorted before extrema labels`() {
        val temps = listOf(70f, 80f, 75f)
        val candidates = mutableListOf(
            TempLabelCandidate(1, TemperatureRole.HIGH, temps, 80f, true),
            TempLabelCandidate(1, TemperatureRole.CENTER, temps, 80f, true, isCenter = true),
        )

        TemperatureLabelResolver.sortLabelCandidates(candidates)

        assertEquals(TemperatureRole.CENTER, candidates.first().role)
    }

    // Pixel 7 Pro 2026-10-01: 7a -> 1a window, 517 px wide, forecast peak 83 at 15:00 and the 16:00
    // midpoint 82. The center label was placed first above the peak and pushed the 83 below the curve.
    @Test
    fun `center label is skipped when the high is drawn one hour from the midpoint`() {
        val hours = forecastDay(peakHour = 15)

        val candidates = candidates(hours, effectiveActualEndIndex = -1, widthPx = 517)

        assertTrue(candidates.none { it.isCenter })
        val high = candidates.single { it.role == TemperatureRole.HIGH }
        assertEquals(15, hours[high.index].dateTime.hour)
    }

    @Test
    fun `center label is kept when the high is far from the midpoint`() {
        val hours = forecastDay(peakHour = 10)

        val candidates = candidates(hours, effectiveActualEndIndex = -1, widthPx = 517)

        val center = candidates.single { it.isCenter }
        assertEquals(16, hours[center.index].dateTime.hour)
    }

    // Desktop 2026-10-03 15:41: 05:00 -> 23:00 window, 1035 px wide (57.5 px/hour). The center
    // landed at 14:00 (~517 px) and drew the actual "86.2" 57 px left of the 15:00 NOW dot's "87.7".
    @Test
    fun `center label is skipped when the NOW dot label is drawn an hour from the midpoint`() {
        val hours = actualRisingToNow(nowHour = 15)

        val candidates = candidates(hours, effectiveActualEndIndex = 10, widthPx = 1035, fetchDotX = 575f, now = hours[10].dateTime, nowX = 575f)

        assertTrue(candidates.none { it.isCenter })
    }

    @Test
    fun `center label is kept when the NOW dot is far from the midpoint`() {
        val hours = actualRisingToNow(nowHour = 15)

        // Same window and data; dot at 08:00 (172.5 px) is ~345 px (33%) from the 14:00 center.
        val candidates = candidates(hours, effectiveActualEndIndex = 10, widthPx = 1035, fetchDotX = 172.5f, now = hours[10].dateTime, nowX = 575f)

        val center = candidates.single { it.isCenter }
        assertEquals(14, hours[center.index].dateTime.hour)
    }

    // The same desktop at 15:50: NOW 91 px from the 14:00 center (beyond the old 64 px budget) and
    // "86.2" still sat beside "88.1". "Near" is the middle half of the graph, not a pixel budget.
    @Test
    fun `center label is skipped anywhere NOW is in the middle half of the graph`() {
        val hours = actualRisingToNow(nowHour = 15)
        // 517.5 = the 14:00 center; 25% of 1035 = 258.75 px either side.
        for (dotX in listOf(608.5f, 517.5f + 258f, 517.5f - 258f)) {
            val candidates = candidates(hours, effectiveActualEndIndex = 10, widthPx = 1035, fetchDotX = dotX, now = hours[10].dateTime, nowX = 575f)
            assertTrue("dotX=$dotX", candidates.none { it.isCenter })
        }
        val outside = candidates(hours, effectiveActualEndIndex = 10, widthPx = 1035, fetchDotX = 517.5f + 260f, now = hours[10].dateTime, nowX = 575f)
        assertEquals(1, outside.count { it.isCenter })
    }

    /**
     * 05:00 -> 23:00. Actual rises monotonically to [nowHour] (an edge, never an extremum); the
     * forecast peaks at 20:00 (33% from the 14:00 center), outside the 25% NEAR_EXTREMUM zone.
     */
    private fun actualRisingToNow(nowHour: Int): List<HourData> {
        val start = LocalDateTime.of(2026, 10, 3, 5, 0)
        return (0L..18L).map { offset ->
            val time = start.plusHours(offset)
            val forecast = 92f - 3f * kotlin.math.abs(time.hour - 20)
            val isActual = time.hour <= nowHour
            HourData(
                dateTime = time,
                temperature = forecast,
                label = time.toLocalTime().toString(),
                isActual = isActual,
                actualTemperature = if (isActual) 59f + 2.8f * offset else null,
            )
        }
    }

    // Desktop 2026-12-10 00:38: Wed Dec 9 view (Tue 23:00 -> Wed 17:00, 18h, widthPx=1248).
    // ACTUAL_LOW 43.2 at 06:55 (548.9 px) and forecast LOW 42 at 07:00 (554.7 px) sat 75.1 px and
    // 69.3 px from the 08:00 midpoint (624.0 px). Both cleared the old 64 px constant, so an
    // unimportant 45.6 CENTER label printed right beside the overnight low.
    @Test
    fun `center label is skipped on wide desktop graph when actual low is 75 px from midpoint`() {
        val hours = dec09DesktopWindow()

        val candidates = candidates(hours, effectiveActualEndIndex = hours.lastIndex, widthPx = 1248)

        assertTrue("CENTER 45.6 must yield to nearby overnight low 43.2", candidates.none { it.isCenter })
        assertTrue(candidates.any { it.role == TemperatureRole.ACTUAL_LOW && it.labelTemps[it.index] in 43.1f..43.3f })
    }

    @Test
    fun `center label yields to extrema inside the middle half and survives outside it`() {
        // 20h window (00:00 -> 20:00), widthPx = 1000 (50 px/h). Midpoint = 10:00 (500 px).
        // Middle-half exclusion = +-25% = +-250 px (+-5h), so peaks at 06:00..14:00 suppress CENTER,
        // while peaks at 04:00 (30% away) and 16:00 (30% away) keep CENTER.
        for (peakHour in listOf(6, 8, 12, 14)) {
            val hours = singlePeakWindow(totalHours = 20, peakHour = peakHour)
            val candidates = candidates(hours, effectiveActualEndIndex = -1, widthPx = 1000)
            assertTrue("peakHour=$peakHour should suppress CENTER", candidates.none { it.isCenter })
        }
        for (peakHour in listOf(4, 16)) {
            val hours = singlePeakWindow(totalHours = 20, peakHour = peakHour)
            val candidates = candidates(hours, effectiveActualEndIndex = -1, widthPx = 1000)
            assertEquals("peakHour=$peakHour should keep CENTER", 1, candidates.count { it.isCenter })
        }
    }

    @Test
    fun `center label yields to a LOCAL extremum inside the middle half`() {
        // 3-day forecast-only window (00:00 day 1 -> 00:00 day 4, 72h), widthPx = 1200.
        // Global LOW is day 1 (06:00, 8%), global HIGH is day 3 (15:00, 87.5%) — both outside the
        // middle half. Day 2 has a LOCAL peak at 14:00 (38h = 52.8%, inside the middle half).
        val start = LocalDateTime.of(2026, 12, 10, 0, 0)
        val hours = (0L..72L).map { h ->
            val t = start.plusHours(h)
            val temp = when {
                h <= 6L -> 50f - 2f * h                         // dips to global LOW 38 at h=6
                h <= 14L -> 38f + 2f * (h - 6)                  // rises to 54 at h=14
                h <= 28L -> 54f - 0.5f * (h - 14)               // dips to 47 at h=28
                h <= 38L -> 47f + 1.1f * (h - 28)               // LOCAL peak 58 at h=38 (middle!)
                h <= 52L -> 58f - 1.0f * (h - 38)               // dips to 44 at h=52
                h <= 63L -> 44f + 3.0f * (h - 52)               // rises to global HIGH 77 at h=63
                else -> 77f - 1.5f * (h - 63)
            }
            HourData(dateTime = t, temperature = temp, label = t.toLocalTime().toString(), isActual = false)
        }

        val candidates = candidates(hours, effectiveActualEndIndex = -1, widthPx = 1200)

        assertTrue("Expected a LOCAL extremum in the middle half", candidates.any { it.role == TemperatureRole.LOCAL })
        assertTrue("CENTER must yield to a middle-half LOCAL extremum", candidates.none { it.isCenter })
    }

    // Integration test across TemperatureExtrema -> LabelCandidateCollector -> TemperatureLabelEngine:
    // reproduces the 2026-12-09 desktop 1248x935 render and checks final placed labels.
    @Test
    fun `full label engine omits center 45_6 beside overnight actual low 43_2 on desktop 1248 px window`() {
        val hours = dec09DesktopWindow()
        val widthPx = 1248
        val heightPx = 935
        val startEpoch = hours.first().dateTime.toEpochSecond(java.time.ZoneOffset.UTC)
        val spanSec = (hours.last().dateTime.toEpochSecond(java.time.ZoneOffset.UTC) - startEpoch).toFloat()
        fun xOf(h: HourData): Float = ((h.dateTime.toEpochSecond(java.time.ZoneOffset.UTC) - startEpoch) / spanSec) * widthPx
        fun tempToY(temp: Float): Float = 80f + (64f - temp) / (64f - 42f) * (762f - 80f)

        val forecastPoints = hours.map { xOf(it) to tempToY(it.temperature) }
        val actualPoints = hours.map { xOf(it) to tempToY(it.actualTemperature ?: it.temperature) }
        val desktopMetrics = object : LabelTextMetrics {
            override val ascent: Float = -61f
            override val descent: Float = 0f
            override fun width(text: String, isFuture: Boolean): Float = if (text.contains('.')) 109f else 71f
        }

        val placements = TemperatureLabelEngine.computePlacements(
            hours = hours,
            widthPx = widthPx,
            heightPx = heightPx,
            density = 2.5f,
            originalPoints = actualPoints,
            forecastPoints = forecastPoints,
            actualVisiblePoints = actualPoints,
            transitionX = null,
            fetchDotX = null,
            lastObservedTemp = null,
            observedAt = null,
            effectiveActualEndIndex = hours.lastIndex,
            fetchTime = null,
            numColumns = hours.size,
            tempToY = ::tempToY,
            metrics = desktopMetrics,
            useCelsius = false,
        )

        assertTrue("CENTER 45.6 must not be placed. placements=$placements", placements.none { it.role == TemperatureRole.CENTER })
        assertTrue("Overnight ACTUAL_LOW 43.2 must be placed. placements=$placements", placements.any { it.role == TemperatureRole.ACTUAL_LOW && it.text == "43.2°" })
        assertTrue("Forecast LOW 42 must be placed. placements=$placements", placements.any { it.role == TemperatureRole.LOW && it.text == "42°" })
        assertTrue("Afternoon ACTUAL_HIGH 62.6 must be placed. placements=$placements", placements.any { it.role == TemperatureRole.ACTUAL_HIGH && it.text == "62.6°" })
        assertTrue("Forecast HIGH 64 must be placed. placements=$placements", placements.any { it.role == TemperatureRole.HIGH && it.text == "64°" })
    }

    /**
     * Reproduces the 2026-12-08 23:00 -> 2026-12-09 17:00 (18h, 5-min actuals) desktop window:
     * forecast LOW 42 at 07:00 and HIGH 64 at 14:00; observed ACTUAL_LOW 43.2 at 06:55, rising
     * through 45.6 at the 08:00 midpoint to ACTUAL_HIGH 62.6 at 14:15.
     */
    private fun dec09DesktopWindow(): List<HourData> {
        val start = LocalDateTime.of(2026, 12, 8, 23, 0)
        val totalSteps = 18 * 12 // 5-minute steps across 18 hours
        return (0..totalSteps).map { step ->
            val time = start.plusMinutes(step * 5L)
            val hoursFromStart = step / 12f
            val forecast = when {
                hoursFromStart <= 8f -> 48f - (6f * hoursFromStart / 8f)                  // 48 -> 42 at 07:00 (h=8)
                hoursFromStart <= 15f -> 42f + (22f * (hoursFromStart - 8f) / 7f)         // 42 -> 64 at 14:00 (h=15)
                else -> 64f - (4f * (hoursFromStart - 15f) / 3f)                          // 64 -> 60 at 17:00 (h=18)
            }
            val actual = when {
                step < 95 -> 46.5f - 0.01f * step                                         // gently cools overnight
                step == 95 -> 43.22f                                                      // 06:55 ACTUAL_LOW
                step <= 108 -> 43.22f + (45.60f - 43.22f) * (step - 95) / 13f             // 08:00 midpoint = 45.60
                step <= 183 -> 45.60f + (62.58f - 45.60f) * (step - 108) / 75f            // 14:15 ACTUAL_HIGH = 62.58
                else -> 62.58f - 0.1f * (step - 183)                                      // cools into 17:00
            }
            HourData(
                dateTime = time,
                temperature = forecast,
                label = time.toLocalTime().toString(),
                isActual = true,
                actualTemperature = actual,
            )
        }
    }

    private fun singlePeakWindow(totalHours: Int, peakHour: Int): List<HourData> {
        val start = LocalDateTime.of(2026, 12, 10, 0, 0)
        return (0..totalHours).map { h ->
            val t = start.plusHours(h.toLong())
            val dist = kotlin.math.abs(h - peakHour)
            val temp = 80f - 2f * dist
            HourData(dateTime = t, temperature = temp, label = t.toLocalTime().toString(), isActual = false)
        }
    }

    /** Hourly forecast 07:00 -> 01:00 next day peaking at [peakHour], lowest at 07:00. */
    private fun forecastDay(peakHour: Int): List<HourData> {
        val start = LocalDateTime.of(2026, 10, 1, 7, 0)
        return (0L..18L).map { offset ->
            val time = start.plusHours(offset)
            val hoursFromPeak = kotlin.math.abs((time.hour.takeIf { it >= 7 } ?: (time.hour + 24)) - peakHour)
            val temp = if (time.hour < peakHour && time.hour >= 7) 58f + 25f * offset / (peakHour - 7) else 83f - 2f * hoursFromPeak
            HourData(
                dateTime = time,
                temperature = if (offset == 0L) 58f else temp.coerceAtLeast(60f),
                label = time.toLocalTime().toString(),
                isActual = false,
            )
        }
    }

    private fun candidates(
        hours: List<HourData>,
        effectiveActualEndIndex: Int,
        widthPx: Int = 800,
        fetchDotX: Float? = null,
        // Production passes the fetch time and NOW's x; with them today is an incomplete day and the
        // actual line's right edge (NOW) is not an extremum, as in the 2026-10-03 desktop render.
        now: LocalDateTime? = null,
        nowX: Float? = null,
    ): List<TempLabelCandidate> {
        val extrema = TemperatureLabelResolver.computeExtremaIndices(
            hours = hours,
            transitionX = nowX,
            effectiveActualEndIndex = effectiveActualEndIndex,
            fetchTime = now,
            useCelsius = false,
        )
        return TemperatureLabelResolver.collectLabelCandidates(
            hours = hours,
            extrema = extrema,
            effectiveActualEndIndex = effectiveActualEndIndex,
            transitionX = nowX,
            observedAt = null,
            numColumns = 5,
            widthPx = widthPx,
            fetchDotX = fetchDotX,
            useCelsius = false,
        )
    }
}
