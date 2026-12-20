package com.weatherwidget.desktop

import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.local.desktop.DesktopObservationEntity
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.local.desktop.toReading
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.FetchOutcome
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.observations.InMemoryMetarReconcileBootStore
import com.weatherwidget.shared.observations.NwsGapFillRun
import com.weatherwidget.shared.observations.ObservationBackfillRetryPolicy
import com.weatherwidget.test.category.ShortDuration
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Real SQLite + [DesktopWeatherRepository] + [DesktopHourlyBackfillCoordinator] + `:shared`
 * [NwsGapFillRun.recent] integration test reproducing the 2026-12-20 5.2 h desktop sleep scenario:
 * `AW020` (42.0°F at 02:05) dominated the blend (42.4°F) while `KNUQ` was missing 01:55, until
 * post-publish hourly gap backfill healed `KNUQ` and restored today's low to ~44.3°F
 * (plans/261220-shared-hourly-observation-gap-backfill.md).
 */
@Category(ShortDuration::class)
class DesktopHourlyBackfillIntegrationTest {
    private lateinit var dbPath: Path
    private lateinit var dao: DesktopWeatherDao
    private lateinit var service: WeatherApiClient
    private lateinit var scope: CoroutineScope

    private val zone = ZoneId.systemDefault()
    private val lat = 37.4166014
    private val lon = -122.0888722
    private val wakeNow = LocalDateTime.of(2026, 12, 20, 3, 25, 43)
    private fun ms(dt: LocalDateTime): Long = dt.atZone(zone).toInstant().toEpochMilli()

    private val aw020 = NwsApi.StationInfo("AW020", "AE6EO MOUNTAIN VIEW", 37.40, -122.07, StationType.PERSONAL)
    private val knuq = NwsApi.StationInfo("KNUQ", "Moffett Field", 37.41, -122.05, StationType.OFFICIAL)

    @Before
    fun setup() {
        dbPath = Files.createTempFile("desktop-hourly-backfill-", ".db")
        dao = DesktopWeatherDao(DesktopWeatherDatabase(dbPath).apply { initialize() })
        service = mockk(relaxed = true)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        ActualsProviderResolver.installPreferenceSource { source ->
            if (source == WeatherSource.OPEN_METEO) WeatherSource.NWS else null
        }
    }

    @After
    fun teardown() {
        ActualsProviderResolver.resetPreferenceSource()
        scope.cancel()
        Files.deleteIfExists(dbPath)
        Files.deleteIfExists(Path.of("$dbPath-wal"))
        Files.deleteIfExists(Path.of("$dbPath-shm"))
    }

    private fun entity(
        stationId: String,
        dt: LocalDateTime,
        temp: Float,
        distanceKm: Float,
        type: StationType,
        cloudLow: Int? = if (type == StationType.OFFICIAL) 0 else null,
    ) = DesktopObservationEntity(
        stationId = stationId,
        stationName = stationId,
        timestamp = ms(dt),
        temperature = temp,
        condition = "Clear",
        locationLat = LocationMatch.quantize(lat),
        locationLon = LocationMatch.quantize(lon),
        distanceKm = distanceKm,
        stationType = type,
        fetchedAt = ms(wakeNow),
        api = WeatherSource.NWS.id,
        cloudCoverLow = cloudLow,
    )

    private fun reading(
        stationId: String,
        dt: LocalDateTime,
        temp: Float,
        distanceKm: Float,
        type: StationType,
    ): ObservationReading = entity(stationId, dt, temp, distanceKm, type).toReading()

    private fun repo(nowMs: Long = ms(wakeNow)) = DesktopWeatherRepository(
        weatherService = service,
        weatherDao = dao,
        latitude = lat,
        longitude = lon,
        weatherSource = WeatherSource.OPEN_METEO.id,
        personalStationWeight = DesktopSettings().personalStationWeight(), // 0.05 (default 95% discount)
        currentTimeMillis = { nowMs },
        metarReconcileBootStore = InMemoryMetarReconcileBootStore(),
    )

