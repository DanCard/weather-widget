package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * An observed-series label beside the NOW dot repeats the dot's own value label when the readings
 * are within [LabelGeometryResolver.FETCH_DOT_SAME_READING_DEGREES]. 2026-10-06 emulator: pink
 * ACTUAL_HIGH "84.5°" (15:55, 84.52) printed over the dot's "84.4°" — the old rule only dropped an
 * exact text match. See plans/261006-hourly-actual-extreme-label-redundant-with-now-dot.md.
 */
@Category(ShortDuration::class)
class FetchDotSameReadingSuppressionTest {

    private object Metrics : LabelTextMetrics {
        override val ascent = -10f
        override val descent = 2f
        override fun width(text: String, isFuture: Boolean) = text.length * 6f
    }

    // 10 samples, 30px apart; the peak is at idx 7 (x=210), the NOW dot at idx 8 (x=240) unless moved.
    private val xs = (0 until 10).map { it * 30f }

    private fun resolve(role: TemperatureRole, peak: Float, dotTemp: Float, dotX: Float = 220f): ResolvedLabelGeometry? {
        val temps = MutableList(10) { 70f + it }.also { it[7] = peak; it[8] = dotTemp }
        val points = xs.zip(temps.map { 300f - it })
        return LabelGeometryResolver.resolve(
            candidate = TempLabelCandidate(7, role, temps, peak, forceForecastSeries = false),
            originalPoints = points,
            forecastPoints = points,
            transitionX = 240f,
            widthPx = 400,
            density = 1f,
            fetchDotX = dotX,
            lastObservedTemp = dotTemp,
            tempToY = { 300f - it },
            metrics = Metrics,
            useCelsius = false,
        )
    }

    @Test
    fun `observed high a tenth above the NOW reading is dropped`() {
        assertNull(resolve(TemperatureRole.ACTUAL_HIGH, peak = 84.52f, dotTemp = 84.4f))
    }

    @Test
    fun `observed low within a degree of the NOW reading is dropped`() {
        assertNull(resolve(TemperatureRole.ACTUAL_LOW, peak = 60.8f, dotTemp = 61.5f))
    }

    @Test
    fun `observed high clearly above the NOW reading keeps its label`() {
        assertNotNull(resolve(TemperatureRole.ACTUAL_HIGH, peak = 86.0f, dotTemp = 84.4f))
    }

    @Test
    fun `observed high far from the dot keeps its label`() {
        assertNotNull(resolve(TemperatureRole.ACTUAL_HIGH, peak = 84.52f, dotTemp = 84.4f, dotX = 380f))
    }

    // 2026-10-07 desktop: ACTUAL_LOW "60.6°" at 05:55, the dot reading 60.9° at 07:10, ~118px apart.
    private fun resolveLowAt(temps: List<Float>, lowIdx: Int, dotIdx: Int): ResolvedLabelGeometry? {
        val xs = temps.indices.map { it * 8f }
        val points = xs.zip(temps.map { 300f - it })
        return LabelGeometryResolver.resolve(
            candidate = TempLabelCandidate(lowIdx, TemperatureRole.ACTUAL_LOW, temps, temps[lowIdx], forceForecastSeries = false),
            originalPoints = points,
            forecastPoints = points,
            transitionX = xs[dotIdx],
            widthPx = 2000,
            density = 1f,
            fetchDotX = xs[dotIdx],
            lastObservedTemp = temps[dotIdx],
            tempToY = { 300f - it },
            metrics = Metrics,
            useCelsius = false,
        )
    }

    @Test
    fun `observed low on a plateau running into the dot is dropped however far away`() {
        val temps = MutableList(160) { 66f - it * 0.04f }
        for (i in 130..145) temps[i] = 60.65f + (i - 130) * 0.017f // 60.65 → 60.9, flat into NOW
        for (i in 146..159) temps[i] = 61f + (i - 146) * 0.5f
        assertNull(resolveLowAt(temps, lowIdx = 130, dotIdx = 145))
    }

    @Test
    fun `observed low that recovered and came back keeps its label`() {
        val temps = MutableList(160) { 66f }
        temps[100] = 60.6f
        for (i in 101..144) temps[i] = 64f
        temps[145] = 60.9f
        assertNotNull(resolveLowAt(temps, lowIdx = 100, dotIdx = 145))
    }

