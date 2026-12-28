package com.weatherwidget.shared.util

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId
import kotlin.random.Random

/**
 * The daily view's noon cloud and rain maxima, kept on the forecast row so hourly is stored to 72 h
 * only (`performance/261010-daily-view-summaries-instead-of-far-hourly.md`). A field is taken only
 * from rows that cover its whole window, and a fetch that does not cover one never blanks it.
 */
@Category(ShortDuration::class)
class DailyHourlySummariesTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val source = "OPEN_METEO"
    private val start = LocalDate.of(2026, 10, 10)

    private fun at(day: LocalDate, h: Int) = day.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

    /** Hourly rows from [from] (inclusive) to [until] (exclusive), every [stepH] hours. */
    private fun series(
        from: Long,
        until: Long,
        stepH: Int = 1,
        pop: (Long) -> Int? = { 10 },
        cloudLow: (Long) -> Int? = { null },
        cloud: (Long) -> Int? = { 40 },
        sourceId: String? = source,
    ) = generateSequence(from) { it + stepH * 3_600_000L }.takeWhile { it < until }.map {
        HourlyForecast(
            dateTime = it,
            temperature = 60f,
            condition = "Cloudy",
            precipProbability = pop(it),
            cloudCover = cloud(it),
            cloudCoverLow = cloudLow(it),
            source = sourceId,
        )
    }.toList()

    /** A 16-day download from midnight today, the shape Open-Meteo returns. */
    private val sixteenDays = series(at(start, 0), at(start.plusDays(16), 0), pop = { ms ->
        if (ms == at(start.plusDays(9), 14)) 80 else if (ms == at(start.plusDays(8), 22)) 60 else 10
    }, cloud = { ms -> if (ms == at(start.plusDays(9), 12)) 75 else 40 })

    @Test
    fun `a full download gives every full day all three values`() {
        // Day 0's preceding night started before midnight today, so its night window is uncovered.
        val first = DailyHourlySummaries.forDate(sixteenDays, start, source, zone)
        assertEquals(40, first.noonCloudPercent)
        assertEquals(10, first.dayPrecipMax)
        assertNull(first.nightPrecipMax)

        (1 until 16).forEach { offset ->
            val s = DailyHourlySummaries.forDate(sixteenDays, start.plusDays(offset.toLong()), source, zone)
            assertEquals("day $offset noon", if (offset == 9) 75 else 40, s.noonCloudPercent)
            assertEquals("day $offset day", if (offset == 9) 80 else 10, s.dayPrecipMax)
            assertEquals("day $offset night", if (offset == 9) 60 else 10, s.nightPrecipMax)
        }
    }

    @Test
    fun `a download ending at 14 00 gives that day's noon but not its day or night`() {
        val rows = series(at(start, 0), at(start, 15))
        val s = DailyHourlySummaries.forDate(rows, start, source, zone)
        assertEquals(40, s.noonCloudPercent)
        assertNull(s.dayPrecipMax)
        assertNull(s.nightPrecipMax)
    }

    @Test
    fun `a download starting at 10 00 leaves today's day and preceding night empty while covering tomorrow's night`() {
        val rows = series(at(start, 10), at(start.plusDays(2), 0))
        val s = DailyHourlySummaries.forDate(rows, start, source, zone)
        assertEquals(40, s.noonCloudPercent)
        assertNull("08–10 missing", s.dayPrecipMax)
        assertNull("preceding 20–08 missing", s.nightPrecipMax)
        val tomorrow = DailyHourlySummaries.forDate(rows, start.plusDays(1), source, zone)
        assertEquals(10, tomorrow.nightPrecipMax)
    }

    @Test
    fun `a 3-hourly series covers the windows at its own step`() {
        // OWM's free /forecast: every 3 h. 09, 12, 15, 18 cover 08:00–20:00; preceding 21 … 06 cover the night.
        val rows = series(at(start.minusDays(1), 18), at(start.plusDays(1), 0), stepH = 3, pop = { ms ->
            if (ms == at(start, 15)) 55 else 5
        })
        val s = DailyHourlySummaries.forDate(rows, start, source, zone)
        assertEquals(55, s.dayPrecipMax)
        assertEquals(5, s.nightPrecipMax)
        assertEquals(40, s.noonCloudPercent)
    }

    @Test
    fun `window coverage edges`() {
        val day = at(start, 8) to at(start, 20)
        assertTrue(DailyHourlySummaries.windowCovered(series(at(start, 8), at(start, 20)), day.first, day.second))
        assertFalse("ends at 18", DailyHourlySummaries.windowCovered(series(at(start, 8), at(start, 19)), day.first, day.second))
        assertFalse("starts at 09", DailyHourlySummaries.windowCovered(series(at(start, 9), at(start, 20)), day.first, day.second))
        assertFalse(DailyHourlySummaries.windowCovered(emptyList(), day.first, day.second))
        assertFalse(
            "rows only outside the window",
            DailyHourlySummaries.windowCovered(series(at(start, 0), at(start, 6)) + series(at(start, 21), at(start, 23)), day.first, day.second),
        )
    }

    @Test
    fun `noon is the visible cloud — opacity-weighted max of bands, else total — as DailyNoonCloudCover reads it`() {
        val withTotalAndBands = series(at(start, 0), at(start.plusDays(1), 0), cloudLow = { 15 }, cloud = { 90 })
        assertEquals(15, DailyHourlySummaries.forDate(withTotalAndBands, start, source, zone).noonCloudPercent)
        val bandOnly = series(at(start, 0), at(start.plusDays(1), 0), cloudLow = { 15 }, cloud = { null })
        assertEquals(15, DailyHourlySummaries.forDate(bandOnly, start, source, zone).noonCloudPercent)
        val withTotalOnly = series(at(start, 0), at(start.plusDays(1), 0), cloudLow = { null }, cloud = { 90 })
        assertEquals(90, DailyHourlySummaries.forDate(withTotalOnly, start, source, zone).noonCloudPercent)
        val none = series(at(start, 0), at(start.plusDays(1), 0), cloudLow = { null }, cloud = { null })
        assertNull(DailyHourlySummaries.forDate(none, start, source, zone).noonCloudPercent)
    }

    @Test
    fun `untagged download rows count as the fetched source`() {
        val rows = series(at(start, 0), at(start.plusDays(1), 0), sourceId = null)
        assertEquals(40, DailyHourlySummaries.forDate(rows, start, source, zone).noonCloudPercent)
    }

    /** Equivalence: the stored noon value is exactly what the display would have read from hourly. */
    @Test
    fun `noon equals DailyNoonCloudCover over the same rows for many random days`() {
        val random = Random(20261010)
        repeat(200) { i ->
            val day = start.plusDays(i.toLong())
            val rows = series(at(day, 0), at(day.plusDays(1), 0), cloudLow = {
                if (random.nextInt(3) == 0) null else random.nextInt(101)
            }, cloud = { if (random.nextInt(5) == 0) null else random.nextInt(101) })
            assertEquals(
                "day $day",
                DailyNoonCloudCover.resolveMeasuredNoonCloudCoverPercent(rows, day, source, source, zone),
                DailyHourlySummaries.forDate(rows, day, source, zone).noonCloudPercent,
            )
        }
    }

    @Test
    fun `carry forward never puts null over a value`() {
        val prior = DailyHourlySummaries.Summary(noonCloudPercent = 60, dayPrecipMax = 30, nightPrecipMax = 20)
        assertEquals(prior, DailyHourlySummaries.carryForward(DailyHourlySummaries.Summary(), prior))
        assertEquals(
            DailyHourlySummaries.Summary(10, 30, 20),
            DailyHourlySummaries.carryForward(DailyHourlySummaries.Summary(noonCloudPercent = 10), prior),
        )
    }

    @Test
    fun `carry forward takes every incoming value, and nothing from no prior`() {
        val incoming = DailyHourlySummaries.Summary(0, 0, 100)
        assertEquals(incoming, DailyHourlySummaries.carryForward(incoming, DailyHourlySummaries.Summary(60, 30, 20)))
        assertEquals(DailyHourlySummaries.Summary(), DailyHourlySummaries.carryForward(DailyHourlySummaries.Summary(), null))
    }

    @Test
    fun `download per field, stored rows for what it misses`() {
        // A Google one-page fetch: 24 h of download starting midnight today; stored rows reach back
        // into yesterday evening and forward to day 2.
        val download = series(at(start, 0), at(start.plusDays(1), 0), pop = { 5 })
        val stored = series(at(start.minusDays(1), 18), at(start.plusDays(3), 0), pop = { 70 })
        val today = DailyHourlySummaries.forDate(download, stored, start, source, zone)
        assertEquals("the download covers today's day", 5, today.dayPrecipMax)
        assertEquals("today's preceding night started before the download", 70, today.nightPrecipMax)
        assertEquals(70, DailyHourlySummaries.forDate(download, stored, start.plusDays(1), source, zone).dayPrecipMax)
    }

    @Test
    fun `display reads the row's value first, hourly only for a row without one`() {
        val stored = series(at(start, 0), at(start.plusDays(3), 2), pop = { 20 })
        val day2 = start.plusDays(2)
        val shown = DailyHourlySummaries.liveDayNight(stored, day2, storedDayMax = 35, storedNightMax = 65, zoneId = zone)
        assertEquals(35, shown.dayMax)
        assertEquals(65, shown.nightMax)

        val noRow = DailyHourlySummaries.liveDayNight(stored, day2, storedDayMax = null, storedNightMax = null, zoneId = zone)
        assertEquals("pre-upgrade row: the hourly max, as before", 20, noRow.dayMax)
        assertEquals("partial night: the partial max, as before", 20, noRow.nightMax)

        val far = DailyHourlySummaries.liveDayNight(stored, start.plusDays(5), storedDayMax = 40, storedNightMax = null, zoneId = zone)
        assertEquals(40, far.dayMax)
        assertNull("no row value, no hourly: the caller falls back to the provider's", far.nightMax)
    }

    /**
     * Emulator, 2026-10-10: Open-Meteo hours past 72 h from the 07:48 fetch stayed stored (the trim
     * deletes nothing) while the 11:03 fetch wrote fresher values on the row. The row must win.
     */
    @Test
    fun `older hours past 72 h never override a fresher row`() {
        val day6 = start.plusDays(6)
        val oldHours = series(at(day6, 0), at(day6.plusDays(1), 12), pop = { 90 })
        val shown = DailyHourlySummaries.liveDayNight(oldHours, day6, storedDayMax = 10, storedNightMax = 5, zoneId = zone)
        assertEquals(10, shown.dayMax)
        assertEquals(5, shown.nightMax)
    }

    @Test
    fun `the day peak is the first hour of the max, a plateau's start`() {
        val rows = series(at(start, 0), at(start.plusDays(1), 12), pop = { ms ->
            when (ms) {
                at(start, 11), at(start, 12), at(start, 13) -> 45
                at(start, 22) -> 90 // night: not the day's peak
                else -> 10
            }
        })
        val s = DailyHourlySummaries.forDate(rows, start, source, zone)
        assertEquals(45, s.dayPrecipMax)
        assertEquals(at(start, 11), s.dayPrecipPeakAt)
    }

    @Test
    fun `a 3-hourly series peaks at its own step`() {
        val rows = series(at(start, 0), at(start.plusDays(1), 12), stepH = 3, pop = { ms -> if (ms == at(start, 15)) 55 else 10 })
        assertEquals(at(start, 15), DailyHourlySummaries.forDate(rows, start, source, zone).dayPrecipPeakAt)
    }

    @Test
    fun `an uncovered day window has neither max nor peak`() {
        val rows = series(at(start, 13), at(start.plusDays(1), 12), pop = { 60 })
        val s = DailyHourlySummaries.forDate(rows, start, source, zone)
        assertNull(s.dayPrecipMax)
        assertNull(s.dayPrecipPeakAt)
    }

    @Test
    fun `carry forward moves the day max and its peak together`() {
        val prior = DailyHourlySummaries.Summary(dayPrecipMax = 40, nightPrecipMax = 20, dayPrecipPeakAt = at(start, 9))
        assertEquals(
            "no incoming day max: the prior's max and hour",
            prior.copy(noonCloudPercent = 10),
            DailyHourlySummaries.carryForward(DailyHourlySummaries.Summary(noonCloudPercent = 10), prior),
        )
        val incoming = DailyHourlySummaries.Summary(dayPrecipMax = 60, dayPrecipPeakAt = at(start, 15))
        val merged = DailyHourlySummaries.carryForward(incoming, prior)
        assertEquals(60, merged.dayPrecipMax)
        assertEquals("never the older fetch's hour beside the new max", at(start, 15), merged.dayPrecipPeakAt)
    }

    @Test
    fun `display peak follows the max it is shown with`() {
        val day2 = start.plusDays(2)
        val stored = series(at(start, 0), at(start.plusDays(3), 12), pop = { ms -> if (ms == at(day2, 16)) 35 else 5 })
        val fromRow = DailyHourlySummaries.liveDayNight(stored, day2, 35, 5, storedDayPeakAt = at(day2, 10), zoneId = zone)
        assertEquals("the row's own hour", at(day2, 10), fromRow.dayPeakAt)

        val oldRow = DailyHourlySummaries.liveDayNight(stored, day2, 35, 5, storedDayPeakAt = null, zoneId = zone)
        assertEquals("pre-column row: the hours' peak, same max", at(day2, 16), oldRow.dayPeakAt)

        val disagreeing = DailyHourlySummaries.liveDayNight(stored, day2, 50, 5, storedDayPeakAt = null, zoneId = zone)
        assertNull("hours peak at another value: no hour rather than a wrong one", disagreeing.dayPeakAt)

        val noRow = DailyHourlySummaries.liveDayNight(stored, day2, null, null, zoneId = zone)
        assertEquals(35, noRow.dayMax)
        assertEquals(at(day2, 16), noRow.dayPeakAt)
    }

    /**
     * Tomorrow.io 2026-11-03: the 08:57 run said 45% at 10am; the 10:02 run (mid-hour) said 0% for
     * every hour, so the row's max is 0. The stitched hours, as the graph draws them, keep 45% at
     * 10am — today's label must show the graph's value, not the in-hour revision.
     */
    private val stitchedToday = series(at(start, 0), at(start.plusDays(1), 12), pop = { ms ->
        when (ms) {
            at(start, 10) -> 45
            at(start, 11) -> 38
            else -> 0
        }
    })

    @Test
    fun `today shows the stitched hours' max over a row from a mid-hour fetch`() {
        val shown = DailyHourlySummaries.liveDayNight(
            stitchedToday, start, storedDayMax = 0, storedNightMax = 0, storedDayPeakAt = at(start, 8),
            zoneId = zone, today = start,
        )
        println("today stitched: $shown")
        assertEquals("the graph's 45%, not the row's 0", 45, shown.dayMax)
        assertEquals("peak hour of the stitched max", at(start, 10), shown.dayPeakAt)
        assertEquals(0, shown.nightMax)
    }

    @Test
    fun `today keeps the row when the stitched hours do not cover the window`() {
        val partial = stitchedToday.filter { it.dateTime >= at(start, 10) && it.dateTime < at(start, 15) }
        val shown = DailyHourlySummaries.liveDayNight(
            partial, start, storedDayMax = 30, storedNightMax = 20, storedDayPeakAt = at(start, 9),
            zoneId = zone, today = start,
        )
        println("today partial: $shown")
        assertEquals(30, shown.dayMax)
        assertEquals(at(start, 9), shown.dayPeakAt)
        assertEquals(20, shown.nightMax)
    }

    @Test
    fun `future days still prefer the row over covered hours`() {
        val day1 = start.plusDays(1)
        val hours = series(at(start, 0), at(start.plusDays(3), 0), pop = { ms -> if (ms == at(day1, 14)) 50 else 5 })
        val shown = DailyHourlySummaries.liveDayNight(
            hours, day1, storedDayMax = 30, storedNightMax = 5, storedDayPeakAt = at(day1, 12),
            zoneId = zone, today = start,
        )
        assertEquals("tomorrow: the row's 30, not the hours' 50", 30, shown.dayMax)
        assertEquals(at(day1, 12), shown.dayPeakAt)
    }

    @Test
    fun `keep-until is the current hour plus the horizon`() {
        val now = at(start, 9) + 24 * 60_000L
        assertEquals(at(start, 9) + 72 * 3_600_000L, DailyHourlySummaries.keepUntilMs(now, 72))
    }

    @Test
    fun `forDate reads cloud cover at the configured cloudCoverHour`() {
        val rows = series(at(start, 0), at(start.plusDays(1), 12), cloud = { ms ->
            when (ms) {
                at(start, 12) -> 20
                at(start, 15) -> 85
                at(start, 22) -> 5
                else -> 50
            }
        })
        assertEquals(20, DailyHourlySummaries.forDate(rows, start, source, zone).noonCloudPercent)
        assertEquals(85, DailyHourlySummaries.forDate(rows, start, source, zone, cloudCoverHour = 15).noonCloudPercent)
        assertEquals(5, DailyHourlySummaries.forDate(rows, start, source, zone, cloudCoverHour = 22).noonCloudPercent)
    }

    @Test
    fun `calendarDayRange returns full 00_00-24_00 min and max when covered and null when partial`() {
        val day = LocalDate.of(2026, 12, 26)
        val fullDay = (0..23).map { h ->
            val temp = when (h) {
                4 -> 56.77f
                7 -> 56.12f
                9 -> 56.44f
                23 -> 46.63f
                else -> 55.0f
            }
            HourlyForecast(dateTime = at(day, h), temperature = temp, condition = "Cloudy")
        }
        val range = DailyHourlySummaries.calendarDayRange(day, fullDay, zone)
        assertEquals(DailyHourlySummaries.DayTempRange(high = 56.77f, low = 46.63f), range)

        // Missing start (00:00) or missing evening (23:00) -> not full calendar day.
        assertNull(DailyHourlySummaries.calendarDayRange(day, fullDay.drop(1), zone))
        assertNull(DailyHourlySummaries.calendarDayRange(day, fullDay.dropLast(1), zone))

        // Non-finite temperatures are ignored while finite values still resolve.
        val withNaN = fullDay.mapIndexed { idx, row -> if (idx == 12) row.copy(temperature = Float.NaN) else row }
        assertEquals(DailyHourlySummaries.DayTempRange(high = 56.77f, low = 46.63f), DailyHourlySummaries.calendarDayRange(day, withNaN, zone))
    }

    @Test
    fun `calendarDayRange handles DST spring-forward 23h and fall-back 25h days`() {
        // America/Los_Angeles 2026: spring forward 2026-03-08 (23h), fall back 2026-11-01 (25h).
        fun dstRows(day: LocalDate): List<HourlyForecast> {
            val startMs = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val endMs = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val count = ((endMs - startMs) / 3_600_000L).toInt()
            return (0 until count).map { i ->
                HourlyForecast(
                    dateTime = startMs + i * 3_600_000L,
                    temperature = when (i) {
                        0 -> 44.5f
                        count - 1 -> 41.2f
                        count / 2 -> 63.8f
                        else -> 52.0f
                    },
                    condition = "Clear",
                )
            }
        }

        val spring = LocalDate.of(2026, 3, 8)
        val springRows = dstRows(spring)
        assertEquals(23, springRows.size)
        assertEquals(DailyHourlySummaries.DayTempRange(high = 63.8f, low = 41.2f), DailyHourlySummaries.calendarDayRange(spring, springRows, zone))
        assertNull(DailyHourlySummaries.calendarDayRange(spring, springRows.dropLast(1), zone))

        val fall = LocalDate.of(2026, 11, 1)
        val fallRows = dstRows(fall)
        assertEquals(25, fallRows.size)
        assertEquals(DailyHourlySummaries.DayTempRange(high = 63.8f, low = 41.2f), DailyHourlySummaries.calendarDayRange(fall, fallRows, zone))
        assertNull(DailyHourlySummaries.calendarDayRange(fall, fallRows.dropLast(1), zone))
    }
}
