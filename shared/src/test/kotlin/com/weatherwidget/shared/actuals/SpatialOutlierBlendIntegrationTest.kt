package com.weatherwidget.shared.actuals

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.TemperatureOverlayLogic
import com.weatherwidget.shared.observations.NwsBlend
import com.weatherwidget.shared.observations.SpatialOutlierWeight
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * End-to-end integration tests wiring [SpatialOutlierWeight] through
 * [ActualTemperatureSeriesBuilder], [ActualsAggregator], [NwsBlend] (`SpatialInterpolator`),
 * [BlendTableFormatter], and [TemperatureOverlayLogic] using the 2026-12-17 KPAO incident.
 */
@Category(ShortDuration::class)
class SpatialOutlierBlendIntegrationTest {

    private val zone = ZoneId.of("America/Los_Angeles")
    private val lat = 37.4166
    private val lon = -122.0889
    private val pwsWeight = 0.05 // default 95% personal-station discount

    private fun ms(hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(2026, 12, 17, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun obs(
        stationId: String,
        tempF: Float,
        distanceKm: Float,
        timestampMs: Long,
        type: StationType = StationType.OFFICIAL,
    ) = ObservationReading(
        stationId = stationId,
        stationName = stationId,
        timestamp = timestampMs,
        temperature = tempF,
        condition = "Mist",
        locationLat = lat,
        locationLon = lon,
        distanceKm = distanceKm,
        stationType = type,
        api = WeatherSource.NWS.id,
        fetchedAt = timestampMs + 60_000L,
    )

    private fun hourlyForecasts(): List<HourlyForecast> =
        (6..16).map { h ->
            HourlyForecast(
                dateTime = ms(h),
                temperature = 46f + (h - 6) * 1.2f, // gentle 1.2°F/hr morning warm-up
                condition = "Mostly Cloudy",
                source = WeatherSource.NWS.id,
                locationLat = lat,
                locationLon = lon,
            )
        }

    private fun mountainViewSceneWithBadKpao(): List<ObservationReading> = listOf(
        // 10:45-10:55 baseline before the typo
        obs("AW020", 52.0f, 2.21f, ms(10, 55), StationType.PERSONAL),
        obs("KNUQ", 51.8f, 3.80f, ms(10, 55), StationType.OFFICIAL),
        obs("KPAO", 51.8f, 6.08f, ms(10, 47), StationType.OFFICIAL),
        obs("KSJC", 52.0f, 15.89f, ms(10, 53), StationType.OFFICIAL),
        // 11:10-11:15 cohort where KPAO reports typo 19/09 = 66.2°F
        obs("LOAC1", 54.0f, 8.31f, ms(11, 10), StationType.RAWS),
        obs("AW020", 53.0f, 2.21f, ms(11, 15), StationType.PERSONAL),
        obs("KNUQ", 51.8f, 3.80f, ms(11, 15), StationType.OFFICIAL),
        obs("KPAO", 66.2f, 6.08f, ms(11, 15), StationType.OFFICIAL),
        obs("KSJC", 53.6f, 15.89f, ms(11, 15), StationType.OFFICIAL),
    )

    @Test
    fun `KPAO 66_2F typo is ignored across series blend, NwsBlend, BlendTable, overlay, and daily high`() {
        val observations = mountainViewSceneWithBadKpao()
        val hourly = hourlyForecasts()
        val nowMs = ms(11, 15)

        // 1. ActualTemperatureSeriesBuilder + BlendTableFormatter + TemperatureOverlayLogic
        val series = ActualTemperatureSeriesBuilder.blendObservationSeries(
            observations = observations,
            hourlyForecasts = hourly,
            displaySourceId = WeatherSource.NWS.id,
            userLat = lat,
            userLon = lon,
            startMs = ms(10, 0),
            endMs = ms(12, 0),
            personalStationWeight = pwsWeight,
            zoneId = zone,
            captureBreakdowns = 1,
        )
        val breakdown = series.breakdowns.first()
        assertEquals(nowMs, breakdown.targetMs)
        // Without KPAO (~52.05°F); with KPAO unguarded it spiked to ~55.49°F.
        assertEquals(52.05f, breakdown.blendedTemp, 0.15f)

        val kpao = breakdown.contributions.single { it.stationId == "KPAO" }
        assertEquals(0.0, kpao.outlierFactor, 1e-9)
        assertEquals(0.0, kpao.weightShare, 1e-9)

        val table = BlendTableFormatter.format(breakdown, useCelsius = false, zoneId = zone)
        val kpaoRow = table.rows.single { it.station == "KPAO" }
        assertEquals(SpatialOutlierWeight.Status.IGNORED, kpaoRow.outlierStatus)
        assertEquals("0.0% !", kpaoRow.weightShare)
        val knuqRow = table.rows.single { it.station == "KNUQ" }
        assertEquals(SpatialOutlierWeight.Status.NORMAL, knuqRow.outlierStatus)
        assertTrue(!knuqRow.weightShare.endsWith("!"))

        val overlay = TemperatureOverlayLogic.selectNowDotStations(
            breakdowns = series.breakdowns,
            observations = observations,
            source = WeatherSource.NWS,
            maxRows = 5,
        )
        assertNotNull(overlay)
        assertEquals(SpatialOutlierWeight.Status.IGNORED, overlay!!.outlierStatuses["KPAO"])

        // 2. ActualsAggregator.resolveCurrentObservation matches ~52.05°F
        val current = ActualsAggregator.resolveCurrentObservationDetails(
            observations = observations,
            hourlyForecasts = hourly,
            displaySourceId = WeatherSource.NWS.id,
            userLat = lat,
            userLon = lon,
            nowMs = nowMs,
            zoneId = zone,
            personalStationWeight = pwsWeight,
        )
        assertNotNull(current)
        assertEquals(52.05f, current!!.temperature, 0.15f)
        assertEquals("KNUQ", current.dominantContribution?.contribution?.stationId)

        // 3. SpatialInterpolator via NwsBlend.current agrees (~52.05°F)
        val nwsBlend = NwsBlend.current(
            readings = observations,
            latitude = lat,
            longitude = lon,
            personalStationWeight = pwsWeight,
            nowMs = nowMs,
        )
        assertNotNull(nwsBlend)
        assertEquals(52.05f, nwsBlend!!.temperature, 0.15f)

        // 4. Daily high aggregation is not inflated by the 66.2°F spike
        val daily = ActualsAggregator.aggregate(
            observations = observations,
            hourlyForecasts = hourly,
            locationLat = lat,
            locationLon = lon,
            zoneId = zone,
            personalStationWeight = pwsWeight,
            sources = setOf(WeatherSource.NWS.id),
        ).single()
        assertTrue(
            "daily computedHighTemp should stay near ~52-53°F, not inflate to 55.5°F (got ${daily.computedHighTemp})",
            daily.computedHighTemp!! < 53.5f,
        )
    }

    @Test
    fun `KPAO 11_15 typo does not poison interpolation before 11_15 or after 11_47 recovery`() {
        // Real 2026-12-17 sequence: 10:47 (51.8°F) -> 11:15 (66.2°F typo) -> 11:47 (53.6°F recovery).
        val observations = mountainViewSceneWithBadKpao() + listOf(
            obs("KNUQ", 53.6f, 3.80f, ms(11, 35), StationType.OFFICIAL),
            obs("AW020", 54.0f, 2.21f, ms(11, 35), StationType.PERSONAL),
            obs("KSJC", 54.0f, 15.89f, ms(11, 35), StationType.OFFICIAL),
            obs("KPAO", 53.6f, 6.08f, ms(11, 47), StationType.OFFICIAL),
        )
        val series = ActualTemperatureSeriesBuilder.blendObservationSeries(
            observations = observations,
            hourlyForecasts = hourlyForecasts(),
            displaySourceId = WeatherSource.NWS.id,
            userLat = lat,
            userLon = lon,
            startMs = ms(10, 45),
            endMs = ms(12, 0),
            personalStationWeight = pwsWeight,
            zoneId = zone,
            captureBreakdowns = 10,
        )
        // Every blended point across 10:47..11:47 stays smoothly inside the real 51.5..54.0°F band;
        // no camel hump at 11:10 or 11:35 from linearly interpolating into the 66.2°F typo.
        for (point in series.observations) {
            assertTrue(
                "Blended point at ${point.timestamp} should stay inside 51.5..54.0°F (got ${point.temperature})",
                point.temperature in 51.5f..54.0f,
            )
        }
        // At 11:35 (between 11:15 typo and 11:47 recovery), KPAO interpolates cleanly from 10:47 -> 11:47.
        val at1135 = series.breakdowns.single { it.targetMs == ms(11, 35) }
        val kpaoAt1135 = at1135.contributions.single { it.stationId == "KPAO" }
        assertTrue(
            "KPAO at 11:35 should interpolate 10:47 (51.8) -> 11:47 (53.6), not use 66.2 (got ${kpaoAt1135.resolvedTemp})",
            kpaoAt1135.resolvedTemp in 52.5f..53.6f,
        )
        // At 11:15 itself, KPAO is still transparently listed with 0.0% outlier weight.
        val at1115 = series.breakdowns.single { it.targetMs == ms(11, 15) }
        val kpaoAt1115 = at1115.contributions.single { it.stationId == "KPAO" }
        assertEquals(0.0, kpaoAt1115.outlierFactor, 1e-9)
        assertEquals(0.0, kpaoAt1115.weightShare, 1e-9)
    }

    @Test
    fun `KPAO 11_15 typo is skipped as forward extrapolation anchor at 11_35 before 11_47 arrives`() {
        val observations = mountainViewSceneWithBadKpao() + listOf(
            obs("KNUQ", 53.6f, 3.80f, ms(11, 35), StationType.OFFICIAL),
            obs("AW020", 54.0f, 2.21f, ms(11, 35), StationType.PERSONAL),
            obs("KSJC", 54.0f, 15.89f, ms(11, 35), StationType.OFFICIAL),
        )
        val series = ActualTemperatureSeriesBuilder.blendObservationSeries(
            observations = observations,
            hourlyForecasts = hourlyForecasts(),
            displaySourceId = WeatherSource.NWS.id,
            userLat = lat,
            userLon = lon,
            startMs = ms(10, 0),
            endMs = ms(12, 0),
            personalStationWeight = pwsWeight,
            zoneId = zone,
            captureBreakdowns = 1,
        )
        val latest = series.breakdowns.first()
        assertEquals(ms(11, 35), latest.targetMs)
        val kpao = latest.contributions.single { it.stationId == "KPAO" }
        // Extrapolates from KPAO's last valid 10:47 reading (51.8°F), NOT from the 66.2°F typo.
        assertEquals(ms(10, 47), kpao.lastReadingMs)
        assertTrue("Expected ~52.8°F extrapolated from 10:47, got ${kpao.resolvedTemp}", kpao.resolvedTemp in 52.0f..53.5f)
        assertTrue("Blended temp at 11:35 stays clean ~53.5°F, got ${latest.blendedTemp}", latest.blendedTemp in 53.0f..54.0f)
    }

    @Test
    fun `broken NEAR_ZERO_KM station cannot hijack 100 percent of the blend when peers agree`() {
        val t = ms(11, 15)
        val readings = listOf(
            obs("BROKEN_LOCAL", 72.0f, 0.05f, t, StationType.OFFICIAL),
            obs("PEER_A", 52.0f, 3.0f, t, StationType.OFFICIAL),
            obs("PEER_B", 53.0f, 4.0f, t, StationType.OFFICIAL),
        )
        val series = ActualTemperatureSeriesBuilder.blendObservationSeries(
            observations = readings,
            hourlyForecasts = hourlyForecasts(),
            displaySourceId = WeatherSource.NWS.id,
            userLat = lat,
            userLon = lon,
            startMs = ms(10, 0),
            endMs = ms(12, 0),
            personalStationWeight = 1.0,
            zoneId = zone,
            captureBreakdowns = 1,
        )
        val blended = series.breakdowns.first()
        assertTrue("Expected ~52.4°F from agreeing peers, got ${blended.blendedTemp}", blended.blendedTemp in 52.0f..53.0f)
        assertEquals(0.0, blended.contributions.single { it.stationId == "BROKEN_LOCAL" }.weightShare, 1e-9)

        val idw = NwsBlend.current(readings, lat, lon, personalStationWeight = 1.0, nowMs = t)
        assertNotNull(idw)
        assertTrue("Expected SpatialInterpolator ~52.4°F, got ${idw!!.temperature}", idw.temperature in 52.0f..53.0f)
    }

    @Test
    fun `blend self-heals when neighboring stations warm up to confirm the reading`() {
        val t = ms(11, 45)
        val readings = listOf(
            obs("KNUQ", 65.0f, 3.80f, t, StationType.OFFICIAL),
            obs("KPAO", 66.2f, 6.08f, t, StationType.OFFICIAL),
            obs("KSJC", 65.5f, 15.89f, t, StationType.OFFICIAL),
        )
        val series = ActualTemperatureSeriesBuilder.blendObservationSeries(
            observations = readings,
            hourlyForecasts = hourlyForecasts(),
            displaySourceId = WeatherSource.NWS.id,
            userLat = lat,
            userLon = lon,
            startMs = ms(11, 0),
            endMs = ms(12, 0),
            personalStationWeight = pwsWeight,
            zoneId = zone,
            captureBreakdowns = 1,
        )
        val kpao = series.breakdowns.first().contributions.single { it.stationId == "KPAO" }
        assertEquals(1.0, kpao.outlierFactor, 1e-9)
        assertTrue("KPAO should regain normal weight share; got ${kpao.weightShare}", kpao.weightShare > 0.2)
    }
}
