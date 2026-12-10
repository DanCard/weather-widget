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

    /** Historical days (date < today) use 6h-prior snapshots instead of late pre-hour updates. */
    @Test
    fun `a past day hour keeps the newest 6h-prior forecast, ignoring late same-day updates`() = runBlocking {
        history(H0, 58f, fetchedAt = H0 - 6 * DAY, cloud = 10) // long-range
        history(H0, 59f, fetchedAt = H0 - 7 * HOUR, cloud = 30) // 6h-prior cloud backfill
        history(H0, 60f, fetchedAt = H0 - 6 * HOUR) // exact 6h-prior temp, missing cloud
        history(H0, 62f, fetchedAt = H0 - 20 * MINUTE, cloud = 50) // late cheating update
        history(H0, 70f, fetchedAt = H0 + 27 * MINUTE, cloud = 94) // hindcast
        seed.hourly(hr(H0, 70f, fetchedAt = H0 + 27 * MINUTE, cloud = 94))

        // Two days later: historical day uses 6h-prior (60f, cloud backfilled to 30 from H0 - 7h).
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

    /** Older than 8 h before the 6 h historical cutoff (> 14 h before the hour): counts as stale, earliest after cutoff stands in. */
    @Test
    fun `a past day hour whose only 6h-prior is stale takes the earliest fetch after the 6h cutoff`() = runBlocking {
        history(H0, 71.7f, fetchedAt = H0 - 15 * HOUR, cloud = 20)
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
