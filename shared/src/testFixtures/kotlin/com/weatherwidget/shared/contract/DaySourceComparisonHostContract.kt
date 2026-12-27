package com.weatherwidget.shared.contract

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.DaySourceComparison
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The Forecast Comparison "All sources" table through each platform's real database reads
 * (`RoomDaySourceComparisonHost`, `DesktopDaySourceComparisonHost`) into the shared
 * [DaySourceComparison] runner. Same seeds, same rows: a host that drops a column, a site or a
 * fetch fails here. plans/261105-all-sources-day-comparison.md
 */
abstract class DaySourceComparisonHostContract {
    /** One `forecasts` row, written as given. */
    data class ForecastSeed(
        val source: String,
        val high: Float?,
        val low: Float?,
        val fetchedAt: Long,
        val lastConfirmedAt: Long = fetchedAt,
        val lat: Double = LAT,
        val lon: Double = LON,
        val precipProbability: Int? = null,
        val dayMax: Int? = null,
        val nightMax: Int? = null,
        val peakAt: Long? = null,
        val noonCloud: Int? = null,
        val amountMm: Float? = null,
        val isClimateNormal: Boolean = false,
    )

    interface Seed {
        fun forecast(row: ForecastSeed, targetDate: Long, dateOfPrediction: Long)
        fun hourly(row: HourlyForecast)
        fun observation(obs: ObservationReading, lat: Double = LAT, lon: Double = LON)
    }

    /** The platform's host over a fresh, empty database, showing [sources]. */
    protected abstract fun open(sources: List<WeatherSource>): Pair<DaySourceComparison.Host, Seed>

    private lateinit var host: DaySourceComparison.Host
    private lateinit var seed: Seed

