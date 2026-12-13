package com.weatherwidget.shared.contract

import com.weatherwidget.data.model.HourlyForecast
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * The hourly line each platform draws — its real live + history reads through the shared
 * `HourlyForecastStitcher` — on Android's Room database and desktop's SQLite database. Same seeds,
 * same expected hours: the selection rule (`SettledForecastPick`) is shared, so a platform that
 * pre-reduces its rows (desktop merged history to the freshest snapshot until 2026-10-27, so its
 * past hours never froze) fails here. plans/261027-pre-hour-freeze-retention-and-shared-pick.md
 */
abstract class StitchedHourlyReadContract {
    /** Writes rows as given (no rounding, quantizing or clock) through the platform's database. */
    interface Seed {
        fun hourly(row: HourlyForecast)
        fun hourlyHistory(row: HourlyForecast, snapshotBucketMs: Long)
    }

    /** The platform's stitched reads at [LAT], [LON]; [startMs] and [endMs] fall between hours. */
    interface Reader {
        /** [SOURCE] alone. */
        suspend fun read(startMs: Long, endMs: Long, nowMs: Long): List<HourlyForecast>

        /** [SOURCE] and [OTHER_SOURCE], each settled on its own rows. */
        suspend fun readAllSources(startMs: Long, endMs: Long, nowMs: Long): List<HourlyForecast>
    }

    /** A fresh, empty database. */
    protected abstract fun open(): Pair<Reader, Seed>

    private lateinit var reader: Reader
    private lateinit var seed: Seed

    @Before
    fun openDatabase() {
        val (r, s) = open()
        reader = r
        seed = s
    }

    private suspend fun readHour(hour: Long, nowMs: Long): Pair<Float, Int?> =
        reader.read(hour - HOUR / 2, hour + HOUR / 2, nowMs).single { it.dateTime == hour }
            .let { it.temperature to it.cloudCover }

    private fun history(hour: Long, temp: Float, fetchedAt: Long, cloud: Int? = null) =
        seed.hourlyHistory(hr(hour, temp, fetchedAt, cloud), snapshotBucketMs = fetchedAt)

    /** Desktop 2026-10-26: on today, Open-Meteo's 12:27 fetch rewrote noon to 94% after noon had passed. */
    @Test
    fun `today's started hour keeps the newest pre-hour forecast, cloud from the nearest snapshot`() = runBlocking {
        history(H0, 58f, fetchedAt = H0 - 6 * DAY, cloud = 10) // long-range
        history(H0, 61f, fetchedAt = H0 - HOUR, cloud = 40)
        history(H0, 62f, fetchedAt = H0 - 20 * MINUTE) // NWS near-term: no sky cover
        history(H0, 70f, fetchedAt = H0 + 27 * MINUTE, cloud = 94)
        seed.hourly(hr(H0, 70f, fetchedAt = H0 + 27 * MINUTE, cloud = 94))

        // Same day (today): keeps newest pre-hour (H0 - 20m) and backfills cloud from H0 - 1h.
        assertEquals(62f to 40, readHour(H0, nowMs = H0 + 30 * MINUTE))
    }

    /** Historical days (date < today) use 5h-prior snapshots instead of late pre-hour updates. */
    @Test
    fun `a past day hour keeps the newest 5h-prior forecast, ignoring late same-day updates`() = runBlocking {
        history(H0, 58f, fetchedAt = H0 - 6 * DAY, cloud = 10) // long-range
        history(H0, 59f, fetchedAt = H0 - 6 * HOUR, cloud = 30) // 5h-prior cloud backfill
        history(H0, 60f, fetchedAt = H0 - 5 * HOUR) // exact 5h-prior temp, missing cloud
        history(H0, 61f, fetchedAt = H0 - 4 * HOUR, cloud = 45) // 4h-prior: inside 5h cheat window, ignored
        history(H0, 62f, fetchedAt = H0 - 20 * MINUTE, cloud = 50) // late cheating update
        history(H0, 70f, fetchedAt = H0 + 27 * MINUTE, cloud = 94) // hindcast
        seed.hourly(hr(H0, 70f, fetchedAt = H0 + 27 * MINUTE, cloud = 94))

        // Two days later: historical day uses 5h-prior (60f, cloud backfilled to 30 from H0 - 6h).
        assertEquals(60f to 30, readHour(H0, nowMs = H0 + 2 * DAY))
    }

    /** The header's reserve must match the rain % it reserves for, not a post-hour rewrite. */
    @Test
    fun `every source settles on its own pre-hour forecast`() = runBlocking {
        history(H0, 61f, fetchedAt = H0 - HOUR)
        seed.hourly(hr(H0, 70f, fetchedAt = H0 + 20 * MINUTE))
        seed.hourlyHistory(hr(H0, 52f, fetchedAt = H0 - HOUR).copy(source = OTHER_SOURCE), snapshotBucketMs = H0 - HOUR)
        seed.hourly(hr(H0, 58f, fetchedAt = H0 + 20 * MINUTE).copy(source = OTHER_SOURCE))

        val rows = reader.readAllSources(H0 - HOUR / 2, H0 + HOUR / 2, nowMs = H0 + 30 * MINUTE)

        assertEquals(mapOf(SOURCE to 61f, OTHER_SOURCE to 52f), rows.associate { it.source to it.temperature })
    }

