package com.weatherwidget.shared.contract

import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.HourlyForecastStitcher
import com.weatherwidget.shared.actuals.DailyHistoryMaintenance
import com.weatherwidget.shared.actuals.DailyHistoryRun
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * What [DailyHistoryRun.Host]'s reads and writes mean, run against each platform's real database:
 * Android's Room Host (`:app` Robolectric) and desktop's JDBC Host (`:desktop`, temp-file SQLite).
 * The runner's own tests use a fake Host, so without this a Host whose SQL means something else on
 * one platform passes everything (plans/261024-host-contract-tests-room-and-desktop-sqlite.md).
 *
 * Each case seeds rows that tell the plausible readings apart. Row order is not part of the contract
 * (the runner reduces by key), so results compare as sets.
 */
abstract class DailyHistoryHostContract {
    /** Writes rows exactly as given — no rounding, quantizing or clock — through the platform's DB. */
    interface Seed {
        fun forecast(row: DailyHistoryMaintenance.ForecastHistoryRow, dateOfPrediction: Long)
        fun hourly(row: HourlyForecast)
        fun hourlyHistory(row: HourlyForecast, snapshotBucketMs: Long)
    }

    /** A fresh, empty database each call. */
    protected abstract fun open(): Pair<DailyHistoryRun.Host, Seed>

    private lateinit var host: DailyHistoryRun.Host
    private lateinit var seed: Seed

    @Before
    fun openDatabase() {
        val (h, s) = open()
        host = h
        seed = s
    }

    @Test
    fun `forecastFetches - every fetch in the box, both ends inclusive, implausible temps nulled`() = runBlocking {
        seed.forecast(fc(DAY0, high = 70f, fetchedAt = T1), dateOfPrediction = DAY0 - DAY)
        seed.forecast(fc(DAY0, high = 72f, fetchedAt = T2, nativeHigh = 74f), dateOfPrediction = DAY0 - DAY)
        seed.forecast(fc(DAY1, high = 65f, fetchedAt = T1, lat = NEARBY_LAT), dateOfPrediction = DAY0)
        seed.forecast(fc(DAY1, high = 999f, fetchedAt = T2), dateOfPrediction = DAY0)
        seed.forecast(fc(DAY1, high = 50f, fetchedAt = T1, lat = OUTSIDE_LAT), dateOfPrediction = DAY0)
        seed.forecast(fc(DAY0 - DAY, high = 40f, fetchedAt = T1), dateOfPrediction = DAY0 - 2 * DAY)
        seed.forecast(fc(DAY1 + DAY, high = 41f, fetchedAt = T1), dateOfPrediction = DAY0)

        val rows = host.forecastFetches(DAY0, DAY1, LAT, LON)

        assertEquals(
            setOf(
                Triple(DAY0, 70f, LAT), Triple(DAY0, 72f, LAT),
                Triple(DAY1, 65f, NEARBY_LAT), Triple(DAY1, null, LAT),
            ),
            rows.map { Triple(it.dateMs, it.highTemp, it.locationLat) }.toSet(),
        )
        val fetch = rows.single { it.highTemp == 72f }
        assertEquals(T2, fetch.fetchedAt)
        assertEquals(T2, fetch.lastConfirmedAt)
        assertEquals("NWS", fetch.source)
        assertEquals(74f, fetch.nativeDailyHighTemp)
    }

    @Test
    fun `dailyHistory - rows in the box, both ends inclusive`() = runBlocking {
        host.insertDailyHistory(
            listOf(
                dh(DAY0, high = 70f), dh(DAY1, high = 71f, lat = NEARBY_LAT), dh(DAY1, high = 72f, lat = OUTSIDE_LAT),
                dh(DAY1 + DAY, high = 73f), dh(DAY0 - DAY, high = 74f),
            ),
        )

        assertEquals(
            setOf(DAY0 to 70f, DAY1 to 71f),
            host.dailyHistory(DAY0, DAY1, LAT, LON).map { it.date to it.computedHighTemp }.toSet(),
        )
    }

