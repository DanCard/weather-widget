package com.weatherwidget.ui

import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.contract.UpcomingRainfallHostContract
import com.weatherwidget.shared.graph.UpcomingRainfall
import com.weatherwidget.test.category.MediumDuration
import com.weatherwidget.testutil.TestDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Room half of [UpcomingRainfallHostContract], through [RoomUpcomingRainfallHost]. */
@RunWith(RobolectricTestRunner::class)
@Category(MediumDuration::class)
class RoomUpcomingRainfallHostContractTest : UpcomingRainfallHostContract() {
    private val databases = mutableListOf<WeatherDatabase>()

    override fun open(sources: List<WeatherSource>): Pair<UpcomingRainfall.Host, Seed> {
        val db = TestDatabase.create().also { databases.add(it) }
        val host = RoomUpcomingRainfallHost(db.forecastDao(), db.hourlyForecastHistoryDao(), sources)
        return host to RoomSeed(db)
    }

    @After
    fun closeDatabases() = databases.forEach { it.close() }

    private class RoomSeed(private val db: WeatherDatabase) : Seed {
        override fun daily(row: DailySeed, todayEpoch: Long) = runBlocking {
            db.forecastDao().insertForecast(
                ForecastEntity(
                    targetDate = row.date.toEpochDay() * 86_400_000L,
                    dateOfPrediction = todayEpoch,
                    locationLat = row.lat,
                    locationLon = row.lon,
                    highTemp = 58f,
                    lowTemp = 46f,
                    condition = if ((row.amountMm ?: 0f) > 0f) "Rain" else "Clear",
                    isClimateNormal = row.isClimateNormal,
                    source = row.source,
                    precipProbability = if ((row.amountMm ?: 0f) > 0f) 80 else 0,
                    precipAmountMm = row.amountMm,
                    lastConfirmedAt = row.lastConfirmedAt,
                    fetchedAt = row.fetchedAt,
                ),
            )
        }

        override fun hourly(row: HourlyForecast) = runBlocking {
            db.hourlyForecastDao().insertAll(
                listOf(
                    HourlyForecastEntity(
                        dateTime = row.dateTime,
                        locationLat = row.locationLat!!,
                        locationLon = row.locationLon!!,
                        temperature = row.temperature,
                        condition = row.condition,
                        source = row.source!!,
                        precipProbability = row.precipProbability,
                        precipAmountMm = row.precipAmountMm,
                        cloudCover = row.cloudCover,
                        fetchedAt = row.fetchedAt,
                    ),
                ),
            )
        }
    }
}