    /** User, 2026-10-27: "Freeze wins always" — a pre-hour forecast beats a later live rewrite (a Google refill). */
    @Test
    fun `a past hour keeps its fresh pre-hour forecast over a refilled live row`() = runBlocking {
        history(H0, 71.7f, fetchedAt = H0 - 3 * HOUR, cloud = 20)
        seed.hourly(hr(H0, 69.5f, fetchedAt = H0 + 20 * HOUR, cloud = 60))

        assertEquals(71.7f to 20, readHour(H0, nowMs = H0 + DAY))
    }

    /**
     * Desktop 2026-12-10 Tomorrow.io: a 00:03 forecast is 6.95 h before 07:00. Within the 8 h guard
     * (and before the 6 h historical cutoff), so it holds over the 08:42 hindcast.
     */
    @Test
    fun `a past hour keeps a 7 h-old prior over the first hindcast`() = runBlocking {
        history(H0, 43.11f, fetchedAt = H0 - 7 * HOUR, cloud = 10)
        history(H0, 42.35f, fetchedAt = H0 + 2 * HOUR, cloud = 15)
        seed.hourly(hr(H0, 42.35f, fetchedAt = H0 + 4 * HOUR, cloud = 15))

        val picked = readHour(H0, nowMs = H0 + DAY)
        println("7 h prior: picked=$picked")
        assertEquals(43.11f to 10, picked)
    }

    /** Older than 8 h before the 5 h historical cutoff (> 13 h before the hour): counts as stale, earliest after cutoff stands in. */
    @Test
    fun `a past day hour whose only 5h-prior is stale takes the earliest fetch after the 5h cutoff`() = runBlocking {
        history(H0, 71.7f, fetchedAt = H0 - 14 * HOUR, cloud = 20)
        history(H0, 70.1f, fetchedAt = H0 - 2 * HOUR, cloud = 45)
        seed.hourly(hr(H0, 69.5f, fetchedAt = H0 + 20 * HOUR, cloud = 60))

        assertEquals(70.1f to 45, readHour(H0, nowMs = H0 + DAY))
    }

    @Test
    fun `an hour not yet started takes the newest fetch`() = runBlocking {
        history(H0, 50f, fetchedAt = H0 - 3 * HOUR, cloud = 30)
        seed.hourly(hr(H0, 55f, fetchedAt = H0 - HOUR, cloud = 35))

        assertEquals(55f to 35, readHour(H0, nowMs = H0 - 30 * MINUTE))
    }

    /**
     * Today's cheat hours stay visible during cheat time and revert to 5h-prior once each typical
     * extreme time passes: morning (08:00) at 09:00 and afternoon peak (15:00) at 17:00.
     * plans/261212-cheat-forecast-hourly-revert-and-strict-comparison.md
     */
    @Test
    fun `today reverts morning cheat at 9am and afternoon peak cheat at 5pm`() = runBlocking {
        val zone = java.time.ZoneId.systemDefault()
        val today = java.time.LocalDate.of(2026, 12, 12)
        fun at(h: Int, m: Int = 0) = today.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

        val hour8am = at(8, 0)
        val hour3pm = at(15, 0)
        // 8 AM: 03:00 exact 5h-prior non-cheat (41.45°) vs 07:00 1h-cheat (40.10°)
        history(hour8am, 41.45f, fetchedAt = at(3, 0), cloud = 10)
        history(hour8am, 40.10f, fetchedAt = at(7, 0), cloud = 20)
        // 3 PM: 10:00 exact 5h-prior non-cheat (56.41°) vs 11:08 4h-cheat (55.51°)
        history(hour3pm, 56.41f, fetchedAt = at(10, 0), cloud = 15)
        history(hour3pm, 55.51f, fetchedAt = at(11, 8), cloud = 25)
        seed.hourly(hr(hour3pm, 55.51f, fetchedAt = at(11, 8), cloud = 25))

        // 08:30 (before 9 AM): 8 AM keeps 07:00 cheat (40.10°).
        assertEquals(40.10f to 20, readHour(hour8am, nowMs = at(8, 30)))
        // 11:20 (after 9 AM, before 5 PM): 8 AM reverts to 03:00 5h-prior (41.45°), 3 PM keeps live cheat (55.51°).
        assertEquals(41.45f to 10, readHour(hour8am, nowMs = at(11, 20)))
        assertEquals(55.51f to 25, readHour(hour3pm, nowMs = at(11, 20)))
        // 17:05 (after 5 PM): 3 PM reverts to 10:00 5h-prior (56.41°).
        assertEquals(56.41f to 15, readHour(hour3pm, nowMs = at(17, 5)))
    }

    companion object {
        const val SOURCE = "NWS"
        const val OTHER_SOURCE = "OPEN_METEO"
        const val LAT = 37.417
        const val LON = -122.089
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
        /** 2026-10-25T19:00Z, hour-aligned. */
        const val H0 = 1_792_954_800_000L

        fun hr(dateTime: Long, temp: Float, fetchedAt: Long, cloud: Int? = null) = HourlyForecast(
            dateTime = dateTime, temperature = temp, condition = "Cloudy", cloudCover = cloud,
            source = SOURCE, fetchedAt = fetchedAt, locationLat = LAT, locationLon = LON,
        )
    }
}
