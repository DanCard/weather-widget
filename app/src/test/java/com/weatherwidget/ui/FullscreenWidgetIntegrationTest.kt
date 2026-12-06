package com.weatherwidget.ui

import android.content.Context
import android.graphics.RectF
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.local.DailyHistoryEntity
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.local.RadarFrameEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.toDailyHistory
import com.weatherwidget.data.local.toReading
import com.weatherwidget.data.local.toRow
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.CloudScrubLogic
import com.weatherwidget.shared.graph.GraphRect
import com.weatherwidget.shared.graph.HourlyZoomCurve
import com.weatherwidget.shared.graph.RadarStripHitTest
import com.weatherwidget.shared.graph.RadarTicks
import com.weatherwidget.shared.graph.RainPeriodSelection
import com.weatherwidget.shared.graph.TemperatureOverlayLogic
import com.weatherwidget.shared.graph.ZoomStage
import com.weatherwidget.shared.radar.RadarRain
import com.weatherwidget.test.RobolectricTest
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.util.NavigationUtils
import com.weatherwidget.widget.CloudCoverGraphRenderer
import com.weatherwidget.widget.DailyForecastGraphRenderer
import com.weatherwidget.widget.FetchDotDebug
import com.weatherwidget.widget.PrecipitationGraphRenderer
import com.weatherwidget.widget.TemperatureGraphRenderer
import com.weatherwidget.widget.handlers.CloudCoverViewHandler
import com.weatherwidget.widget.handlers.DailyViewHandler
import com.weatherwidget.widget.handlers.DailyViewLogic
import com.weatherwidget.widget.handlers.GraphDayRequest
import com.weatherwidget.widget.handlers.PrecipViewHandler
import com.weatherwidget.widget.handlers.buildHourDataResult
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * End-to-end integration test across real Room SQLite DAOs, Android graph renderers, and `:shared`
 * interactive overlay/zoom modules that power [FullscreenWidgetActivity].
 */
@Category(LongDuration::class)
class FullscreenWidgetIntegrationTest : RobolectricTest() {

