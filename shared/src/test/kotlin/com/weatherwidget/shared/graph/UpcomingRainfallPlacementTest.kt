package com.weatherwidget.shared.graph

import com.weatherwidget.shared.graph.UpcomingRainfallPlacement.Slot
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate

@Category(ShortDuration::class)
class UpcomingRainfallPlacementTest {
    private val today = LocalDate.of(2026, 12, 28)
    private fun inches(v: Float) = v * 25.4f

    private fun day(offset: Long, medianIn: Float, maxIn: Float = medianIn) = UpcomingRainfall.DaySummary(
        date = today.plusDays(offset),
        medianMm = inches(medianIn),
        minMm = inches(medianIn),
        maxMm = inches(maxIn),
        coveringSources = 5,
        totalEnabledSources = 7,
        wetSources = if (medianIn >= 0.01f) 5 else 1,
        isWettest = false,
        barFraction = 0.5f,
        minBarFraction = 0.5f,
        maxBarFraction = 0.5f,
    )

    private fun summary(vararg days: UpcomingRainfall.DaySummary) =
        UpcomingRainfall.SummaryByPeriod(all = days.toList(), day = emptyList(), night = emptyList())

    @Test
    fun `four or more consensus rainy days or 1in total promote under All sources with rain evolution below`() {
        val fourLight = UpcomingRainfallPlacement.decide(
            summary(day(0, 0.05f), day(1, 0.05f), day(2, 0.05f), day(3, 0.05f)),
            today,
        )
        assertEquals(Slot.BELOW_ALL_SOURCES, fourLight.slot)
        assertTrue(fourLight.rainEvolutionBelowUpcoming)
        assertEquals(4, fourLight.wetDays)

        val singleHeavy = UpcomingRainfallPlacement.decide(summary(day(1, 1.05f)), today)
        assertEquals(Slot.BELOW_ALL_SOURCES, singleHeavy.slot)
        assertTrue(singleHeavy.rainEvolutionBelowUpcoming)
    }

    @Test
    fun `three consensus rainy days or 0_5in total place under High and Low with rain evolution below`() {
        val threeLight = UpcomingRainfallPlacement.decide(
            summary(day(0, 0.05f), day(1, 0.05f), day(2, 0.05f)),
            today,
        )
        assertEquals(Slot.BELOW_TEMP_EVOLUTION, threeLight.slot)
        assertTrue(threeLight.rainEvolutionBelowUpcoming)
        assertEquals(3, threeLight.wetDays)

        val twoModerate = UpcomingRainfallPlacement.decide(
            summary(day(1, 0.30f), day(2, 0.25f)),
            today,
        )
        assertEquals(Slot.BELOW_TEMP_EVOLUTION, twoModerate.slot)
        assertTrue(twoModerate.rainEvolutionBelowUpcoming)
    }

    @Test
    fun `two light rainy days place above Accuracy with rain evolution below`() {
        val twoLight = UpcomingRainfallPlacement.decide(
            summary(day(1, 0.10f), day(3, 0.12f)),
            today,
        )
        assertEquals(Slot.ABOVE_ACCURACY, twoLight.slot)
        assertTrue(twoLight.rainEvolutionBelowUpcoming)
        assertEquals(2, twoLight.wetDays)
    }

    @Test
    fun `one light rainy day or dry week places at bottom with rain evolution above`() {
        val oneLight = UpcomingRainfallPlacement.decide(summary(day(2, 0.10f)), today)
        assertEquals(Slot.AT_BOTTOM, oneLight.slot)
        assertFalse("Rain chance evolution sits ABOVE Upcoming rainfall at bottom", oneLight.rainEvolutionBelowUpcoming)
        assertEquals(1, oneLight.wetDays)

        val minorityOnly = UpcomingRainfallPlacement.decide(summary(day(1, 0.0f, maxIn = 0.20f)), today)
        assertEquals(Slot.AT_BOTTOM, minorityOnly.slot)
        assertFalse(minorityOnly.rainEvolutionBelowUpcoming)
        assertEquals(0, minorityOnly.wetDays)

        val dry = UpcomingRainfallPlacement.decide(UpcomingRainfall.SummaryByPeriod.EMPTY, today)
        assertEquals(Slot.AT_BOTTOM, dry.slot)
        assertFalse(dry.rainEvolutionBelowUpcoming)
    }

    @Test
    fun `rain beyond the 7-day horizon does not promote the slot`() {
        val farOutOnly = UpcomingRainfallPlacement.decide(
            summary(day(7, 0.80f), day(8, 0.80f), day(9, 0.80f), day(10, 0.80f)),
            today,
        )
        assertEquals(Slot.AT_BOTTOM, farOutOnly.slot)
        assertFalse(farOutOnly.rainEvolutionBelowUpcoming)
        assertEquals(0, farOutOnly.wetDays)
    }
}
