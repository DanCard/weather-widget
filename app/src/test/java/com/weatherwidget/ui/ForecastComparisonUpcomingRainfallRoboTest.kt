package com.weatherwidget.ui

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.UpcomingRainfallTable
import com.weatherwidget.test.category.MediumDuration
import com.weatherwidget.widget.WidgetStateManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.time.LocalDate
import java.time.ZoneId

/**
 * Android end-to-end Robolectric test for Forecast Comparison's "Upcoming rainfall" card:
 * verifies unified Day / Night / All columns, independent column-peak highlighting, wettest-day
 * star, tap-to-navigate, auto-hide on dry weeks, and 4-tier dynamic placement.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(MediumDuration::class)
class ForecastComparisonUpcomingRainfallRoboTest {
    private lateinit var context: Context
    private lateinit var db: WeatherDatabase
    private val lat = 37.422
    private val lon = -122.084
    private val opened = mutableListOf<org.robolectric.android.controller.ActivityController<ForecastComparisonActivity>>()

    @Before
    fun setUp() {
        org.robolectric.shadows.ShadowLog.stream = System.out
        context = ApplicationProvider.getApplicationContext()
        db = WeatherDatabase.getDatabase(context)
        runBlocking {
            db.forecastDao().deleteForecastsAtSite(lat, lon)
            db.hourlyForecastHistoryDao().deleteOldHistory(Long.MAX_VALUE)
        }
    }

    @After
    fun tearDown() = runBlocking {
        opened.forEach { runCatching { it.pause().stop().destroy() } }
        db.forecastDao().deleteForecastsAtSite(lat, lon)
        db.hourlyForecastHistoryDao().deleteOldHistory(Long.MAX_VALUE)
        Unit
    }

    private fun launch(date: LocalDate): ForecastComparisonActivity {
        val intent = Intent(context, ForecastComparisonActivity::class.java).apply {
            putExtra(ForecastComparisonActivity.EXTRA_TARGET_DATE, date.toString())
            putExtra(ForecastComparisonActivity.EXTRA_LAT, lat)
            putExtra(ForecastComparisonActivity.EXTRA_LON, lon)
            putExtra(ForecastComparisonActivity.EXTRA_SOURCE, WeatherSource.NWS.id)
        }
        val controller = Robolectric.buildActivity(ForecastComparisonActivity::class.java, intent).setup()
        opened += controller
        drain(controller.get())
        return controller.get()
    }

    private fun drain(activity: ForecastComparisonActivity) {
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(25)
            shadowOf(Looper.getMainLooper()).idle()
            if (activity.findViewById<LinearLayout>(R.id.upcoming_rainfall_table).childCount > 0) {
                return
            }
        }
    }

    @Test
    fun `shows rainy days with wettest star and tapping a day navigates Forecast Comparison to it`() {
        val today = LocalDate.now()
        val day1 = today.plusDays(1)
        val day3 = today.plusDays(3)
        val todayEpoch = today.toEpochDay() * 86_400_000L
        val now = System.currentTimeMillis()
        fun inches(v: Float) = v * 25.4f

        runBlocking {
            db.forecastDao().insertAll(
                listOf(
                    ForecastEntity(
                        targetDate = day1.toEpochDay() * 86_400_000L, dateOfPrediction = todayEpoch,
                        locationLat = lat, locationLon = lon, highTemp = 58f, lowTemp = 48f, condition = "Rain",
                        source = WeatherSource.NWS.id, precipProbability = 70, precipAmountMm = inches(0.50f),
                        fetchedAt = now - 60_000L, lastConfirmedAt = now - 60_000L,
                    ),
                    ForecastEntity(
                        targetDate = day3.toEpochDay() * 86_400_000L, dateOfPrediction = todayEpoch,
                        locationLat = lat, locationLon = lon, highTemp = 55f, lowTemp = 46f, condition = "Rain",
                        source = WeatherSource.NWS.id, precipProbability = 95, precipAmountMm = inches(1.60f),
                        fetchedAt = now - 60_000L, lastConfirmedAt = now - 60_000L,
                    ),
                ),
            )
        }
        WidgetStateManager(context).setVisibleSourcesOrder(listOf(WeatherSource.NWS))

        val activity = launch(today)
        val card = activity.findViewById<View>(R.id.upcoming_rainfall_card)
        assertEquals(View.VISIBLE, card.visibility)
        val legend = activity.findViewById<TextView>(R.id.upcoming_rainfall_legend).text.toString()
        assertTrue("Legend should describe Day/Night/All windows: $legend", "Day 8am–8pm" in legend && "Night prev 8pm–8am" in legend)

        val wettestRow = activity.findViewById<LinearLayout>(R.id.upcoming_rainfall_table)
            .findViewWithTag<LinearLayout>(activity.upcomingRainfallRowTag(day3))
        assertNotNull("Expected row for wettest day $day3", wettestRow)
        val dateCell = wettestRow.getChildAt(0) as TextView
        assertTrue("Wettest day row should carry star: ${dateCell.text}", dateCell.text.startsWith(UpcomingRainfallTable.WETTEST_STAR))

        // Daily-only rows have "—" for Day and Night columns.
        assertEquals("—", (wettestRow.getChildAt(1) as TextView).text.toString())
        assertEquals("—", (wettestRow.getChildAt(2) as TextView).text.toString())

        // Tap the wettest day row -> title navigates to day3.
        wettestRow.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val expectedLabel = com.weatherwidget.shared.graph.ForecastComparisonHeader.dateLabel(day3)
        val title = activity.findViewById<TextView>(R.id.title).text.toString()
        assertTrue("Title '$title' should reflect navigated day '$expectedLabel'", expectedLabel in title)
    }

    @Test
    fun `card stays hidden when all upcoming days are dry`() {
        val today = LocalDate.now()
        val todayEpoch = today.toEpochDay() * 86_400_000L
        val now = System.currentTimeMillis()
        runBlocking {
            db.forecastDao().insertAll(
                listOf(
                    ForecastEntity(
                        targetDate = today.plusDays(1).toEpochDay() * 86_400_000L, dateOfPrediction = todayEpoch,
                        locationLat = lat, locationLon = lon, highTemp = 64f, lowTemp = 48f, condition = "Clear",
                        source = WeatherSource.NWS.id, precipProbability = 0, precipAmountMm = 0f,
                        fetchedAt = now - 60_000L, lastConfirmedAt = now - 60_000L,
                    ),
                ),
            )
        }
        WidgetStateManager(context).setVisibleSourcesOrder(listOf(WeatherSource.NWS))

        val activity = launch(today)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.upcoming_rainfall_card).visibility)
    }

    @Test
    fun `shows Day, Night, and All side-by-side with independent column peak highlights and 0 vs dash distinction`() {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val todayEpoch = today.toEpochDay() * 86_400_000L
        val tue = today.plusDays(1)
        val wed = today.plusDays(2)
        val sat = today.plusDays(5)
        val fetchedAt = today.minusDays(1).atTime(18, 0).atZone(zone).toInstant().toEpochMilli()
        fun inches(v: Float) = v * 25.4f

        fun hr(date: LocalDate, h: Int, mm: Float): HourlyForecastEntity {
            val dt = date.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()
            return HourlyForecastEntity(
                dateTime = dt,
                locationLat = lat,
                locationLon = lon,
                temperature = 52f,
                condition = if (mm > 0f) "Rain" else "Cloudy",
                source = WeatherSource.NWS.id,
                timestampToGroupPredictions = fetchedAt,
                precipProbability = if (mm > 0f) 90 else 10,
                precipAmountMm = mm,
                fetchedAt = fetchedAt,
            )
        }

        // Tue: Day 0.60" (wettest Day), Night 0" -> All 0.60"
        // Wed: Night 1.20" (wettest Night), Day 0.05" -> All 1.25" (wettest All)
        // Sat: Daily-only 0.40" (no hourly) -> Day "—", Night "—", All ".40in"
        val hourly = buildList {
            for (h in 20..23) add(hr(today, h, 0f))
            for (h in 0..23) add(hr(tue, h, when (h) { 12 -> inches(0.60f); 22 -> inches(0.70f); else -> 0f }))
            for (h in 0..19) add(hr(wed, h, when (h) { 3 -> inches(0.50f); 14 -> inches(0.05f); else -> 0f }))
        }
        runBlocking {
            db.hourlyForecastHistoryDao().insertAll(hourly)
            db.forecastDao().insertAll(
                listOf(
                    ForecastEntity(
                        targetDate = sat.toEpochDay() * 86_400_000L, dateOfPrediction = todayEpoch,
                        locationLat = lat, locationLon = lon, highTemp = 56f, lowTemp = 46f, condition = "Rain",
                        source = WeatherSource.NWS.id, precipProbability = 70, precipAmountMm = inches(0.40f),
                        fetchedAt = fetchedAt, lastConfirmedAt = fetchedAt,
                    ),
                ),
            )
        }
        WidgetStateManager(context).setVisibleSourcesOrder(listOf(WeatherSource.NWS))

        val activity = launch(today)
        val table = activity.findViewById<LinearLayout>(R.id.upcoming_rainfall_table)

        val medianGroupRow = table.findViewWithTag<LinearLayout>("upcoming_rainfall_median_group")
        assertNotNull("Expected Median group header row above Day/Night/All", medianGroupRow)
        val headerRow = table.getChildAt(1) as LinearLayout
        assertEquals("Date", (headerRow.getChildAt(0) as TextView).text.toString())
        assertEquals("Day", (headerRow.getChildAt(1) as TextView).text.toString())
        assertEquals("Night", (headerRow.getChildAt(2) as TextView).text.toString())
        assertEquals("All", (headerRow.getChildAt(3) as TextView).text.toString())

        val tueRow = table.findViewWithTag<LinearLayout>(activity.upcomingRainfallRowTag(tue))
        val wedRow = table.findViewWithTag<LinearLayout>(activity.upcomingRainfallRowTag(wed))
        val satRow = table.findViewWithTag<LinearLayout>(activity.upcomingRainfallRowTag(sat))

        // Tue: Day is wettest peak (accent blue), Night is hourly-covered dry ("0"), Date not starred.
        assertFalse((tueRow.getChildAt(0) as TextView).text.startsWith(UpcomingRainfallTable.WETTEST_STAR))
        val tueDayCell = tueRow.getChildAt(1) as TextView
        assertEquals(UpcomingRainfallTable.WETTEST_TEXT_ARGB, tueDayCell.currentTextColor)
        assertEquals("0", (tueRow.getChildAt(2) as TextView).text.toString())

        // Wed: Date starred, Night and All cells highlighted in accent blue; Day cell is not peak.
        assertTrue((wedRow.getChildAt(0) as TextView).text.startsWith(UpcomingRainfallTable.WETTEST_STAR))
        assertFalse((wedRow.getChildAt(1) as TextView).currentTextColor == UpcomingRainfallTable.WETTEST_TEXT_ARGB)
        assertEquals(UpcomingRainfallTable.WETTEST_TEXT_ARGB, (wedRow.getChildAt(2) as TextView).currentTextColor)
        assertEquals(UpcomingRainfallTable.WETTEST_TEXT_ARGB, (wedRow.getChildAt(3) as TextView).currentTextColor)

        // Sat: beyond hourly reach -> Day & Night show "—".
        assertEquals("—", (satRow.getChildAt(1) as TextView).text.toString())
        assertEquals("—", (satRow.getChildAt(2) as TextView).text.toString())
    }

    @Test
    fun `dynamic placement moves Upcoming rainfall and Rain chance evolution across all four tiers`() {
        val today = LocalDate.now()
        val todayEpoch = today.toEpochDay() * 86_400_000L
        val now = System.currentTimeMillis()
        fun inches(v: Float) = v * 25.4f

        fun seedDailyRain(vararg dayOffsetsAndInches: Pair<Long, Float>) {
            runBlocking {
                db.forecastDao().deleteForecastsAtSite(lat, lon)
                db.hourlyForecastHistoryDao().deleteOldHistory(Long.MAX_VALUE)
                db.forecastDao().insertAll(
                    dayOffsetsAndInches.map { (offset, amtIn) ->
                        ForecastEntity(
                            targetDate = today.plusDays(offset).toEpochDay() * 86_400_000L,
                            dateOfPrediction = todayEpoch,
                            locationLat = lat,
                            locationLon = lon,
                            highTemp = 58f,
                            lowTemp = 48f,
                            condition = "Rain",
                            source = WeatherSource.NWS.id,
                            precipProbability = 80,
                            daytimePrecipProbability = 80,
                            nighttimePrecipProbability = 40,
                            precipAmountMm = inches(amtIn),
                            fetchedAt = now - 60_000L,
                            lastConfirmedAt = now - 60_000L,
                        )
                    },
                )
            }
        }
        WidgetStateManager(context).setVisibleSourcesOrder(listOf(WeatherSource.NWS))

        fun indices(activity: ForecastComparisonActivity): Map<Int, Int> {
            val container = activity.findViewById<LinearLayout>(R.id.comparison_content_container)
            return listOf(
                R.id.source_comparison_card,
                R.id.high_graph_card,
                R.id.low_graph_card,
                R.id.actuals_legend_card,
                R.id.accuracy_card,
                R.id.upcoming_rainfall_card,
                R.id.rain_graph_card,
            ).associateWith { id -> container.indexOfChild(activity.findViewById(id)) }
        }

        // Tier 1 (4 rainy days): directly under All sources, Rain evolution directly below Upcoming.
        seedDailyRain(1L to 0.10f, 2L to 0.10f, 3L to 0.10f, 4L to 0.10f)
        val tier1 = indices(launch(today))
        assertTrue(tier1.getValue(R.id.source_comparison_card) < tier1.getValue(R.id.upcoming_rainfall_card))
        assertEquals(tier1.getValue(R.id.upcoming_rainfall_card) + 1, tier1.getValue(R.id.rain_graph_card))
        assertTrue(tier1.getValue(R.id.rain_graph_card) < tier1.getValue(R.id.high_graph_card))

        // Tier 2 (3 rainy days): directly under Low evolution (above actuals_legend_card), Rain evolution below Upcoming.
        seedDailyRain(1L to 0.10f, 2L to 0.10f, 3L to 0.10f)
        val tier2 = indices(launch(today))
        assertTrue(tier2.getValue(R.id.low_graph_card) < tier2.getValue(R.id.upcoming_rainfall_card))
        assertEquals(tier2.getValue(R.id.upcoming_rainfall_card) + 1, tier2.getValue(R.id.rain_graph_card))
        assertTrue(tier2.getValue(R.id.rain_graph_card) < tier2.getValue(R.id.actuals_legend_card))

        // Tier 3 (2 light rainy days): after actuals_legend_card, directly above accuracy_card, Rain evolution below Upcoming.
        seedDailyRain(1L to 0.10f, 2L to 0.10f)
        val tier3 = indices(launch(today))
        assertTrue(tier3.getValue(R.id.actuals_legend_card) < tier3.getValue(R.id.upcoming_rainfall_card))
        assertEquals(tier3.getValue(R.id.upcoming_rainfall_card) + 1, tier3.getValue(R.id.rain_graph_card))
        assertTrue(tier3.getValue(R.id.rain_graph_card) < tier3.getValue(R.id.accuracy_card))

        // Tier 4 (1 light rainy day): at bottom (after accuracy_card), Rain evolution ABOVE Upcoming.
        seedDailyRain(1L to 0.10f)
        val tier4 = indices(launch(today))
        assertTrue(tier4.getValue(R.id.accuracy_card) < tier4.getValue(R.id.rain_graph_card))
        assertEquals(tier4.getValue(R.id.rain_graph_card) + 1, tier4.getValue(R.id.upcoming_rainfall_card))
    }
}