    @Test
    fun `wake gap where AW020 drops 02-05 low to 42-4 is healed to 44-3 by shared hourly backfill`() = runBlocking {
        val nowMs = ms(wakeNow)
        // Seed pre-sleep observations up to 21:55 + wake 90-min window (AW020 from 02:05, KNUQ from 02:15, LOAC1 01:10/02:10).
        val preSleep = listOf(
            entity("KNUQ", LocalDateTime.of(2026, 12, 19, 21, 35), 48.2f, 3.80f, StationType.OFFICIAL),
            entity("KNUQ", LocalDateTime.of(2026, 12, 19, 21, 55), 48.2f, 3.80f, StationType.OFFICIAL),
            entity("AW020", LocalDateTime.of(2026, 12, 19, 21, 45), 47.0f, 2.21f, StationType.PERSONAL),
            entity("AW020", LocalDateTime.of(2026, 12, 19, 21, 55), 47.0f, 2.21f, StationType.PERSONAL),
        )
        val postWake90m = listOf(
            entity("LOAC1", LocalDateTime.of(2026, 12, 20, 1, 10), 47.0f, 8.31f, StationType.RAWS),
            entity("AW020", LocalDateTime.of(2026, 12, 20, 2, 5), 42.01f, 2.21f, StationType.PERSONAL),
            entity("LOAC1", LocalDateTime.of(2026, 12, 20, 2, 10), 48.0f, 8.31f, StationType.RAWS),
            entity("AW020", LocalDateTime.of(2026, 12, 20, 2, 15), 42.01f, 2.21f, StationType.PERSONAL),
            entity("KNUQ", LocalDateTime.of(2026, 12, 20, 2, 15), 44.6f, 3.80f, StationType.OFFICIAL),
            entity("AW020", LocalDateTime.of(2026, 12, 20, 2, 35), 42.01f, 2.21f, StationType.PERSONAL),
            entity("KNUQ", LocalDateTime.of(2026, 12, 20, 2, 35), 44.6f, 3.80f, StationType.OFFICIAL),
            entity("AW020", LocalDateTime.of(2026, 12, 20, 2, 55), 42.01f, 2.21f, StationType.PERSONAL),
            entity("KNUQ", LocalDateTime.of(2026, 12, 20, 2, 55), 44.6f, 3.80f, StationType.OFFICIAL),
            entity("KNUQ", LocalDateTime.of(2026, 12, 20, 3, 15), 44.6f, 3.80f, StationType.OFFICIAL),
        )
        dao.upsertObservations(preSleep + postWake90m)

        val r = repo(nowMs)
        r.recomputeDailyExtremes(nowMs)
        val todayKey = LocalDate.of(2026, 12, 20).toEpochDay() * 86_400_000L
        val beforeLow = dao.getExtremesInRange(todayKey, todayKey, lat, lon)
            .first { it.source == WeatherSource.OPEN_METEO.id }.computedLowTemp
        assertNotNull(beforeLow)
        assertEquals("before backfill, AW020 + LOAC1 alone yield ~42.4°F", 42.4f, beforeLow!!, 0.1f)

        // Backfill returns KNUQ's missing overnight readings including 01:55 (44.6°F).
        val healedKnuq = listOf(
            reading("KNUQ", LocalDateTime.of(2026, 12, 20, 0, 15), 46.4f, 3.80f, StationType.OFFICIAL),
            reading("KNUQ", LocalDateTime.of(2026, 12, 20, 0, 55), 46.4f, 3.80f, StationType.OFFICIAL),
            reading("KNUQ", LocalDateTime.of(2026, 12, 20, 1, 35), 44.6f, 3.80f, StationType.OFFICIAL),
            reading("KNUQ", LocalDateTime.of(2026, 12, 20, 1, 55), 44.6f, 3.80f, StationType.OFFICIAL),
        )
        coEvery { service.nwsObservationStations() } returns FetchOutcome.Success(listOf(aw020, knuq))
        coEvery { service.fetchNwsStationWindow(aw020, any(), any(), any(), any()) } returns
            NwsGapFillRun.StationRows(emptyList(), usedWebFallback = false)
        coEvery { service.fetchNwsStationWindow(knuq, any(), any(), any(), any()) } returns
            NwsGapFillRun.StationRows(healedKnuq, usedWebFallback = false)

        val coordinator = DesktopHourlyBackfillCoordinator(
            scope = scope,
            log = { tag, message, level -> dao.log(tag, message, level) },
            nowMs = { nowMs },
            zoneId = { zone },
            retryDelaysMs = longArrayOf(10L, 10L),
        )
        var capturedLookback: Long? = null
        var publishedCount = 0
        val seededReadings = (preSleep + postWake90m).map { it.toReading() }

        val job = coordinator.maybeLaunch(
            lat = lat,
            lon = lon,
            displaySource = WeatherSource.OPEN_METEO,
            observations = seededReadings,
            reason = "launch:network:restored",
            stillSameSite = { true },
            stillDisplayed = { true },
            runBackfill = { lookbackHours ->
                capturedLookback = lookbackHours
                r.fillRecentObservationWindow(lookbackHours, nowMs)
            },
            onRowsStored = { publishedCount++ },
        )
        assertNotNull("coordinator should launch backfill on sleep gap", job)
        job!!.join()

        // Gap started at 21:55 (330 min before 03:25) -> 8h lookback (not 72h).
        assertEquals(8L, capturedLookback)
        assertEquals("should republish once rows land", 1, publishedCount)

        val afterLow = dao.getExtremesInRange(todayKey, todayKey, lat, lon)
            .first { it.source == WeatherSource.OPEN_METEO.id }.computedLowTemp
        assertNotNull(afterLow)
        assertEquals("after KNUQ backfill, today low rises to ~44.3°F", 44.3f, afterLow!!, 0.1f)

        // Second check within 30 min cooldown must not re-fetch.
        val second = coordinator.maybeLaunch(
            lat = lat,
            lon = lon,
            displaySource = WeatherSource.OPEN_METEO,
            observations = seededReadings,
            reason = "obs_loop",
            stillSameSite = { true },
            stillDisplayed = { true },
            runBackfill = { r.fillRecentObservationWindow(it, nowMs) },
            onRowsStored = { publishedCount++ },
        )
        assertNull("30-min cooldown must suppress immediate re-fetch", second)
        coVerify(exactly = 1) { service.nwsObservationStations() }
    }

