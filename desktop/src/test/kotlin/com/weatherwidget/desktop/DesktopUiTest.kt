package com.weatherwidget.desktop

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.DailyForecastSnapshot
import com.weatherwidget.data.model.ForecastSnapshot
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.data.model.ResolvedView
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.ZoomStage
import com.weatherwidget.shared.util.DayClickResolver
import com.weatherwidget.shared.util.WeatherConditionResolver
import com.weatherwidget.shared.util.WeatherTimeUtils
import com.weatherwidget.test.category.LongDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(LongDuration::class)
class DesktopUiTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private val stubForecast = ForecastSnapshot(
sourceId = "NWS",
raw = RawFetch(daily = listOf(
            DailyForecast("2026-06-01", 75f, 55f, "Sunny", precipProbability = 0),
            DailyForecast("2026-06-02", 78f, 58f, "Cloudy", precipProbability = 10)
        ),
hourly = listOf(
            HourlyForecast(System.currentTimeMillis(), 72f, "Sunny")
        )),
resolved = ResolvedView(currentTemp = 72f,
currentCondition = "Sunny"),
)

    private val stubConfig = DesktopConfig(
        lat = 37.4220,
        lon = -122.0841,
        label = "Mountain View",
        settings = DesktopSettings(
            // Keep temperature assertions independent of the JVM's process locale. CI may expose a
            // language-only locale (for example "en"), whose intentional application default is °C.
            useCelsius = false,
        ),
    )

    @Test
    fun testPopupRendersForecast() {
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig,
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        // Verify daily forecast renders through the canvas surface.
        composeTestRule.onNodeWithTag("daily_forecast_surface").assertExists()
    }

    /**
     * Header and today's column show one current temperature: the published value when there is
     * one (73.4 vs the snapshot's own 72), the snapshot's otherwise
     * (plans/261013-desktop-today-column-uses-published-current-temp.md).
     */
    @Test
    fun headerAndTodayColumnShareTheCurrentTemperature() {
        var published by mutableStateOf<Float?>(73.4f)
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig,
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                resolvedCurrentTemp = published,
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        fun assertBoth(temp: Float) {
            composeTestRule.onNodeWithText(String.format(java.util.Locale.US, "%.1f°", temp)).assertExists()
            composeTestRule.onNode(SemanticsMatcher.expectValue(TodayColumnSolidHigh, temp)).assertExists()
        }
        assertBoth(73.4f)

        published = null
        composeTestRule.waitForIdle()
        assertBoth(72f)
    }

    @Test
    fun testViewModeToggle() {
        var updatedConfig: DesktopConfig? = null
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig,
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { updatedConfig = it },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        // Initially in DAILY mode (default). Tap the current temp to switch to HOURLY.
        composeTestRule.onNodeWithTag("current_temp_toggle").performClick()

        assert(updatedConfig?.viewMode == ViewMode.TEMPERATURE)
    }

    @Test
    fun testActiveRainIconClickOpensHourlyPrecipitation() {
        var updatedConfig: DesktopConfig? = null
        val rainingObs = com.weatherwidget.data.model.ObservationReading(
            stationId = "KPAO",
            stationName = "Palo Alto",
            timestamp = System.currentTimeMillis() - 5 * 60_000L,
            temperature = 62f,
            condition = "Rain",
            locationLat = stubConfig.lat,
            locationLon = stubConfig.lon,
            stationType = com.weatherwidget.data.model.StationType.OFFICIAL,
            api = WeatherSource.NWS.id,
            isMetar = true,
            rawMetar = "KPAO 191955Z 18008KT 5SM -RA BKN020 17/14 A2992",
        )
        val rainingForecast = stubForecast.copy(
            raw = stubForecast.raw.copy(rawObservations = listOf(rainingObs)),
        )
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig,
                forecast = rainingForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { updatedConfig = it },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        composeTestRule.onNodeWithTag("header_weather_icon").performClick()

        assertEquals(ViewMode.PRECIPITATION, updatedConfig?.viewMode)
    }

    @Test
    fun testNonRainWeatherIconClickOpensTemperatureGraph() {
        var updatedConfig: DesktopConfig? = null
        // Uses Mountain View stubConfig directly: desktop test XDG_CACHE_HOME isolation ensures
        // live ~/.cache/weather-widget/radar-now.txt cannot turn this into rain-now dots.
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig,
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { updatedConfig = it },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        composeTestRule.onNodeWithTag("header_weather_icon").performClick()

        assertEquals(ViewMode.TEMPERATURE, updatedConfig?.viewMode)
    }

    @Test
    fun testPrecipHeaderClickTogglesBetweenDailyAndPrecipitation() {
        val rainyForecast = stubForecast.copy(
            raw = stubForecast.raw.copy(
                hourly = listOf(
                    HourlyForecast(
                        dateTime = System.currentTimeMillis(),
                        temperature = 64f,
                        condition = "Rain",
                        precipProbability = 75,
                        source = WeatherSource.NWS.id,
                    ),
                ),
            ),
        )
        var currentConfig by mutableStateOf(stubConfig.copy(viewMode = ViewMode.DAILY))
        composeTestRule.setContent {
            WidgetPopup(
                config = currentConfig,
                forecast = rainyForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { currentConfig = it },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        composeTestRule.onNodeWithTag("header_precip_toggle").performClick()
        assertEquals(ViewMode.PRECIPITATION, currentConfig.viewMode)

        composeTestRule.onNodeWithTag("header_precip_toggle").performClick()
        assertEquals(ViewMode.DAILY, currentConfig.viewMode)
    }

    @Test
    fun testDeltaClickTogglesTemperatureInsteadOfCyclingSource() {
        val multiSourceConfig = stubConfig.copy(
            settings = stubConfig.settings.copy(
                visibleSources = listOf(WeatherSource.NWS.id, WeatherSource.OPEN_METEO.id),
                weatherSource = WeatherSource.NWS.id,
            ),
        )
        val deltaForecast = stubForecast.copy(
            resolved = stubForecast.resolved.copy(deltaFromYesterday = 2.9f),
        )
        var updatedConfig: DesktopConfig? = null
        composeTestRule.setContent {
            WidgetPopup(
                config = multiSourceConfig,
                forecast = deltaForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { updatedConfig = it },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        composeTestRule.onNodeWithText("+2.9").performClick()

        assertEquals(ViewMode.TEMPERATURE, updatedConfig?.viewMode)
        assertEquals(WeatherSource.NWS.id, updatedConfig?.displaySource)
    }

    @Test
    fun testNonRainWeatherIconInHourlyViewsReturnsToDaily() {
        val nowHour = java.time.LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.HOURS)
        val zone = java.time.ZoneId.systemDefault()
        val hourlyWithSource = stubForecast.copy(
            raw = stubForecast.raw.copy(
                hourly = (-1L..2L).map { h ->
                    HourlyForecast(
                        dateTime = nowHour.plusHours(h).atZone(zone).toInstant().toEpochMilli(),
                        temperature = 72f,
                        condition = "Sunny",
                        source = WeatherSource.NWS.id,
                    )
                },
            ),
        )
        for (startMode in listOf(ViewMode.TEMPERATURE, ViewMode.PRECIPITATION, ViewMode.CLOUD_COVER)) {
            assertEquals(ViewMode.DAILY, com.weatherwidget.shared.util.HeaderTapRouting.target(com.weatherwidget.shared.util.HeaderTapRouting.Zone.ICON, startMode, isRainingNow = false))
            // Also click the actual Compose node for PRECIPITATION (the case Android used to diverge on).
            if (startMode == ViewMode.PRECIPITATION) {
                var currentConfig by mutableStateOf(stubConfig.copy(viewMode = startMode))
                composeTestRule.setContent {
                    WidgetPopup(
                        config = currentConfig,
                        forecast = hourlyWithSource,
                        dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                        onUpdateLocation = {},
                        onUpdateConfig = { currentConfig = it },
                        onOpenSettings = {},
                        onOpenCurrentObservations = {},
                    )
                }
                composeTestRule.onNodeWithTag("header_weather_icon").performClick()
                assertEquals(ViewMode.DAILY, currentConfig.viewMode)
            }
        }
    }

    @Test
    fun testCurrentTempAppearsOnceInSemantics() {
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig,
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }
        composeTestRule.onNodeWithText("72.0°").assertExists()
    }

    @Test
    fun testDailyHomeButtonReturnsToPreferredSource() {
        // The daily view is home in the VIEW sense, so the header offers a home button only when
        // the SOURCE is off home — the API label having been cycled away from the first visible
        // source. Tapping it must land on that source, not merely advance to the next one, which
        // is what the header's own click already does.
        val order = listOf(WeatherSource.NWS.id, WeatherSource.OPEN_METEO.id, WeatherSource.TOMORROW_IO.id)
        val updates = mutableListOf<DesktopConfig>()
        val offHome = stubConfig.copy(
            settings = stubConfig.settings.copy(
                visibleSources = order,
                weatherSource = WeatherSource.TOMORROW_IO.id,
            ),
        )
        composeTestRule.setContent {
            WidgetPopup(
                config = offHome,
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { updates += it },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        composeTestRule.onNodeWithTag("daily_home_button").performClick()
        composeTestRule.waitForIdle()

        assertEquals(1, updates.size)
        assertEquals(WeatherSource.NWS.id, updates.single().settings.weatherSource)
        assertEquals(ViewMode.DAILY, updates.single().viewMode)
    }

    @Test
    fun testHeaderSourceLabelLeftClickCyclesNextRightClickCyclesPrevious() {
        val order = listOf(WeatherSource.NWS.id, WeatherSource.OPEN_METEO.id, WeatherSource.TOMORROW_IO.id)
        var config by mutableStateOf(
            stubConfig.copy(
                settings = stubConfig.settings.copy(
                    visibleSources = order,
                    weatherSource = WeatherSource.NWS.id,
                ),
            ),
        )
        composeTestRule.setContent {
            WidgetPopup(
                config = config,
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { config = it },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        // Left click advances to OPEN_METEO
        composeTestRule.onNodeWithTag("header_source_label").performClick()
        composeTestRule.waitForIdle()
        assertEquals(WeatherSource.OPEN_METEO.id, config.settings.weatherSource)

        // Right click goes back to NWS
        composeTestRule.onNodeWithTag("header_source_label").performMouseInput { rightClick() }
        composeTestRule.waitForIdle()
        assertEquals(WeatherSource.NWS.id, config.settings.weatherSource)

        // Right click again wraps to TOMORROW_IO
        composeTestRule.onNodeWithTag("header_source_label").performMouseInput { rightClick() }
        composeTestRule.waitForIdle()
        assertEquals(WeatherSource.TOMORROW_IO.id, config.settings.weatherSource)
    }

    @Test
    fun testDataScreenSourceButtonLeftClickCyclesNextRightClickCyclesPrevious() {
        // The pill on Forecast Comparison and Stations: right-click must step back, as the header does.
        val order = listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.TOMORROW_IO)
        var source by mutableStateOf(WeatherSource.NWS)
        composeTestRule.setContent {
            SourceCycleButton(
                source.shortDisplayName,
                onClick = { source = order.cycleFrom(source, forward = true) },
                onSecondaryClick = { source = order.cycleFrom(source, forward = false) },
            )
        }

        composeTestRule.onNodeWithTag("source_cycle_button").performClick()
        composeTestRule.waitForIdle()
        assertEquals(WeatherSource.OPEN_METEO, source)

        composeTestRule.onNodeWithTag("source_cycle_button").performMouseInput { rightClick() }
        composeTestRule.waitForIdle()
        assertEquals(WeatherSource.NWS, source)

        composeTestRule.onNodeWithTag("source_cycle_button").performMouseInput { rightClick() }
        composeTestRule.waitForIdle()
        assertEquals(WeatherSource.TOMORROW_IO, source)
    }

    @Test
    fun testHeaderDeadZoneLeftClickCyclesNextRightClickCyclesPrevious() {
        val order = listOf(WeatherSource.NWS.id, WeatherSource.OPEN_METEO.id, WeatherSource.TOMORROW_IO.id)
        var config by mutableStateOf(
            stubConfig.copy(
                settings = stubConfig.settings.copy(
                    visibleSources = order,
                    weatherSource = WeatherSource.NWS.id,
                ),
            ),
        )
        composeTestRule.setContent {
            WidgetPopup(
                config = config,
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { config = it },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        composeTestRule.onNodeWithTag("header_date", useUnmergedTree = true).performClick()
        composeTestRule.waitForIdle()
        assertEquals(WeatherSource.OPEN_METEO.id, config.settings.weatherSource)

        composeTestRule.onNodeWithTag("header_date", useUnmergedTree = true).performMouseInput { rightClick() }
        composeTestRule.waitForIdle()
        assertEquals(WeatherSource.NWS.id, config.settings.weatherSource)
    }

    @Test
    fun testDailyHomeButtonRecentresOnTheMainSourceWhenTodayIsOffScreen() {
        // On the preferred source the button appears only while today is panned off screen, and
        // brings back yesterday + today (plans/261015-daily-home-button-recentres-today.md).
        val today = java.time.LocalDate.now()
        val forecast = stubForecast.copy(
            raw = stubForecast.raw.copy(
                daily = (-10L..25L).map {
                    DailyForecast(today.plusDays(it).toString(), 75f, 55f, "Sunny", precipProbability = 0)
                },
            ),
        )
        var config by mutableStateOf(
            stubConfig.copy(
                settings = stubConfig.settings.copy(
                    visibleSources = listOf(WeatherSource.NWS.id, WeatherSource.OPEN_METEO.id),
                    weatherSource = WeatherSource.NWS.id,
                ),
                dateOffset = 10,
                // Zoomed out: the recentre keeps it and shifts the window instead.
                dailyExtraHistory = 2,
            ),
        )
        composeTestRule.setContent {
            WidgetPopup(
                config = config,
                forecast = forecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { config = it },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        composeTestRule.onNodeWithTag("daily_home_button").performClick()
        composeTestRule.waitForIdle()

        assertEquals(WeatherSource.NWS.id, config.settings.weatherSource)
        // Home offset (−1 narrow / 0 wide) + the 2 zoom-out days.
        assert(config.dateOffset in 1..2) { "dateOffset=${config.dateOffset}" }
        assertEquals("zoom-out kept", 2, config.dailyExtraHistory)
        composeTestRule.onNodeWithTag("daily_home_button").assertDoesNotExist()
    }

    @Test
    fun testDailyHomeButtonAbsentOnThePreferredSource() {
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(
                    settings = stubConfig.settings.copy(
                        visibleSources = listOf(WeatherSource.NWS.id, WeatherSource.OPEN_METEO.id),
                        weatherSource = WeatherSource.NWS.id,
                    ),
                ),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        composeTestRule.onNodeWithTag("daily_home_button").assertDoesNotExist()
        // The buttons it sits between are unaffected by its absence.
        composeTestRule.onNodeWithTag("open_forecast_comparison_daily").assertExists()
    }

    /**
     * Settings reaches the location picker and the icon gallery, as Android's does. It deliberately
     * has NO Observations entry: Android opens that screen from the widget's current-temperature
     * tap, and the desktop header's thermometer icon is that same door (see
     * `hourlyHeaderObservationsButtonOpensObservations`).
     */
    @Test
    fun testSettingsExposesLocationAndIconGallery() {
        var locationClicked = false
        var galleryClicked = false
        composeTestRule.setContent {
            SettingsWindow(
                config = stubConfig,
                onClose = {},
                onSave = {},
                onExit = {},
                onUpdateLocation = { locationClicked = true },
                onOpenIconGallery = { galleryClicked = true },
            )
        }

        composeTestRule.onNodeWithText("Widget Location: Mountain View", substring = true).assertExists()
        composeTestRule.onNodeWithTag("set_location_btn").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assert(locationClicked)

        composeTestRule.onNodeWithTag("view_icon_gallery_btn").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assert(galleryClicked)

        composeTestRule.onNodeWithText("Stations / Observations").assertDoesNotExist()
        composeTestRule.onNodeWithText("Diagnostics").assertDoesNotExist()
    }

    @Test
    fun testCloudCoverToggle() {
        var updatedConfig: DesktopConfig? = null
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.TEMPERATURE),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { updatedConfig = it },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        // Tapping the cloud emoji switcher in temperature graph (HOURLY)
        composeTestRule.onNodeWithText("☁️").performClick()
        assertEquals(ViewMode.CLOUD_COVER, updatedConfig?.viewMode)
    }

    @Test
    fun testPrecipitationHeaderClickTogglesPrecipitationView() {
        var updatedConfig: DesktopConfig? = null
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.DAILY),
                forecast = stubForecast.copy(
                    raw = stubForecast.raw.copy(
                        hourly = listOf(
                            com.weatherwidget.data.model.HourlyForecast(
                                dateTime = System.currentTimeMillis(),
                                temperature = 72f,
                                condition = "Rainy",
                                precipProbability = 80,
                                precipAmountMm = 2f
                            )
                        )
                    )
                ),
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { updatedConfig = it },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        // Click on "80%" in header to switch to PRECIPITATION graph
        composeTestRule.onNodeWithText("80%").performClick()
        assertEquals(ViewMode.PRECIPITATION, updatedConfig?.viewMode)
    }

    @Test
    fun testHeaderDisplaysUpcomingRainWhenCurrentHourIsZero() {
        val now = System.currentTimeMillis()
        composeTestRule.setContent {
            WidgetPopup(
                // Written for the 6 h window; the default is 1 h since 2026-11-20.
                config = stubConfig.copy(viewMode = ViewMode.DAILY, settings = stubConfig.settings.copy(headerRainLookaheadHours = 6)),
                forecast = stubForecast.copy(
                    raw = stubForecast.raw.copy(
                        hourly = listOf(
                            HourlyForecast(now, 70f, "Cloudy", precipProbability = 0),
                            HourlyForecast(now + 3 * 3_600_000L, 68f, "Rain", precipProbability = 70)
                        )
                    )
                ),
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(now),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        // Even though current hour is 0%, the header detects 70% in the next 8-hour window
        composeTestRule.onNodeWithText("70%").assertExists()
    }

    @Test
    fun testHeaderSelectsPeakRainChanceWithinNext6Hours() {
        val now = System.currentTimeMillis()
        composeTestRule.setContent {
            WidgetPopup(
                // Written for the 6 h window; the default is 1 h since 2026-11-20.
                config = stubConfig.copy(viewMode = ViewMode.TEMPERATURE, settings = stubConfig.settings.copy(headerRainLookaheadHours = 6)),
                forecast = stubForecast.copy(
                    raw = stubForecast.raw.copy(
                        hourly = listOf(
                            HourlyForecast(now, 70f, "Cloudy", precipProbability = 30),
                            HourlyForecast(now + 2 * 3_600_000L, 68f, "Rain", precipProbability = 85),
                            HourlyForecast(now + 5 * 3_600_000L, 65f, "Rain", precipProbability = 40)
                        )
                    )
                ),
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(now),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        composeTestRule.onNodeWithText("85%").assertExists()
    }

    @Test
    fun testHeaderHidesRainTextWhenNoRainInNext6Hours() {
        val now = System.currentTimeMillis()
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.DAILY),
                forecast = stubForecast.copy(
                    raw = stubForecast.raw.copy(
                        daily = listOf(
                            DailyForecast(java.time.LocalDate.now().toString(), 75f, 55f, "Sunny", precipProbability = 0)
                        ),
                        hourly = listOf(
                            HourlyForecast(now, 70f, "Sunny", precipProbability = 0),
                            HourlyForecast(now + 3 * 3_600_000L, 72f, "Sunny", precipProbability = 0)
                        )
                    )
                ),
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(now),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        composeTestRule.onNodeWithText("0%").assertDoesNotExist()
    }

    @Test
    fun testHeaderFallsBackToDailyPrecipWhenHourlyIsEmpty() {
        val now = System.currentTimeMillis()
        val todayStr = java.time.LocalDate.now().toString()
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.DAILY),
                forecast = stubForecast.copy(
                    raw = stubForecast.raw.copy(
                        daily = listOf(
                            DailyForecast(todayStr, 75f, 55f, "Rain", precipProbability = 45)
                        ),
                        hourly = emptyList<HourlyForecast>()
                    )
                ),
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(now),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        composeTestRule.onNodeWithText("45%").assertExists()
    }

    @Test
    fun testHeaderExcludesRainOutsideNext6HourWindow() {
        val now = System.currentTimeMillis()
        composeTestRule.setContent {
            WidgetPopup(
                // Written for the 6 h window; the default is 1 h since 2026-11-20.
                config = stubConfig.copy(viewMode = ViewMode.DAILY, settings = stubConfig.settings.copy(headerRainLookaheadHours = 6)),
                forecast = stubForecast.copy(
                    raw = stubForecast.raw.copy(
                        hourly = listOf(
                            HourlyForecast(now + 5 * 3_600_000L, 68f, "Rain", precipProbability = 60),
                            HourlyForecast(now + 7 * 3_600_000L, 65f, "Rain", precipProbability = 95)
                        )
                    )
                ),
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(now),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        // Peak in next 6h window is 60%, 95% at +7h is excluded
        composeTestRule.onNodeWithText("60%").assertExists()
        composeTestRule.onNodeWithText("95%").assertDoesNotExist()
    }

    @Test
    fun testHourlyNavigationStepsByHalfTheVisibleSpan() {
        var updatedConfig: DesktopConfig? = null
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.TEMPERATURE),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { updatedConfig = it },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        // The arrow shifts by a sixth of the visible span (zoom-proportional), not a fixed step.
        val expectedJump = DesktopGraphUtils.navJumpHours(stubConfig.zoomFactor)

        composeTestRule.onNodeWithTag("hourly_nav_right").performClick()
        assertEquals(expectedJump, updatedConfig?.hourlyOffset)

        updatedConfig = null
        composeTestRule.onNodeWithTag("hourly_nav_left").performClick()
        assertEquals(-expectedJump, updatedConfig?.hourlyOffset)
    }

    @Test
    fun testHourlyNavigationDisablesAtBounds() {
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.TEMPERATURE, hourlyOffset = -720),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        composeTestRule.onNodeWithTag("hourly_nav_left").assertIsNotEnabled()
    }

    @Test
    fun testSettingsApiKeyEntry() {
        var savedConfig: DesktopConfig? = null
        composeTestRule.setContent {
            SettingsWindow(
                config = stubConfig,
                onClose = {},
                onSave = { savedConfig = it },
                onExit = {}
            )
        }

        // Enter an API key for Tomorrow.io
        composeTestRule.onNodeWithTag("api_key_TOMORROW_IO").performTextInput("test-key-123")
        composeTestRule.onNodeWithTag("save_settings").performClick()

        assert(savedConfig?.settings?.apiKeys?.get("TOMORROW_IO") == "test-key-123")
    }

    @Test
    fun testSettingsExitButtonInvokesOnExit() {
        var exited = false
        composeTestRule.setContent {
            SettingsWindow(
                config = stubConfig,
                onClose = {},
                onSave = {},
                onExit = { exited = true }
            )
        }

        composeTestRule.onNodeWithTag("exit_app").performClick()

        assert(exited)
    }

    @Test
    fun testSettingsSourceToggle() {
        var savedConfig: DesktopConfig? = null
        val configWithMultipleSources = stubConfig.copy(settings = stubConfig.settings.copy(visibleSources = listOf("NWS", "OPEN_METEO")))
        
        composeTestRule.setContent {
            SettingsWindow(
                config = configWithMultipleSources,
                onClose = {},
                onSave = { savedConfig = it },
                onExit = {}
            )
        }

        // Remove NWS
        composeTestRule.onNodeWithTag("source_remove_NWS").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("save_settings").performClick()

        assert(savedConfig?.settings?.visibleSources?.contains("NWS") == false)
        assert(savedConfig?.settings?.visibleSources?.size == 1)
    }

    @Test
    fun testTemperatureTrayPainterRenders() {
        composeTestRule.setContent {
            val textMeasurer = rememberTextMeasurer()
            val painter = androidx.compose.runtime.remember {
                TemperatureTrayPainter(72.6f, textMeasurer, useCelsius = false)
            }
            androidx.compose.foundation.Canvas(modifier = Modifier.size(64.dp)) {
                with(painter) {
                    draw(size)
                }
            }
        }
        
        // This is a smoke test to ensure no crash during rendering.
        composeTestRule.onNodeWithTag("dummy").assertDoesNotExist()
    }

    @Test
    fun testTemperatureTrayPainterRendersPlaceholder() {
        composeTestRule.setContent {
            val textMeasurer = rememberTextMeasurer()
            val painter = androidx.compose.runtime.remember {
                TemperatureTrayPainter(null, textMeasurer, useCelsius = false)
            }
            androidx.compose.foundation.Canvas(modifier = Modifier.size(64.dp)) {
                with(painter) {
                    draw(size)
                }
            }
        }

        // This is a smoke test to ensure no crash during loading-state rendering.
        composeTestRule.onNodeWithTag("dummy").assertDoesNotExist()
    }

    @Test
    fun testTemperatureGraphRendersWithPreparedActuals() {
        val now = System.currentTimeMillis()
        val hour = 60 * 60 * 1000L
        composeTestRule.setContent {
            TemperatureGraph(
                hourly = listOf(
                    HourlyForecast(now - hour, 70f, "Clear", source = WeatherSource.NWS.id),
                    HourlyForecast(now, 72f, "Clear", source = WeatherSource.NWS.id),
                    HourlyForecast(now + hour, 74f, "Clear", source = WeatherSource.NWS.id),
                ),
                currentTemp = 71f,
                appliedDelta = null,
                currentObservedAt = now - 30 * 60 * 1000L,
                observations = listOf(
                    ObservationReading(
                        stationId = "S1",
                        stationName = "Station 1",
                        timestamp = now - 45 * 60 * 1000L,
                        temperature = 70.5f,
                        condition = "observed",
                        locationLat = 37.4220,
                        locationLon = -122.0841,
                        distanceKm = 1f,
                        api = WeatherSource.NWS.id,
                    ),
                    ObservationReading(
                        stationId = "S2",
                        stationName = "Station 2",
                        timestamp = now - 30 * 60 * 1000L,
                        temperature = 71.5f,
                        condition = "observed",
                        locationLat = 37.4220,
                        locationLon = -122.0841,
                        distanceKm = 3f,
                        api = WeatherSource.NWS.id,
                    ),
                ),
                displaySourceId = WeatherSource.NWS.id,
                latitude = 37.4220,
                longitude = -122.0841,
                modifier = Modifier.size(420.dp, 220.dp),
                useCelsius = false,
            )
        }

        composeTestRule.onNodeWithTag("dummy").assertDoesNotExist()
    }

    @Test
    fun testFormatTrayTemperatureUsesWholeDegrees() {
        assertEquals("73", formatTrayTemperature(72.6f, useCelsius = false))
        assertEquals("72", formatTrayTemperature(72f, useCelsius = false))
        assertEquals("-3", formatTrayTemperature(-3.4f, useCelsius = false))
    }

    @Test
    fun headerObservationsButtonOpensObservations() {
        var opened = false
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.TEMPERATURE),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = { opened = true },
            )
        }

        composeTestRule.onNodeWithTag("open_observations_header").performClick()
        assert(opened)
    }

    @Test
    fun dailyHeaderForecastComparisonButtonOpensTodaysHistory() {
        var opened: java.time.LocalDate? = null
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.DAILY),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = {},
                onOpenComparison = { opened = it },
            )
        }

        composeTestRule.onNodeWithTag("open_forecast_comparison_daily").performClick()
        assertEquals(java.time.LocalDate.now(), opened)
    }

    @Test
    fun dailyHeaderMonthsButtonHiddenByDefault() {
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.DAILY),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }
        composeTestRule.onNodeWithTag("open_months_view_daily").assertDoesNotExist()
    }

    @Test
    fun dailyHeaderMonthsButtonOpensTheMonthsLineGraph() {
        var config by androidx.compose.runtime.mutableStateOf(
            stubConfig.copy(
                viewMode = ViewMode.DAILY,
                settings = stubConfig.settings.copy(showDailyZoomOutButton = true),
            ),
        )
        composeTestRule.setContent {
            WidgetPopup(
                config = config,
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { config = it },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        composeTestRule.onNodeWithTag("open_months_view_daily").performClick()
        composeTestRule.waitForIdle()
        assertTrue(config.monthsView)
        assertEquals(com.weatherwidget.shared.months.MonthsSpan.DEFAULT.months, config.monthsSpan)
        composeTestRule.onNodeWithTag("months_graph").assertExists()
        // Hidden while the months view is open; the home button is the way back.
        composeTestRule.onNodeWithTag("open_months_view_daily").assertDoesNotExist()
    }

    @Test
    fun dailyHeaderObservationsButtonOpensObservations() {
        var opened = false
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.DAILY),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = { opened = true },
            )
        }

        composeTestRule.onNodeWithTag("open_observations_header_daily").performClick()
        assert(opened)
    }

    @Test
    fun dailyAndHourlyHeadersExposeDistinctButtonTags() {
        // The hourly header carries its own pair; the daily tags must not leak into it, or a test
        // clicking one would silently exercise the other.
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.TEMPERATURE),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        composeTestRule.onNodeWithTag("open_forecast_comparison").assertExists()
        composeTestRule.onNodeWithTag("open_forecast_comparison_daily").assertDoesNotExist()
        composeTestRule.onNodeWithTag("open_observations_header_daily").assertDoesNotExist()
    }

    @Test
    fun headerGraphSelectorCyclesViews() {
        var viewMode: ViewMode? = null
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.TEMPERATURE),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { viewMode = it.viewMode },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }

        // HOURLY -> click selector -> CLOUD_COVER
        composeTestRule.onNodeWithTag("graph_selector").performClick()
        assertEquals(ViewMode.CLOUD_COVER, viewMode)

        // Reset and check TEMPERATURE -> right-click selector -> PRECIPITATION (cycles backward)
        viewMode = null
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.TEMPERATURE),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { viewMode = it.viewMode },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }
        composeTestRule.onNodeWithTag("graph_selector").performMouseInput { rightClick() }
        assertEquals(ViewMode.PRECIPITATION, viewMode)

        // Reset and check CLOUD_COVER -> PRECIPITATION
        viewMode = null
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.CLOUD_COVER),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { viewMode = it.viewMode },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }
        composeTestRule.onNodeWithTag("graph_selector").performClick()
        assertEquals(ViewMode.PRECIPITATION, viewMode)

        // Reset and check CLOUD_COVER -> right-click selector -> TEMPERATURE (cycles backward)
        viewMode = null
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.CLOUD_COVER),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { viewMode = it.viewMode },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }
        composeTestRule.onNodeWithTag("graph_selector").performMouseInput { rightClick() }
        assertEquals(ViewMode.TEMPERATURE, viewMode)

        // Reset and check PRECIPITATION -> HOURLY
        viewMode = null
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.PRECIPITATION),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { viewMode = it.viewMode },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }
        composeTestRule.onNodeWithTag("graph_selector").performClick()
        assertEquals(ViewMode.TEMPERATURE, viewMode)

        // Reset and check PRECIPITATION -> right-click selector -> CLOUD_COVER (cycles backward)
        viewMode = null
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.PRECIPITATION),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = { viewMode = it.viewMode },
                onOpenSettings = {},
                onOpenCurrentObservations = {},
            )
        }
        composeTestRule.onNodeWithTag("graph_selector").performMouseInput { rightClick() }
        assertEquals(ViewMode.CLOUD_COVER, viewMode)
    }

    @Test
    fun testSettingsWindowRefreshAndLogsButtons() {
        var refreshClicked = false
        var logsClicked = false
        composeTestRule.setContent {
            SettingsWindow(
                config = stubConfig,
                onClose = {},
                onSave = {},
                onExit = {},
                onRefreshData = { refreshClicked = true },
                onViewAppLogs = { logsClicked = true }
            )
        }

        composeTestRule.onNodeWithTag("refresh_data_btn").performClick()
        composeTestRule.waitForIdle()
        assert(refreshClicked)

        composeTestRule.onNodeWithTag("view_app_logs_btn").performClick()
        composeTestRule.waitForIdle()
        assert(logsClicked)
    }

    /**
     * Refresh progress is caller-owned, not window-owned.
     *
     * Regression: the button used to run the fetch on SettingsWindow's own `rememberCoroutineScope`
     * and track progress in a local `remember`. Closing Settings during the ~5s fetch cancelled that
     * scope, so the completed result was discarded on resume (ForgottenCoroutineScopeException) —
     * the DB got fresh rows but the UI never repainted, and the `finally` cleared the spinner so a
     * cancelled refresh looked exactly like a successful one. Progress state living with the caller
     * is what lets the work outlive this window; assert the window renders it rather than owning it.
     */
    @Test
    fun testRefreshingStateIsDrivenByCaller() {
        composeTestRule.setContent {
            SettingsWindow(
                config = stubConfig,
                onClose = {},
                onSave = {},
                onExit = {},
                isRefreshing = true,
            )
        }

        composeTestRule.onNodeWithText("Refreshing…").assertExists()
        composeTestRule.onNodeWithTag("refresh_data_btn").assertIsNotEnabled()
    }

    /**
     * A refresh already in flight must not be re-dispatched: the caller owns the in-flight flag, so
     * the window has to honour it. Without this the disabled state is decorative and rapid clicks
     * stack concurrent fetches.
     */
    @Test
    fun testRefreshClickSuppressedWhileRefreshInFlight() {
        var refreshClicks = 0
        composeTestRule.setContent {
            SettingsWindow(
                config = stubConfig,
                onClose = {},
                onSave = {},
                onExit = {},
                isRefreshing = true,
                onRefreshData = { refreshClicks++ },
            )
        }

        composeTestRule.onNodeWithTag("refresh_data_btn").performClick()
        composeTestRule.waitForIdle()
        assertEquals(0, refreshClicks)
    }

    @Test
    fun testObservationsRefreshButtonDispatchesCallerOwnedCallback() {
        var refreshClicks = 0
        composeTestRule.setContent {
            ObservationRefreshButton(
                isRefreshing = false,
                onRefreshData = { refreshClicks++ },
            )
        }

        composeTestRule.onNodeWithTag("observations_refresh_btn").performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, refreshClicks)
    }

    /**
     * Regression for the Current Observations window cancellation bug: progress is owned by Main alongside the
     * application scope, not by CurrentObservationsWindow's disposable composition scope.
     */
    @Test
    fun testObservationsRefreshingStateIsDrivenByCaller() {
        var refreshClicks = 0
        composeTestRule.setContent {
            ObservationRefreshButton(
                isRefreshing = true,
                onRefreshData = { refreshClicks++ },
            )
        }

        composeTestRule.onNodeWithTag("observations_refresh_btn").assertIsNotEnabled().performClick()
        composeTestRule.waitForIdle()
        assertEquals(0, refreshClicks)
    }

    @Test
    fun testAppLogsWindowShowsLogsAndFilters() {
        val tempDbPath = java.nio.file.Files.createTempFile("weather-ui-test", ".db")
        val database = com.weatherwidget.data.local.desktop.DesktopWeatherDatabase(tempDbPath).apply { initialize() }
        val dao = com.weatherwidget.data.local.desktop.DesktopWeatherDao(database)
        try {
            dao.log("REFRESH", "Fetch success", "INFO")
            dao.log("REFRESH_FAIL", "Network error", "WARN")

            composeTestRule.setContent {
                // The content, not the Window: a real Window recomposes on its own frame clock, which
                // waitForIdle does not cover — the typed filter had not reached the field when the
                // next line looked (2026-10-23).
                AppLogsContent(weatherDao = dao, onClose = {})
            }

            composeTestRule.onNodeWithTag("app_logs_window").assertExists()

            // The list starts empty and fills from a LaunchedEffect that reads SQLite on
            // Dispatchers.IO, which idle waits do not cover; asserting the rows without waiting
            // races that load under full-suite load.
            composeTestRule.waitUntil(timeoutMillis = 5000L) {
                try {
                    composeTestRule.onNodeWithText("Fetch success").assertExists()
                    composeTestRule.onNodeWithText("Network error").assertExists()
                    true
                } catch (e: AssertionError) {
                    false
                }
            }

            // In the test's own composition the filter applies before performTextInput returns.
            composeTestRule.onNodeWithTag("app_log_filter_input").performTextInput("error")
            composeTestRule.onNodeWithText("Fetch success").assertDoesNotExist()
            composeTestRule.onNodeWithText("Network error").assertExists()
        } finally {
            java.nio.file.Files.deleteIfExists(tempDbPath)
        }
    }

    @Test
    fun testDayClickOpensWideWindowCenteredAroundNoon() {
        val now = java.time.LocalDateTime.of(2024, 6, 15, 10, 45)
        val clickedDate = java.time.LocalDate.of(2024, 6, 16)
        val wideZoom = DesktopGraphUtils.zoomFactorForStage(ZoomStage.WIDE)
        val fromTightZoom = dayClickConfig(
            stubConfig.copy(zoomFactor = 0f),
            clickedDate,
            emptyList(),
            DayClickResolver.DayTapZone.MAIN_COLUMN,
            now,
        )
        val fromWideZoom = dayClickConfig(
            stubConfig.copy(zoomFactor = 1f),
            clickedDate,
            emptyList(),
            DayClickResolver.DayTapZone.MAIN_COLUMN,
            now,
        )

        assertEquals(wideZoom, fromTightZoom.zoomFactor)
        assertEquals(wideZoom, fromWideZoom.zoomFactor)
        assertEquals(ViewMode.TEMPERATURE, fromTightZoom.viewMode)

        val alignedCenter = WeatherTimeUtils.alignToNearestHourHalfUp(
            now.plusHours(fromTightZoom.hourlyOffset.toLong()),
        )
        // The tap centers the clicked day's noon and keeps the WIDE window's 12-back/6-forward split:
        // center is 3pm, framing 3am..9pm with noon at exactly 50% width.
        val wide = ZoomStage.WIDE.window()
        val start = alignedCenter.minusHours(wide.backHours)
        val end = alignedCenter.plusHours(wide.forwardHours)
        assertEquals(clickedDate.atTime(3, 0), start)
        assertEquals(clickedDate.atTime(21, 0), end)
        assertEquals(clickedDate.atTime(12, 0), start.plusHours((wide.backHours + wide.forwardHours) / 2))
    }

    /** Minimal [DesktopDailyDay] for routing tests; only icon + precip carry the decision. */
    private fun routingDay(
        date: java.time.LocalDate,
        iconName: String,
        forecastPrecip: Int?,
        snapshotPrecip: Int? = null,
    ) = DesktopDailyDay(
        date = date,
        label = "Today",
        forecast = DailyForecast(
            date = date.toString(),
            highTemp = 70f,
            lowTemp = 50f,
            condition = "n/a",
            precipProbability = forecastPrecip,
        ),
        actual = null,
        snapshot = snapshotPrecip?.let {
            DailyForecastSnapshot(
                date = date.toString(),
                highTemp = 70f,
                lowTemp = 50f,
                condition = "n/a",
                precipProbability = it,
                fetchedAt = 0L,
            )
        },
        solidHigh = null, solidLow = null, forecastHigh = null, forecastLow = null,
        barTopHigh = null,
        ghostHigh = null, snapshotHigh = null, snapshotLow = null,
        iconCondition = null, iconName = iconName,
        isToday = true, isPast = false, cloudCoverRatio = null,
        dailyRainLabelText = null, nightRainLabelText = null,
        dayPrecipProbability = null, nightPrecipProbability = null, daysFromToday = 0,
        isClimateNormal = false,
        solidIsForecastFallback = false,
    )

    @Test
    fun testDayClickRoutesLikeAndroid() {
        val date = java.time.LocalDate.now()
        val rain = WeatherConditionResolver.IC_RAIN
        val cloudy = WeatherConditionResolver.IC_CLOUDY
        val main = DayClickResolver.DayTapZone.MAIN_COLUMN
        val bottom = DayClickResolver.DayTapZone.BOTTOM_ICON

        assertEquals(
            ViewMode.PRECIPITATION,
            dayClickConfig(stubConfig, date, listOf(routingDay(date, rain, forecastPrecip = 16)), main).viewMode,
        )
        assertEquals(
            ViewMode.TEMPERATURE,
            dayClickConfig(stubConfig, date, listOf(routingDay(date, rain, forecastPrecip = 15)), main).viewMode,
        )
        assertEquals(
            ViewMode.TEMPERATURE,
            dayClickConfig(stubConfig, date, listOf(routingDay(date, cloudy, forecastPrecip = 90)), main).viewMode,
        )
        assertEquals(
            ViewMode.PRECIPITATION,
            dayClickConfig(
                stubConfig,
                date,
                listOf(routingDay(date, rain, forecastPrecip = null, snapshotPrecip = 40)),
                main,
            ).viewMode,
        )
        assertEquals(
            ViewMode.CLOUD_COVER,
            dayClickConfig(stubConfig, date, listOf(routingDay(date, cloudy, forecastPrecip = 0)), bottom).viewMode,
        )
    }

    @Test
    fun testDayClickPreservesZoomWhenNotEnteringFromDaily() {
        val date = java.time.LocalDate.now()
        val hourlyConfig = stubConfig.copy(viewMode = ViewMode.TEMPERATURE, zoomFactor = 0.55f)
        val result = dayClickConfig(
            hourlyConfig,
            date,
            listOf(routingDay(date, WeatherConditionResolver.IC_CLEAR, forecastPrecip = 0)),
            DayClickResolver.DayTapZone.MAIN_COLUMN,
        )
        assertEquals(0.55f, result.zoomFactor)
    }

    @Test
    fun `clicking the failure pill shows the error details, with no dismissal`() {
        val details = com.weatherwidget.data.remote.SourceErrorDetails.build(
            com.weatherwidget.data.remote.SourceErrorDetails.Facts(
                failureCount = 3,
                lastErrorCode = "HTTP_401",
                lastFailureMs = System.currentTimeMillis() - 60_000L,
                lastFailureDetail = "Google Weather fetch failed (/currentConditions:lookup): status 401. Detail: " +
                    """{"error":{"code":401,"message":"API key not valid."}}""",
                productQuota = { null },
                rateLimit = null,
                lastSuccessMs = System.currentTimeMillis() - 3_600_000L,
            ),
            null,
            System.currentTimeMillis(),
        )!!
        var settingsOpened = 0
        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig,
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(System.currentTimeMillis()),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = { settingsOpened++ },
                onOpenCurrentObservations = {},
                currentTempFetchError = "GOOGLE WEATHER UPDATES FAILING\n401 Unauthorized",
                currentTempFetchPill = DesktopFailurePill("Google Weather", "HTTP_401", System.currentTimeMillis() - 60_000L),
                currentTempFetchDetails = details,
            )
        }

        composeTestRule.onNodeWithTag("failure_pill").performClick()
        composeTestRule.onNodeWithTag("failure_details").assertExists()
        composeTestRule.onNodeWithText("GOOGLE WEATHER UPDATES FAILING").assertExists()
        composeTestRule.onNodeWithText("API key not valid.").assertExists()
        composeTestRule.onNodeWithText("/currentConditions:lookup").assertExists()
        composeTestRule.onNodeWithText("Failures in a row").assertExists()
        composeTestRule.onNodeWithText("Last successful update").assertExists()
        composeTestRule.onNodeWithText("×").assertDoesNotExist()

        composeTestRule.onNodeWithTag("failure_details_response").assertDoesNotExist()
        composeTestRule.onNodeWithTag("failure_details_toggle_response").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("failure_details_response").assertExists()

        composeTestRule.onNodeWithTag("failure_details_api_keys").performScrollTo().performClick()
        assertEquals(1, settingsOpened)

        composeTestRule.onNodeWithTag("failure_details_close").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("failure_details").assertDoesNotExist()
        composeTestRule.onNodeWithTag("failure_pill").assertExists()
    }

    @Test
    fun testRadarUpdateRefreshesHeaderMidMinuteViaDataUpdateCount() {
        val now = System.currentTimeMillis()
        var updatedConfig: DesktopConfig? = null
        var dataUpdateCount by mutableStateOf(0)
        // Start dry so clicking the header icon opens TEMPERATURE.
        DesktopRadarNow.store.write(
            com.weatherwidget.shared.observations.RadarNowSample(stubConfig.lat, stubConfig.lon, now, 255, 255, 255, 0),
        )
        try {
            composeTestRule.setContent {
                WidgetPopup(
                    config = stubConfig,
                    forecast = stubForecast,
                    dataStatus = com.weatherwidget.data.model.DataStatus.Live(now),
                    dataUpdateCount = dataUpdateCount,
                    onUpdateLocation = {},
                    onUpdateConfig = { updatedConfig = it },
                    onOpenSettings = {},
                    onOpenCurrentObservations = {},
                )
            }

            composeTestRule.onNodeWithTag("header_weather_icon").performClick()
            assertEquals(ViewMode.TEMPERATURE, updatedConfig?.viewMode)

            // Daemon writes a wet radar sample mid-minute and bumps dataUpdateCount without changing forecast.raw.
            DesktopRadarNow.store.write(
                com.weatherwidget.shared.observations.RadarNowSample(stubConfig.lat, stubConfig.lon, now, 14, 206, 20, 255, areaEcho = true),
            )
            dataUpdateCount++
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("header_weather_icon").performClick()
            assertEquals(ViewMode.PRECIPITATION, updatedConfig?.viewMode)
        } finally {
            DesktopRadarNow.store.write(
                com.weatherwidget.shared.observations.RadarNowSample(stubConfig.lat, stubConfig.lon, now, 255, 255, 255, 0),
            )
        }
    }

    @Test
    fun testHoveringFetchDotAgeShowsExplanationAndYieldsToDot() {
        val zone = java.time.ZoneId.systemDefault()
        val now = java.time.LocalDateTime.of(2026, 12, 6, 10, 40).atZone(zone).toInstant().toEpochMilli()
        val ksjcObsAt = now - 20 * 60 * 1000L // 10:20 am (farther, low weight)
        val knuqObsAt = now - 25 * 60 * 1000L // 10:15 am (closer, dominant -> "25m")
        val fetchedAt = now - 4 * 60 * 1000L // 10:36 am
        val nextObsAt = now + (6 * 60 + 15) * 1000L // 10:46:15 am -> in 6m 15s
        val schedule = com.weatherwidget.shared.util.FetchScheduleSnapshot(
            observationNextAtMs = nextObsAt,
            observationPaused = false,
        )
        var ageBounds: androidx.compose.ui.geometry.Rect? = null
        var dotCenter: androidx.compose.ui.geometry.Offset? = null

        composeTestRule.setContent {
            TemperatureGraph(
                hourly = (-3..4).map { offset ->
                    val hourMs = java.time.LocalDateTime.of(2026, 12, 6, 10 + offset, 0)
                        .atZone(zone).toInstant().toEpochMilli()
                    HourlyForecast(hourMs, 50f + offset * 2f, "Clear", source = WeatherSource.NWS.id)
                },
                currentTemp = 52f,
                appliedDelta = 0.3f,
                currentObservedAt = knuqObsAt,
                observations = listOf(
                    ObservationReading(
                        stationId = "KNUQ",
                        stationName = "Moffett Field",
                        timestamp = knuqObsAt,
                        temperature = 51.8f,
                        condition = "Clear",
                        locationLat = 37.4220,
                        locationLon = -122.0841,
                        distanceKm = 3.8f,
                        api = WeatherSource.NWS.id,
                        fetchedAt = fetchedAt,
                    ),
                    ObservationReading(
                        stationId = "KSJC",
                        stationName = "San Jose Airport",
                        timestamp = ksjcObsAt,
                        temperature = 51.8f,
                        condition = "Clear",
                        locationLat = 37.4220,
                        locationLon = -122.0841,
                        distanceKm = 15.9f,
                        api = WeatherSource.NWS.id,
                        fetchedAt = fetchedAt,
                    ),
                ),
                displaySourceId = WeatherSource.NWS.id,
                latitude = 37.4220,
                longitude = -122.0841,
                zoomFactor = 0.0f, // zoomed-in (<= 12h span) so "25m" is drawn
                modifier = Modifier.size(640.dp, 360.dp).testTag("temp_graph_host"),
                useCelsius = false,
                nowMs = now,
                onFetchDotAgePlaced = { bounds, dot ->
                    ageBounds = bounds
                    dotCenter = dot
                },
                fetchSchedule = schedule,
            )
        }

        composeTestRule.waitForIdle()
        val rect = requireNotNull(ageBounds) { "Expected 25m age label to be placed in zoomed-in graph" }
        val dot = requireNotNull(dotCenter) { "Expected fetch dot to be placed in zoomed-in graph" }
        assertTrue("Expected unobstructed 25m age label ($rect) above fetch dot ($dot)", rect.bottom < dot.y)

        composeTestRule.onNodeWithTag(FETCH_DOT_AGE_POPUP_TAG).assertDoesNotExist()
        composeTestRule.onNodeWithTag(NOW_DOT_POPUP_TAG).assertDoesNotExist()

        // Hover over the "25m" label: explanation popup names dominant KNUQ and dot card stays hidden.
        composeTestRule.onNodeWithTag("temp_graph_host").performMouseInput {
            moveTo(rect.center)
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag(FETCH_DOT_AGE_POPUP_TAG).assertIsDisplayed()
        composeTestRule.onNodeWithText("Observation age: 25m", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("System time 10:40 am \u2212 Observed 10:15 am = 25m", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("Last fetched: 10:36 am (does not affect this calculation)", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("Next observation fetch: 10:46:15 am (in 6m 15s)", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("dominant station (KNUQ)", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag(NOW_DOT_POPUP_TAG).assertDoesNotExist()

        // Move onto the dot: dot card appears and age explanation disappears.
        composeTestRule.onNodeWithTag("temp_graph_host").performMouseInput {
            moveTo(dot)
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag(FETCH_DOT_AGE_POPUP_TAG).assertDoesNotExist()
        composeTestRule.onNodeWithTag(NOW_DOT_POPUP_TAG).assertIsDisplayed()

        // Move away: both overlays disappear.
        composeTestRule.onNodeWithTag("temp_graph_host").performMouseInput {
            moveTo(androidx.compose.ui.geometry.Offset(5f, 5f))
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag(FETCH_DOT_AGE_POPUP_TAG).assertDoesNotExist()
        composeTestRule.onNodeWithTag(NOW_DOT_POPUP_TAG).assertDoesNotExist()
    }

    @Test
    fun testHoveringForecastDeltaLabelShowsCalculationExplanationAndClearsOnExit() {
        val zone = java.time.ZoneId.systemDefault()
        fun ms(hour: Int, minute: Int = 0) =
            java.time.LocalDateTime.of(2026, 12, 9, hour, minute).atZone(zone).toInstant().toEpochMilli()

        val now = ms(10, 16)
        val obsAt = ms(9, 55)
        val early = ms(7, 11)
        val late = ms(10, 8)
        val hourly = listOf(
            HourlyForecast(ms(6), 44.0f, "Clear", source = WeatherSource.TOMORROW_IO.id, fetchedAt = early),
            HourlyForecast(ms(7), 41.85f, "Clear", source = WeatherSource.TOMORROW_IO.id, fetchedAt = early),
            HourlyForecast(ms(8), 42.48f, "Clear", source = WeatherSource.TOMORROW_IO.id, fetchedAt = early),
            HourlyForecast(ms(9), 48.63f, "Clear", source = WeatherSource.TOMORROW_IO.id, fetchedAt = early),
            HourlyForecast(ms(10), 54.36f, "Clear", source = WeatherSource.TOMORROW_IO.id, fetchedAt = early),
            HourlyForecast(ms(11), 56.07f, "Clear", source = WeatherSource.TOMORROW_IO.id, fetchedAt = late),
            HourlyForecast(ms(12), 58.48f, "Clear", source = WeatherSource.TOMORROW_IO.id, fetchedAt = late),
            HourlyForecast(ms(13), 60.84f, "Clear", source = WeatherSource.TOMORROW_IO.id, fetchedAt = late),
            HourlyForecast(ms(14), 62.44f, "Clear", source = WeatherSource.TOMORROW_IO.id, fetchedAt = late),
            HourlyForecast(ms(15), 61.92f, "Clear", source = WeatherSource.TOMORROW_IO.id, fetchedAt = late),
        )
        val observations = listOf(
            ObservationReading(
                stationId = "KNUQ",
                stationName = "Moffett Field",
                timestamp = obsAt,
                temperature = 55.07f,
                condition = "Clear",
                locationLat = 37.4166,
                locationLon = -122.0889,
                distanceKm = 3.8f,
                api = WeatherSource.NWS.id,
                fetchedAt = now - 2 * 60_000L,
            ),
        )
        val prevPref = com.weatherwidget.shared.observations.ActualsProviderResolver.preferenceSource()
        com.weatherwidget.shared.observations.ActualsProviderResolver.installPreferenceSource { src ->
            if (src == WeatherSource.TOMORROW_IO) WeatherSource.NWS else null
        }
        try {
            val resolved = com.weatherwidget.widget.CurrentTempRun.run(
                hourly = hourly,
                observations = observations,
                displaySource = WeatherSource.TOMORROW_IO,
                latitude = 37.4166,
                longitude = -122.0889,
                nowMs = now,
                personalStationWeight = 1.0,
                zoneId = zone,
            )
            assertEquals(1.19f, resolved.appliedDelta!!, 0.03f)

            var deltaOutcome: com.weatherwidget.shared.graph.ForecastDeltaLabel.Outcome? = null
            var dotCenter: androidx.compose.ui.geometry.Offset? = null

            composeTestRule.setContent {
                TemperatureGraph(
                    hourly = hourly,
                    currentTemp = resolved.displayTemp,
                    currentObservedAt = resolved.observedAt,
                    appliedDelta = resolved.appliedDelta,
                    currentObservedTemp = resolved.observedTemp,
                    forecastTempAtObservation = resolved.forecastTempAtObservation,
                    forecastAnchorTimeMs = resolved.forecastAnchorTimeMs,
                    observations = observations,
                    displaySourceId = WeatherSource.TOMORROW_IO.id,
                    latitude = 37.4166,
                    longitude = -122.0889,
                    zoomFactor = 0.25f,
                    modifier = Modifier.size(720.dp, 420.dp).testTag("temp_graph_delta_host"),
                    useCelsius = false,
                    nowMs = now,
                    onForecastDeltaPlaced = { deltaOutcome = it },
                    onFetchDotAgePlaced = { _, dot -> dotCenter = dot },
                )
            }

            composeTestRule.waitForIdle()
            val outcome = requireNotNull(deltaOutcome) { "Expected forecast delta outcome callback" }
            assertEquals("drawn", outcome.reason)
            assertEquals("+1.2", outcome.valueText)
            val box = requireNotNull(outcome.box) { "Expected placed bounding box for +1.2 from forecast" }
            val dot = requireNotNull(dotCenter) { "Expected fetch dot to be placed" }

            composeTestRule.onNodeWithTag(FORECAST_DELTA_POPUP_TAG).assertDoesNotExist()
            composeTestRule.onNodeWithTag(NOW_DOT_POPUP_TAG).assertDoesNotExist()

            // Hover over "+1.2 from forecast": explanation popup appears with exact arithmetic.
            composeTestRule.onNodeWithTag("temp_graph_delta_host").performMouseInput {
                moveTo(androidx.compose.ui.geometry.Offset((box.left + box.right) / 2f, (box.top + box.bottom) / 2f))
            }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag(FORECAST_DELTA_POPUP_TAG).assertIsDisplayed()
            composeTestRule.onNodeWithText("Forecast delta: +1.2°", substring = true).assertIsDisplayed()
            composeTestRule.onNodeWithText("Observed 55.1° \u2212 Forecast 53.9° = +1.2°", substring = true).assertIsDisplayed()
            composeTestRule.onNodeWithText("Tomorrow.io forecast vs NWS observations", substring = true).assertIsDisplayed()
            composeTestRule.onNodeWithTag(NOW_DOT_POPUP_TAG).assertDoesNotExist()
            composeTestRule.onNodeWithTag(FETCH_DOT_AGE_POPUP_TAG).assertDoesNotExist()

            // Move onto the dot: dot card replaces the delta explanation cleanly.
            composeTestRule.onNodeWithTag("temp_graph_delta_host").performMouseInput {
                moveTo(dot)
            }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag(FORECAST_DELTA_POPUP_TAG).assertDoesNotExist()
            composeTestRule.onNodeWithTag(NOW_DOT_POPUP_TAG).assertIsDisplayed()

            // Move away: all overlays disappear.
            composeTestRule.onNodeWithTag("temp_graph_delta_host").performMouseInput {
                moveTo(androidx.compose.ui.geometry.Offset(5f, 5f))
            }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag(FORECAST_DELTA_POPUP_TAG).assertDoesNotExist()
            composeTestRule.onNodeWithTag(NOW_DOT_POPUP_TAG).assertDoesNotExist()
        } finally {
            com.weatherwidget.shared.observations.ActualsProviderResolver.installPreferenceSource(prevPref)
        }
    }

    @Test
    fun testFallingActualCurvePlacesFetchDotAgeBelowDot() {
        val zone = java.time.ZoneId.systemDefault()
        val now = java.time.LocalDateTime.of(2026, 12, 9, 7, 22).atZone(zone).toInstant().toEpochMilli()
        val obsAt = java.time.LocalDateTime.of(2026, 12, 9, 6, 55).atZone(zone).toInstant().toEpochMilli()
        val prevObsAt = java.time.LocalDateTime.of(2026, 12, 9, 6, 35).atZone(zone).toInstant().toEpochMilli()
        val earlierObsAt = java.time.LocalDateTime.of(2026, 12, 9, 5, 35).atZone(zone).toInstant().toEpochMilli()
        val fetchedAt = now - 2 * 60 * 1000L
        var ageBounds: androidx.compose.ui.geometry.Rect? = null
        var dotCenter: androidx.compose.ui.geometry.Offset? = null

        composeTestRule.setContent {
            TemperatureGraph(
                hourly = listOf(
                    5 to 43.0f,
                    6 to 43.0f,
                    7 to 42.0f,
                    8 to 44.0f,
                    9 to 49.0f,
                ).map { (hour, temp) ->
                    val hourMs = java.time.LocalDateTime.of(2026, 12, 9, hour, 0)
                        .atZone(zone).toInstant().toEpochMilli()
                    HourlyForecast(hourMs, temp, "Clear", source = WeatherSource.NWS.id)
                },
                currentTemp = 43.2f,
                appliedDelta = 1.1f,
                currentObservedAt = obsAt,
                observations = listOf(
                    ObservationReading(
                        stationId = "KNUQ",
                        stationName = "Moffett Field",
                        timestamp = earlierObsAt,
                        temperature = 47.0f,
                        condition = "Clear",
                        locationLat = 37.4220,
                        locationLon = -122.0841,
                        distanceKm = 3.8f,
                        api = WeatherSource.NWS.id,
                        fetchedAt = fetchedAt,
                    ),
                    ObservationReading(
                        stationId = "KNUQ",
                        stationName = "Moffett Field",
                        timestamp = prevObsAt,
                        temperature = 46.8f,
                        condition = "Clear",
                        locationLat = 37.4220,
                        locationLon = -122.0841,
                        distanceKm = 3.8f,
                        api = WeatherSource.NWS.id,
                        fetchedAt = fetchedAt,
                    ),
                    ObservationReading(
                        stationId = "KNUQ",
                        stationName = "Moffett Field",
                        timestamp = obsAt,
                        temperature = 43.2f,
                        condition = "Clear",
                        locationLat = 37.4220,
                        locationLon = -122.0841,
                        distanceKm = 3.8f,
                        api = WeatherSource.NWS.id,
                        fetchedAt = fetchedAt,
                    ),
                ),
                displaySourceId = WeatherSource.NWS.id,
                latitude = 37.4220,
                longitude = -122.0841,
                zoomFactor = 0.0f,
                modifier = Modifier.size(640.dp, 480.dp).testTag("temp_graph_host"),
                useCelsius = false,
                nowMs = now,
                onFetchDotAgePlaced = { bounds, dot ->
                    ageBounds = bounds
                    dotCenter = dot
                },
            )
        }

        composeTestRule.waitForIdle()
        val rect = requireNotNull(ageBounds) { "Expected 27m age label to be placed in zoomed-in graph" }
        val dot = requireNotNull(dotCenter) { "Expected fetch dot to be placed in zoomed-in graph" }
        assertTrue(
            "Expected 27m age label ($rect) to flip below fetch dot ($dot) when actual curve falls steeply into it",
            rect.top > dot.y,
        )
    }

    @Test
    fun testHoveringHeaderSourceLabelDoesNotShowSchedulePopup() {
        val zone = java.time.ZoneId.systemDefault()
        val now = java.time.LocalDateTime.of(2026, 12, 6, 10, 40, 0).atZone(zone).toInstant().toEpochMilli()
        val nextObsAt = java.time.LocalDateTime.of(2026, 12, 6, 10, 46, 15).atZone(zone).toInstant().toEpochMilli()
        val nextForecastAt = java.time.LocalDateTime.of(2026, 12, 6, 18, 15, 30).atZone(zone).toInstant().toEpochMilli()
        val schedule = com.weatherwidget.shared.util.FetchScheduleSnapshot(
            observationNextAtMs = nextObsAt,
            observationPaused = false,
            forecastNextAtMs = nextForecastAt,
            forecastNextSourceId = WeatherSource.NWS.id,
            forecastNextBySourceMs = mapOf(WeatherSource.NWS.id to nextForecastAt),
        )

        composeTestRule.setContent {
            WidgetPopup(
                config = stubConfig.copy(viewMode = ViewMode.DAILY),
                forecast = stubForecast,
                dataStatus = com.weatherwidget.data.model.DataStatus.Live(now),
                onUpdateLocation = {},
                onUpdateConfig = {},
                onOpenSettings = {},
                onOpenCurrentObservations = {},
                nowOverrideMs = now,
                fetchSchedule = schedule,
            )
        }

        composeTestRule.onNodeWithTag("header_source_label").performMouseInput {
            enter(center)
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("header_source_schedule_popup").assertDoesNotExist()
        composeTestRule.onNodeWithText("Next: 10:46:15 am", substring = true).assertDoesNotExist()
        composeTestRule.onNodeWithText("Click to switch source", substring = true).assertDoesNotExist()
    }

    @Test
    fun testClickingDominantStationOpensNwsPageInWideAndZoomedViewsAndIgnoresNonNwsActuals() {
        val zone = java.time.ZoneId.systemDefault()
        val now = java.time.LocalDateTime.of(2026, 12, 14, 8, 10).atZone(zone).toInstant().toEpochMilli()
        val obsAt = java.time.LocalDateTime.of(2026, 12, 14, 7, 55).atZone(zone).toInstant().toEpochMilli()
        val hourly = (-6..18).map { offset ->
            val t = java.time.LocalDateTime.of(2026, 12, 14, 8, 0).plusHours(offset.toLong())
                .atZone(zone).toInstant().toEpochMilli()
            HourlyForecast(
                dateTime = t,
                temperature = 45.0f + (offset % 4) * 1.5f,
                condition = "Clear",
                source = WeatherSource.TOMORROW_IO.id,
                fetchedAt = t - 2 * 3_600_000L,
            )
        }
        val nwsObservations = listOf(
            ObservationReading(
                stationId = "KNUQ",
                stationName = "Moffett Field",
                timestamp = obsAt,
                temperature = 42.8f,
                condition = "Clear",
                locationLat = 37.4166,
                locationLon = -122.0889,
                distanceKm = 3.8f,
                api = WeatherSource.NWS.id,
                fetchedAt = now - 2 * 60_000L,
            ),
        )
        val metarObservations = listOf(
            nwsObservations.first().copy(api = WeatherSource.METAR.id),
        )

        val prevPref = com.weatherwidget.shared.observations.ActualsProviderResolver.preferenceSource()
        try {
            // 1. Wide (default) view with Tomorrow.io forecast borrowing NWS actuals -> clicking label opens NWS page.
            com.weatherwidget.shared.observations.ActualsProviderResolver.installPreferenceSource { src ->
                if (src == WeatherSource.TOMORROW_IO) WeatherSource.NWS else null
            }
            val openedUrls = mutableListOf<String>()
            var zoomToggleCount = 0
            var placedBox: com.weatherwidget.shared.graph.GraphRect? = null
            var placedUrl: String? = null
            val activeZoom = androidx.compose.runtime.mutableStateOf(DesktopGraphUtils.DEFAULT_ZOOM_FACTOR)
            val activeObs = androidx.compose.runtime.mutableStateOf(nwsObservations)

            composeTestRule.setContent {
                TemperatureGraph(
                    hourly = hourly,
                    currentTemp = 42.8f,
                    currentObservedAt = obsAt,
                    appliedDelta = -2.2f,
                    observations = activeObs.value,
                    displaySourceId = WeatherSource.TOMORROW_IO.id,
                    latitude = 37.4166,
                    longitude = -122.0889,
                    zoomFactor = activeZoom.value,
                    modifier = Modifier.size(720.dp, 420.dp).testTag("temp_graph_dominant_link_host"),
                    useCelsius = false,
                    nowMs = now,
                    onToggleZoom = { zoomToggleCount++ },
                    onDominantStationPlaced = { box, url ->
                        placedBox = box
                        placedUrl = url
                    },
                    onOpenStationUrl = { openedUrls += it },
                )
            }

            composeTestRule.waitForIdle()
            val wideBox = requireNotNull(placedBox) { "Expected dominant station label box in wide view" }
            assertEquals("https://www.weather.gov/wrh/timeseries?site=KNUQ", placedUrl)

            composeTestRule.onNodeWithTag("temp_graph_dominant_link_host").performMouseInput {
                click(androidx.compose.ui.geometry.Offset((wideBox.left + wideBox.right) / 2f, (wideBox.top + wideBox.bottom) / 2f))
            }
            composeTestRule.waitForIdle()
            assertEquals(listOf("https://www.weather.gov/wrh/timeseries?site=KNUQ"), openedUrls)
            assertEquals("Clicking dominant station label must not toggle zoom", 0, zoomToggleCount)

            // 2. Zoomed-in view with NWS actuals -> clicking label also opens NWS page without toggling zoom.
            activeZoom.value = 0.25f
            composeTestRule.waitForIdle()
            val zoomedBox = requireNotNull(placedBox) { "Expected dominant station label box in zoomed-in view" }
            assertEquals("https://www.weather.gov/wrh/timeseries?site=KNUQ", placedUrl)
            composeTestRule.onNodeWithTag("temp_graph_dominant_link_host").performMouseInput {
                click(androidx.compose.ui.geometry.Offset((zoomedBox.left + zoomedBox.right) / 2f, (zoomedBox.top + zoomedBox.bottom) / 2f))
            }
            composeTestRule.waitForIdle()
            assertEquals(2, openedUrls.size)
            assertEquals("https://www.weather.gov/wrh/timeseries?site=KNUQ", openedUrls.last())
            assertEquals(0, zoomToggleCount)

            // 3. Non-NWS actuals (METAR) -> label is drawn, historyUrl is null, clicking falls through to zoom.
            com.weatherwidget.shared.observations.ActualsProviderResolver.installPreferenceSource { src ->
                if (src == WeatherSource.TOMORROW_IO) WeatherSource.METAR else null
            }
            activeObs.value = metarObservations
            composeTestRule.waitForIdle()
            val metarBox = requireNotNull(placedBox) { "Expected dominant station label box under METAR actuals" }
            assertNull("Non-NWS actuals must not produce a station URL", placedUrl)
            composeTestRule.onNodeWithTag("temp_graph_dominant_link_host").performMouseInput {
                click(androidx.compose.ui.geometry.Offset((metarBox.left + metarBox.right) / 2f, (metarBox.top + metarBox.bottom) / 2f))
            }
            composeTestRule.waitForIdle()
            assertEquals("METAR click must not open a URL", 2, openedUrls.size)
            assertEquals("METAR click must fall through to onToggleZoom", 1, zoomToggleCount)
        } finally {
            com.weatherwidget.shared.observations.ActualsProviderResolver.installPreferenceSource(prevPref)
        }
    }
}
