package com.weatherwidget.shared.contract

import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.shared.actuals.DailyBlendRecomputeRun
import com.weatherwidget.shared.actuals.TomorrowIoActuals
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.util.StoredDataVersion
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * What [DailyBlendRecomputeRun.Host]'s reads and writes mean, on Android's Room Host and desktop's
 * SQLite Host (plans/261025-shared-daily-blend-recompute.md). The signature is pinned to its exact
 * string: the unchanged-day skip compares it across recomputes, so both SQL copies must agree.
 */
abstract class DailyBlendRecomputeHostContract {
    /** Writes rows as given through the platform's database. */
    interface Seed {
        fun dailyHistory(row: DailyHistory)
        fun observation(row: ObservationReading)
        fun hourly(row: HourlyForecast)
    }

    /** A fresh, empty database; the Host sits at [LAT], [LON], wired exactly as production wires it. */
    protected abstract fun open(): Pair<DailyBlendRecomputeRun.Host, Seed>

    private lateinit var host: DailyBlendRecomputeRun.Host
    private lateinit var seed: Seed

    @Before
    fun openDatabase() {
        val (h, s) = open()
        host = h
        seed = s
    }

    /**
     * This site's rows only: other fragments in the box go through `ObservationSiteMerge` on both
     * platforms, whose rules are its own tests', not this port's.
     */
    @Test
    fun `observations - every api at the site, start inclusive, end exclusive, outside the box excluded`() = runBlocking {
        seed.observation(obs("KNUQ", H0, "NWS"))
        seed.observation(obs("OM", H0 + HOUR, "OPEN_METEO"))
        seed.observation(obs("KSJC", H0, "NWS", lat = OUTSIDE_LAT))
        seed.observation(obs("KNUQ", H0 + 2 * HOUR, "NWS"))

        assertEquals(
            setOf(Triple(H0, "KNUQ", "NWS"), Triple(H0 + HOUR, "OM", "OPEN_METEO")),
            host.observations(H0, H0 + 2 * HOUR).map { Triple(it.timestamp, it.stationId, it.api) }.toSet(),
        )
    }

    @Test
    fun `hourlyAllSources - every source at the site, both ends inclusive`() = runBlocking {
        seed.hourly(hourly(H0, "NWS"))
        seed.hourly(hourly(H0 + HOUR, "OPEN_METEO"))
        seed.hourly(hourly(H0 + 2 * HOUR, "GOOGLE_WEATHER"))
        seed.hourly(hourly(H0 + 3 * HOUR, "NWS"))

        assertEquals(
            setOf(H0 to "NWS", H0 + HOUR to "OPEN_METEO", H0 + 2 * HOUR to "GOOGLE_WEATHER"),
            host.hourlyAllSources(H0, H0 + 2 * HOUR).map { it.dateTime to it.source }.toSet(),
        )
    }

    @Test
    fun `observationSignature - the same string on both, end exclusive, a revised value changes it`() = runBlocking {
        seed.observation(obs("KNUQ", H0, "NWS", temp = 60f))
        seed.observation(obs("KNUQ", H0 + HOUR, "NWS", temp = 61.5f))
        seed.observation(obs("KNUQ", H0 + 2 * HOUR, "NWS", temp = 99f))

        val signature = host.observationSignature(H0, H0 + 2 * HOUR)
        assertEquals("2|${H0 + HOUR}|12150|0|0|0|0", signature)

        seed.observation(obs("KNUQ", H0 + HOUR, "NWS", temp = 62f))
        assertNotEquals(signature, host.observationSignature(H0, H0 + 2 * HOUR))
    }

    @Test
    fun `dailyHistoryAt - every source in the box at exactly that key`() = runBlocking {
        seed.dailyHistory(dh(DAY0, "NWS"))
        seed.dailyHistory(dh(DAY0, "OPEN_METEO"))
        seed.dailyHistory(dh(DAY0, "NWS", lat = OUTSIDE_LAT))
        seed.dailyHistory(dh(DAY0 + DAY, "NWS"))

        assertEquals(setOf("NWS", "OPEN_METEO"), host.dailyHistoryAt(DAY0).map { it.source }.toSet())
    }

    /** Phase 0's write boundary: a raw fix lands on the rounded site on both platforms. */
    @Test
    fun `insert - files the row under the rounded site`() = runBlocking {
        host.insert(listOf(dh(DAY0, "NWS", lat = RAW_LAT)))

        assertEquals(listOf(LAT), host.dailyHistoryAt(DAY0).map { it.locationLat })
    }

