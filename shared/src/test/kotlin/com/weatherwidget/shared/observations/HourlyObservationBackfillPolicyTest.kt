package com.weatherwidget.shared.observations

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.ShortDuration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime
import java.time.ZoneId

@Category(ShortDuration::class)
class HourlyObservationBackfillPolicyTest {

    private val zone = ZoneId.of("America/Los_Angeles")
    private val lat = 37.4166014
    private val lon = -122.0888722

    private fun ms(dt: LocalDateTime): Long = dt.atZone(zone).toInstant().toEpochMilli()

    private fun obs(
        stationId: String,
        dt: LocalDateTime,
        temp: Float,
        type: StationType = StationType.OFFICIAL,
        cloudLow: Int? = 0,
    ) = ObservationReading(
        stationId = stationId,
        stationName = stationId,
        timestamp = ms(dt),
        temperature = temp,
        condition = "Clear",
        locationLat = lat,
        locationLon = lon,
        distanceKm = if (type == StationType.OFFICIAL) 3.8f else 2.2f,
        stationType = type,
        fetchedAt = ms(dt),
        api = WeatherSource.NWS.id,
        cloudCoverLow = cloudLow,
    )

    @Test
    fun `dense personal and RAWS stations do not hide an official-station overnight gap`() {
        val now = LocalDateTime.of(2026, 12, 20, 3, 25)
        val start = now.minusHours(12)
        // AW020 (PERSONAL) reports every 20m continuously across the entire window.
        val personalRows = generateSequence(start) { it.plusMinutes(20) }
            .takeWhile { !it.isAfter(now.minusMinutes(10)) }
            .map { obs("AW020", it, 42.0f, StationType.PERSONAL, cloudLow = null) }
            .toList()
        // KNUQ (OFFICIAL) stops at 21:55 and resumes at 02:15 (260 min hole).
        val officialBefore = generateSequence(start) { it.plusMinutes(20) }
            .takeWhile { !it.isAfter(LocalDateTime.of(2026, 12, 19, 21, 55)) }
            .map { obs("KNUQ", it, 48.0f, StationType.OFFICIAL) }
            .toList()
        val officialAfter = listOf(
            obs("KNUQ", LocalDateTime.of(2026, 12, 20, 2, 15), 44.6f, StationType.OFFICIAL),
            obs("KNUQ", LocalDateTime.of(2026, 12, 20, 2, 35), 44.6f, StationType.OFFICIAL),
            obs("KNUQ", LocalDateTime.of(2026, 12, 20, 2, 55), 44.6f, StationType.OFFICIAL),
            obs("KNUQ", LocalDateTime.of(2026, 12, 20, 3, 15), 44.6f, StationType.OFFICIAL),
        )

        val decision = HourlyObservationBackfillPolicy.evaluateNeed(
            displaySource = WeatherSource.NWS,
            graphStart = start,
            graphEnd = now,
            observations = personalRows + officialBefore + officialAfter,
            now = now,
            zone = zone,
        )

        assertTrue("expected official-station gap to trigger repair, got ${decision.reason}", decision.shouldRequest)
        assertTrue("expected official_gap_min reason, got ${decision.reason}", decision.reason.startsWith("official_gap_min="))
        // Gap started at 21:55 (330 min before 03:25) -> ceil(330/60) + 2 = 8h lookback (not 72h).
        assertEquals(8L, HourlyBackfillWindow.lookbackHours(decision))
    }

    @Test
    fun `dense personal rows do not hide an uncovered start of today for official stations`() {
        val now = LocalDateTime.of(2026, 12, 20, 3, 25)
        val start = LocalDateTime.of(2026, 12, 20, 0, 0)
        val personalRows = generateSequence(start.plusMinutes(5)) { it.plusMinutes(15) }
            .takeWhile { !it.isAfter(now.minusMinutes(10)) }
            .map { obs("AW020", it, 42.0f, StationType.PERSONAL, cloudLow = null) }
            .toList()
        val officialRows = listOf(
            obs("KNUQ", LocalDateTime.of(2026, 12, 20, 2, 15), 44.6f, StationType.OFFICIAL),
            obs("KNUQ", LocalDateTime.of(2026, 12, 20, 2, 35), 44.6f, StationType.OFFICIAL),
            obs("KNUQ", LocalDateTime.of(2026, 12, 20, 2, 55), 44.6f, StationType.OFFICIAL),
            obs("KNUQ", LocalDateTime.of(2026, 12, 20, 3, 15), 44.6f, StationType.OFFICIAL),
        )

        val decision = HourlyObservationBackfillPolicy.evaluateNeed(
            displaySource = WeatherSource.NWS,
            graphStart = start,
            graphEnd = now,
            observations = personalRows + officialRows,
            now = now,
            zone = zone,
        )

        assertTrue("expected official day start uncovered, got ${decision.reason}", decision.shouldRequest)
        assertTrue(
            "expected official_day_start_uncovered, got ${decision.reason}",
            decision.reason.startsWith("official_day_start_uncovered"),
        )
        // Today started 205 min before 03:25 -> ceil(205/60) + 2 = 6h.
        assertEquals(6L, HourlyBackfillWindow.lookbackHours(decision))
    }

