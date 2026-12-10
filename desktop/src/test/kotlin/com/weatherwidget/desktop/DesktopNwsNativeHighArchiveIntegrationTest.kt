package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.data.remote.NwsDailyMapper
import com.weatherwidget.shared.actuals.DailyHistoryRun
import com.weatherwidget.shared.util.ForecastPersistRun
import com.weatherwidget.test.category.ShortDuration
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * End-to-end Desktop SQLite integration tests for NWS hourly-max daily high and native MaxT archive
 * (`plans/261210-nws-daily-high-from-hourly-and-archive-native-max.md`):
 * 1. v45 -> v46 schema migration preserves existing rows and adds the three nullable REAL columns.
 * 2. Full pipeline: [NwsDailyMapper.assemble] -> [ForecastPersistRun] ([DesktopForecastPersistHost])
 *    -> [DailyHistoryRun] ([DesktopDailyHistoryHost]) live freeze, overlay settle, and prior freeze.
 */
@Category(ShortDuration::class)
class DesktopNwsNativeHighArchiveIntegrationTest {
    private val paths = mutableListOf<Path>()
    private val zone = ZoneId.of("America/Los_Angeles")
    private val lat = 37.417
    private val lon = -122.089
    private val dayMs = 86_400_000L

    private fun tempDbPath(): Path = Files.createTempFile("weather_nws_native_high", ".db").also { paths.add(it) }

    @After
    fun cleanup() = paths.forEach { Files.deleteIfExists(it) }

    private fun epochMs(date: LocalDate, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(date.year, date.month, date.dayOfMonth, hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `v45 database migrates cleanly to v46 with native daily high columns`() {
        val path = tempDbPath()
        // Initialize a fresh DB, then downgrade its schema to v45 by recreating forecasts/daily_history
        // without the v46 columns and setting user_version = 45.
        val db = DesktopWeatherDatabase(path)
        db.initialize()
        db.getConnection().use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("ALTER TABLE forecasts DROP COLUMN nativeDailyHighTemp")
                stmt.execute("ALTER TABLE daily_history DROP COLUMN nativeDailyHighTemp")
                stmt.execute("ALTER TABLE daily_history DROP COLUMN priorNativeDailyHighTemp")
                stmt.execute(
                    "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, " +
                        "condition, isClimateNormal, source, lastConfirmedAt, fetchedAt) " +
                        "VALUES (1796860800000, 1796860800000, $lat, $lon, 60.0, 40.0, 'Sunny', 0, 'NWS', 1000, 1000)",
                )
                stmt.execute(
                    "INSERT INTO daily_history (date, source, locationLat, locationLon, computedHighTemp, computedLowTemp, " +
                        "condition, updatedAt, forecastHighTemp, forecastLowTemp) " +
                        "VALUES (1796860800000, 'NWS', $lat, $lon, 60.5, 40.2, 'Sunny', 2000, 60.0, 40.0)",
                )
                stmt.execute("PRAGMA user_version = 45")
            }
        }

        // Re-initialize: migrate(45 -> 46) must add the 3 columns and preserve existing rows.
        DesktopWeatherDatabase(path).initialize()
        val dao = DesktopWeatherDao(DesktopWeatherDatabase(path))
        val forecast = dao.getForecastFetchesInRange(1796860800000L, 1796860800000L, lat, lon).single()
        assertEquals(60f, forecast.highTemp!!, 0.001f)
        assertNull(forecast.nativeDailyHighTemp)

        val history = dao.getExtremesInRange(1796860800000L, 1796860800000L, lat, lon).single()
        assertEquals(60f, history.forecastHighTemp!!, 0.001f)
        assertNull(history.nativeDailyHighTemp)
        assertNull(history.priorNativeDailyHighTemp)
    }

