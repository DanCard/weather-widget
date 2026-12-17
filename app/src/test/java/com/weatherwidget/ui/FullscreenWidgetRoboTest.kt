package com.weatherwidget.ui

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.FetchDotLabel
import com.weatherwidget.shared.graph.GraphPopupPositioner
import com.weatherwidget.shared.graph.TemperatureOverlayLogic
import com.weatherwidget.shared.graph.ZoomStage
import com.weatherwidget.shared.util.FetchScheduleSnapshot
import com.weatherwidget.test.category.MediumDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.widget.AndroidFetchScheduleReader
import com.weatherwidget.widget.ViewMode
import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.widget.WidgetWorkScheduler
import com.weatherwidget.widget.handlers.WidgetIntentActionHandler
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(MediumDuration::class)
class FullscreenWidgetRoboTest {

    private lateinit var app: Application
    private lateinit var db: WeatherDatabase
    private val openedControllers = mutableListOf<org.robolectric.android.controller.ActivityController<FullscreenWidgetActivity>>()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        db = TestDatabase.create()
        WeatherDatabase.setDatabaseForTesting(db)
    }

    @After
    fun tearDown() {
        openedControllers.forEach { runCatching { it.pause().stop().destroy() } }
        openedControllers.clear()
        com.weatherwidget.widget.ActiveLocationResolver.clearForTesting(app)
        com.weatherwidget.widget.CurrentTempUpdateScheduler.recordNextChargingObsMs(app, null)
        db.close()
        WeatherDatabase.setIsTesting(false)
    }

    @Test
    fun `FullscreenWidgetActivity has distinct taskAffinity from MainActivity`() {
        val pm = app.packageManager
        val mainInfo = pm.getActivityInfo(ComponentName(app, MainActivity::class.java), 0)
        val fsInfo = pm.getActivityInfo(ComponentName(app, FullscreenWidgetActivity::class.java), 0)
        assertNotEquals(
            "FullscreenWidgetActivity must have its own taskAffinity so One UI does not foreground MainActivity",
            mainInfo.taskAffinity,
            fsInfo.taskAffinity,
        )
    }

    @Test
    fun `MainActivity opens FullscreenWidgetActivity directly and finishes`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("MainActivity should start FullscreenWidgetActivity directly", started)
        assertEquals(FullscreenWidgetActivity::class.java.name, started.component?.className)
        assertTrue("MainActivity should finish immediately after forwarding", activity.isFinishing)
    }

    @Test
    fun `FullscreenOverlayCardBuilder renders station, observation age, and source schedule cards`() {
        val container = FrameLayout(app).apply {
            measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, 1080, 1600)
        }
        val card = LinearLayout(app).apply { orientation = LinearLayout.VERTICAL }
        container.addView(card)

        val nowMs = 1_765_050_000_000L
        val obs = ObservationReading(
            stationId = "KNUQ",
            stationName = "Moffett Federal Airfield",
            temperature = 64.5f,
            condition = "Partly Cloudy",
            timestamp = nowMs - 20 * 60_000L,
            fetchedAt = nowMs - 4 * 60_000L,
            locationLat = 37.42,
            locationLon = -122.08,
            distanceKm = 3.8f,
            stationType = StationType.OFFICIAL,
            api = "NWS",
        )
        val anchor = GraphPopupPositioner.RectPx(200, 300, 220, 320)

        // 1. Station card
        FullscreenOverlayCardBuilder.showStationCard(
            context = app,
            card = card,
            container = container,
            selection = TemperatureOverlayLogic.NowDotStationSelection(true, listOf(obs), 0),
            anchor = anchor,
            useCelsius = false,
            nowMs = nowMs,
        )
        assertEquals(View.VISIBLE, card.visibility)
        assertTrue(collectTexts(card).any { it.contains("Moffett Federal Airfield") })
        assertTrue(collectTexts(card).any { it.contains("64.5") })

        // 2. Observation age card with live countdown
        val schedule = FetchScheduleSnapshot(
            observationNextAtMs = nowMs + 252_000L,
            forecastNextAtMs = nowMs + 3_600_000L,
            forecastNextSourceId = "NWS",
            forecastNextBySourceMs = mapOf("NWS" to nowMs + 3_600_000L),
            updatedAtMs = nowMs,
        )
        val details = FetchDotLabel.ageDetails(
            observedAtMs = nowMs - 20 * 60_000L,
            nowMs = nowMs,
            newestStations = listOf("KNUQ"),
            fetchedAtMs = nowMs - 4 * 60_000L,
        )!!
        FullscreenOverlayCardBuilder.showAgeExplanationCard(
            context = app,
            card = card,
            container = container,
            details = details,
            schedule = schedule,
            anchor = anchor,
            nowMs = nowMs,
        )
        val ageTexts = collectTexts(card)
        assertTrue("expected age title in $ageTexts", ageTexts.any { it.contains("20m") })
        assertTrue("expected countdown with seconds in $ageTexts", ageTexts.any { it.contains("4m 12s") })

        // 3. Header source schedule card
        FullscreenOverlayCardBuilder.showSourceScheduleCard(
            context = app,
            card = card,
            container = container,
            source = WeatherSource.NWS,
            lastObservationFetchedAtMs = nowMs - 4 * 60_000L,
            lastForecastFetchedAtMs = nowMs - 30 * 60_000L,
            schedule = schedule,
            canSwitchSource = true,
            nowMs = nowMs,
        )
        val schedTexts = collectTexts(card)
        assertTrue("expected source title in $schedTexts", schedTexts.any { it.contains("NWS") })
        assertTrue("expected obs countdown in $schedTexts", schedTexts.any { it.contains("4m 12s") })
        assertTrue("expected forecast countdown in $schedTexts", schedTexts.any { it.contains("1h 0m 0s") })

        // 4. Forecast delta explanation card
        val deltaDetails = com.weatherwidget.shared.graph.ForecastDeltaLabel.deltaDetails(
            deltaF = -0.5f,
            observedTempF = 55.5f,
            forecastTempF = 56.0f,
            observedAtMs = nowMs - 15 * 60_000L,
            forecastSourceName = "Tomorrow.io",
            actualsSourceName = "NWS",
            useCelsius = false,
            forecastAnchorTimeMs = nowMs + 45 * 60_000L,
        )!!
        FullscreenOverlayCardBuilder.showForecastDeltaCard(
            context = app,
            card = card,
            container = container,
            details = deltaDetails,
            anchor = anchor,
            accentColorArgb = 0xFF6BC5E8.toInt(),
        )
        val deltaTexts = collectTexts(card)
        assertTrue("expected delta title in $deltaTexts", deltaTexts.any { it.contains("Forecast delta: -0.5°") })
        assertTrue("expected delta calculation in $deltaTexts", deltaTexts.any { it.contains("Observed 55.5° \u2212 Forecast 56.0° = -0.5°") })
        assertTrue("expected source context in $deltaTexts", deltaTexts.any { it.contains("Tomorrow.io forecast vs NWS observations") })
        assertTrue("expected anchor note in $deltaTexts", deltaTexts.any { it.contains("anchored to newer") })
    }

    @Test
    fun `AndroidFetchScheduleReader folds forecast due map and source retry into FetchScheduleSnapshot`() = runBlocking {
        val nowMs = System.currentTimeMillis()
        val stateManager = WidgetStateManager(app)
        val repo = mockk<com.weatherwidget.data.repository.WeatherRepository>()
        coEvery { repo.forecastDueBySource(any(), any(), any()) } returns mapOf(
            "NWS" to nowMs + 7_200_000L,
            "WEATHER_API" to nowMs + 3_600_000L,
        )
        val retryAt = nowMs + 900_000L
        stateManager.armSourceRetry(
            WeatherSource.NWS,
            com.weatherwidget.shared.util.SourceRetry.Pending(atMs = retryAt, delayMs = 900_000L, attempt = 1),
        )

        val snapshot = AndroidFetchScheduleReader.read(
            context = app,
            repository = repo,
            widgetStateManager = stateManager,
            latitude = 37.42,
            longitude = -122.08,
            nowMs = nowMs,
        )
        // Earlier retry overrides NWS's 2h cadence due time
        assertEquals(retryAt, snapshot.forecastNextAtFor("NWS"))
        assertEquals(nowMs + 3_600_000L, snapshot.forecastNextAtFor("WEATHER_API"))
    }

    @Test
    fun `FullscreenWidgetActivity picks up source changed in Forecast Comparison on resume and via late async persist`() {
        val widgetId = 392
        val stateManager = WidgetStateManager(app)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.WEATHER_API, WeatherSource.OPEN_METEO))
        stateManager.setCurrentDisplaySource(widgetId, WeatherSource.NWS)

        val controller = buildFullscreenActivity(
            FullscreenWidgetActivity.intent(app, appWidgetId = widgetId, source = WeatherSource.NWS),
        )
        val activity = controller.get()
        controller.create().start().resume().visible()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(WeatherSource.NWS, activity.displaySource)

        // Simulate opening Forecast Comparison (pauses Fullscreen), switching API there, and returning.
        controller.pause()
        stateManager.setCurrentDisplaySource(widgetId, WeatherSource.WEATHER_API)
        controller.resume()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals(WeatherSource.WEATHER_API, activity.displaySource)
        assertEquals(
            WeatherSource.WEATHER_API.shortDisplayName,
            activity.findViewById<TextView>(R.id.fullscreen_source_pill).text.toString(),
        )

        // Simulate fast Back race: DataScreenSourceSwitch finishes persisting on IO after onResume().
        stateManager.setCurrentDisplaySource(widgetId, WeatherSource.OPEN_METEO)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals(WeatherSource.OPEN_METEO, activity.displaySource)
        assertEquals(
            WeatherSource.OPEN_METEO.shortDisplayName,
            activity.findViewById<TextView>(R.id.fullscreen_source_pill).text.toString(),
        )
    }

    @Test
    fun `widgetless FullscreenWidgetActivity syncs source changed through DataScreenSourceSwitch`() = runBlocking {
        val stateManager = WidgetStateManager(app)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.WEATHER_API))
        stateManager.setCurrentDisplaySource(AppWidgetManager.INVALID_APPWIDGET_ID, WeatherSource.NWS)

        val controller = buildFullscreenActivity(
            FullscreenWidgetActivity.intent(app, appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID),
        )
        val activity = controller.get()
        controller.create().start().resume().visible()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(WeatherSource.NWS, activity.displaySource)

        // Simulate ForecastComparisonActivity cycling API when opened from a widgetless Fullscreen.
        controller.pause()
        DataScreenSourceSwitch.launch(
            appContext = app,
            scope = CoroutineScope(Dispatchers.Unconfined),
            appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
            repository = null,
            kind = WidgetIntentActionHandler.SwitchKind.COMPARISON,
            target = WeatherSource.WEATHER_API,
        ).join()
        controller.resume()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals(WeatherSource.WEATHER_API, activity.displaySource)
        assertEquals(
            WeatherSource.WEATHER_API.shortDisplayName,
            activity.findViewById<TextView>(R.id.fullscreen_source_pill).text.toString(),
        )
    }

    @Test
    fun `header right-side buttons widen on Fold-4 inner width and clamp on cover width`() {
        val controller = buildFullscreenActivity(
            FullscreenWidgetActivity.intent(app, appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID),
        )
        val activity = controller.get()
        controller.create().start().resume().visible()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        val density = activity.resources.displayMetrics.density
        val btnHome = activity.findViewById<android.widget.ImageButton>(R.id.fullscreen_btn_home)
        val btnObs = activity.findViewById<android.widget.ImageButton>(R.id.fullscreen_btn_observations)
        val btnGraph = activity.findViewById<TextView>(R.id.fullscreen_btn_graph_selector)
        val btnComp = activity.findViewById<android.widget.ImageButton>(R.id.fullscreen_btn_comparison)
        val pill = activity.findViewById<TextView>(R.id.fullscreen_source_pill)
        val btnSettings = activity.findViewById<android.widget.ImageButton>(R.id.fullscreen_btn_settings)
        val btnClose = activity.findViewById<android.widget.ImageButton>(R.id.fullscreen_btn_close)
        val dateView = activity.findViewById<TextView>(R.id.fullscreen_header_date)
        val tempView = activity.findViewById<TextView>(R.id.fullscreen_current_temp)
        val weatherIcon = activity.findViewById<android.widget.ImageView>(R.id.fullscreen_weather_icon)

        // Simulate hourly header with all 6 right-side icon buttons + source pill visible.
        weatherIcon.visibility = View.VISIBLE
        tempView.text = "59.4°"
        dateView.text = "Mon, Dec 7"
        btnHome.visibility = View.VISIBLE
        btnObs.visibility = View.VISIBLE
        btnGraph.visibility = View.VISIBLE
        btnComp.visibility = View.VISIBLE
        pill.text = "NWS"

        // Unfolded Fold-4 inner width (690 dp): full 52 dp button zones, 10 dp symmetric pill margins, 20 dp icon glyph.
        activity.applyHeaderButtonSpacing(headerWidthPxOverride = (690f * density).toInt())
        val expectedWideZonePx = (52f * density).toInt()
        val expectedHeightPx = (44f * density).toInt()
        val expectedWidePillMarginPx = (10f * density).toInt()
        for (btn in listOf(btnHome, btnObs, btnComp, btnSettings, btnClose)) {
            assertEquals("Wide zone width for ${btn.id}", expectedWideZonePx, btn.layoutParams.width)
            assertEquals("Button height for ${btn.id}", expectedHeightPx, btn.layoutParams.height)
            assertEquals(
                "Icon glyph width remains 20dp",
                (20f * density).toInt(),
                btn.layoutParams.width - btn.paddingLeft - btn.paddingRight,
            )
            assertEquals(
                "Icon glyph height remains 20dp",
                (20f * density).toInt(),
                btn.layoutParams.height - btn.paddingTop - btn.paddingBottom,
            )
        }
        assertEquals(expectedWideZonePx, btnGraph.layoutParams.width)
        val widePillLp = pill.layoutParams as android.view.ViewGroup.MarginLayoutParams
        assertEquals(expectedWidePillMarginPx, widePillLp.marginStart)
        assertEquals(expectedWidePillMarginPx, widePillLp.marginEnd)

        // Narrow Fold-4 cover width (344 dp): clamps smoothly well below 52 dp so date is not crushed.
        activity.applyHeaderButtonSpacing(headerWidthPxOverride = (344f * density).toInt())
        assertTrue(
            "Expected cover-screen button zone <= 28dp, got ${btnSettings.layoutParams.width / density}dp",
            btnSettings.layoutParams.width <= (28f * density).toInt() + 1,
        )
        assertTrue(
            "Expected cover-screen button zone >= 26dp, got ${btnSettings.layoutParams.width / density}dp",
            btnSettings.layoutParams.width >= (26f * density).toInt(),
        )
        val narrowPillLp = pill.layoutParams as android.view.ViewGroup.MarginLayoutParams
        assertTrue(
            "Expected cover-screen pill margin <= 3dp, got ${narrowPillLp.marginStart / density}dp",
            narrowPillLp.marginStart <= (3f * density).toInt() + 1,
        )
        assertEquals(narrowPillLp.marginStart, narrowPillLp.marginEnd)
    }

    @Test
    fun `Theme WeatherWidget is dark and opts out of force-dark inversion`() {
        val controller = buildFullscreenActivity(
            FullscreenWidgetActivity.intent(app, appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID),
        )
        val activity = controller.get()
        controller.create()

        val tv = android.util.TypedValue()
        assertTrue(activity.theme.resolveAttribute(androidx.appcompat.R.attr.isLightTheme, tv, true))
        assertEquals("Theme.WeatherWidget must not report isLightTheme=true", 0, tv.data)

        assertTrue(activity.theme.resolveAttribute(android.R.attr.forceDarkAllowed, tv, true))
        assertEquals("Theme.WeatherWidget must disable forceDarkAllowed", 0, tv.data)
    }

    @Test
    fun `AndroidFetchScheduleReader refreshLight updates observation next time without touching repository`() {
        val nowMs = 1_765_050_000_000L
        val stateManager = WidgetStateManager(app)
        app.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED).apply {
                putExtra(android.os.BatteryManager.EXTRA_PLUGGED, android.os.BatteryManager.BATTERY_PLUGGED_AC)
                putExtra(android.os.BatteryManager.EXTRA_LEVEL, 73)
                putExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
            },
        )
        val initial = FetchScheduleSnapshot(
            observationNextAtMs = nowMs - 5_000L, // due now
            observationPaused = false,
            forecastNextAtMs = nowMs + 3_600_000L,
            forecastNextSourceId = "NWS",
            forecastNextBySourceMs = mapOf("NWS" to nowMs + 3_600_000L),
            updatedAtMs = nowMs - 30_000L,
        )

        val nextObsAt = nowMs + 600_000L
        com.weatherwidget.widget.CurrentTempUpdateScheduler.recordNextChargingObsMs(app, nextObsAt)

        val refreshed = AndroidFetchScheduleReader.refreshLight(
            context = app,
            widgetStateManager = stateManager,
            current = initial,
            nowMs = nowMs,
        )
        assertEquals(nextObsAt, refreshed.observationNextAtMs)
        assertEquals(false, refreshed.observationPaused)
        assertEquals(nowMs + 3_600_000L, refreshed.forecastNextAtFor("NWS"))
        assertEquals(nowMs, refreshed.updatedAtMs)
    }

    @Test
    fun `FullscreenWidgetActivity reloads live on StoredDataVersion bump and refreshes stuck due-now schedule`() = runBlocking {
        val lat = 37.417
        val lon = -122.089
        val nowMs = System.currentTimeMillis()
        val stateManager = WidgetStateManager(app)
        com.weatherwidget.widget.ActiveLocationResolver.persist(app, lat, lon)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS))
        stateManager.setCurrentDisplaySource(AppWidgetManager.INVALID_APPWIDGET_ID, WeatherSource.NWS)

        app.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED).apply {
                putExtra(android.os.BatteryManager.EXTRA_PLUGGED, android.os.BatteryManager.BATTERY_PLUGGED_AC)
                putExtra(android.os.BatteryManager.EXTRA_LEVEL, 73)
                putExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
            },
        )

        val obs1Ts = nowMs - 20 * 60_000L
        val obs1FetchedAt = nowMs - 10 * 60_000L
        db.observationDao().insertAll(
            listOf(
                com.weatherwidget.data.local.ObservationEntity(
                    stationId = "KNUQ",
                    stationName = "Moffett Field",
                    temperature = 44.6f,
                    timestamp = obs1Ts,
                    fetchedAt = obs1FetchedAt,
                    distanceKm = 3.5f,
                    locationLat = lat,
                    locationLon = lon,
                    stationType = StationType.OFFICIAL,
                    api = WeatherSource.NWS.id,
                    condition = "Clear",
                ),
            ),
        )
        // Next observation fetch is already past due when Fullscreen opens (reproduces Fold 4 07:26 & 07:36).
        com.weatherwidget.widget.CurrentTempUpdateScheduler.recordNextChargingObsMs(app, nowMs - 5_000L)

        val controller = buildFullscreenActivity(
            FullscreenWidgetActivity.intent(
                app,
                appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                viewMode = com.weatherwidget.widget.ViewMode.TEMPERATURE,
                source = WeatherSource.NWS,
            ),
        )
        val activity = controller.get()
        activity.appLogDao = db.appLogDao()
        controller.create().start().resume().visible()

        // Wait for initial loadData() to populate `loaded` from real Room SQLite.
        awaitCondition(timeoutMs = 5_000L) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            activity.loadedNewestObservationMs() == obs1Ts
        }

        // Long-press source pill to show HEADER_SOURCE_SCHEDULE overlay -> shows "(due now)".
        activity.findViewById<TextView>(R.id.fullscreen_source_pill).performLongClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val card = activity.findViewById<LinearLayout>(R.id.fullscreen_floating_card)
        assertEquals(View.VISIBLE, card.visibility)
        assertTrue(
            "Expected due-now schedule before fetch completes, got ${collectTexts(card)}",
            collectTexts(card).any { it.contains("due now") },
        )

        // 1. Background charging_loop lands a newer observation and bumps StoredDataVersion while open.
        val obs2Ts = nowMs - 5 * 60_000L
        db.observationDao().insertAll(
            listOf(
                com.weatherwidget.data.local.ObservationEntity(
                    stationId = "KNUQ",
                    stationName = "Moffett Field",
                    temperature = 45.2f,
                    timestamp = obs2Ts,
                    fetchedAt = nowMs,
                    distanceKm = 3.5f,
                    locationLat = lat,
                    locationLon = lon,
                    stationType = StationType.OFFICIAL,
                    api = WeatherSource.NWS.id,
                    condition = "Clear",
                ),
            ),
        )
        com.weatherwidget.shared.util.StoredDataVersion.process.bump("test:current_conditions feed=NWS")

        awaitCondition(timeoutMs = 5_000L) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            activity.loadedNewestObservationMs() == obs2Ts
        }

        val liveLogs = db.appLogDao().getRecentLogs(50).filter { it.tag == com.weatherwidget.shared.util.StoredDataSeen.LOG_TAG }
        assertTrue(
            "Expected SCREEN_RELOAD trigger=live in $liveLogs",
            liveLogs.any { it.message == "screen=fullscreen reason=stored_data_changed trigger=live" },
        )

        // 2. ~1 s later, WeatherWidgetWorker records the next charging_loop schedule (no second bump).
        //    Overlay refresh must immediately pick up the new future countdown instead of staying "(due now)".
        val nextScheduledMs = nowMs + 10 * 60_000L
        com.weatherwidget.widget.CurrentTempUpdateScheduler.recordNextChargingObsMs(app, nextScheduledMs)
        activity.refreshActiveOverlay(nowMs)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val updatedCardTexts = collectTexts(card)
        assertTrue(
            "Expected future countdown after schedule pref updated, got $updatedCardTexts",
            updatedCardTexts.any { it.contains("in 10m 0s") || it.contains("in 9m 59s") },
        )

        // 3. While paused, a StoredDataVersion bump must NOT reload until resumed (then once with trigger=resume).
        controller.pause()
        val obs3Ts = nowMs - 2 * 60_000L
        db.observationDao().insertAll(
            listOf(
                com.weatherwidget.data.local.ObservationEntity(
                    stationId = "KNUQ",
                    stationName = "Moffett Field",
                    temperature = 45.8f,
                    timestamp = obs3Ts,
                    fetchedAt = nowMs + 1_000L,
                    distanceKm = 3.5f,
                    locationLat = lat,
                    locationLon = lon,
                    stationType = StationType.OFFICIAL,
                    api = WeatherSource.NWS.id,
                    condition = "Clear",
                ),
            ),
        )
        com.weatherwidget.shared.util.StoredDataVersion.process.bump("test:while_paused")
        Thread.sleep(200)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("Paused Fullscreen must not reload behind another screen", obs2Ts, activity.loadedNewestObservationMs())

        controller.resume()
        awaitCondition(timeoutMs = 5_000L) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            activity.loadedNewestObservationMs() == obs3Ts
        }
        val resumeLogs = db.appLogDao().getRecentLogs(50).filter { it.tag == com.weatherwidget.shared.util.StoredDataSeen.LOG_TAG }
        assertTrue(
            "Expected SCREEN_RELOAD trigger=resume in $resumeLogs",
            resumeLogs.any { it.message == "screen=fullscreen reason=stored_data_changed trigger=resume" },
        )
    }

    @Test
    fun `tapping forecast delta label in FullscreenWidgetActivity opens explanation card instead of zooming`() = runBlocking {
        val lat = 37.417
        val lon = -122.089
        val nowMs = System.currentTimeMillis()
        val hourMs = (nowMs / 3_600_000L) * 3_600_000L
        val obsTs = nowMs - 10 * 60_000L

        val stateManager = WidgetStateManager(app)
        com.weatherwidget.widget.ActiveLocationResolver.persist(app, lat, lon)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS))
        stateManager.setCurrentDisplaySource(AppWidgetManager.INVALID_APPWIDGET_ID, WeatherSource.NWS)

        // Flat 60.0° forecast and 59.5° observation -> deterministic -0.5 from forecast label.
        val hourlyRows = (-12..24).map { offset ->
            com.weatherwidget.data.local.HourlyForecastEntity(
                dateTime = hourMs + offset * 3_600_000L,
                locationLat = lat,
                locationLon = lon,
                temperature = 60.0f,
                condition = "Clear",
                source = WeatherSource.NWS.id,
                timestampToGroupPredictions = 1L,
                fetchedAt = hourMs - 13 * 3_600_000L,
            )
        }
        db.hourlyForecastDao().insertAll(hourlyRows)
        db.observationDao().insertAll(
            listOf(
                com.weatherwidget.data.local.ObservationEntity(
                    stationId = "KNUQ",
                    stationName = "Moffett Field",
                    temperature = 59.5f,
                    timestamp = obsTs,
                    fetchedAt = nowMs - 2 * 60_000L,
                    distanceKm = 3.5f,
                    locationLat = lat,
                    locationLon = lon,
                    stationType = StationType.OFFICIAL,
                    api = WeatherSource.NWS.id,
                    condition = "Clear",
                ),
            ),
        )

        val controller = buildFullscreenActivity(
            FullscreenWidgetActivity.intent(
                app,
                appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                viewMode = com.weatherwidget.widget.ViewMode.TEMPERATURE,
                source = WeatherSource.NWS,
                zoomStage = com.weatherwidget.shared.graph.ZoomStage.NARROW,
            ),
        )
        val activity = controller.get()
        activity.appLogDao = db.appLogDao()
        controller.create().start().resume().visible()

        // Give the graph container real pixel dimensions (Fold-4 inner screen size) so renderTemperatureView draws.
        val root = activity.findViewById<View>(android.R.id.content)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 1080, 1400)

        awaitCondition(timeoutMs = 5_000L) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            activity.forecastDeltaBounds() != null
        }

        val bounds = requireNotNull(activity.forecastDeltaBounds())
        val initialZoom = activity.currentZoomFactor()
        val card = activity.findViewById<LinearLayout>(R.id.fullscreen_floating_card)
        assertEquals(View.GONE, card.visibility)

        // Tap directly on "-0.5 from forecast": explanation card opens and zoom stays unchanged.
        activity.onTap((bounds.left + bounds.right) / 2f, (bounds.top + bounds.bottom) / 2f)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("Tapping delta label must not cycle hourly zoom", initialZoom, activity.currentZoomFactor(), 0.0001f)
        assertEquals(View.VISIBLE, card.visibility)
        val texts = collectTexts(card)
        assertTrue("Expected delta title in $texts", texts.any { it.contains("Forecast delta: -0.5°") })
        assertTrue("Expected calculation in $texts", texts.any { it.contains("Observed 59.5° \u2212 Forecast 60.0° = -0.5°") })

        // Tap the label again: dismisses the card without zooming.
        activity.onTap((bounds.left + bounds.right) / 2f, (bounds.top + bounds.bottom) / 2f)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(View.GONE, card.visibility)
        assertEquals(initialZoom, activity.currentZoomFactor(), 0.0001f)
    }

    @Test
    fun `tapping dominant station label in Fullscreen opens NWS station page in wide and narrow views without zooming`() = runBlocking {
        val lat = 37.417
        val lon = -122.089
        val nowMs = System.currentTimeMillis()
        val obsTs = nowMs - 10 * 60_000L
        val baseHourMs = (nowMs / 3_600_000L) * 3_600_000L

        val stateManager = WidgetStateManager(app)
        com.weatherwidget.widget.ActiveLocationResolver.persist(app, lat, lon)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS))
        stateManager.setCurrentDisplaySource(AppWidgetManager.INVALID_APPWIDGET_ID, WeatherSource.NWS)

        val hourlyRows = (-12..24).map { offset ->
            val hourMs = baseHourMs + offset * 3_600_000L
            com.weatherwidget.data.local.HourlyForecastEntity(
                dateTime = hourMs,
                locationLat = lat,
                locationLon = lon,
                temperature = 58.0f + (offset % 4) * 0.5f,
                condition = "Clear",
                source = WeatherSource.NWS.id,
                timestampToGroupPredictions = 1L,
                fetchedAt = hourMs - 13 * 3_600_000L,
            )
        }
        db.hourlyForecastDao().insertAll(hourlyRows)
        db.observationDao().insertAll(
            listOf(
                com.weatherwidget.data.local.ObservationEntity(
                    stationId = "KNUQ",
                    stationName = "Moffett Field",
                    temperature = 42.8f,
                    timestamp = obsTs,
                    fetchedAt = nowMs - 2 * 60_000L,
                    distanceKm = 3.5f,
                    locationLat = lat,
                    locationLon = lon,
                    stationType = StationType.OFFICIAL,
                    api = WeatherSource.NWS.id,
                    condition = "Clear",
                ),
            ),
        )

        for (stage in listOf(ZoomStage.WIDE, ZoomStage.NARROW)) {
            val controller = buildFullscreenActivity(
                FullscreenWidgetActivity.intent(
                    app,
                    appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                    viewMode = ViewMode.TEMPERATURE,
                    source = WeatherSource.NWS,
                    zoomStage = stage,
                ),
            )
            val activity = controller.get()
            activity.appLogDao = db.appLogDao()
            controller.create().start().resume().visible()

            val root = activity.findViewById<View>(android.R.id.content)
            root.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.EXACTLY),
            )
            root.layout(0, 0, 1080, 1400)

            awaitCondition(timeoutMs = 5_000L) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                activity.dominantStationTarget() != null
            }

            val target = requireNotNull(activity.dominantStationTarget()) { "Expected dominant station target in $stage" }
            assertEquals("https://www.weather.gov/wrh/timeseries?site=KNUQ", target.historyUrl)
            val initialZoom = activity.currentZoomFactor()

            activity.onTap(
                (target.bounds.left + target.bounds.right) / 2f,
                (target.bounds.top + target.bounds.bottom) / 2f,
            )
            shadowOf(android.os.Looper.getMainLooper()).idle()

            assertEquals("Tapping dominant station label in $stage must not cycle zoom", initialZoom, activity.currentZoomFactor(), 0.0001f)
            val started = shadowOf(activity).nextStartedActivity
            assertNotNull("Expected browser intent in $stage", started)
            assertEquals(Intent.ACTION_VIEW, started.action)
            assertEquals("https://www.weather.gov/wrh/timeseries?site=KNUQ", started.dataString)
        }
    }

    @Test
    fun `tapping dominant station label in Fullscreen opens NWS page when borrowed and falls through when actuals are non-NWS`() = runBlocking {
        val lat = 37.417
        val lon = -122.089
        val nowMs = System.currentTimeMillis()
        val obsTs = nowMs - 10 * 60_000L
        val baseHourMs = (nowMs / 3_600_000L) * 3_600_000L

        val stateManager = WidgetStateManager(app)
        com.weatherwidget.widget.ActiveLocationResolver.persist(app, lat, lon)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.TOMORROW_IO))
        stateManager.setCurrentDisplaySource(AppWidgetManager.INVALID_APPWIDGET_ID, WeatherSource.TOMORROW_IO)

        val hourlyRows = (-12..24).map { offset ->
            val hourMs = baseHourMs + offset * 3_600_000L
            com.weatherwidget.data.local.HourlyForecastEntity(
                dateTime = hourMs,
                locationLat = lat,
                locationLon = lon,
                temperature = 58.0f + (offset % 4) * 0.5f,
                condition = "Clear",
                source = WeatherSource.TOMORROW_IO.id,
                timestampToGroupPredictions = 1L,
                fetchedAt = hourMs - 13 * 3_600_000L,
            )
        }
        db.hourlyForecastDao().insertAll(hourlyRows)
        db.observationDao().insertAll(
            listOf(
                com.weatherwidget.data.local.ObservationEntity(
                    stationId = "KNUQ",
                    stationName = "Moffett Field",
                    temperature = 42.8f,
                    timestamp = obsTs,
                    fetchedAt = nowMs - 2 * 60_000L,
                    distanceKm = 3.5f,
                    locationLat = lat,
                    locationLon = lon,
                    stationType = StationType.OFFICIAL,
                    api = WeatherSource.NWS.id,
                    condition = "Clear",
                ),
                com.weatherwidget.data.local.ObservationEntity(
                    stationId = "KNUQ",
                    stationName = "Moffett Field",
                    temperature = 42.8f,
                    timestamp = obsTs,
                    fetchedAt = nowMs - 2 * 60_000L,
                    distanceKm = 3.5f,
                    locationLat = lat,
                    locationLon = lon,
                    stationType = StationType.OFFICIAL,
                    api = WeatherSource.METAR.id,
                    condition = "Clear",
                ),
            ),
        )

        val prevPref = com.weatherwidget.shared.observations.ActualsProviderResolver.preferenceSource()
        try {
            // 1. Tomorrow.io forecast with NWS actuals -> tapping dominant station opens NWS page.
            com.weatherwidget.shared.observations.ActualsProviderResolver.installPreferenceSource { src ->
                if (src == WeatherSource.TOMORROW_IO) WeatherSource.NWS else null
            }
            val borrowedController = buildFullscreenActivity(
                FullscreenWidgetActivity.intent(
                    app,
                    appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                    viewMode = ViewMode.TEMPERATURE,
                    source = WeatherSource.TOMORROW_IO,
                    zoomStage = ZoomStage.WIDE,
                ),
            )
            val borrowedActivity = borrowedController.get()
            borrowedActivity.appLogDao = db.appLogDao()
            borrowedController.create().start().resume().visible()
            val borrowedRoot = borrowedActivity.findViewById<View>(android.R.id.content)
            borrowedRoot.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.EXACTLY),
            )
            borrowedRoot.layout(0, 0, 1080, 1400)
            awaitCondition(timeoutMs = 5_000L) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                borrowedActivity.dominantStationTarget() != null
            }
            val borrowedTarget = requireNotNull(borrowedActivity.dominantStationTarget())
            borrowedActivity.onTap(
                (borrowedTarget.bounds.left + borrowedTarget.bounds.right) / 2f,
                (borrowedTarget.bounds.top + borrowedTarget.bounds.bottom) / 2f,
            )
            shadowOf(android.os.Looper.getMainLooper()).idle()
            val borrowedIntent = shadowOf(borrowedActivity).nextStartedActivity
            assertNotNull("Expected browser intent when NWS supplies borrowed actuals", borrowedIntent)
            assertEquals("https://www.weather.gov/wrh/timeseries?site=KNUQ", borrowedIntent.dataString)

            // 2. Tomorrow.io forecast with METAR actuals -> no clickable NWS link; tap cycles zoom instead.
            com.weatherwidget.shared.observations.ActualsProviderResolver.installPreferenceSource { src ->
                if (src == WeatherSource.TOMORROW_IO) WeatherSource.METAR else null
            }
            val metarController = buildFullscreenActivity(
                FullscreenWidgetActivity.intent(
                    app,
                    appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                    viewMode = ViewMode.TEMPERATURE,
                    source = WeatherSource.TOMORROW_IO,
                    zoomStage = ZoomStage.WIDE,
                ),
            )
            val metarActivity = metarController.get()
            metarActivity.appLogDao = db.appLogDao()
            metarController.create().start().resume().visible()
            val metarRoot = metarActivity.findViewById<View>(android.R.id.content)
            metarRoot.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.EXACTLY),
            )
            metarRoot.layout(0, 0, 1080, 1400)
            awaitCondition(timeoutMs = 5_000L) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                metarActivity.loadedNewestObservationMs() != null && metarActivity.forecastDeltaBounds() != null
            }
            assertNull("METAR actuals must not register a clickable NWS station target", metarActivity.dominantStationTarget())
            val metarInitialZoom = metarActivity.currentZoomFactor()
            metarActivity.onTap(
                (borrowedTarget.bounds.left + borrowedTarget.bounds.right) / 2f,
                (borrowedTarget.bounds.top + borrowedTarget.bounds.bottom) / 2f,
            )
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertNull("METAR actuals must not launch browser", shadowOf(metarActivity).nextStartedActivity)
            assertTrue("Expected tap to fall through to zoom toggle", metarActivity.currentZoomFactor() != metarInitialZoom)
        } finally {
            com.weatherwidget.shared.observations.ActualsProviderResolver.installPreferenceSource(prevPref)
        }
    }

    @Test
    fun `changing Daily to Hourly in Fullscreen syncs mode, offset, and zoom to widget on pause`() {
        val widgetId = 77
        val stateManager = WidgetStateManager(app)
        stateManager.setViewMode(widgetId, ViewMode.DAILY)
        stateManager.setDateOffset(widgetId, 0)
        stateManager.setHourlyOffset(widgetId, 0)
        stateManager.setZoomLevel(widgetId, ZoomStage.WIDE)

        val controller = buildFullscreenActivity(
            FullscreenWidgetActivity.intent(
                context = app,
                appWidgetId = widgetId,
                viewMode = ViewMode.DAILY,
                source = WeatherSource.NWS,
                dateOffset = 0,
                hourlyOffset = 0,
                zoomStage = ZoomStage.WIDE,
            ),
        )
        controller.create().start().resume()
        val activity = controller.get()

        // Tap current temp cluster to switch Daily -> Hourly Temperature.
        activity.findViewById<View>(R.id.fullscreen_temp_cluster).performClick()
        assertEquals(ViewMode.TEMPERATURE, activity.state.viewMode)

        // Step hourly nav left (WIDE navJump = 3h -> hourlyOffset = -3).
        val expectedOffset = -ZoomStage.WIDE.window().navJump
        activity.findViewById<View>(R.id.fullscreen_nav_left).performClick()
        assertEquals(expectedOffset, activity.state.hourlyOffset)

        // Pause/leave Fullscreen -> widget state reflects Temperature at the stepped offset.
        controller.pause()
        assertEquals(ViewMode.TEMPERATURE, stateManager.getViewMode(widgetId))
        assertEquals(expectedOffset, stateManager.getHourlyOffset(widgetId))
        assertEquals(ZoomStage.WIDE, stateManager.getZoomStage(widgetId))
    }

    @Test
    fun `pressing Back in Fullscreen Hourly mode closes activity directly and syncs Hourly to widget`() {
        val widgetId = 78
        val stateManager = WidgetStateManager(app)
        stateManager.setViewMode(widgetId, ViewMode.DAILY)

        val controller = buildFullscreenActivity(
            FullscreenWidgetActivity.intent(
                context = app,
                appWidgetId = widgetId,
                viewMode = ViewMode.DAILY,
                source = WeatherSource.NWS,
            ),
        )
        controller.create().start().resume()
        val activity = controller.get()

        // Switch to Temperature, then cycle Graph Selector to Cloud Cover.
        activity.findViewById<View>(R.id.fullscreen_temp_cluster).performClick()
        activity.findViewById<View>(R.id.fullscreen_btn_graph_selector).performClick()
        assertEquals(ViewMode.CLOUD_COVER, activity.state.viewMode)

        // Press Android Back: closes directly while staying in CLOUD_COVER.
        activity.onBackPressedDispatcher.onBackPressed()
        assertTrue("Back from Hourly should finish Fullscreen directly", activity.isFinishing)
        assertEquals(ViewMode.CLOUD_COVER, activity.state.viewMode)

        controller.pause()
        assertEquals(ViewMode.CLOUD_COVER, stateManager.getViewMode(widgetId))
    }

    @Test
    fun `returning to Daily from Hourly in Fullscreen syncs Daily back to widget`() {
        val widgetId = 79
        val stateManager = WidgetStateManager(app)
        stateManager.setViewMode(widgetId, ViewMode.TEMPERATURE)

        val controller = buildFullscreenActivity(
            FullscreenWidgetActivity.intent(
                context = app,
                appWidgetId = widgetId,
                viewMode = ViewMode.TEMPERATURE,
                source = WeatherSource.NWS,
            ),
        )
        controller.create().start().resume()
        val activity = controller.get()

        // Tap header Home button to return to Daily inside Fullscreen.
        activity.findViewById<View>(R.id.fullscreen_btn_home).performClick()
        assertEquals(ViewMode.DAILY, activity.state.viewMode)
        assertEquals(false, activity.isFinishing)

        controller.pause()
        assertEquals(ViewMode.DAILY, stateManager.getViewMode(widgetId))
    }

    @Test
    fun `Home button is visible in Daily view on primary API and exits Fullscreen on tap`() = runBlocking {
        val lat = 37.417
        val lon = -122.089
        val today = java.time.LocalDate.now()
        val stateManager = WidgetStateManager(app)
        com.weatherwidget.widget.ActiveLocationResolver.persist(app, lat, lon)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO))
        stateManager.setCurrentDisplaySource(AppWidgetManager.INVALID_APPWIDGET_ID, WeatherSource.NWS)

        val todayEpoch = today.atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
        db.forecastDao().insertAll(
            (-1..5).map { offset ->
                com.weatherwidget.data.local.ForecastEntity(
                    targetDate = today.plusDays(offset.toLong()).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli(),
                    dateOfPrediction = todayEpoch,
                    locationLat = lat,
                    locationLon = lon,
                    highTemp = 65f,
                    lowTemp = 45f,
                    condition = "Clear",
                    source = WeatherSource.NWS.id,
                    fetchedAt = System.currentTimeMillis(),
                )
            },
        )

        val controller = buildFullscreenActivity(
            FullscreenWidgetActivity.intent(
                context = app,
                appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                viewMode = ViewMode.DAILY,
                source = WeatherSource.NWS,
            ),
        )
        val activity = controller.get()
        activity.appLogDao = db.appLogDao()
        controller.create().start().resume().visible()

        val root = activity.findViewById<View>(android.R.id.content)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 1080, 1400)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        val btnHome = activity.findViewById<View>(R.id.fullscreen_btn_home)
        assertEquals("Home button must be visible in Daily view on primary API", View.VISIBLE, btnHome.visibility)
        assertEquals(false, activity.isFinishing)

        btnHome.performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue("Tapping Home in Daily view on primary API must exit Fullscreen", activity.isFinishing)
    }

    @Test
    fun `Home button in Daily view resets non-primary API first then exits Fullscreen on second tap`() {
        val stateManager = WidgetStateManager(app)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO))
        stateManager.setCurrentDisplaySource(AppWidgetManager.INVALID_APPWIDGET_ID, WeatherSource.OPEN_METEO)

        val controller = buildFullscreenActivity(
            FullscreenWidgetActivity.intent(
                context = app,
                appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                viewMode = ViewMode.DAILY,
                source = WeatherSource.OPEN_METEO,
            ),
        )
        controller.create().start().resume()
        val activity = controller.get()
        val btnHome = activity.findViewById<View>(R.id.fullscreen_btn_home)

        // First tap on non-primary API switches back to primary API without exiting.
        btnHome.performClick()
        assertEquals(WeatherSource.NWS, activity.displaySource)
        assertEquals(false, activity.isFinishing)

        // Second tap (now on primary API in Daily view with today in view) exits Fullscreen.
        btnHome.performClick()
        assertTrue("Second Home tap on primary API Daily view must exit Fullscreen", activity.isFinishing)
    }

    @Test
    fun `closing Fullscreen without changing state leaves widget mode untouched`() {
        val widgetId = 80
        val stateManager = WidgetStateManager(app)
        stateManager.setViewMode(widgetId, ViewMode.PRECIPITATION)
        stateManager.setHourlyOffset(widgetId, 12)
        stateManager.setZoomLevel(widgetId, ZoomStage.TWO_DAY)

        // Launch without explicit widget extras (simulating opening in DAILY) and pause immediately without interacting.
        val controller = buildFullscreenActivity(
            FullscreenWidgetActivity.intent(
                context = app,
                appWidgetId = widgetId,
                viewMode = ViewMode.DAILY,
                source = WeatherSource.NWS,
            ),
        )
        controller.create().start().resume()
        controller.pause()

        assertEquals(ViewMode.PRECIPITATION, stateManager.getViewMode(widgetId))
        assertEquals(12, stateManager.getHourlyOffset(widgetId))
        assertEquals(ZoomStage.TWO_DAY, stateManager.getZoomStage(widgetId))
    }

    @Test
    fun `FullscreenWidgetActivity displays widget refresh notice pill on daily and hourly views and follows displayed source`() {
        val widgetId = 517
        val stateManager = WidgetStateManager(app)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO))
        stateManager.setCurrentDisplaySource(widgetId, WeatherSource.NWS)

        val controller = buildFullscreenActivity(
            FullscreenWidgetActivity.intent(
                context = app,
                appWidgetId = widgetId,
                viewMode = ViewMode.DAILY,
                source = WeatherSource.NWS,
            ),
        )
        val activity = controller.get()
        controller.create().start().resume().visible()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        val banner = activity.findViewById<TextView>(R.id.fullscreen_banner)
        assertEquals(View.GONE, banner.visibility)

        // Post a widget refresh notice for NWS — fullscreen picks it up via widget_state_prefs listener.
        stateManager.setTransientMessage(
            widgetId,
            "NWS · Forecast refresh queued",
            System.currentTimeMillis() + 3_000L,
            ownerSourceId = WeatherSource.NWS.id,
        )
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals(View.VISIBLE, banner.visibility)
        assertEquals("NWS · Forecast refresh queued", banner.text.toString())

        // Switching to Open-Meteo hides NWS's source-scoped notice (SourceBanner).
        stateManager.setCurrentDisplaySource(widgetId, WeatherSource.OPEN_METEO)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(View.GONE, banner.visibility)

        // A source-neutral notice (e.g. location change) shows under any displayed source.
        stateManager.setTransientMessage(
            widgetId,
            "Getting weather for Scottsdale…",
            System.currentTimeMillis() + 3_000L,
            ownerSourceId = null,
        )
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, banner.visibility)
        assertEquals("Getting weather for Scottsdale…", banner.text.toString())
    }

    @Test
    fun `Fullscreen temperature graph renders borrowed actuals source label and omits it for own actuals`() = runBlocking {
        val lat = 37.417
        val lon = -122.089
        val zone = java.time.ZoneId.systemDefault()
        val now = java.time.LocalDateTime.now().withMinute(30).withSecond(0).withNano(0)
        val nowMs = now.atZone(zone).toInstant().toEpochMilli()
        val stateManager = WidgetStateManager(app)
        com.weatherwidget.widget.ActiveLocationResolver.persist(app, lat, lon)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.OPEN_METEO, WeatherSource.NWS))
        stateManager.setActualsProvider(WeatherSource.OPEN_METEO, WeatherSource.NWS)

        try {
            val baseHour = now.truncatedTo(java.time.temporal.ChronoUnit.HOURS)
            for (src in listOf(WeatherSource.OPEN_METEO, WeatherSource.NWS)) {
                db.hourlyForecastDao().insertAll(
                    (-12L..12L).map { h ->
                        com.weatherwidget.data.local.HourlyForecastEntity(
                            dateTime = baseHour.plusHours(h).atZone(zone).toInstant().toEpochMilli(),
                            source = src.id,
                            locationLat = lat,
                            locationLon = lon,
                            temperature = 58f + (h % 4).toFloat(),
                            precipProbability = 10,
                            cloudCover = 25,
                            condition = "Clear",
                            fetchedAt = nowMs - 600_000L,
                        )
                    },
                )
            }
            db.observationDao().insertAll(
                (-6L..0L).map { h ->
                    val ts = nowMs + h * 3_600_000L - 10 * 60_000L
                    com.weatherwidget.data.local.ObservationEntity(
                        stationId = "KNUQ",
                        stationName = "Moffett Field",
                        temperature = 60f,
                        timestamp = ts,
                        fetchedAt = nowMs - 3 * 60_000L,
                        distanceKm = 3.5f,
                        locationLat = lat,
                        locationLon = lon,
                        stationType = StationType.OFFICIAL,
                        api = WeatherSource.NWS.id,
                        condition = "Clear",
                        cloudCover = 20,
                    )
                },
            )

            // 1. Open-Meteo configured to borrow NWS actuals -> must draw "Actual temperature data from NWS"
            val borrowedController = buildFullscreenActivity(
                FullscreenWidgetActivity.intent(
                    context = app,
                    appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                    viewMode = ViewMode.TEMPERATURE,
                    source = WeatherSource.OPEN_METEO,
                ),
            )
            val borrowedActivity = borrowedController.get()
            borrowedActivity.appLogDao = db.appLogDao()
            borrowedController.create().start().resume().visible()
            val borrowedRoot = borrowedActivity.findViewById<View>(android.R.id.content)
            borrowedRoot.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.EXACTLY),
            )
            borrowedRoot.layout(0, 0, 1080, 1400)
            awaitCondition(5_000L) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                borrowedActivity.lastTempActualsSourceDebug != null
            }
            val borrowedDebug = requireNotNull(borrowedActivity.lastTempActualsSourceDebug)
            assertEquals("Actual temperature data from NWS", borrowedDebug.text)
            assertEquals("drawn", borrowedDebug.reason)
            assertNotNull("Expected non-null bounding box for drawn borrowed-actuals label", borrowedDebug.box)

            // 2. Switching to NWS (using its own actuals) -> must suppress the borrowed-actuals label
            borrowedActivity.lastTempActualsSourceDebug = null
            borrowedActivity.findViewById<View>(R.id.fullscreen_source_pill).performClick()
            awaitCondition(5_000L) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                borrowedActivity.displaySource == WeatherSource.NWS && borrowedActivity.lastTempActualsSourceDebug != null
            }
            val ownDebug = requireNotNull(borrowedActivity.lastTempActualsSourceDebug)
            assertNull(ownDebug.text)
            assertEquals("no_text", ownDebug.reason)
        } finally {
            stateManager.setActualsProvider(WeatherSource.OPEN_METEO, null)
        }
    }

    @Test
    fun `Fullscreen cloud cover graph renders borrowed actuals source label when borrowing actuals`() = runBlocking {
        val lat = 37.417
        val lon = -122.089
        val zone = java.time.ZoneId.systemDefault()
        val now = java.time.LocalDateTime.now().withMinute(30).withSecond(0).withNano(0)
        val nowMs = now.atZone(zone).toInstant().toEpochMilli()
        val stateManager = WidgetStateManager(app)
        com.weatherwidget.widget.ActiveLocationResolver.persist(app, lat, lon)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.OPEN_METEO, WeatherSource.NWS))
        stateManager.setActualsProvider(WeatherSource.OPEN_METEO, WeatherSource.NWS)

        try {
            val baseHour = now.truncatedTo(java.time.temporal.ChronoUnit.HOURS)
            db.hourlyForecastDao().insertAll(
                (-12L..12L).map { h ->
                    com.weatherwidget.data.local.HourlyForecastEntity(
                        dateTime = baseHour.plusHours(h).atZone(zone).toInstant().toEpochMilli(),
                        source = WeatherSource.OPEN_METEO.id,
                        locationLat = lat,
                        locationLon = lon,
                        temperature = 58f,
                        precipProbability = 10,
                        cloudCover = 20,
                        condition = "Clear",
                        fetchedAt = nowMs - 600_000L,
                    )
                },
            )
            db.observationDao().insertAll(
                (-6L..0L).map { h ->
                    val ts = nowMs + h * 3_600_000L - 10 * 60_000L
                    com.weatherwidget.data.local.ObservationEntity(
                        stationId = "KNUQ",
                        stationName = "Moffett Field",
                        temperature = 60f,
                        timestamp = ts,
                        fetchedAt = nowMs - 3 * 60_000L,
                        distanceKm = 3.5f,
                        locationLat = lat,
                        locationLon = lon,
                        stationType = StationType.OFFICIAL,
                        api = WeatherSource.NWS.id,
                        condition = "Clear",
                        cloudCover = 25,
                    )
                },
            )

            val controller = buildFullscreenActivity(
                FullscreenWidgetActivity.intent(
                    context = app,
                    appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                    viewMode = ViewMode.CLOUD_COVER,
                    source = WeatherSource.OPEN_METEO,
                ),
            )
            val activity = controller.get()
            activity.appLogDao = db.appLogDao()
            controller.create().start().resume().visible()
            val root = activity.findViewById<View>(android.R.id.content)
            root.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.EXACTLY),
            )
            root.layout(0, 0, 1080, 1400)
            awaitCondition(5_000L) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                activity.lastCloudActualsSourcePlacement != null
            }
            val placement = requireNotNull(activity.lastCloudActualsSourcePlacement)
            assertEquals("Actual cloud cover data from NWS", placement.text)
        } finally {
            stateManager.setActualsProvider(WeatherSource.OPEN_METEO, null)
        }
    }

    private fun awaitCondition(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertTrue("Condition not met within ${timeoutMs}ms", condition())
    }

    private fun buildFullscreenActivity(intent: Intent): org.robolectric.android.controller.ActivityController<FullscreenWidgetActivity> {
        val controller = Robolectric.buildActivity(FullscreenWidgetActivity::class.java, intent)
        openedControllers += controller
        val activity = controller.get()
        activity.weatherRepository = mockk(relaxed = true)
        activity.appLogDao = mockk(relaxed = true)
        activity.gpsResampler = mockk(relaxed = true)
        activity.applicationIoScope = CoroutineScope(Dispatchers.Unconfined)
        activity.userRefreshRunner = com.weatherwidget.shared.util.UserRefreshRunner(CoroutineScope(Dispatchers.Unconfined)) { _, _, _ -> }
        return controller
    }

    private fun collectTexts(view: View): List<String> {
        if (view is TextView) return listOf(view.text.toString())
        if (view is android.view.ViewGroup) {
            return (0 until view.childCount).flatMap { collectTexts(view.getChildAt(it)) }
        }
        return emptyList()
    }
}
