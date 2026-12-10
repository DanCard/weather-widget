package com.weatherwidget.shared.util

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneOffset

/** The one daily-row write rule both platforms store through (`plans/261024-shared-forecast-persist-rules.md`). */
@Category(ShortDuration::class)
class DailyForecastWriteTest {
    private val zone = ZoneOffset.UTC
    private val today = LocalDate.parse("2026-10-24")
    private fun at(hour: Int) = today.atTime(hour, 0).toInstant(zone).toEpochMilli()

    private fun day(date: LocalDate, high: Float?, low: Float?, summary: DailyHourlySummaries.Summary = DailyHourlySummaries.Summary()) =
        DailyForecastWrite.Incoming(date, high, low, "Clear", summary = summary)

    private fun stored(
        date: LocalDate,
        high: Float?,
        low: Float?,
        fetchedAt: Long,
        batch: Long = fetchedAt,
        predicted: LocalDate = today,
        summary: DailyHourlySummaries.Summary = DailyHourlySummaries.Summary(),
        ref: String = "$date@$fetchedAt",
        exactKey: Boolean = true,
    ) = DailyForecastWrite.Stored(
        date,
        DailyForecastWrite.Values(high, low, "Clear", null, null, null, null, null, null, null, summary),
        dateOfPrediction = predicted.toEpochDay() * 86_400_000L,
        lastConfirmedAt = batch,
        fetchedAt = fetchedAt,
        ref = ref,
        exactKey = exactKey,
    )

    private fun plan(
        incoming: List<DailyForecastWrite.Incoming>,
        stored: List<DailyForecastWrite.Stored<String>> = emptyList(),
        nowMs: Long = at(3),
        userRefresh: Boolean = false,
    ) = DailyForecastWrite.plan(incoming, stored, "OPEN_METEO", nowMs, nowMs, userRefresh, zone)

    @Test
    fun `a future day is stored at the provider's precision`() {
        // Until plans/261105-store-full-precision-forecast-temps.md future days were stored as whole degrees (72.4 -> 72).
        val p = plan(listOf(day(today.plusDays(1), 72.4f, 50.6f)))
        val row = p.write.single()
        assertEquals(72.4f, row.values.highTemp!!, 0.001f)
        assertEquals(50.6f, row.values.lowTemp!!, 0.001f)
    }

    @Test
    fun `a sub-degree move on a future day writes a new row instead of re-stamping`() {
        // Dedup compares at full precision (user, 2026-11-05). The old rounding made 72.4 and 72.3 both 72: a re-stamp.
        val prior = stored(today.plusDays(1), 72.4f, 50f, fetchedAt = at(1))
        val p = plan(listOf(day(today.plusDays(1), 72.3f, 50f)), listOf(prior))
        println("DailyForecastWriteTest sub-degree: write=${p.write.map { it.values.highTemp }} restamp=${p.restamp}")
        assertEquals(listOf(72.3f), p.write.map { it.values.highTemp })
        assertTrue(p.restamp.isEmpty())
    }

    @Test
    fun `an identical full-precision value is still only re-stamped`() {
        val prior = stored(today.plusDays(1), 72.4f, 50f, fetchedAt = at(1))
        val p = plan(listOf(day(today.plusDays(1), 72.4f, 50f)), listOf(prior))
        assertTrue(p.write.isEmpty())
        assertEquals(listOf(prior.ref), p.restamp)
    }

    @Test
    fun `past days, climate normals and an ended period are not written`() {
        val p = plan(
            listOf(
                day(today.minusDays(1), 70f, 50f),
                day(today.plusDays(1), 70f, 50f).copy(isClimateNormal = true),
                day(today, 70f, 50f).copy(periodEndMs = at(2)),
                day(today.plusDays(2), 71f, 51f),
            ),
        )
        assertEquals(listOf(today.plusDays(2)), p.write.map { it.date })
        assertTrue(p.lines.any { it.tag == "SNAPSHOT_SKIP_ELAPSED" })
        assertEquals(today.plusDays(2)..today.plusDays(2), DailyForecastWrite.readRange(listOf(day(today.minusDays(1), 1f, 1f), day(today.plusDays(2), 1f, 1f)), at(3), zone))
    }

