package com.weatherwidget.widget

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.MediumDuration
import com.weatherwidget.testutil.TestData.dateEpoch
import com.weatherwidget.testutil.mockAppWidgetManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.experimental.categories.Category
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * Regression coverage for the stuck "Loading…" daily widget.
 *
 * The DAILY view skips the expensive rebuild on opportunistic UI-only repaints (the ~2-min
 * now-tracking tick). That skip is only safe once a real graph has been painted in the current
 * process — after a force-stop / fresh process / app update the widget still shows the "Loading…"
 * placeholder, and the first update is often UI-only. Skipping then stranded the widget on
 * "Loading…" (graph bitmap never set; observed as `views_bitmap_memory=0` in `dumpsys appwidget`).
 *
 * The fix only skips when the widget has already been fully painted this process
 * ([WidgetRenderer.shouldSkipDailyUiOnlyRepaint]); otherwise it falls through to a full paint.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(MediumDuration::class)
class WidgetRendererDailyUiOnlyRepaintTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        WidgetRenderer.resetPaintTrackingForTest()
    }

    @After
    fun tearDown() {
        WidgetRenderer.resetPaintTrackingForTest()
    }

    // ── Pure decision logic ───────────────────────────────────────────────────────────────────

    @Test
    fun `ui-only daily repaint is skipped only after a full paint this process`() {
        val today = LocalDate.parse("2026-10-05")
        // The bug: a fresh process hadn't painted yet, but a UI-only tick skipped anyway.
        assertFalse(
            "must NOT skip before any full paint (would strand on Loading)",
            WidgetRenderer.shouldSkipDailyUiOnlyRepaint(uiOnly = true, paintedForDate = null, today = today),
        )
        // The optimization: once a real graph for today exists, opportunistic ticks may skip.
        assertTrue(
            WidgetRenderer.shouldSkipDailyUiOnlyRepaint(uiOnly = true, paintedForDate = today, today = today),
        )
        // A full (non-UI-only) render always paints, regardless of prior state.
        assertFalse(WidgetRenderer.shouldSkipDailyUiOnlyRepaint(uiOnly = false, paintedForDate = null, today = today))
        assertFalse(WidgetRenderer.shouldSkipDailyUiOnlyRepaint(uiOnly = false, paintedForDate = today, today = today))
    }

    @Test
    fun `ui-only daily repaint after midnight rebuilds - the rollover must shift the dates`() {
        // Emulator, 2026-10-05 00:01:03: the midnight repaint logged state=skipped_ui_only for both
        // daily widgets and "Today" stayed on Sunday until an unrelated full paint.
        val sunday = LocalDate.parse("2026-10-04")
        val monday = sunday.plusDays(1)
        assertFalse(WidgetRenderer.shouldSkipDailyUiOnlyRepaint(uiOnly = true, paintedForDate = sunday, today = monday))
        // A clock set back (manual change, zone move west) is a different day too: repaint.
        assertFalse(WidgetRenderer.shouldSkipDailyUiOnlyRepaint(uiOnly = true, paintedForDate = monday, today = sunday))
    }

    // ── Integration: drives the real updateWidgetWithData render path ──────────────────────────

    @Test
    fun `fresh-process ui-only daily repaint paints the graph instead of leaving Loading`() = runBlocking {
        val id = 9201
        prepareDailyWidget(id)
        val (appWidgetManager, viewsSlot) = mockAppWidgetManager(widgetId = id, widthDp = 300, heightDp = 200)

        assertFalse("precondition: nothing painted yet this process", WidgetRenderer.hasDailyPaintedForTest(id))

        WidgetRenderer.updateWidgetWithData(
            context = context,
            appWidgetManager = appWidgetManager,
            appWidgetId = id,
            weatherList = sampleWeather(),
            uiOnly = true,
        )

        // The fix: the UI-only tick fell through to a real paint rather than returning early.
        assertTrue("fresh-process UI-only repaint must push a RemoteViews (not skip)", viewsSlot.isCaptured)
        assertTrue("widget should now be marked fully painted this process", WidgetRenderer.hasDailyPaintedForTest(id))

        // And what was pushed is a real daily view, not the "Loading…" placeholder.
        val applied = viewsSlot.captured.apply(context, FrameLayout(context) as ViewGroup)
        assertEquals(View.VISIBLE, applied.findViewById<View>(R.id.graph_view).visibility)
        val placeholderLow = applied.findViewById<TextView>(R.id.day2_low)?.text?.toString()
        assertNotEquals("Loading...", placeholderLow)
    }

    @Test
    fun `ui-only daily repaint skips once the graph has already been painted this process`() = runBlocking {
        val id = 9202
        prepareDailyWidget(id)
        // Simulate "already painted in this process" (e.g. the onUpdate full render already ran).
        WidgetRenderer.markDailyPaintedForTest(id)
        val (appWidgetManager, viewsSlot) = mockAppWidgetManager(widgetId = id, widthDp = 300, heightDp = 200)

        WidgetRenderer.updateWidgetWithData(
            context = context,
            appWidgetManager = appWidgetManager,
            appWidgetId = id,
            weatherList = sampleWeather(),
            uiOnly = true,
        )

        // The optimization still holds: no expensive rebuild / push for an opportunistic tick.
        assertFalse("already-painted UI-only repaint should skip (no push)", viewsSlot.isCaptured)
    }

    @Test
    fun `ui-only daily repaint for a widget painted yesterday repaints and records today`() = runBlocking {
        val id = 9203
        prepareDailyWidget(id)
        WidgetRenderer.markDailyPaintedForTest(id, LocalDate.now().minusDays(1))
        val (appWidgetManager, viewsSlot) = mockAppWidgetManager(widgetId = id, widthDp = 300, heightDp = 200)

        WidgetRenderer.updateWidgetWithData(
            context = context,
            appWidgetManager = appWidgetManager,
            appWidgetId = id,
            weatherList = sampleWeather(),
            uiOnly = true,
        )

        assertTrue("the rollover repaint must push the shifted daily view", viewsSlot.isCaptured)
        assertEquals(LocalDate.now(), WidgetRenderer.dailyPaintedDateForTest(id))
    }

    @Test
    fun `ui-only daily repaint skip yields when the rain-now level changed`() {
        val today = LocalDate.parse("2026-11-30")
        assertTrue(WidgetRenderer.shouldSkipDailyUiOnlyRepaint(uiOnly = true, paintedForDate = today, today = today, rainNowChanged = false))
        assertFalse(WidgetRenderer.shouldSkipDailyUiOnlyRepaint(uiOnly = true, paintedForDate = today, today = today, rainNowChanged = true))
    }

    /**
     * Fold 4, 2026-11-30: the rain-now dots came from a radar frame that aged out at 20:57, but the
     * 20:58 and 21:00 UI ticks logged `skipped_ui_only` and the dots stayed
     * (plans/261130-rain-now-stale-frame-outranks-dry.md). Real render path + the real prefs radar
     * store + Room-backed AndroidRainNow.
     */
    @Test
    fun `ui-only daily repaint clears the rain-now dots once the radar sample ages out`() = runBlocking {
        val id = 9204
        prepareDailyWidget(id)
        val weather = sampleWeather()
        val site = weather.first()
        val radar = com.weatherwidget.data.repository.AndroidRadarNowStore(context)
        val green = { sampledAt: Long ->
            com.weatherwidget.shared.observations.RadarNowSample(site.locationLat, site.locationLon, sampledAt, 83, 210, 167, 255)
        }
        radar.write(green(System.currentTimeMillis() - 60_000L))

        val (manager1, slot1) = mockAppWidgetManager(widgetId = id, widthDp = 300, heightDp = 200)
        WidgetRenderer.updateWidgetWithData(context, manager1, id, weatherList = weather, uiOnly = true)
        println("rain-now first paint: captured=${slot1.isCaptured} recorded=${WidgetRenderer.dailyPaintedRainNowForTest(id)}")
        assertTrue(slot1.isCaptured)
        // Key = level/drops: teal 83,210,167 draws 4 teardrops (plans/261203-radar-gradient-drop-count.md).
        assertEquals("RAINING/4", WidgetRenderer.dailyPaintedRainNowForTest(id))

        // Same level: the opportunistic tick still skips.
        val (manager2, slot2) = mockAppWidgetManager(widgetId = id, widthDp = 300, heightDp = 200)
        WidgetRenderer.updateWidgetWithData(context, manager2, id, weatherList = weather, uiOnly = true)
        assertFalse("unchanged rain-now keeps the skip", slot2.isCaptured)

        // The sample ages out: the tick must repaint so the dots go away.
        radar.write(green(System.currentTimeMillis() - com.weatherwidget.shared.observations.RainNow.RADAR_MAX_AGE_MS - 60_000L))
        val (manager3, slot3) = mockAppWidgetManager(widgetId = id, widthDp = 300, heightDp = 200)
        WidgetRenderer.updateWidgetWithData(context, manager3, id, weatherList = weather, uiOnly = true)
        println("rain-now aged out: captured=${slot3.isCaptured} recorded=${WidgetRenderer.dailyPaintedRainNowForTest(id)}")
        assertTrue("aged-out dots must repaint on a UI-only tick", slot3.isCaptured)
        assertEquals("off", WidgetRenderer.dailyPaintedRainNowForTest(id))
    }

    // ── Helpers ────────────────────────────────────────────────────────────────────────────────

    private fun prepareDailyWidget(id: Int) {
        val stateManager = WidgetStateManager(context)
        stateManager.clearWidgetState(id)
        stateManager.setViewMode(id, ViewMode.DAILY)
        stateManager.setVisibleSourcesOrder(
            listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.WEATHER_API),
        )
        WidgetRenderer.resetPaintTrackingForTest()
    }

    private fun sampleWeather(): List<ForecastEntity> {
        val today = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
        val tomorrow = LocalDate.now().plusDays(1).format(DateTimeFormatter.ISO_LOCAL_DATE)
        return listOf(createWeather(today, 70f, 55f), createWeather(tomorrow, 72f, 56f))
    }

    private fun createWeather(date: String, highTemp: Float, lowTemp: Float): ForecastEntity =
        ForecastEntity(
            targetDate = dateEpoch(date),
            dateOfPrediction = dateEpoch(date),
            locationLat = 37.7749,
            locationLon = -122.4194,
            highTemp = highTemp,
            lowTemp = lowTemp,
            condition = "Clear",
            source = WeatherSource.NWS.id,
            precipProbability = 0,
            fetchedAt = 1L,
        )
}
