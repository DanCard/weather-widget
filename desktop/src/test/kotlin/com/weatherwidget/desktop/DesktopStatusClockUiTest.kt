package com.weatherwidget.desktop

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.LongDuration
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime
import java.time.ZoneId

@Category(LongDuration::class)
class DesktopStatusClockUiTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `temperature graph unclips actuals and restores fetch dot when status clock syncs on wake`() {
        val zone = ZoneId.systemDefault()
        val preSleepMs = LocalDateTime.of(2026, 12, 15, 13, 36, 0).atZone(zone).toInstant().toEpochMilli()
        val obsLatestMs = LocalDateTime.of(2026, 12, 15, 13, 55, 0).atZone(zone).toInstant().toEpochMilli()
        val postWakeReloadMs = LocalDateTime.of(2026, 12, 15, 14, 8, 4).atZone(zone).toInstant().toEpochMilli()

        val statusClock = DesktopStatusClock(preSleepMs)
        val baseHour = LocalDateTime.of(2026, 12, 15, 10, 0)
        val hourly = (0..8).map { h ->
            HourlyForecast(
                dateTime = baseHour.plusHours(h.toLong()).atZone(zone).toInstant().toEpochMilli(),
                temperature = 52f + h,
                condition = "Partly Cloudy",
                source = WeatherSource.NWS.id,
            )
        }
        val obsStart = LocalDateTime.of(2026, 12, 15, 11, 0).atZone(zone).toInstant().toEpochMilli()
        val observations = generateSequence(obsStart) { it + 5 * 60_000L }
            .takeWhile { it <= obsLatestMs }
            .mapIndexed { i, ts ->
                ObservationReading(
                    stationId = "KNUQ",
                    stationName = "Moffett",
                    timestamp = ts,
                    temperature = 50f + i * 0.15f,
                    condition = "observed",
                    locationLat = 37.4166,
                    locationLon = -122.0889,
                    distanceKm = 3.8f,
                    api = WeatherSource.NWS.id,
                )
            }
            .toList()

        var clockMs by mutableStateOf(preSleepMs)
        var placedDotCenter: Offset? = Offset.Zero

        composeTestRule.setContent {
            TemperatureGraph(
                hourly = hourly,
                currentTemp = 55.8f,
                currentObservedAt = obsLatestMs,
                appliedDelta = -0.5f,
                currentObservedTemp = 55.7f,
                forecastTempAtObservation = 56.2f,
                forecastAnchorTimeMs = obsLatestMs,
                observations = observations,
                displaySourceId = WeatherSource.NWS.id,
                latitude = 37.4166,
                longitude = -122.0889,
                modifier = Modifier.size(640.dp, 360.dp),
                centerOffsetHours = 0,
                zoomFactor = 0f,
                scale = 1f,
                useCelsius = false,
                nowMs = clockMs,
                onFetchDotAgePlaced = { _, dotCenter -> placedDotCenter = dotCenter },
                liveHoverClock = false,
            )
        }
        composeTestRule.waitForIdle()

        // Frozen pre-sleep clock clips actuals at 13:35 while transitionMs is 13:55 -> fetch dot vanishes.
        assertNull("expected fetch dot hidden while clock is frozen at pre-sleep time", placedDotCenter)

        // Post-wake reload syncs the clock to 14:08:04 -> actuals unclip and fetch dot appears immediately.
        val synced = statusClock.sync(postWakeReloadMs)
        assertTrue(synced.resyncTicker)
        clockMs = synced.nowMs
        composeTestRule.waitForIdle()

        assertNotNull("expected fetch dot restored immediately once clock syncs on wake", placedDotCenter)
    }
}
