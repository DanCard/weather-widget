package com.weatherwidget.shared.contract

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.UpcomingRainfall
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * Shared real-SQLite integration contract for Forecast Comparison's "Upcoming rainfall" card:
 * runs identical seeds through `RoomUpcomingRainfallHost` (Android Room) and
 * `DesktopUpcomingRainfallHost` (desktop SQLite) into [UpcomingRainfall.load].
 */
abstract class UpcomingRainfallHostContract {

    data class DailySeed(
        val source: String,
        val date: LocalDate,
        val amountMm: Float?,
        val isClimateNormal: Boolean = false,
        val lat: Double = LAT,
        val lon: Double = LON,
        val fetchedAt: Long,
        val lastConfirmedAt: Long = fetchedAt,
    )

    interface Seed {
        fun daily(row: DailySeed, todayEpoch: Long)
        fun hourly(row: HourlyForecast)
    }

    abstract fun open(sources: List<WeatherSource>): Pair<UpcomingRainfall.Host, Seed>

    companion object {
        const val LAT = 37.417
        const val LON = -122.089
        private const val MS_IN_A_DAY = 86_400_000L
        private const val HOUR_MS = 3_600_000L
    }

    @Test
    fun `storm week aggregates hourly-first totals, omits dry days, excludes climate normals, and stars wettest day`() = runBlocking {
        val zone = ZoneId.of("America/Los_Angeles")
        val today = LocalDate.of(2026, 12, 25)
        val todayEpoch = today.toEpochDay() * MS_IN_A_DAY
        val nowMs = today.atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
        val fetchedAt = nowMs - HOUR_MS
        fun inches(v: Float) = v * 25.4f

        val sources = listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.GOOGLE_WEATHER)
        val (host, seed) = open(sources)

        val sat = today.plusDays(1)
        val sun = today.plusDays(2) // dry across all 3 -> omitted
        val wed = today.plusDays(5) // consensus wettest
        val thu = today.plusDays(6) // climate normal only for NWS -> ignored

        // Today: daily rows missed elapsed morning rain (0.0"), stitched hourly has 0.25" for Google.
        seed.daily(DailySeed(WeatherSource.GOOGLE_WEATHER.id, today, 0f, fetchedAt = fetchedAt), todayEpoch)
        seed.daily(DailySeed(WeatherSource.NWS.id, today, inches(0.20f), fetchedAt = fetchedAt), todayEpoch)
        for (h in 0..23) {
            seed.hourly(
                HourlyForecast(
                    dateTime = today.atTime(h, 0).atZone(zone).toInstant().toEpochMilli(),
                    temperature = 52f,
                    condition = if (h == 1) "Rain" else "Cloudy",
                    precipAmountMm = if (h == 1) inches(0.25f) else 0f,
                    source = WeatherSource.GOOGLE_WEATHER.id,
                    locationLat = LAT,
                    locationLon = LON,
                    fetchedAt = today.atStartOfDay(zone).toInstant().toEpochMilli() - HOUR_MS,
                ),
            )
        }

        // Sat: 0.61, 0.74, 0.82 -> median 0.74
        seed.daily(DailySeed(WeatherSource.OPEN_METEO.id, sat, inches(0.61f), fetchedAt = fetchedAt), todayEpoch)
        seed.daily(DailySeed(WeatherSource.NWS.id, sat, inches(0.74f), fetchedAt = fetchedAt), todayEpoch)
        seed.daily(DailySeed(WeatherSource.GOOGLE_WEATHER.id, sat, inches(0.82f), fetchedAt = fetchedAt), todayEpoch)

        // Sun: all dry -> omitted
        sources.forEach { src ->
            seed.daily(DailySeed(src.id, sun, 0f, fetchedAt = fetchedAt), todayEpoch)
        }