    /**
     * Every snapshot of the hour, unmerged — [HourlyForecastStitcher] picks the freshest and fills
     * its missing cloud from older ones, on both platforms. Desktop's Host used to return its
     * display read: one pre-merged row per hour, the end hour, and `Generic` rows for future hours.
     */
    @Test
    fun `hourlyHistory - every snapshot of the source, end exclusive, no Generic`() = runBlocking {
        seed.hourlyHistory(hr(H0, 60f, "NWS", cloud = 40, fetchedAt = T1), snapshotBucketMs = T1)
        seed.hourlyHistory(hr(H0, 62f, "NWS", cloud = null, fetchedAt = T2), snapshotBucketMs = T2)
        seed.hourlyHistory(hr(H0, 70f, "OPEN_METEO", fetchedAt = T2), snapshotBucketMs = T2)
        seed.hourlyHistory(hr(H0 + HOUR, 71f, "Generic", fetchedAt = T2), snapshotBucketMs = T2)
        seed.hourlyHistory(hr(H0 + 2 * HOUR, 72f, "NWS", fetchedAt = T2), snapshotBucketMs = T2)
        seed.hourlyHistory(hr(H0, 73f, "NWS", lat = OUTSIDE_LAT, fetchedAt = T2), snapshotBucketMs = T2)

        val rows = host.hourlyHistory(H0, H0 + 2 * HOUR, LAT, LON, "NWS")

        assertEquals(
            setOf(Triple(H0, 60f, 40), Triple(H0, 62f, null)),
            rows.map { Triple(it.dateTime, it.temperature, it.cloudCover) }.toSet(),
        )
        val stitched = HourlyForecastStitcher.stitch(rows, centerLat = LAT, centerLon = LON)
        assertEquals(listOf(Triple(H0, 62f, 40)), stitched.map { Triple(it.dateTime, it.temperature, it.cloudCover) })
    }

    @Test
    fun `insertDailyHistory replaces the row on its key`() = runBlocking {
        host.insertDailyHistory(listOf(dh(DAY0, high = 70f)))
        host.insertDailyHistory(listOf(dh(DAY0, high = 75f)))

        assertEquals(listOf(75f), host.dailyHistory(DAY0, DAY0, LAT, LON).map { it.computedHighTemp })
    }

    @Test
    fun `updateForecastOverlay writes only the overlay and lastWriter`() = runBlocking {
        host.insertDailyHistory(listOf(full()))
        host.updateForecastOverlay(
            full().copy(
                forecastHighTemp = 80f, forecastLowTemp = 50f, nativeDailyHighTemp = 82f,
                priorForecastHighTemp = 1f, priorNativeDailyHighTemp = 1f,
                noonCloudPercent = 1, computedHighTemp = 1f, lastWriter = "NEW",
            ),
        )

        val row = host.dailyHistory(DAY0, DAY0, LAT, LON).single()
        assertEquals(listOf(80f, 50f, 82f), listOf(row.forecastHighTemp, row.forecastLowTemp, row.nativeDailyHighTemp))
        assertEquals("NEW", row.lastWriter)
        assertUntouched(row, overlay = false, prior = true)
    }

    @Test
    fun `updatePriorForecast writes only yesterday's forecast and lastWriter`() = runBlocking {
        host.insertDailyHistory(listOf(full()))
        host.updatePriorForecast(
            full().copy(
                priorForecastHighTemp = 81f, priorForecastLowTemp = 51f, priorNativeDailyHighTemp = 83f,
                forecastHighTemp = 1f, nativeDailyHighTemp = 1f,
                noonCloudPercent = 1, computedHighTemp = 1f, lastWriter = "NEW",
            ),
        )

        val row = host.dailyHistory(DAY0, DAY0, LAT, LON).single()
        assertEquals(listOf(81f, 51f, 83f), listOf(row.priorForecastHighTemp, row.priorForecastLowTemp, row.priorNativeDailyHighTemp))
        assertEquals("NEW", row.lastWriter)
        assertUntouched(row, overlay = true, prior = false)
    }

