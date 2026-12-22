package com.weatherwidget.data.local.desktop

import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.actuals.ActualsAggregator
import com.weatherwidget.shared.stats.AccuracyBreakdown
import com.weatherwidget.stats.desktop.DesktopAccuracyCalculator
import com.weatherwidget.test.category.ShortDuration
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class DesktopAccuracyTest {
    private lateinit var tempDbPath: Path
    private lateinit var db: DesktopWeatherDatabase
    private lateinit var dao: DesktopWeatherDao

    private val lat = 40.0
    private val lon = -75.0
    private val MS_IN_A_DAY = 86_400_000L

    @Before
    fun setUp() {
        tempDbPath = Files.createTempFile("weather_acc_test", ".db")
        db = DesktopWeatherDatabase(tempDbPath)
        db.initialize()
        dao = DesktopWeatherDao(db)
    }

    @After
    fun tearDown() {
        Files.deleteIfExists(tempDbPath)
    }

    // --- ActualsAggregator (Unified Logic) -------------------------------------

    @Test
    fun `computes daily high low and day-night precip from observations`() {
        val day = LocalDate.of(2026, 3, 15)
        fun atUtc(hour: Int) = day.atTime(hour, 0).atZone(ZoneOffset.UTC).toInstant().toEpochMilli()

        val obs = listOf(
            obsAt(atUtc(3), temp = 50f, condition = "Sunny", precip = 0.5f),   // this day's night (preceding 8pm -> 8am)
            obsAt(atUtc(9), temp = 60f, condition = "Cloudy", precip = 1.0f),  // day
            obsAt(atUtc(15), temp = 70f, condition = "Sunny", precip = 2.0f),  // day (warmest)
        )

        // Note: ActualsAggregator uses IDW blending. With only one station, it returns the station temp.
        val extremes = ActualsAggregator.aggregate(
            observations = obs.map { it.toReading() },
            hourlyForecasts = emptyList(),
            locationLat = lat,
            locationLon = lon,
            zoneId = ZoneOffset.UTC,
            updatedAtMs = 123L
        )

        assertEquals(1, extremes.size)
        val e = extremes.first()
        assertEquals(day.toEpochDay() * MS_IN_A_DAY, e.date)
        assertEquals("NWS", e.source)
        assertEquals(70f, e.computedHighTemp)
        assertEquals(50f, e.computedLowTemp)
        assertEquals("Sunny", e.condition) // condition of the warmest reading
        assertEquals(3.5f, e.precipAmountMm!!, 0.001f)
        assertEquals(3.0f, e.precipDayMm!!, 0.001f)
        assertEquals(0.5f, e.precipNightMm!!, 0.001f)
        assertEquals(123L, e.updatedAt)
    }

    @Test
    fun `groups observations into separate days`() {
        val d1 = LocalDate.of(2026, 3, 15)
        val d2 = LocalDate.of(2026, 3, 16)
        val obs = listOf(
            obsAt(d1.atTime(12, 0).atZone(ZoneOffset.UTC).toInstant().toEpochMilli(), 65f),
            obsAt(d2.atTime(12, 0).atZone(ZoneOffset.UTC).toInstant().toEpochMilli(), 80f),
        )
        val extremes = ActualsAggregator.aggregate(
            observations = obs.map { it.toReading() },
            hourlyForecasts = emptyList(),
            locationLat = lat,
            locationLon = lon,
            zoneId = ZoneOffset.UTC
        ).sortedBy { it.date }
        
        assertEquals(2, extremes.size)
        assertEquals(65f, extremes[0].computedHighTemp)
        assertEquals(80f, extremes[1].computedHighTemp)
    }

    // --- Range queries + accuracy calculator -----------------------------------

    @Test
    fun `accuracy stats reflect seeded forecast-vs-actual pairs`() {
        val today = LocalDate.now()
        val pairs = listOf(
            Triple(today.minusDays(2), Pair(73f, 51f) /*actual h,l*/, Pair(70f, 50f) /*forecast h,l*/),
            Triple(today.minusDays(3), Pair(79f, 59f), Pair(80f, 60f)),
            Triple(today.minusDays(4), Pair(85f, 67f), Pair(85f, 65f)),
        )
        for ((target, actual, forecast) in pairs) {
            insertExtreme(target, actual.first, actual.second)
            insertForecast(target = target, forecastMade = target.minusDays(1), high = forecast.first, low = forecast.second)
        }

        val calc = DesktopAccuracyCalculator(dao)
        val breakdown = calc.getDailyAccuracyBreakdown("NWS", lat, lon, days = 30)
        assertEquals(3, breakdown.size)

        val stats = calc.calculateAccuracy("NWS", lat, lon, days = 30)!!
        assertEquals(3, stats.totalForecasts)
        assertEquals(1.333, stats.avgHighError, 0.01)
        assertEquals(1.333, stats.avgLowError, 0.01)
        assertEquals(0.667, stats.highBias, 0.01)
        assertEquals(0.667, stats.lowBias, 0.01)
        assertEquals(3.0, stats.maxError, 0.001)
        assertEquals(100.0, stats.percentWithin3Degrees, 0.01)
        assertEquals(4.833, stats.accuracyScore, 0.01)
    }

    @Test
    fun `accuracy ignores days whose only forecasts were fetched after the solar 5h-prior cutoffs`() {
        val target = LocalDate.now().minusDays(2)
        val zone = ZoneId.systemDefault()
        val highCut = AccuracyBreakdown.highCutoffMs(target, zone, lat, lon)
        insertExtreme(target, 75f, 55f)
        insertForecast(
            target = target,
            forecastMade = target,
            high = 70f,
            low = 50f,
            fetchedAt = highCut + 60_000L,
        )

        val calc = DesktopAccuracyCalculator(dao)
        assertEquals(0, calc.getDailyAccuracyBreakdown("NWS", lat, lon).size)
        assertNull(calc.calculateAccuracy("NWS", lat, lon))
    }

    @Test
    fun `accuracy uses solar 5h-prior cutoffs independently for high and low via desktop SQLite`() {
        val target = LocalDate.now().minusDays(2)
        val prev = target.minusDays(1)
        val zone = ZoneId.systemDefault()
        val lowCut = AccuracyBreakdown.lowCutoffMs(target, zone, lat, lon)
        val highCut = AccuracyBreakdown.highCutoffMs(target, zone, lat, lon)
        insertExtreme(target, high = 70f, low = 48f)
        // Before solar low cutoff: wins low
        insertForecast(
            target = target,
            forecastMade = prev,
            high = 64f,
            low = 46f,
            fetchedAt = lowCut - 60_000L,
        )
        // After solar low cutoff, at solar high cutoff: wins high, ignored for low
        insertForecast(
            target = target,
            forecastMade = target,
            high = 68f,
            low = 43f,
            fetchedAt = highCut,
        )
        // After solar high cutoff: hindcast ignored for both
        insertForecast(
            target = target,
            forecastMade = target,
            high = 75f,
            low = 42f,
            fetchedAt = highCut + 60_000L,
        )

        val calc = DesktopAccuracyCalculator(dao)
        val day = calc.getDailyAccuracyBreakdown("NWS", lat, lon, days = 30).single()
        assertEquals(68f, day.forecastHigh, 0.001f)
        assertEquals(46f, day.forecastLow, 0.001f)
        assertEquals(2f, day.highError, 0.001f)
        assertEquals(2f, day.lowError, 0.001f)
    }

    @Test
    fun `accuracy uses 8h missing-prior pre-extreme fallback symmetrically for high and low via desktop SQLite`() {
        val target = LocalDate.now().minusDays(2)
        val prev = target.minusDays(1)
        val zone = ZoneId.systemDefault()
        val hourMs = 3_600_000L
        val lowCut = AccuracyBreakdown.lowCutoffMs(target, zone, lat, lon)
        val highCut = AccuracyBreakdown.highCutoffMs(target, zone, lat, lon)
        insertExtreme(target, high = 72f, low = 46f)
        // Stale prior (> 8h before both lowCut and highCut)
        insertForecast(target, prev, high = 64f, low = 51f, fetchedAt = lowCut - 10 * hourMs)
        // Earliest pre-sunrise low fallback (+1h) and later pre-sunrise fetch (+2h)
        insertForecast(target, target, high = 65f, low = 47f, fetchedAt = lowCut + hourMs)
        insertForecast(target, target, high = 66f, low = 44f, fetchedAt = lowCut + 2 * hourMs)
        // Separate day with stale high prior (> 8h before highCut) + fresh low prior
        val target2 = LocalDate.now().minusDays(3)
        val prev2 = target2.minusDays(1)
        val lowCut2 = AccuracyBreakdown.lowCutoffMs(target2, zone, lat, lon)
        val highCut2 = AccuracyBreakdown.highCutoffMs(target2, zone, lat, lon)
        insertExtreme(target2, high = 74f, low = 48f)
        insertForecast(target2, prev2, high = 66f, low = 49f, fetchedAt = minOf(lowCut2 - 2 * hourMs, highCut2 - 10 * hourMs))
        insertForecast(target2, target2, high = 73f, low = 45f, fetchedAt = highCut2 + hourMs)
        insertForecast(target2, target2, high = 77f, low = 43f, fetchedAt = highCut2 + 2 * hourMs)

        val calc = DesktopAccuracyCalculator(dao)
        val days = calc.getDailyAccuracyBreakdown("NWS", lat, lon, days = 30).associateBy { it.date }
        assertEquals(47f, days.getValue(target.toString()).forecastLow, 0.001f)
        assertEquals(73f, days.getValue(target2.toString()).forecastHigh, 0.001f)
        assertEquals(49f, days.getValue(target2.toString()).forecastLow, 0.001f)
    }

    @Test
    fun `getObservationsInRange filters by window and location`() {
        val now = System.currentTimeMillis()
        dao.upsertObservations(listOf(
            obsAt(now - 2 * MS_IN_A_DAY, 60f),
            obsAt(now - 10 * MS_IN_A_DAY, 55f), // outside window
        ))
        val inRange = dao.getObservationsInRange(now - 3 * MS_IN_A_DAY, now + MS_IN_A_DAY, lat, lon)
        assertEquals(1, inRange.size)
        assertEquals(60f, inRange[0].temperature)
    }

    // --- helpers ---------------------------------------------------------------

    private var stationSeq = 0
    private fun obsAt(timestamp: Long, temp: Float, condition: String = "Fair", precip: Float? = null) =
        DesktopObservationEntity(
            stationId = "KTST",
            stationName = "Test Station",
            timestamp = timestamp + (stationSeq++),
            temperature = temp,
            condition = condition,
            locationLat = lat,
            locationLon = lon,
            api = "NWS",
            precipAmountMm = precip,
        )

    private fun insertExtreme(target: LocalDate, high: Float, low: Float) {
        dao.upsertDailyHistory(listOf(
            DailyHistory(
                date = target.toEpochDay() * MS_IN_A_DAY,
                source = "NWS",
                locationLat = lat,
                locationLon = lon,
                computedHighTemp = high,
                computedLowTemp = low,
                condition = "Sunny",
                updatedAt = System.currentTimeMillis(),
            )
        ))
    }

    private fun insertForecast(
        target: LocalDate,
        forecastMade: LocalDate,
        high: Float,
        low: Float,
        fetchedAt: Long = forecastMade.atTime(18, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
        lastConfirmedAt: Long = fetchedAt,
    ) {
        db.getConnection().use { conn ->
            val sql = """
                INSERT OR REPLACE INTO forecasts
                (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, condition,
                 nativeDailyIconToken, isClimateNormal, source, precipProbability, daytimePrecipProbability,
                 nighttimePrecipProbability, periodStartTime, periodEndTime, precipAmountMm, lastConfirmedAt, fetchedAt)
                VALUES (?, ?, ?, ?, ?, ?, 'Sunny', NULL, 0, 'NWS', NULL, NULL, NULL, NULL, NULL, NULL, ?, ?)
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setLong(1, target.toEpochDay() * MS_IN_A_DAY)
                stmt.setLong(2, forecastMade.toEpochDay() * MS_IN_A_DAY)
                stmt.setDouble(3, lat)
                stmt.setDouble(4, lon)
                stmt.setFloat(5, high)
                stmt.setFloat(6, low)
                stmt.setLong(7, lastConfirmedAt)
                stmt.setLong(8, fetchedAt)
                stmt.executeUpdate()
            }
        }
    }
}
