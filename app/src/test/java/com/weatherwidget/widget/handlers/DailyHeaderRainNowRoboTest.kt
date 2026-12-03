package com.weatherwidget.widget.handlers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.AndroidRadarNowStore
import com.weatherwidget.shared.actuals.TomorrowIoActuals
import com.weatherwidget.shared.observations.RadarNowSample
import com.weatherwidget.shared.observations.RainNow
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.util.SunPositionUtils
import com.weatherwidget.widget.AndroidRainNow
import com.weatherwidget.widget.WidgetStateManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Stored rows and the stored radar sample → [AndroidRainNow] → [DailyHeaderResolver] → the header
 * drawable (plans/261115-header-rain-now-dots.md): KNUQ `-RA` paints the light teardrops over a clear
 * forecast (plans/261203-light-rain-teardrops.md); dry stations with no radar keep the forecast icon.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class DailyHeaderRainNowRoboTest {
    private lateinit var context: Context
    private lateinit var stateManager: WidgetStateManager
    private val appWidgetId = 4343
    private val lat = 37.417
    private val lon = -122.089

    @Before
    fun setUp() {
        ShadowLog.stream = System.out
        context = ApplicationProvider.getApplicationContext()
        WeatherDatabase.setIsTesting(true)
        WeatherDatabase.setDatabaseForTesting(TestDatabase.create())
        stateManager = WidgetStateManager(context)
        stateManager.clearWidgetState(appWidgetId)
        context.getSharedPreferences("radar_now", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        WeatherDatabase.resetInstanceForTesting()
        WeatherDatabase.setIsTesting(false)
    }

    private fun epochMs(t: LocalDateTime) = t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun clearHourly(now: LocalDateTime) = (-2L..8L).map { offset ->
        HourlyForecastEntity(
            dateTime = epochMs(now.withMinute(0).withSecond(0).withNano(0).plusHours(offset)),
            locationLat = lat, locationLon = lon, temperature = 55f, condition = "Clear", cloudCover = 0,
            source = WeatherSource.NWS.id, precipProbability = 0, fetchedAt = System.currentTimeMillis(),
        )
    }

    private fun knuq(at: Long, raw: String) = ObservationEntity(
        stationId = "KNUQ", stationName = "Moffett", timestamp = at, temperature = 54f, condition = "",
        locationLat = lat, locationLon = lon, distanceKm = 3.8f, stationType = StationType.OFFICIAL,
        api = WeatherSource.NWS.id, isMetar = true, rawMetar = raw,
    )

    private fun iconRes(now: LocalDateTime, source: WeatherSource = WeatherSource.NWS) = runBlocking {
        val rows = clearHourly(now)
        val level = AndroidRainNow.level(context, lat, lon, source, where = "test", nowMs = epochMs(now))
        println("RAIN_NOW level=$level")
        DailyHeaderResolver.resolveState(
            context = context, displaySource = source, now = now, lat = lat, lon = lon,
            weatherByDate = emptyMap(), hourlyForecasts = rows, currentTempHourlyForecasts = rows,
            lastObservedTemp = 54f, observedAt = epochMs(now),
            dimensions = WidgetDimensions(cols = 5, rows = 2, widthDp = 400, heightDp = 180, isIconWidth = false),
            stateManager = stateManager, appWidgetId = appWidgetId, numColumns = 5, numRows = 2, useGraph = true,
            sunInfo = SunPositionUtils.getSunInfoOrUnknown(now, lat, lon), deltaFromYesterday = null,
            dateOffset = 0, skipYesterday = false, rainNow = level,
        ).state.iconRes
    }

    /** Real Room rows → [AndroidRainNow] → header: METAR intensity picks the drop count (plans/261203-radar-gradient-drop-count.md). */
    @Test
    fun `stored KNUQ drizzle, light, moderate and heavy rain paint 3, 4, 10 and 14 teardrops`() = runBlocking {
        val now = LocalDateTime.now().withSecond(0).withNano(0)
        val dry = iconRes(now)
        assertNotEquals("dry forecast icon is not teardrops", R.drawable.ic_weather_rain_now_4, dry)
        val dao = WeatherDatabase.getDatabase(context).observationDao()
        val expected = listOf(
            "-DZ" to R.drawable.ic_weather_rain_now_3,
            "-RA BR" to R.drawable.ic_weather_rain_now_4,
            "RA BR" to R.drawable.ic_weather_rain_now_10,
            "+RA BR" to R.drawable.ic_weather_rain_now_14,
        )
        expected.forEachIndexed { i, (wx, drawable) ->
            // Each newer report replaces the last as KNUQ's newest.
            dao.insertAll(listOf(knuq(epochMs(now.minusMinutes(20L - 5 * i)), "KNUQ 160455Z AUTO 33004KT 2SM $wx OVC008 12/12 A3008 RMK AO2")))
            val icon = iconRes(now)
            println("HEADER wx=$wx icon=${context.resources.getResourceEntryName(icon)}")
            assertEquals("KNUQ $wx", drawable, icon)
        }
    }

    /** Green `14,214,20` (hue ≈ 121°) draws 6; this morning's cyan `92,181,198` 2 and teal `83,210,167` 4. */
    @Test
    fun `stored radar samples paint the gradient while stations read dry`() {
        val now = LocalDateTime.now().withSecond(0).withNano(0)
        runBlocking {
            WeatherDatabase.getDatabase(context).observationDao().insertAll(
                listOf(knuq(epochMs(now.minusMinutes(5)), "KNUQ 160455Z AUTO 33004KT 10SM OVC008 12/11 A3008 RMK AO2")),
            )
        }
        assertNotEquals(R.drawable.ic_weather_rain_now_6, iconRes(now))
        val store = AndroidRadarNowStore(context)
        for ((rgb, drawable) in listOf(
            Triple(14, 214, 20) to R.drawable.ic_weather_rain_now_6,
            Triple(92, 181, 198) to R.drawable.ic_weather_rain_now_2,
            Triple(83, 210, 167) to R.drawable.ic_weather_rain_now_4,
        )) {
            store.write(RadarNowSample(lat, lon, epochMs(now.minusMinutes(3)), rgb.first, rgb.second, rgb.third, 255))
            val icon = iconRes(now)
            println("HEADER radar=$rgb icon=${context.resources.getResourceEntryName(icon)}")
            assertEquals("radar $rgb", drawable, icon)
        }
    }

    /** Stored blue radar + stored dry KNUQ → one teardrop; a stored KNUQ -DZ report → three (plans/261130-rain-now-radar-trace-drop.md). */
    @Test
    fun `a stored blue radar sample with KNUQ dry paints one teardrop, KNUQ drizzle three`() {
        val now = LocalDateTime.now().withSecond(0).withNano(0)
        val dao = WeatherDatabase.getDatabase(context).observationDao()
        runBlocking {
            dao.insertAll(listOf(knuq(epochMs(now.minusMinutes(20)), "KNUQ 160455Z AUTO 00000KT 10SM BKN060 BKN110 15/12 A2974 RMK AO2")))
        }
        AndroidRadarNowStore(context).write(RadarNowSample(lat, lon, epochMs(now.minusMinutes(1)), 73, 99, 161, 255))
        assertEquals(R.drawable.ic_weather_rain_now_1, iconRes(now))
        runBlocking {
            dao.insertAll(listOf(knuq(epochMs(now.minusMinutes(5)), "KNUQ 160455Z AUTO 00000KT 6SM -DZ BKN060 15/12 A2974 RMK AO2")))
        }
        assertEquals(R.drawable.ic_weather_rain_now_3, iconRes(now))
    }

    @Test
    fun `Tomorrow io rain paints the dots only while Tomorrow io is displayed`() = runBlocking {
        val now = LocalDateTime.now().withSecond(0).withNano(0)
        WeatherDatabase.getDatabase(context).observationDao().insertAll(
            listOf(
                ObservationEntity(
                    stationId = TomorrowIoActuals.FIVE_MINUTE_HISTORY_STATION_ID, stationName = "Tomorrow.io",
                    timestamp = epochMs(now.minusMinutes(5)), temperature = 54f, condition = "Drizzle",
                    locationLat = lat, locationLon = lon, distanceKm = 0f, stationType = StationType.OFFICIAL,
                    api = WeatherSource.TOMORROW_IO.id,
                ),
            ),
        )
        assertEquals(null, AndroidRainNow.level(context, lat, lon, WeatherSource.NWS, "test", epochMs(now)))
        assertEquals(
            RainNow.Now(RainNow.Level.LIGHT, 3),
            AndroidRainNow.level(context, lat, lon, WeatherSource.TOMORROW_IO, "test", epochMs(now)),
        )
    }
}
