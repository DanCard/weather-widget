package com.weatherwidget.ui

import android.content.Context
import android.content.Intent
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.data.local.DailyHistoryEntity
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.widget.WidgetStateManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
 * Integration test: Room `ForecastDao.getForecastEvolution` -> `ForecastComparisonActivity` ->
 * `ForecastEvolutionCutoff` -> `ForecastEvolutionRenderer.renderRainChanceGraph`.
 *
 * Verifies the rain-chance evolution card renders with its Day/Night legend in Evolution mode,
 * hides Night when only Day rain exists, hides completely when no rain data is stored, and hides
 * when toggled to temperature Error mode on a past day.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class ForecastComparisonRainEvolutionRoboTest {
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
            db.dailyHistoryDao().deleteOldExtremes(Long.MAX_VALUE)
        }
    }

    @After
    fun tearDown() = runBlocking {
        opened.forEach { runCatching { it.pause().stop().destroy() } }
        db.forecastDao().deleteForecastsAtSite(lat, lon)
        db.dailyHistoryDao().deleteOldExtremes(Long.MAX_VALUE)
        Unit
    }

    private fun launch(targetDate: LocalDate, source: WeatherSource): ForecastComparisonActivity {
        WidgetStateManager(context).setVisibleSourcesOrder(listOf(source, WeatherSource.NWS))
        val intent = Intent(context, ForecastComparisonActivity::class.java).apply {
            putExtra(ForecastComparisonActivity.EXTRA_TARGET_DATE, targetDate.toString())
            putExtra(ForecastComparisonActivity.EXTRA_LAT, lat)
            putExtra(ForecastComparisonActivity.EXTRA_LON, lon)
            putExtra(ForecastComparisonActivity.EXTRA_SOURCE, source.displayName)
        }
        val controller = Robolectric.buildActivity(ForecastComparisonActivity::class.java, intent)
        opened += controller
        controller.setup()
        return controller.get()
    }

    private fun awaitCondition(timeoutMs: Long = 10_000, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `rain evolution card shows day and night curves from Room snapshots for Silurian tomorrow`() {
        val tomorrow = LocalDate.now().plusDays(1)
        val epoch = tomorrow.toEpochDay() * 86_400_000L
        val todayEpoch = LocalDate.now().toEpochDay() * 86_400_000L
        val now = System.currentTimeMillis()
        runBlocking {
            db.forecastDao().insertAll(
                listOf(
                    ForecastEntity(
                        targetDate = epoch, dateOfPrediction = todayEpoch - 86_400_000L,
                        locationLat = lat, locationLon = lon, highTemp = 57f, lowTemp = 47f, condition = "Rain",
                        source = WeatherSource.SILURIAN.id, precipProbability = 50,
                        hourlyDayPrecipMax = 40, hourlyNightPrecipMax = 10,
                        fetchedAt = now - 16 * 3_600_000L, lastConfirmedAt = now - 16 * 3_600_000L,
                    ),
                    ForecastEntity(
                        targetDate = epoch, dateOfPrediction = todayEpoch,
                        locationLat = lat, locationLon = lon, highTemp = 56f, lowTemp = 46f, condition = "Rain",
                        source = WeatherSource.SILURIAN.id, precipProbability = 80,
                        hourlyDayPrecipMax = 80, hourlyNightPrecipMax = 0,
                        fetchedAt = now - 2 * 3_600_000L, lastConfirmedAt = now - 3_600_000L,
                    ),
                ),
            )
        }

        val activity = launch(tomorrow, WeatherSource.SILURIAN)
        val rainCard = activity.findViewById<View>(R.id.rain_graph_card)
        val rainImage = activity.findViewById<ImageView>(R.id.rain_chance_graph)
        awaitCondition { rainCard.visibility == View.VISIBLE && rainImage.drawable != null }

        assertEquals(View.VISIBLE, rainCard.visibility)
        assertEquals("Rain Chance Evolution (7d)", activity.findViewById<TextView>(R.id.rain_graph_title).text.toString())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.rain_legend_day_group).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.rain_legend_night_group).visibility)
        val use24h = android.text.format.DateFormat.is24HourFormat(activity)
        assertEquals(
            com.weatherwidget.shared.graph.ForecastEvolutionGeometry.rainDayLegendLabel(tomorrow, use24HourClock = use24h),
            activity.findViewById<TextView>(R.id.rain_legend_day_text).text.toString(),
        )
        assertEquals(
            com.weatherwidget.shared.graph.ForecastEvolutionGeometry.rainNightLegendLabel(tomorrow, use24HourClock = use24h),
            activity.findViewById<TextView>(R.id.rain_legend_night_text).text.toString(),
        )
        assertNotNull((rainImage.drawable as? BitmapDrawable)?.bitmap)
    }

    @Test
    fun `rain evolution card hides night legend when only day rain exists and hides in error mode`() {
        val yesterday = LocalDate.now().minusDays(1)
        val epoch = yesterday.toEpochDay() * 86_400_000L
        val twoDaysAgoEpoch = yesterday.minusDays(1).toEpochDay() * 86_400_000L
        val baseMs = yesterday.minusDays(1).atTime(10, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        runBlocking {
            db.forecastDao().insertAll(
                listOf(
                    ForecastEntity(
                        targetDate = epoch, dateOfPrediction = twoDaysAgoEpoch,
                        locationLat = lat, locationLon = lon, highTemp = 64f, lowTemp = 50f, condition = "Rain",
                        source = WeatherSource.SILURIAN.id, precipProbability = 60,
                        hourlyDayPrecipMax = 60, hourlyNightPrecipMax = null,
                        fetchedAt = baseMs, lastConfirmedAt = baseMs,
                    ),
                    ForecastEntity(
                        targetDate = epoch, dateOfPrediction = twoDaysAgoEpoch,
                        locationLat = lat, locationLon = lon, highTemp = 63f, lowTemp = 49f, condition = "Rain",
                        source = WeatherSource.SILURIAN.id, precipProbability = 85,
                        hourlyDayPrecipMax = 85, hourlyNightPrecipMax = null,
                        fetchedAt = baseMs + 6 * 3_600_000L, lastConfirmedAt = baseMs + 6 * 3_600_000L,
                    ),
                ),
            )
            db.dailyHistoryDao().insertAll(
                listOf(
                    DailyHistoryEntity(
                        date = epoch, source = WeatherSource.SILURIAN.id,
                        locationLat = lat, locationLon = lon,
                        computedHighTemp = 62f, computedLowTemp = 48f,
                        condition = "Rain", updatedAt = System.currentTimeMillis(),
                    ),
                ),
            )
        }

        val activity = launch(yesterday, WeatherSource.SILURIAN)
        val rainCard = activity.findViewById<View>(R.id.rain_graph_card)
        awaitCondition { rainCard.visibility == View.VISIBLE }

        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.rain_legend_day_group).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.rain_legend_night_group).visibility)

        // Toggle to Error mode -> rain evolution card hides.
        val modeButton = activity.findViewById<Button>(R.id.graph_mode_button)
        modeButton.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.GONE, rainCard.visibility)

        // Toggle back to Evolution mode -> rain evolution card returns.
        modeButton.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, rainCard.visibility)
    }

    @Test
    fun `rain evolution card stays hidden when snapshots contain no rain probabilities`() {
        val tomorrow = LocalDate.now().plusDays(1)
        val epoch = tomorrow.toEpochDay() * 86_400_000L
        val todayEpoch = LocalDate.now().toEpochDay() * 86_400_000L
        val now = System.currentTimeMillis()
        runBlocking {
            db.forecastDao().insertAll(
                listOf(
                    ForecastEntity(
                        targetDate = epoch, dateOfPrediction = todayEpoch,
                        locationLat = lat, locationLon = lon, highTemp = 66f, lowTemp = 50f, condition = "Clear",
                        source = WeatherSource.NWS.id,
                        fetchedAt = now - 6 * 3_600_000L, lastConfirmedAt = now - 6 * 3_600_000L,
                    ),
                    ForecastEntity(
                        targetDate = epoch, dateOfPrediction = todayEpoch,
                        locationLat = lat, locationLon = lon, highTemp = 67f, lowTemp = 51f, condition = "Clear",
                        source = WeatherSource.NWS.id,
                        fetchedAt = now - 3_600_000L, lastConfirmedAt = now - 3_600_000L,
                    ),
                ),
            )
        }

        val activity = launch(tomorrow, WeatherSource.NWS)
        val highCard = activity.findViewById<View>(R.id.high_graph_card)
        awaitCondition { highCard.visibility == View.VISIBLE }

        assertEquals(View.GONE, activity.findViewById<View>(R.id.rain_graph_card).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.today_cutoff_warning_text).visibility)
    }

    @Test
    fun `today cutoff warning shows when viewing today and hides on yesterday`() {
        val today = LocalDate.now()
        val zone = java.time.ZoneId.systemDefault()
        val todayEpoch = today.toEpochDay() * 86_400_000L
        val priorEpoch = today.minusDays(1).toEpochDay() * 86_400_000L
        val preCutoff = today.minusDays(1).atTime(20, 0).atZone(zone).toInstant().toEpochMilli()
        runBlocking {
            db.forecastDao().insertAll(
                listOf(
                    ForecastEntity(
                        targetDate = todayEpoch, dateOfPrediction = priorEpoch,
                        locationLat = lat, locationLon = lon, highTemp = 66f, lowTemp = 50f, condition = "Clear",
                        source = WeatherSource.NWS.id, fetchedAt = preCutoff, lastConfirmedAt = preCutoff,
                    ),
                ),
            )
        }

        val todayActivity = launch(today, WeatherSource.NWS)
        val warning = todayActivity.findViewById<TextView>(R.id.today_cutoff_warning_text)
        awaitCondition { warning.visibility == View.VISIBLE }
        assertEquals(View.VISIBLE, warning.visibility)
        assert(warning.text.toString().contains("Today bar")) { "Expected Today bar warning, got: ${warning.text}" }

        val yesterdayActivity = launch(today.minusDays(1), WeatherSource.NWS)
        val ySummary = yesterdayActivity.findViewById<TextView>(R.id.snapshot_summary_text)
        awaitCondition { ySummary.text.isNotEmpty() }
        assertEquals(View.GONE, yesterdayActivity.findViewById<View>(R.id.today_cutoff_warning_text).visibility)
    }

    /** The selected-source legend label above the evolution graphs uses the shared 22 sp (2026-12-12). */
    @Test
    fun `source legend label above the evolution graphs uses the shared doubled size`() {
        val tomorrow = LocalDate.now().plusDays(1)
        val epoch = tomorrow.toEpochDay() * 86_400_000L
        val todayEpoch = LocalDate.now().toEpochDay() * 86_400_000L
        val now = System.currentTimeMillis()
        runBlocking {
            db.forecastDao().insertAll(
                listOf(
                    ForecastEntity(
                        targetDate = epoch, dateOfPrediction = todayEpoch,
                        locationLat = lat, locationLon = lon, highTemp = 56f, lowTemp = 46f, condition = "Rain",
                        source = WeatherSource.SILURIAN.id, precipProbability = 80,
                        hourlyDayPrecipMax = 80, hourlyNightPrecipMax = 0,
                        fetchedAt = now - 2 * 3_600_000L, lastConfirmedAt = now - 3_600_000L,
                    ),
                ),
            )
        }
        val activity = launch(tomorrow, WeatherSource.SILURIAN)
        val legend = activity.findViewById<TextView>(R.id.legend_forecast_text)
        awaitCondition { legend.text.toString() == WeatherSource.SILURIAN.shortDisplayName }

        val expectedPx = android.util.TypedValue.applyDimension(
            android.util.TypedValue.COMPLEX_UNIT_SP,
            com.weatherwidget.shared.graph.ForecastEvolutionStyle.SOURCE_LEGEND_TEXT_SIZE_SP,
            activity.resources.displayMetrics,
        )
        println("legend '${legend.text}' textSize=${legend.textSize}px expected=${expectedPx}px")
        assertEquals(WeatherSource.SILURIAN.shortDisplayName, legend.text.toString())
        assertEquals(expectedPx, legend.textSize, 0.5f)
    }
}
