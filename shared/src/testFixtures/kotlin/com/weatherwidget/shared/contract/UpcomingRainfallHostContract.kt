package com.weatherwidget.shared.contract

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.UpcomingRainfall
import com.weatherwidget.shared.util.DailyRainLabels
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

        // Today: daily rows missed elapsed morning rain (0.0"), stitched hourly (prev 8pm-8pm) has 0.25" for Google.
        seed.daily(DailySeed(WeatherSource.GOOGLE_WEATHER.id, today, 0f, fetchedAt = fetchedAt), todayEpoch)
        seed.daily(DailySeed(WeatherSource.NWS.id, today, inches(0.20f), fetchedAt = fetchedAt), todayEpoch)
        val todayWinStart = DailyRainLabels.nightWindowMs(today, zone).first
        for (h in 0..23) {
            seed.hourly(
                HourlyForecast(
                    dateTime = todayWinStart + h * HOUR_MS,
                    temperature = 52f,
                    condition = if (h == 5) "Rain" else "Cloudy",
                    precipAmountMm = if (h == 5) inches(0.25f) else 0f, // 01:00 today
                    source = WeatherSource.GOOGLE_WEATHER.id,
                    locationLat = LAT,
                    locationLon = LON,
                    fetchedAt = todayWinStart - HOUR_MS,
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

        // Wed: Google shifted daily says 1.95" but prev 8pm-8pm hourly sums to 1.50"; NWS 1.03", Open-Meteo 1.21".
        seed.daily(DailySeed(WeatherSource.NWS.id, wed, inches(1.03f), fetchedAt = fetchedAt), todayEpoch)
        seed.daily(DailySeed(WeatherSource.OPEN_METEO.id, wed, inches(1.21f), fetchedAt = fetchedAt), todayEpoch)
        seed.daily(DailySeed(WeatherSource.GOOGLE_WEATHER.id, wed, inches(1.95f), fetchedAt = fetchedAt), todayEpoch)
        val wedWinStart = DailyRainLabels.nightWindowMs(wed, zone).first
        for (h in 0..23) {
            seed.hourly(
                HourlyForecast(
                    dateTime = wedWinStart + h * HOUR_MS,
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

    @Test
    fun `evening rain after 8pm rolls into the next day and matches Night plus Day totals`() = runBlocking {
        val zone = ZoneId.of("America/Los_Angeles")
        val today = LocalDate.of(2026, 12, 28)
        val tue = today.plusDays(1)
        val wed = today.plusDays(2)
        val nowMs = today.atTime(4, 0).atZone(zone).toInstant().toEpochMilli()
        val fetchedAt = today.minusDays(1).atTime(18, 0).atZone(zone).toInstant().toEpochMilli()
        fun inches(v: Float) = v * 25.4f

        val (host, seed) = open(listOf(WeatherSource.OPEN_METEO))
        val seededHourly = mutableListOf<HourlyForecast>()
        fun addHour(date: LocalDate, h: Int, mm: Float) {
            val row = HourlyForecast(
                dateTime = date.atTime(h, 0).atZone(zone).toInstant().toEpochMilli(),
                temperature = 52f,
                condition = if (mm > 0f) "Rain" else "Cloudy",
                precipAmountMm = mm,
                source = WeatherSource.OPEN_METEO.id,
                locationLat = LAT,
                locationLon = LON,
                fetchedAt = fetchedAt,
            )
            seededHourly += row
            seed.hourly(row)
        }

        // Tue: 0.64" during 8a-8p, 0.71" during Tue 8p-12a (belongs to Wed's preceding night).
        // Wed: 0.58" during 12a-8a, 0.07" during 8a-8p -> Wed prev 8p-8p = 1.36" (wettest).
        for (h in 20..23) addHour(today, h, 0f)
        for (h in 0..23) {
            val mm = when (h) {
                12 -> inches(0.64f)
                22 -> inches(0.71f)
                else -> 0f
            }
            addHour(tue, h, mm)
        }
        for (h in 0..19) {
            val mm = when (h) {
                3 -> inches(0.58f)
                11 -> inches(0.07f)
                else -> 0f
            }
            addHour(wed, h, mm)
        }

        val rows = UpcomingRainfall.load(host, LAT, LON, today = today, nowMs = nowMs, zone = zone)
        assertEquals(listOf(tue, wed), rows.map { it.date })
        assertEquals(inches(0.64f), rows[0].medianMm, 0.05f)
        assertEquals(inches(1.36f), rows[1].medianMm, 0.05f)
        assertFalse(rows[0].isWettest)
        assertTrue(rows[1].isWettest)

        for (row in rows) {
            val night = DailyRainLabels.nightForecastAmountMm(seededHourly, WeatherSource.OPEN_METEO.id, LAT, LON, row.date, zone)!!
            val day = DailyRainLabels.dayForecastAmountMm(seededHourly, WeatherSource.OPEN_METEO.id, LAT, LON, row.date, zone)!!
            assertEquals(night + day, row.medianMm, 0.01f)
        }
    }

    @Test
    fun `load exposes Day, Night, and All together and omits daily-only sources from Day and Night`() = runBlocking {
        val zone = ZoneId.of("America/Los_Angeles")
        val today = LocalDate.of(2026, 12, 28)
        val todayEpoch = today.toEpochDay() * MS_IN_A_DAY
        val tue = today.plusDays(1)
        val wed = today.plusDays(2)
        val sat = today.plusDays(5)
        val nowMs = today.atTime(4, 0).atZone(zone).toInstant().toEpochMilli()
        val fetchedAt = today.minusDays(1).atTime(18, 0).atZone(zone).toInstant().toEpochMilli()
        fun inches(v: Float) = v * 25.4f

        val (host, seed) = open(listOf(WeatherSource.OPEN_METEO, WeatherSource.TOMORROW_IO))
        fun addHour(date: LocalDate, h: Int, mm: Float) {
            seed.hourly(
                HourlyForecast(
                    dateTime = date.atTime(h, 0).atZone(zone).toInstant().toEpochMilli(),
                    temperature = 52f,
                    condition = if (mm > 0f) "Rain" else "Cloudy",
                    precipAmountMm = mm,
                    source = WeatherSource.OPEN_METEO.id,
                    locationLat = LAT,
                    locationLon = LON,
                    fetchedAt = fetchedAt,
                ),
            )
        }

        // Open-Meteo hourly: Tue day 0.64" (night 0"), Wed night 1.29" (Tue 22:00 0.71" + Wed 03:00 0.58"), Wed day 0.07".
        for (h in 20..23) addHour(today, h, 0f)
        for (h in 0..23) addHour(tue, h, when (h) { 12 -> inches(0.64f); 22 -> inches(0.71f); else -> 0f })
        for (h in 0..19) addHour(wed, h, when (h) { 3 -> inches(0.58f); 11 -> inches(0.07f); else -> 0f })

        // Tomorrow.io daily-only rows on Wed (2.00") and Sat (0.90"): count in ALL only, never DAY or NIGHT.
        seed.daily(DailySeed(WeatherSource.TOMORROW_IO.id, wed, inches(2.00f), fetchedAt = fetchedAt), todayEpoch)
        seed.daily(DailySeed(WeatherSource.TOMORROW_IO.id, sat, inches(0.90f), fetchedAt = fetchedAt), todayEpoch)

        val rows = UpcomingRainfall.load(host, LAT, LON, today = today, nowMs = nowMs, zone = zone)
        assertEquals(listOf(tue, wed, sat), rows.map { it.date })

        // Tue: wettest DAY (0.64"), hourly-covered dry NIGHT (0f, not null), ALL 0.64".
        val tueRow = rows[0]
        assertEquals(inches(0.64f), tueRow.dayMedianMm!!, 0.05f)
        assertEquals(0f, tueRow.nightMedianMm!!, 0.001f)
        assertEquals(inches(0.64f), tueRow.medianMm, 0.05f)
        assertTrue(tueRow.isWettestDay)
        assertFalse(tueRow.isWettestNight)
        assertFalse(tueRow.isWettest)

        // Wed: DAY 0.07" (Open-Meteo only), wettest NIGHT 1.29" (Open-Meteo only), wettest ALL 1.68" (2/2).
        val wedRow = rows[1]
        assertEquals(inches(0.07f), wedRow.dayMedianMm!!, 0.05f)
        assertEquals(inches(1.29f), wedRow.nightMedianMm!!, 0.05f)
        assertEquals(inches(1.68f), wedRow.medianMm, 0.05f)
        assertEquals(2, wedRow.coveringSources)
        assertFalse(wedRow.isWettestDay)
        assertTrue(wedRow.isWettestNight)
        assertTrue(wedRow.isWettest)

        // Sat: daily-only far-out day -> Day & Night null, All 0.90".
        val satRow = rows[2]
        assertEquals(null, satRow.dayMedianMm)
        assertEquals(null, satRow.nightMedianMm)
        assertEquals(inches(0.90f), satRow.medianMm, 0.05f)
        assertFalse(satRow.isWettest)
    }

    @Test
    fun `drops today row at 8pm and reintroduces the new today at midnight`() = runBlocking {
        val zone = ZoneId.of("America/Los_Angeles")
        val today = LocalDate.of(2026, 12, 30)
        val tomorrow = today.plusDays(1)
        val todayEpoch = today.toEpochDay() * MS_IN_A_DAY
        val fetchedAt = today.atTime(18, 0).atZone(zone).toInstant().toEpochMilli()
        fun inches(v: Float) = v * 25.4f

        val (host, seed) = open(listOf(WeatherSource.NWS))
        seed.daily(DailySeed(WeatherSource.NWS.id, today, inches(1.00f), fetchedAt = fetchedAt), todayEpoch)
        seed.daily(DailySeed(WeatherSource.NWS.id, tomorrow, inches(0.45f), fetchedAt = fetchedAt), todayEpoch)

        val at1959 = today.atTime(19, 59).atZone(zone).toInstant().toEpochMilli()
        val at2000 = today.atTime(20, 0).atZone(zone).toInstant().toEpochMilli()
        val at0000 = tomorrow.atTime(0, 0).atZone(zone).toInstant().toEpochMilli()

        assertEquals(listOf(today, tomorrow), UpcomingRainfall.load(host, LAT, LON, today, at1959, zone).map { it.date })
        val after8pm = UpcomingRainfall.load(host, LAT, LON, today, at2000, zone)
        assertEquals(listOf(tomorrow), after8pm.map { it.date })
        assertTrue(after8pm.single().isWettest)
        assertEquals(listOf(tomorrow), UpcomingRainfall.load(host, LAT, LON, tomorrow, at0000, zone).map { it.date })
    }
}
