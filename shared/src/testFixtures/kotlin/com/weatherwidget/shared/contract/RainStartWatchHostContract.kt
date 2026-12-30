package com.weatherwidget.shared.contract

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.notify.RainStartWatchDecision
import com.weatherwidget.shared.notify.RainStartWatchRunner
import com.weatherwidget.shared.notify.RainStartWatchState
import com.weatherwidget.shared.observations.RadarNowSample
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Two-platform contract suite for [RainStartWatchRunner.Host], run against both Android's Room +
 * SharedPreferences host and desktop's SQLite + JSON-file host.
 */
abstract class RainStartWatchHostContract {

    data class Harness(
        val host: RainStartWatchRunner.Host,
        val seedObservation: suspend (ObservationReading) -> Unit,
        val seedRadar: (RadarNowSample) -> Unit,
        val notifications: List<Pair<String, String>>,
        val readLogs: suspend () -> List<String>,
        val close: () -> Unit = {},
    )

    protected abstract fun open(nowMs: Long): Harness

    private val lat = 37.4166
    private val lon = -122.0889
    private val nowMs = 1_797_112_800_000L

    private fun stationReading(
        stationId: String,
        condition: String,
        rawMetar: String? = null,
        ageMin: Long = 5,
    ) = ObservationReading(
        stationId = stationId,
        stationName = "Moffett Field",
        timestamp = nowMs - ageMin * 60_000L,
        temperature = 58f,
        condition = condition,
        locationLat = lat,
        locationLon = lon,
        distanceKm = 3.8f,
        stationType = StationType.OFFICIAL,
        api = WeatherSource.NWS.id,
        rawMetar = rawMetar,
    )

    @Test
    fun `state round-trips and dry arm to station rain fires once then disarms`() = runBlocking {
        val h = open(nowMs)
        try {
            val runner = RainStartWatchRunner(h.host, nowMs = { nowMs })

            h.seedObservation(stationReading("KNUQ", "Mostly Cloudy", ageMin = 10))
            h.host.saveState(RainStartWatchState(armed = true))
            runner.primeOnArm(lat, lon)
            assertEquals(RainStartWatchState(armed = true, waitingForDry = false), h.host.loadState())

            // Blue radar trace must hold rather than false-alarm.
            h.seedRadar(RadarNowSample(lat, lon, nowMs - 60_000L, 73, 99, 161, 255, areaEcho = true))
            assertEquals(RainStartWatchDecision.Hold("radar_trace"), runner.check(lat, lon, "radar_watch"))
            assertTrue(h.notifications.isEmpty())

            // Official station light rain fires once and disarms.
            h.seedObservation(
                stationReading(
                    stationId = "KNUQ",
                    condition = "Light Rain",
                    rawMetar = "KNUQ 121856Z 31008KT 6SM -RA BKN015 13/12 A3000",
                    ageMin = 2,
                ),
            )
            val fired = runner.check(lat, lon, "obs_loop") as RainStartWatchDecision.Fire
            assertEquals("Rain starting", fired.title)
            assertEquals("Light rain at KNUQ", fired.body)
            assertEquals(listOf("Rain starting" to "Light rain at KNUQ"), h.notifications)
            assertEquals(RainStartWatchState.DISARMED, h.host.loadState())

            // Re-evaluating does not fire again.
            assertEquals(RainStartWatchDecision.Idle, runner.check(lat, lon, "obs_loop"))
            assertEquals(1, h.notifications.size)
            val logs = h.readLogs()
            assertTrue("expected baseline dry log in $logs", logs.any { it.startsWith("baseline dry") })
            assertTrue("expected fired log in $logs", logs.any { it.startsWith("fired level=LIGHT") })
        } finally {
            h.close()
        }
    }

    @Test
    fun `arming while green radar is falling waits for dry before firing on next rain`() = runBlocking {
        val h = open(nowMs)
        try {
            val runner = RainStartWatchRunner(h.host, nowMs = { nowMs })

            h.seedRadar(RadarNowSample(lat, lon, nowMs - 60_000L, 14, 214, 20, 255, areaEcho = true))
            h.host.saveState(RainStartWatchState(armed = true))
            runner.primeOnArm(lat, lon)
            assertEquals(RainStartWatchState(armed = true, waitingForDry = true), h.host.loadState())

            assertEquals(RainStartWatchDecision.Hold("already_raining"), runner.check(lat, lon, "radar_watch"))
            assertTrue(h.notifications.isEmpty())

            // Radar clears -> DrySeen clears waitingForDry while staying armed.
            h.seedRadar(RadarNowSample(lat, lon, nowMs - 30_000L, 0, 0, 0, 0, areaEcho = false))
            assertTrue(runner.check(lat, lon, "radar_watch") is RainStartWatchDecision.DrySeen)
            assertEquals(RainStartWatchState(armed = true, waitingForDry = false), h.host.loadState())

            // Next green echo fires once and disarms.
            h.seedRadar(RadarNowSample(lat, lon, nowMs - 5_000L, 14, 214, 20, 255, areaEcho = true))
            val fired = runner.check(lat, lon, "radar_watch") as RainStartWatchDecision.Fire
            assertEquals("Rain on radar", fired.body)
            assertEquals(1, h.notifications.size)
            assertFalse(h.host.loadState().armed)
        } finally {
            h.close()
        }
    }
}
