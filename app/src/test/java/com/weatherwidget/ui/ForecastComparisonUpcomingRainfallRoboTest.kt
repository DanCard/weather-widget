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
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.UpcomingRainfallTable
import com.weatherwidget.test.category.MediumDuration
import com.weatherwidget.widget.WidgetStateManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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

/**
 * Android end-to-end Robolectric test for Forecast Comparison's bottom "Upcoming rainfall" card:
 * verifies visibility on rainy weeks, wettest-day star, tap-to-navigate to that day, and auto-hide
 * on dry weeks.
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
        runBlocking { db.forecastDao().deleteForecastsAtSite(lat, lon) }
    }

    @After
    fun tearDown() = runBlocking {
        opened.forEach { runCatching { it.pause().stop().destroy() } }
        db.forecastDao().deleteForecastsAtSite(lat, lon)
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
            if (activity.findViewById<LinearLayout>(R.id.upcoming_rainfall_table).childCount > 0) return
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

        val wettestRow = activity.findViewById<LinearLayout>(R.id.upcoming_rainfall_table)
            .findViewWithTag<LinearLayout>(activity.upcomingRainfallRowTag(day3))
        assertNotNull("Expected row for wettest day $day3", wettestRow)
        val dayCell = wettestRow.getChildAt(0) as TextView
        assertTrue("Wettest day row should carry star: ${dayCell.text}", dayCell.text.startsWith(UpcomingRainfallTable.WETTEST_STAR))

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
}
