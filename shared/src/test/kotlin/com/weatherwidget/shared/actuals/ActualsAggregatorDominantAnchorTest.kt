package com.weatherwidget.shared.actuals

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Verifies that [ActualsAggregator.resolveCurrentObservation] and
 * [ActualsAggregator.resolveCurrentObservationDetails] anchor `observedAt` (and its blended
 * temperature) to the dominant station's latest reading rather than a farther, low-weight station
 * that happened to report more recently.
 */
@Category(ShortDuration::class)
class ActualsAggregatorDominantAnchorTest {

    private val zone = ZoneId.of("America/Los_Angeles")
    private val lat = 37.4166
    private val lon = -122.0889

    @Before
    fun resetCache() {
        ActualsAggregator.blendCache.clear()
    }

    private fun ms(hour: Int, minute: Int): Long =
        LocalDateTime.of(2026, 12, 6, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun obs(
        stationId: String,
        hour: Int,
        minute: Int,
        temp: Float,
        distanceKm: Float,
        type: StationType = StationType.OFFICIAL,
        api: String = WeatherSource.NWS.id,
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
        api = api,
        fetchedAt = ms(hour, minute) + 60_000L,
    )

    private fun forecasts(source: String = WeatherSource.NWS.id): List<HourlyForecast> =
        (6..16).map { hour ->
            HourlyForecast(
                dateTime = ms(hour, 0),
                temperature = 48f + (hour - 6) * 1.5f,
                condition = "Clear",
                source = source,
            )
        }

    @Test
    fun `anchors current observation to dominant station when a farther station reports newer`() {
        // Real Mountain View geometry: KNUQ (3.8 km, dominant) @ 10:35, KPAO (6.1 km) @ 10:47,
        // KSJC (15.9 km, minor weight) @ 10:53, AW020 (2.2 km, discounted PWS) @ 10:30.
        val rows = listOf(
            obs("KSJC", 10, 20, 51.8f, distanceKm = 15.89f),
            obs("KSJC", 10, 53, 55.0f, distanceKm = 15.89f),
            obs("KPAO", 9, 47, 50.0f, distanceKm = 6.08f),
            obs("KPAO", 10, 47, 51.8f, distanceKm = 6.08f),
            obs("KNUQ", 10, 35, 53.6f, distanceKm = 3.80f),
            obs("AW020", 10, 30, 55.0f, distanceKm = 2.21f, type = StationType.PERSONAL),
        )
        val hourly = forecasts()
        val nowMs = ms(10, 58)

        val resolved = ActualsAggregator.resolveCurrentObservation(
            observations = rows,
            hourlyForecasts = hourly,
            displaySourceId = WeatherSource.NWS.id,
            userLat = lat,
            userLon = lon,
            nowMs = nowMs,
            personalStationWeight = 0.05,
            zoneId = zone,
        )!!
        val detailed = ActualsAggregator.resolveCurrentObservationDetails(
            observations = rows,
            hourlyForecasts = hourly,
            displaySourceId = WeatherSource.NWS.id,
            userLat = lat,
            userLon = lon,
            nowMs = nowMs,
            personalStationWeight = 0.05,
            zoneId = zone,
        )!!

        // Anchored to KNUQ's 10:35 reading (23m ago), not KSJC's 10:53 reading (5m ago).
        assertEquals(ms(10, 35), resolved.second)
        assertEquals(ms(10, 35), detailed.observedAt)
        assertEquals(resolved.first, detailed.temperature, 0.0001f)
        assertEquals(resolved.third, detailed.rowFetchedAt)
        assertEquals("KNUQ", detailed.dominantContribution?.contribution?.stationId)
        assertEquals(ms(10, 35), detailed.dominantContribution?.targetMs)
        assertEquals(ms(10, 35), detailed.dominantContribution?.contribution?.lastReadingMs)
    }

    @Test
    fun `failover moves anchor to next station once stalled primary decays below it`() {
        // KNUQ (3.8 km) stopped at 10:35; by 12:35 (2h later) its 3h linear decay reduces its weight
        // below fresh KPAO (6.08 km @ 12:30), so KPAO becomes dominant and anchors the dot.
        val rows = listOf(
            obs("KNUQ", 10, 35, 53.6f, distanceKm = 3.80f),
            obs("KPAO", 12, 30, 58.0f, distanceKm = 6.08f),
        )
        val hourly = forecasts()
        val nowMs = ms(12, 35)

        val detailed = ActualsAggregator.resolveCurrentObservationDetails(
            observations = rows,
            hourlyForecasts = hourly,
            displaySourceId = WeatherSource.NWS.id,
            userLat = lat,
            userLon = lon,
            nowMs = nowMs,
            personalStationWeight = 0.05,
            zoneId = zone,
        )!!

        assertEquals(ms(12, 30), detailed.observedAt)
        assertEquals("KPAO", detailed.dominantContribution?.contribution?.stationId)
    }

    @Test
    fun `blendCache still hits across minute ticks while anchoring to dominant station`() {
        val rows = listOf(
            obs("KNUQ", 10, 35, 53.6f, distanceKm = 3.80f),
            obs("KSJC", 10, 53, 55.0f, distanceKm = 15.89f),
        )
        val hourly = forecasts()

        ActualsAggregator.blendCache.clear()
        val first = ActualsAggregator.resolveCurrentObservation(
            observations = rows,
            hourlyForecasts = hourly,
            displaySourceId = WeatherSource.NWS.id,
            userLat = lat,
            userLon = lon,
            nowMs = ms(10, 55),
            personalStationWeight = 0.05,
            zoneId = zone,
        )
        val second = ActualsAggregator.resolveCurrentObservation(
            observations = rows,
            hourlyForecasts = hourly,
            displaySourceId = WeatherSource.NWS.id,
            userLat = lat,
            userLon = lon,
            nowMs = ms(10, 58),
            personalStationWeight = 0.05,
            zoneId = zone,
        )

        assertNotNull(first)
        assertNotNull(second)
        assertEquals(ms(10, 35), first!!.second)
        assertEquals(ms(10, 35), second!!.second)
        assertEquals(1L, ActualsAggregator.blendCache.misses)
        assertEquals(1L, ActualsAggregator.blendCache.hits)
    }
}