    private lateinit var db: WeatherDatabase
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val lat = 37.4220
    private val lon = -122.0841
    private val source = WeatherSource.NWS

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, WeatherDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `real Room data renders Daily, Temperature, Cloud, and Precipitation with interactive hit geometry`() = runTest {
        val zone = ZoneId.systemDefault()
        val now = LocalDateTime.now().withMinute(30).withSecond(0).withNano(0)
        val today = now.toLocalDate()
        val nowMs = now.atZone(zone).toInstant().toEpochMilli()

        val utcDayMs = { d: LocalDate -> d.toEpochDay() * 86_400_000L }

        // Seed forecasts (today + 4 future days) and 3 past days of daily_history
        val forecasts = (0L..4L).map { offset ->
            val d = today.plusDays(offset)
            ForecastEntity(
                targetDate = utcDayMs(d),
                dateOfPrediction = utcDayMs(today),
                source = source.id,
                locationLat = lat,
                locationLon = lon,
                highTemp = 68f + offset,
                lowTemp = 50f + offset,
                condition = if (offset == 1L) "Rain" else "Partly Cloudy",
                precipProbability = if (offset == 1L) 80 else 10,
                fetchedAt = nowMs - 600_000L,
            )
        }
        db.forecastDao().insertAll(forecasts)

        val historyRows = (1L..3L).map { back ->
            val d = today.minusDays(back)
            DailyHistoryEntity(
                date = utcDayMs(d),
                source = source.id,
                locationLat = lat,
                locationLon = lon,
                computedHighTemp = 65f - back,
                computedLowTemp = 48f - back,
                condition = "Partly Cloudy",
                updatedAt = nowMs,
            )
        }
        db.dailyHistoryDao().insertAll(historyRows)

        // Seed 36 hours of hourly forecasts centered around now
        val hourlyRows = (-12L..24L).map { h ->
            val dt = now.truncatedTo(java.time.temporal.ChronoUnit.HOURS).plusHours(h)
            val ms = dt.atZone(zone).toInstant().toEpochMilli()
            HourlyForecastEntity(
                dateTime = ms,
                source = source.id,
                locationLat = lat,
                locationLon = lon,
                temperature = 58f + (h % 6).toFloat() * 2f,
                precipProbability = if (h in 0L..4L) 75 else 15,
                precipAmountMm = if (h in 0L..4L) 1.5f else 0f,
                cloudCover = (30 + (h.toInt() * 5).coerceIn(-20, 60)).coerceIn(0, 100),
                condition = if (h in 0L..4L) "Rain" else "Partly Cloudy",
                fetchedAt = nowMs - 900_000L,
            )
        }
        db.hourlyForecastDao().insertAll(hourlyRows)

        // Seed official observation 18 minutes ago
        val obsTs = nowMs - 18 * 60_000L
        db.observationDao().insertAll(
            listOf(
                ObservationEntity(
                    stationId = "KNUQ",
                    stationName = "Moffett Field",
                    temperature = 61.2f,
                    timestamp = obsTs,
                    fetchedAt = nowMs - 3 * 60_000L,
                    distanceKm = 3.5f,
                    locationLat = lat,
                    locationLon = lon,
                    stationType = StationType.OFFICIAL,
                    api = source.id,
                    condition = "Partly Cloudy",
                ),
            ),
        )

        // Seed wet radar frame 20 minutes ago
        db.radarFrameDao().insertAll(
            listOf(
                RadarFrameEntity(
                    locationLat = lat,
                    locationLon = lon,
                    frameTimeMs = nowMs - 20 * 60_000L,
                    red = 0,
                    green = 200,
                    blue = 0,
                    alpha = 220,
                    stationRain = false,
                    fetchedAt = nowMs - 10 * 60_000L,
                ),
            ),
        )

        // Read back through real Room DAOs
        val storedForecasts = db.forecastDao().getForecastsInRangeBySource(
            startDate = utcDayMs(today.minusDays(5)),
            endDate = utcDayMs(today.plusDays(10)),
            lat = lat,
            lon = lon,
            source = source.id,
        )
        val storedHourly = db.hourlyForecastDao().getHourlyForecastsBySource(
            startDateTime = nowMs - 24L * 3_600_000L,
            endDateTime = nowMs + 36L * 3_600_000L,
            lat = lat,
            lon = lon,
            source = source.id,
        )
        val storedObs = db.observationDao().getObservationsInRange(
            startTs = nowMs - 24L * 3_600_000L,
            endTs = nowMs + 3_600_000L,
            lat = lat,
            lon = lon,
            apis = null,
        )
        val storedActuals = db.dailyHistoryDao().getExtremesInRange(
            startDate = utcDayMs(today.minusDays(10)),
            endDate = utcDayMs(today.plusDays(1)),
            lat = lat,
            lon = lon,
        ).associate { LocalDate.ofEpochDay(it.date / 86_400_000L) to it.toDailyHistory() }
        val storedRadar = db.radarFrameDao().getWetInRange(
            lat = lat,
            lon = lon,
            startMs = nowMs - 24L * 3_600_000L,
            endMs = nowMs + 3_600_000L,
        ).map { it.toRow() }

        // 1. Daily full-screen render with extraHistoryDays = 2 -> column hit boxes emitted
        val weatherByDate = DailyViewHandler.buildWeatherByDate(storedForecasts, source, today)
        val preparedDays = DailyViewLogic.prepareGraphDayInputs(
            GraphDayRequest(
                now = now,
                centerDate = NavigationUtils.getDisplayCenterDate(today, 0, false),
                today = today,
                weatherByDate = weatherByDate,
                forecastSnapshots = emptyMap(),
                numColumns = 5,
                displaySource = source,
                skipYesterday = false,
                skipHistory = false,
                hourlyForecasts = storedHourly,
                dailyActuals = storedActuals,
                currentTemps = storedObs,
                currentTemp = 61.2f,
                observedAt = obsTs,
                todayLabel = "Today",
                centerLat = lat,
                centerLon = lon,
                extraHistoryDays = 2,
            ),
        )
        assertEquals(7, preparedDays.size)
        var dailyCols: List<DailyForecastGraphRenderer.DailyColumnHitBox> = emptyList()
        DailyForecastGraphRenderer.renderGraph(
            context = context,
            days = preparedDays.map { it.renderDay },
            widthPx = 900,
            heightPx = 600,
            numColumns = preparedDays.size,
            useCelsius = false,
            onColumnsPlaced = { dailyCols = it },
        )
        assertEquals(7, dailyCols.size)

        // 2. Temperature render at narrow zoom -> FetchDotDebug exposes dot + stalenessBounds & station selection works
        val narrowZoom = HourlyZoomCurve.windowFor(HourlyZoomCurve.zoomFactorForStage(ZoomStage.NARROW, 6), 6)
        val builtTemp = buildHourDataResult(
            hourlyForecasts = storedHourly,
            centerTime = now,
            numColumns = 5,
            displaySource = source,
            zoom = narrowZoom,
            actuals = storedObs,
            captureBreakdowns = true,
        )
        assertTrue("expected non-empty temperature hours", builtTemp.hours.isNotEmpty())
        var dotDebug: FetchDotDebug? = null
        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = builtTemp.hours,
            widthPx = 900,
            heightPx = 600,
            currentTime = now,
            observedAt = obsTs,
            lastObservedTemp = 61.2f,
            numColumns = 5,
            onFetchDotResolved = { dotDebug = it },
            useCelsius = false,
        )
        assertNotNull("FetchDotDebug should be resolved", dotDebug)
        assertTrue("dot should be within window", dotDebug!!.withinWindow)
        assertNotNull("dotRadius should be populated for hit-testing", dotDebug!!.dotRadius)
        assertNotNull("stalenessBounds should be populated at narrow zoom", dotDebug!!.stalenessBounds)

