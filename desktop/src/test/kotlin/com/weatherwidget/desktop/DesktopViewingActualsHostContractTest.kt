package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.shared.contract.ViewingActualsHostContract
import com.weatherwidget.test.category.ShortDuration
import org.junit.After
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.nio.file.Path

/** Desktop SQLite half of [ViewingActualsHostContract]; the prefs half is `PrefsViewingActualsHostContractTest` (`:app`). */
@Category(ShortDuration::class)
class DesktopViewingActualsHostContractTest : ViewingActualsHostContract() {
    private val paths = mutableListOf<Path>()

    override fun open(isCharging: Boolean, batteryLevel: Int): Fixture {
        val path = Files.createTempFile("weather_actuals_contract", ".db").also { paths.add(it) }
        val dao = DesktopWeatherDao(DesktopWeatherDatabase(path).apply { initialize() })
        lateinit var fixture: Fixture
        val host = DesktopViewingActualsHost(
            dao = dao,
            displaySource = "NWS",
            latitude = LAT,
            longitude = LON,
            power = PowerDetector.PowerState(isCharging, batteryLevel),
            requests = mutableMapOf(),
            nowMs = T0,
        ) {
            fixture.fetches += "NWS"
        }
        fixture = object : Fixture(host) {
            override fun recordFeedFetch(feedId: String, atMs: Long) =
                dao.recordObservationFeedFetch(feedId, LAT, LON, atMs)
        }
        return fixture
    }

    @After
    fun deleteFiles() = paths.forEach { it.toFile().deleteRecursively() }
}