    @Test
    fun `official latest gap fires when official stations go quiet for over 75m while PWS continues`() {
        val now = LocalDateTime.of(2026, 12, 20, 3, 25)
        val start = LocalDateTime.of(2026, 12, 20, 0, 0)
        val personalRows = generateSequence(start.plusMinutes(5)) { it.plusMinutes(15) }
            .takeWhile { !it.isAfter(now.minusMinutes(5)) }
            .map { obs("AW020", it, 42.0f, StationType.PERSONAL, cloudLow = null) }
            .toList()
        val officialRows = generateSequence(start.plusMinutes(15)) { it.plusMinutes(20) }
            .takeWhile { !it.isAfter(LocalDateTime.of(2026, 12, 20, 1, 55)) }
            .map { obs("KNUQ", it, 44.6f, StationType.OFFICIAL) }
            .toList()

        val decision = HourlyObservationBackfillPolicy.evaluateNeed(
            displaySource = WeatherSource.NWS,
            graphStart = start,
            graphEnd = now,
            observations = personalRows + officialRows,
            now = now,
            zone = zone,
        )

        assertTrue(decision.reason, decision.shouldRequest)
        assertEquals("official_latest_gap_min=90", decision.reason)
        assertEquals(4L, HourlyBackfillWindow.lookbackHours(decision))
    }

    @Test
    fun `personal-only site without official stations does not fire official-gap triggers`() {
        val now = LocalDateTime.of(2026, 12, 20, 3, 25)
        val start = LocalDateTime.of(2026, 12, 20, 0, 0)
        val personalRows = generateSequence(start.plusMinutes(5)) { it.plusMinutes(20) }
            .takeWhile { !it.isAfter(now.minusMinutes(5)) }
            .map { obs("AW020", it, 42.0f, StationType.PERSONAL, cloudLow = null) }
            .toList()

        val decision = HourlyObservationBackfillPolicy.evaluateNeed(
            displaySource = WeatherSource.NWS,
            graphStart = start,
            graphEnd = now,
            observations = personalRows,
            now = now,
            zone = zone,
        )

        assertFalse("personal-only site should be healthy, got ${decision.reason}", decision.shouldRequest)
    }

    @Test
    fun `wider multi-day snapshot ignores gaps older than graphStart`() {
        val now = LocalDateTime.of(2026, 12, 20, 3, 25)
        val graphStart = now.minusHours(72)
        // Old gap 5 days ago (outside 72h window) + healthy last 72h.
        val oldRows = listOf(
            obs("KNUQ", now.minusHours(130), 50.0f),
            obs("KNUQ", now.minusHours(100), 51.0f),
        )
        val recentRows = generateSequence(graphStart) { it.plusMinutes(30) }
            .takeWhile { !it.isAfter(now.minusMinutes(10)) }
            .map { obs("KNUQ", it, 45.0f) }
            .toList()

        val decision = HourlyObservationBackfillPolicy.evaluateNeed(
            displaySource = WeatherSource.NWS,
            graphStart = graphStart,
            graphEnd = now,
            observations = oldRows + recentRows,
            now = now,
            zone = zone,
        )

        assertFalse("old gap outside graphStart must not trigger repair, got ${decision.reason}", decision.shouldRequest)
    }

    @Test
    fun `plan resolves borrower OPEN_METEO to NWS and sizes lookback to gap age`() = runBlocking {
        val now = LocalDateTime.of(2026, 12, 20, 3, 25)
        val nowMs = ms(now)
        val graphStart = now.minusHours(72)
        // Pre-sleep rows up to 21:55, then wake rows from 02:15 (260 min hole starting 330 min ago).
        val before = generateSequence(graphStart) { it.plusMinutes(30) }
            .takeWhile { !it.isAfter(LocalDateTime.of(2026, 12, 19, 21, 55)) }
            .map { obs("KNUQ", it, 48.0f) }
            .toList()
        val after = listOf(
            obs("KNUQ", LocalDateTime.of(2026, 12, 20, 2, 15), 44.6f),
            obs("KNUQ", LocalDateTime.of(2026, 12, 20, 2, 55), 44.6f),
            obs("KNUQ", LocalDateTime.of(2026, 12, 20, 3, 15), 44.6f),
        )

        val plan = HourlyObservationBackfillPolicy.plan(
            authoritativeLocation = lat to lon,
            observationsLat = lat,
            observationsLon = lon,
            displaySource = WeatherSource.OPEN_METEO,
            graphStart = graphStart,
            graphEnd = now,
            observations = before + after,
            nowMs = nowMs,
            zone = zone,
            preference = { WeatherSource.NWS },
            requestedAtMs = { 0L },
            attemptedAtMs = { 0L },
            isPending = { false },
        )

        assertTrue("expected Request, got $plan", plan is HourlyObservationBackfillPolicy.Plan.Request)
        val req = plan as HourlyObservationBackfillPolicy.Plan.Request
        assertEquals(WeatherSource.NWS, req.actualsSource)
        assertEquals(8L, req.lookbackHours)
        assertTrue(req.decisionReason, req.decisionReason.startsWith("max_gap_min="))
    }
}
