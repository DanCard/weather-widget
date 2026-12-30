package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopObservationEntity
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.notify.RainStartWatchDecision
import com.weatherwidget.shared.notify.RainStartWatchRunner
import com.weatherwidget.shared.notify.RainStartWatchState
import com.weatherwidget.shared.observations.RadarNowSample
import com.weatherwidget.test.category.ShortDuration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

@Category(ShortDuration::class)
class RainStartWatchStoreTest {

    private fun tempStore(): Pair<RainStartWatchStore, Path> {
        val dir = Files.createTempDirectory("rain-start-watch")
        val path = dir.resolve(RainStartWatchStore.FILE_NAME)
        return RainStartWatchStore(path = path) to path
    }

    @Test
    fun `missing and corrupt files read as disarmed`() {
        val (store, path) = tempStore()
        assertEquals(RainStartWatchState.DISARMED, store.load())
        assertFalse(store.isArmed())

        path.writeText("{ broken json")
        assertEquals(RainStartWatchState.DISARMED, store.load())
    }

    @Test
    fun `state round-trips and setArmed resets waitingForDry`() {
        val (store, _) = tempStore()
        store.save(RainStartWatchState(armed = true, waitingForDry = true))
        assertEquals(RainStartWatchState(armed = true, waitingForDry = true), store.load())

        store.setArmed(true)
        assertEquals(RainStartWatchState(armed = true, waitingForDry = false), store.load())

        store.setArmed(false)
        assertEquals(RainStartWatchState.DISARMED, store.load())
    }

    /**
     * Real-SQLite + real-file-store integration test: arms dry, verifies blue trace holds, then
     * verifies a real station rain row inserted into SQLite fires once, logs RAIN_START_WATCH,
     * disarms the JSON file, and does not re-fire.
     */
    @Test
    fun `integration dry arm to SQLite station rain fires once and disarms`() = runBlocking {
        val dir = Files.createTempDirectory("rain-start-integration")
        val db = DesktopWeatherDatabase(dir.resolve("weather.db")).apply { initialize() }
        val dao = DesktopWeatherDao(db)
        val store = RainStartWatchStore(dir.resolve(RainStartWatchStore.FILE_NAME))
        val bannerStore = RainStartBannerStore(dir.resolve(RainStartBannerStore.FILE_NAME))
        val radarStore = FileRadarNowStore(dir.resolve("radar-now.txt").toFile())
        val notifications = mutableListOf<Pair<String, String>>()
        var bannerSavedCalls = 0

        val lat = 37.4166
        val lon = -122.0889
        val nowMs = 1_797_112_800_000L

        val runner = RainStartWatchRunner(
            host = DesktopRainStartWatchHost(
                store = store,
                weatherDao = dao,
                displaySourceId = WeatherSource.NWS.id,
                radarStore = radarStore,
                bannerStore = bannerStore,
                onBannerSaved = { bannerSavedCalls++ },
                notify = { title, body ->
                    notifications += title to body
                    "notify=test sound=none"
                },
            ),
            nowMs = { nowMs },
        )

        dao.upsertObservations(
            listOf(
                DesktopObservationEntity(
                    stationId = "KNUQ",
                    stationName = "Moffett Field",
                    timestamp = nowMs - 10 * 60_000L,
                    temperature = 58f,
                    condition = "Mostly Cloudy",
                    locationLat = lat,
                    locationLon = lon,
                    distanceKm = 3.8f,
                    stationType = StationType.OFFICIAL,
                    fetchedAt = nowMs,
                    api = WeatherSource.NWS.id,
                ),
            ),
        )
        store.setArmed(true)
        runner.primeOnArm(lat, lon)
        assertEquals(RainStartWatchState(armed = true, waitingForDry = false), store.load())

        // Weak blue radar trace must not trigger a false alarm.
        radarStore.write(RadarNowSample(lat, lon, nowMs - 60_000L, 73, 99, 161, 255, areaEcho = true))
        assertEquals(RainStartWatchDecision.Hold("radar_trace"), runner.check(lat, lon, "radar_watch"))
        assertTrue(notifications.isEmpty())

        // Station begins reporting light rain -> fires once and disarms.
        dao.upsertObservations(
            listOf(
                DesktopObservationEntity(
                    stationId = "KNUQ",
                    stationName = "Moffett Field",
                    timestamp = nowMs - 2 * 60_000L,
                    temperature = 56f,
                    condition = "Light Rain",
                    rawMetar = "KNUQ 121856Z 31008KT 6SM -RA BKN015 13/12 A3000",
                    locationLat = lat,
                    locationLon = lon,
                    distanceKm = 3.8f,
                    stationType = StationType.OFFICIAL,
                    fetchedAt = nowMs,
                    api = WeatherSource.NWS.id,
                ),
            ),
        )
        val fired = runner.check(lat, lon, "obs_loop") as RainStartWatchDecision.Fire
        assertEquals("Rain starting", fired.title)
        assertEquals("Light rain at KNUQ", fired.body)
        assertEquals(listOf("Rain starting" to "Light rain at KNUQ"), notifications)
        assertFalse("store must be disarmed after firing", store.isArmed())
        assertEquals(1, bannerSavedCalls)
        val banner = bannerStore.load()
        assertEquals("Rain starting", banner?.title)
        assertEquals("Light rain at KNUQ", banner?.body)
        assertEquals("KNUQ (3.8 km): -RA · Radar: trace (1 drop)", banner?.details)
        assertEquals(nowMs, banner?.detectedAtMs)
        bannerStore.clear()
        assertEquals(null, bannerStore.load())

        // Second check is Idle and posts nothing more.
        assertEquals(RainStartWatchDecision.Idle, runner.check(lat, lon, "obs_loop"))
        assertEquals(1, notifications.size)
        val logs = dao.getRecentLogs(20).filter { it.tag == RainStartWatchRunner.LOG_TAG }
        println("desktop rain-start logs: ${logs.map { it.message }}")
        assertTrue(logs.any { it.message.startsWith("baseline dry") })
        assertTrue(logs.any { it.message.contains("fired level=LIGHT") })
    }