    @Test
    fun `unreachable backfill retries on ObservationBackfillRetryPolicy and recovers`() = runBlocking {
        val nowMs = ms(wakeNow)
        val coordinator = DesktopHourlyBackfillCoordinator(
            scope = scope,
            log = { tag, message, level -> dao.log(tag, message, level) },
            nowMs = { nowMs },
            zoneId = { zone },
            retryDelaysMs = longArrayOf(5L, 5L),
        )
        var attempts = 0
        var published = 0

        val job = coordinator.maybeLaunch(
            lat = lat,
            lon = lon,
            displaySource = WeatherSource.NWS,
            observations = emptyList(),
            reason = "launch:resume:logind",
            stillSameSite = { true },
            stillDisplayed = { true },
            runBackfill = {
                attempts++
                if (attempts == 1) {
                    NwsGapFillRun.RecentResult(0, 0, emptySet(), unreachable = true)
                } else {
                    NwsGapFillRun.RecentResult(2, 12, setOf(LocalDate.of(2026, 12, 20)), unreachable = false)
                }
            },
            onRowsStored = { published++ },
        )
        assertNotNull(job)
        job!!.join()

        assertEquals(2, attempts)
        assertEquals(1, published)
        val retryLog = dao.getLatestLogByTagAndMessagePrefix(ObservationBackfillRetryPolicy.LOG_TAG, "reason=")
        assertNotNull("should log OBS_HOURLY_BACKFILL_RETRY", retryLog)
        assertTrue(retryLog!!.message, "attempt=1" in retryLog.message)
    }
}