    @Test
    fun `afterFetch settles yesterday's forecast overlay to solar 5h-prior immediately`() = runBlocking {
        val zone = java.time.ZoneId.of("America/Los_Angeles")
        val yesterdayDate = LocalDate.of(2030, 1, 10)
        val todayDate = yesterdayDate.plusDays(1)
        val yMs = yesterdayDate.toEpochDay() * DAY
        fun at(d: LocalDate, h: Int, m: Int = 0) = d.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
        val lowCut = com.weatherwidget.shared.stats.AccuracyBreakdown.lowCutoffMs(yesterdayDate, zone, LAT, LON)
        val highCut = com.weatherwidget.shared.stats.AccuracyBreakdown.highCutoffMs(yesterdayDate, zone, LAT, LON)

        // Forecast-only row (null computedHighAt/LowAt) starting with evening cheating values.
        host.insertDailyHistory(
            listOf(
                DailyHistory(
                    date = yMs, source = "NWS", locationLat = LAT, locationLon = LON,
                    computedHighTemp = null, computedLowTemp = null, condition = "Clear", updatedAt = 1L,
                    forecastHighTemp = 77f, forecastLowTemp = 57f,
                ),
            ),
        )
        // Pre-cutoff low (<= sunrise - 5h), pre-cutoff high (<= 70% daylight - 5h), and post-cutoff cheating update.
        seed.forecast(fc(yMs, high = 71f, fetchedAt = lowCut - 2 * 3_600_000L).copy(lowTemp = 51f), dateOfPrediction = yMs - DAY)
        seed.forecast(fc(yMs, high = 73f, fetchedAt = highCut - 30 * 60_000L).copy(lowTemp = 53f), dateOfPrediction = yMs)
        seed.forecast(fc(yMs, high = 77f, fetchedAt = highCut + 2 * 3_600_000L).copy(lowTemp = 57f), dateOfPrediction = yMs)

        DailyHistoryRun(host) { zone }.afterFetch(LAT, LON, nowMs = at(todayDate, 1, 0))

        val settled = host.dailyHistory(yMs, yMs, LAT, LON).single()
        assertEquals(73f, settled.forecastHighTemp)
        assertEquals(51f, settled.forecastLowTemp)
    }

    /**
     * Regression (2026-12-11, Fold-4 NWS 7%->15% & desktop Google 20%->25%):
     * After midnight while yesterday's 8pm-8am night window is still open, freezing yesterday's
     * night rain chance must stay pre-hour (`historicalLeadMs = 0L`) across the entire night
     * rather than jumping 20:00-23:00 back 5 hours to an older forecast.
     */
    @Test
    fun `snapshotDisplayedRainChance does not revert yesterday night rain to 5h-prior after midnight`() = runBlocking {
        val zone = ZoneOffset.UTC
        val yesterdayDate = LocalDate.of(2030, 1, 10)
        val todayDate = yesterdayDate.plusDays(1)
        val yMs = yesterdayDate.toEpochDay() * DAY
        fun at(d: LocalDate, h: Int, m: Int = 0) = d.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

        host.insertDailyHistory(
            listOf(
                DailyHistory(
                    date = yMs, source = "GOOGLE_WEATHER", locationLat = LAT, locationLon = LON,
                    computedHighTemp = 54f, computedLowTemp = 41f, condition = "Cloudy", updatedAt = 1L,
                ),
            ),
        )
        seed.forecast(
            fc(yMs, high = 56f, fetchedAt = at(yesterdayDate, 23, 1)).copy(
                source = "GOOGLE_WEATHER",
                daytimePrecipProbability = 10,
                nighttimePrecipProbability = 20,
            ),
            dateOfPrediction = yMs,
        )

        val h23 = at(yesterdayDate, 23, 0)
        val h00 = at(todayDate, 0, 0)
        val h01 = at(todayDate, 1, 0)
        val fetch1245 = at(yesterdayDate, 12, 45)
        val fetch1706 = at(yesterdayDate, 17, 6)
        val fetch2301 = at(yesterdayDate, 23, 1)

        // 12:45 fetch (>6h before 23:00): 23:00=25%, 00:00=20%, 01:00=15%.
        seed.hourlyHistory(hr(h23, 50f, "GOOGLE_WEATHER", fetchedAt = fetch1245).copy(precipProbability = 25), fetch1245)
        seed.hourlyHistory(hr(h00, 49f, "GOOGLE_WEATHER", fetchedAt = fetch1245).copy(precipProbability = 20), fetch1245)
        seed.hourlyHistory(hr(h01, 48f, "GOOGLE_WEATHER", fetchedAt = fetch1245).copy(precipProbability = 15), fetch1245)
        // 17:06 fetch (<6h before 23:00, still pre-hour): 23:00 lowered to 10%, 00:00=25%, 01:00=10%.
        seed.hourlyHistory(hr(h23, 50f, "GOOGLE_WEATHER", fetchedAt = fetch1706).copy(precipProbability = 10), fetch1706)
        seed.hourlyHistory(hr(h00, 49f, "GOOGLE_WEATHER", fetchedAt = fetch1706).copy(precipProbability = 25), fetch1706)
        seed.hourlyHistory(hr(h01, 48f, "GOOGLE_WEATHER", fetchedAt = fetch1706).copy(precipProbability = 10), fetch1706)
        // 23:01 fetch (pre-hour for 00:00 & 01:00): 00:00 lowered to 10%, 01:00=20%.
        seed.hourlyHistory(hr(h23, 50f, "GOOGLE_WEATHER", fetchedAt = fetch2301).copy(precipProbability = 10), fetch2301)
        seed.hourlyHistory(hr(h00, 49f, "GOOGLE_WEATHER", fetchedAt = fetch2301).copy(precipProbability = 10), fetch2301)
        seed.hourlyHistory(hr(h01, 48f, "GOOGLE_WEATHER", fetchedAt = fetch2301).copy(precipProbability = 20), fetch2301)

        val run = DailyHistoryRun(host) { zone }
        run.snapshotDisplayedRainChance(LAT, LON, nowMs = at(yesterdayDate, 23, 2))
        val beforeMidnight = host.dailyHistory(yMs, yMs, LAT, LON).single()
        assertEquals(20, beforeMidnight.forecastNightPrecipChance)

        // After midnight (02:15), yesterday's night window is still open until 08:00; 23:00 must
        // keep its pre-hour 10% (17:06) rather than jumping back to 12:45's 25%.
        run.snapshotDisplayedRainChance(LAT, LON, nowMs = at(todayDate, 2, 15))
        val afterMidnight = host.dailyHistory(yMs, yMs, LAT, LON).single()
        assertEquals(20, afterMidnight.forecastNightPrecipChance)
    }

