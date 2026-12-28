package com.weatherwidget.shared.util

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

/**
 * "Yesterday's forecast" for day D: low from the newest fetch before 07:00 on D−1, high from the
 * newest before 17:00 on D−1. See plans/261005-past-days-triple-bar-prior-forecast-at-cutoffs.md.
 */
@Category(ShortDuration::class)
class PriorDayForecastTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val day = LocalDate.of(2026, 10, 5)
    private val hour = 3_600_000L

    private data class Row(val fetchedAt: Long, val high: Float?, val low: Float?)

    /** Epoch ms at [h]:[m] local on the day before [day] (plus [plusDays]). */
    private fun prev(h: Int, m: Int = 0, plusDays: Long = 0) =
        day.minusDays(1).plusDays(plusDays).atTime(h, m).atZone(zone).toInstant().toEpochMilli()

    private fun select(rows: List<Row>, fallback: Boolean = false, date: LocalDate = day, z: ZoneId = zone) =
        PriorDayForecast.select(rows, date, z, { it.fetchedAt }, { it.high }, { it.low }, fallback)

    @Test
    fun `low and high come from different anchors`() {
        val rows = listOf(
            Row(prev(2), 80f, 55f),
            Row(prev(6, 59), 81f, 56f), // newest before 07:00 → low
            Row(prev(7, 0), 82f, 57f), // AT the low cutoff: not before it
            Row(prev(16, 59), 83f, 58f), // newest before 17:00 → high
            Row(prev(17, 0), 84f, 59f),
            Row(prev(22), 85f, 60f),
        )
        val pick = select(rows)
        assertEquals(56f, pick.lowRow!!.low)
        assertEquals(83f, pick.highRow!!.high)
    }

    @Test
    fun `a side missing from the newest row is taken from an older one`() {
        // An NWS batch whose low has dropped out: the high still comes from it, the low from earlier.
        val rows = listOf(Row(prev(4), 80f, 55f), Row(prev(5), 81f, null))
        val pick = select(rows)
        assertEquals(55f, pick.lowRow!!.low)
        assertEquals(81f, pick.highRow!!.high)
    }

    @Test
    fun `collapsed rows are skipped`() {
        val rows = listOf(Row(prev(3), 80f, 55f), Row(prev(5), 74f, 74f))
        val pick = select(rows)
        assertEquals(80f, pick.highRow!!.high)
        assertEquals(55f, pick.lowRow!!.low)
    }

    @Test
    fun `history has no fallback when nothing precedes the cutoff`() {
        val rows = listOf(Row(prev(20), 80f, 55f))
        val pick = select(rows, fallback = false)
        assertTrue(pick.isEmpty)
    }

    @Test
    fun `today falls back to the earliest usable row per side`() {
        val rows = listOf(Row(prev(20), 80f, 55f), Row(prev(23), 81f, 56f))
        val pick = select(rows, fallback = true)
        assertEquals(80f, pick.highRow!!.high)
        assertEquals(55f, pick.lowRow!!.low)
    }

    @Test
    fun `a fetch more than 48h before the cutoff is never frozen, and today prefers a later row to it`() {
        // Pixel 2026-10-09: an Oct 2 fetch (90/74) stood as Oct 9's yesterday's forecast.
        val weekOld = Row(prev(11) - 6 * 24 * hour, 90f, 74f)
        val late = Row(prev(20), 69.5f, 56f)
        assertTrue(select(listOf(weekOld, late)).isEmpty)
        val today = select(listOf(weekOld, late), fallback = true)
        assertEquals(69.5f, today.highRow!!.high)
        assertEquals(56f, today.lowRow!!.low)
    }

    @Test
    fun `with nothing else, today shows an old forecast rather than no bar`() {
        // User 2026-10-23 (as 2026-09-25): an older forecast, drawn as a dashed stand-in, beats losing
        // the bar. History still never freezes it.
        val weekOld = Row(prev(11) - 6 * 24 * hour, 90f, 74f)
        assertTrue(select(listOf(weekOld)).isEmpty)
        val today = select(listOf(weekOld), fallback = true)
        assertEquals(90f, today.highRow!!.high)
        assertTrue(PriorDayForecast.isPickStale(today, day, zone) { it.fetchedAt })
    }

    private data class Kept(val firstSeen: Long, val confirmed: Long, val high: Float?, val low: Float?)

    private fun selectKept(rows: List<Kept>, fallback: Boolean = false) =
        PriorDayForecast.select(rows, day, zone, { it.firstSeen }, { it.high }, { it.low }, fallback) { it.confirmed }

    @Test
    fun `an unchanged forecast first seen long ago but still confirmed is picked, not stale`() {
        // Android keeps one row per unchanged forecast and re-stamps its batch: first seen 5 days
        // before, confirmed an hour before each anchor. It was being lost after two days.
        val kept = Kept(firstSeen = prev(11) - 5 * 24 * hour, confirmed = prev(15), high = 72f, low = 51f)
        val pick = selectKept(listOf(kept))
        assertEquals(72f, pick.highRow!!.high)
        assertEquals(51f, pick.lowRow!!.low)
        assertFalse(PriorDayForecast.isPickStale(pick, day, zone) { it.confirmed })
    }

    @Test
    fun `a confirmation after the anchor still means it was current at the anchor`() {
        val kept = Kept(firstSeen = prev(11) - 5 * 24 * hour, confirmed = prev(22), high = 72f, low = 51f)
        assertEquals(72f, selectKept(listOf(kept)).highRow!!.high)
    }

    @Test
    fun `the version current at the anchor wins over an older kept one`() {
        val older = Kept(firstSeen = prev(1) - 3 * 24 * hour, confirmed = prev(3), high = 70f, low = 50f)
        val newer = Kept(firstSeen = prev(4), confirmed = prev(23), high = 74f, low = 53f)
        val pick = selectKept(listOf(older, newer))
        assertEquals(74f, pick.highRow!!.high)
        assertEquals(53f, pick.lowRow!!.low)
    }

    @Test
    fun `a fetch just inside 48h before the cutoff still counts`() {
        val row = Row(prev(16) - 47 * hour, 88f, 60f)
        assertEquals(88f, select(listOf(row)).highRow!!.high)
    }

    @Test
    fun `fallback is per side`() {
        // Low has a pre-06:00 row; high's only candidates before 16:00 lack a high.
        val rows = listOf(Row(prev(5), null, 55f), Row(prev(20), 82f, 57f))
        val pick = select(rows, fallback = true)
        assertEquals(55f, pick.lowRow!!.low)
        assertEquals(82f, pick.highRow!!.high)
        assertNull(select(rows, fallback = false).highRow)
    }

    @Test
    fun `cutoffs are local wall-clock times across DST`() {
        // 2026-11-01 is the fall-back day in Los Angeles: a 25h day. Anchors are still 07:00/17:00.
        val dstNext = LocalDate.of(2026, 11, 2)
        val low = PriorDayForecast.lowCutoffMs(dstNext, zone)
        val high = PriorDayForecast.highCutoffMs(dstNext, zone)
        assertEquals(LocalDate.of(2026, 11, 1).atTime(7, 0).atZone(zone).toInstant().toEpochMilli(), low)
        assertEquals(10 * hour, high - low)
        // Spring-forward (2026-03-08): still 07:00 local.
        val springNext = LocalDate.of(2026, 3, 9)
        assertEquals(
            LocalDate.of(2026, 3, 8).atTime(7, 0).atZone(zone).toInstant().toEpochMilli(),
            PriorDayForecast.lowCutoffMs(springNext, zone),
        )
    }

    @Test
    fun `non-US zone anchors in that zone`() {
        val kyiv = ZoneId.of("Europe/Kyiv")
        val atFiveKyiv = day.minusDays(1).atTime(5, 0).atZone(kyiv).toInstant().toEpochMilli()
        val atSevenKyiv = day.minusDays(1).atTime(7, 0).atZone(kyiv).toInstant().toEpochMilli()
        val pick = select(listOf(Row(atFiveKyiv, 70f, 50f), Row(atSevenKyiv, 71f, 51f)), z = kyiv)
        assertEquals(50f, pick.lowRow!!.low)
        assertEquals(71f, pick.highRow!!.high)
    }

    @Test
    fun `stale when last confirmed more than 48h before the cutoff`() {
        val cutoff = PriorDayForecast.highCutoffMs(day, zone)
        assertFalse(PriorDayForecast.isStale(cutoff - 47 * hour - 59 * 60_000L, cutoff))
        assertFalse(PriorDayForecast.isStale(cutoff - 48 * hour, cutoff))
        assertTrue(PriorDayForecast.isStale(cutoff - 48 * hour - 60_000L, cutoff))
        // A fallback row fetched after its cutoff is not stale.
        assertFalse(PriorDayForecast.isStale(cutoff + 5 * hour, cutoff))
    }

    private data class HRow(val fetchedAt: Long, val high: Float?, val low: Float?, val hHigh: Float? = null, val hLow: Float? = null)

    private fun resolve(frozenHigh: Float?, frozenLow: Float?, rows: List<Row>) =
        PriorDayForecast.resolvePast(frozenHigh, frozenLow, rows, day, zone, { it.fetchedAt }, { it.high }, { it.low })

    private fun real(h: Float, l: Float) = PriorDayForecast.Past(h, l, isFallback = false)
    private fun fallback(h: Float, l: Float) = PriorDayForecast.Past(h, l, isFallback = true)

    private val anchored = listOf(Row(prev(5), 81f, 56f), Row(prev(15), 83f, 58f), Row(prev(20), 90f, 60f))

    @Test
    fun `resolvePast prefers the frozen pair`() {
        assertEquals(real(70f, 50f), resolve(70f, 50f, anchored))
    }

    @Test
    fun `resolvePast picks live before the freeze has run`() {
        assertEquals(real(83f, 56f), resolve(null, null, anchored))
    }

    @Test
    fun `resolvePast fills only the missing side`() {
        assertEquals(real(70f, 56f), resolve(70f, null, anchored))
    }

    @Test
    fun `a side fetched after its anchor is a dashed fallback from the earliest such row`() {
        // Source first fetched at 11:16 on D-1 (Google, 2026-10-06): the high anchor (16:00) is met,
        // the low anchor (06:00) is not — the earliest row stands in for the low.
        val rows = listOf(Row(prev(11, 16), 82f, 59f), Row(prev(14, 45), 84f, 58f), Row(prev(20), 84f, 58f))
        assertEquals(fallback(84f, 59f), resolve(null, null, rows))
        // Frozen high + late low: still a fallback.
        assertEquals(fallback(70f, 60f), resolve(70f, null, listOf(Row(prev(20), 90f, 60f))))
    }

    @Test
    fun `the earliest post-cutoff value is the last resort, and nothing still draws nothing`() {
        val rows = listOf(
            HRow(prev(9, plusDays = 1), 83f, null, hLow = 61f),
            HRow(prev(12, plusDays = 1), 83f, null, hLow = 60f),
        )
        val past = PriorDayForecast.resolvePast(
            null, null, rows, day, zone, { it.fetchedAt }, { it.high }, { it.low }, { it.hHigh }, { it.hLow },
        )
        assertEquals(fallback(83f, 61f), past)
        assertNull(resolve(null, null, emptyList()))
        assertNull(resolve(null, null, listOf(Row(prev(20), 90f, null))))
    }

    // ---- Future days: the forecast as it stood 24 h before now (selectAsOf, plans/261110-future-days-prior-forecast-bar.md).

    private data class Seen(val fetchedAt: Long, val high: Float?, val low: Float?, val confirmedAt: Long = fetchedAt)

    private val now = day.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()

    private fun asOf(rows: List<Seen>) =
        PriorDayForecast.selectAsOf(rows, now, { it.fetchedAt }, { it.high }, { it.low }, { it.confirmedAt })

    @Test
    fun `future pick is the newest row first seen before now minus 24h`() {
        // Open-Meteo Nov 13 2026 shape: 74 a day ago, 64 now — the 20 h-old 70 is not "a day ago".
        val rows = listOf(Seen(now - 30 * hour, 74f, 59f), Seen(now - 20 * hour, 70f, 58f), Seen(now - 2 * hour, 64f, 58f))
        val pick = asOf(rows)
        assertEquals(74f, pick.highRow!!.high)
        assertEquals(59f, pick.lowRow!!.low)
    }

    @Test
    fun `future pick has no fallback when nothing is a day old`() {
        // The last horizon day: first fetched under a day ago, so no left bar rather than a copy of now.
        val pick = asOf(listOf(Seen(now - 23 * hour, 70f, 50f), Seen(now - 1 * hour, 71f, 51f)))
        assertTrue(pick.isEmpty)
    }

    @Test
    fun `future sides are picked independently and collapsed rows skipped`() {
        val rows = listOf(
            Seen(now - 40 * hour, 80f, 55f),
            Seen(now - 30 * hour, null, 56f), // low only
            Seen(now - 26 * hour, 60f, 60f), // collapsed
        )
        val pick = asOf(rows)
        assertEquals(80f, pick.highRow!!.high)
        assertEquals(56f, pick.lowRow!!.low)
    }

    @Test
    fun `future pick re-confirmed since first sighting is fresh, an unconfirmed one is stale past 48h before cutoff`() {
        val reconfirmed = Seen(now - 60 * hour, 70f, 50f, confirmedAt = now - 2 * hour)
        val fresh = asOf(listOf(reconfirmed))
        assertEquals(70f, fresh.highRow!!.high)
        assertFalse(PriorDayForecast.isFuturePickStale(fresh, now) { it.confirmedAt })

        // Last confirmed 30 h or 48 h before the cutoff (54 h / 72 h ago): within 48 h slack, solid.
        val midGap = asOf(listOf(Seen(now - 54 * hour, 70f, 50f)))
        assertEquals(70f, midGap.highRow!!.high)
        assertFalse(PriorDayForecast.isFuturePickStale(midGap, now) { it.confirmedAt })

        val atBoundary = asOf(listOf(Seen(now - 72 * hour, 70f, 50f)))
        assertEquals(70f, atBoundary.highRow!!.high)
        assertFalse(PriorDayForecast.isFuturePickStale(atBoundary, now) { it.confirmedAt })

        // Over 48 h before the cutoff (73 h ago) still qualifies, dashed: drawn live, never frozen into history.
        val veryOld = asOf(listOf(Seen(now - 73 * hour, 70f, 50f)))
        assertEquals(70f, veryOld.highRow!!.high)
        assertTrue(PriorDayForecast.isFuturePickStale(veryOld, now) { it.confirmedAt })
    }

    @Test
    fun `future pick after a multi-day gap is the last fetch before it, not an earlier outlier`() {
        // Emulator 2026-11-30 17:20, Tomorrow.io for Dec 1: nothing fetched from Nov 27 16:02 to Nov 30
        // 07:51. Cutoff (now − 24 h) is Nov 29 17:20; the last pre-gap fetch was 49 h before it. Its
        // 75.7/56.3 three minutes earlier is an outlier the pick must not take.
        val emuNow = LocalDate.of(2026, 11, 30).atTime(17, 20).atZone(zone).toInstant().toEpochMilli()
        fun at(d: Int, h: Int, m: Int) = LocalDate.of(2026, 11, d).atTime(h, m).atZone(zone).toInstant().toEpochMilli()
        val rows = listOf(
            Seen(at(27, 15, 58), 75.7f, 56.3f),
            Seen(at(27, 16, 1), 59.0f, 49.3f, confirmedAt = at(27, 16, 2)),
            Seen(at(30, 7, 51), 58.3f, 48.5f),
            Seen(at(30, 17, 18), 58.1f, 47.0f),
        )
        val pick = PriorDayForecast.selectAsOf(rows, emuNow, { it.fetchedAt }, { it.high }, { it.low }, { it.confirmedAt })
        println("PriorDayForecastTest gap pick: high=${pick.highRow?.high} low=${pick.lowRow?.low}")
        assertEquals(59.0f, pick.highRow!!.high)
        assertEquals(49.3f, pick.lowRow!!.low)
        assertTrue(PriorDayForecast.isFuturePickStale(pick, emuNow) { it.confirmedAt })
    }
}
