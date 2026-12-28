package com.weatherwidget.shared.actuals

import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.test.category.ShortDuration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

/**
 * [DailyHistoryRun] against an in-memory Host. Each case pins a behaviour the desktop glue had
 * diverged on before the run was shared (plans/261021-android-desktop-shared-code-audit.md §2);
 * the platform hosts are covered end to end by `:app` `ForecastOnlyHistoryRowsTest` /
 * `SettlePastForecastOverlaysTest` and `:desktop` `DesktopForecastOnlyHistoryRowsTest` /
 * `DesktopSettleForecastOverlayTest` / `DesktopSnapshotDisplayedRainChanceTest`.
 */
@Category(ShortDuration::class)
class DailyHistoryRunTest {
    private val lat = 37.42
    private val lon = -122.08
    private val pacific: ZoneId = ZoneId.of("America/Los_Angeles")
    private val today: LocalDate = LocalDate.of(2026, 10, 21)
    private val yesterday: LocalDate = today.minusDays(1)

    private fun utc(date: LocalDate) = DailyHistoryRun.utcMs(date)
    private fun local(date: LocalDate, hour: Int) = date.atTime(hour, 0).atZone(pacific).toInstant().toEpochMilli()

    private class FakeHost : DailyHistoryRun.Host {
        val history = mutableListOf<DailyHistory>()
        val forecasts = mutableListOf<DailyHistoryMaintenance.ForecastHistoryRow>()
        val hourly = mutableListOf<HourlyForecast>()
        val inserted = mutableListOf<DailyHistory>()
        val overlayUpdates = mutableListOf<DailyHistory>()
        val priorUpdates = mutableListOf<DailyHistory>()
        val done = mutableSetOf<DailyHistoryRun.Marker>()

        override suspend fun dailyHistory(startMs: Long, endMs: Long, latitude: Double, longitude: Double) =
            history.filter { it.date in startMs..endMs }
        override suspend fun forecastFetches(startMs: Long, endMs: Long, latitude: Double, longitude: Double) =
            forecasts.filter { it.dateMs in startMs..endMs }
        val hourlyHistory = mutableListOf<HourlyForecast>()
        override suspend fun hourlyHistory(startMs: Long, endMs: Long, latitude: Double, longitude: Double, source: String) =
            (hourly + hourlyHistory).filter { it.source == source && it.dateTime in startMs..endMs }
        override suspend fun insertDailyHistory(rows: List<DailyHistory>) { inserted += rows }
        override suspend fun updateForecastOverlay(row: DailyHistory) { overlayUpdates += row }
        override suspend fun updatePriorForecast(row: DailyHistory) { priorUpdates += row }
        override suspend fun isDone(marker: DailyHistoryRun.Marker) = marker in done
        override suspend fun markDone(marker: DailyHistoryRun.Marker, summary: String) { done += marker }
        var lastUpkeep = 0L
        override suspend fun lastUpkeepMs() = lastUpkeep
        override suspend fun markUpkeep(nowMs: Long) { lastUpkeep = nowMs }
        override suspend fun log(tag: String, message: String, level: String) {}
    }

    private fun forecast(
        date: LocalDate,
        source: String,
        high: Float = 70f,
        low: Float = 55f,
        fetchedAt: Long,
        lastConfirmedAt: Long = fetchedAt,
        nightChance: Int? = null,
    ) = DailyHistoryMaintenance.ForecastHistoryRow(
        dateMs = utc(date), source = source, locationLat = lat, locationLon = lon,
        highTemp = high, lowTemp = low, precipAmountMm = null, condition = "Cloudy",
        fetchedAt = fetchedAt, isClimateNormal = false,
        nighttimePrecipProbability = nightChance, lastConfirmedAt = lastConfirmedAt,
    )

    private fun history(date: LocalDate, source: String) = DailyHistory(
        date = utc(date), source = source, locationLat = lat, locationLon = lon,
        computedHighTemp = 71f, computedLowTemp = 54f, condition = "Cloudy", updatedAt = 0L,
    )

    @Test
    fun `forecast-only rows cover every source at the site, not one`() = runBlocking {
        // Desktop read only its repository's source; a second source got no rows there.
        val host = FakeHost()
        val day = today.minusDays(3)
        host.forecasts += forecast(day, "NWS", fetchedAt = local(day.minusDays(1), 9))
        host.forecasts += forecast(day, "OPEN_METEO", fetchedAt = local(day.minusDays(1), 9))

        DailyHistoryRun(host) { pacific }.ensureForecastOnlyHistoryRows(lat, lon, local(today, 12))

        assertEquals(setOf("NWS", "OPEN_METEO"), host.inserted.map { it.source }.toSet())
    }

