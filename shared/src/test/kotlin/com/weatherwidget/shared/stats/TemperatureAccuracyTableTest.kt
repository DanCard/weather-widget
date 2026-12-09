package com.weatherwidget.shared.stats

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class TemperatureAccuracyTableTest {

    private fun stats(
        source: WeatherSource,
        avgHigh: Double,
        avgLow: Double,
        highBias: Double,
        lowBias: Double,
        within3: Double,
        days: Int,
    ) = AccuracyPure.AccuracyStatistics(
        source = source.displayName,
        avgHighError = avgHigh,
        avgLowError = avgLow,
        highBias = highBias,
        lowBias = lowBias,
        avgError = (avgHigh + avgLow) / 2.0,
        maxError = maxOf(avgHigh, avgLow),
        percentWithin3Degrees = within3,
        accuracyScore = 4.5,
        totalForecasts = days,
        periodDays = 30,
    )

    @Test
    fun `cells format F and C errors, flip bias sign to forecast minus actual, and dash missing rows`() {
        // Stored bias = actual - forecast:
        //   highBias = -0.4 (forecast ran 0.4° warm) -> displayed "+0.4°"
        //   lowBias  = +1.8 (forecast ran 1.8° cool) -> displayed "−1.8°"
        val nwsRow = TemperatureAccuracyTable.Row(
            WeatherSource.NWS,
            stats(WeatherSource.NWS, avgHigh = 1.8, avgLow = 1.8, highBias = -0.4, lowBias = 1.8, within3 = 75.0, days = 28),
        )
        val emptyRow = TemperatureAccuracyTable.Row(WeatherSource.OPEN_METEO, null)

        assertTrue(TemperatureAccuracyTable.hasAnyData(listOf(nwsRow, emptyRow)))
        assertFalse(TemperatureAccuracyTable.hasAnyData(listOf(emptyRow)))

        val fCells = TemperatureAccuracyTable.cells(nwsRow, useCelsius = false)
        assertEquals(listOf("NWS", "1.8°", "+0.4°", "1.8°", "−1.8°", "75%", "28"), fCells.values())

        val cCells = TemperatureAccuracyTable.cells(nwsRow, useCelsius = true)
        assertEquals(listOf("NWS", "1.0°", "+0.2°", "1.0°", "−1.0°", "75%", "28"), cCells.values())

        val emptyCells = TemperatureAccuracyTable.cells(emptyRow, useCelsius = false)
        assertEquals(listOf("Meteo", "—", "—", "—", "—", "—", "—"), emptyCells.values())
    }

    @Test
    fun `withinLimitHeader and cutoffTimeLabels reflect units and clock format`() {
        assertEquals("≤3°", TemperatureAccuracyTable.withinLimitHeader(useCelsius = false))
        assertEquals("≤1.7°", TemperatureAccuracyTable.withinLimitHeader(useCelsius = true))
        assertEquals("9am" to "12am", TemperatureAccuracyTable.cutoffTimeLabels(use24HourClock = false))
        assertEquals(
            "09:00" to "00:00",
            TemperatureAccuracyTable.cutoffTimeLabels(use24HourClock = true, locale = java.util.Locale.UK),
        )
    }

    @Test
    fun `layout sums to tableWidth and places High and Low group bounds over their pairs`() {
        val headers = listOf("Source", "±Err", "Bias", "±Err", "Bias", "≤3°", "Days")
        val cells = listOf(
            TemperatureAccuracyTable.Cells("Google", "1.2°", "−0.8°", "1.6°", "+0.9°", "79%", "29"),
            TemperatureAccuracyTable.Cells("NWS", "1.8°", "+0.4°", "1.7°", "−0.3°", "75%", "28"),
        )
        // Fixed 10f per character so widths are deterministic.
        val layout = TemperatureAccuracyTable.layout(
            tableWidth = 400f,
            headers = headers,
            cells = cells,
            measure = { text, _ -> text.length * 10f },
        )

        assertEquals(7, layout.widths.size)
        assertEquals(400f, layout.widths.sum(), 0.01f)

        val (highStart, highWidth) = layout.highGroupBounds()
        val (lowStart, lowWidth) = layout.lowGroupBounds()
        // High group starts after Source + leading gap before HIGH_ERR.
        assertTrue(highStart > layout.widths[0])
        assertTrue(highWidth > 0f)
        // Low group starts after High group ends.
        assertTrue(lowStart > highStart + highWidth)
        assertTrue(lowWidth > 0f)
    }

    @Test
    fun `layout shrinks proportionally when tableWidth is narrower than content`() {
        val headers = listOf("Source", "±Err", "Bias", "±Err", "Bias", "≤3°", "Days")
        val cells = listOf(
            TemperatureAccuracyTable.Cells("Silurian", "2.3°", "−1.8°", "2.4°", "+2.2°", "100%", "29"),
        )
        val layout = TemperatureAccuracyTable.layout(
            tableWidth = 200f,
            headers = headers,
            cells = cells,
            measure = { text, _ -> text.length * 10f },
        )

        assertEquals(200f, layout.widths.sum(), 0.01f)
        assertTrue(layout.widths.all { it > 0f })
    }
}
