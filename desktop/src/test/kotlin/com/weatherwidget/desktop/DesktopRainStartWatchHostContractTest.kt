package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopObservationEntity
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.contract.RainStartWatchHostContract
import com.weatherwidget.shared.notify.RainStartWatchRunner
import com.weatherwidget.test.category.ShortDuration
import org.junit.experimental.categories.Category
import java.nio.file.Files

@Category(ShortDuration::class)
class DesktopRainStartWatchHostContractTest : RainStartWatchHostContract() {

    override fun open(nowMs: Long): Harness {
        val dir = Files.createTempDirectory("rain-start-contract-desktop")
        val db = DesktopWeatherDatabase(dir.resolve("weather.db")).apply { initialize() }
        val dao = DesktopWeatherDao(db)
        val store = RainStartWatchStore(dir.resolve(RainStartWatchStore.FILE_NAME))
        val bannerStore = RainStartBannerStore(dir.resolve(RainStartBannerStore.FILE_NAME))
        val radarStore = FileRadarNowStore(dir.resolve("radar-now.txt").toFile())
        val notifications = mutableListOf<Pair<String, String>>()

        val host = DesktopRainStartWatchHost(
            store = store,
            weatherDao = dao,
            displaySourceId = WeatherSource.NWS.id,
            radarStore = radarStore,
            bannerStore = bannerStore,
            notify = { title, body ->
                notifications += title to body
                "notify=test sound=none"
            },
        )
        return Harness(
            host = host,
            seedObservation = { r ->
                dao.upsertObservations(
                    listOf(
                        DesktopObservationEntity(
                            stationId = r.stationId,
                            stationName = r.stationName,
                            timestamp = r.timestamp,
                            temperature = r.temperature,
                            condition = r.condition,
                            locationLat = r.locationLat,
                            locationLon = r.locationLon,
                            distanceKm = r.distanceKm,
                            stationType = r.stationType,
                            fetchedAt = nowMs,
                            api = r.api,
                            precipAmountMm = r.precipAmountMm,
                            rawMetar = r.rawMetar,
                        ),
                    ),
                )
            },
            seedRadar = { sample -> radarStore.write(sample) },
            notifications = notifications,
            readLogs = { dao.getRecentLogs(50).filter { it.tag == RainStartWatchRunner.LOG_TAG }.map { it.message } },
            close = { dir.toFile().deleteRecursively() },
        )
    }
}