    @Test
    fun `integration arm while already raining waits for dry radar then fires on next shower`() = runBlocking {
        val dir = Files.createTempDirectory("rain-start-already-wet")
        val db = DesktopWeatherDatabase(dir.resolve("weather.db")).apply { initialize() }
        val dao = DesktopWeatherDao(db)
        val store = RainStartWatchStore(dir.resolve(RainStartWatchStore.FILE_NAME))
        val bannerStore = RainStartBannerStore(dir.resolve(RainStartBannerStore.FILE_NAME))
        val radarStore = FileRadarNowStore(dir.resolve("radar-now.txt").toFile())
        val notifications = mutableListOf<Pair<String, String>>()
        var bannerSavedCalls = 0

        val lat = 37.4166
        val lon = -122.0889
        val nowMs = 1_797_112_800_000L

        val runner = RainStartWatchRunner(
            host = DesktopRainStartWatchHost(
                store = store,
                weatherDao = dao,
                displaySourceId = WeatherSource.NWS.id,
                radarStore = radarStore,
                bannerStore = bannerStore,
                onBannerSaved = { bannerSavedCalls++ },
                notify = { title, body ->
                    notifications += title to body
                    "notify=test sound=none"
                },
            ),
            nowMs = { nowMs },
        )

        // Green radar already over site when user arms.
        radarStore.write(RadarNowSample(lat, lon, nowMs - 60_000L, 14, 214, 20, 255, areaEcho = true))
        store.setArmed(true)
        runner.primeOnArm(lat, lon)
        assertEquals(RainStartWatchState(armed = true, waitingForDry = true), store.load())

        assertEquals(RainStartWatchDecision.Hold("already_raining"), runner.check(lat, lon, "radar_watch"))
        assertTrue(notifications.isEmpty())

        // Radar clears -> waitingForDry clears.
        radarStore.write(RadarNowSample(lat, lon, nowMs - 30_000L, 0, 0, 0, 0, areaEcho = false))
        assertTrue(runner.check(lat, lon, "radar_watch") is RainStartWatchDecision.DrySeen)
        assertEquals(RainStartWatchState(armed = true, waitingForDry = false), store.load())

        // New green radar echo arrives -> fires once!
        radarStore.write(RadarNowSample(lat, lon, nowMs - 5_000L, 14, 214, 20, 255, areaEcho = true))
        val fired = runner.check(lat, lon, "radar_watch") as RainStartWatchDecision.Fire
        assertEquals("Rain on radar", fired.body)
        assertEquals(1, notifications.size)
        assertFalse(store.isArmed())
    }
}