        // Wed: Google shifted daily says 1.95" but calendar-day hourly sums to 1.50"; NWS 1.03", Open-Meteo 1.21".
        seed.daily(DailySeed(WeatherSource.NWS.id, wed, inches(1.03f), fetchedAt = fetchedAt), todayEpoch)
        seed.daily(DailySeed(WeatherSource.OPEN_METEO.id, wed, inches(1.21f), fetchedAt = fetchedAt), todayEpoch)
        seed.daily(DailySeed(WeatherSource.GOOGLE_WEATHER.id, wed, inches(1.95f), fetchedAt = fetchedAt), todayEpoch)
        for (h in 0..23) {
            seed.hourly(
                HourlyForecast(
                    dateTime = wed.atTime(h, 0).atZone(zone).toInstant().toEpochMilli(),
                    temperature = 54f,
                    condition = "Rain",
                    precipAmountMm = inches(1.50f) / 24f,
                    source = WeatherSource.GOOGLE_WEATHER.id,
                    locationLat = LAT,
                    locationLon = LON,
                    fetchedAt = fetchedAt,
                ),
            )
        }

        // Thu: climate normal with huge rain must be ignored; real forecasts are 0, 0, 1.10 -> median 0.
        seed.daily(DailySeed(WeatherSource.NWS.id, thu, inches(5.00f), isClimateNormal = true, fetchedAt = fetchedAt), todayEpoch)
        seed.daily(DailySeed(WeatherSource.OPEN_METEO.id, thu, 0f, fetchedAt = fetchedAt), todayEpoch)
        seed.daily(DailySeed(WeatherSource.GOOGLE_WEATHER.id, thu, inches(1.10f), fetchedAt = fetchedAt), todayEpoch)

        // Farther same-box fragment for NWS on Sat with huge rain must lose to nearest site.
        seed.daily(
            DailySeed(
                WeatherSource.NWS.id, sat, inches(4.00f),
                lat = LAT + 0.008, lon = LON + 0.008, fetchedAt = fetchedAt + 60_000L,
            ),
            todayEpoch,
        )

        val rows = UpcomingRainfall.load(host, LAT, LON, today = today, nowMs = nowMs, zone = zone)
        assertEquals(listOf(today, sat, wed, thu), rows.map { it.date })

        val todayRow = rows[0]
        assertEquals("Today Google hourly (0.25) + NWS (0.20) -> median 0.225", inches(0.225f), todayRow.medianMm, 0.05f)
        assertEquals(inches(0.25f), todayRow.maxMm, 0.05f)

        val satRow = rows[1]
        assertEquals(inches(0.74f), satRow.medianMm, 0.05f)
        assertEquals(inches(0.82f), satRow.maxMm, 0.05f)
        assertFalse(satRow.isWettest)

        val wedRow = rows[2]
        assertEquals(inches(1.21f), wedRow.medianMm, 0.05f)
        assertEquals("Google hourly 1.50 beats shifted daily 1.95", inches(1.50f), wedRow.maxMm, 0.05f)
        assertTrue(wedRow.isWettest)

        val thuRow = rows[3]
        assertEquals("Climate normal excluded: 2 covering sources (0 and 1.10)", 2, thuRow.coveringSources)
        assertEquals(inches(0.55f), thuRow.medianMm, 0.05f)
        assertEquals(inches(1.10f), thuRow.maxMm, 0.05f)
        assertFalse(thuRow.isWettest)
    }

    @Test
    fun `dry week returns empty list`() = runBlocking {
        val zone = ZoneId.of("America/Los_Angeles")
        val today = LocalDate.of(2026, 12, 25)
        val todayEpoch = today.toEpochDay() * MS_IN_A_DAY
        val nowMs = today.atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
        val (host, seed) = open(listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO))

        for (offset in 0..4) {
            seed.daily(DailySeed(WeatherSource.NWS.id, today.plusDays(offset.toLong()), 0f, fetchedAt = nowMs), todayEpoch)
            seed.daily(DailySeed(WeatherSource.OPEN_METEO.id, today.plusDays(offset.toLong()), 0f, fetchedAt = nowMs), todayEpoch)
        }

        val rows = UpcomingRainfall.load(host, LAT, LON, today = today, nowMs = nowMs, zone = zone)
        assertTrue(rows.isEmpty())
    }
}