    @Test
    fun `a day sent with neither high nor low is not written`() {
        assertTrue(plan(listOf(day(today.plusDays(1), null, null))).write.isEmpty())
    }

    @Test
    fun `after the cutoffs fresh priors stay and the sent values go to hindcast`() {
        val p = plan(
            listOf(day(today, 90f, 50f)),
            listOf(stored(today, 79f, 55f, at(5)), stored(today, 80f, 55f, at(14))),
            nowMs = at(17),
        )
        val v = p.write.single().values
        p.lines.forEach { println("${it.tag} ${it.message}") }
        assertEquals(80f, v.highTemp)
        assertEquals(90f, v.hindcastHighTemp)
        assertEquals("the 05:00 low is a fresh prior for 06:00", 55f, v.lowTemp)
        assertEquals(50f, v.hindcastLowTemp)
        assertEquals(2, p.lines.count { it.tag == "SNAPSHOT_SKIP_HINDCAST" })
    }

    /** Emulator 2026-11-06: Open-Meteo's 08:54 fetch sent 46.6 but the row kept Nov 4's 57 (~50 h old). */
    @Test
    fun `after 6 am a stale prior low counts as missing, and the first fetch after 6 am then holds`() {
        val nov4 = at(4) - 48 * 3_600_000L
        val staleRow = stored(today, 74f, 57f, nov4, predicted = today.minusDays(2))
        val p = plan(listOf(day(today, 72.2f, 46.6f)), listOf(staleRow), nowMs = at(8))
        p.lines.forEach { println("${it.tag} ${it.message}") }
        val v = p.write.single().values
        assertEquals(46.6f, v.lowTemp)
        assertEquals(72.2f, v.highTemp)
        assertNull(v.hindcastLowTemp)
        assertTrue(p.lines.any { it.tag == "SNAPSHOT_HINDCAST_ACCEPTED" })

        val later = plan(listOf(day(today, 72.2f, 44f)), listOf(staleRow, stored(today, 72.2f, 46.6f, at(8))), nowMs = at(11))
        assertEquals("a later hindcast does not move it", 46.6f, later.write.single().values.lowTemp)
        assertEquals(44f, later.write.single().values.hindcastLowTemp)
    }

    @Test
    fun `the prior is the newest by prediction date, then batch, then fetch`() {
        // The prior decides re-stamp vs write: a fetch equal to it is only re-stamped.
        val tomorrow = today.plusDays(1)
        val p = plan(
            listOf(day(tomorrow, 81f, 50f)),
            listOf(
                stored(tomorrow, 70f, 50f, fetchedAt = at(5), predicted = today.minusDays(1), ref = "older-prediction"),
                stored(tomorrow, 81f, 50f, fetchedAt = at(4), batch = at(5), ref = "newest-batch"),
                stored(tomorrow, 82f, 50f, fetchedAt = at(5), batch = at(4), ref = "newest-fetch"),
            ),
            nowMs = at(17),
        )
        assertTrue(p.write.isEmpty())
        assertEquals(listOf("newest-batch"), p.restamp)
    }

