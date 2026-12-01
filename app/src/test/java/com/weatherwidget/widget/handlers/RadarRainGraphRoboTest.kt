package com.weatherwidget.widget.handlers

import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.toEntity
import com.weatherwidget.data.local.toRow
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.RadarTicks
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.shared.radar.RadarRain
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.widget.PrecipitationGraphRenderer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
 * Android's hourly rain graph with radar, the widget's path end to end below the bitmap: frames in Room
 * → [RadarRain.hourly] → [PrecipViewHandler.buildPrecipHourDataList] → [PrecipitationGraphRenderer.calculateLayout]
 * gives the same ticks and label desktop draws (plans/261129-radar-observed-rain-history.md).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class RadarRainGraphRoboTest {
    private lateinit var db: WeatherDatabase
    private val zone = ZoneId.systemDefault()
    private val lat = 37.417
    private val lon = -122.089
    private val day = LocalDateTime.of(2026, 11, 29, 0, 0)
    private val now = day.withHour(14)

    private fun ms(t: LocalDateTime) = t.atZone(zone).toInstant().toEpochMilli()

    @Before
    fun open() {
        db = TestDatabase.create()
    }

    @After
    fun close() = db.close()

    private val hourly = (0 until 24).map { h ->
        HourlyForecastEntity(
            dateTime = ms(day.plusHours(h.toLong())), locationLat = lat, locationLon = lon, temperature = 60f,
            condition = "Cloudy", source = WeatherSource.NWS.id, precipProbability = 20 + h, fetchedAt = 1L,
        )
    }

    @Test
    fun `stored radar frames become ticks and an Act 0 radar label on the rain graph`() = runBlocking {
        // 9:00-9:40 blue, the 9:00 frame confirmed by a station; one dry frame.
        val frames = (0..4).map { m ->
            RadarFrameRow(lat, lon, ms(day.withHour(9).plusMinutes(m * 10L)), 86, 149, 193, 255, stationRain = m == 0, fetchedAt = 0L)
        } + RadarFrameRow(lat, lon, ms(day.withHour(12)), 0, 0, 0, 0, fetchedAt = 0L)
        db.radarFrameDao().insertAll(frames.map { it.toEntity() })

        val stored = db.radarFrameDao().getWetInRange(lat, lon, ms(day), ms(day.plusDays(1))).map { it.toRow() }
        assertEquals("dry frames are not read back", 5, stored.size)
        val radarByHour = RadarRain.hourly(stored, zone)

        val hours = PrecipViewHandler.buildPrecipHourDataList(
            hourlyForecasts = hourly,
            centerTime = now,
            numColumns = 8,
            displaySource = WeatherSource.NWS,
            // KNUQ measured 0 every hour.
            actualPrecipByHour = (0 until 14).associate { day.plusHours(it.toLong()) to 0f },
            now = now,
            radarByHour = radarByHour,
        )
        val nine = hours.single { it.dateTime == day.withHour(9) }
        assertEquals(RadarRain.Kind.SPRINKLES to 50, nine.radar?.let { it.kind to it.wetMinutes })

        val measurer = PrecipitationGraphRenderer.TextMeasurer(
            measureProbabilityText = { 20f }, getProbabilityTextBounds = { -10f to 2f },
            measureRainAmountText = { it.length * 6f }, getRainAmountTextBounds = { -12f to 3f },
            measureActualRainAmountText = { it.length * 6f }, getActualRainAmountTextBounds = { -12f to 3f },
            dpToPx = { it }, measureNowText = { 30f }, getNowTextBounds = { -10f to 2f },
            measureDayText = { _, _ -> 30f }, getDayTextBounds = { -10f to 2f },
        )
        val layout = PrecipitationGraphRenderer.calculateLayout(
            hours = hours, widthPx = 1200, heightPx = 400, currentTime = now,
            rainLabelMode = com.weatherwidget.shared.graph.RainPeriodSelection.Mode.DAY_NIGHT,
            showHourlyIcons = false, textMeasurer = measurer,
        )
        println("RadarRainGraphRoboTest ticks=${layout.radarTicks} blocks=${layout.windowBlocks.map { it.text }}")
        // One mark per frame, each in its own 10-min slot (plans/261130-hourly-radar-drops-and-detail.md).
        val nineIndex = hours.indexOf(nine)
        assertEquals(5, layout.radarTicks.size)
        layout.radarTicks.forEachIndexed { k, tick ->
            assertEquals(layout.hourWidth * nineIndex + layout.hourWidth * k * 10f / 60f, tick.left, 0.01f)
            assertEquals(layout.hourWidth * nineIndex + layout.hourWidth * (k + 1) * 10f / 60f, tick.right, 0.01f)
        }
        val slotPx = layout.hourWidth / 6f
        val expectedShape = if (slotPx >= RadarTicks.DROP_MIN_SLOT_DP) RadarTicks.Shape.DROP else RadarTicks.Shape.TICK
        assertTrue(layout.radarTicks.all { it.shape == expectedShape })
        assertEquals(RadarRain.Kind.SPRINKLES, layout.radarTicks.first().kind)
        // Day/night mode: the radar note is the last line of its window's block.
        val radarLines = layout.windowBlocks.flatMap { b -> b.block.lines.filter { l -> l.runs.any { it.role == com.weatherwidget.shared.graph.RainWindowLabels.Role.RADAR } } }
        assertEquals(listOf("Act 0 · radar sprinkles 9:00–9:40a"), radarLines.map { l -> l.runs.single().text })
        assertTrue(layout.windowBlocks.none { b -> b.text.contains("Act .") })

        // Heading alternates between "8a–8p" and "Day" on a 3-minute clock bucket.
        val headingNow = layout.windowBlocks.single().block.lines.first().runs.single().text
        val layoutThreeMinLater = PrecipitationGraphRenderer.calculateLayout(
            hours = hours, widthPx = 1200, heightPx = 400, currentTime = now.plusMinutes(3),
            rainLabelMode = com.weatherwidget.shared.graph.RainPeriodSelection.Mode.DAY_NIGHT,
            showHourlyIcons = false, textMeasurer = measurer,
        )
        val headingLater = layoutThreeMinLater.windowBlocks.single().block.lines.first().runs.single().text
        println("RadarRainGraphRoboTest headings: now=$headingNow +3m=$headingLater")
        assertEquals(setOf("8a–8p", "Day"), setOf(headingNow, headingLater))
    }

    /** The daily view's request carries radar per date into the render data, flagged for the radar colour. */
    @Test
    fun `daily graph days carry the radar label and flag`() {
        val sunday = day.toLocalDate()
        val monday = sunday.plusDays(1)
        val frames = listOf(RadarFrameRow(lat, lon, ms(day.withHour(9)), 86, 149, 193, 255, stationRain = true, fetchedAt = 0L))
        val days = DailyViewLogic.prepareGraphDayInputs(
            now = monday.atTime(10, 0), centerDate = monday, today = monday,
            weatherByDate = emptyMap(), forecastSnapshots = emptyMap(), numColumns = 5,
            displaySource = WeatherSource.NWS, skipYesterday = false, skipHistory = false,
            hourlyForecasts = emptyList(), todayLabel = "Today", centerLat = lat, centerLon = lon,
            radarByDate = RadarRain.dayNightByDate(frames, listOf(sunday), zone),
        ).map(DailyViewLogic.PreparedGraphDay::renderDay)
        val sun = days.single { it.date == sunday }
        println("RadarRainGraphRoboTest daily sunday=${sun.rainData}")
        assertEquals("sprinkles", sun.rainData.dailyRainLabelText)
        assertTrue(sun.rainData.dailyRainLabelIsRadar)
        // One blue frame: 0.2 mm/h for 10 minutes.
        assertEquals(0.2f / 6, sun.rainData.dailyRainRadarMm, 1e-5f)
    }
}
