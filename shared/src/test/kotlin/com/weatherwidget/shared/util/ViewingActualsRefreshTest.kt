package com.weatherwidget.shared.util

import com.weatherwidget.test.category.ShortDuration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class ViewingActualsRefreshTest {
    private val minute = 60_000L
    private val now = 1_792_900_800_000L

    private class FakeHost(
        override val isCharging: Boolean = false,
        override val batteryLevel: Int = 50,
        val fetched: MutableMap<String, Long?>,
        val requested: MutableMap<String, Long> = mutableMapOf(),
        val feedForSource: (String) -> String = { it },
    ) : ViewingActualsRefresh.Host {
        val fetches = mutableListOf<String>()
        val logs = mutableListOf<Pair<String, String>>()

        override fun viewedSourceIds() = fetched.keys.toList()
        override fun feedIdFor(sourceId: String) = feedForSource(sourceId)
        override fun lastFetchMs(sourceId: String) = fetched[sourceId]
        override fun lastRequestMs(feedId: String) = requested[feedId]
        override fun markRequested(feedId: String, atMs: Long) { requested[feedId] = atMs }
        override suspend fun fetch(sourceId: String) { fetches += sourceId }
        override suspend fun log(tag: String, message: String) { logs += tag to message }
    }

    private fun run(host: FakeHost, at: Long = now) = runBlocking { ViewingActualsRefresh.run(host, "tap", at) }

    @Test
    fun `battery 36 to 69 percent refreshes viewed source once an hour`() {
        for (level in listOf(36, 50, 65, 69)) {
            val freshHost = FakeHost(batteryLevel = level, fetched = mutableMapOf("NWS" to now - 59 * minute))
            assertEquals("level=$level fresh", emptyList<String>(), run(freshHost))

            val staleHost = FakeHost(batteryLevel = level, fetched = mutableMapOf("NWS" to now - 60 * minute))
            assertEquals("level=$level stale", listOf("NWS"), run(staleHost))
            assertEquals(listOf("NWS"), staleHost.fetches)
            assertTrue("log mentions limitMin=60", staleHost.logs.single().second.contains("limitMin=60"))
        }
    }

    @Test
    fun `battery 35 percent or below never refreshes even when never fetched`() {
        for (level in listOf(0, 15, 35)) {
            val host = FakeHost(batteryLevel = level, fetched = mutableMapOf("NWS" to null))
            assertEquals("level=$level", emptyList<String>(), run(host))
            assertTrue(host.fetches.isEmpty())
            assertTrue(host.requested.isEmpty())
        }
    }

    @Test
    fun `battery 70 percent or higher uses 20 minute threshold`() {
        val fresh = FakeHost(batteryLevel = 70, fetched = mutableMapOf("NWS" to now - 19 * minute))
        assertEquals(emptyList<String>(), run(fresh))

        val stale = FakeHost(batteryLevel = 70, fetched = mutableMapOf("NWS" to now - 20 * minute))
        assertEquals(listOf("NWS"), run(stale))
        assertTrue(stale.logs.single().second.contains("limitMin=20"))
    }

    @Test
    fun `charging uses 10 minute threshold regardless of battery percent`() {
        val fresh = FakeHost(isCharging = true, batteryLevel = 10, fetched = mutableMapOf("NWS" to now - 9 * minute))
        assertEquals(emptyList<String>(), run(fresh))

        val stale = FakeHost(isCharging = true, batteryLevel = 10, fetched = mutableMapOf("NWS" to now - 10 * minute))
        assertEquals(listOf("NWS"), run(stale))
        assertTrue(stale.logs.single().second.contains("limitMin=10"))
    }

    @Test
    fun `failed request is held off for 15 minute retry cooldown`() {
        val host = FakeHost(batteryLevel = 50, fetched = mutableMapOf("NWS" to null))
        assertEquals(listOf("NWS"), run(host, now))
        assertEquals(emptyList<String>(), run(host, now + 14 * minute))
        assertEquals(listOf("NWS"), run(host, now + 15 * minute))
        assertEquals(listOf("NWS", "NWS"), host.fetches)
    }

    @Test
    fun `only stale viewed sources fetch`() {
        val host = FakeHost(
            batteryLevel = 50,
            fetched = linkedMapOf(
                "NWS" to now - 30 * minute,
                "TOMORROW_IO" to now - 65 * minute,
            ),
        )
        assertEquals(listOf("TOMORROW_IO"), run(host))
        assertEquals(listOf("TOMORROW_IO"), host.fetches)
    }

    @Test
    fun `display sources sharing an actuals feed share the 15-minute cooldown while distinct feeds stay independent`() {
        val sharedRequests = mutableMapOf<String, Long>()
        val feedOf: (String) -> String = { src ->
            when (src) {
                "TOMORROW_IO", "OPEN_WEATHER_MAP", "SILURIAN", "WEATHER_API" -> "NWS"
                else -> src
            }
        }
        val tap1 = FakeHost(isCharging = true, batteryLevel = 80, fetched = mutableMapOf("TOMORROW_IO" to null), requested = sharedRequests, feedForSource = feedOf)
        val tap2 = FakeHost(isCharging = true, batteryLevel = 80, fetched = mutableMapOf("OPEN_WEATHER_MAP" to null), requested = sharedRequests, feedForSource = feedOf)
        val tap3 = FakeHost(isCharging = true, batteryLevel = 80, fetched = mutableMapOf("WEATHER_API" to null), requested = sharedRequests, feedForSource = feedOf)
        val distinct = FakeHost(isCharging = true, batteryLevel = 80, fetched = mutableMapOf("OPEN_METEO" to null), requested = sharedRequests, feedForSource = feedOf)

        assertEquals(listOf("TOMORROW_IO"), run(tap1, now))
        assertEquals(emptyList<String>(), run(tap2, now + 1 * minute))
        assertEquals(emptyList<String>(), run(tap3, now + 2 * minute))
        assertEquals("distinct feed still fetches", listOf("OPEN_METEO"), run(distinct, now + 2 * minute))
        assertEquals(setOf("NWS", "OPEN_METEO"), sharedRequests.keys)
    }
}
