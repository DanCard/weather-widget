package com.weatherwidget.shared.notify

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.actuals.TomorrowIoActuals
import com.weatherwidget.shared.observations.RadarNowSample
import com.weatherwidget.shared.observations.RainNow
import com.weatherwidget.test.category.ShortDuration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class RainStartWatchTest {

    private val nowMs = 1_797_112_800_000L
    private val lat = 37.4166
    private val lon = -122.0889

    private fun stationReading(
        stationId: String = "knuq",
        condition: String = "Clear",
        rawMetar: String? = null,
        precipAmountMm: Float? = null,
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
        precipAmountMm = precipAmountMm,
        rawMetar = rawMetar,
    )

    private fun tomorrowReading(condition: String, ageMin: Long = 5) = ObservationReading(
        stationId = TomorrowIoActuals.FIVE_MINUTE_HISTORY_STATION_ID,
        stationName = "Tomorrow.io",
        timestamp = nowMs - ageMin * 60_000L,
        temperature = 58f,
        condition = condition,
        locationLat = lat,
        locationLon = lon,
        distanceKm = 0f,
        stationType = StationType.UNKNOWN,
        api = WeatherSource.TOMORROW_IO.id,
    )

    private fun radar(r: Int, g: Int, b: Int, a: Int = 255) =
        RadarNowSample(lat, lon, nowMs - 60_000L, r, g, b, a, areaEcho = a > 0)

    private val blueRadar get() = radar(73, 99, 161) // RADAR_TRACE
    private val greenRadar get() = radar(14, 214, 20) // RAINING
    private val redRadar get() = radar(235, 30, 20) // HEAVY

    private fun verdict(
        readings: List<ObservationReading> = emptyList(),
        radarSample: RadarNowSample? = null,
        displaySourceId: String = WeatherSource.NWS.id,
    ) = RainNow.resolve(readings, radarSample, displaySourceId, nowMs)

    @Test
    fun `disarmed returns Idle even when raining`() {
        val v = verdict(readings = listOf(stationReading(rawMetar = "KNUQ 121856Z 31008KT 6SM RA BKN015 14/12 A3000")))
        assertEquals(RainStartWatchDecision.Idle, RainStartWatch.evaluate(RainStartWatchState.DISARMED, v))
    }

    @Test
    fun `armed and dry holds with dry reason`() {
        val v = verdict(readings = listOf(stationReading(condition = "Mostly Cloudy")))
        assertEquals(
            RainStartWatchDecision.Hold("dry"),
            RainStartWatch.evaluate(RainStartWatchState(armed = true), v),
        )
    }

    @Test
    fun `blue radar trace alone does not fire`() {
        val v = verdict(readings = listOf(stationReading(condition = "Overcast")), radarSample = blueRadar)
        assertEquals(RainNow.Level.RADAR_TRACE, v.level)
        assertEquals(
            RainStartWatchDecision.Hold("radar_trace"),
            RainStartWatch.evaluate(RainStartWatchState(armed = true), v),
        )
    }

    @Test
    fun `station light rain fires with uppercased callsign and disarms`() {
        val v = verdict(
            readings = listOf(stationReading(stationId = "knuq", rawMetar = "KNUQ 121856Z 31008KT 6SM -RA BKN015 14/12 A3000")),
        )
        val decision = RainStartWatch.evaluate(RainStartWatchState(armed = true), v) as RainStartWatchDecision.Fire
        assertEquals("Rain starting", decision.title)
        assertEquals("Light rain at KNUQ", decision.body)
        assertEquals(RainNow.Level.LIGHT, decision.level)
        assertEquals("KNUQ (3.8 km): -RA", decision.details)
        assertEquals(RainStartWatchState.DISARMED, decision.state)
        // Re-evaluating the disarmed state proves one-shot behavior.
        assertEquals(RainStartWatchDecision.Idle, RainStartWatch.evaluate(decision.state, v))
    }

    @Test
    fun `formatDetails includes triggering source first plus context inputs`() {
        val stationWithClearRadar = verdict(
            readings = listOf(stationReading(stationId = "knuq", rawMetar = "KNUQ 121856Z 31008KT 6SM -RA BKN015 14/12 A3000")),
            radarSample = radar(255, 255, 255, 0),
        )
        assertEquals("KNUQ (3.8 km): -RA · Radar: clear", RainStartWatch.formatDetails(stationWithClearRadar))

        val radarWithDryStation = verdict(
            readings = listOf(stationReading(stationId = "knuq", condition = "Overcast")),
            radarSample = greenRadar,
        )
        assertEquals("Radar: raining (6 drops) · KNUQ (3.8 km): dry", RainStartWatch.formatDetails(radarWithDryStation))

        val bothWet = verdict(
            readings = listOf(stationReading(stationId = "ksjc", rawMetar = "KSJC 121856Z 31008KT 4SM RA OVC010 14/12 A2998")),
            radarSample = greenRadar,
        )
        assertEquals("KSJC (3.8 km): RA · Radar: raining (6 drops)", RainStartWatch.formatDetails(bothWet))

        val tomorrow = verdict(
            readings = listOf(tomorrowReading("Rain")),
            displaySourceId = WeatherSource.TOMORROW_IO.id,
        )
        assertEquals("Tomorrow.io: Rain", RainStartWatch.formatDetails(tomorrow))
    }

    /**
     * Regression (Fold 7, 2026-12-30 12:55): KNUQ reported sunny/partly cloudy (`FEW025`, `wx=none`)
     * with a lone `P0001` (0.01 in past-hour tipping-bucket tip) and clear radar. `RainNow` still
     * shows the subtle 3-drop header icon, but "Rain starting" must NOT fire on a past-hour gauge
     * tip without actively falling weather or radar.
     */
    @Test
    fun `station past-hour gauge amount without falling weather does not fire`() {
        val v = verdict(
            readings = listOf(
                stationReading(
                    stationId = "KNUQ",
                    condition = "broken",
                    rawMetar = "KNUQ 302055Z AUTO 23009G18KT 10SM FEW025 FEW033 BKN042 14/10 A2972 RMK AO2 LTG DSNT N P0001",
                    precipAmountMm = 0.254f,
                ),
            ),
        )
        assertEquals(RainNow.Level.LIGHT, v.level)
        assertEquals(
            RainStartWatchDecision.Hold("station_hourly_amount_only"),
            RainStartWatch.evaluate(RainStartWatchState(armed = true), v),
        )
        val primed = RainStartWatch.primeOnArm(RainStartWatchState(armed = true), v)!!
        assertFalse("past-hour gauge-only report must not mark watch as already_raining", primed.alreadyRaining)
        assertFalse(primed.state.waitingForDry)

        // When green radar arrives beside that same gauge-only station row, radar triggers & gets credit.
        val withRadar = verdict(
            readings = listOf(
                stationReading(
                    stationId = "KNUQ",
                    condition = "broken",
                    rawMetar = "KNUQ 302055Z AUTO 23009G18KT 10SM FEW025 FEW033 BKN042 14/10 A2972 RMK AO2 P0001",
                    precipAmountMm = 0.254f,
                ),
            ),
            radarSample = greenRadar,
        )
        val fired = RainStartWatch.evaluate(RainStartWatchState(armed = true), withRadar) as RainStartWatchDecision.Fire
        assertEquals("Rain on radar", fired.body)
    }

    @Test
    fun `green and red radar fire with radar attribution`() {
        val greenDecision = RainStartWatch.evaluate(
            RainStartWatchState(armed = true),
            verdict(radarSample = greenRadar),
        ) as RainStartWatchDecision.Fire
        assertEquals("Rain on radar", greenDecision.body)
        assertEquals(RainNow.Level.RAINING, greenDecision.level)

        val redDecision = RainStartWatch.evaluate(
            RainStartWatchState(armed = true),
            verdict(radarSample = redRadar),
        ) as RainStartWatchDecision.Fire
        assertEquals("Heavy rain on radar", redDecision.body)
        assertEquals(RainNow.Level.HEAVY, redDecision.level)
    }

    @Test
    fun `tomorrow io 5-minute rain fires when Tomorrow io is displayed`() {
        val v = verdict(
            readings = listOf(tomorrowReading("Rain")),
            displaySourceId = WeatherSource.TOMORROW_IO.id,
        )
        val decision = RainStartWatch.evaluate(RainStartWatchState(armed = true), v) as RainStartWatchDecision.Fire
        assertEquals("Rain (Tomorrow.io)", decision.body)
        assertEquals(RainNow.Level.RAINING, decision.level)
    }

    @Test
    fun `station preferred on tie with radar while heavier radar wins attribution`() {
        val tie = verdict(
            readings = listOf(stationReading(stationId = "KSJC", rawMetar = "KSJC 121856Z 31008KT 4SM RA OVC010 14/12 A2998")),
            radarSample = greenRadar,
        )
        val tieFire = RainStartWatch.evaluate(RainStartWatchState(armed = true), tie) as RainStartWatchDecision.Fire
        assertEquals("Rain at KSJC", tieFire.body)

        val radarStronger = verdict(
            readings = listOf(stationReading(stationId = "KSJC", rawMetar = "KSJC 121856Z 31008KT 6SM -RA OVC010 14/12 A2998")),
            radarSample = redRadar,
        )
        val radarFire = RainStartWatch.evaluate(RainStartWatchState(armed = true), radarStronger) as RainStartWatchDecision.Fire
        assertEquals("Heavy rain on radar", radarFire.body)
    }

    @Test
    fun `arming while already raining sets waitingForDry and waits for a dry reading before firing`() {
        val wet1 = verdict(radarSample = greenRadar)
        val primed = RainStartWatch.primeOnArm(RainStartWatchState(armed = true), wet1)!!
        assertTrue(primed.alreadyRaining)
        assertTrue(primed.state.waitingForDry)

        // Still raining: hold, do not fire for the ongoing shower.
        assertEquals(
            RainStartWatchDecision.Hold("already_raining"),
            RainStartWatch.evaluate(primed.state, wet1),
        )

        // Blue trace counts as dry enough to clear waitingForDry.
        val drySeen = RainStartWatch.evaluate(primed.state, verdict(radarSample = blueRadar)) as RainStartWatchDecision.DrySeen
        assertTrue(drySeen.state.armed)
        assertFalse(drySeen.state.waitingForDry)

        // Next real rain starts -> fires!
        val fired = RainStartWatch.evaluate(drySeen.state, wet1) as RainStartWatchDecision.Fire
        assertEquals("Rain on radar", fired.body)
        assertFalse(fired.state.armed)
    }

    @Test
    fun `primeOnArm returns null when disarmed and waitingForDry false when dry or trace`() {
        assertNull(RainStartWatch.primeOnArm(RainStartWatchState.DISARMED, verdict(radarSample = greenRadar)))

        val dryPrime = RainStartWatch.primeOnArm(RainStartWatchState(armed = true), verdict())!!
        assertFalse(dryPrime.alreadyRaining)
        assertFalse(dryPrime.state.waitingForDry)

        val tracePrime = RainStartWatch.primeOnArm(RainStartWatchState(armed = true), verdict(radarSample = blueRadar))!!
        assertFalse(tracePrime.alreadyRaining)
        assertFalse(tracePrime.state.waitingForDry)
    }

    @Test
    fun `runner skips verdict lookup when disarmed and disarms before notify even if notify throws`() = runBlocking {
        var storedState = RainStartWatchState.DISARMED
        var verdictCalls = 0
        var stateWhenNotified: RainStartWatchState? = null
        val logs = mutableListOf<String>()

        val runner = RainStartWatchRunner(
            host = object : RainStartWatchRunner.Host {
                override fun loadState() = storedState
                override fun saveState(state: RainStartWatchState) { storedState = state }
                override suspend fun resolveRainVerdict(lat: Double, lon: Double, nowMs: Long): RainNow.Verdict {
                    verdictCalls++
                    return verdict(radarSample = greenRadar)
                }
                override fun notifyUser(title: String, body: String): String {
                    stateWhenNotified = storedState
                    throw IllegalStateException("notify-send missing")
                }
                override suspend fun log(tag: String, message: String, level: String) {
                    logs += "$tag $level $message"
                }
            },
            nowMs = { nowMs },
        )

        assertEquals(RainStartWatchDecision.Idle, runner.check(lat, lon, "obs_loop"))
        assertEquals(0, verdictCalls)

        storedState = RainStartWatchState(armed = true)
        val decision = runner.check(lat, lon, "radar_watch")
        assertTrue(decision is RainStartWatchDecision.Fire)
        assertEquals("state must be disarmed BEFORE notifyUser is invoked", RainStartWatchState.DISARMED, stateWhenNotified)
        assertFalse("watch stays disarmed even when notifyUser throws", storedState.armed)
        assertTrue(logs.any { it.contains("RAIN_START_WATCH INFO fired") && it.contains("error=notify-send missing") })
    }
}
