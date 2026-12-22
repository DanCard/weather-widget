package com.weatherwidget.desktop

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.actuals.ActualTemperatureSeriesBuilder
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

@Category(ShortDuration::class)
class DesktopStatusClockTest {

    @Test
    fun `boundary helpers align to STATUS_TICK_MS`() {
        // Exact boundary: waits a full period (never 0ms busy-loop).
        assertEquals(STATUS_TICK_MS, DesktopStatusClock.delayToNextBoundaryMs(1_200_000L))
        assertEquals(1_320_000L, DesktopStatusClock.nextBoundaryMs(1_200_000L))

        // Mid-period (17s past boundary): waits 103s.
        assertEquals(103_000L, DesktopStatusClock.delayToNextBoundaryMs(1_217_000L))
        assertEquals(1_320_000L, DesktopStatusClock.nextBoundaryMs(1_217_000L))

        // 1ms before boundary: waits 1ms.
        assertEquals(1L, DesktopStatusClock.delayToNextBoundaryMs(1_319_999L))
        assertEquals(1_320_000L, DesktopStatusClock.nextBoundaryMs(1_319_999L))
    }

    @Test
    fun `intra-period sync advances clock without restarting ticker`() {
        val t0 = 1_200_000L // 00:20:00
        val clock = DesktopStatusClock(t0)
        assertEquals(1_320_000L, clock.scheduledBoundaryMs)

        // Reload 45s later (still inside 00:20..00:22): clock updates, ticker stays untouched.
        val result = clock.sync(t0 + 45_000L)
        assertEquals(t0 + 45_000L, result.nowMs)
        assertFalse(result.resyncTicker)
        assertEquals(1_320_000L, clock.scheduledBoundaryMs)
        assertFalse(clock.hasMissedBoundary(t0 + 119_999L))
    }

    @Test
    fun `post-suspend sync detects missed boundary once and realigns subsequent reloads`() {
        val preSleepTick = 1_200_000L // 00:20:00 -> scheduledBoundaryMs = 00:22:00 (1_320_000)
        val clock = DesktopStatusClock(preSleepTick)
        assertEquals(STATUS_TICK_MS, clock.scheduleNextDelayMs(preSleepTick))

        // System sleeps 31 minutes: wakes at 00:51:32.
        val wakeMs = preSleepTick + 31 * 60_000L + 32_000L
        assertTrue(clock.hasMissedBoundary(wakeMs))

        val wakeSync = clock.sync(wakeMs)
        assertEquals(wakeMs, wakeSync.nowMs)
        assertEquals(1_320_000L, wakeSync.previousBoundaryMs)
        assertTrue("expected ticker resync after missed boundary", wakeSync.resyncTicker)

        // Scheduled boundary moved to next even minute (00:52:00 = 3_120_000).
        val expectedNextBoundary = DesktopStatusClock.nextBoundaryMs(wakeMs)
        assertEquals(expectedNextBoundary, clock.scheduledBoundaryMs)

        // 10s later observations land (00:51:42, still before 00:52:00): no redundant resync.
        val obsSync = clock.sync(wakeMs + 10_000L)
        assertEquals(wakeMs + 10_000L, obsSync.nowMs)
        assertFalse(obsSync.resyncTicker)
    }

    @Test
    fun `short sleep crossing one boundary still triggers resync`() {
        val t0 = 1_200_000L // 00:20:00 -> boundary 00:22:00
        val clock = DesktopStatusClock(t0)

        // 2m10s sleep (too short for 90s+ heartbeat threshold if ticked right before, or exact boundary cross)
        val afterShortSleep = t0 + 130_000L
        assertTrue(clock.hasMissedBoundary(afterShortSleep))
        assertTrue(clock.sync(afterShortSleep).resyncTicker)
    }

    @Test
    fun `backward wall-clock step larger than one period triggers resync`() {
        val t0 = 1_200_000L // boundary = 1_320_000
        val clock = DesktopStatusClock(t0)

        // Clock steps back 5 minutes (e.g. NTP step).
        val steppedBack = t0 - 300_000L
        assertTrue(clock.hasMissedBoundary(steppedBack))
        val res = clock.sync(steppedBack)
        assertTrue(res.resyncTicker)
        assertEquals(DesktopStatusClock.nextBoundaryMs(steppedBack), clock.scheduledBoundaryMs)
    }

