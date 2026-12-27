package com.weatherwidget.shared.graph

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

@Category(ShortDuration::class)
class DewPointSeriesTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val day = LocalDate.of(2026, 12, 27)
    private fun at(h: Int, m: Int = 0) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

    private fun obs(
        h: Int,
        m: Int = 0,
        tempF: Float,
        dewF: Float? = null,
        rawMetar: String? = null,
        station: String = "KNUQ",
        km: Float = 3.8f,
        api: String = "NWS",
        type: StationType = StationType.OFFICIAL,
        qcFailed: Boolean = false,
    ) = ObservationReading(
        stationId = station,
        stationName = station,
        timestamp = at(h, m),
        temperature = tempF,
        condition = "Fog",
        locationLat = 37.417,
        locationLon = -122.089,
        distanceKm = km,
        stationType = type,
        api = api,
        qcFailed = qcFailed,
        isMetar = rawMetar != null,
        rawMetar = rawMetar,
        dewPointF = dewF,
    )

    private fun hour(h: Int, tempF: Float, dewF: Float?, source: String = "NWS") = HourlyForecast(
        dateTime = at(h),
        temperature = tempF,
        condition = "Fog",
        source = source,
        dewPointF = dewF,
    )

    @Test
    fun `decodes pre-migration rawMetar dew point and starts forecast on forecast curve without vertical cliff`() {
        val observations = listOf(
            // Pre-migration row: dewPointF is null, rawMetar has 09/09 (48.2°F / 48.2°F)
            obs(2, 55, tempF = 48.2f, dewF = null, rawMetar = "KNUQ 271055Z AUTO 00000KT M1/4SM FG OVC002 09/09 A3028 RMK AO2"),
            obs(3, 55, tempF = 48.2f, dewF = 48.2f, rawMetar = "KNUQ 271155Z AUTO 00000KT 1/4SM FG OVC003 09/09 A3027 RMK AO2"),
        )
        val hourly = listOf(
            hour(3, 42f, 42f),
            hour(4, 41f, 41f),
            hour(5, 41f, 40.5f),
            hour(6, 50f, 47f), // spread 3°F -> unsaturated
            hour(7, 54f, 46f),
        )
        val series = DewPointSeries.build(
            hourly = hourly,
            observations = observations,
            displaySourceId = "NWS",
            nowMs = at(4, 15),
            windowStartMs = at(0),
            windowEndMs = at(12),
        )

        assertEquals(1, series.observedSegments.size)
        assertEquals(2, series.observedSegments[0].size)
        assertEquals(48.2f, series.observedSegments[0][0].dewPointF, 0.05f)

        // Forecast starts at 3:55 interpolated along the forecast curve (~41.08°F), NOT anchored to 48.2°F observed
        assertEquals(1, series.forecastSegments.size)
        assertEquals(at(3, 55), series.forecastSegments[0].first().timeMs)
        assertEquals(41.08f, series.forecastSegments[0].first().dewPointF, 0.05f)
        assertEquals(5, series.forecastSegments[0].size)

        // Saturation runs stay separate between observed (48.2°F) and forecast (~41°F), stopping before 6:00
        assertEquals(2, series.saturationRuns.size)
        assertTrue(series.saturationRuns.none { it.isFrost })
        assertEquals(at(3, 55), series.saturationRuns[0].points.last().timeMs)
        assertEquals(48.2f, series.saturationRuns[0].points.last().dewPointF, 0.05f)
        assertEquals(41.08f, series.saturationRuns[1].points.first().dewPointF, 0.05f)
        assertEquals(at(5), series.saturationRuns[1].points.last().timeMs)

        // Interpolation works for both observed and future hours
        val midObs = DewPointSeries.pointAt(series, at(3, 25))
        assertNotNull(midObs)
        assertEquals(48.2f, midObs!!.dewPointF, 0.1f)
        val midFcst = DewPointSeries.pointAt(series, at(6, 30))
        assertNotNull(midFcst)
        assertEquals(46.5f, midFcst!!.dewPointF, 0.1f)
    }

    @Test
    fun `splits observed curve across gaps wider than 3 hours and prefers nearest official station`() {
        val observations = listOf(
            obs(1, 0, tempF = 48f, dewF = 48f, station = "KNUQ", km = 3.8f),
            obs(1, 30, tempF = 45f, dewF = 40f, station = "KSJC", km = 11.0f), // ignored (within 75m of KNUQ)
            obs(5, 0, tempF = 47f, dewF = 47f, station = "KNUQ", km = 3.8f), // 4h gap -> split
            obs(6, 0, tempF = 47f, dewF = 47f, station = "KNUQ", km = 3.8f),
            obs(6, 15, tempF = 99f, dewF = 99f, station = "KNUQ", km = 3.8f, qcFailed = true), // excluded
        )
        val series = DewPointSeries.build(
            hourly = emptyList(),
            observations = observations,
            displaySourceId = "NWS",
            nowMs = at(7),
            windowStartMs = at(0),
            windowEndMs = at(12),
        )

        assertEquals(2, series.observedSegments.size)
        assertEquals(1, series.observedSegments[0].size)
        assertEquals(2, series.observedSegments[1].size)
    }

    @Test
    fun `tags frost saturation runs separately when temperature drops to 34F or below`() {
        val hourly = listOf(
            hour(2, 36f, 35.5f), // saturated, non-frost
            hour(3, 34f, 33.5f), // saturated, frost
            hour(4, 32f, 32.0f), // saturated, frost
            hour(5, 36f, 31.0f), // dry
        )
        val series = DewPointSeries.build(
            hourly = hourly,
            observations = emptyList(),
            displaySourceId = "NWS",
            nowMs = at(1),
            windowStartMs = at(0),
            windowEndMs = at(8),
        )

        assertEquals(2, series.saturationRuns.size)
        assertFalse(series.saturationRuns[0].isFrost)
        assertTrue(series.saturationRuns[1].isFrost)
        // Frost run shares the transition vertex for seamless drawing
        assertEquals(3, series.saturationRuns[1].points.size)
    }

    @Test
    fun `returns empty forecast segments for sources without dew point such as Silurian`() {
        val hourly = listOf(
            hour(4, 48f, null, source = "SILURIAN"),
            hour(5, 49f, null, source = "SILURIAN"),
        )
        val series = DewPointSeries.build(
            hourly = hourly,
            observations = emptyList(),
            displaySourceId = "SILURIAN",
            nowMs = at(4),
            windowStartMs = at(0),
            windowEndMs = at(12),
        )
        assertTrue(series.isEmpty)
        assertNull(DewPointSeries.pointAt(series, at(4)))
    }

    @Test
    fun `monotoneCubics never overshoots vertically or loops horizontally on uneven intervals`() {
        // Uneven x-spacing (60px then 10px then 60px) with a sharp step (y: 100 -> 100 -> 60 -> 60)
        val coords = listOf(0f to 100f, 60f to 100f, 70f to 60f, 130f to 60f)
        val cubics = DewPointSeries.monotoneCubics(coords)
        assertEquals(3, cubics.size)
        for (seg in cubics) {
            assertTrue(seg.cp1x in seg.x0..seg.x1)
            assertTrue(seg.cp2x in seg.x0..seg.x1)
            val yMin = minOf(seg.y0, seg.y1)
            val yMax = maxOf(seg.y0, seg.y1)
            assertTrue(seg.cp1y in yMin..yMax)
            assertTrue(seg.cp2y in yMin..yMax)
        }
    }
}
