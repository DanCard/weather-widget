package com.weatherwidget.desktop

import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.remote.FetchOutcome
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.data.remote.NwsMetarTextApi
import com.weatherwidget.test.category.MediumDuration
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import org.junit.experimental.categories.Category

/**
 * Pins the recent-window observation path
 * (plans/260820-observation-loop-recent-window-not-latest-row.md): the current-temperature cycle
 * fetches a short window — not the ~500-row 7-day history the full forecast pull already refreshes,
 * and not a single latest row either, which discarded the readings of stations publishing faster
 * than the poll interval.
 */
@Category(MediumDuration::class)
class DesktopObservationRecentWindowTest {

    private val lat = 37.4220
    private val lon = -122.0841

    private fun station(id: String, name: String, type: StationType) =
        NwsApi.StationInfo(id, name, lat, lon, type)

    private fun freshObservation(stationId: String, minutesAgo: Long, tempC: Float = 20.0f) = NwsApi.Observation(
        timestamp = ZonedDateTime.now().minusMinutes(minutesAgo).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        temperatureCelsius = tempC,
        textDescription = "Clear",
        stationName = stationId,
    )

    private fun serviceWith(
        nwsApi: NwsApi,
        metarTextApi: NwsMetarTextApi = mockk(),
    ) = DesktopWeatherService(
        lat, lon, "NWS",
        injectedNwsApi = nwsApi,
        injectedNwsMetarTextApi = metarTextApi,
        injectedSynopticApi = mockk {
            coEvery { fetchSynopticObservations(any(), any(), any()) } returns FetchOutcome.NoData
        },
    )

    @Test
    fun `recentOnly keeps every reading in the window, not just the newest`() = runTest {
        val nws = mockk<NwsApi>()
        val metarText = mockk<NwsMetarTextApi>()
        val station = station("KSJC", "San Jose", StationType.OFFICIAL)
        val grid = NwsApi.GridPointInfo("MTR", 80, 80, "http://dummy/forecast", "http://dummy/stations")

        // A KSJC-shaped station: publishing every 5 minutes, so a 10-minute poll straddles several
        // readings. This is the exact shape that lost the 2026-08-20 10:30 observation.
        val window = listOf(
            freshObservation("KSJC", 20, 18.0f),
            freshObservation("KSJC", 15, 18.5f),
            freshObservation("KSJC", 10, 19.0f),
            freshObservation("KSJC", 5, 19.5f),
        )

        coEvery { nws.getGridPoint(any(), any()) } returns grid
        coEvery { nws.getObservationStations(any()) } returns listOf(station)
        // Newest-first batch from CDN-cached ?limit=20 covers the 90-min recent window in one call.
        coEvery { nws.getRecentObservationsResult(any(), any()) } returns
            FetchOutcome.Success(NwsApi.RecentObservations.of(window.reversed()))
        // Web leg (NWS METAR text, nearest stations): stub it to a definitive empty answer so
        // the web fallback neither contributes nor fails the cycle.
        coEvery { metarText.fetchLatest(any()) } returns FetchOutcome.NoData

        val result = serviceWith(nws, metarText).fetchObservationsOnly(recentOnly = true)
        coVerify(exactly = 0) { nws.getObservations(any(), any(), any()) }

        // All 4 window readings survive to the stored rows. The old latest-only path yielded just
        // one KSJC timestamp here, silently discarding the three older readings — that is the
        // dropped 2026-08-20 10:30 observation in miniature.
        //
        // Asserted on DISTINCT timestamps, not row count: the assembly emits `latest` alongside the
        // window, so the newest reading legitimately appears twice and the (stationId, timestamp)
        // primary key collapses it on write. Timestamps are what actually reach the DB.
        val ksjcTimestamps = result.rawObservations.filter { it.stationId == "KSJC" }.map { it.timestamp }
        assertEquals(4, ksjcTimestamps.distinct().size)
        assertEquals(setOf("KSJC"), result.rawObservations.map { it.stationId }.toSet())

        // Current temp still anchors on the newest reading, not an older one from the window.
        assertEquals((19.5f * 1.8f) + 32f, result.providerCurrentTemp!!, 0.01f)
    }

