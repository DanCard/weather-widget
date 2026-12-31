package com.weatherwidget.desktop

import com.weatherwidget.widget.ViewMode
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class DesktopViewingTriggersTest {
    private val base = DesktopConfig(
        lat = 37.4166,
        lon = -122.0889,
        label = "Mountain View",
        viewMode = ViewMode.DAILY,
        dateOffset = 0,
        hourlyOffset = 0,
        dailyExtraHistory = 1,
        zoomFactor = 0.5f,
        windowX = 100f,
        windowY = 100f,
        windowWidth = 800f,
        windowHeight = 600f,
        settings = DesktopSettings(weatherSource = "WEATHER_API"),
    )

    @Test
    fun `popup navigation, zoom, extra history, and view-mode changes count as viewing interactions`() {
        assertTrue(DesktopViewingTriggers.isViewingInteractionConfigChange(base, base.copy(dateOffset = -1), "popup"))
        assertTrue(DesktopViewingTriggers.isViewingInteractionConfigChange(base, base.copy(hourlyOffset = 4), "popup"))
        assertTrue(DesktopViewingTriggers.isViewingInteractionConfigChange(base, base.copy(dailyExtraHistory = 2), "popup"))
        assertTrue(DesktopViewingTriggers.isViewingInteractionConfigChange(base, base.copy(zoomFactor = 0.25f), "popup"))
        assertTrue(DesktopViewingTriggers.isViewingInteractionConfigChange(base, base.copy(viewMode = ViewMode.TEMPERATURE), "popup"))
    }

    @Test
    fun `source switches, location changes, window drags, and non-popup saves do not trigger viewing check`() {
        assertFalse(
            DesktopViewingTriggers.isViewingInteractionConfigChange(
                base,
                base.copy(settings = base.settings.copy(weatherSource = "OPEN_METEO")),
                "popup",
            ),
        )
        assertFalse(DesktopViewingTriggers.isViewingInteractionConfigChange(base, base.copy(lat = 33.6, lon = -111.9), "popup"))
        assertFalse(DesktopViewingTriggers.isViewingInteractionConfigChange(base, base.copy(windowX = 200f, windowWidth = 900f), "popup"))
        assertFalse(DesktopViewingTriggers.isViewingInteractionConfigChange(base, base.copy(dateOffset = -1), "settings"))
        assertFalse(DesktopViewingTriggers.isViewingInteractionConfigChange(null, base, "popup"))
        assertFalse(DesktopViewingTriggers.isViewingInteractionConfigChange(base, base, "popup"))
    }

    @Test
    fun `WakeViewingGate defers until post-wake data update and does not double-fire on fallback`() {
        val gate = WakeViewingGate()
        val wakeId = gate.onWake(popupVisible = true)
        assertNotNull(wakeId)

        assertTrue(gate.consumeOnDataUpdate(popupVisible = true))
        assertFalse("second data update must not re-fire", gate.consumeOnDataUpdate(popupVisible = true))
        assertFalse("fallback after data update must not double-fire", gate.consumeOnFallback(wakeId!!, popupVisible = true))
    }

    @Test
    fun `WakeViewingGate fires once on fallback when no data update arrives`() {
        val gate = WakeViewingGate()
        val wakeId = gate.onWake(popupVisible = true)!!

        assertTrue(gate.consumeOnFallback(wakeId, popupVisible = true))
        assertFalse(gate.consumeOnFallback(wakeId, popupVisible = true))
        assertFalse(gate.consumeOnDataUpdate(popupVisible = true))
    }

    @Test
    fun `WakeViewingGate ignores wake when hidden and cancels when popup closes before settle`() {
        val gate = WakeViewingGate()
        assertNull(gate.onWake(popupVisible = false))
        assertFalse(gate.consumeOnDataUpdate(popupVisible = true))

        val wakeId = gate.onWake(popupVisible = true)!!
        gate.onPopupHidden()
        assertFalse(gate.consumeOnDataUpdate(popupVisible = true))
        assertFalse(gate.consumeOnFallback(wakeId, popupVisible = true))
    }

    @Test
    fun `a newer wake supersedes an older fallback token`() {
        val gate = WakeViewingGate()
        val wake1 = gate.onWake(popupVisible = true)!!
        val wake2 = gate.onWake(popupVisible = true)!!

        assertFalse("superseded token must not consume newer wake", gate.consumeOnFallback(wake1, popupVisible = true))
        assertTrue(gate.consumeOnFallback(wake2, popupVisible = true))
    }
}
