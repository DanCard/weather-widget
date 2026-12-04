package com.weatherwidget.data.local.desktop

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.ForecastEvolutionCutoff
import com.weatherwidget.shared.graph.ForecastEvolutionGeometry
import com.weatherwidget.test.category.ShortDuration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Integration test: real SQLite [DesktopWeatherDatabase] -> [DesktopWeatherDao.getForecastEvolution]
 * -> [ForecastEvolutionCutoff.points] -> [ForecastEvolutionGeometry.rainSeries].
 *
 * Verifies all 7 rain columns round-trip through desktop SQLite and produce the expected Day/Night
 * rain evolution series for Silurian, Google (with CombinedRainChance), and far-day fallback rows.
 */
@Category(ShortDuration::class)
class DesktopForecastEvolutionRainIntegrationTest {
    private lateinit var tempDir: Path
    private lateinit var db: DesktopWeatherDatabase
    private lateinit var dao: DesktopWeatherDao

    private val lat = 37.42
    private val lon = -122.08
    private val zone = ZoneId.of("America/Los_Angeles")
    private val targetDate = LocalDate.of(2026, 12, 4)
    private val targetEpoch = targetDate.toEpochDay() * 86_400_000L

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("desktop-rain-evolution-int")
        db = DesktopWeatherDatabase(tempDir.resolve("weather.db")).apply { initialize() }
        dao = DesktopWeatherDao(db)
    }

    @After
    fun tearDown() {
        tempDir.toFile().deleteRecursively()
    }

    private fun at(date: LocalDate, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private fun insertForecast(
        source: WeatherSource,
        predictionDate: LocalDate,
        fetchedAt: Long,
        lastConfirmedAt: Long = fetchedAt,
        high: Float = 56f,
        low: Float = 46f,
        precipProb: Int? = null,
        daytimePrecip: Int? = null,
        nighttimePrecip: Int? = null,
        hourlyDayMax: Int? = null,
        hourlyNightMax: Int? = null,
        hourlyDayCombined: Int? = null,
        hourlyNightCombined: Int? = null,
    ) {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                """
                INSERT INTO forecasts (
                    targetDate, dateOfPrediction, locationLat, locationLon,
                    highTemp, lowTemp, condition, isClimateNormal, source,
                    precipProbability, daytimePrecipProbability, nighttimePrecipProbability,
                    hourlyDayPrecipMax, hourlyNightPrecipMax,
                    hourlyDayPrecipCombined, hourlyNightPrecipCombined,
                    lastConfirmedAt, fetchedAt
                ) VALUES (?, ?, ?, ?, ?, ?, 'Rain', 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { stmt ->
                listOf<Any?>(
                    targetEpoch, predictionDate.toEpochDay() * 86_400_000L, lat, lon,
                    high, low, source.id,
                    precipProb, daytimePrecip, nighttimePrecip,
                    hourlyDayMax, hourlyNightMax,
                    hourlyDayCombined, hourlyNightCombined,
                    lastConfirmedAt, fetchedAt,
                ).forEachIndexed { idx, v -> stmt.setObject(idx + 1, v) }
                stmt.executeUpdate()
            }
        }
    }

    private fun toCutoffRows(rows: List<DesktopForecastRow>) = rows.map {
        ForecastEvolutionCutoff.Row(
            dateOfPredictionMs = it.dateOfPrediction,
            fetchedAt = it.fetchedAt,
            highTemp = it.highTemp,
            lowTemp = it.lowTemp,
            sourceId = it.source,
            lastConfirmedAt = it.lastConfirmedAt,
            precipProbability = it.precipProbability,
            daytimePrecipProbability = it.daytimePrecipProbability,
            nighttimePrecipProbability = it.nighttimePrecipProbability,
            hourlyDayPrecipMax = it.hourlyDayPrecipMax,
            hourlyNightPrecipMax = it.hourlyNightPrecipMax,
            hourlyDayPrecipCombined = it.hourlyDayPrecipCombined,
            hourlyNightPrecipCombined = it.hourlyNightPrecipCombined,
        )
    }

    @Test
    fun `silurian multi-day rain snapshots round-trip from SQLite including confirmation point, 7d trim, and same-day cutoff`() {
        val nov20 = LocalDate.of(2026, 11, 20)
        val nov29 = LocalDate.of(2026, 11, 29)
        val dec2 = LocalDate.of(2026, 12, 2)
        val dec3 = LocalDate.of(2026, 12, 3)

        // 14 days before latest snapshot -> stored in SQLite, trimmed by rainSeries's 7-day window.
        insertForecast(WeatherSource.SILURIAN, nov20, at(nov20, 9), precipProb = 95, hourlyDayMax = 5, hourlyNightMax = 95)
        insertForecast(WeatherSource.SILURIAN, nov29, at(nov29, 8), precipProb = 100, hourlyDayMax = 95, hourlyNightMax = 25, hourlyDayCombined = 100)
        insertForecast(WeatherSource.SILURIAN, dec2, at(dec2, 11), precipProb = 50, hourlyDayMax = 40, hourlyNightMax = 0, hourlyDayCombined = 88)
        insertForecast(
            WeatherSource.SILURIAN, dec3,
            fetchedAt = at(dec3, 12), lastConfirmedAt = at(dec3, 17),
            precipProb = 80, hourlyDayMax = 80, hourlyNightMax = 0, hourlyDayCombined = 100,
        )
        // Same-day fetch after 20:00: day rain trimmed, night rain kept.
        insertForecast(WeatherSource.SILURIAN, targetDate, at(targetDate, 20, 30), precipProb = 90, hourlyDayMax = 90, hourlyNightMax = 15)

        val rows = dao.getForecastEvolution(targetEpoch, lat, lon).filter { it.source == WeatherSource.SILURIAN.id }
        assertEquals(5, rows.size)

        val points = ForecastEvolutionCutoff.points(toCutoffRows(rows), targetDate, null, null, zone)
        val rain = ForecastEvolutionGeometry.rainSeries(points)

        assertEquals(listOf(95, 40, 80, 80), rain.day.sortedBy { it.fetchedAt }.map { it.dayRainChance })
        assertEquals(listOf(25, 0, 0, 0, 15), rain.night.sortedBy { it.fetchedAt }.map { it.nightRainChance })
    }

    @Test
    fun `google combines above cutoff and tomorrow_io falls back to daily precipProbability on far days`() {
        val nov29 = LocalDate.of(2026, 11, 29)
        val dec3 = LocalDate.of(2026, 12, 3)

        // Google: 85% max triggers CombinedRainChance (98%), 35% stays raw (35%).
        insertForecast(WeatherSource.GOOGLE_WEATHER, nov29, at(nov29, 9), hourlyDayMax = 85, hourlyDayCombined = 98, hourlyNightMax = 20, hourlyNightCombined = 50)
        insertForecast(WeatherSource.GOOGLE_WEATHER, dec3, at(dec3, 9), hourlyDayMax = 35, hourlyDayCombined = 78, hourlyNightMax = 0, hourlyNightCombined = 0)
        // Tomorrow.io: far-day row has only daily precipProbability, near-day row has hourlyDayMax.
        insertForecast(WeatherSource.TOMORROW_IO, nov29, at(nov29, 17), precipProb = 55)
        insertForecast(WeatherSource.TOMORROW_IO, dec3, at(dec3, 16), precipProb = 25, hourlyDayMax = 25, hourlyNightMax = 0)

        val all = dao.getForecastEvolution(targetEpoch, lat, lon)

        val googleRain = ForecastEvolutionGeometry.rainSeries(
            ForecastEvolutionCutoff.points(toCutoffRows(all.filter { it.source == WeatherSource.GOOGLE_WEATHER.id }), targetDate, null, null, zone),
        )
        assertEquals(listOf(98, 35), googleRain.day.sortedBy { it.fetchedAt }.map { it.dayRainChance })
        assertEquals(listOf(20, 0), googleRain.night.sortedBy { it.fetchedAt }.map { it.nightRainChance })

        val tomorrowRain = ForecastEvolutionGeometry.rainSeries(
            ForecastEvolutionCutoff.points(toCutoffRows(all.filter { it.source == WeatherSource.TOMORROW_IO.id }), targetDate, null, null, zone),
        )
        assertEquals(listOf(55, 25), tomorrowRain.day.sortedBy { it.fetchedAt }.map { it.dayRainChance })
        assertEquals(listOf(0), tomorrowRain.night.sortedBy { it.fetchedAt }.map { it.nightRainChance })
    }
}
