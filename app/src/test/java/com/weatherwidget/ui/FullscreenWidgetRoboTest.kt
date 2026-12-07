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
import com.weatherwidget.shared.util.FetchScheduleSnapshot
import com.weatherwidget.test.category.MediumDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.widget.AndroidFetchScheduleReader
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
