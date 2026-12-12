package com.weatherwidget.shared.graph

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.experimental.categories.Category

/** plans/261212-all-sources-row-tap-switches-source.md: which source an "All sources" row tap selects. */
@Category(ShortDuration::class)
class DaySourceComparisonRowTapTest {
    private fun row(source: WeatherSource) = DaySourceComparison.Row(
        source = source, high = null, low = null, dayRainPercent = null, nightRainPercent = null,
        dayPeakLabel = null, amountMm = null, noonCloudPercent = null, lastConfirmedAt = null,
    )

    private val visible = listOf("NWS", "OPEN_METEO", "SILURIAN")

    @Test
    fun `another visible source is the target, not the next in order`() {
        assertEquals(WeatherSource.SILURIAN,
            DaySourceComparison.rowTapTarget(row(WeatherSource.SILURIAN), viewedSourceId = "NWS", switchableIds = visible))
    }

    @Test
    fun `the viewed source's row is a no-op`() {
        assertNull(DaySourceComparison.rowTapTarget(row(WeatherSource.NWS), viewedSourceId = "NWS", switchableIds = visible))
    }

    @Test
    fun `a source outside the visible list is never switched to`() {
        assertNull(DaySourceComparison.rowTapTarget(row(WeatherSource.TOMORROW_IO), viewedSourceId = "NWS", switchableIds = visible))
    }
}