    @Test
    fun `observed low rebounding half a degree into the dot keeps its label`() {
        // 2026-12-11 desktop: ACTUAL_LOW "45.8°" at 06:55, NOW dot "46.3°" at 07:55 (Δ0.48°F, ~68px).
        val temps = MutableList(160) { 51.8f }
        temps[130] = 45.85f
        for (i in 131..145) temps[i] = 45.85f + (i - 130) * (0.48f / 15f) // 45.85 → 46.33
        for (i in 146..159) temps[i] = 47f + (i - 146) * 0.5f
        assertNotNull(resolveLowAt(temps, lowIdx = 130, dotIdx = 145))
    }

    @Test
    fun `observed low more than a degree under the dot keeps its label`() {
        val temps = MutableList(160) { 66f }
        for (i in 130..145) temps[i] = 59.5f + (i - 130) * 0.09f
        assertNotNull(resolveLowAt(temps, lowIdx = 130, dotIdx = 145))
    }

    @Test
    fun `engine places morning actual low when it rebounds half a degree into NOW dot`() {
        // End-to-end through TemperatureLabelEngine (extrema + suppression + resolver + placer)
        // mirroring the 2026-12-11 desktop morning shape: 48.4° -> 51.8° -> 45.85° trough at 07:00
        // rebounding to a 46.33° NOW dot at 08:00, with forecast climbing to 55° later.
        val start = LocalDateTime.of(2026, 12, 10, 22, 0)
        val forecast = listOf(
            51.0f, 51.4f, 51.6f, 51.7f, 51.0f, 50.6f, 49.0f, 47.6f, 47.4f, 47.4f,
            47.4f, 49.0f, 50.6f, 52.9f, 54.4f, 55.0f, 55.0f, 55.0f,
        )
        val actual = listOf<Float?>(
            49.5f, 48.4f, 50.0f, 51.6f, 51.7f, 51.8f, 50.2f, 48.5f, 47.5f, 45.85f,
            46.33f, null, null, null, null, null, null, null,
        )
        val hours = forecast.indices.map { i ->
            val dt = start.plusHours(i.toLong())
            HourData(
                dateTime = dt,
                temperature = forecast[i],
                actualTemperature = actual[i],
                isActual = actual[i] != null,
                label = "${dt.hour}",
                showLabel = true,
            )
        }
        val widthPx = 1200
        val heightPx = 700
        val graphTop = 44f
        val graphHeight = 560f
        val minTemp = 44.5f
        val maxTemp = 56.5f
        fun tempToY(t: Float) = graphTop + graphHeight * (1f - (t - minTemp) / (maxTemp - minTemp))
        val xs = hours.indices.map { it.toFloat() / hours.lastIndex * widthPx }
        val originalPoints = hours.indices.map { i -> xs[i] to tempToY(actual[i] ?: forecast[i]) }
        val forecastPoints = hours.indices.map { i -> xs[i] to tempToY(forecast[i]) }
        val dotIdx = 10
        val fetchTime = hours[dotIdx].dateTime
        val observedAt = fetchTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

        val placements = TemperatureLabelEngine.computePlacements(
            hours = hours,
            widthPx = widthPx,
            heightPx = heightPx,
            density = 1f,
            originalPoints = originalPoints,
            forecastPoints = forecastPoints,
            actualVisiblePoints = originalPoints.take(dotIdx + 1),
            transitionX = xs[dotIdx],
            fetchDotX = xs[dotIdx],
            lastObservedTemp = actual[dotIdx],
            observedAt = observedAt,
            effectiveActualEndIndex = dotIdx,
            fetchTime = fetchTime,
            numColumns = hours.size,
            tempToY = ::tempToY,
            metrics = Metrics,
            drawnIconBounds = emptyList(),
            useCelsius = false,
        )

        val morningLow = placements.firstOrNull { it.role == TemperatureRole.ACTUAL_LOW && it.index == 9 }
        assertNotNull("Expected 45.8° morning ACTUAL_LOW to be placed; got $placements", morningLow)
        assertEquals("45.8°", morningLow!!.text)
        assertFalse("Morning ACTUAL_LOW should sit below its trough", morningLow.placedAbove)
        assertTrue("Morning ACTUAL_LOW must sit on the observed side of NOW", morningLow.x < xs[dotIdx])
    }

    @Test
    fun `forecast high beside the dot keeps the exact-text rule`() {
        // Different series: only an identical printed number duplicates the dot.
        assertNotNull(resolve(TemperatureRole.FORECAST_HIGH, peak = 84.52f, dotTemp = 84.4f))
        assertNull(resolve(TemperatureRole.FORECAST_HIGH, peak = 84.4f, dotTemp = 84.4f))
    }
}
