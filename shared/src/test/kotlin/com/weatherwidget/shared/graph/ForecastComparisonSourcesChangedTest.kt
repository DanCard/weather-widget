package com.weatherwidget.shared.graph

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.model.WeatherSource.GOOGLE_WEATHER
import com.weatherwidget.data.model.WeatherSource.NWS
import com.weatherwidget.data.model.WeatherSource.OPEN_METEO
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/** Forecast Comparison follows a Settings add/remove/reorder of sources (both platforms). */
@Category(ShortDuration::class)
class ForecastComparisonSourcesChangedTest {
    private val loaded = listOf(NWS, OPEN_METEO, GOOGLE_WEATHER)

    @Test
    fun `no load yet never counts as a change - the screen runs its own first load`() {
        assertFalse(ForecastComparisonViewLogic.sourcesChangedSinceLoad(null, loaded))
    }

    @Test
    fun `same list is no change, add remove and reorder are`() {
        assertFalse(ForecastComparisonViewLogic.sourcesChangedSinceLoad(loaded, loaded.toList()))
        assertTrue("removed", ForecastComparisonViewLogic.sourcesChangedSinceLoad(loaded, listOf(NWS, OPEN_METEO)))
        assertTrue("added", ForecastComparisonViewLogic.sourcesChangedSinceLoad(listOf(NWS), loaded))
        assertTrue("reordered", ForecastComparisonViewLogic.sourcesChangedSinceLoad(loaded, loaded.reversed()))
    }

    @Test
    fun `viewed source stays while enabled, falls to the first enabled once removed`() {
        assertEquals(OPEN_METEO, ForecastComparisonViewLogic.sourceForList(OPEN_METEO, loaded))
        assertEquals(NWS, ForecastComparisonViewLogic.sourceForList(GOOGLE_WEATHER, listOf(NWS, OPEN_METEO)))
        assertEquals(OPEN_METEO, ForecastComparisonViewLogic.sourceForList(null, listOf(OPEN_METEO)))
        assertNull(ForecastComparisonViewLogic.sourceForList(NWS, emptyList<WeatherSource>()))
    }
}
