package com.weatherwidget.shared.contract

import com.weatherwidget.shared.util.TapForecastRefreshRun
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What [TapForecastRefreshRun.Host] does on Android (`AndroidTapForecastRefresher`: the worker's
 * pipeline in-process, WorkManager retry, Room log) and desktop (`DesktopTapForecastHost`: a daemon
 * request, no retry, SQLite log). Were they to disagree, one platform would arm a second retry per tap,
 * report a failed fetch as done, or lose the `TAP_FORECAST_REFRESH` rows a stall is diagnosed from
 * (plans/261130-tap-forecast-refresh-survives-samsung-job-stop.md).
 */
abstract class TapForecastRefreshHostContract {
    protected abstract class Fixture(val host: TapForecastRefreshRun.Host) {
        /** The sources the platform's fetch path was asked for, forced, in order. */
        abstract fun fetchedSources(): List<String>

        /** Makes the platform's next fetch fail as a provider or transport failure would. */
        abstract fun failNextFetch()

        /** `tag|message` rows in the platform's app log. */
        abstract suspend fun logRows(): List<String>
    }

    /** A Host on fresh storage, at a site, with nothing queued. */
    protected abstract fun open(): Fixture

    @Test
    fun `arming a retry twice for one source never arms two`() {
        val fixture = open()
        val first = fixture.host.armFallback(SOURCE, "contract")
        val second = fixture.host.armFallback(SOURCE, "contract")

        assertTrue("first=$first", first.state == TapForecastRefreshRun.Fallback.State.ARMED || first.state == TapForecastRefreshRun.Fallback.State.NONE)
        assertNotEquals("second=$second", TapForecastRefreshRun.Fallback.State.ARMED, second.state)
    }

    @Test
    fun `a successful fetch asks the platform for that source and reports true`() = runBlocking<Unit> {
        val fixture = open()

        assertTrue(fixture.host.fetch(SOURCE, "contract"))
        assertEquals(listOf(SOURCE), fixture.fetchedSources())
    }

    @Test
    fun `a failed fetch never reports true`() = runBlocking<Unit> {
        val fixture = open()
        fixture.failNextFetch()

        val ok = try {
            fixture.host.fetch(SOURCE, "contract")
        } catch (e: Exception) {
            println("fetch threw ${e::class.simpleName}: ${e.message}")
            false
        }
        assertFalse(ok)
    }

    @Test
    fun `a log row lands in the platform's app log`() = runBlocking<Unit> {
        val fixture = open()
        fixture.host.log(TapForecastRefreshRun.TAG, "source=$SOURCE reason=contract phase=start fallback=none", "INFO")

        withTimeout(5_000) {
            while (fixture.logRows().none { it == "${TapForecastRefreshRun.TAG}|source=$SOURCE reason=contract phase=start fallback=none" }) delay(20)
        }
    }

    companion object {
        const val SOURCE = "NWS"
        const val LAT = 37.42
        const val LON = -122.08
    }
}
