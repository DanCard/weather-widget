package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.contract.UpcomingRainfallHostContract
import com.weatherwidget.shared.graph.UpcomingRainfall
import com.weatherwidget.test.category.ShortDuration
import org.junit.After
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.nio.file.Path

/** Desktop SQLite half of [UpcomingRainfallHostContract], through [DesktopUpcomingRainfallHost]. */
@Category(ShortDuration::class)
class DesktopUpcomingRainfallHostContractTest : UpcomingRainfallHostContract() {
    private val paths = mutableListOf<Path>()

    override fun open(sources: List<WeatherSource>): Pair<UpcomingRainfall.Host, Seed> {
        val path = Files.createTempFile("weather_upcoming_rain", ".db").also { paths.add(it) }
        val db = DesktopWeatherDatabase(path).apply { initialize() }
        return DesktopUpcomingRainfallHost(DesktopWeatherDao(db), sources) to DesktopSeed(db)
    }

    @After
    fun deleteDatabases() = paths.forEach { Files.deleteIfExists(it) }

    private class DesktopSeed(private val db: DesktopWeatherDatabase) : Seed {
        override fun daily(row: DailySeed, todayEpoch: Long) = insert(
            "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, condition, " +
                "isClimateNormal, source, precipProbability, precipAmountMm, lastConfirmedAt, fetchedAt) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            row.date.toEpochDay() * 86_400_000L,
            todayEpoch,
            row.lat,
            row.lon,
            58f,
            46f,
            if ((row.amountMm ?: 0f) > 0f) "Rain" else "Clear",
            if (row.isClimateNormal) 1 else 0,
            row.source,
            if ((row.amountMm ?: 0f) > 0f) 80 else 0,
            row.amountMm,
            row.lastConfirmedAt,
            row.fetchedAt,
        )

        override fun hourly(row: HourlyForecast) = insert(
            "INSERT OR REPLACE INTO hourly_forecasts (dateTime, locationLat, locationLon, temperature, condition, source, " +
                "precipProbability, precipAmountMm, cloudCover, fetchedAt, timestampToGroupPredictions) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            row.dateTime,
            row.locationLat,
            row.locationLon,
            row.temperature,
            row.condition,
            row.source,
            row.precipProbability,
            row.precipAmountMm,
            row.cloudCover,
            row.fetchedAt,
            row.fetchedAt,
        )

        private fun insert(sql: String, vararg args: Any?) {
            db.getConnection().use { conn ->
                conn.prepareStatement(sql).use { stmt ->
                    args.forEachIndexed { i, arg -> stmt.setObject(i + 1, arg) }
                    stmt.executeUpdate()
                }
            }
        }
    }
}
