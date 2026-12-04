package com.weatherwidget.shared.daily

import com.weatherwidget.data.model.DailyForecastSnapshot
import com.weatherwidget.shared.util.BugReportLogs
import com.weatherwidget.shared.util.PriorDayForecast
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

@Category(ShortDuration::class)
class PriorBarDiagTest {

    private val zone = ZoneId.of("America/Los_Angeles")

    private fun ms(y: Int, m: Int, d: Int, h: Int, min: Int = 0): Long =
        ZonedDateTime.of(y, m, d, h, min, 0, 0, zone).toInstant().toEpochMilli()

    private fun snap(
        date: String,
        high: Float?,
        low: Float?,
        fetchedAt: Long,
        confirmedAt: Long = fetchedAt,
    ) = DailyForecastSnapshot(
        date = date,
        highTemp = high,
        lowTemp = low,
        condition = "Clear",
        fetchedAt = fetchedAt,
        lastConfirmedAt = confirmedAt,
    )

    @Test
    fun formatPastCoversFrozenLiveFallbackAndMissing() {
        val frozen = PriorBarDiag.formatPast(
            pastPrior = PriorDayForecast.Past(57.5f, 53.6f, isFallback = false),
            frozenHigh = 57.5f,
            frozenLow = 53.6f,
            candidateCount = 5,
        )
        assertEquals("57.5/53.6(frozen)", frozen.diag)
        assertEquals("frozen", frozen.signature)

        val live = PriorBarDiag.formatPast(
            pastPrior = PriorDayForecast.Past(57.5f, 53.6f, isFallback = false),
            frozenHigh = null,
            frozenLow = null,
            candidateCount = 5,
        )
        assertEquals("57.5/53.6(live)", live.diag)
        assertEquals("live", live.signature)

        val fallback = PriorBarDiag.formatPast(
            pastPrior = PriorDayForecast.Past(55.3f, 53.3f, isFallback = true),
            frozenHigh = null,
            frozenLow = null,
            candidateCount = 2,
        )
        assertEquals("55.3/53.3(dashed,fallback)", fallback.diag)
        assertEquals("dashed,fallback", fallback.signature)

        assertEquals(PriorBarDiag.Entry("none(no_rows)", "missing(no_rows)"), PriorBarDiag.formatPast(null, null, null, 0))
        assertEquals(PriorBarDiag.Entry("none(incomplete,rows=3)", "missing(incomplete)"), PriorBarDiag.formatPast(null, null, null, 3))
    }

    @Test
    fun formatTodayHandlesSplitAndSameFetchAndMissingSide() {
        val hiRow = snap("2026-12-04", 58.0f, 50.2f, ms(2026, 12, 3, 13, 57))
        val loRow = snap("2026-12-04", 57.1f, 52.0f, ms(2026, 12, 2, 4, 42))

        val split = PriorBarDiag.formatToday(PriorDayForecast.Pick(hiRow, loRow), isStale = true, zone = zone)
        assertEquals("58.0/52.0(dashed,hi=12-03T13:57,lo=12-02T04:42)", split.diag)
        assertEquals("dashed(hi=12-03T13:57,lo=12-02T04:42)", split.signature)

        val same = PriorBarDiag.formatToday(PriorDayForecast.Pick(hiRow, hiRow), isStale = false, zone = zone)
        assertEquals("58.0/50.2(solid,at=12-03T13:57)", same.diag)
        assertEquals("solid(at=12-03T13:57)", same.signature)

        val missingLo = PriorBarDiag.formatToday(PriorDayForecast.Pick(hiRow, null), isStale = false, zone = zone)
        assertEquals("none(hi=58.0,lo=null)", missingLo.diag)
        assertEquals("missing(hi=true,lo=false)", missingLo.signature)
    }

    @Test
    fun formatFutureExplainsMissingAfterCutoffWithoutTickingSignature() {
        val row1 = snap("2026-12-07", 58.1f, 44.3f, ms(2026, 12, 3, 13, 57))
        val at0545 = PriorBarDiag.formatFuture(
            showFuturePriorBar = true,
            isClimateOrGap = false,
            pick = PriorDayForecast.Pick(null, null),
            isStale = false,
            candidates = listOf(row1),
            nowMs = ms(2026, 12, 4, 5, 45),
            zone = zone,
        )
        val at0547 = PriorBarDiag.formatFuture(
            showFuturePriorBar = true,
            isClimateOrGap = false,
            pick = PriorDayForecast.Pick(null, null),
            isStale = false,
            candidates = listOf(row1),
            nowMs = ms(2026, 12, 4, 5, 47),
            zone = zone,
        )
        assertEquals("none(earliest=12-03T13:57>cutoff=12-03T05:45)", at0545.diag)
        assertEquals("none(earliest=12-03T13:57>cutoff=12-03T05:47)", at0547.diag)
        assertEquals("signature must not tick with cutoff clock", at0545.signature, at0547.signature)
        assertEquals("missing(earliest=12-03T13:57)", at0545.signature)

        assertEquals("off", PriorBarDiag.formatFuture(false, false, null, false, emptyList(), ms(2026, 12, 4, 5, 45), zone).diag)
        assertEquals("climate", PriorBarDiag.formatFuture(true, true, null, false, emptyList(), ms(2026, 12, 4, 5, 45), zone).diag)
        assertEquals("none(no_rows)", PriorBarDiag.formatFuture(true, false, null, false, emptyList(), ms(2026, 12, 4, 5, 45), zone).diag)

        val partialBefore = snap("2026-12-07", null, 44.3f, ms(2026, 12, 2, 4, 42))
        val missingSide = PriorBarDiag.formatFuture(
            showFuturePriorBar = true,
            isClimateOrGap = false,
            pick = PriorDayForecast.Pick(null, partialBefore),
            isStale = false,
            candidates = listOf(partialBefore),
            nowMs = ms(2026, 12, 4, 5, 45),
            zone = zone,
        )
        assertEquals("none(missing_side,cutoff=12-03T05:45)", missingSide.diag)
        assertEquals("missing(missing_side)", missingSide.signature)
    }

