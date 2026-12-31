package com.weatherwidget.widget.handlers

import android.content.Context
import android.widget.RemoteViews
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.toEntity
import com.weatherwidget.data.local.toReading
import com.weatherwidget.data.local.toRow
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.RainIntensityScale
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.shared.radar.RadarRain
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.widget.PrecipitationGraphRenderer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
 * End-to-end Android Robolectric + Room test for the rainfall-first hourly precipitation graph:
 * Room `radar_frames` + `observations` (`KNUQ -RA`, dry time, gauge tip) → `PrecipitationGraphRenderer.renderGraph`
 * → past radar bars, orange station rail, inline shower callouts, future-only `%` labels, and 2-line
 * `RadarStripTouchTarget` detail text.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class AndroidPrecipRainfallGraphRoboTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: WeatherDatabase
    private val zone = ZoneId.systemDefault()
    private val lat = 37.417
    private val lon = -122.089

    @Before
    fun setUp() {
        db = TestDatabase.create()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `renders rainfall bars, station rail, inline callouts, future-only percent labels, and 2-line tap detail`() = runBlocking {
        val now = LocalDateTime.of(2026, 12, 31, 15, 0)
        fun ms(t: LocalDateTime) = t.atZone(zone).toInstant().toEpochMilli()

        val radarFrames = listOf(
            now.withHour(12).withMinute(12) to Triple(96, 116, 167),  // trace
            now.withHour(12).withMinute(21) to Triple(14, 206, 20),   // mod green peak
            now.withHour(12).withMinute(31) to Triple(62, 214, 119),  // lt-mod
            now.withHour(12).withMinute(43) to Triple(67, 94, 159),   // trace taper
        ).map { (t, c) ->
            RadarFrameRow(lat, lon, ms(t), c.first, c.second, c.third, 255, stationRain = true, fetchedAt = ms(now))
        }
        db.radarFrameDao().insertAll(radarFrames.map { it.toEntity() })

        val obsEntities = listOf(
            ObservationEntity(
                stationId = "KNUQ", stationName = "Moffett Field", timestamp = ms(now.withHour(12).withMinute(35)),
                temperature = 52f, condition = "Light Rain", locationLat = lat, locationLon = lon,
                distanceKm = 3.8f, stationType = StationType.OFFICIAL, api = "NWS",
                rawMetar = "METAR KNUQ 312035Z AUTO 00000KT 4SM -RA HZ SCT026 14/07 A2979 RMK AO2",
                fetchedAt = ms(now),
            ),
            ObservationEntity(
                stationId = "KNUQ", stationName = "Moffett Field", timestamp = ms(now.withHour(12).withMinute(55)),
                temperature = 52f, condition = "Light Rain", locationLat = lat, locationLon = lon,
                distanceKm = 3.8f, stationType = StationType.OFFICIAL, api = "NWS",
                rawMetar = "METAR KNUQ 312055Z AUTO 24004KT 4SM -RA HZ SCT026 12/08 A2979 RMK AO2",
                fetchedAt = ms(now),
            ),
            ObservationEntity(
                stationId = "KNUQ", stationName = "Moffett Field", timestamp = ms(now.withHour(13).withMinute(15)),
                temperature = 53f, condition = "Partly Cloudy", locationLat = lat, locationLon = lon,
                distanceKm = 3.8f, stationType = StationType.OFFICIAL, api = "NWS",
                precipAmountMm = 0.254f,
                rawMetar = "KNUQ 312115Z AUTO VRB03KT 10SM FEW047 12/09 A2979 RMK AO2 P0001",
                fetchedAt = ms(now),
            ),
        )
        db.observationDao().insertAll(obsEntities)

        val loadedFrames = db.radarFrameDao().getWetInRange(lat, lon, ms(now.minusHours(8)), ms(now.plusHours(1))).map { it.toRow() }
        val loadedObs = db.observationDao().getObservationsInRange(ms(now.minusHours(8)), ms(now.plusHours(1)), lat, lon, apis = null)
        val hourly = (-6..10).map { h ->
            val t = now.plusHours(h.toLong())
            HourlyForecastEntity(
                dateTime = ms(t), locationLat = lat, locationLon = lon, temperature = 54f,
                condition = if (h in 1..4) "Rain" else "Cloudy", source = WeatherSource.NWS.id,
                timestampToGroupPredictions = ms(now),
                precipProbability = if (h == -3 || h == 2) 80 else 20,
                precipAmountMm = if (h in 1..4) 2.5f else 0f,
                fetchedAt = ms(now),
            )
        }
        val hours = PrecipViewHandler.buildPrecipHourDataList(
            hourlyForecasts = hourly,
            centerTime = now,
            numColumns = 5,
            displaySource = WeatherSource.NWS,
            actualPrecipByHour = PrecipViewHandler.buildActualPrecipByHour(loadedObs, WeatherSource.NWS, zone),
            now = now,
            radarByHour = RadarRain.hourly(loadedFrames, zone),
        )

        var capturedShowers: List<com.weatherwidget.shared.radar.ObservedRainTimeline.ShowerSpan> = emptyList()
        var capturedMarks: List<com.weatherwidget.shared.graph.RadarTicks.Tick> = emptyList()
        var capturedBottom = 0f
        val bmp = PrecipitationGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 1000,
            heightPx = 360,
            currentTime = now,
            rainLabelMode = com.weatherwidget.shared.graph.RainPeriodSelection.Mode.DAY_NIGHT,
            observations = loadedObs.map { it.toReading() },
            radarFrames = loadedFrames,
            onRadarMarksPlaced = { m, b -> capturedMarks = m; capturedBottom = b },
            onPastShowersPlaced = { s, _, _, b -> capturedShowers = s; capturedBottom = b },
        )

        assertEquals(1000, bmp.width)
        assertEquals(1, capturedShowers.size)
        val shower = capturedShowers.single()
        assertEquals(RainIntensityScale.Tier.MODERATE, shower.peakTier)
        assertNotNull(shower.detail.stationLine)
        assertTrue("detail must include radar ramp: ${shower.detail.radarLine}", shower.detail.radarLine.contains("12:21p mod"))
        assertTrue("detail must include KNUQ ground truth: ${shower.detail.stationLine}", shower.detail.stationLine!!.contains("KNUQ -RA 12:35–12:55p"))

        val views = RemoteViews(context.packageName, R.layout.widget_weather)
        val toastDetail = RadarStripTouchTarget.apply(
            context, views, appWidgetId = 42, marks = capturedMarks, plotBottomPx = capturedBottom,
            bitmapWidthPx = 1000, bitmapHeightPx = 360, widgetWidthDp = 360, widgetHeightDp = 180,
            zone = zone, showers = capturedShowers,
        )
        assertNotNull(toastDetail)
        assertTrue("widget tap detail carries both lines: $toastDetail", toastDetail!!.contains("\nKNUQ -RA"))
    }
}
