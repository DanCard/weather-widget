package com.weatherwidget.shared.actuals

import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.shared.stats.AccuracyBreakdown
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId

/**
 * A past day's forecast overlay (the right/yellow bar) settles to the solar 5-hour-prior forecast
 * (high <= sunset − 2 h − 5 h, low <= sunrise − 5 h), unless the newest pre-cutoff fetch is stale
 * (> 8 h before the cutoff), in which case the earliest pre-extreme post-cutoff fetch stands in.
 * See plans/261213-solar-5h-prior-cutoffs-and-audit.md and plans/261214-sunset-based-high-cutoff.md.
 */
@Category(ShortDuration::class)
class ForecastOverlaySettleTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val day = LocalDate.of(2026, 10, 3)
    private val dateMs = day.toEpochDay() * 86_400_000L
    private val todayMs = day.plusDays(1).toEpochDay() * 86_400_000L
    private val lat = 37.4166
    private val lon = -122.0889

    private fun at(hour: Int, minute: Int = 0, plusDays: Long = 0) =
        day.plusDays(plusDays).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun fc(
        fetchedAt: Long,
        high: Float?,
        low: Float?,
        source: String = "OPEN_METEO",
        climate: Boolean = false,
        siteLat: Double = lat,
        date: Long = dateMs,
        lastConfirmedAt: Long = fetchedAt,
    ) = DailyHistoryMaintenance.ForecastHistoryRow(
        dateMs = date, source = source, locationLat = siteLat, locationLon = lon,
        highTemp = high, lowTemp = low, precipAmountMm = null, condition = "Clear",
        fetchedAt = fetchedAt, lastConfirmedAt = lastConfirmedAt, isClimateNormal = climate,
    )

    private fun history(
        highAt: Long? = at(16, 15),
        lowAt: Long? = at(5, 15),
        frozenHigh: Float? = 89f,
        frozenLow: Float? = 58f,
        source: String = "OPEN_METEO",
        date: Long = dateMs,
    ) = DailyHistory(
        date = date, source = source, locationLat = lat, locationLon = lon,
        computedHighTemp = 91.6f, computedLowTemp = 59.0f, condition = "Clear", updatedAt = 0L,
        forecastHighTemp = frozenHigh, forecastLowTemp = frozenLow,
        computedHighAt = highAt, computedLowAt = lowAt,
    )

    /** Fetch sequence spanning prior evening through late hindcast. */
    private val oct3 = listOf(
        fc(at(20, 30, plusDays = -1), 89.5f, 59.5f),
        fc(at(2, 48), 90.0f, 59.9f),
        fc(at(4, 48), 90.0f, 58.3f),
        fc(at(6, 21), 90.3f, 59.3f),
        fc(at(10, 35), 91.3f, 58.1f),
        fc(at(15, 47), 88.9f, 58.1f),
        fc(at(16, 40), 90.1f, 58.1f),
        fc(at(22, 25), 89.0f, 58.0f),
    )

    @Test
    fun `oct 3 settles to the solar 5h-prior fetch, ignoring later cheating updates`() {
        val settled = ForecastOverlaySettle.settle(history(), oct3, todayMs, zone)!!
        assertEquals(91.3f, settled.row.forecastHighTemp) // 10:35, newest <= Oct 3 solar high cutoff (sunset − 7 h ≈ 11:48)
        assertEquals(59.5f, settled.row.forecastLowTemp) // D-1 20:30, newest <= Oct 3 solar low cutoff (sunrise − 5 h ≈ 02:06)
        assertEquals(at(10, 35), settled.highFetchedAt)
        assertEquals(at(20, 30, plusDays = -1), settled.lowFetchedAt)
    }

    @Test
    fun `a fetch at the exact solar 5h-prior high and low cutoff still counts`() {
        val lowCut = AccuracyBreakdown.lowCutoffMs(day, zone, lat, lon)
        val highCut = AccuracyBreakdown.highCutoffMs(day, zone, lat, lon)
        val rows = listOf(
            fc(lowCut - 3_600_000L, 88.0f, 57.0f),
            fc(lowCut, 88.5f, 57.5f),
            fc(lowCut + 60_000L, 89.0f, 58.0f),
            fc(highCut, 90.1f, 58.5f),
            fc(highCut + 60_000L, 91.9f, 59.9f),
        )
        val settled = ForecastOverlaySettle.settle(history(), rows, todayMs, zone)!!
        assertEquals(90.1f, settled.row.forecastHighTemp)
        assertEquals(57.5f, settled.row.forecastLowTemp)
    }

    @Test
    fun `stale pre-cutoff prior (over 8 h old) falls back to earliest post-cutoff pre-extreme fetch`() {
        val lowCut = AccuracyBreakdown.lowCutoffMs(day, zone, lat, lon)
        val highCut = AccuracyBreakdown.highCutoffMs(day, zone, lat, lon)
        // Pre-cutoff fetches are > 8 h before their cutoffs:
        val rows = listOf(
            fc(lowCut - 11 * 3_600_000L, 85f, 61f),
            fc(highCut - 10 * 3_600_000L, 86f, null),
            fc(lowCut + 30 * 60_000L, null, 58.2f),
            fc(lowCut + 2 * 3_600_000L, null, 57.9f), // later pre-low fetch, must lose to earliest
            fc(highCut + 30 * 60_000L, 87.4f, null),
            fc(highCut + 3 * 3_600_000L, 89.9f, null), // later pre-high fetch, must lose to earliest
        )
        val settled = ForecastOverlaySettle.settle(history(), rows, todayMs, zone)!!
        assertEquals(87.4f, settled.row.forecastHighTemp)
        assertEquals(58.2f, settled.row.forecastLowTemp)
        assertEquals(highCut + 30 * 60_000L, settled.highFetchedAt)
        assertEquals(lowCut + 30 * 60_000L, settled.lowFetchedAt)
    }

    @Test
    fun `pre-cutoff row first fetched over 8 h early still wins when re-confirmed within 8 h of cutoff`() {
        val rows = listOf(
            // First fetched D-1 10:00, re-confirmed D 05:00 (within 8 h of Oct 3 low ~02:06 & high ~11:48 cutoffs)
            fc(at(10, 0, plusDays = -1), 86.5f, 56.5f, lastConfirmedAt = at(5, 0)),
            fc(at(13, 0), 91.0f, 58.0f), // post-cutoff cheating fetch
        )
        val settled = ForecastOverlaySettle.settle(history(), rows, todayMs, zone)!!
        assertEquals(86.5f, settled.row.forecastHighTemp)
        assertEquals(56.5f, settled.row.forecastLowTemp)
    }

    @Test
    fun `stale pre-cutoff prior beats post-extreme hindcast when no pre-extreme post-cutoff fetch exists`() {
        val rows = listOf(
            fc(at(12, 0, plusDays = -1), 84f, 55f), // > 8 h stale before both cutoffs
            fc(at(17, 0), 92f, 60f), // post-extreme hindcast for both
        )
        val settled = ForecastOverlaySettle.settle(history(), rows, todayMs, zone)!!
        assertEquals(84f, settled.row.forecastHighTemp)
        assertEquals(55f, settled.row.forecastLowTemp)
    }

    @Test
    fun `early morning high before 09_00 caps high cutoff at computedHighAt`() {
        val rows = listOf(
            fc(at(22, 0, plusDays = -1), 62f, 45f),
            fc(at(5, 0), 65f, 46f), // after 01:00 high, must not be used for high
        )
        val settled = ForecastOverlaySettle.settle(history(highAt = at(1, 0)), rows, todayMs, zone)!!
        assertEquals(62f, settled.row.forecastHighTemp)
        assertEquals(45f, settled.row.forecastLowTemp)
    }

    @Test
    fun `validity is per field - a later batch without a low still serves the high`() {
        // NWS drops the low from morning batches once the night is ending.
        val nws = listOf(
            fc(at(22, 0, plusDays = -1), 88f, 57f, "NWS"),
            fc(at(8, 0), 91f, null, "NWS"),
            fc(at(14, 0), 94f, null, "NWS"), // after 09:00 cutoff, ignored
        )
        val settled = ForecastOverlaySettle.settle(history(source = "NWS"), nws, todayMs, zone)!!
        assertEquals(91f, settled.row.forecastHighTemp)
        assertEquals(57f, settled.row.forecastLowTemp)
    }

    @Test
    fun `degenerate, climate-normal and generic-gap rows never qualify`() {
        val rows = listOf(
            fc(at(23, 0, plusDays = -1), 87f, 57f),
            fc(at(8, 0), 70f, 70f), // degenerate high == low
            fc(at(8, 15), 75f, 55f, climate = true),
            fc(at(8, 30), 99f, 40f, source = "GENERIC_GAP"),
        )
        val settled = ForecastOverlaySettle.settle(history(lowAt = at(23, 0)), rows, todayMs, zone)!!
        assertEquals(87f, settled.row.forecastHighTemp)
        assertEquals(57f, settled.row.forecastLowTemp)
    }

    @Test
    fun `another site's forecast for the same day is ignored`() {
        val lviv = listOf(fc(at(8, 0), 66f, 49f, siteLat = 49.842))
        assertNull(ForecastOverlaySettle.settle(history(), lviv, todayMs, zone))
    }

    @Test
    fun `no fetch before the extreme keeps the existing value for that side`() {
        val onlyAfter = listOf(fc(at(17, 0), 90f, 61f))
        assertNull(ForecastOverlaySettle.settle(history(), onlyAfter, todayMs, zone))
    }

    @Test
    fun `forecast-only past rows settle to 5h-prior while today is left alone`() {
        val forecastOnly = history(highAt = null, lowAt = null)
        val settled = ForecastOverlaySettle.settle(forecastOnly, oct3, todayMs, zone)!!
        assertEquals(91.3f, settled.row.forecastHighTemp)
        assertEquals(59.5f, settled.row.forecastLowTemp)

        val todayRow = history(date = todayMs)
        assertNull(ForecastOverlaySettle.settle(todayRow, oct3.map { it.copy(dateMs = todayMs) }, todayMs, zone))
    }

    @Test
    fun `already settled rows produce no write`() {
        val settled = ForecastOverlaySettle.settle(history(), oct3, todayMs, zone)!!.row
        assertNull(ForecastOverlaySettle.settle(settled, oct3, todayMs, zone))
    }

    @Test
    fun `extreme reached is the first point within half a degree`() {
        data class P(val t: Long, val v: Float)
        val series = listOf(P(1, 59.8f), P(2, 90.8f), P(3, 91.2f), P(4, 91.4f), P(5, 85f), P(6, 59.6f), P(7, 59.4f))
        fun reached(target: Float, high: Boolean) =
            ForecastOverlaySettle.firstReachedAt(series, { it.t }, { it.v }, target, isHigh = high)
        assertEquals(3L, reached(91.4f, true)) // 91.2 is within 0.5; 90.8 is not
        assertEquals(1L, reached(59.4f, false)) // 59.8 at the start is already within 0.5 of the low
        assertEquals(null, ForecastOverlaySettle.firstReachedAt(emptyList<P>(), { it.t }, { it.v }, 1f, true))
    }

    @Test
    fun `plan logs one line per settled row`() {
        val plan = DailyHistoryMaintenance.planSettledForecastOverlays(oct3, listOf(history()), todayMs, zone)
        assertEquals(1, plan.rows.size)
        assertEquals(1, plan.logs.size)
        assert(plan.logs.single().contains("high=89.0->91.3")) { plan.logs.single() }
    }

    @Test
    fun `settle copies nativeDailyHighTemp from the exact same 5h-prior highRow`() {
        val nws = listOf(
            fc(at(22, 0, plusDays = -1), 59.5f, 40f, source = "NWS").copy(nativeDailyHighTemp = 61f),
            fc(at(8, 30), 61f, null, source = "NWS").copy(nativeDailyHighTemp = 63f), // picked for <= solar high cutoff
            fc(at(12, 0), 60f, null, source = "NWS").copy(nativeDailyHighTemp = 62f), // after Oct 3 solar high cutoff (~11:48), ignored
            fc(at(17, 0), 59f, null, source = "NWS").copy(nativeDailyHighTemp = 64f), // after peak, ignored
        )
        val initial = history(source = "NWS", frozenHigh = 59f, frozenLow = 40f).copy(nativeDailyHighTemp = 64f)
        val settled = ForecastOverlaySettle.settle(initial, nws, todayMs, zone)!!
        assertEquals(61f, settled.row.forecastHighTemp)
        assertEquals(63f, settled.row.nativeDailyHighTemp)
        assertNull("already settled row produces no write", ForecastOverlaySettle.settle(settled.row, nws, todayMs, zone))
    }
}