    @Test
    fun `an unchanged row is re-stamped, not written - unless the user refreshed`() {
        val prior = stored(today.plusDays(1), 70f, 50f, fetchedAt = at(1), ref = "prior")
        val quiet = plan(listOf(day(today.plusDays(1), 70f, 50f)), listOf(prior))
        assertTrue(quiet.write.isEmpty())
        assertEquals(listOf("prior"), quiet.restamp)
        assertTrue(quiet.lines.any { it.tag == "SNAPSHOT_SKIP" })

        val refresh = plan(listOf(day(today.plusDays(1), 70f, 50f)), listOf(prior), userRefresh = true)
        assertEquals(1, refresh.write.size)
        assertTrue(refresh.restamp.isEmpty())
        assertTrue(refresh.lines.any { it.tag == "SNAPSHOT_SAVE" && it.message.endsWith("user_refresh=true") })

        // A user Refresh within a minute of the prior write is a duplicate: re-stamped.
        val dup = plan(listOf(day(today.plusDays(1), 70f, 50f)), listOf(prior), nowMs = at(1) + 30_000L, userRefresh = true)
        assertEquals(listOf("prior"), dup.restamp)
    }

    @Test
    fun `a row that fills a missing side is an upgrade`() {
        val p = plan(listOf(day(today.plusDays(1), 70f, 50f)), listOf(stored(today.plusDays(1), 70f, null, at(1))))
        assertEquals(1, p.write.size)
        assertTrue(p.lines.any { it.tag == "SNAPSHOT_UPGRADE" })
    }

    @Test
    fun `today with no low keeps the newest stored low that is recent`() {
        val p = plan(
            listOf(day(today, 70f, null)),
            listOf(stored(today, 69f, 48f, fetchedAt = at(1)), stored(today, 69f, null, fetchedAt = at(2))),
            nowMs = at(4),
        )
        assertEquals(48f, p.write.single().values.lowTemp)
    }

    @Test
    fun `a window this fetch did not cover keeps the prior summary`() {
        val p = plan(
            listOf(day(today.plusDays(5), 70f, 50f, DailyHourlySummaries.Summary(nightPrecipMax = 30))),
            listOf(stored(today.plusDays(5), 70f, 50f, at(1), summary = DailyHourlySummaries.Summary(noonCloudPercent = 40, nightPrecipMax = 10))),
        )
        val summary = p.write.single().values.summary
        assertEquals(40, summary.noonCloudPercent)
        assertEquals(30, summary.nightPrecipMax)
        assertNull(summary.dayPrecipMax)
    }

    /**
     * Fold 4, OWM 2026-11-19: the 16:26 row on -122.088 held 53.22/50.09; the 17:25 fetch came from a
     * fix 0.001° away (-122.089, a new key) carrying only the evening, 53.13/52.88. With exact-key priors
     * the guard saw none and stored the evening as today's range (a dot). The neighbour is the same site.
     */
    @Test
    fun `a same-site neighbour key's pre-cutoff row holds today's extremes but is never re-stamped`() {
        val neighbour = listOf(
            stored(today, 53.22f, 50.09f, at(13), ref = "neighbour-13", exactKey = false),
            stored(today, 54.34f, 50.09f, at(7), ref = "neighbour-07", exactKey = false),
        )
        val p = plan(listOf(day(today, 53.13f, 52.88f)), neighbour, nowMs = at(17))
        p.lines.forEach { println("${it.tag} ${it.message}") }
        val v = p.write.single().values
        assertEquals("13:00 high is a fresh prior for 16:00", 53.22f, v.highTemp)
        assertEquals(53.13f, v.hindcastHighTemp)
        assertEquals("07:00 is the first low after 06:00 (no pre-06:00 row)", 50.09f, v.lowTemp)
        assertEquals(52.88f, v.hindcastLowTemp)
        assertTrue(p.restamp.isEmpty())
        assertTrue(p.lines.none { it.tag == "SNAPSHOT_HINDCAST_ACCEPTED" })
        assertTrue(p.lines.any { it.tag == "SNAPSHOT_SKIP_HINDCAST" && it.message.contains("neighbour_rows=2") })

        // The same values on a neighbour are not "unchanged": this key gets its own row, the neighbour no re-stamp.
        val tomorrow = today.plusDays(1)
        val q = plan(listOf(day(tomorrow, 60f, 45f)), listOf(stored(tomorrow, 60f, 45f, at(13), ref = "n", exactKey = false)), nowMs = at(17))
        assertEquals(listOf(tomorrow), q.write.map { it.date })
        assertTrue(q.restamp.isEmpty())
    }

