package com.weatherwidget.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.DataStatus
import com.weatherwidget.data.model.ForecastSnapshot
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.data.model.ResolvedView
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.RefreshNotice
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.widget.ViewMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * Verifies hourly and daily desktop popup views render the exact same single compact bottom-center
 * notice pill for API refresh notices and transient messages, never doubling a refresh notice as a
 * wide top bar on hourly or dropping transient notices on daily
 * (plans/261214-unified-notice-pill-cross-platform.md).
 */
@Category(LongDuration::class)
class DesktopPopupNoticeParityTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private val nws = WeatherSource.NWS
    private val meteo = WeatherSource.OPEN_METEO

    private fun config(viewMode: ViewMode, source: WeatherSource = nws) = DesktopConfig(
        lat = 37.4220,
        lon = -122.0841,
        label = "Mountain View",
        viewMode = viewMode,
        settings = DesktopSettings(
            useCelsius = false,
            weatherSource = source.id,
            visibleSources = listOf(nws.id, meteo.id),
        ),
    )

    private fun snapshot(source: WeatherSource = nws): ForecastSnapshot {
        val hourStart = LocalDateTime.now().truncatedTo(ChronoUnit.HOURS)
        val zone = ZoneId.systemDefault()
        return ForecastSnapshot(
            sourceId = source.id,
            raw = RawFetch(
                hourly = (-12L..72L).map { h ->
                    HourlyForecast(
                        dateTime = hourStart.plusHours(h).atZone(zone).toInstant().toEpochMilli(),
                        temperature = 64f,
                        condition = "Clear",
                        source = source.id,
                        precipProbability = 20,
                    )
                },
                daily = (0L..4L).map { d ->
                    DailyForecast(LocalDate.now().plusDays(d).toString(), 68f, 48f, "Clear", precipProbability = 20, source = source.id)
                },
            ),
            resolved = ResolvedView(currentTemp = 64f, currentCondition = "Clear"),
        )
    }

    @Test
    fun `refresh notice renders identically at bottom-center on hourly and daily views without duplicating`() {
        val refreshNotice = RefreshNoticeState(clock = { 1_000_000L })
        var shownConfig by mutableStateOf(config(ViewMode.TEMPERATURE))
        val snap = snapshot()

        composeTestRule.setContent {
            CompositionLocalProvider(LocalRefreshNotice provides refreshNotice) {
                Box(Modifier.requiredSize(960.dp, 700.dp)) {
                    WidgetPopup(
                        config = shownConfig,
                        forecast = snap,
                        dataStatus = DataStatus.Live(System.currentTimeMillis()),
                        onUpdateLocation = {},
                        onUpdateConfig = {},
                        onOpenSettings = {},
                        onOpenCurrentObservations = {},
                    )
                }
            }
        }
        composeTestRule.runOnIdle {
            refreshNotice.show(
                RefreshNotice.Queued(RefreshNotice.Kind.FORECAST, nws.shortDisplayName),
                RefreshNoticeSurface.POPUP,
                "source_switch",
                ownerSourceId = nws.id,
            )
        }
        composeTestRule.waitForIdle()

        val expectedText = "NWS · Forecast refresh queued"
        // Hourly view: exactly ONE notice node, at bottom-center.
        composeTestRule.onAllNodesWithText(expectedText).assertCountEquals(1)
        val hourlyBounds = composeTestRule.onNodeWithTag("refresh_notice_popup").assertIsDisplayed().getUnclippedBoundsInRoot()
        println("DesktopPopupNoticeParity hourly bounds=$hourlyBounds")
        assertTrue("Expected hourly notice near bottom, got top=${hourlyBounds.top}", hourlyBounds.top > 600.dp)
        assertTrue("Expected compact pill width on hourly, got width=${hourlyBounds.right - hourlyBounds.left}", (hourlyBounds.right - hourlyBounds.left) < 400.dp)

        // Switch to Daily view: exact same node, exact same bounds.
        composeTestRule.runOnIdle { shownConfig = config(ViewMode.DAILY) }
        composeTestRule.waitForIdle()

        composeTestRule.onAllNodesWithText(expectedText).assertCountEquals(1)
        val dailyBounds = composeTestRule.onNodeWithTag("refresh_notice_popup").assertIsDisplayed().getUnclippedBoundsInRoot()
        println("DesktopPopupNoticeParity daily bounds=$dailyBounds")
        assertEquals(hourlyBounds.left.value, dailyBounds.left.value, 1f)
        assertEquals(hourlyBounds.top.value, dailyBounds.top.value, 1f)
        assertEquals(hourlyBounds.right.value, dailyBounds.right.value, 1f)
        assertEquals(hourlyBounds.bottom.value, dailyBounds.bottom.value, 1f)
    }

    @Test
    fun `transient location banner renders identically on daily and hourly views and takes precedence over refresh toast`() {
        val refreshNotice = RefreshNoticeState(clock = { 1_000_000L })
        var shownConfig by mutableStateOf(config(ViewMode.DAILY))
        var transient by mutableStateOf<String?>("Getting weather for Scottsdale…")
        val snap = snapshot()

        composeTestRule.setContent {
            CompositionLocalProvider(LocalRefreshNotice provides refreshNotice) {
                Box(Modifier.requiredSize(960.dp, 700.dp)) {
                    WidgetPopup(
                        config = shownConfig,
                        forecast = snap,
                        dataStatus = DataStatus.Live(System.currentTimeMillis()),
                        transientMessage = transient,
                        onUpdateLocation = {},
                        onUpdateConfig = {},
                        onOpenSettings = {},
                        onOpenCurrentObservations = {},
                    )
                }
            }
        }
        composeTestRule.runOnIdle {
            refreshNotice.show(
                RefreshNotice.Queued(RefreshNotice.Kind.FORECAST, nws.shortDisplayName),
                RefreshNoticeSurface.POPUP,
                "source_switch",
                ownerSourceId = nws.id,
            )
        }
        composeTestRule.waitForIdle()

        // On Daily: location banner is shown and suppresses overlapping RefreshNoticePill.
        val dailyBounds = composeTestRule.onNodeWithTag("popup_transient_notice").assertIsDisplayed().getUnclippedBoundsInRoot()
        composeTestRule.onAllNodesWithTag("refresh_notice_popup").assertCountEquals(0)
        assertTrue("Expected daily transient notice near bottom, got top=${dailyBounds.top}", dailyBounds.top > 600.dp)

        // On Hourly: identical bounds and precedence.
        composeTestRule.runOnIdle { shownConfig = config(ViewMode.TEMPERATURE) }
        composeTestRule.waitForIdle()
        val hourlyBounds = composeTestRule.onNodeWithTag("popup_transient_notice").assertIsDisplayed().getUnclippedBoundsInRoot()
        composeTestRule.onAllNodesWithTag("refresh_notice_popup").assertCountEquals(0)
        assertEquals(dailyBounds.left.value, hourlyBounds.left.value, 1f)
        assertEquals(dailyBounds.top.value, hourlyBounds.top.value, 1f)
        assertEquals(dailyBounds.right.value, hourlyBounds.right.value, 1f)
        assertEquals(dailyBounds.bottom.value, hourlyBounds.bottom.value, 1f)

        // Once the location banner clears, the queued refresh notice falls through cleanly.
        composeTestRule.runOnIdle { transient = null }
        composeTestRule.waitForIdle()
        composeTestRule.onAllNodesWithTag("popup_transient_notice").assertCountEquals(0)
        composeTestRule.onNodeWithTag("refresh_notice_popup").assertIsDisplayed()
    }

    @Test
    fun `DesktopUiApplication does not feed RefreshNoticeSurface POPUP into transientMessage`() {
        val file = sequenceOf(
            File("src/main/kotlin/com/weatherwidget/desktop/DesktopUiApplication.kt"),
            File("desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopUiApplication.kt"),
        ).first { it.isFile }
        val text = file.readText()
        assertFalse(
            "DesktopUiApplication must not duplicate RefreshNoticeSurface.POPUP into transientMessage",
            text.contains("refreshNotice.textFor(RefreshNoticeSurface.POPUP"),
        )
    }
}