    @Test
    fun `updateBlendIfUnchanged - blend columns only, and only while updatedAt matches`() = runBlocking {
        seed.dailyHistory(dh(DAY0, "NWS").copy(apiHighTemp = 84f, apiStationId = "KNUQ", forecastHighTemp = 86f))
        val stored = host.dailyHistoryAt(DAY0).single()
        val merged = stored.copy(computedHighTemp = 75f, computedLowTemp = 48f, lastWriter = "blend_recompute")

        assertEquals(0, host.updateBlendIfUnchanged(merged, newUpdatedAt = DAY0 + 5, expectedUpdatedAt = stored.updatedAt + 1))
        assertEquals(1, host.updateBlendIfUnchanged(merged.copy(apiHighTemp = null), newUpdatedAt = DAY0 + 5, expectedUpdatedAt = stored.updatedAt))

        val after = host.dailyHistoryAt(DAY0).single()
        assertEquals(75f, after.computedHighTemp)
        assertEquals(DAY0 + 5, after.updatedAt)
        assertEquals("the api actual is not the blend's to write", 84f, after.apiHighTemp)
        assertEquals(86f, after.forecastHighTemp)
        assertEquals("KNUQ", after.apiStationId)
        assertNull(after.priorForecastHighTemp)
    }

    /**
     * Desktop and Pixel 2026-11-20: Tomorrow.io's past rows held NULL rain beside the gauges' 46 mm.
     * Through each platform's real database, its rain now comes from the gauges (NWS here) and its high
     * from its own five-minute history (plans/261120-rain-actuals-from-gauges-for-rainless-feeds.md).
     */
    @Test
    fun `recompute - a rainless feed's past day takes the gauges' rain, its own temperatures`() = runBlocking {
        val zone = ZoneId.of("America/Los_Angeles")
        val day = LocalDate.of(2026, 10, 20)
        fun at(d: LocalDate, h: Int, m: Int) = d.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
        val p0012Mm = 0.12f * 25.4f
        // KNUQ's hourly METARs through the next morning (the night window), one 0.12 in shower at 2 pm.
        for (d in listOf(day, day.plusDays(1))) for (h in 0..23) {
            val shower = d == day && h == 14
            seed.observation(
                obs("KNUQ", at(d, h, 55), "NWS", temp = 55f + h % 12).copy(
                    isMetar = true,
                    precipAmountMm = if (shower) p0012Mm else null,
                    rawMetar = "KNUQ ${d.dayOfMonth}${"%02d".format(h)}55Z AUTO 00000KT 10SM OVC020 15/12 A2990 RMK AO2" +
                        if (shower) " P0012" else "",
                ),
            )
        }
        // Tomorrow.io's five-minute history: temperature only, its own 40–51° curve.
        for (i in 0 until 24 * 12) {
            seed.observation(
                obs(TomorrowIoActuals.FIVE_MINUTE_HISTORY_STATION_ID, at(day, i / 12, (i % 12) * 5), "TOMORROW_IO", temp = 40f + (i / 12) % 12)
                    .copy(stationName = TomorrowIoActuals.FIVE_MINUTE_HISTORY_STATION_NAME, distanceKm = 0f),
            )
        }
        ActualsProviderResolver.installLocationSource { LAT to LON }
        try {
            DailyBlendRecomputeRun.day(host, day, at(day.plusDays(2), 12, 0), zone, force = true)
        } finally {
            ActualsProviderResolver.resetLocationSource()
        }

        val rows = host.dailyHistoryAt(day.toEpochDay() * DAY)
        val tomorrow = rows.single { it.source == "TOMORROW_IO" }
        println("contract rainless feed: ${rows.map { "${it.source} day=${it.precipDayMm} high=${it.computedHighTemp}" }}")
        assertEquals(p0012Mm, tomorrow.precipDayMm!!, 0.001f) // was null
        assertEquals(p0012Mm, rows.single { it.source == "NWS" }.precipDayMm!!, 0.001f)
        assertEquals(51f, tomorrow.computedHighTemp!!, 0.5f)
    }