    @Test
    fun `just after midnight west of UTC the freeze still sees yesterday's UTC-keyed row and today's open night`() = runBlocking {
        // Desktop bounded this read by local midnight: in PDT that starts at 07:00Z and missed
        // yesterday's row (keyed 00:00Z) while its noon-cloud window (until 08:00 today) was open,
        // and today's preceding-night rain window (yesterday 20:00 -> today 08:00) is open until 08:00.
        val host = FakeHost()
        host.history += history(yesterday, "NWS")
        host.history += history(today, "NWS")
        host.forecasts += forecast(yesterday, "NWS", fetchedAt = local(yesterday, 6), nightChance = 60)
        host.forecasts += forecast(today, "NWS", fetchedAt = local(yesterday, 6), nightChance = 60)
        host.hourly += HourlyForecast(
            dateTime = local(yesterday, 12), temperature = 62f, condition = "Cloudy", source = "NWS",
            cloudCover = 75, fetchedAt = local(yesterday, 6), locationLat = lat, locationLon = lon,
        )
        (20..23).map { local(yesterday, it) }.plus((0..7).map { local(today, it) }).forEach {
            host.hourly += HourlyForecast(
                dateTime = it, temperature = 55f, condition = "Rain", source = "NWS",
                precipProbability = 60, fetchedAt = local(yesterday, 6), locationLat = lat, locationLon = lon,
            )
        }

        DailyHistoryRun(host) { pacific }.snapshotDisplayedRainChance(lat, lon, local(today, 1))

        val frozenYesterday = host.inserted.single { it.date == utc(yesterday) }
        assertEquals(75, frozenYesterday.noonCloudPercent)
        val frozenToday = host.inserted.single { it.date == utc(today) }
        assertEquals(60, frozenToday.forecastNightPrecipChance)
    }

    private fun hr(dateTime: Long, fetchedAt: Long, cloud: Int? = null, chance: Int? = null, source: String = "OPEN_METEO") =
        HourlyForecast(
            dateTime = dateTime, temperature = 60f, condition = "Cloudy", source = source, cloudCover = cloud,
            precipProbability = chance, fetchedAt = fetchedAt, locationLat = lat, locationLon = lon,
        )

    /**
     * Desktop DB, 2026-10-26: OPEN_METEO noon froze at 94% — the 12:27 hindcast, the only noon row
     * left in the live table — while the graph drew the 10% pre-noon forecast.
     * plans/261027-daily-freeze-reads-stitched-hourly.md
     */
    @Test
    fun `noon cloud freezes at the pre-noon forecast the graph draws, not the live hindcast`() = runBlocking {
        val host = FakeHost()
        host.history += history(today, "OPEN_METEO")
        host.forecasts += forecast(today, "OPEN_METEO", fetchedAt = local(today, 6))
        val noon = local(today, 12)
        host.hourly += hr(noon, fetchedAt = noon + 27 * 60_000L, cloud = 94)
        host.hourlyHistory += hr(noon, fetchedAt = noon - 20 * 60_000L, cloud = 10)
        host.hourlyHistory += hr(noon, fetchedAt = noon + 27 * 60_000L, cloud = 94)

        DailyHistoryRun(host) { pacific }.snapshotDisplayedRainChance(lat, lon, local(today, 15))

        assertEquals(10, host.inserted.single { it.date == utc(today) }.noonCloudPercent)
    }

    /** The same stitched hours set the day chance: an elapsed hour counts what was forecast before it. */
    @Test
    fun `day rain chance freezes from the pre-hour forecast of elapsed hours`() = runBlocking {
        val host = FakeHost()
        host.history += history(today, "OPEN_METEO")
        host.forecasts += forecast(today, "OPEN_METEO", fetchedAt = local(today, 6))
        val nine = local(today, 9)
        host.hourly += hr(nine, fetchedAt = local(today, 10), chance = 0)
        host.hourlyHistory += hr(nine, fetchedAt = local(today, 8), chance = 60)
        host.hourlyHistory += hr(nine, fetchedAt = local(today, 10), chance = 0)

        DailyHistoryRun(host) { pacific }.snapshotDisplayedRainChance(lat, lon, local(today, 15))

        assertEquals(60, host.inserted.single { it.date == utc(today) }.forecastDayPrecipChance)
    }

