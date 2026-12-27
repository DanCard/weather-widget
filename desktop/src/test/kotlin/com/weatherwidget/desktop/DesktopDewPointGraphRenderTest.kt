package com.weatherwidget.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.test.category.LongDuration
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

/**
 * Compose smoke test verifying desktop [TemperatureGraph] renders dew-point curves, saturation
 * halos, frost halos, dry-clipped dew points, and missing dew points (Silurian) cleanly.
 */
@Category(LongDuration::class)
class DesktopDewPointGraphRenderTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val zone = ZoneId.systemDefault()
    private val day = LocalDate.of(2026, 12, 27)
    private fun at(h: Int) = day.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

    private fun renderGraph(
        hourly: List<HourlyForecast>,
        observations: List<ObservationReading>,
        source: String = "NWS",
        heightDp: Int = 260,
    ) {
        composeTestRule.setContent {
            Box(Modifier.requiredSize(640.dp, heightDp.dp)) {
                TemperatureGraph(
                    hourly = hourly,
                    observations = observations,
                    displaySourceId = source,
                    zoomFactor = 0.5f,
                    appliedDelta = 0f,
                    currentObservedAt = at(4),
                    currentObservedTemp = hourly.firstOrNull { it.dateTime == at(4) }?.temperature ?: 48f,
                    scale = 1f,
                    useCelsius = false,
                    personalStationWeight = 0.05,
                    nowMs = at(4),
                    modifier = Modifier.requiredSize(640.dp, heightDp.dp),
                )
            }
        }
        composeTestRule.waitForIdle()
    }

    @Test
    fun `renders saturated fog, frost, dry, and missing dew-point datasets cleanly`() {
        val saturatedHourly = (0..18).map { h ->
            HourlyForecast(
                dateTime = at(h),
                temperature = if (h <= 6) 33f else 48f + (h - 6),
                condition = if (h <= 6) "Fog" else "Clear",
                source = "NWS",
                dewPointF = if (h <= 6) 32.5f else 42f,
            )
        }
        val obs = listOf(
            ObservationReading(
                stationId = "KNUQ",
                stationName = "Moffett",
                timestamp = at(2),
                temperature = 33f,
                condition = "Fog",
                locationLat = 37.417,
                locationLon = -122.089,
                distanceKm = 3.8f,
                stationType = StationType.OFFICIAL,
                api = "NWS",
                isMetar = true,
                dewPointF = 33f,
            ),
            ObservationReading(
                stationId = "KNUQ",
                stationName = "Moffett",
                timestamp = at(3),
                temperature = 33f,
                condition = "Fog",
                locationLat = 37.417,
                locationLon = -122.089,
                distanceKm = 3.8f,
                stationType = StationType.OFFICIAL,
                api = "NWS",
                isMetar = true,
                dewPointF = 32.5f,
            ),
        )
        renderGraph(saturatedHourly, obs, "NWS", heightDp = 320)
        renderGraph(saturatedHourly, obs, "NWS", heightDp = 140)

        val silurianHourly = (0..18).map { h ->
            HourlyForecast(
                dateTime = at(h),
                temperature = 55f,
                condition = "Cloudy",
                source = "SILURIAN",
                dewPointF = null,
            )
        }
        renderGraph(silurianHourly, emptyList(), "SILURIAN")
    }
}