    /**
     * KNUQ 2026-11-29: reports every 20 min (:15/:35/:55), :15 slightly the most common, `P` groups
     * only at :55 (19:55 `P0011`, 20:55 `P0002`). The stored day keeps 0.11 in and the night 0.02 in,
     * on both platforms (plans/261129-routine-minute-tie-splits-rain-hour.md; desktop stored day 0,
     * night 2.8 mm before the fix).
     */
    @Test
    fun `recompute - a 20-minute station's evening rain splits at 8pm by its routine report`() = runBlocking {
        val zone = ZoneId.of("America/Los_Angeles")
        val day = LocalDate.of(2026, 11, 29)
        fun at(d: LocalDate, h: Int, m: Int) = d.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
        for (d in listOf(day, day.plusDays(1))) for (h in 0..23) for (m in listOf(15, 35, 55)) {
            if (m == 55 && d == day && h in 9..12) continue // :15 outnumbers :55, as on desktop
            val p = if (d == day && m == 55) when (h) { 19 -> " P0011"; 20 -> " P0002"; else -> "" } else ""
            seed.observation(
                obs("KNUQ", at(d, h, m), "NWS", temp = 60f).copy(
                    isMetar = true,
                    precipAmountMm = when (p) { " P0011" -> 2.794f; " P0002" -> 0.508f; else -> null },
                    rawMetar = "KNUQ ${d.dayOfMonth}${"%02d".format(h)}${m}Z AUTO 00000KT 10SM OVC030 17/16 A2981 RMK AO2$p",
                ),
            )
        }
        val nextDay = day.plusDays(1)
        ActualsProviderResolver.installLocationSource { LAT to LON }
        try {
            DailyBlendRecomputeRun.day(host, day, at(day.plusDays(2), 12, 0), zone, force = true)
            DailyBlendRecomputeRun.day(host, nextDay, at(day.plusDays(2), 12, 0), zone, force = true)
        } finally {
            ActualsProviderResolver.resetLocationSource()
        }
        val nwsDay = host.dailyHistoryAt(day.toEpochDay() * DAY).single { it.source == "NWS" }
        val nwsNext = host.dailyHistoryAt(nextDay.toEpochDay() * DAY).single { it.source == "NWS" }
        println("contract routine minute: day=${nwsDay.precipDayMm} nextNight=${nwsNext.precipNightMm}")
        assertEquals(2.794f, nwsDay.precipDayMm!!, 0.001f)
        assertEquals(0.508f, nwsNext.precipNightMm!!, 0.001f)
    }

    /**
     * Forecast Comparison's today high line rises with the stored high (user, 2026-11-30): each write
     * of today's blend bumps [StoredDataVersion] so an open screen reloads; an unchanged recompute
     * doesn't (plans/261130-comparison-today-high-line-from-2pm.md).
     */
    @Test
    fun `recompute - today's rising high bumps the stored-data version, an unchanged one does not`() = runBlocking {
        val zone = ZoneId.of("America/Los_Angeles")
        val day = LocalDate.of(2026, 11, 30)
        fun at(h: Int, m: Int) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
        fun metar(h: Int, temp: Float) = obs("KNUQ", at(h, 55), "NWS", temp = temp).copy(
            isMetar = true,
            rawMetar = "KNUQ 30${"%02d".format(h)}55Z AUTO 00000KT 10SM OVC030 15/12 A2990 RMK AO2",
        )
        for (h in 0..13) seed.observation(metar(h, 50f + h * 0.8f)) // 13:55 → 60.4°
        val version = StoredDataVersion.process
        fun recompute(nowMs: Long): Long {
            val before = version.current()
            ActualsProviderResolver.installLocationSource { LAT to LON }
            try {
                runBlocking { DailyBlendRecomputeRun.day(host, day, nowMs, zone, force = true) }
            } finally {
                ActualsProviderResolver.resetLocationSource()
            }
            return version.current() - before
        }
        fun storedHigh() = runBlocking { host.dailyHistoryAt(day.toEpochDay() * DAY).single { it.source == "NWS" }.computedHighTemp }

        val first = recompute(at(14, 10))
        val high1 = storedHigh()
        seed.observation(metar(14, 63f))
        val rise = recompute(at(15, 10))
        val high2 = storedHigh()
        val same = recompute(at(15, 20))
        println("contract today rising high: $high1 (bumps=$first) -> $high2 (bumps=$rise), unchanged bumps=$same")

        assertEquals(1L, first)
        assertEquals(63f, high2!!, 0.5f)
        assertNotEquals(high1, high2)
        assertEquals(1L, rise)
        assertEquals(0L, same)
    }