    private fun assertUntouched(row: DailyHistory, overlay: Boolean, prior: Boolean) {
        val before = full()
        assertEquals(before.computedHighTemp, row.computedHighTemp)
        assertEquals(before.computedLowTemp, row.computedLowTemp)
        assertEquals(before.noonCloudPercent, row.noonCloudPercent)
        assertEquals(before.forecastDayPrecipChance, row.forecastDayPrecipChance)
        if (overlay) assertEquals(listOf(before.forecastHighTemp, before.forecastLowTemp, before.nativeDailyHighTemp), listOf(row.forecastHighTemp, row.forecastLowTemp, row.nativeDailyHighTemp))
        if (prior) assertEquals(listOf(before.priorForecastHighTemp, before.priorForecastLowTemp, before.priorNativeDailyHighTemp), listOf(row.priorForecastHighTemp, row.priorForecastLowTemp, row.priorNativeDailyHighTemp))
    }

    companion object {
        // Stored as quantized, so neither platform's writer would move them.
        const val LAT = 37.417
        const val LON = -122.089
        /** Inside the ±0.1° read box, a different site. */
        const val NEARBY_LAT = 37.467
        const val OUTSIDE_LAT = 37.567
        const val DAY = 86_400_000L
        const val HOUR = 3_600_000L
        val DAY0: Long = LocalDate.of(2030, 1, 10).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val DAY1: Long = DAY0 + DAY
        /** In the future, so a `Generic` row would pass desktop's display read's "future only" gate. */
        val H0: Long = DAY0 + 18 * HOUR
        val T1: Long = DAY0 - 2 * DAY
        val T2: Long = DAY0 - DAY

        fun fc(dateMs: Long, high: Float?, fetchedAt: Long, lat: Double = LAT, nativeHigh: Float? = null) =
            DailyHistoryMaintenance.ForecastHistoryRow(
                dateMs = dateMs, source = "NWS", locationLat = lat, locationLon = LON,
                highTemp = high, lowTemp = 40f, precipAmountMm = null, condition = "Sunny",
                fetchedAt = fetchedAt, isClimateNormal = false, lastConfirmedAt = fetchedAt,
                nativeDailyHighTemp = nativeHigh,
            )

        fun hr(dateTime: Long, temp: Float, source: String, lat: Double = LAT, cloud: Int? = null, fetchedAt: Long = T1) =
            HourlyForecast(
                dateTime = dateTime, temperature = temp, condition = "Cloudy", source = source,
                cloudCover = cloud, fetchedAt = fetchedAt, locationLat = lat, locationLon = LON,
            )

        fun dh(date: Long, high: Float, lat: Double = LAT) =
            DailyHistory(
                date = date, source = "NWS", locationLat = lat, locationLon = LON,
                computedHighTemp = high, computedLowTemp = 40f, condition = "Sunny", updatedAt = T1,
            )

        fun full() = dh(DAY0, high = 70f).copy(
            forecastHighTemp = 68f, forecastLowTemp = 45f, nativeDailyHighTemp = 70f,
            priorForecastHighTemp = 66f, priorForecastLowTemp = 44f, priorNativeDailyHighTemp = 68f,
            noonCloudPercent = 30, forecastDayPrecipChance = 20, lastWriter = "OLD",
        )
    }
}
