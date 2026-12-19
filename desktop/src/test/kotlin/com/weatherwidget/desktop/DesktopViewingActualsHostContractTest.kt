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
        val sharedRequests = mutableMapOf<String, Long>()
        lateinit var fixture: Fixture
        fun makeHost(sourceId: String) = DesktopViewingActualsHost(
            dao = dao,
            displaySource = sourceId,
            latitude = LAT,
            longitude = LON,
            power = PowerDetector.PowerState(isCharging, batteryLevel),
            requests = sharedRequests,
            nowMs = T0,
        ) {
            fixture.fetches += sourceId
        }
        fixture = object : Fixture(makeHost("NWS")) {
            override fun recordFeedFetch(feedId: String, atMs: Long) =
                dao.recordObservationFeedFetch(feedId, LAT, LON, atMs)

            override fun hostForSource(sourceId: String) = makeHost(sourceId)
        }
        return fixture
    }

    @After
    fun deleteFiles() = paths.forEach { it.toFile().deleteRecursively() }
}