    /**
     * 2026-12-29 Mountain View storm on real Room + Desktop SQLite: when the nearest station's
     * gauge (KNUQ, 3.8 km) is clogged (active `-RA` without `P` and capped `P0001`),
     * [DailyBlendRecomputeRun] quarantines KNUQ's gauge and persists the next working gauge
     * (KSJC, 15.9 km) into `daily_history` (`plans/261230-clogged-rain-gauge-and-active-rain-precip-qc.md`).
     */
    @Test
    fun `recompute - clogged nearest gauge falls back to next working station on both platforms`() = runBlocking {
        val zone = ZoneId.of("America/Los_Angeles")
        val stormDay = LocalDate.of(2026, 12, 29)
        val nextDay = stormDay.plusDays(1)
        fun at(d: LocalDate, h: Int, m: Int) = d.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
        fun metar(id: String, km: Float, d: LocalDate, h: Int, m: Int, wx: String, p: String = "", mm: Float? = null) =
            obs(id, at(d, h, m), "NWS", temp = 55f).copy(
                distanceKm = km, isMetar = true, precipAmountMm = mm,
                rawMetar = "$id ${d.dayOfMonth}${"%02d".format(h)}${"%02d".format(m)}Z AUTO 13012KT 2SM $wx OVC015 12/12 A2956 RMK AO2$p",
            )
        // KNUQ clogged through stormDay evening; KSJC measuring 8.89 + 6.35 + 9.398 mm = 24.638 mm.
        seed.observation(metar("KNUQ", 3.8f, stormDay, 19, 55, "-RA", " P0001", 0.254f))
        seed.observation(metar("KNUQ", 3.8f, stormDay, 20, 55, "-RA"))
        seed.observation(metar("KNUQ", 3.8f, stormDay, 21, 50, "-RA"))
        seed.observation(metar("KNUQ", 3.8f, stormDay, 22, 55, "-RA"))
        seed.observation(metar("KNUQ", 3.8f, nextDay, 1, 55, "", " P0001", 0.254f))
        seed.observation(metar("KSJC", 15.9f, stormDay, 19, 53, "RA", " P0014", 3.556f))
        seed.observation(metar("KSJC", 15.9f, stormDay, 20, 53, "+RA", " P0035", 8.89f))
        seed.observation(metar("KSJC", 15.9f, stormDay, 21, 53, "RA", " P0025", 6.35f))
        seed.observation(metar("KSJC", 15.9f, stormDay, 22, 53, "+RA", " P0037", 9.398f))
        seed.observation(metar("KSJC", 15.9f, nextDay, 1, 53, ""))

        ActualsProviderResolver.installLocationSource { LAT to LON }
        try {
            DailyBlendRecomputeRun.day(host, stormDay, at(nextDay, 12, 0), zone, force = true)
            DailyBlendRecomputeRun.day(host, nextDay, at(nextDay, 12, 0), zone, force = true)
        } finally {
            ActualsProviderResolver.resetLocationSource()
        }
        val storedStorm = host.dailyHistoryAt(stormDay.toEpochDay() * DAY).single { it.source == "NWS" }
        val storedNext = host.dailyHistoryAt(nextDay.toEpochDay() * DAY).single { it.source == "NWS" }
        println("contract clogged gauge: stormDay=${storedStorm.precipDayMm} nextNight=${storedNext.precipNightMm}")
        assertEquals(3.556f, storedStorm.precipDayMm!!, 0.01f)
        assertEquals(8.89f + 6.35f + 9.398f, storedNext.precipNightMm!!, 0.01f)
    }

    companion object {
        const val LAT = 37.417
        const val LON = -122.089
        const val RAW_LAT = 37.4166014
        /** Outside the box. */
        const val OUTSIDE_LAT = 37.567
        const val DAY = 86_400_000L
        const val HOUR = 3_600_000L
        val DAY0: Long = LocalDate.of(2026, 10, 20).toEpochDay() * DAY
        val H0: Long = DAY0 + 18 * HOUR

        fun dh(date: Long, source: String, lat: Double = LAT) = DailyHistory(
            date = date, source = source, locationLat = lat, locationLon = LON,
            computedHighTemp = 70f, computedLowTemp = 50f, condition = "Sunny", updatedAt = DAY0,
        )

        fun obs(station: String, timestamp: Long, api: String, lat: Double = LAT, temp: Float = 60f) = ObservationReading(
            stationId = station, stationName = station, timestamp = timestamp, temperature = temp,
            condition = "Clear", locationLat = lat, locationLon = LON, distanceKm = 3f,
            stationType = StationType.OFFICIAL, fetchedAt = timestamp, api = api,
        )

        fun hourly(dateTime: Long, source: String) = HourlyForecast(
            dateTime = dateTime, temperature = 60f, condition = "Clear", source = source,
            fetchedAt = DAY0, locationLat = LAT, locationLon = LON,
        )
    }
}