    @Test
    fun `NWS hourly-max high and native MaxT flow from mapper through persist, live freeze, settle, and prior freeze`() = runBlocking {
        val path = tempDbPath()
        val db = DesktopWeatherDatabase(path).apply { initialize() }
        val dao = DesktopWeatherDao(db)
        val persistHost = DesktopForecastPersistHost(dao, WeatherSource.NWS.id, lat, lon)
        val historyRun = DailyHistoryRun(DesktopDailyHistoryHost(dao), zoneId = { zone })

        val dec9 = LocalDate.of(2026, 12, 9)
        val dec10 = LocalDate.of(2026, 12, 10)
        val dec11 = LocalDate.of(2026, 12, 11)
        val dec10Epoch = dec10.toEpochDay() * dayMs

        fun assembleNws(today: LocalDate, dec10MaxT: Float, dec10HourlyPeak: Float): List<com.weatherwidget.data.model.DailyForecast> {
            val extremes = NwsApi.DailyTemperatureExtremes(
                maxByDate = mapOf(dec10.toString() to dec10MaxT),
                minByDate = mapOf(dec10.toString() to 40f),
            )
            val hourly = (8..20).map { h ->
                NwsApi.HourlyForecastPeriod(
                    startTime = epochMs(dec10, h),
                    localDate = dec10.toString(),
                    localHour = h,
                    temperature = if (h in 14..15) dec10HourlyPeak else 52f,
                    shortForecast = "Sunny",
                )
            }
            return NwsDailyMapper.buildDailyForecasts(
                periods = emptyList(),
                extremes = extremes,
                today = today,
                hourlyPeriods = hourly,
                zone = zone,
            )
        }

        // 1. Yesterday (Dec 9 at 14:00, before 16:00 prior-day cutoff): NWS predicts Dec 10 MaxT=63, hourly max=61.
        val priorFetchMs = epochMs(dec9, 14, 0)
        ForecastPersistRun(persistHost).persist(
            ForecastPersistRun.Fetch(
                hourly = emptyList(),
                daily = assembleNws(today = dec9, dec10MaxT = 63f, dec10HourlyPeak = 61f),
                keep = null,
            ),
            nowMs = priorFetchMs,
            zone = zone,
        )

        // 2. Same day (Dec 10 at 10:40, before peak at 14:30): NWS predicts Dec 10 MaxT=62, hourly max=60.
        val morningFetchMs = epochMs(dec10, 10, 40)
        ForecastPersistRun(persistHost).persist(
            ForecastPersistRun.Fetch(
                hourly = emptyList(),
                daily = assembleNws(today = dec10, dec10MaxT = 62f, dec10HourlyPeak = 60f),
                keep = null,
            ),
            nowMs = morningFetchMs,
            zone = zone,
        )

        // Verify forecasts table holds both batches with paired hourly-max highTemp and nativeDailyHighTemp.
        val storedForecasts = dao.getForecastFetchesInRange(dec10Epoch, dec10Epoch, lat, lon)
            .sortedBy { it.fetchedAt }
        assertEquals(2, storedForecasts.size)
        assertEquals(61f, storedForecasts[0].highTemp!!, 0.001f)
        assertEquals(63f, storedForecasts[0].nativeDailyHighTemp!!, 0.001f)
        assertEquals(60f, storedForecasts[1].highTemp!!, 0.001f)
        assertEquals(62f, storedForecasts[1].nativeDailyHighTemp!!, 0.001f)

        // Seed today's daily_history row (actuals observed so far), then run live freeze.
        dao.upsertDailyHistory(
            listOf(
                DailyHistory(
                    date = dec10Epoch,
                    source = WeatherSource.NWS.id,
                    locationLat = lat,
                    locationLon = lon,
                    computedHighTemp = 60.2f,
                    computedLowTemp = 40.5f,
                    condition = "Sunny",
                    updatedAt = morningFetchMs,
                    computedHighAt = epochMs(dec10, 14, 30),
                    computedLowAt = epochMs(dec10, 7, 15),
                ),
            ),
        )
        historyRun.snapshotDisplayedRainChance(lat, lon, nowMs = morningFetchMs)
        val liveRow = dao.getExtremesInRange(dec10Epoch, dec10Epoch, lat, lon).single()
        println("liveRow: fcstHigh=${liveRow.forecastHighTemp} native=${liveRow.nativeDailyHighTemp}")
        assertEquals(60f, liveRow.forecastHighTemp!!, 0.001f)
        assertEquals(62f, liveRow.nativeDailyHighTemp!!, 0.001f)

        // 3. After peak (Dec 10 at 15:30): a revised NWS fetch arrives (MaxT=65, hourly max=64), which
        // updates live overlay while the day is open; next morning (Dec 11), settle must roll back
        // same-day overlay to the 10:40 pre-peak batch (60 / 62) AND freeze Dec 9's prior-day batch (61 / 63).
        val postPeakFetchMs = epochMs(dec10, 15, 30)
        ForecastPersistRun(persistHost).persist(
            ForecastPersistRun.Fetch(
                hourly = emptyList(),
                daily = assembleNws(today = dec10, dec10MaxT = 65f, dec10HourlyPeak = 64f),
                keep = null,
            ),
            nowMs = postPeakFetchMs,
            zone = zone,
        )
        historyRun.snapshotDisplayedRainChance(lat, lon, nowMs = postPeakFetchMs)
        val afterPostPeak = dao.getExtremesInRange(dec10Epoch, dec10Epoch, lat, lon).single()
        assertEquals(64f, afterPostPeak.forecastHighTemp!!, 0.001f)
        assertEquals(65f, afterPostPeak.nativeDailyHighTemp!!, 0.001f)

        historyRun.settlePastForecastOverlays(lat, lon, nowMs = epochMs(dec11, 8, 0))
        val settled = dao.getExtremesInRange(dec10Epoch, dec10Epoch, lat, lon).single()
        println(
            "settled: fcstHigh=${settled.forecastHighTemp} native=${settled.nativeDailyHighTemp} " +
                "priorHigh=${settled.priorForecastHighTemp} priorNative=${settled.priorNativeDailyHighTemp}",
        )
        assertEquals("same-day settled high reverts to pre-peak 10:40 hourly max", 60f, settled.forecastHighTemp!!, 0.001f)
        assertEquals("same-day settled native MaxT reverts to pre-peak 10:40 MaxT", 62f, settled.nativeDailyHighTemp!!, 0.001f)
        assertEquals("prior-day frozen high picks Dec 9 14:00 hourly max", 61f, settled.priorForecastHighTemp!!, 0.001f)
        assertEquals("prior-day frozen native MaxT picks Dec 9 14:00 MaxT", 63f, settled.priorNativeDailyHighTemp!!, 0.001f)
        assertTrue("latest daily view shows hourly max", dao.getDailyForecasts(lat, lon, WeatherSource.NWS.id).isNotEmpty())
    }
}