    @Test
    fun summaryAndPersistMessageMatchRollupAndOmitNonSolidWhenAllSolid() {
        val rows = listOf(
            PriorBarDiag.Row(LocalDate.of(2026, 12, 3), -1, isPast = true, isToday = false, isClimateOrGap = false, priorDrawn = true, isDashed = false, diag = "57.5/53.6(frozen)", signature = "frozen"),
            PriorBarDiag.Row(LocalDate.of(2026, 12, 4), 0, isPast = false, isToday = true, isClimateOrGap = false, priorDrawn = true, isDashed = true, diag = "58.0/52.0(dashed,hi=12-03T13:57,lo=12-02T04:42)", signature = "dashed(hi=12-03T13:57,lo=12-02T04:42)"),
            PriorBarDiag.Row(LocalDate.of(2026, 12, 5), 1, isPast = false, isToday = false, isClimateOrGap = false, priorDrawn = true, isDashed = true, diag = "58.1/49.0(dashed,at=12-02T04:42)", signature = "dashed(at=12-02T04:42)"),
            PriorBarDiag.Row(LocalDate.of(2026, 12, 7), 3, isPast = false, isToday = false, isClimateOrGap = false, priorDrawn = false, isDashed = false, diag = "none(earliest=12-03T13:57>cutoff=12-03T05:45)", signature = "missing(earliest=12-03T13:57)"),
            PriorBarDiag.Row(LocalDate.of(2026, 12, 9), 5, isPast = false, isToday = false, isClimateOrGap = true, priorDrawn = false, isDashed = false, diag = "climate", signature = "climate"),
        )
        assertEquals("prior=3/4(dashed=2,missing=2026-12-07(d3))", PriorBarDiag.summary(rows, showFuturePriorBar = true))
        assertEquals("prior=2/2(dashed=1)", PriorBarDiag.summary(rows, showFuturePriorBar = false))

        val msg = PriorBarDiag.persistMessage("widget=392", "OPEN_WEATHER_MAP", rows, showFuturePriorBar = true)
        println("PriorBarDiagTest persistMessage: $msg")
        assertTrue(msg.startsWith("widget=392 source=OPEN_WEATHER_MAP prior=3/4(dashed=2,missing=2026-12-07(d3)) nonSolid=["))
        assertTrue(msg.contains("2026-12-04:58.0/52.0(dashed"))
        assertTrue(msg.contains("2026-12-07:none(earliest=12-03T13:57>cutoff=12-03T05:45)"))
        assertFalse(msg.contains("2026-12-03"))
        assertFalse(msg.contains("2026-12-09"))

        val allSolid = listOf(rows.first())
        assertEquals("desktop source=SILURIAN prior=1/1", PriorBarDiag.persistMessage("desktop", "SILURIAN", allSolid, showFuturePriorBar = true))
    }

    @Test
    fun changeLogSuppressesRepeatSignaturesAndPersistsTransitions() {
        val log = PriorBarChangeLog()
        assertTrue(log.shouldPersist("widget-392|OPEN_WEATHER_MAP", "sigA"))
        assertFalse(log.shouldPersist("widget-392|OPEN_WEATHER_MAP", "sigA"))
        assertTrue("different source gets its own key", log.shouldPersist("widget-392|SILURIAN", "sigA"))
        assertTrue("transition persists again", log.shouldPersist("widget-392|OPEN_WEATHER_MAP", "sigB"))
        assertFalse(log.shouldPersist("widget-392|OPEN_WEATHER_MAP", "sigB"))
    }

    @Test
    fun dailyPriorBarsIsIncludedInBugReport72hKeyEvents() {
        assertTrue(PriorBarDiag.LOG_TAG in BugReportLogs.KEY_EVENT_TAGS)
        val now = ms(2026, 12, 4, 6, 0)
        val row = BugReportLogs.Row(now - 30 * 3_600_000L, "INFO", PriorBarDiag.LOG_TAG, "widget=392 source=OPEN_WEATHER_MAP prior=5/7")
        val selected = BugReportLogs.select(listOf(row), now)
        assertEquals(1, selected.size)
        assertEquals(BugReportLogs.Part.KEY, selected.single().part)
    }
}
