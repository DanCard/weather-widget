package com.weatherwidget.ui

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.stats.AccuracyCalculator
import com.weatherwidget.shared.stats.ComparisonStatistics
import com.weatherwidget.data.local.ForecastDao
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.widget.WidgetStateManager
import io.mockk.mockk
import io.mockk.coEvery
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import com.weatherwidget.test.category.LongDuration
import org.junit.experimental.categories.Category



/**
 * Robolectric test verifying that cycling the API in ForecastComparisonActivity
 * correctly synchronizes the choice back to the widget and triggers a UI update.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class ForecastComparisonSourceSyncRoboTest {

    private lateinit var context: Context
    private lateinit var stateManager: WidgetStateManager

    /** Opened activities, closed after each test: a resumed leftover keeps reloading on later tests' writes. */
    private val opened = mutableListOf<org.robolectric.android.controller.ActivityController<ForecastComparisonActivity>>()

    @org.junit.After
    fun closeOpenedActivities() {
        opened.forEach { runCatching { it.pause().stop().destroy() }.onFailure { e -> println("teardown: ${e.message}") } }
        com.weatherwidget.data.local.WeatherDatabase.resetInstanceForTesting()
    }

    @Before
    fun setup() {
        // The app's WeatherDatabase singleton is JVM-wide: an earlier class's Forecast Comparison
        // switch (ForecastComparisonReloadOnReturnRoboTest) was counted here as a second switch once
        // the Long shards put it first in the same JVM. Start from this test's own empty database.
        com.weatherwidget.data.local.WeatherDatabase.resetInstanceForTesting()
        context = ApplicationProvider.getApplicationContext<Context>()
        stateManager = WidgetStateManager(context)
    }

    @Test
    fun `cycling API in activity switches the widget source through the shared runner`() {
        val testWidgetId = 101

        // Initial setup: Ensure visible sources exist
        val visibleSources = listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO)
        stateManager.setVisibleSourcesOrder(visibleSources)
        stateManager.setCurrentDisplaySource(testWidgetId, WeatherSource.NWS)
        assertEquals(WeatherSource.NWS, stateManager.getCurrentDisplaySource(testWidgetId))

        // Launch activity with specific widget ID and history extras
        val intent = Intent(context, ForecastComparisonActivity::class.java).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, testWidgetId)
            putExtra(ForecastComparisonActivity.EXTRA_TARGET_DATE, "2030-01-01")
            putExtra(ForecastComparisonActivity.EXTRA_LAT, 37.0)
            putExtra(ForecastComparisonActivity.EXTRA_LON, -122.0)
            putExtra(ForecastComparisonActivity.EXTRA_SOURCE, WeatherSource.NWS.displayName)
        }

        // We use buildActivity().get() to get the activity instance
        // ForecastComparisonActivity uses Hilt for @Inject fields, so we must mock them 
        // if we are not running a full Hilt test.
        val controller = Robolectric.buildActivity(ForecastComparisonActivity::class.java, intent)
        opened += controller
        val activity = controller.get()
        
        // Manual injection of required DAOs (mocked) to avoid Hilt @Inject failures during onCreate
        activity.forecastDao = mockk(relaxed = true)
        activity.dailyHistoryDao = mockk(relaxed = true)
        activity.accuracyCalculator = mockk<AccuracyCalculator>().also { calculator ->
            coEvery { calculator.calculateComparison(any(), any(), any()) } returns ComparisonStatistics(
                bySource = emptyMap(),
                periodStart = "2025-01-01",
                periodEnd = "2025-01-30",
            )
        }

        controller.setup()

        // The pill switches the widget the way the API button does (plans/261119-sync-data-screen-sources-with-main.md):
        // through SourceSwitchRunner on the application scope, so wait for it to land.
        activity.findViewById<View>(R.id.api_source_button).performClick()
        val db = com.weatherwidget.data.local.WeatherDatabase.getDatabase(context)
        fun comparisonRows() = runBlocking { db.sourceViewDao().getSince(0L) }.filter { it.triggerKind == "COMPARISON" }
        fun e2eDone() = runBlocking { db.appLogDao().getLogsByTag("SOURCE_SWITCH_E2E", 20) }
            .filter { it.message.contains("trigger=COMPARISON") && it.message.contains("phase=done") }
        val end = System.currentTimeMillis() + 10_000
        while ((stateManager.getCurrentDisplaySource(testWidgetId) != WeatherSource.OPEN_METEO || comparisonRows().isEmpty() || e2eDone().isEmpty()) &&
            System.currentTimeMillis() < end
        ) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        println("HistoryActivitySync: source=${stateManager.getCurrentDisplaySource(testWidgetId)} rows=${comparisonRows()} e2e=${e2eDone().map { it.message }}")

        assertEquals(
            "Manager source should have updated to the next visible source",
            WeatherSource.OPEN_METEO,
            stateManager.getCurrentDisplaySource(testWidgetId),
        )
        assertEquals("counted once as a Forecast Comparison switch", listOf(WeatherSource.OPEN_METEO.id to 1),
            comparisonRows().map { it.sourceId to it.switches })
        assertTrue("the runner logged the switch end to end", e2eDone().isNotEmpty())
        assertEquals("the screen shows the new source", "Meteo",
            (activity.findViewById<View>(R.id.api_source_button) as android.widget.TextView).text.toString())
    }

    /**
     * plans/261212-all-sources-row-tap-switches-source.md: tapping an "All sources" row makes that
     * source current, exactly like the pill — but straight to the row, not the next in order.
     * Integration: real Room → RoomDaySourceComparisonHost → the table → shared rowTapTarget →
     * DataScreenSourceSwitch / SourceSwitchRunner → widget prefs + source_views.
     */
    @Test
    fun `tapping an All sources row switches the widget to that source`() {
        val testWidgetId = 102
        val lat = 37.0
        val lon = -122.0
        // OPEN_METEO is the pill's next source; the tap targets SILURIAN to prove it is a jump.
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.SILURIAN))
        stateManager.setCurrentDisplaySource(testWidgetId, WeatherSource.NWS)
        val db = com.weatherwidget.data.local.WeatherDatabase.getDatabase(context)
        val tomorrow = java.time.LocalDate.now().plusDays(1)
        val now = System.currentTimeMillis()
        runBlocking {
            db.forecastDao().insertAll(
                listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.SILURIAN).mapIndexed { i, src ->
                    com.weatherwidget.data.local.ForecastEntity(
                        targetDate = tomorrow.toEpochDay() * 86_400_000L,
                        dateOfPrediction = java.time.LocalDate.now().toEpochDay() * 86_400_000L,
                        locationLat = lat, locationLon = lon, highTemp = 56f + i, lowTemp = 46f, condition = "Clear",
                        source = src.id, fetchedAt = now - 3_600_000L, lastConfirmedAt = now - 3_600_000L,
                    )
                },
            )
        }
        val intent = Intent(context, ForecastComparisonActivity::class.java).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, testWidgetId)
            putExtra(ForecastComparisonActivity.EXTRA_TARGET_DATE, tomorrow.toString())
            putExtra(ForecastComparisonActivity.EXTRA_LAT, lat)
            putExtra(ForecastComparisonActivity.EXTRA_LON, lon)
            putExtra(ForecastComparisonActivity.EXTRA_SOURCE, WeatherSource.NWS.displayName)
        }
        val controller = Robolectric.buildActivity(ForecastComparisonActivity::class.java, intent)
        opened += controller
        controller.setup()
        val activity = controller.get()
        val table = activity.findViewById<android.view.ViewGroup>(R.id.source_comparison_table)

        fun idleUntil(timeoutMs: Long = 10_000, done: () -> Boolean) {
            val end = System.currentTimeMillis() + timeoutMs
            while (!done() && System.currentTimeMillis() < end) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(20)
            }
        }
        fun rowFor(source: WeatherSource): View? = table.findViewWithTag(activity.sourceCompareRowTag(source))
        idleUntil { rowFor(WeatherSource.SILURIAN) != null }
        println("rows: ${(0 until table.childCount).map { table.getChildAt(it).tag }}")

        rowFor(WeatherSource.SILURIAN)!!.performClick()
        fun comparisonRows() = runBlocking { db.sourceViewDao().getSince(0L) }.filter { it.triggerKind == "COMPARISON" }
        idleUntil { stateManager.getCurrentDisplaySource(testWidgetId) == WeatherSource.SILURIAN && comparisonRows().isNotEmpty() }
        println("after row tap: source=${stateManager.getCurrentDisplaySource(testWidgetId)} rows=${comparisonRows()}")

        assertEquals("the tapped row's source, not the pill's next", WeatherSource.SILURIAN,
            stateManager.getCurrentDisplaySource(testWidgetId))
        assertEquals("counted once as a Forecast Comparison switch", listOf(WeatherSource.SILURIAN.id to 1),
            comparisonRows().map { it.sourceId to it.switches })
        assertEquals("the pill shows the tapped source", WeatherSource.SILURIAN.shortDisplayName,
            (activity.findViewById<View>(R.id.api_source_button) as android.widget.TextView).text.toString())

        // The viewed (bold) row is a no-op: no second switch.
        idleUntil { rowFor(WeatherSource.SILURIAN) != null }
        rowFor(WeatherSource.SILURIAN)!!.performClick()
        idleUntil(timeoutMs = 500) { false }
        assertEquals(listOf(WeatherSource.SILURIAN.id to 1), comparisonRows().map { it.sourceId to it.switches })
        assertEquals(WeatherSource.SILURIAN, stateManager.getCurrentDisplaySource(testWidgetId))
    }

    @Test
    fun `activity launched with silurian source keeps silur selected`() {
        val testWidgetId = 202
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.SILURIAN, WeatherSource.OPEN_METEO))
        stateManager.setCurrentDisplaySource(testWidgetId, WeatherSource.NWS)

        val intent = Intent(context, ForecastComparisonActivity::class.java).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, testWidgetId)
            putExtra(ForecastComparisonActivity.EXTRA_TARGET_DATE, "2030-01-01")
            putExtra(ForecastComparisonActivity.EXTRA_LAT, 37.0)
            putExtra(ForecastComparisonActivity.EXTRA_LON, -122.0)
            putExtra(ForecastComparisonActivity.EXTRA_SOURCE, WeatherSource.SILURIAN.displayName)
        }

        val controller = Robolectric.buildActivity(ForecastComparisonActivity::class.java, intent)

        opened += controller
        val activity = controller.get()
        activity.forecastDao = mockk(relaxed = true)
        activity.dailyHistoryDao = mockk(relaxed = true)
        activity.accuracyCalculator = mockk<AccuracyCalculator>().also { calculator ->
            coEvery { calculator.calculateComparison(any(), any(), any()) } returns ComparisonStatistics(
                bySource = emptyMap(),
                periodStart = "2025-01-01",
                periodEnd = "2025-01-30",
            )
        }

        controller.setup()

        assertEquals("Silur", activity.findViewById<View>(R.id.api_source_button).let { it as android.widget.TextView }.text.toString())
        assertEquals(WeatherSource.NWS, stateManager.getCurrentDisplaySource(testWidgetId))
    }
}
