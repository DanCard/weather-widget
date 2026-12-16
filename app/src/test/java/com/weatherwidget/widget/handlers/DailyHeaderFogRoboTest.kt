package com.weatherwidget.widget.handlers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.toHourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.fog.ActiveFogLift
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.util.SunPositionUtils
import com.weatherwidget.widget.WidgetStateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Integration test for the Android daily header pipeline (`ActiveFogLift` -> `DailyHeaderResolver`
 * -> `HeaderContent` + `HeaderFit`) with upcoming dense fog (`Fog 8a`) stopping at 8 AM
 * (plans/261216-upcoming-dense-fog-header-tag.md).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class DailyHeaderFogRoboTest {
    private lateinit var context: Context
    private lateinit var stateManager: WidgetStateManager
    private val appWidgetId = 4243
    private val lat = 37.417
    private val lon = -122.089

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        stateManager = WidgetStateManager(context)
        stateManager.clearWidgetState(appWidgetId)
    }

    private fun epochMs(t: LocalDateTime) = t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun nwsRow(day: LocalDateTime, h: Int, visMi: Float, cond: String) = HourlyForecastEntity(
        dateTime = epochMs(day.withHour(h).withMinute(0).withSecond(0).withNano(0)),
        locationLat = lat,
        locationLon = lon,
        temperature = 40f,
        condition = cond,
        source = WeatherSource.NWS.id,
        precipProbability = 0,
        visibilityMi = visMi,
        fetchedAt = System.currentTimeMillis(),
    )

    @Test
    fun dailyHeaderShowsFog8aBefore8amAndClearsAt8am() {
        val zone = ZoneId.systemDefault()
        val at616 = LocalDateTime.of(2026, 12, 16, 6, 16)
        val rows = listOf(
            nwsRow(at616, 6, 0.49f, "Partly Sunny"),
            nwsRow(at616, 7, 0.72f, "Patchy Fog"),
            nwsRow(at616, 8, 0.24f, "Partly Sunny"),
            nwsRow(at616, 9, 0.50f, "Partly Sunny"),
            nwsRow(at616, 10, 2.01f, "Partly Sunny"),
        )
        val sharedRows = rows.map(HourlyForecastEntity::toHourlyForecast)

        fun resolveAt(now: LocalDateTime): DailyHeaderResolver.HeaderResolution {
            val fog = ActiveFogLift.resolve(
                observations = emptyList(),
                hourly = sharedRows,
                displaySourceId = WeatherSource.NWS.id,
                nowMs = epochMs(now),
                zone = zone,
            )
            return DailyHeaderResolver.resolveState(
                context = context,
                displaySource = WeatherSource.NWS,
                now = now,
                lat = lat,
                lon = lon,
                weatherByDate = emptyMap(),
                hourlyForecasts = rows,
                currentTempHourlyForecasts = rows,
                lastObservedTemp = 37.3f,
                observedAt = epochMs(now),
                dimensions = WidgetDimensions(cols = 5, rows = 2, widthDp = 400, heightDp = 180, isIconWidth = false),
                stateManager = stateManager,
                appWidgetId = appWidgetId,
                numColumns = 5,
                numRows = 2,
                useGraph = true,
                sunInfo = SunPositionUtils.getSunInfoOrUnknown(now, lat, lon),
                deltaFromYesterday = -10.8f,
                dateOffset = 0,
                skipYesterday = false,
                rainNow = null,
                activeFogLift = fog,
            )
        }

        val expected = "Fog " + ActiveFogLift.formatCompactTime(epochMs(at616.withHour(8).withMinute(0)), zone = zone)
        val before = resolveAt(at616)
        assertEquals(expected, before.state.fogLiftText)
        assertTrue("400dp daily header should fit upcoming fog tag", before.state.fit.showFogLift)

        val at800 = resolveAt(at616.withHour(8).withMinute(0))
        assertNull(at800.state.fogLiftText)
    }
}
