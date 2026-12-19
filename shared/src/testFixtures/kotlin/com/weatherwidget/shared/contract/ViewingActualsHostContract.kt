package com.weatherwidget.shared.contract

import com.weatherwidget.shared.util.ViewingActualsRefresh
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * What [ViewingActualsRefresh.Host] reads on Android's prefs Host and the desktop SQLite Host:
 * nothing at first, a recorded feed fetch at this site holds the viewed source fresh for the
 * battery-tier limit (charging 10 min, battery ≥ 70 % 20 min, battery 36–69 % 60 min, ≤ 35 % none),
 * and a request timestamp enforces the 15-minute retry cooldown.
 */
abstract class ViewingActualsHostContract {
    protected abstract class Fixture(val host: ViewingActualsRefresh.Host) {
        val fetches = mutableListOf<String>()

        /** Records a successful observation fetch for [feedId] at ([LAT], [LON]) as the platform does. */
        abstract fun recordFeedFetch(feedId: String, atMs: Long)

        /** Another Host on the same storage/cooldown map viewing [sourceId] at ([LAT], [LON]). */
        abstract fun hostForSource(sourceId: String): ViewingActualsRefresh.Host
    }

    /** A Host on fresh storage showing one source (NWS) at ([LAT], [LON]) for the given power state. */
    protected abstract fun open(isCharging: Boolean = false, batteryLevel: Int = 50): Fixture

    private val Fixture.source get() = host.viewedSourceIds().single()

    @Test
    fun `a source never fetched or requested reads null`() {
        val fixture = open()
        assertNull(fixture.host.lastFetchMs(fixture.source))
        assertNull(fixture.host.lastRequestMs(fixture.source))
    }

    @Test
    fun `a request reads back`() {
        val fixture = open()
        fixture.host.markRequested(fixture.source, T0)
        assertEquals(T0, fixture.host.lastRequestMs(fixture.source))
    }

    @Test
    fun `at 50 percent battery a recorded fetch holds fresh for an hour, then refreshes once`() = runBlocking {
        val fixture = open(isCharging = false, batteryLevel = 50)
        val fetchedAt = T0
        fixture.recordFeedFetch(fixture.source, fetchedAt)

        assertEquals(emptyList<String>(), ViewingActualsRefresh.run(fixture.host, "contract", fetchedAt + 59 * MINUTE))
        assertEquals(emptyList<String>(), fixture.fetches)

        assertEquals(listOf(fixture.source), ViewingActualsRefresh.run(fixture.host, "contract", fetchedAt + 60 * MINUTE))
        assertEquals(listOf(fixture.source), fixture.fetches)

        // Cooldown prevents a second retry immediately after a request.
        assertEquals(emptyList<String>(), ViewingActualsRefresh.run(fixture.host, "contract", fetchedAt + 65 * MINUTE))
        assertEquals(listOf(fixture.source), fixture.fetches)
    }

    @Test
    fun `at 35 percent battery nothing fetches even when never fetched`() = runBlocking {
        val fixture = open(isCharging = false, batteryLevel = 35)
        assertEquals(emptyList<String>(), ViewingActualsRefresh.run(fixture.host, "contract", T0))
        assertEquals(emptyList<String>(), fixture.fetches)
    }

    @Test
    fun `at 80 percent battery the limit is 20 minutes`() = runBlocking {
        val fixture = open(isCharging = false, batteryLevel = 80)
        fixture.recordFeedFetch(fixture.source, T0)

        assertEquals(emptyList<String>(), ViewingActualsRefresh.run(fixture.host, "contract", T0 + 19 * MINUTE))
        assertEquals(listOf(fixture.source), ViewingActualsRefresh.run(fixture.host, "contract", T0 + 20 * MINUTE))
    }

    @Test
    fun `on a charger the limit is 10 minutes`() = runBlocking {
        val fixture = open(isCharging = true, batteryLevel = 20)
        fixture.recordFeedFetch(fixture.source, T0)

        assertEquals(emptyList<String>(), ViewingActualsRefresh.run(fixture.host, "contract", T0 + 9 * MINUTE))
        assertEquals(listOf(fixture.source), ViewingActualsRefresh.run(fixture.host, "contract", T0 + 10 * MINUTE))
    }

    @Test
    fun `two display sources borrowing the same actuals feed share the 15-minute request cooldown`() = runBlocking {
        val fixture = open(isCharging = true, batteryLevel = 80)
        val silurian = fixture.hostForSource("SILURIAN")
        val google = fixture.hostForSource("GOOGLE_WEATHER")
        assertEquals("NWS", silurian.feedIdFor("SILURIAN"))
        assertEquals("NWS", google.feedIdFor("GOOGLE_WEATHER"))

        assertEquals(listOf("SILURIAN"), ViewingActualsRefresh.run(silurian, "contract", T0))
        assertEquals(emptyList<String>(), ViewingActualsRefresh.run(google, "contract", T0 + 1 * MINUTE))
        assertEquals(listOf("SILURIAN"), fixture.fetches)
    }

    companion object {
        const val MINUTE = 60_000L
        const val T0 = 1_792_900_800_000L
        const val LAT = 37.42
        const val LON = -122.08
    }
}
