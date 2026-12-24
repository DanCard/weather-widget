package com.weatherwidget.ui

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.DaySourceComparison
import com.weatherwidget.shared.graph.DaySourceComparison.SortColumn
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.widget.WidgetStateManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.weatherwidget.data.local.HourlyForecastEntity
import java.time.LocalDate

/**
 * The Forecast Comparison "All sources for <day>" card renders the shared [com.weatherwidget.shared.graph.DaySourceComparison]
 * rows from Room through the screen's real Hilt-injected DAOs: sorted by high, short names, the viewed source bold, a missing source last.
 * plans/261105-all-sources-day-comparison.md
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class ForecastComparisonSourcesRoboTest {
    private lateinit var context: Context
    private lateinit var db: WeatherDatabase
    private val lat = 37.422
    private val lon = -122.084

    @Before
    fun setUp() {
        org.robolectric.shadows.ShadowLog.stream = System.out
        context = ApplicationProvider.getApplicationContext()
        // The activity's Hilt-injected DAOs read the app singleton, so seed that (never closed:
        // a closed singleton poisons later tests); the seeded site is cleared after.
        db = WeatherDatabase.getDatabase(context)
        runBlocking { db.forecastDao().deleteForecastsAtSite(lat, lon) }
    }

    /**
     * Every activity opened here. A resumed one left behind keeps collecting `dataSeen.reloads()`,
     * so a later test in the same JVM sees its reloads (ForecastComparisonReloadOnReturnRoboTest counted 4-5
     * extra `SCREEN_RELOAD` lines from a leaked tomorrow-dated screen, 2026-11-19).
     */
    private val opened = mutableListOf<org.robolectric.android.controller.ActivityController<ForecastComparisonActivity>>()

    @After
    fun tearDown() = runBlocking {
        opened.forEach { runCatching { it.pause().stop().destroy() }.onFailure { e -> println("teardown: ${e.message}") } }
        db.forecastDao().deleteForecastsAtSite(lat, lon)
        Unit
    }

    @Test
    fun `card lists every visible source sorted by high with the viewed source bold`() {
        val tomorrow = LocalDate.now().plusDays(1)
        val epoch = tomorrow.toEpochDay() * 86_400_000L
        val now = System.currentTimeMillis()
        runBlocking {
            db.forecastDao().insertAll(
                listOf(
                    ForecastEntity(
                        targetDate = epoch, dateOfPrediction = LocalDate.now().toEpochDay() * 86_400_000L,
                        locationLat = lat, locationLon = lon, highTemp = 66f, lowTemp = 50f, condition = "Cloudy",
                        source = WeatherSource.NWS.id, precipProbability = 30, fetchedAt = now - 3_600_000L,
                        lastConfirmedAt = now - 3_600_000L,
                    ),
                    ForecastEntity(
                        targetDate = epoch, dateOfPrediction = LocalDate.now().toEpochDay() * 86_400_000L,
                        locationLat = lat, locationLon = lon, highTemp = 68f, lowTemp = 52f, condition = "Cloudy",
                        source = WeatherSource.OPEN_METEO.id, noonCloudPercent = 40, hourlyDayPrecipMax = 15,
                        hourlyNightPrecipMax = 5, fetchedAt = now - 2 * 3_600_000L,
                        lastConfirmedAt = now - 2 * 3_600_000L,
                    ),
                ),
            )
        }
        WidgetStateManager(context).setVisibleSourcesOrder(
            listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.SILURIAN),
        )
        val intent = Intent(context, ForecastComparisonActivity::class.java).apply {
            putExtra(ForecastComparisonActivity.EXTRA_TARGET_DATE, tomorrow.toString())
            putExtra(ForecastComparisonActivity.EXTRA_LAT, lat)
            putExtra(ForecastComparisonActivity.EXTRA_LON, lon)
            putExtra(ForecastComparisonActivity.EXTRA_SOURCE, WeatherSource.NWS.displayName)
        }
        val controller = Robolectric.buildActivity(ForecastComparisonActivity::class.java, intent)
        opened += controller
        val activity = controller.get()
        controller.setup()

        val table = activity.findViewById<LinearLayout>(R.id.source_comparison_table)
        val deadline = System.currentTimeMillis() + 10_000
        while (table.childCount == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun cellTexts(row: Int) = (table.getChildAt(row) as LinearLayout).let { r -> (0 until r.childCount).map { (r.getChildAt(it) as TextView).text.toString() } }
        println("ForecastComparisonSourcesRoboTest rows: " + (0 until table.childCount).map { cellTexts(it) })

        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.source_comparison_card).visibility)
        assertEquals("header + 3 sources", 4, table.childCount)
        assertEquals(listOf("Meteo", "NWS", "Silur"), (1..3).map { cellTexts(it)[0] })
        val meteo = cellTexts(1)
        assertEquals("68°", meteo[1])
        assertEquals("15%", meteo[3])
        assertEquals("—", meteo[4]) // Peak: no stored peak hour
        assertEquals("5%", meteo[5])
        assertEquals("40%", meteo[6]) // Amount column dropped (no row has one): Cloud moves to index 6.
        assertEquals("2h", meteo[7])
        assertEquals(listOf("—", "—", "—"), cellTexts(3).subList(1, 4))
        val nwsSource = (table.getChildAt(2) as LinearLayout).getChildAt(0) as TextView
        assertTrue("viewed source is bold", nwsSource.typeface?.style?.and(Typeface.BOLD) == Typeface.BOLD)
        val meteoSource = (table.getChildAt(1) as LinearLayout).getChildAt(0) as TextView
        assertTrue("other sources are not bold", (meteoSource.typeface?.style ?: 0) and Typeface.BOLD == 0)
        // Legend: the shared column choice (no Amount: its column is dropped here), desktop's wording.
        val legend = activity.findViewById<TextView>(R.id.source_comparison_legend).text.toString()
        println("ForecastComparisonSourcesRoboTest legend: $legend")
        assertEquals(listOf(SortColumn.DAY_RAIN, SortColumn.PEAK, SortColumn.NIGHT_RAIN, SortColumn.CLOUD, SortColumn.AGE),
            DaySourceComparison.legendColumns(showAmount = false))
        val expectedNightSpan = com.weatherwidget.shared.graph.ForecastEvolutionGeometry.nightWindowSpanLabel(
            tomorrow,
            use24HourClock = android.text.format.DateFormat.is24HourFormat(activity),
        )
        assertEquals(
            "Day highest hourly chance, 8am–8pm\nPeak hour of the highest daytime chance\n" +
                "Night highest hourly chance, $expectedNightSpan\nCloud cloud cover at noon\n" +
                "Age time since the source last confirmed this forecast; grey after 24 h\n" +
                "Set API order puts your weather sources in this table's order; the top one becomes your primary source.",
            legend,
        )
    }

    @Test
    fun `tapping a header sorts by that column, reverses on a second tap, and is remembered on the next open`() {
        val tomorrow = LocalDate.now().plusDays(1)
        val epoch = tomorrow.toEpochDay() * 86_400_000L
        val now = System.currentTimeMillis()
        // NWS: hotter but drier; Open-Meteo: cooler but wetter.
        runBlocking {
            db.forecastDao().insertAll(
                listOf(
                    ForecastEntity(
                        targetDate = epoch, dateOfPrediction = LocalDate.now().toEpochDay() * 86_400_000L,
                        locationLat = lat, locationLon = lon, highTemp = 70f, lowTemp = 50f, condition = "Cloudy",
                        source = WeatherSource.NWS.id, hourlyDayPrecipMax = 10, fetchedAt = now - 3_600_000L,
                        lastConfirmedAt = now - 3_600_000L,
                    ),
                    ForecastEntity(
                        targetDate = epoch, dateOfPrediction = LocalDate.now().toEpochDay() * 86_400_000L,
                        locationLat = lat, locationLon = lon, highTemp = 68f, lowTemp = 52f, condition = "Cloudy",
                        source = WeatherSource.OPEN_METEO.id, hourlyDayPrecipMax = 60, fetchedAt = now - 2 * 3_600_000L,
                        lastConfirmedAt = now - 2 * 3_600_000L,
                    ),
                ),
            )
        }
        val state = WidgetStateManager(context)
        state.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.SILURIAN))
        state.setSourceCompareSort(com.weatherwidget.shared.graph.DaySourceComparison.Sort.DEFAULT.encode())

        fun open(): LinearLayout {
            val intent = Intent(context, ForecastComparisonActivity::class.java).apply {
                putExtra(ForecastComparisonActivity.EXTRA_TARGET_DATE, tomorrow.toString())
                putExtra(ForecastComparisonActivity.EXTRA_LAT, lat)
                putExtra(ForecastComparisonActivity.EXTRA_LON, lon)
                putExtra(ForecastComparisonActivity.EXTRA_SOURCE, WeatherSource.NWS.displayName)
            }
            val controller = Robolectric.buildActivity(ForecastComparisonActivity::class.java, intent)
            opened += controller
            controller.setup()
            val table = controller.get().findViewById<LinearLayout>(R.id.source_comparison_table)
            val deadline = System.currentTimeMillis() + 10_000
            while (table.childCount == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
                shadowOf(Looper.getMainLooper()).idle()
            }
            return table
        }
        fun cell(table: LinearLayout, row: Int, col: Int) = ((table.getChildAt(row) as LinearLayout).getChildAt(col) as TextView)
        fun order(table: LinearLayout) = (1 until table.childCount).map { cell(table, it, 0).text.toString() }
            .also { println("ForecastComparisonSourcesRoboTest order: $it header=${(0 until (table.getChildAt(0) as LinearLayout).childCount).map { c -> cell(table, 0, c).text }}") }

        val table = open()
        assertEquals(listOf("NWS", "Meteo", "Silur"), order(table))
        assertEquals("High ▾", cell(table, 0, 1).text.toString())

        cell(table, 0, 3).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("Meteo", "NWS", "Silur"), order(table))
        assertEquals("Day ▾", cell(table, 0, 3).text.toString())
        assertEquals("High", cell(table, 0, 1).text.toString())

        cell(table, 0, 3).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("blank stays last when reversed", listOf("NWS", "Meteo", "Silur"), order(table))
        assertEquals("Day ▴", cell(table, 0, 3).text.toString())
        assertEquals("DAY_RAIN:asc", state.sourceCompareSort())

        // Tapping Low starts low-to-high (NWS 50 before Meteo 52), then flips high-to-low.
        cell(table, 0, 2).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Low starts low-to-high", listOf("NWS", "Meteo", "Silur"), order(table))
        assertEquals("Low ▴", cell(table, 0, 2).text.toString())
        assertEquals("LOW:asc", state.sourceCompareSort())

        cell(table, 0, 2).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Low second tap reverses to high-to-low", listOf("Meteo", "NWS", "Silur"), order(table))
        assertEquals("Low ▾", cell(table, 0, 2).text.toString())
        assertEquals("LOW:desc", state.sourceCompareSort())

        // A fresh open applies the remembered sort.
        val reopened = open()
        assertEquals(listOf("Meteo", "NWS", "Silur"), order(reopened))
        assertEquals("Low ▾", cell(reopened, 0, 2).text.toString())
    }

    @Test
    fun `today - a source whose later fetch left today out gets a starred age and the footnote`() {
        // Desktop 2026-11-13: Silurian today 12:10, tomorrow 16:59 (UTC days after 4 PM Pacific).
        val today = LocalDate.now()
        val now = System.currentTimeMillis()
        fun row(source: WeatherSource, dayOffset: Long, high: Float, ageMs: Long) = ForecastEntity(
            targetDate = today.plusDays(dayOffset).toEpochDay() * 86_400_000L, dateOfPrediction = today.toEpochDay() * 86_400_000L,
            locationLat = lat, locationLon = lon, highTemp = high, lowTemp = 50f, condition = "Cloudy",
            source = source.id, fetchedAt = now - ageMs, lastConfirmedAt = now - ageMs,
        )
        runBlocking {
            db.forecastDao().insertAll(
                listOf(
                    row(WeatherSource.NWS, 0, 63f, 60_000L), row(WeatherSource.NWS, 1, 65f, 60_000L),
                    row(WeatherSource.SILURIAN, 0, 64f, 5 * 3_600_000L), row(WeatherSource.SILURIAN, 1, 66f, 12 * 60_000L),
                ),
            )
        }
        WidgetStateManager(context).setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.SILURIAN))
        val intent = Intent(context, ForecastComparisonActivity::class.java).apply {
            putExtra(ForecastComparisonActivity.EXTRA_TARGET_DATE, today.toString())
            putExtra(ForecastComparisonActivity.EXTRA_LAT, lat)
            putExtra(ForecastComparisonActivity.EXTRA_LON, lon)
            putExtra(ForecastComparisonActivity.EXTRA_SOURCE, WeatherSource.NWS.displayName)
        }
        val controller = Robolectric.buildActivity(ForecastComparisonActivity::class.java, intent)
        opened += controller
        val activity = controller.get()
        controller.setup()
        val table = activity.findViewById<LinearLayout>(R.id.source_comparison_table)
        val deadline = System.currentTimeMillis() + 10_000
        while (table.childCount < 3 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun cellTexts(row: Int) = (table.getChildAt(row) as LinearLayout).let { r -> (0 until r.childCount).map { (r.getChildAt(it) as TextView).text.toString() } }
        val rows = (1 until table.childCount).map { cellTexts(it) }
        println("ForecastComparisonSourcesRoboTest today rows: $rows")
        assertEquals("5h*", rows.single { it[0] == "Silur" }.last())
        assertEquals("1m", rows.single { it[0] == "NWS" }.last())
        val legend = activity.findViewById<TextView>(R.id.source_comparison_legend).text.toString()
        println("ForecastComparisonSourcesRoboTest today legend: $legend")
        assertTrue(legend, legend.endsWith(
            "grey after 24 h\n* " + context.getString(R.string.source_compare_legend_star) + "\n" +
                context.getString(R.string.source_compare_set_api_order) + " " + context.getString(R.string.source_compare_legend_apply_order),
        ))
    }

    /**
     * Pixel 7 Pro width (411 dp at 420 dpi, real font metrics): seven sources with decimal lows and an
     * Open-Meteo 8am–8pm hourly amount still fit every column, Amount included, with decimals kept.
     * plans/261117-all-sources-content-sized-columns.md
     */
    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-420dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `phone-width table fits the Amount column with decimal lows`() {
        // Its own site, so these hourly rows never reach the other tests' tables.
        val siteLat = 40.015
        val siteLon = -105.27
        val tomorrow = LocalDate.now().plusDays(1)
        val epoch = tomorrow.toEpochDay() * 86_400_000L
        val now = System.currentTimeMillis()
        val sources = listOf(
            WeatherSource.OPEN_WEATHER_MAP to (58.0f to 48.2f), WeatherSource.NWS to (60f to 47f),
            WeatherSource.GOOGLE_WEATHER to (55.8f to 53f), WeatherSource.WEATHER_API to (55.1f to 51.2f),
            WeatherSource.TOMORROW_IO to (54f to 49.4f), WeatherSource.SILURIAN to (54.5f to 50.9f),
            WeatherSource.OPEN_METEO to (53.7f to 47f),
        )
        val zone = java.time.ZoneId.systemDefault()
        try {
            runBlocking {
                db.forecastDao().insertAll(
                    sources.map { (source, temps) ->
                        ForecastEntity(
                            targetDate = epoch, dateOfPrediction = LocalDate.now().toEpochDay() * 86_400_000L,
                            locationLat = siteLat, locationLon = siteLon, highTemp = temps.first, lowTemp = temps.second,
                            condition = "Rain", source = source.id, noonCloudPercent = 100, hourlyDayPrecipMax = 100,
                            hourlyNightPrecipMax = 100, fetchedAt = now - 60_000L, lastConfirmedAt = now - 60_000L,
                        )
                    },
                )
                db.hourlyForecastDao().insertAll(
                    (8 until 20).map { hour ->
                        HourlyForecastEntity(
                            dateTime = tomorrow.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli(),
                            locationLat = siteLat, locationLon = siteLon, temperature = 52f, condition = "Rain",
                            source = WeatherSource.OPEN_METEO.id, precipProbability = 100, precipAmountMm = 2f,
                            fetchedAt = now - 60_000L,
                        )
                    },
                )
            }
            WidgetStateManager(context).setVisibleSourcesOrder(sources.map { it.first })
            WidgetStateManager(context).setSourceCompareSort(DaySourceComparison.Sort.DEFAULT.encode())
            val intent = Intent(context, ForecastComparisonActivity::class.java).apply {
                putExtra(ForecastComparisonActivity.EXTRA_TARGET_DATE, tomorrow.toString())
                putExtra(ForecastComparisonActivity.EXTRA_LAT, siteLat)
                putExtra(ForecastComparisonActivity.EXTRA_LON, siteLon)
                putExtra(ForecastComparisonActivity.EXTRA_SOURCE, WeatherSource.NWS.displayName)
            }
            val controller = Robolectric.buildActivity(ForecastComparisonActivity::class.java, intent)
            opened += controller
            val activity = controller.get()
            controller.setup()
            val table = activity.findViewById<LinearLayout>(R.id.source_comparison_table)
            val deadline = System.currentTimeMillis() + 10_000
            while (table.childCount == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
                shadowOf(Looper.getMainLooper()).idle()
            }
            println("ForecastComparisonSourcesRoboTest phone widthDp=${activity.resources.configuration.screenWidthDp} density=${activity.resources.displayMetrics.density}")
            fun cells(row: Int) = (table.getChildAt(row) as LinearLayout).let { r -> (0 until r.childCount).map { r.getChildAt(it) as TextView } }
            (0 until table.childCount).forEach { row ->
                println("ForecastComparisonSourcesRoboTest phone row $row: " + cells(row).map { "${it.text}@${it.layoutParams.width}" })
            }

            val header = cells(0).map { it.text.toString() }
            assertEquals("all nine columns", 9, header.size)
            assertEquals("Total", header[4])
            val owm = cells((1 until table.childCount).first { cells(it)[0].text == "OWM" }).map { it.text.toString() }
            assertEquals("48.2°", owm[2]) // decimals kept: rounding is only a fallback
            val meteo = cells((1 until table.childCount).first { cells(it)[0].text == "Meteo" }).map { it.text.toString() }
            assertTrue("Open-Meteo amount ${meteo[4]}", meteo[4] != "—")
            // Every cell's text fits its width (no clipping), and the row fits the table.
            val tablePx = activity.resources.displayMetrics.widthPixels - (48 * activity.resources.displayMetrics.density).toInt()
            (0 until table.childCount).forEach { row ->
                val views = cells(row)
                assertTrue("row $row fits", views.sumOf { it.layoutParams.width } <= tablePx)
                views.forEach { v -> assertTrue("'${v.text}' fits ${v.layoutParams.width}", v.paint.measureText(v.text.toString()) <= v.layoutParams.width) }
            }
            val legend = activity.findViewById<TextView>(R.id.source_comparison_legend).text.toString()
            assertTrue(legend, legend.contains("Total "))
        } finally {
            runBlocking { db.forecastDao().deleteForecastsAtSite(siteLat, siteLon) }
            db.openHelper.writableDatabase.execSQL(
                "DELETE FROM hourly_forecasts WHERE locationLat = ? AND locationLon = ?", arrayOf<Any>(siteLat, siteLon),
            )
        }
    }

    @Test
    fun `tapping Set API order applies table ordering to enabled sources, repaints widgets, and disables button`() {
        val tomorrow = LocalDate.now().plusDays(1)
        val epoch = tomorrow.toEpochDay() * 86_400_000L
        val now = System.currentTimeMillis()
        // NWS: hotter (70°) but drier (10%); Open-Meteo: cooler (68°) but wetter (60%).
        runBlocking {
            db.forecastDao().insertAll(
                listOf(
                    ForecastEntity(
                        targetDate = epoch, dateOfPrediction = LocalDate.now().toEpochDay() * 86_400_000L,
                        locationLat = lat, locationLon = lon, highTemp = 70f, lowTemp = 50f, condition = "Cloudy",
                        source = WeatherSource.NWS.id, hourlyDayPrecipMax = 10, fetchedAt = now - 3_600_000L,
                        lastConfirmedAt = now - 3_600_000L,
                    ),
                    ForecastEntity(
                        targetDate = epoch, dateOfPrediction = LocalDate.now().toEpochDay() * 86_400_000L,
                        locationLat = lat, locationLon = lon, highTemp = 68f, lowTemp = 52f, condition = "Cloudy",
                        source = WeatherSource.OPEN_METEO.id, hourlyDayPrecipMax = 60, fetchedAt = now - 2 * 3_600_000L,
                        lastConfirmedAt = now - 2 * 3_600_000L,
                    ),
                ),
            )
        }
        val state = WidgetStateManager(context)
        state.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.SILURIAN))
        state.setSourceCompareSort(DaySourceComparison.Sort.DEFAULT.encode())

        val intent = Intent(context, ForecastComparisonActivity::class.java).apply {
            putExtra(ForecastComparisonActivity.EXTRA_TARGET_DATE, tomorrow.toString())
            putExtra(ForecastComparisonActivity.EXTRA_LAT, lat)
            putExtra(ForecastComparisonActivity.EXTRA_LON, lon)
            putExtra(ForecastComparisonActivity.EXTRA_SOURCE, WeatherSource.NWS.displayName)
        }
        val controller = Robolectric.buildActivity(ForecastComparisonActivity::class.java, intent)
        opened += controller
        val activity = controller.get()
        controller.setup()

        val table = activity.findViewById<LinearLayout>(R.id.source_comparison_table)
        val deadline = System.currentTimeMillis() + 10_000
        while (table.childCount == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            shadowOf(Looper.getMainLooper()).idle()
        }
        val applyButton = activity.findViewById<android.widget.Button>(R.id.source_comparison_apply_order_button)
        // Default High sort is [NWS, OPEN_METEO, SILURIAN] which already matches enabled order.
        assertTrue("disabled when table already matches API order", !applyButton.isEnabled)

        // Tap Day (rain) header -> [OPEN_METEO, NWS, SILURIAN].
        ((table.getChildAt(0) as LinearLayout).getChildAt(3) as TextView).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("enabled after sorting into a different order", applyButton.isEnabled)

        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val broadcastsBefore = shadowOf(app).broadcastIntents.size
        applyButton.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            listOf(WeatherSource.OPEN_METEO, WeatherSource.NWS, WeatherSource.SILURIAN),
            state.getEnabledSourcesOrder(),
        )
        assertTrue("button disables once order is applied", !applyButton.isEnabled)
        assertEquals("displayed source pill unchanged", "NWS", activity.findViewById<TextView>(R.id.api_source_button).text.toString())
        val newBroadcasts = shadowOf(app).broadcastIntents.drop(broadcastsBefore)
        assertTrue(
            "UI-only widget repaint broadcast sent: $newBroadcasts",
            newBroadcasts.any {
                it.action == com.weatherwidget.widget.WidgetActions.ACTION_REFRESH &&
                    it.getBooleanExtra(com.weatherwidget.widget.WidgetActions.EXTRA_UI_ONLY, false)
            },
        )
    }

    /**
     * Today's Now column (the header rain %) on a Pixel 7 Pro (real font metrics), through Room and the
     * shared runner: portrait is too tight for its plenty-of-width gap, so it stays out; rotating to
     * landscape recreates the activity at the wider width, and it appears under the "Rain" group.
     * plans/261120-all-sources-header-rain-column.md
     */
    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-port-420dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `today's Now column stays out in portrait and appears after rotating to landscape`() {
        val siteLat = 40.115
        val siteLon = -105.17
        val today = LocalDate.now()
        val epoch = today.toEpochDay() * 86_400_000L
        val now = System.currentTimeMillis()
        val zone = java.time.ZoneId.systemDefault()
        val sources = listOf(
            WeatherSource.OPEN_WEATHER_MAP to (58.0f to 48.2f), WeatherSource.NWS to (60f to 47f),
            WeatherSource.GOOGLE_WEATHER to (55.8f to 53f), WeatherSource.WEATHER_API to (55.1f to 51.2f),
            WeatherSource.TOMORROW_IO to (54f to 49.4f), WeatherSource.SILURIAN to (54.5f to 50.9f),
            WeatherSource.OPEN_METEO to (53.7f to 47f),
        )
        try {
            runBlocking {
                db.forecastDao().insertAll(
                    sources.map { (source, temps) ->
                        ForecastEntity(
                            targetDate = epoch, dateOfPrediction = epoch,
                            locationLat = siteLat, locationLon = siteLon, highTemp = temps.first, lowTemp = temps.second,
                            condition = "Rain", source = source.id, noonCloudPercent = 100, hourlyDayPrecipMax = 100,
                            hourlyNightPrecipMax = 100, fetchedAt = now - 60_000L, lastConfirmedAt = now - 60_000L,
                        )
                    },
                )
                // Every source's hours from yesterday evening to tomorrow morning: "now + 1 h" is covered at any time.
                db.hourlyForecastDao().insertAll(
                    sources.flatMapIndexed { i, (source, _) ->
                        (-6..33).map { h ->
                            HourlyForecastEntity(
                                dateTime = today.atStartOfDay(zone).plusHours(h.toLong()).toInstant().toEpochMilli(),
                                locationLat = siteLat, locationLon = siteLon, temperature = 52f, condition = "Rain",
                                source = source.id, precipProbability = 40 + 10 * i, precipAmountMm = 2f,
                                fetchedAt = now - 60_000L,
                            )
                        }
                    },
                )
            }
            WidgetStateManager(context).setVisibleSourcesOrder(sources.map { it.first })
            WidgetStateManager(context).setSourceCompareSort(DaySourceComparison.Sort.DEFAULT.encode())
            val intent = Intent(context, ForecastComparisonActivity::class.java).apply {
                putExtra(ForecastComparisonActivity.EXTRA_TARGET_DATE, today.toString())
                putExtra(ForecastComparisonActivity.EXTRA_LAT, siteLat)
                putExtra(ForecastComparisonActivity.EXTRA_LON, siteLon)
                putExtra(ForecastComparisonActivity.EXTRA_SOURCE, WeatherSource.NWS.displayName)
            }
            val controller = Robolectric.buildActivity(ForecastComparisonActivity::class.java, intent)
            opened += controller
            controller.setup()

            fun awaitTable(activity: ForecastComparisonActivity): LinearLayout {
                val table = activity.findViewById<LinearLayout>(R.id.source_comparison_table)
                val deadline = System.currentTimeMillis() + 10_000
                while (table.childCount == 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20)
                    shadowOf(Looper.getMainLooper()).idle()
                }
                return table
            }
            fun cells(table: LinearLayout, row: Int) =
                (table.getChildAt(row) as LinearLayout).let { r -> (0 until r.childCount).map { r.getChildAt(it) as TextView } }
            fun dump(label: String, activity: ForecastComparisonActivity, table: LinearLayout) {
                println("ForecastComparisonSourcesRoboTest $label widthDp=${activity.resources.configuration.screenWidthDp}")
                (0 until table.childCount).forEach { row ->
                    println("ForecastComparisonSourcesRoboTest $label row $row: " + cells(table, row).map { "${it.text}@${it.layoutParams.width}" })
                }
            }
            val nowHeader = context.getString(R.string.source_compare_col_now)
            val rainGroup = context.getString(R.string.source_compare_group_rain)

            val portrait = controller.get()
            val portraitTable = awaitTable(portrait)
            dump("portrait", portrait, portraitTable)
            val portraitHeader = cells(portraitTable, 0).map { it.text.toString() }
            val totalHeader = context.getString(R.string.source_compare_col_amount)
            assertTrue("portrait: no room for Now $portraitHeader", nowHeader !in portraitHeader)
            assertEquals("portrait keeps Day Total only (no room for Night Total): $portraitHeader", 1, portraitHeader.count { it == totalHeader })
            val portraitGroup = portrait.findViewById<android.widget.FrameLayout>(R.id.source_comparison_rain_group)
            assertEquals("Rain group shown over Day..Night", 1, portraitGroup.childCount)
            val portraitLegend = portrait.findViewById<TextView>(R.id.source_comparison_legend).text.toString()
            assertTrue(portraitLegend, !portraitLegend.startsWith("$nowHeader "))
            val expectedNightAmtSpan = context.getString(
                R.string.source_compare_legend_night_amount_span,
                com.weatherwidget.shared.graph.ForecastEvolutionGeometry.nightWindowSpanLabel(
                    today,
                    use24HourClock = android.text.format.DateFormat.is24HourFormat(portrait),
                ),
            )
            assertTrue("portrait legend omits Night Total: $portraitLegend", !portraitLegend.contains("$totalHeader $expectedNightAmtSpan"))

            // Rotate: the manifest does not handle orientation, so the activity is recreated at the new width.
            org.robolectric.RuntimeEnvironment.setQualifiers("w891dp-h411dp-land-420dpi")
            controller.recreate()
            val landscape = controller.get()
            val landscapeTable = awaitTable(landscape)
            dump("landscape", landscape, landscapeTable)
            val landscapeHeader = cells(landscapeTable, 0).map { it.text.toString() }
            assertEquals("landscape: Now right after Low $landscapeHeader", nowHeader, landscapeHeader[3])
            assertEquals("landscape: both Day Total and Night Total fit $landscapeHeader", 2, landscapeHeader.count { it == totalHeader })
            assertEquals("landscape: Night Total right after Night $landscapeHeader", totalHeader, landscapeHeader[8])
            val owm = cells(landscapeTable, (1 until landscapeTable.childCount).first { cells(landscapeTable, it)[0].text == "OWM" })
            assertEquals("OWM's Now = its header chance", "40%", owm[3].text.toString())
            val group = (landscape.findViewById<android.widget.FrameLayout>(R.id.source_comparison_rain_group).getChildAt(0) as LinearLayout)
            val groupLabel = ((group.getChildAt(1) as LinearLayout).getChildAt(0) as TextView).text.toString()
            assertEquals(rainGroup, groupLabel)
            val headerViews = cells(landscapeTable, 0)
            val groupStart = group.getChildAt(0).layoutParams.width
            val groupEnd = groupStart + group.getChildAt(1).layoutParams.width
            println("ForecastComparisonSourcesRoboTest rain group start=$groupStart end=$groupEnd lowEnd=${headerViews.take(3).sumOf { it.layoutParams.width }}")
            assertTrue("group keeps clear of Low's text", groupStart > headerViews.take(3).sumOf { it.layoutParams.width })
            assertEquals("group ends at Night Total's right edge", headerViews.take(9).sumOf { it.layoutParams.width }.toDouble(), groupEnd.toDouble(), 3.0)
            val landscapeLegend = landscape.findViewById<TextView>(R.id.source_comparison_legend).text.toString()
            assertTrue(landscapeLegend, landscapeLegend.startsWith("$nowHeader " + context.getString(R.string.source_compare_legend_now, 1)))
            assertTrue("landscape legend includes Night Total: $landscapeLegend", landscapeLegend.contains("$totalHeader $expectedNightAmtSpan"))

            // A landscape camera cutout (Pixel 7 Pro): the root's fitsSystemWindows padding narrows the
            // card, and the table must narrow with it rather than push Age off the right edge.
            val root = landscape.findViewById<View>(R.id.history_root)
            root.setPadding(160, root.paddingTop, 0, root.paddingBottom)
            shadowOf(Looper.getMainLooper()).idle()
            repeat(2) { // High tapped twice: the same sort, redrawn at the new width
                cells(landscapeTable, 0)[1].performClick()
                shadowOf(Looper.getMainLooper()).idle()
            }
            val insetTable = root.width - 160 - (48 * landscape.resources.displayMetrics.density).toInt()
            val insetHeader = cells(landscapeTable, 0)
            println("ForecastComparisonSourcesRoboTest cutout root=${root.width} table=$insetTable header=" + insetHeader.map { "${it.text}@${it.layoutParams.width}" })
            assertTrue("rows fit the inset card", insetHeader.sumOf { it.layoutParams.width } <= insetTable)
            assertEquals("Age still shown", context.getString(R.string.source_compare_col_age), insetHeader.last().text.toString())
        } finally {
            runBlocking { db.forecastDao().deleteForecastsAtSite(siteLat, siteLon) }
            db.openHelper.writableDatabase.execSQL(
                "DELETE FROM hourly_forecasts WHERE locationLat = ? AND locationLon = ?", arrayOf<Any>(siteLat, siteLon),
            )
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-port-420dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `portrait phone shows Night Total on a dry day with wet night and omits it when all night amounts are zero`() {
        val siteLat = 40.215
        val siteLon = -105.07
        val tomorrow = LocalDate.now().plusDays(1)
        val epoch = tomorrow.toEpochDay() * 86_400_000L
        val now = System.currentTimeMillis()
        val zone = java.time.ZoneId.systemDefault()
        val sources = listOf(WeatherSource.OPEN_METEO, WeatherSource.NWS)
        try {
            runBlocking {
                db.forecastDao().insertAll(
                    sources.map { source ->
                        ForecastEntity(
                            targetDate = epoch, dateOfPrediction = LocalDate.now().toEpochDay() * 86_400_000L,
                            locationLat = siteLat, locationLon = siteLon, highTemp = 58.2f, lowTemp = 47.4f,
                            condition = "Cloudy", source = source.id, noonCloudPercent = 60, hourlyDayPrecipMax = 0,
                            hourlyNightPrecipMax = 80, fetchedAt = now - 60_000L, lastConfirmedAt = now - 60_000L,
                        )
                    },
                )
                db.hourlyForecastDao().insertAll(
                    (0 until 12).map { offset ->
                        HourlyForecastEntity(
                            dateTime = tomorrow.minusDays(1).atTime(20, 0).plusHours(offset.toLong()).atZone(zone).toInstant().toEpochMilli(),
                            locationLat = siteLat, locationLon = siteLon, temperature = 48f, condition = "Rain",
                            source = WeatherSource.OPEN_METEO.id, precipProbability = 80, precipAmountMm = 1.0f,
                            fetchedAt = now - 60_000L,
                        )
                    },
                )
            }
            WidgetStateManager(context).setVisibleSourcesOrder(sources)
            WidgetStateManager(context).setSourceCompareSort(DaySourceComparison.Sort.DEFAULT.encode())
            val intent = Intent(context, ForecastComparisonActivity::class.java).apply {
                putExtra(ForecastComparisonActivity.EXTRA_TARGET_DATE, tomorrow.toString())
                putExtra(ForecastComparisonActivity.EXTRA_LAT, siteLat)
                putExtra(ForecastComparisonActivity.EXTRA_LON, siteLon)
                putExtra(ForecastComparisonActivity.EXTRA_SOURCE, WeatherSource.NWS.displayName)
            }
            val controller = Robolectric.buildActivity(ForecastComparisonActivity::class.java, intent)
            opened += controller
            val activity = controller.get()
            controller.setup()
            val table = activity.findViewById<LinearLayout>(R.id.source_comparison_table)
            val deadline = System.currentTimeMillis() + 10_000
            while (table.childCount == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
                shadowOf(Looper.getMainLooper()).idle()
            }
            val header = (table.getChildAt(0) as LinearLayout).let { r -> (0 until r.childCount).map { (r.getChildAt(it) as TextView).text.toString() } }
            val totalHeader = context.getString(R.string.source_compare_col_amount)
            val nightHeader = context.getString(R.string.source_compare_col_night)
            println("ForecastComparisonSourcesRoboTest dry-day wet-night header=$header")
            assertEquals("Night Total sits right after Night when Day Total is absent", totalHeader, header[header.indexOf(nightHeader) + 1])
            val legend = activity.findViewById<TextView>(R.id.source_comparison_legend).text.toString()
            val expectedNightAmtSpan = context.getString(
                R.string.source_compare_legend_night_amount_span,
                com.weatherwidget.shared.graph.ForecastEvolutionGeometry.nightWindowSpanLabel(
                    tomorrow,
                    use24HourClock = android.text.format.DateFormat.is24HourFormat(activity),
                ),
            )
            assertTrue("legend includes Night Total: $legend", legend.contains("$totalHeader $expectedNightAmtSpan"))
        } finally {
            runBlocking { db.forecastDao().deleteForecastsAtSite(siteLat, siteLon) }
            db.openHelper.writableDatabase.execSQL(
                "DELETE FROM hourly_forecasts WHERE locationLat = ? AND locationLon = ?", arrayOf<Any>(siteLat, siteLon),
            )
        }
    }
}
