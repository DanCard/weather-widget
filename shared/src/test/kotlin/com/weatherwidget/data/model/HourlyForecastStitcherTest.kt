package com.weatherwidget.data.model

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class HourlyForecastStitcherTest {

    private val now = 10_000L
    private val lat = 37.0
    private val lon = -122.0

    private fun fc(
        dateTime: Long,
        temperature: Float,
        condition: String,
        cloudCover: Int? = null,
        cloudCoverLow: Int? = null,
        cloudCoverMid: Int? = null,
        cloudCoverHigh: Int? = null,
        precipProbability: Int? = null,
        precipAmountMm: Float? = null,
        source: String = "NWS",
        fetchedAt: Long,
        rowLat: Double? = lat,
        rowLon: Double? = lon,
    ) = HourlyForecast(
        dateTime = dateTime,
        temperature = temperature,
        condition = condition,
        cloudCover = cloudCover,
        cloudCoverLow = cloudCoverLow,
        cloudCoverMid = cloudCoverMid,
        cloudCoverHigh = cloudCoverHigh,
        precipProbability = precipProbability,
        precipAmountMm = precipAmountMm,
        source = source,
        fetchedAt = fetchedAt,
        locationLat = rowLat,
        locationLon = rowLon,
    )

    private fun stitch(rows: List<HourlyForecast>) = stitch(rows, emptyList())

    private fun stitch(current: List<HourlyForecast>, history: List<HourlyForecast>) =
        HourlyForecastStitcher.stitch(current + history, centerLat = lat, centerLon = lon, nowMs = now)

    @Test
    fun `future hour - live row wins and missing cloud cover is backfilled from history`() {
        val future = now + 5_000L
        val current = listOf(fc(future, 70f, "Clear", cloudCover = null, precipProbability = 10, precipAmountMm = 1.2f, fetchedAt = 200L))
        val history = listOf(fc(future, 68f, "Cloudy", cloudCover = 88, precipProbability = 30, precipAmountMm = 3.4f, fetchedAt = 100L))

        val stitched = stitch(current, history)

        assertEquals(1, stitched.size)
        val row = stitched.first()
        assertEquals(70f, row.temperature, 0f) // live wins for future hours
        assertEquals("Clear", row.condition)
        assertEquals(88, row.cloudCover) // backfilled from history
        assertEquals(10, row.precipProbability) // live value kept
        assertEquals(1.2f, row.precipAmountMm!!, 0f)
    }

    @Test
    fun `past hour - fresh pre-hour snapshot wins over post-hour live hindcast`() {
        val past = now - 5_000L // 5_000L
        // Post-hour live fetch (9_000L > 5_000L) is a hindcast; the pre-hour snapshot (1_000L) is the
        // forecast in effect when the hour arrived (plans/261113-no-hindcasts-unless-prior-missing.md).
        val current = listOf(fc(past, 76f, "Sunny", cloudCover = 5, precipProbability = 10, fetchedAt = 9_000L))
        val history = listOf(fc(past, 71f, "Cloudy", cloudCover = 60, precipProbability = 80, fetchedAt = 1_000L))

        val stitched = stitch(current, history)

        assertEquals(1, stitched.size)
        val row = stitched.first()
        assertEquals(71f, row.temperature, 0f) // pre-hour forecast, not post-hour hindcast
        assertEquals("Cloudy", row.condition)
        assertEquals(60, row.cloudCover)
        assertEquals(80, row.precipProbability)
    }

    @Test
    fun `past hour - pre-hour live forecast wins over older pre-hour history snapshot`() {
        val past = now - 5_000L // 5_000L
        // Both were fetched before the hour: freshest pre-hour forecast wins.
        val current = listOf(fc(past, 76f, "Sunny", cloudCover = 5, fetchedAt = 4_000L))
        val history = listOf(fc(past, 71f, "Cloudy", cloudCover = 60, fetchedAt = 1_000L))

        val stitched = stitch(current, history)

        assertEquals(1, stitched.size)
        val row = stitched.first()
        assertEquals(76f, row.temperature, 0f)
        assertEquals("Sunny", row.condition)
        assertEquals(5, row.cloudCover)
    }

    @Test
    fun `past hour - live supplies temp while pre-hour history backfills cloud cover`() {
        val past = now - 5_000L
        // Live was fetched before the hour (4_500L <= 5_000L) but dropped skyCover; history (4_000L) backfills it.
        val current = listOf(fc(past, 76f, "Sunny", cloudCover = null, fetchedAt = 4_500L))
        val history = listOf(
            fc(past, 71f, "Clear", cloudCover = null, fetchedAt = 1_000L),
            fc(past, 73f, "Cloudy", cloudCover = 60, fetchedAt = 4_000L),
        )

        val row = stitch(current, history).first()
        assertEquals(76f, row.temperature, 0f) // live pre-hour temp
        assertEquals(60, row.cloudCover) // backfilled from history
    }

    @Test
    fun `past hour with no live row keeps its fresh pre-hour history snapshot`() {
        val past = now - 5_000L
        val history = listOf(
            fc(past, 79f, "Hot", fetchedAt = 1_000L),   // pre-hour prediction
            fc(past, 73f, "Mild", fetchedAt = 8_000L),  // post-hour revision
        )

        val row = stitch(emptyList(), history).first()
        assertEquals(79f, row.temperature, 0f) // pre-hour snapshot wins
        assertEquals("Hot", row.condition)
    }

    @Test
    fun `past hour with no pre-hour snapshot falls back to available snapshot`() {
        val past = now - 5_000L
        // If app was installed after the hour, only post-hour snapshots exist; fall back to earliest available.
        val history = listOf(
            fc(past, 73f, "Mild", fetchedAt = 8_000L),
        )

        val row = stitch(emptyList(), history).first()
        assertEquals(73f, row.temperature, 0f)
        assertEquals("Mild", row.condition)
    }

    @Test
    fun `past hour with no pre-hour row - earliest fetch wins in any input order`() {
        val past = now - 5_000L
        val live = fc(past, 75f, "Live", fetchedAt = 9_500L)
        val history = listOf(
            fc(past, 73f, "Mid", fetchedAt = 8_000L),
            fc(past, 70f, "Earliest", fetchedAt = 6_000L),
            fc(past, 74f, "Late", fetchedAt = 9_000L),
        )

        for (order in listOf(history, history.reversed(), history.shuffled(kotlin.random.Random(7)))) {
            assertEquals("Earliest", stitch(listOf(live), order).single().condition)
        }
    }

    @Test
    fun `past hour - newer pre-hour history snapshot beats older pre-hour live row`() {
        val past = now - 5_000L
        val current = listOf(fc(past, 76f, "Older", fetchedAt = 2_000L))
        val history = listOf(fc(past, 71f, "Newer", fetchedAt = 4_000L))

        assertEquals("Newer", stitch(current, history).single().condition)
    }

    @Test
    fun `null field borrows from the nearest pre-hour snapshot, not list order or a hindcast`() {
        val past = now - 5_000L
        val current = listOf(fc(past, 76f, "Sunny", cloudCover = null, fetchedAt = 4_500L))
        val history = listOf(
            fc(past, 70f, "LongRange", cloudCover = 10, fetchedAt = 500L), // older, listed first
            fc(past, 73f, "Recent", cloudCover = 60, fetchedAt = 4_000L),
            fc(past, 72f, "Hindcast", cloudCover = 95, fetchedAt = 9_000L),
        )

        val row = stitch(current, history).single()
        assertEquals("Sunny", row.condition)
        assertEquals(60, row.cloudCover)
    }

    /** Today's 23:00 uses 0 h lead before midnight, and switches to 5 h prior once the day becomes historical. */
    @Test
    fun `yesterday's hour keeps pre-hour on today and switches to 5h-prior across midnight`() {
        val zone = java.time.ZoneId.of("America/Los_Angeles")
        val day = java.time.LocalDate.of(2026, 10, 26)
        fun at(h: Int, m: Int, d: java.time.LocalDate = day) = d.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
        val hour = at(23, 0)
        val history = listOf(
            fc(hour, 62f, "FiveHourPrior", fetchedAt = at(18, 0)),
            fc(hour, 61f, "FourHourCheat", fetchedAt = at(19, 0)),
            fc(hour, 60f, "PreHour", fetchedAt = at(22, 40)),
            fc(hour, 55f, "Hindcast", fetchedAt = at(23, 30)),
        )
        fun stitchAt(nowMs: Long, historicalLeadMs: Long = SettledForecastPick.HISTORICAL_LEAD_MS) =
            HourlyForecastStitcher.stitch(history, lat, lon, nowMs, zone, historicalLeadMs).single().condition
        assertEquals("PreHour", stitchAt(at(23, 59)))
        assertEquals("FiveHourPrior", stitchAt(at(0, 1, day.plusDays(1))))
        assertEquals("PreHour", stitchAt(at(0, 1, day.plusDays(1)), historicalLeadMs = 0L))
    }

    /**
     * Today's preceding night ((today - 1) 8pm -> today 8am) stays pre-hour for rain across
     * midnight so DaySourceComparison, UpcomingRainfall, and DailyHistoryRun never split one night
     * at 00:00, while temperature/condition still switch to 5h-prior at midnight.
     */
    @Test
    fun `yesterday evening after 8pm keeps pre-hour rain on today while temp switches to 5h-prior`() {
        val zone = java.time.ZoneId.of("America/Los_Angeles")
        val yesterday = java.time.LocalDate.of(2026, 12, 27)
        val today = yesterday.plusDays(1)
        fun at(d: java.time.LocalDate, h: Int, m: Int = 0) = d.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

        val hour19 = at(yesterday, 19) // before yesterday 8pm -> historical (5h prior for rain too)
        val hour21 = at(yesterday, 21) // inside today's preceding night -> pre-hour for rain, 5h prior for temp
        val rows = listOf(
            fc(hour19, 58f, "Prior19", precipProbability = 20, precipAmountMm = 1f, fetchedAt = at(yesterday, 13)),
            fc(hour19, 57f, "PreHour19", precipProbability = 80, precipAmountMm = 5f, fetchedAt = at(yesterday, 18)),
            fc(hour21, 56f, "Prior21", precipProbability = 25, precipAmountMm = 2f, fetchedAt = at(yesterday, 15)),
            fc(hour21, 55f, "PreHour21", precipProbability = 90, precipAmountMm = 6f, fetchedAt = at(yesterday, 20)),
        )

        val stitched = HourlyForecastStitcher.stitch(rows, lat, lon, nowMs = at(today, 4), zone = zone)
            .associateBy { it.dateTime }

        val r19 = stitched.getValue(hour19)
        assertEquals("Prior19", r19.condition)
        assertEquals(20, r19.precipProbability)
        assertEquals(1f, r19.precipAmountMm!!, 0.001f)

        val r21 = stitched.getValue(hour21)
        assertEquals("Temp/condition still switches to 5h-prior across midnight", "Prior21", r21.condition)
        assertEquals("Today's preceding-night rain stays pre-hour", 90, r21.precipProbability)
        assertEquals("Today's preceding-night rain amount stays pre-hour", 6f, r21.precipAmountMm!!, 0.001f)
    }

    /**
     * Today's hourly cheat forecasts stay visible during cheat time and revert to 5h-prior once
     * each typical extreme time passes: morning (00:00..08:00) at 09:00 and remaining completed
     * hours (e.g. 15:00 peak) at 17:00 (5 PM), while the current clock hour and today's rain stay
     * pre-hour. plans/261212-cheat-forecast-hourly-revert-and-strict-comparison.md
     */
    @Test
    fun `today reverts morning hours at 9am and afternoon peak at 5pm while keeping current hour and rain pre-hour`() {
        val zone = java.time.ZoneId.of("America/Los_Angeles")
        val today = java.time.LocalDate.of(2026, 12, 12)
        fun at(h: Int, m: Int = 0) = today.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

        val hour8am = at(8, 0)
        val hour9am = at(9, 0)
        val hour3pm = at(15, 0)
        val hour5pm = at(17, 0)

        val rows = listOf(
            // 8 AM morning trough: 00:01 non-cheat (41.45°) vs 07:00 1h-cheat (40.10°), rain 20% -> 60%
            fc(hour8am, 41.45f, "NonCheat8a", precipProbability = 20, precipAmountMm = 0.2f, fetchedAt = at(0, 1)),
            fc(hour8am, 40.10f, "Cheat8a", precipProbability = 60, precipAmountMm = 0.8f, fetchedAt = at(7, 0)),
            // 9 AM hour (current clock hour at 09:15): 00:01 non-cheat vs 07:00 pre-hour
            fc(hour9am, 47.16f, "NonCheat9a", fetchedAt = at(0, 1)),
            fc(hour9am, 46.36f, "PreHour9a", fetchedAt = at(7, 0)),
            // 3 PM afternoon peak: 07:00 non-cheat (56.41°) vs 11:08 4h-cheat (55.51°), rain 10% -> 50%
            fc(hour3pm, 56.41f, "NonCheat3p", precipProbability = 10, precipAmountMm = 0.1f, fetchedAt = at(7, 0)),
            fc(hour3pm, 55.51f, "Cheat3p", precipProbability = 50, precipAmountMm = 0.5f, fetchedAt = at(11, 8)),
            // 5 PM hour (current clock hour at 17:15): 11:00 non-cheat vs 16:00 pre-hour
            fc(hour5pm, 50.74f, "NonCheat5p", fetchedAt = at(11, 0)),
            fc(hour5pm, 50.32f, "PreHour5p", fetchedAt = at(16, 0)),
        )

        fun byHour(nowMs: Long, historicalLeadMs: Long = SettledForecastPick.HISTORICAL_LEAD_MS) =
            HourlyForecastStitcher.stitch(rows, lat, lon, nowMs, zone, historicalLeadMs).associateBy { it.dateTime }

        // 08:30 (before 9 AM): 8 AM keeps 07:00 cheat (40.10°).
        val at0830 = byHour(at(8, 30))
        assertEquals(40.10f, at0830.getValue(hour8am).temperature, 0.001f)

        // 09:15 (after 9 AM, before 5 PM): 8 AM reverts temp to 00:01 non-cheat (41.45°), while
        // today's rain stays pre-hour (60%) and current hour 9 AM stays pre-hour (46.36°).
        val at0915 = byHour(at(9, 15))
        assertEquals(41.45f, at0915.getValue(hour8am).temperature, 0.001f)
        assertEquals(60, at0915.getValue(hour8am).precipProbability)
        assertEquals(0.8f, at0915.getValue(hour8am).precipAmountMm!!, 0.001f)
        assertEquals(46.36f, at0915.getValue(hour9am).temperature, 0.001f)

        // 11:20 (cheat time for high): 3 PM is future so shows live cheat (55.51°); 8 AM stays non-cheat.
        val at1120 = byHour(at(11, 20))
        assertEquals(41.45f, at1120.getValue(hour8am).temperature, 0.001f)
        assertEquals(55.51f, at1120.getValue(hour3pm).temperature, 0.001f)

        // 15:30 (3 PM elapsed, still before 5 PM): 3 PM keeps 11:08 cheat (55.51°).
        val at1530 = byHour(at(15, 30))
        assertEquals(55.51f, at1530.getValue(hour3pm).temperature, 0.001f)

        // 17:15 (after 5 PM): 3 PM reverts temp to 07:00 non-cheat (56.41°), while today's rain stays
        // pre-hour (50%) and current hour 5 PM stays pre-hour (50.32°).
        val at1715 = byHour(at(17, 15))
        assertEquals(56.41f, at1715.getValue(hour3pm).temperature, 0.001f)
        assertEquals(50, at1715.getValue(hour3pm).precipProbability)
        assertEquals(50.32f, at1715.getValue(hour5pm).temperature, 0.001f)

        // historicalLeadMs = 0L (used by DailyHistoryRun) keeps all today hours pre-hour.
        val freezeRun = byHour(at(17, 15), historicalLeadMs = 0L)
        assertEquals(40.10f, freezeRun.getValue(hour8am).temperature, 0.001f)
        assertEquals(55.51f, freezeRun.getValue(hour3pm).temperature, 0.001f)
    }

    @Test
    fun `same-site fragments collapse to the freshest, off-site marker is dropped`() {
        val future = now + 5_000L
        val current = listOf(
            // jitter fragment ~10 cm away, stale
            fc(future, 82f, "Hot", fetchedAt = 100L, rowLat = lat + 0.00001, rowLon = lon + 0.00001),
            // same site, fresh
            fc(future, 71f, "Mild", fetchedAt = 9_000L, rowLat = lat, rowLon = lon),
            // genuinely different neighbouring marker (~0.005°), should be excluded entirely
            fc(future, 50f, "Cold", fetchedAt = 9_999L, rowLat = lat + 0.005, rowLon = lon + 0.005),
        )

        val row = stitch(current, emptyList()).first()
        assertEquals(71f, row.temperature, 0f)
    }

    /**
     * The three cases around the no-same-site fallback, which the test above cannot reach: it always
     * supplies a same-site row, so the off-site marker loses on merit and `ifEmpty` never fires.
     *
     * That gap is why an unbounded fallback survived from 72e5a033 to 2026-08-28. Each case here
     * removes the same-site row so the fallback is actually exercised.
     */
    @Test
    fun `hour with no same-site row borrows from a fragment just outside the same-site box`() {
        val future = now + 5_000L
        // 0.0021 deg: outside SAME_SITE_TOLERANCE_DEG (0.002) by a hair, and a real observed value --
        // HourlyForecastLoader records a fragment at 0.0021832886. Blanking this hour is the
        // regression 72e5a033 fixed, so the bound must still admit it.
        val nearlySameSite = fc(future, 71f, "Mild", fetchedAt = 9_000L, rowLat = lat + 0.0021, rowLon = lon)

        val rows = stitch(listOf(nearlySameSite), emptyList())

        assertEquals("the hour must not go blank", 1, rows.size)
        assertEquals(71f, rows.first().temperature, 0f)
    }

    @Test
    fun `hour with no same-site row is left empty rather than borrowing from another place`() {
        val future = now + 5_000L
        // 0.068 deg of longitude: the real gap between the two device sites on 2026-08-28, ~6 km.
        // Inside the caller's +/-0.1 read box, so an unbounded fallback took it.
        val anotherTown = fc(future, 90f, "Hot", fetchedAt = 9_999L, rowLat = lat, rowLon = lon - 0.068)

        val rows = stitch(listOf(anotherTown), emptyList())

        assertTrue(
            "an hour only another site covers must be dropped, not borrowed: $rows",
            rows.isEmpty(),
        )
    }

    @Test
    fun `a borrowed row does not carry another site's coordinates into the result`() {
        val future = now + 5_000L
        val nearby = fc(future, 71f, "Mild", fetchedAt = 9_000L, rowLat = lat + 0.0021, rowLon = lon)

        val row = stitch(listOf(nearby), emptyList()).first()

        // The row keeps its own coordinates by design (toEntity coalesces `locationLat ?: fallback`),
        // so what matters is that they stay close enough that a downstream firstOrNull() adopting them
        // as the render location cannot move the observation blend to another site. That adoption is
        // exactly what happened on 2026-08-28.
        assertTrue(
            "borrowed coordinates must stay within the fallback bound of the centre",
            kotlin.math.abs(row.locationLat!! - lat) <= HourlyForecastStitcher.NEARBY_FALLBACK_TOLERANCE_DEG &&
                kotlin.math.abs(row.locationLon!! - lon) <= HourlyForecastStitcher.NEARBY_FALLBACK_TOLERANCE_DEG,
        )
    }

    @Test
    fun `cloud cover stays null when neither current nor history has it`() {
        val future = now + 5_000L
        val result = stitch(
            rows = listOf(fc(future, 70f, "Clear", fetchedAt = 200L)) + listOf(fc(future, 69f, "Cloudy", fetchedAt = 100L)),
        )
        assertEquals(1, result.size)
        assertNull(result.first().cloudCover)
    }

    @Test
    fun `missing cloud layers are independently backfilled from history`() {
        val future = now + 5_000L
        val row = stitch(
            current = listOf(
                fc(
                    future,
                    70f,
                    "Clear",
                    cloudCover = 90,
                    cloudCoverLow = 5,
                    fetchedAt = 200L,
                ),
            ),
            history = listOf(
                fc(
                    future,
                    69f,
                    "Cloudy",
                    cloudCover = 100,
                    cloudCoverLow = 10,
                    cloudCoverMid = 60,
                    cloudCoverHigh = 95,
                    fetchedAt = 100L,
                ),
            ),
        ).single()

        assertEquals(listOf(90, 5, 60, 95), listOf(row.cloudCover, row.cloudCoverLow, row.cloudCoverMid, row.cloudCoverHigh))
    }

    // ---- Rain keeps any pre-hour forecast (plans/261113-rain-no-hindcast-any-prior.md) ----

    private val hourMs = 3_600_000L

    @Test
    fun `hourly guard adds 2 h over the daily guard so a midnight fetch covers a 7 am winter low`() {
        // Desktop 2026-12-10 Tomorrow.io: 00:03 fetch forecast 43.11 at 07:00 (6.95 h old); 08:42
        // hindcast sent 42.35. Daily stays at 6 h (5.95 h before 06:00 holds 43.11) while hourly
        // adds HOURLY_EXTRA_PRIOR_AGE_HOURS (+2 h -> 8 h), so 07:00 also holds 43.11.
        val hour7am = 100 * hourMs
        val fetch0003 = hour7am - 6 * hourMs - 57 * 60_000L
        val fetch0842 = hour7am + 1 * hourMs + 42 * 60_000L
        val rows = listOf(
            fc(hour7am, 43.11f, "Clear", fetchedAt = fetch0003),
            fc(hour7am, 42.35f, "Clear", fetchedAt = fetch0842),
        )
        assertEquals(6 * hourMs, HindcastGuard.maxPriorAgeMs)
        assertEquals(8 * hourMs, HindcastGuard.hourlyMaxPriorAgeMs)
        val row = HourlyForecastStitcher.stitch(rows, lat, lon, nowMs = hour7am + 4 * hourMs).single()
        println("07:00 picked temp=${row.temperature} fetchedAt=${row.fetchedAt} hourlyGuardMs=${HindcastGuard.hourlyMaxPriorAgeMs}")
        assertEquals(43.11f, row.temperature, 0.001f)
        assertEquals(fetch0003, row.fetchedAt)
    }

    @Test
    fun `rain keeps a 9 h-old prior on today while temperature takes the first hindcast`() {
        val zone = java.time.ZoneId.of("America/Los_Angeles")
        val day = java.time.LocalDate.of(2026, 10, 26)
        val hour = day.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val rows = listOf(
            fc(hour, 60f, "Prior", precipProbability = 61, precipAmountMm = 1.2f, fetchedAt = hour - 9 * hourMs),
            fc(hour, 58f, "Hindcast", precipProbability = 29, precipAmountMm = 0.1f, fetchedAt = hour + 2 * hourMs),
            fc(hour, 57f, "Later", precipProbability = 10, precipAmountMm = 0f, fetchedAt = hour + 3 * hourMs),
        )
        val row = HourlyForecastStitcher.stitch(rows, lat, lon, nowMs = hour + 4 * hourMs, zone = zone).single()
        println("row=$row")
        assertEquals("temperature: the 9 h prior is stale on today, the first hindcast stands in", 58f, row.temperature, 0f)
        assertEquals(61, row.precipProbability)
        assertEquals(1.2f, row.precipAmountMm!!, 0f)
        assertEquals(hour - 9 * hourMs, row.precipFetchedAt)
        assertEquals(hour - 9 * hourMs, row.rainFetchedAt)
    }

    @Test
    fun `historical day uses 6h-prior cutoff and falls back to earliest post-cutoff when stale over 8h`() {
        val zone = java.time.ZoneId.of("America/Los_Angeles")
        val yesterday = java.time.LocalDate.of(2026, 10, 25)
        val today = yesterday.plusDays(1)
        val hour = yesterday.atTime(14, 0).atZone(zone).toInstant().toEpochMilli()
        val nowMs = today.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()

        // Fresh 6h-prior (made at 07:30, 30 min before 08:00 cutoff) beats 13:30 cheating update.
        val freshRows = listOf(
            fc(hour, 70f, "SixHourPrior", cloudCover = 20, precipProbability = 45, fetchedAt = hour - 6 * hourMs - 30 * 60_000L),
            fc(hour, 74f, "LateCheat", cloudCover = 80, precipProbability = 10, fetchedAt = hour - 30 * 60_000L),
            fc(hour, 75f, "Hindcast", cloudCover = 90, precipProbability = 5, fetchedAt = hour + 30 * 60_000L),
        )
        val fresh = HourlyForecastStitcher.stitch(freshRows, lat, lon, nowMs = nowMs, zone = zone).single()
        assertEquals(70f, fresh.temperature, 0f)
        assertEquals(20, fresh.cloudCover)
        assertEquals(45, fresh.precipProbability)

        // Stale prior (made 9 h before the 08:00 cutoff = 15 h before hour) yields to earliest after 08:00 (11:00),
        // while rain still keeps the <= 08:00 prior.
        val staleRows = listOf(
            fc(hour, 68f, "StalePrior", precipProbability = 55, fetchedAt = hour - 15 * hourMs),
            fc(hour, 72f, "EarliestAfter6h", precipProbability = 25, fetchedAt = hour - 3 * hourMs),
            fc(hour, 75f, "Hindcast", precipProbability = 5, fetchedAt = hour + 1 * hourMs),
        )
        val stale = HourlyForecastStitcher.stitch(staleRows, lat, lon, nowMs = nowMs, zone = zone).single()
        assertEquals(72f, stale.temperature, 0f)
        assertEquals(55, stale.precipProbability)
    }

    @Test
    fun `rain with no prior takes the earliest hindcast`() {
        val hour = 100 * hourMs
        val rows = listOf(
            fc(hour, 58f, "Hindcast", precipProbability = 29, fetchedAt = hour + 1 * hourMs),
            fc(hour, 57f, "Later", precipProbability = 10, fetchedAt = hour + 5 * hourMs),
        )
        val row = HourlyForecastStitcher.stitch(rows, lat, lon, nowMs = hour + 6 * hourMs).single()
        assertEquals(29, row.precipProbability)
        assertNull("rain came from the row's own fetch", row.precipFetchedAt)
    }

    @Test
    fun `an hour not yet started takes the newest rain`() {
        val hour = 100 * hourMs
        val rows = listOf(
            fc(hour, 60f, "Older", precipProbability = 61, fetchedAt = hour - 9 * hourMs),
            fc(hour, 57f, "Newer", precipProbability = 10, fetchedAt = hour - 1 * hourMs),
        )
        val row = HourlyForecastStitcher.stitch(rows, lat, lon, nowMs = hour - 30 * 60_000L).single()
        assertEquals(10, row.precipProbability)
        assertNull(row.precipFetchedAt)
    }
}