    @Before
    fun openDatabase() {
        val (h, s) = open(listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.SILURIAN))
        host = h
        seed = s
    }

    private fun forecast(row: ForecastSeed) =
        seed.forecast(row, targetDate = DAY.toEpochDay() * DAY_MS, dateOfPrediction = TODAY.toEpochDay() * DAY_MS)

    @Test
    fun `newest row per source at the nearest site, sorted by high, with rain cloud amount and age`() = runBlocking {
        val peak = DAY.atTime(14, 0).atZone(ZONE).toInstant().toEpochMilli()
        // NWS: an older 70 and the newer 66 that stands.
        forecast(ForecastSeed("NWS", 70f, 52f, fetchedAt = NOW_MS - 10 * HOUR))
        forecast(ForecastSeed("NWS", 66f, 50f, fetchedAt = NOW_MS - 5 * HOUR, lastConfirmedAt = NOW_MS - 40 * MINUTE, precipProbability = 30))
        // NWS at a GPS-excursion fragment 0.05° away: newer, never shown.
        forecast(ForecastSeed("NWS", 80f, 60f, fetchedAt = NOW_MS - 5 * MINUTE, lat = LAT + 0.05))
        // Open-Meteo with the stored hourly summary the widget reads.
        forecast(
            ForecastSeed(
                "OPEN_METEO", 67f, 52f, fetchedAt = NOW_MS - 2 * HOUR, precipProbability = 20,
                dayMax = 60, nightMax = 25, peakAt = peak, noonCloud = 30, amountMm = 2.5f,
            ),
        )
        // Open-Meteo's stored hours, 8am to midnight: 0.1 mm each, so 8am–8pm sums to 1.2 mm while the
        // row's midnight-to-midnight total is 2.5 mm. The noon hour's cloud overrides the row's, as on the widget.
        for (h in 8..23) {
            seed.hourly(
                HourlyForecast(
                    DAY.atTime(h, 0).atZone(ZONE).toInstant().toEpochMilli(), 64f, "Cloudy",
                    precipProbability = when { h == 14 -> 60; h >= 20 -> 25; else -> 30 },
                    precipAmountMm = 0.1f, cloudCover = if (h == 12) 80 else 50, source = "OPEN_METEO",
                    fetchedAt = NOW_MS - 2 * HOUR, locationLat = LAT, locationLon = LON,
                ),
            )
        }
        // Silurian has only a climate normal: listed, with no forecast.
        forecast(ForecastSeed("SILURIAN", 61f, 45f, fetchedAt = NOW_MS - HOUR, isClimateNormal = true))

        val rows = DaySourceComparison.load(host, DAY, LAT, LON, NOW, ZONE, use24HourClock = false)
        println("DaySourceComparisonHostContract rows: $rows")

        assertEquals(listOf("OPEN_METEO", "NWS", "SILURIAN"), rows.map { it.source.id })
        val meteo = rows[0]
        assertEquals(67f, meteo.high)
        assertEquals(60, meteo.dayRainPercent)
        assertEquals(25, meteo.nightRainPercent)
        assertEquals("2pm", meteo.dayPeakLabel)
        assertEquals(80, meteo.noonCloudPercent)
        // The widget's 8am–8pm day amount, not the row's midnight-to-midnight 2.5 mm.
        assertEquals(1.2f, meteo.amountMm!!, 1e-4f)
        assertEquals(NOW_MS - 2 * HOUR, meteo.lastConfirmedAt)
        val nws = rows[1]
        assertEquals("no stored hours: no amount", null, nws.amountMm)
        assertEquals(66f, nws.high)
        assertEquals(50f, nws.low)
        assertEquals(NOW_MS - 40 * MINUTE, nws.lastConfirmedAt)
        assertEquals(null, rows[2].lastConfirmedAt)
    }

    /**
     * Desktop 2026-11-20, Saturday: Silurian's day peaked at 5 % at 5pm (its 65 % fell overnight) and
     * the Peak cell was blank, held to the daily view's 10 % floor. The table has no threshold: every
     * day chance names its peak hour, a dry day's being its first hour (8am).
     */
    @Test
    fun `the Peak cell names every day chance's peak hour, with no threshold`() = runBlocking {
        val fetched = NOW_MS - HOUR
        val fivePm = DAY.atTime(17, 0).atZone(ZONE).toInstant().toEpochMilli()
        forecast(
            ForecastSeed("SILURIAN", 64f, 50f, fetchedAt = fetched, precipProbability = 50, dayMax = 5, nightMax = 65, peakAt = fivePm),
        )
        forecast(
            ForecastSeed(
                "NWS", 63f, 49f, fetchedAt = fetched, precipProbability = 0, dayMax = 0, nightMax = 0,
                peakAt = DAY.atTime(8, 0).atZone(ZONE).toInstant().toEpochMilli(),
            ),
        )
        for (h in 8..23) {
            val at = DAY.atTime(h, 0).atZone(ZONE).toInstant().toEpochMilli()
            seed.hourly(
                HourlyForecast(
                    at, 60f, "Cloudy", precipProbability = when { h < 17 -> 0; h < 20 -> 5; else -> 65 },
                    source = "SILURIAN", fetchedAt = fetched, locationLat = LAT, locationLon = LON,
                ),
            )
            seed.hourly(
                HourlyForecast(
                    at, 60f, "Cloudy", precipProbability = 0,
                    source = "NWS", fetchedAt = fetched, locationLat = LAT, locationLon = LON,
                ),
            )
        }

        val rows = DaySourceComparison.load(host, DAY, LAT, LON, NOW, ZONE, use24HourClock = false)
        println("DaySourceComparisonHostContract low-peak rows: " + rows.joinToString { "${it.source.id} day=${it.dayRainPercent} peak=${it.dayPeakLabel}" })

        val silurian = rows.first { it.source == WeatherSource.SILURIAN }
        assertEquals(5, silurian.dayRainPercent)
        assertEquals(65, silurian.nightRainPercent)
        assertEquals("5 % is under the daily view's floor but still has a peak here", "5pm", silurian.dayPeakLabel)
        assertEquals(fivePm, silurian.dayPeakAt)
        val nws = rows.first { it.source == WeatherSource.NWS }
        assertEquals(0, nws.dayRainPercent)
        assertEquals("0 % daytime chance leaves Peak empty (no label, no dash)", null, nws.dayPeakLabel)
        assertEquals(null, nws.dayPeakAt)
        val nwsCells = DaySourceComparison.cells(nws, NOW_MS, useCelsius = false)
        assertEquals("", nwsCells.values()[DaySourceComparison.SortColumn.PEAK.ordinal])
    }

    /**
     * Desktop 2026-11-20: Tomorrow.io's 10:42 fetch hindcast 0 % for the started 10am hour its 09:02
     * fetch had at 47 %, so the newest row per hour read 0 % while the header (stitched) read 13 %. The
     * host must hand over every fetch, and Now must follow the header's stitched rule.
     */
    @Test
    fun `today's Now keeps a started hour's pre-hour forecast, as the header does`() = runBlocking {
        val now = TODAY.atTime(10, 40)
        val nowMs = now.atZone(ZONE).toInstant().toEpochMilli()
        forecast(ForecastSeed("OPEN_METEO", 60f, 48f, fetchedAt = nowMs - 2 * MINUTE).let { it }, today = true)
        val preHour = TODAY.atTime(9, 0).atZone(ZONE).toInstant().toEpochMilli()
        val hindcast = nowMs - 2 * MINUTE
        for (h in 9..14) {
            val at = TODAY.atTime(h, 0).atZone(ZONE).toInstant().toEpochMilli()
            for ((fetchedAt, chance) in listOf(preHour to if (h == 10) 60 else 0, hindcast to 0)) {
                seed.hourly(
                    HourlyForecast(
                        at, 60f, "Cloudy", precipProbability = chance, source = "OPEN_METEO",
                        fetchedAt = fetchedAt, locationLat = LAT, locationLon = LON,
                    ),
                )
            }
        }
        val tz = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(ZONE)) // the header's calculator reads it
        try {
            val rows = DaySourceComparison.load(host, TODAY, LAT, LON, now, ZONE, use24HourClock = false, rainLookaheadHours = 1)
            val meteo = rows.first { it.source.id == "OPEN_METEO" }
            println("DaySourceComparisonHostContract Now=${meteo.headerRainPercent}")
            // 60 % at 10am fading to 0 % at 11am: 20 % at 10:40, the window's peak. The hindcast alone reads 0.
            assertEquals(20, meteo.headerRainPercent)
        } finally {
            java.util.TimeZone.setDefault(tz)
        }
    }

    /**
     * Forecast Comparison's "All sources" table uses the symmetric solar 5h-prior cutoffs on
     * today too (<= sunset − 5 h high / <= sunrise − 5 h low, with 8 h missing-prior fallback) at
     * every hour of the day, matching ForecastEvolutionCutoff's temperature evolution graphs.
     */
    @Test
    fun `today uses solar 5h-prior non-cheat cutoffs immediately to match evolution graphs`() = runBlocking {
        val todayEpoch = TODAY.toEpochDay() * DAY_MS
        val priorEpoch = TODAY.minusDays(1).toEpochDay() * DAY_MS
        val lowCut = com.weatherwidget.shared.stats.AccuracyBreakdown.lowCutoffMs(TODAY, ZONE, LAT, LON)
        val highCut = com.weatherwidget.shared.stats.AccuracyBreakdown.highCutoffMs(TODAY, ZONE, LAT, LON)
        // Non-cheat low (at solar low cutoff), cheating low (+1 min), non-cheat high (at solar high cutoff), cheating high (+1 min).
        seed.forecast(ForecastSeed("OPEN_METEO", 55.0f, 40.4f, fetchedAt = lowCut), todayEpoch, priorEpoch)
        seed.forecast(ForecastSeed("OPEN_METEO", 55.5f, 39.9f, fetchedAt = lowCut + MINUTE), todayEpoch, todayEpoch)
        seed.forecast(ForecastSeed("OPEN_METEO", 56.0f, 39.8f, fetchedAt = highCut), todayEpoch, todayEpoch)
        seed.forecast(ForecastSeed("OPEN_METEO", 58.2f, 39.7f, fetchedAt = highCut + MINUTE), todayEpoch, todayEpoch)

        val tz = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(ZONE))
        try {
            val midday = DaySourceComparison.load(host, TODAY, LAT, LON, TODAY.atTime(15, 4), ZONE, use24HourClock = false)
                .first { it.source.id == "OPEN_METEO" }
            assertEquals("high uses <= solar 5h-prior before 5pm", 56.0f, midday.high)
            assertEquals("low uses <= solar 5h-prior", 40.4f, midday.low)

            val evening = DaySourceComparison.load(host, TODAY, LAT, LON, TODAY.atTime(17, 0), ZONE, use24HourClock = false)
                .first { it.source.id == "OPEN_METEO" }
            assertEquals("high stays on <= solar 5h-prior at 5pm", 56.0f, evening.high)
            assertEquals("low stays on <= solar 5h-prior", 40.4f, evening.low)
        } finally {
            java.util.TimeZone.setDefault(tz)
        }
    }

    /**
     * Forecast Comparison's "All sources" table applies the symmetric solar 5-hour-prior cutoffs
     * (`sunset − 5 h` high, `sunrise − 5 h` low) with the 8-hour missing-prior threshold on both
     * today and past days: fresh priors (<= 8 h) block post-cutoff updates, stale/missing priors
     * (> 8 h) fall back to the single earliest pre-extreme post-cutoff fetch, and post-extreme
     * hindcasts are never surfaced (plans/261220-symmetric-solar-5h-cutoffs-and-missing-prior-threshold.md).
     */
    @Test
    fun `today and past days apply 8h missing-prior fallback and block post-cutoff cheats when prior is fresh`() = runBlocking {
        val todayEpoch = TODAY.toEpochDay() * DAY_MS
        val prevEpoch = TODAY.minusDays(1).toEpochDay() * DAY_MS
        val twoDaysBackEpoch = TODAY.minusDays(2).toEpochDay() * DAY_MS
        val todayHighCut = com.weatherwidget.shared.stats.AccuracyBreakdown.highCutoffMs(TODAY, ZONE, LAT, LON)
        val todayLowCut = com.weatherwidget.shared.stats.AccuracyBreakdown.lowCutoffMs(TODAY, ZONE, LAT, LON)
        val todaySunset = com.weatherwidget.shared.stats.AccuracyBreakdown.highExtremeLimitMs(TODAY, ZONE, LAT, LON)
        val prevHighCut = com.weatherwidget.shared.stats.AccuracyBreakdown.highCutoffMs(TODAY.minusDays(1), ZONE, LAT, LON)
        val prevLowCut = com.weatherwidget.shared.stats.AccuracyBreakdown.lowCutoffMs(TODAY.minusDays(1), ZONE, LAT, LON)

        // TODAY:
        // - OPEN_METEO has a stale pre-high prior (> 8 h before highCut) + fresh pre-low prior (1 h before lowCut)
        //   + two post-high pre-sunset fetches -> high falls back to earliest (55.5f), low stays on fresh prior (40.5f).
        // - NWS has ONLY a post-sunset hindcast -> both high and low must stay null.
        seed.forecast(ForecastSeed("OPEN_METEO", 56.4f, 40.5f, fetchedAt = minOf(todayLowCut - HOUR, todayHighCut - 10 * HOUR)), todayEpoch, prevEpoch)
        seed.forecast(ForecastSeed("OPEN_METEO", 55.5f, 40.8f, fetchedAt = todayHighCut + HOUR), todayEpoch, todayEpoch)
        seed.forecast(ForecastSeed("OPEN_METEO", 59.9f, 41.9f, fetchedAt = todayHighCut + 3 * HOUR), todayEpoch, todayEpoch)
        seed.forecast(ForecastSeed("NWS", 58.0f, 39.0f, fetchedAt = todaySunset + HOUR), todayEpoch, todayEpoch)

        // YESTERDAY (past day): OPEN_METEO has fresh pre-high (2 h before prevHighCut) & fresh pre-low (1 h before prevLowCut)
        // + post-cutoff update -> fresh priors block the post-cutoff update.
        seed.forecast(ForecastSeed("OPEN_METEO", 60.0f, 44.0f, fetchedAt = prevLowCut - HOUR), prevEpoch, twoDaysBackEpoch)
        seed.forecast(ForecastSeed("OPEN_METEO", 61.2f, 43.5f, fetchedAt = prevHighCut - 2 * HOUR), prevEpoch, prevEpoch)
        seed.forecast(ForecastSeed("OPEN_METEO", 59.0f, 43.0f, fetchedAt = prevHighCut + HOUR), prevEpoch, prevEpoch)

        val tz = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(ZONE))
        try {
            val todayRows = DaySourceComparison.load(host, TODAY, LAT, LON, TODAY.atTime(14, 20), ZONE, use24HourClock = false)
            val todayMeteo = todayRows.first { it.source.id == "OPEN_METEO" }
            val todayNws = todayRows.first { it.source.id == "NWS" }
            assertEquals("today stale high prior falls back to earliest pre-sunset fetch", 55.5f, todayMeteo.high)
            assertEquals("today fresh low prior blocks post-cutoff update", 40.5f, todayMeteo.low)
            assertEquals("today post-sunset hindcast-only source must have null high", null, todayNws.high)
            assertEquals("today post-sunrise hindcast-only source must have null low", null, todayNws.low)

            val pastRows = DaySourceComparison.load(host, TODAY.minusDays(1), LAT, LON, TODAY.atTime(14, 20), ZONE, use24HourClock = false)
            val pastMeteo = pastRows.first { it.source.id == "OPEN_METEO" }
            assertEquals("past day fresh high prior blocks post-cutoff update", 61.2f, pastMeteo.high)
            assertEquals("past day fresh low prior blocks post-cutoff update", 44.0f, pastMeteo.low)
        } finally {
            java.util.TimeZone.setDefault(tz)
        }
    }

    /**
     * Mountain View Dec 14 symmetric `sunset − 5 h` cutoff (~11:51): an 11:23 fetch (61.7°F)
     * supersedes an 08:11 fetch (62.6°F), while a post-cutoff 12:15 update (64.0°F) is ignored
     * because the 11:23 prior is fresh (<= 8 h before cutoff).
     */
    @Test
    fun `dec 14 mountain view accepts 11-23 fetch before sunset-5h cutoff and ignores 12-15`() = runBlocking {
        val dec14 = LocalDate.of(2026, 12, 14)
        val dec14Epoch = dec14.toEpochDay() * DAY_MS
        val prevEpoch = dec14.minusDays(1).toEpochDay() * DAY_MS
        fun ms(d: LocalDate, h: Int, m: Int) = d.atTime(h, m).atZone(ZONE).toInstant().toEpochMilli()

        seed.forecast(ForecastSeed("OPEN_METEO", 63.4f, 39.1f, fetchedAt = ms(dec14.minusDays(1), 23, 21)), dec14Epoch, prevEpoch)
        seed.forecast(ForecastSeed("OPEN_METEO", 62.6f, 39.1f, fetchedAt = ms(dec14, 8, 11)), dec14Epoch, dec14Epoch)
        seed.forecast(ForecastSeed("OPEN_METEO", 61.7f, 39.1f, fetchedAt = ms(dec14, 11, 23)), dec14Epoch, dec14Epoch)
        seed.forecast(ForecastSeed("OPEN_METEO", 64.0f, 39.1f, fetchedAt = ms(dec14, 12, 15)), dec14Epoch, dec14Epoch)

        val tz = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(ZONE))
        try {
            val row = DaySourceComparison.load(host, dec14, LAT, LON, dec14.atTime(12, 20), ZONE, use24HourClock = false)
                .first { it.source.id == "OPEN_METEO" }
            assertEquals("11:23 fetch is before ~11:51 sunset-5h cutoff, 12:15 is rejected", 61.7f, row.high)
            assertEquals("low comes from pre-02:15 fetch", 39.1f, row.low)
        } finally {
            java.util.TimeZone.setDefault(tz)
        }
    }

    @Test
    fun `preceding-evening hourly rows populate Night even when the source has no daily row for the day`() = runBlocking {
        // Real desktop 2026-12-22 WeatherAPI case: 3-day horizon ends Thu Dec 24 at 23:00 (64..74%),
        // with no daily forecast row for Fri Dec 25. Daily view shows 74% between Thu and Fri;
        // "All sources" for Fri Dec 25 must read (date - 1) 20:00..23:00 and report Night = 74%.
        val targetDay = TODAY.plusDays(3) // 3 days ahead, no daily row for NWS
        val fetched = NOW_MS - HOUR
        for ((h, chance) in listOf(20 to 64, 21 to 69, 22 to 72, 23 to 74)) {
            seed.hourly(
                HourlyForecast(
                    targetDay.minusDays(1).atTime(h, 0).atZone(ZONE).toInstant().toEpochMilli(),
                    52f, "Rain", precipProbability = chance,
                    source = "NWS", fetchedAt = fetched, locationLat = LAT, locationLon = LON,
                ),
            )
        }
        seed.forecast(
            ForecastSeed("OPEN_METEO", 58f, 48f, fetchedAt = fetched, dayMax = 73, nightMax = 94),
            targetDate = targetDay.toEpochDay() * DAY_MS,
            dateOfPrediction = TODAY.toEpochDay() * DAY_MS,
        )

        val rows = DaySourceComparison.load(host, targetDay, LAT, LON, NOW, ZONE, use24HourClock = false)
        val nws = rows.first { it.source == WeatherSource.NWS }
        assertEquals("no daily row -> high stays null", null, nws.high)
        assertEquals("no daily row -> day rain stays null", null, nws.dayRainPercent)
        assertEquals("preceding evening 20:00..23:00 populates Night", 74, nws.nightRainPercent)
    }

    @Test
    fun `today reads full preceding-evening night so stitched hours cover the night window`() = runBlocking {
        val now = TODAY.atTime(9, 0)
        val nowMs = now.atZone(ZONE).toInstant().toEpochMilli()
        // Daily row carries a stale 15% nightMax; stitched hours across (today-1) 20:00..today 07:00
        // had a pre-hour 70% at 21:00 (later hindcast to 15%). Because DaySourceComparison reads from
        // (today-1) 20:00, DailyHourlySummaries.liveDayNight covers the full night and picks 70%.
        seed.forecast(
            ForecastSeed("OPEN_METEO", 62f, 46f, fetchedAt = nowMs - HOUR, dayMax = 10, nightMax = 15),
            targetDate = TODAY.toEpochDay() * DAY_MS,
            dateOfPrediction = TODAY.toEpochDay() * DAY_MS,
        )
        val preEveningFetch = TODAY.minusDays(1).atTime(19, 0).atZone(ZONE).toInstant().toEpochMilli()
        val morningHindcast = TODAY.atTime(8, 30).atZone(ZONE).toInstant().toEpochMilli()
        for (offset in 0 until 12) {
            val at = TODAY.minusDays(1).atTime(20, 0).plusHours(offset.toLong()).atZone(ZONE).toInstant().toEpochMilli()
            seed.hourly(
                HourlyForecast(
                    at, 50f, "Rain", precipProbability = if (offset == 1) 70 else 15,
                    source = "OPEN_METEO", fetchedAt = preEveningFetch, locationLat = LAT, locationLon = LON,
                ),
            )
            seed.hourly(
                HourlyForecast(
                    at, 50f, "Cloudy", precipProbability = 15,
                    source = "OPEN_METEO", fetchedAt = morningHindcast, locationLat = LAT, locationLon = LON,
                ),
            )
        }
        val tz = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(ZONE))
        try {
            val rows = DaySourceComparison.load(host, TODAY, LAT, LON, now, ZONE, use24HourClock = false)
            val meteo = rows.first { it.source == WeatherSource.OPEN_METEO }
            assertEquals("stitched preceding night overrides row nightMax", 70, meteo.nightRainPercent)
        } finally {
            java.util.TimeZone.setDefault(tz)
        }
    }

    @Test
    fun `preceding-night hourly amounts populate nightAmountMm when covered, 0 when dry, and null when partial`() = runBlocking {
        val fetched = NOW_MS - HOUR
        for (src in listOf("OPEN_METEO", "NWS", "SILURIAN")) {
            forecast(ForecastSeed(src, 64f, 48f, fetchedAt = fetched, dayMax = 10, nightMax = 60))
        }
        // OPEN_METEO: full 12-hour preceding night ((DAY - 1) 20:00 .. DAY 07:00), 0.5 mm each = 6.0 mm.
        // NWS: full 12-hour preceding night, all 0.0 mm -> 0.0f (formatted blank).
        // SILURIAN: partial 4-hour preceding evening only (20:00..23:00) -> null (partial never passes as total).
        for (offset in 0 until 12) {
            val at = DAY.minusDays(1).atTime(20, 0).plusHours(offset.toLong()).atZone(ZONE).toInstant().toEpochMilli()
            seed.hourly(
                HourlyForecast(
                    at, 50f, "Rain", precipProbability = 60, precipAmountMm = 0.5f,
                    source = "OPEN_METEO", fetchedAt = fetched, locationLat = LAT, locationLon = LON,
                ),
            )
            seed.hourly(
                HourlyForecast(
                    at, 50f, "Cloudy", precipProbability = 0, precipAmountMm = 0f,
                    source = "NWS", fetchedAt = fetched, locationLat = LAT, locationLon = LON,
                ),
            )
            if (offset < 4) {
                seed.hourly(
                    HourlyForecast(
                        at, 50f, "Rain", precipProbability = 60, precipAmountMm = 1.0f,
                        source = "SILURIAN", fetchedAt = fetched, locationLat = LAT, locationLon = LON,
                    ),
                )
            }
        }

        val rows = DaySourceComparison.load(host, DAY, LAT, LON, NOW, ZONE, use24HourClock = false)
        val meteo = rows.first { it.source == WeatherSource.OPEN_METEO }
        val nws = rows.first { it.source == WeatherSource.NWS }
        val silur = rows.first { it.source == WeatherSource.SILURIAN }
        println("DaySourceComparisonHostContract nightAmount: meteo=${meteo.nightAmountMm} nws=${nws.nightAmountMm} silur=${silur.nightAmountMm}")
        assertEquals(6.0f, meteo.nightAmountMm!!, 1e-4f)
        assertEquals(0f, nws.nightAmountMm!!, 1e-4f)
        assertEquals("", DaySourceComparison.cells(nws, NOW_MS, useCelsius = false).nightAmount)
        assertEquals("partial night window stays null", null, silur.nightAmountMm)
    }

    @Test
    fun `today loads observed T-Td from nearest fresh official station while future days omit it`() = runBlocking {
        val now = TODAY.atTime(11, 55)
        val nowMs = now.atZone(ZONE).toInstant().toEpochMilli()
        seed.forecast(
            ForecastSeed("NWS", 61f, 40f, fetchedAt = nowMs - 3 * MINUTE),
            targetDate = TODAY.toEpochDay() * DAY_MS,
            dateOfPrediction = TODAY.toEpochDay() * DAY_MS,
        )
        seed.observation(
            ObservationReading(
                stationId = "OPEN_METEO_MAIN", stationName = "Open-Meteo", timestamp = nowMs - 10 * MINUTE,
                temperature = 52.1f, condition = "Overcast", locationLat = LAT, locationLon = LON,
                distanceKm = 0f, stationType = StationType.OFFICIAL, api = "OPEN_METEO", dewPointF = 50.5f,
            ),
        )
        seed.observation(
            ObservationReading(
                stationId = "KNUQ", stationName = "Moffett Field", timestamp = nowMs - 20 * MINUTE,
                temperature = 50.0f, condition = "Overcast", locationLat = LAT, locationLon = LON,
                distanceKm = 3.8f, stationType = StationType.OFFICIAL, api = "NWS", dewPointF = 50.0f,
            ),
        )
        seed.observation(
            ObservationReading(
                stationId = "KPAO", stationName = "Palo Alto", timestamp = nowMs - 8 * MINUTE,
                temperature = 51.8f, condition = "Mostly Cloudy", locationLat = LAT, locationLon = LON,
                distanceKm = 6.1f, stationType = StationType.OFFICIAL, api = "NWS", dewPointF = 51.8f,
            ),
        )

        val todayRows = DaySourceComparison.load(host, TODAY, LAT, LON, now, ZONE, use24HourClock = false)
        val observed = DaySourceComparison.observedDewSpreadSummary(todayRows)
        println("DaySourceComparisonHostContract observedDewSpread=$observed")
        assertEquals("KNUQ", observed?.stationLabel)
        assertEquals(0.0f, observed!!.spreadF, 0.01f)
        assertEquals(50.0f, observed.tempF, 0.01f)

        val tomorrowRows = DaySourceComparison.load(host, DAY, LAT, LON, now, ZONE, use24HourClock = false)
        assertEquals("non-today must not attach observed T-Td", null, DaySourceComparison.observedDewSpreadSummary(tomorrowRows))
    }

    private fun forecast(row: ForecastSeed, today: Boolean) =
        seed.forecast(row, targetDate = (if (today) TODAY else DAY).toEpochDay() * DAY_MS, dateOfPrediction = TODAY.toEpochDay() * DAY_MS)

    companion object {
        const val LAT = 37.422
        const val LON = -122.084
        const val MINUTE = 60_000L
        const val HOUR = 3_600_000L
        const val DAY_MS = 86_400_000L
        val ZONE: ZoneId = ZoneId.of("America/Los_Angeles")
        val TODAY: LocalDate = LocalDate.of(2026, 11, 5)
        val DAY: LocalDate = TODAY.plusDays(1)
        val NOW: LocalDateTime = TODAY.atTime(10, 0)
        val NOW_MS: Long = NOW.atZone(ZONE).toInstant().toEpochMilli()
    }
}
