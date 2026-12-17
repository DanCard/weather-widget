package com.weatherwidget.shared.actuals

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.NwsBlend
import com.weatherwidget.shared.observations.ObservationOrigin
import com.weatherwidget.test.category.ShortDuration
import com.weatherwidget.widget.CurrentTempRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Multi-component integration tests covering the 2026-12-16 desktop stall scene across
 * [ActualTemperatureSeriesBuilder], [ActualsAggregator], [CurrentTempRun], and [NwsBlend] /
 * [com.weatherwidget.shared.util.SpatialInterpolator].
 */
@Category(ShortDuration::class)
class GaussianTimeDecayBlendIntegrationTest {

    private val zone = ZoneId.of("America/Los_Angeles")
    private val lat = 37.4166
    private val lon = -122.0889

    @Before
    fun resetCache() {
        ActualsAggregator.blendCache.clear()
    }

    private fun ms(hour: Int, minute: Int): Long =
        LocalDateTime.of(2026, 12, 16, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun obs(
        stationId: String,
        hour: Int,
        minute: Int,
        temp: Float,
        distanceKm: Float,
        type: StationType = StationType.OFFICIAL,
    ) = ObservationReading(
        stationId = stationId,
        stationName = stationId,
        timestamp = ms(hour, minute),
        temperature = temp,
        condition = "Clear",
        locationLat = lat,
        locationLon = lon,
        distanceKm = distanceKm,
        stationType = type,
        api = WeatherSource.NWS.id,
        fetchedAt = ms(hour, minute) + 60_000L,
    )

    private fun forecasts(): List<HourlyForecast> = listOf(
        13 to 60f,
        14 to 60f,
        15 to 61f,
        16 to 59f,
        17 to 56f,
    ).map { (hour, temp) ->
        HourlyForecast(
            dateTime = ms(hour, 0),
            temperature = temp,
            condition = "Clear",
            source = WeatherSource.NWS.id,
            locationLat = lat,
            locationLon = lon,
        )
    }

    /**
     * Real 2026-12-16 16:10 Mountain View scene: KNUQ (13:55, 105m stale at 15:40) and KPAO
     * (13:47, 113m stale) stopped reporting while AW020 (15:40), KSJC (15:15), and LOAC1 (15:10)
     * kept reporting. Under Gaussian σ=45m decay, stale KNUQ drops from 54.3% to ~23%, and
     * CurrentTempRun no longer anchors observedAt all the way back to 13:55.
     */
    @Test
    fun `two-hour stalled airports yield weight and anchor to fresh local stations`() {
        val observations = listOf(
            obs("KPAO", 13, 47, 57.2f, 6.08f, StationType.OFFICIAL),
            obs("KNUQ", 13, 55, 57.2f, 3.80f, StationType.OFFICIAL),
            obs("LOAC1", 15, 10, 62.0f, 8.31f, StationType.RAWS),
            obs("KSJC", 15, 15, 60.8f, 15.89f, StationType.OFFICIAL),
            obs("AW020", 15, 40, 59.0f, 2.21f, StationType.PERSONAL),
        )
        val hourly = forecasts()
        val nowMs = ms(16, 10)

        val breakdown = ActualTemperatureSeriesBuilder.blendObservationSeries(
            observations = observations,
            hourlyForecasts = hourly,
            displaySourceId = WeatherSource.NWS.id,
            userLat = lat,
            userLon = lon,
            startMs = ms(12, 0),
            endMs = ms(18, 0),
            personalStationWeight = 0.05,
            zoneId = zone,
            captureBreakdowns = 1,
        ).breakdowns.single()

        assertEquals(ms(15, 40), breakdown.targetMs)
        val shares = breakdown.contributions.associate { it.stationId to it.weightShare }
        assertTrue("KNUQ (105m stale) should drop well below 30%, was ${shares["KNUQ"]}", shares.getValue("KNUQ") < 0.25)
        assertTrue("KPAO (113m stale) should drop below 10%, was ${shares["KPAO"]}", shares.getValue("KPAO") < 0.10)
        assertTrue("fresh AW020 should overtake stalled airports, was ${shares["AW020"]}", shares.getValue("AW020") > 0.45)
        assertTrue("fresh KSJC share should rise above 15%, was ${shares["KSJC"]}", shares.getValue("KSJC") > 0.15)

        val observed = CurrentTempRun.observe(
            hourly = hourly,
            observations = observations,
            displaySource = WeatherSource.NWS,
            latitude = lat,
            longitude = lon,
            nowMs = nowMs,
            personalStationWeight = 0.05,
            zoneId = zone,
        )
        assertEquals("CurrentTempRun should anchor to fresh AW020 @ 15:40, not 2h-stale KNUQ @ 13:55", ms(15, 40), observed.observedAt)
    }

    @Test
    fun `official-only two-hour stall lets fresh regional airport overtake stalled local airport`() {
        // 100% PWS discount (personalStationWeight = 0.0): only official stations participate.
        val observations = listOf(
            obs("KPAO", 13, 47, 57.2f, 6.08f, StationType.OFFICIAL),
            obs("KNUQ", 13, 55, 57.2f, 3.80f, StationType.OFFICIAL),
            obs("KSJC", 15, 55, 60.8f, 15.89f, StationType.OFFICIAL),
            obs("AW020", 15, 55, 59.0f, 2.21f, StationType.PERSONAL),
        )
        val hourly = forecasts()

        val detailed = ActualsAggregator.resolveCurrentObservationDetails(
            observations = observations,
            hourlyForecasts = hourly,
            displaySourceId = WeatherSource.NWS.id,
            userLat = lat,
            userLon = lon,
            nowMs = ms(16, 0),
            personalStationWeight = 0.0,
            zoneId = zone,
        )!!

        assertEquals("KSJC", detailed.dominantContribution?.contribution?.stationId)
        assertEquals(ms(15, 55), detailed.observedAt)
        assertTrue(
            "fresh KSJC should hold >50% over 2h-stale KNUQ/KPAO",
            detailed.dominantContribution!!.contribution.weightShare > 0.50,
        )
    }

    @Test
    fun `normal METAR cadence still keeps nearby official station dominant over fresher PWS and far airport`() {
        val observations = listOf(
            obs("KPAO", 14, 45, 58.0f, 6.08f, StationType.OFFICIAL), // 55m old (normal hourly gap)
            obs("KNUQ", 15, 25, 58.5f, 3.80f, StationType.OFFICIAL), // 15m old
            obs("KSJC", 15, 35, 61.0f, 15.89f, StationType.OFFICIAL), // 5m old
            obs("AW020", 15, 40, 62.0f, 2.21f, StationType.PERSONAL), // 0m old
        )
        val hourly = forecasts()

        val detailed = ActualsAggregator.resolveCurrentObservationDetails(
            observations = observations,
            hourlyForecasts = hourly,
            displaySourceId = WeatherSource.NWS.id,
            userLat = lat,
            userLon = lon,
            nowMs = ms(15, 45),
            personalStationWeight = 0.05,
            zoneId = zone,
        )!!

        assertEquals("KNUQ", detailed.dominantContribution?.contribution?.stationId)
        assertEquals(ms(15, 25), detailed.observedAt)
    }

    @Test
    fun `NwsBlend and SpatialInterpolator apply the same Gaussian timeDecayFactor`() {
        val nowMs = ms(16, 0)
        // Two equidistant official stations: one fresh (0m), one 45m old (1σ → decay = exp(-0.5)).
        val fresh = obs("ST_A", 16, 0, 70.0f, 5.0f, StationType.OFFICIAL)
        val aged = obs("ST_B", 15, 15, 50.0f, 5.0f, StationType.OFFICIAL)

        val blended = NwsBlend.current(
            readings = listOf(fresh, aged),
            latitude = lat,
            longitude = lon,
            personalStationWeight = 0.05,
            nowMs = nowMs,
        )!!

        val decay45 = ObservationOrigin.timeDecayFactor(45 * 60_000L)
        val expected = ((70.0 * 1.0 + 50.0 * decay45) / (1.0 + decay45)).toFloat()
        assertEquals(expected, blended.temperature, 0.01f)
    }
}
