package com.weatherwidget.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.ForecastSnapshot
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.data.model.ResolvedView
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.widget.ViewMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * The Home key does what the header's home button does (user, 2026-11-29). The real [WidgetHeader]
 * registers its home action; each case clicks the button in one header and presses Home through the
 * window's real handler ([handlePopupKeyEvent]) in another, and both must reach the same config.
 */
@Category(LongDuration::class)
class DesktopHomeKeyTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private fun snapshot(): ForecastSnapshot {
        val zone = ZoneId.systemDefault()
        val hourStart = LocalDateTime.now().truncatedTo(ChronoUnit.HOURS)
        val hourly = (0..9).map { h ->
            HourlyForecast(
                dateTime = hourStart.plusHours(h.toLong()).atZone(zone).toInstant().toEpochMilli(),
                temperature = 64f,
                condition = "Cloudy",
                precipProbability = 40,
            )
        }
        return ForecastSnapshot(
            sourceId = "NWS",
            raw = RawFetch(
                daily = listOf(DailyForecast(LocalDate.now().toString(), 75f, 55f, "Cloudy", precipProbability = 40)),
                hourly = hourly,
            ),
            resolved = ResolvedView(currentTemp = 64f, currentCondition = "Cloudy", deltaFromYesterday = 2.2f),
        )
    }

    private val base = DesktopConfig(
        lat = 37.4220,
        lon = -122.0841,
        label = "Mountain View",
        settings = DesktopSettings(useCelsius = false, visibleSources = listOf("NWS", "OPEN_METEO"), weatherSource = "NWS"),
        viewMode = ViewMode.DAILY,
    )


    /** Renders the header for [start], then clicks home or presses Home; returns the config after and, for the key, whether it was consumed. */
    private fun run(start: DesktopConfig, todayInView: Boolean, useKey: Boolean): Pair<DesktopConfig, Boolean?> {
        var latest = start
        var handler: (() -> Unit)? = null
        var keyConsumed: Boolean? = null
        composeTestRule.setContent {
            var config by remember { mutableStateOf(start) }
            Box(Modifier.requiredWidth(800.dp)) {
                WidgetHeader(
                    config = config,
                    forecast = snapshot(),
                    resolvedCurrentTemp = 64f,
                    resolvedDeltaFromYesterday = 2.2f,
                    onUpdateConfig = { config = it; latest = it },
                    onOpenSettings = {},
                    onOpenCurrentObservations = {},
                    onUpdateLocation = {},
                    todayInView = todayInView,
                    homeDateOffset = 0,
                    onRegisterHomeKeyHandler = { handler = it },
                )
            }
        }
        composeTestRule.waitForIdle()
        if (useKey) {
            composeTestRule.runOnIdle {
                keyConsumed = handlePopupKeyEvent(Key.MoveHome, KeyEventType.KeyDown, latest, {}, { latest = it }, null, handler)
            }
        } else {
            val tag = if (start.viewMode.isHourly) "switch_to_daily" else "daily_home_button"
            composeTestRule.onNodeWithTag(tag, useUnmergedTree = true).performClick()
        }
        composeTestRule.waitForIdle()
        return latest to keyConsumed
    }

    private fun assertKeyMatchesButton(name: String, start: DesktopConfig, todayInView: Boolean) {
        val (byButton, _) = run(start, todayInView, useKey = false)
        val (byKey, consumed) = run(start, todayInView, useKey = true)
        println("DesktopHomeKeyTest $name start=${start.viewMode}/${start.displaySource}/off=${start.dateOffset} " +
            "button=${byButton.viewMode}/${byButton.displaySource}/off=${byButton.dateOffset} " +
            "key=${byKey.viewMode}/${byKey.displaySource}/off=${byKey.dateOffset} consumed=$consumed")
        assertNotEquals("$name: the button changes something", start, byButton)
        assertEquals("$name: key = button", byButton.viewMode, byKey.viewMode)
        assertEquals("$name: key = button", byButton.displaySource, byKey.displaySource)
        assertEquals("$name: key = button", byButton.dateOffset, byKey.dateOffset)
        assertEquals(true, consumed)
    }

    @Test
    fun `hourly view - home key returns to daily like the button`() =
        assertKeyMatchesButton("hourly", base.copy(viewMode = ViewMode.CLOUD_COVER), todayInView = true)

    @Test
    fun `daily panned away on the preferred source - home key recentres like the button`() =
        assertKeyMatchesButton("recentre", base.copy(dateOffset = 9), todayInView = false)

    @Test
    fun `daily on another source - home key resets the source like the button`() =
        assertKeyMatchesButton(
            "reset-source",
            base.copy(settings = base.settings.copy(weatherSource = "OPEN_METEO")),
            todayInView = true,
        )

    @Test
    fun `no home action - home key is not consumed`() {
        val (after, consumed) = run(base, todayInView = true, useKey = true)
        println("DesktopHomeKeyTest none consumed=$consumed")
        assertEquals(base, after)
        assertFalse(consumed!!)
    }
}