        val dotGeom = TemperatureOverlayLogic.DotGeometry(dotDebug!!.fetchDotX!!, dotDebug!!.fetchY!!, dotDebug!!.dotRadius!!)
        val ageRect = dotDebug!!.stalenessBounds!!
        val ageGeom = TemperatureOverlayLogic.AgeLabelGeometry(
            GraphRect(ageRect.left, ageRect.top, ageRect.right, ageRect.bottom),
            dotDebug!!.observedAt,
        )
        assertEquals(
            TemperatureOverlayLogic.Target.FETCH_DOT_AGE,
            TemperatureOverlayLogic.resolveTarget(dotGeom, ageGeom, ageRect.centerX(), ageRect.centerY(), 20f, 12f),
        )
        val stationSelection = TemperatureOverlayLogic.selectNowDotStations(
            breakdowns = builtTemp.breakdowns,
            observations = storedObs.map { it.toReading() },
            source = source,
        )
        assertNotNull("Now-dot station selection should find KNUQ", stationSelection)
        assertEquals(listOf("KNUQ"), stationSelection!!.shown.map { it.stationId })

        // 3. Cloud Cover render -> CloudScrubGeometry emitted and selectable via CloudScrubLogic
        val wideZoom = HourlyZoomCurve.windowFor(HourlyZoomCurve.DEFAULT_ZOOM_FACTOR)
        val cloudHours = CloudCoverViewHandler.buildCloudHourDataList(
            hourlyForecasts = storedHourly,
            centerTime = now,
            numColumns = 5,
            displaySource = source,
            zoom = wideZoom,
            now = now,
        )
        var cloudGeom: CloudCoverGraphRenderer.CloudScrubGeometry? = null
        CloudCoverGraphRenderer.renderGraph(
            context = context,
            hours = cloudHours,
            widthPx = 900,
            heightPx = 600,
            currentTime = now,
            numColumns = 5,
            onScrubGeometryResolved = { cloudGeom = it },
        )
        assertNotNull("CloudScrubGeometry should be emitted", cloudGeom)
        assertTrue(cloudGeom!!.points.isNotEmpty())
        val midPt = cloudGeom!!.points[cloudGeom!!.points.size / 2]
        val scrubIdx = CloudScrubLogic.nearestIndex(
            pointXs = cloudGeom!!.points.map { it.x },
            pointerX = midPt.x,
            pointerY = (cloudGeom!!.graphTop + cloudGeom!!.graphBottom) / 2f,
            graphTop = cloudGeom!!.graphTop,
            graphBottom = cloudGeom!!.graphBottom,
        )
        assertEquals(cloudGeom!!.points.size / 2, scrubIdx)

        // 4. Precipitation render -> Radar/SimLoop pills & radar marks emitted, RadarStripHitTest matches
        val precipHours = PrecipViewHandler.buildPrecipHourDataList(
            hourlyForecasts = storedHourly,
            centerTime = now,
            numColumns = 5,
            displaySource = source,
            zoom = wideZoom,
            now = now,
            radarByHour = RadarRain.hourly(storedRadar, zone),
        )
        var radarPill: RectF? = null
        var simLoopPill: RectF? = null
        var marks: List<RadarTicks.Tick> = emptyList()
        var plotBottom = 0f
        PrecipitationGraphRenderer.renderGraph(
            context = context,
            hours = precipHours,
            widthPx = 900,
            heightPx = 600,
            currentTime = now,
            rainLabelMode = RainPeriodSelection.Mode.DAY_NIGHT,
            numColumns = 5,
            simLoopLabel = "🌧 Sim loop",
            radarLabel = "📡 Radar",
            onPillsPlaced = { r, sl, pb ->
                radarPill = r
                simLoopPill = sl
                plotBottom = pb
            },
            onRadarMarksPlaced = { m, pb ->
                marks = m
                plotBottom = pb
            },
        )
        assertTrue("expected radar or sim loop pill placed", radarPill != null || simLoopPill != null)
        assertTrue("expected radar tick marks placed", marks.isNotEmpty())
        val firstTick = marks.first()
        val detail = RadarStripHitTest.detailAt(
            marks = marks,
            xPx = firstTick.centerX,
            yPx = plotBottom - 4f,
            stripTop = plotBottom - 30f,
            stripBottom = plotBottom + 4f,
            slopPx = 12f,
            zone = zone,
        )
        assertNotNull("tapping radar tick should resolve shower detail text", detail)
    }
}