    /**
     * Pixel, 2026-11-13: Open-Meteo's only forecast before today's hours was last night's (stale under
     * the 6 h guard), so its 21:07 hindcast (1 pm = 100%) set the day. Rain keeps any prior.
     * plans/261113-rain-no-hindcast-any-prior.md
     */
    @Test
    fun `rain chance and amount archive the old prior, not the hindcast`() = runBlocking {
        val host = FakeHost()
        host.history += history(today, "OPEN_METEO")
        host.forecasts += forecast(today, "OPEN_METEO", fetchedAt = local(today, 17))
        val priorFetch = local(today.minusDays(1), 19)
        val hindcastAt = local(today, 16) + 59 * 60_000L
        val windowHours = (20..23).map { h -> local(today.minusDays(1), h) to false } +
            (0..19).map { h -> local(today, h) to (h == 13) }
        for ((hour, isPeak) in windowHours) {
            host.hourlyHistory += hr(hour, fetchedAt = priorFetch, chance = if (isPeak) 90 else 20).copy(precipAmountMm = 0.5f)
            if (hour < hindcastAt) {
                host.hourlyHistory += hr(hour, fetchedAt = hindcastAt, chance = if (isPeak) 100 else 20).copy(precipAmountMm = 1.0f)
            }
        }

        DailyHistoryRun(host) { pacific }.snapshotDisplayedRainChance(lat, lon, local(today, 17))

        val row = host.inserted.single { it.date == utc(today) }
        println("day chance=${row.forecastDayPrecipChance} amount=${row.forecastPrecipAmountMm} (hindcast: 100 / 20.5)")
        assertEquals(90, row.forecastDayPrecipChance)
        assertEquals(12f, row.forecastPrecipAmountMm!!, 0.001f)
    }

    @Test
    fun `settle and prior-forecast writes are field-limited, never a full-row replace`() = runBlocking {
        // Desktop upserted whole rows here, which could drop a blend write made in between.
        val host = FakeHost()
        val day = today.minusDays(2)
        host.history += history(day, "NWS").copy(computedHighAt = local(day, 15), computedLowAt = local(day, 6))
        host.forecasts += forecast(day, "NWS", high = 72f, low = 53f, fetchedAt = local(day.minusDays(1), 5))

        DailyHistoryRun(host) { pacific }.settlePastForecastOverlays(lat, lon, local(today, 12))

        assertTrue(host.overlayUpdates.isNotEmpty() || host.priorUpdates.isNotEmpty())
        assertTrue(host.inserted.isEmpty())
    }

    @Test
    fun `newest per day and source is the freshest batch`() {
        val day = today.minusDays(1)
        val older = forecast(day, "NWS", high = 60f, fetchedAt = 2_000L, lastConfirmedAt = 1_000L)
        val newer = forecast(day, "NWS", high = 65f, fetchedAt = 1_500L, lastConfirmedAt = 1_500L)

        val picked = DailyHistoryRun.newestPerDaySource(listOf(older, newer), lat, lon)

        assertEquals(listOf(65f), picked.map { it.highTemp })
    }

    @Test
    fun `month-wide upkeep runs only on a charger, once a day`() = runBlocking {
        // User, 2026-10-21: desktop ran it on every source's refresh; it reads a month of fetches.
        val host = FakeHost()
        val day = today.minusDays(3)
        host.forecasts += forecast(day, "NWS", fetchedAt = local(day.minusDays(1), 9))
        val run = DailyHistoryRun(host) { pacific }

        assertEquals(false, run.upkeepIfDue(lat, lon, local(today, 12), isCharging = false))
        assertTrue(host.inserted.isEmpty())
        assertEquals(true, run.upkeepIfDue(lat, lon, local(today, 12), isCharging = true))
        assertEquals(listOf(utc(day)), host.inserted.map { it.date })
        assertEquals(false, run.upkeepIfDue(lat, lon, local(today, 23), isCharging = true))
        assertEquals(true, run.upkeepIfDue(lat, lon, local(today.plusDays(1), 12), isCharging = true))
    }

    @Test
    fun `after a fetch only yesterday's forecast-only row is made, for the freeze to update`() = runBlocking {
        val host = FakeHost()
        host.forecasts += forecast(yesterday, "OPEN_METEO", fetchedAt = local(yesterday, 6))
        host.forecasts += forecast(today.minusDays(3), "OPEN_METEO", fetchedAt = local(today.minusDays(4), 6))

        DailyHistoryRun(host) { pacific }.afterFetch(lat, lon, local(today, 1))

        assertEquals(listOf(utc(yesterday)), host.inserted.filter { it.lastWriter == DailyHistoryWriter.FORECAST_ONLY_ROW.storedValue }.map { it.date })
    }

    @Test
    fun `one-time backfills mark done even when nothing needs them`() = runBlocking {
        val host = FakeHost()
        val run = DailyHistoryRun(host) { pacific }
        run.backfillForecastChanceSnapshotsIfNeeded(lat, lon, local(today, 12))
        run.backfillFrozenDisplayColumnsIfNeeded(lat, lon, local(today, 12))
        assertEquals(DailyHistoryRun.Marker.entries.toSet(), host.done)
    }
}