    @Test
    fun `recentOnly requests a short window, not the 7-day history`() = runTest {
        val nws = mockk<NwsApi>()
        val metarText = mockk<NwsMetarTextApi>()
        val station = station("KNUQ", "Moffett Field", StationType.OFFICIAL)
        val grid = NwsApi.GridPointInfo("MTR", 80, 80, "http://dummy/forecast", "http://dummy/stations")

        coEvery { nws.getGridPoint(any(), any()) } returns grid
        coEvery { nws.getObservationStations(any()) } returns listOf(station)
        // A full limit=20 batch covering only 20 min triggers the fallback windowed query, which
        // must still be bounded to RECENT_OBSERVATION_WINDOW_MINUTES (never the 7-day pull).
        val denseBatch = (1..NwsApi.RECENT_OBSERVATIONS_LIMIT).map { freshObservation("KNUQ", it.toLong()) }
        coEvery { nws.getRecentObservationsResult(any(), any()) } returns
            FetchOutcome.Success(NwsApi.RecentObservations.of(denseBatch))
        coEvery { metarText.fetchLatest(any()) } returns FetchOutcome.NoData

        val start = slot<String>()
        val end = slot<String>()
        coEvery { nws.getObservations(any(), capture(start), capture(end)) } returns
            listOf(freshObservation("KNUQ", 5))

        serviceWith(nws, metarText).fetchObservationsOnly(recentOnly = true)

        // Exactly one windowed call per station — the CPU win of 2befc157 was dropping the 7-day
        // pull, and that must not creep back in.
        coVerify(exactly = 1) { nws.getObservations(any(), any(), any()) }

        val spanMinutes = Duration.between(
            ZonedDateTime.parse(start.captured).toInstant(),
            ZonedDateTime.parse(end.captured).toInstant(),
        ).toMinutes()
        assertEquals(DesktopWeatherService.RECENT_OBSERVATION_WINDOW_MINUTES, spanMinutes)
        // Guard the intent, not just the constant: a 7-day window would be 10080 minutes.
        assertTrue("recent window must stay far below the 7-day pull", spanMinutes < 24 * 60)
    }

    @Test
    fun `recentOnly still contributes the latest reading when the window is empty`() = runTest {
        val nws = mockk<NwsApi>()
        val metarText = mockk<NwsMetarTextApi>()
        val station = station("KPAO", "Palo Alto", StationType.OFFICIAL)
        val grid = NwsApi.GridPointInfo("MTR", 80, 80, "http://dummy/forecast", "http://dummy/stations")

        coEvery { nws.getGridPoint(any(), any()) } returns grid
        coEvery { nws.getObservationStations(any()) } returns listOf(station)
        // A slow station (KPAO reports ~every 90+ min): its newest reading lies outside the 90-min
        // window, so the window is empty while the latest reading still feeds the current-temp blend.
        coEvery { nws.getRecentObservationsResult(any(), any()) } returns
            FetchOutcome.Success(NwsApi.RecentObservations.of(listOf(freshObservation("KPAO", 100, 21.0f))))
        coEvery { metarText.fetchLatest(any()) } returns FetchOutcome.NoData

        val result = serviceWith(nws, metarText).fetchObservationsOnly(recentOnly = true)

        assertEquals(setOf("KPAO"), result.rawObservations.map { it.stationId }.toSet())
        assertEquals((21.0f * 1.8f) + 32f, result.providerCurrentTemp!!, 0.01f)
    }

    @Test
    fun `full fetch still requests the multi-day history window`() = runTest {
        val nws = mockk<NwsApi>()
        val metarText = mockk<NwsMetarTextApi>()
        val station = station("KNUQ", "Moffett Field", StationType.OFFICIAL)
        val grid = NwsApi.GridPointInfo("MTR", 80, 80, "http://dummy/forecast", "http://dummy/stations")

        coEvery { nws.getGridPoint(any(), any()) } returns grid
        coEvery { nws.getObservationStations(any()) } returns listOf(station)
        coEvery { nws.getRecentObservationsResult(any(), any()) } returns
            FetchOutcome.Success(NwsApi.RecentObservations.of(listOf(freshObservation("KNUQ", 5))))
        coEvery { metarText.fetchLatest(any()) } returns FetchOutcome.NoData

        val start = slot<String>()
        val end = slot<String>()
        coEvery { nws.getObservations(any(), capture(start), capture(end)) } returns
            listOf(freshObservation("KNUQ", 60))

        serviceWith(nws, metarText).fetchObservationsOnly(recentOnly = false)

        coVerify(exactly = 1) { nws.getObservations(any(), any(), any()) }
        val spanDays = Duration.between(
            ZonedDateTime.parse(start.captured).toInstant(),
            ZonedDateTime.parse(end.captured).toInstant(),
        ).toDays()
        assertEquals(DesktopWeatherService.HISTORY_DAYS, spanDays)
    }
}