    /**
     * Fold-4, OWM 2026-12-07 12:46: OWM was fetched the previous evening (20:52, 9.1 h before 06:00
     * > 6 h max prior age), then fetched at 12:46 with HIGH_ONLY (low = null). Keeping the stale
     * prior low preserves 41.2° and emits no misleading hindcast log lines.
     */
    @Test
    fun `today HIGH_ONLY after 6 am with a stale prior keeps the prior low without hindcast log noise`() {
        val prevEvening = at(6) - 9 * 3_600_000L - 8 * 60_000L // 20:52 yesterday (9.1 h before 06:00)
        val prior = stored(today, 57.4f, 41.2f, fetchedAt = prevEvening, predicted = today.minusDays(1))
        val p = plan(listOf(day(today, 59.0f, null)), listOf(prior), nowMs = at(12) + 46 * 60_000L)
        p.lines.forEach { println("${it.tag} ${it.message}") }
        val v = p.write.single().values
        assertEquals(59.0f, v.highTemp)
        assertEquals(41.2f, v.lowTemp)
        assertNull(v.hindcastLowTemp)
        assertTrue("null sent is not a hindcast accepted", p.lines.none { it.tag == "SNAPSHOT_HINDCAST_ACCEPTED" })
        assertTrue("null sent is not a hindcast skipped", p.lines.none { it.tag == "SNAPSHOT_SKIP_HINDCAST" })
    }

    /** MST/PDT 05:30 fetch (before 06:00 cutoff) after the 05:00 slot elapsed sends HIGH_ONLY (low = null). */
    @Test
    fun `today HIGH_ONLY before 6 am keeps the earlier morning low via keptTodayLow`() {
        val earlier = stored(today, 58f, 41.2f, fetchedAt = at(2))
        val p = plan(listOf(day(today, 59.5f, null)), listOf(earlier), nowMs = at(5) + 30 * 60_000L)
        val v = p.write.single().values
        assertEquals(59.5f, v.highTemp)
        assertEquals(41.2f, v.lowTemp)
    }

    @Test
    fun `nativeDailyHighTemp stays paired with highTemp across 16h cutoff and dedup`() {
        val tomorrow = today.plusDays(1)
        val priorTomorrow = stored(tomorrow, 60f, 42f, fetchedAt = at(2)).let {
            it.copy(values = it.values.copy(nativeDailyHighTemp = 62f))
        }
        // Only nativeDailyHighTemp changed (62 -> 63): must write a new row, not re-stamp.
        val moved = plan(
            listOf(day(tomorrow, 60f, 42f).copy(nativeDailyHighTemp = 63f)),
            listOf(priorTomorrow),
            nowMs = at(4),
        )
        assertEquals(listOf(63f), moved.write.map { it.values.nativeDailyHighTemp })
        assertTrue(moved.restamp.isEmpty())

        // After 16:00 cutoff today, highTemp is held from pre-cutoff 14:00 (60f), so nativeDailyHighTemp
        // must also hold 14:00's 62f instead of mixing in 17:00's 65f.
        val preCutoff = stored(today, 60f, 40f, fetchedAt = at(14)).let {
            it.copy(values = it.values.copy(nativeDailyHighTemp = 62f))
        }
        val afterCutoff = plan(
            listOf(day(today, 64f, 40f).copy(nativeDailyHighTemp = 65f)),
            listOf(preCutoff),
            nowMs = at(17),
        )
        val v = afterCutoff.write.single().values
        assertEquals(60f, v.highTemp)
        assertEquals(64f, v.hindcastHighTemp)
        assertEquals(62f, v.nativeDailyHighTemp)
    }
}