    @Test
    fun `syncing status clock on post-wake obs reload unclips actual temperature series`() {
        // Reproduces the 2026-12-15 13:36 -> 14:07 wake bug:
        // Observations up to 13:55 are already loaded in memory, while the frozen monotonic ticker
        // still holds pre-sleep nowMs = 13:36:00.
        val zone = ZoneId.of("America/Los_Angeles")
        val preSleepMs = LocalDateTime.of(2026, 12, 15, 13, 36, 0).atZone(zone).toInstant().toEpochMilli()
        val obsLatestMs = LocalDateTime.of(2026, 12, 15, 13, 55, 0).atZone(zone).toInstant().toEpochMilli()
        val postWakeReloadMs = LocalDateTime.of(2026, 12, 15, 14, 8, 4).atZone(zone).toInstant().toEpochMilli()

        val clock = DesktopStatusClock(preSleepMs)

        val baseHour = LocalDateTime.of(2026, 12, 15, 10, 0)
        val hourly = (0..8).map { h ->
            HourlyForecast(
                dateTime = baseHour.plusHours(h.toLong()).atZone(zone).toInstant().toEpochMilli(),
                temperature = 52f + h,
                condition = "Partly Cloudy",
                source = WeatherSource.NWS.id,
            )
        }
        val obsStart = LocalDateTime.of(2026, 12, 15, 11, 0).atZone(zone).toInstant().toEpochMilli()
        val observations = generateSequence(obsStart) { it + 5 * 60_000L }
            .takeWhile { it <= obsLatestMs }
            .mapIndexed { i, ts ->
                ObservationReading(
                    stationId = "KNUQ",
                    stationName = "Moffett",
                    timestamp = ts,
                    temperature = 50f + i * 0.15f,
                    condition = "observed",
                    locationLat = 37.4166,
                    locationLon = -122.0889,
                    distanceKm = 3.8f,
                    api = WeatherSource.NWS.id,
                )
            }
            .toList()

        fun lastActualTimeMs(nowMs: Long): Long? {
            val dt = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
            val series = ActualTemperatureSeriesBuilder.build(
                hourlyForecasts = hourly,
                observations = observations,
                centerTime = dt,
                displaySourceId = WeatherSource.NWS.id,
                userLat = 37.4166,
                userLon = -122.0889,
                backHours = 2L,
                forwardHours = 2L,
                contextLookbackHours = 144L,
                contextLookaheadHours = 60L,
                now = dt,
                zoneId = zone,
                smoothedForecasts = null,
                captureLatestDominantAtOrBeforeMs = obsLatestMs,
            )
            return series.points.lastOrNull { it.isActual && it.actualTemp != null }?.timeMs
        }

        // Before fix (frozen pre-sleep clock): 13:55 observation is clipped back to <= 13:36.
        val frozenLastActual = lastActualTimeMs(preSleepMs)!!
        assertTrue(
            "expected frozen clock to clip actuals before 13:55, got $frozenLastActual",
            frozenLastActual < obsLatestMs,
        )

        // After sync on reload: clock jumps to 14:08:04, ticker resyncs, actual line reaches >= 13:55.
        val synced = clock.sync(postWakeReloadMs)
        assertTrue(synced.resyncTicker)
        val syncedLastActual = lastActualTimeMs(synced.nowMs)!!
        assertTrue(
            "expected synced clock to include 13:55 observation ($obsLatestMs), got $syncedLastActual",
            syncedLastActual >= obsLatestMs,
        )
    }

    @Test
    fun `recordTick at normal boundary advances scheduled boundary without flagging resync`() {
        val t0 = 1_200_000L // 00:20:00 -> scheduledBoundaryMs = 00:22:00 (1_320_000)
        val clock = DesktopStatusClock(t0)

        // Normal daemon STATUS_TICK_BYTE arrives 15ms after 00:22:00 boundary.
        val tickMs = 1_320_015L
        val tick = clock.recordTick(tickMs)
        assertEquals(tickMs, tick.nowMs)
        assertEquals(1_320_000L, tick.previousBoundaryMs)
        assertFalse("normal boundary tick should not flag resyncTicker", tick.resyncTicker)
        assertEquals(1_440_000L, clock.scheduledBoundaryMs)
        assertFalse(clock.hasMissedBoundary(1_350_000L))

        // Mid-period source-switch push keeps the same upcoming boundary and does not flag resync.
        val midPeriodMs = 1_362_000L
        val midTick = clock.recordTick(midPeriodMs)
        assertEquals(midPeriodMs, midTick.nowMs)
        assertFalse(midTick.resyncTicker)
        assertEquals(1_440_000L, clock.scheduledBoundaryMs)
    }

    @Test
    fun `recordTick after skipping a full period flags resync and realigns`() {
        val t0 = 1_200_000L // 00:20:00 -> scheduledBoundaryMs = 00:22:00 (1_320_000)
        val clock = DesktopStatusClock(t0)

        // Whole period skipped (e.g. arrived at 00:24:00.015 instead of 00:22:00).
        val lateTickMs = 1_440_015L
        val tick = clock.recordTick(lateTickMs)
        assertEquals(lateTickMs, tick.nowMs)
        assertTrue("expected resyncTicker when an entire period was skipped", tick.resyncTicker)
        assertEquals(1_560_000L, clock.scheduledBoundaryMs)
    }
}
