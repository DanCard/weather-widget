package com.weatherwidget.shared.graph

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

@Category(ShortDuration::class)
class UpcomingRainfallTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val today = LocalDate.of(2026, 12, 25)
    private val lat = 37.417
    private val lon = -122.089
    private val nowMs = today.atTime(8, 0).atZone(zone).toInstant().toEpochMilli()

    private fun inches(v: Float): Float = v * 25.4f

    private fun daily(
        source: WeatherSource,
        date: LocalDate,
        precipIn: Float?,
        isClimateNormal: Boolean = false,
        lat: Double = this.lat,
        lon: Double = this.lon,
        confirmedAt: Long = nowMs,
    ) = UpcomingRainfall.StoredDaily(
        sourceId = source.id,
        date = date,
        precipAmountMm = precipIn?.let(::inches),
        isClimateNormal = isClimateNormal,
        lastConfirmedAt = confirmedAt,
        fetchedAt = confirmedAt,
        lat = lat,
        lon = lon,
    )

    /** 24 hourly rows covering [date]'s unified rain window: `(date - 1) 20:00` through `date 19:00`. */
    private fun fullWindowHourly(
        source: WeatherSource,
        date: LocalDate,
        totalIn: Float,
        lat: Double = this.lat,
        lon: Double = this.lon,
    ): List<HourlyForecast> {
        val perHourMm = inches(totalIn) / 24f
        val startMs = DailyRainLabels.nightWindowMs(date, zone).first
        return (0..23).map { h ->
            HourlyForecast(
                dateTime = startMs + h * 3_600_000L,
                temperature = 55f,
                condition = if (totalIn > 0f) "Rain" else "Clear",
                precipAmountMm = perHourMm,
                source = source.id,
                locationLat = lat,
                locationLon = lon,
                fetchedAt = startMs - 3_600_000L,
            )
        }
    }

    @Test
    fun `ranks wettest day by median, omits dry days, and keeps dry sources in denominator`() {
        val sources = listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.GOOGLE_WEATHER)
        val sat = today.plusDays(1)
        val sun = today.plusDays(2) // dry across all 3 -> omitted
        val wed = today.plusDays(5) // consensus wettest
        val farSun = today.plusDays(9) // 1 wet outlier, 2 dry -> median 0, range 0..1.19

        val rows = listOf(
            daily(WeatherSource.NWS, sat, 0.74f),
            daily(WeatherSource.OPEN_METEO, sat, 0.61f),
            daily(WeatherSource.GOOGLE_WEATHER, sat, 0.82f),

            daily(WeatherSource.NWS, sun, 0f),
            daily(WeatherSource.OPEN_METEO, sun, 0f),
            daily(WeatherSource.GOOGLE_WEATHER, sun, 0f),

            daily(WeatherSource.NWS, wed, 1.03f),
            daily(WeatherSource.OPEN_METEO, wed, 1.21f),
            daily(WeatherSource.GOOGLE_WEATHER, wed, 1.51f),

            daily(WeatherSource.NWS, farSun, 0f),
            daily(WeatherSource.OPEN_METEO, farSun, 0f),
            daily(WeatherSource.GOOGLE_WEATHER, farSun, 1.19f),
        )

        val result = UpcomingRainfall.summarize(sources, rows, emptyList(), lat, lon, today, nowMs, zone)
        assertEquals(listOf(sat, wed, farSun), result.map { it.date })

        val satRow = result[0]
        assertEquals(inches(0.74f), satRow.medianMm, 0.05f)
        assertEquals(inches(0.61f), satRow.minMm, 0.05f)
        assertEquals(inches(0.82f), satRow.maxMm, 0.05f)
        assertFalse(satRow.isWettest)

        val wedRow = result[1]
        assertEquals(inches(1.21f), wedRow.medianMm, 0.05f)
        assertTrue("Wed has highest consensus median", wedRow.isWettest)
        assertEquals(3, wedRow.coveringSources)
        assertEquals(3, wedRow.wetSources)

        val farRow = result[2]
        assertEquals(0f, farRow.medianMm, 0.01f)
        assertEquals(inches(1.19f), farRow.maxMm, 0.05f)
        assertEquals(3, farRow.coveringSources)
        assertEquals(1, farRow.wetSources)
        assertFalse("Single-source wet outlier with 0 median must not beat consensus", farRow.isWettest)
    }

    @Test
    fun `full 8pm-to-8pm hourly sum overrides shifted daily total while partial hourly falls back to daily`() {
        val sources = listOf(WeatherSource.GOOGLE_WEATHER, WeatherSource.TOMORROW_IO)
        val tue = today.plusDays(4)

        val dailyRows = listOf(
            // Google 07:00->07:00 daily row says 1.95", but prev 8pm->8pm hourly sum is 1.03".
            daily(WeatherSource.GOOGLE_WEATHER, tue, 1.95f),
            // Tomorrow.io daily row says 1.53", hourly only has 9 hours (incomplete) -> keep 1.53".
            daily(WeatherSource.TOMORROW_IO, tue, 1.53f),
        )
        val googleFull = fullWindowHourly(WeatherSource.GOOGLE_WEATHER, tue, 1.03f)
        val tomorrowPartial = (0..8).map { h ->
            HourlyForecast(
                dateTime = tue.atTime(h, 0).atZone(zone).toInstant().toEpochMilli(),
                temperature = 55f,
                condition = "Clear",
                precipAmountMm = 0f,
                source = WeatherSource.TOMORROW_IO.id,
                locationLat = lat,
                locationLon = lon,
                fetchedAt = nowMs - 3_600_000L,
            )
        }

        val result = UpcomingRainfall.summarize(sources, dailyRows, googleFull + tomorrowPartial, lat, lon, today, nowMs, zone)
        assertEquals(1, result.size)
        val row = result.single()
        assertEquals(inches(1.03f), row.minMm, 0.05f)
        assertEquals(inches(1.53f), row.maxMm, 0.05f)
        // Even count (2): average of 1.03 and 1.53 = 1.28.
        assertEquals(inches(1.28f), row.medianMm, 0.05f)
    }

    @Test
    fun `evening rain from 8pm to midnight rolls into the next day and matches Night plus Day totals`() {
        val source = WeatherSource.OPEN_METEO
        val tue = today.plusDays(1)
        val wed = today.plusDays(2)

        fun hour(date: LocalDate, h: Int, mm: Float) = HourlyForecast(
            dateTime = date.atTime(h, 0).atZone(zone).toInstant().toEpochMilli(),
            temperature = 54f,
            condition = if (mm > 0f) "Rain" else "Cloudy",
            precipAmountMm = mm,
            source = source.id,
            locationLat = lat,
            locationLon = lon,
            fetchedAt = today.minusDays(1).atTime(18, 0).atZone(zone).toInstant().toEpochMilli(),
        )

        // Seed continuous hourly from (today - 1) 20:00 through wed 23:00:
        // - (today - 1) 22:00: 0.20 in -> counts on today
        // - today 22:00: 0.10 in -> counts on tue (preceding night of tue)
        // - tue 12:00: 0.50 in -> counts on tue (day of tue)
        // - tue 21:00..22:00: 0.75 in total -> counts on wed (preceding night of wed), NOT tue
        // - wed 04:00: 0.25 in -> counts on wed (preceding night of wed)
        // - wed 14:00: 0.20 in -> counts on wed (day of wed)
        val hourly = buildList {
            for (h in 20..23) add(hour(today.minusDays(1), h, if (h == 22) inches(0.20f) else 0f))
            for (h in 0..23) add(hour(today, h, if (h == 22) inches(0.10f) else 0f))
            for (h in 0..23) {
                val mm = when (h) {
                    12 -> inches(0.50f)
                    21 -> inches(0.40f)
                    22 -> inches(0.35f)
                    else -> 0f
                }
                add(hour(tue, h, mm))
            }
            for (h in 0..23) {
                val mm = when (h) {
                    4 -> inches(0.25f)
                    14 -> inches(0.20f)
                    else -> 0f
                }
                add(hour(wed, h, mm))
            }
        }

        val result = UpcomingRainfall.summarize(listOf(source), emptyList(), hourly, lat, lon, today, nowMs, zone)
        assertEquals(listOf(today, tue, wed), result.map { it.date })

        val todayRow = result[0]
        val tueRow = result[1]
        val wedRow = result[2]
        assertEquals("Today includes (today - 1) 20:00..23:00", inches(0.20f), todayRow.medianMm, 0.05f)
        assertEquals("Tue excludes Tue 20:00..23:00", inches(0.60f), tueRow.medianMm, 0.05f)
        assertEquals("Wed includes Tue 20:00..23:00", inches(1.20f), wedRow.medianMm, 0.05f)
        assertFalse(tueRow.isWettest)
        assertTrue("Wed gets wettest star once Tue 8pm-midnight shifts to Wed", wedRow.isWettest)

        // Exact reconciliation with All sources (DaySourceComparison): Night Total + Day Total.
        for (row in result) {
            val night = DailyRainLabels.nightForecastAmountMm(hourly, source.id, lat, lon, row.date, zone)!!
            val day = DailyRainLabels.dayForecastAmountMm(hourly, source.id, lat, lon, row.date, zone)!!
            assertEquals("UpcomingRainfall must equal Night Total + Day Total for ${row.date}", night + day, row.medianMm, 0.01f)
        }
    }

    @Test
    fun `Period codec round-trips and defaults unknown values to ALL`() {
        assertEquals(UpcomingRainfall.Period.DAY, UpcomingRainfall.Period.decode("DAY"))
        assertEquals(UpcomingRainfall.Period.NIGHT, UpcomingRainfall.Period.decode("night"))
        assertEquals(UpcomingRainfall.Period.ALL, UpcomingRainfall.Period.decode("ALL"))
        assertEquals(UpcomingRainfall.Period.ALL, UpcomingRainfall.Period.decode(null))
        assertEquals(UpcomingRainfall.Period.ALL, UpcomingRainfall.Period.decode("bogus"))
        for (p in UpcomingRainfall.Period.entries) {
            assertEquals(p, UpcomingRainfall.Period.decode(p.encode()))
        }
    }

    @Test
    fun `summarizeAll splits Day, Night, and All independently and never falls back to 24h daily for Day or Night`() {
        val sources = listOf(WeatherSource.OPEN_METEO, WeatherSource.TOMORROW_IO)
        val tue = today.plusDays(1)
        val wed = today.plusDays(2)

        fun hour(source: WeatherSource, date: LocalDate, h: Int, mm: Float) = HourlyForecast(
            dateTime = date.atTime(h, 0).atZone(zone).toInstant().toEpochMilli(),
            temperature = 54f,
            condition = if (mm > 0f) "Rain" else "Cloudy",
            precipAmountMm = mm,
            source = source.id,
            locationLat = lat,
            locationLon = lon,
            fetchedAt = today.minusDays(1).atTime(18, 0).atZone(zone).toInstant().toEpochMilli(),
        )

        // Open-Meteo has full hourly across Tue & Wed:
        // - Tue: Day (8a-8p) = 0.60", Night (Mon 8p-Tue 8a) = 0.00" -> All = 0.60"
        // - Wed: Night (Tue 8p-Wed 8a) = 1.20", Day (Wed 8a-8p) = 0.15" -> All = 1.35"
        val hourly = buildList {
            for (h in 20..23) add(hour(WeatherSource.OPEN_METEO, today, h, 0f))
            for (h in 0..23) {
                val mm = when (h) {
                    12 -> inches(0.60f) // Tue day
                    22 -> inches(0.80f) // Wed preceding night
                    else -> 0f
                }
                add(hour(WeatherSource.OPEN_METEO, tue, h, mm))
            }
            for (h in 0..19) {
                val mm = when (h) {
                    3 -> inches(0.40f) // Wed preceding night
                    14 -> inches(0.15f) // Wed day
                    else -> 0f
                }
                add(hour(WeatherSource.OPEN_METEO, wed, h, mm))
            }
        }
        // Tomorrow.io has ONLY a 24h daily row on Wed (2.00", no hourly): must count in ALL only, never DAY/NIGHT.
        val dailyRows = listOf(daily(WeatherSource.TOMORROW_IO, wed, 2.00f))

        val summary = UpcomingRainfall.summarizeAll(sources, dailyRows, hourly, lat, lon, today, nowMs, zone)
        assertFalse(summary.isEmpty)

        // DAY: Tue (0.60") beats Wed (0.15"); only Open-Meteo covers Wed day (1/2, Tomorrow.io daily excluded).
        assertEquals(listOf(tue, wed), summary.day.map { it.date })
        assertTrue("Tue is daytime wettest", summary.day[0].isWettest)
        assertFalse(summary.day[1].isWettest)
        assertEquals(inches(0.60f), summary.day[0].medianMm, 0.05f)
        assertEquals(inches(0.15f), summary.day[1].medianMm, 0.05f)
        assertEquals("Daily-only source excluded from DAY", 1, summary.day[1].coveringSources)

        // NIGHT: only Wed has measurable night rain (1.20"); Tue night was dry (0.00") -> omitted.
        assertEquals(listOf(wed), summary.night.map { it.date })
        assertTrue(summary.night.single().isWettest)
        assertEquals(inches(1.20f), summary.night.single().medianMm, 0.05f)
        assertEquals("Daily-only source excluded from NIGHT", 1, summary.night.single().coveringSources)

        // ALL: Wed includes both Open-Meteo (1.35") and Tomorrow.io daily fallback (2.00") -> 2/2, median 1.675".
        assertEquals(listOf(tue, wed), summary.all.map { it.date })
        assertTrue(summary.all[1].isWettest)
        assertEquals(2, summary.all[1].coveringSources)
        assertEquals(inches(1.675f), summary.all[1].medianMm, 0.05f)
    }

    @Test
    fun `night-only storm leaves day list empty while SummaryByPeriod stays non-empty`() {
        val source = WeatherSource.NWS
        val wed = today.plusDays(2)
        val startMs = DailyRainLabels.nightWindowMs(wed, zone).first
        val hourly = (0..23).map { h ->
            HourlyForecast(
                dateTime = startMs + h * 3_600_000L,
                temperature = 50f,
                condition = if (h == 2) "Rain" else "Clear",
                precipAmountMm = if (h == 2) inches(0.80f) else 0f, // Tue 22:00 (night only)
                source = source.id,
                locationLat = lat,
                locationLon = lon,
                fetchedAt = startMs - 3_600_000L,
            )
        }

        val summary = UpcomingRainfall.summarizeAll(listOf(source), emptyList(), hourly, lat, lon, today, nowMs, zone)
        assertFalse(summary.isEmpty)
        assertTrue(summary.day.isEmpty())
        assertEquals(1, summary.night.size)
        assertEquals(1, summary.all.size)
    }

    @Test
    fun `returns empty list when all upcoming days are dry or climate normals only`() {
        val sources = listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO)
        val rows = listOf(
            daily(WeatherSource.NWS, today, 0f),
            daily(WeatherSource.OPEN_METEO, today.plusDays(1), 0.005f), // below 0.01 in
            daily(WeatherSource.OPEN_METEO, today.plusDays(2), 2.5f, isClimateNormal = true),
        )
        assertTrue(UpcomingRainfall.summarize(sources, rows, emptyList(), lat, lon, today, nowMs, zone).isEmpty())
    }

    @Test
    fun `ties within 0_01 in share wettest star and all-zero-median falls back to max`() {
        val sources = listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.SILURIAN)
        val d1 = today.plusDays(1)
        val d2 = today.plusDays(2)

        val tied = UpcomingRainfall.summarize(
            sources,
            listOf(
                daily(WeatherSource.NWS, d1, 1.00f),
                daily(WeatherSource.NWS, d2, 1.005f),
            ),
            emptyList(),
            lat,
            lon,
            today,
            nowMs,
            zone,
        )
        assertTrue("Both days within 0.01 in tie share star", tied.all { it.isWettest })

        val minorityOnly = UpcomingRainfall.summarize(
            sources,
            listOf(
                daily(WeatherSource.NWS, d1, 0f),
                daily(WeatherSource.OPEN_METEO, d1, 0f),
                daily(WeatherSource.SILURIAN, d1, 0.40f),
                daily(WeatherSource.NWS, d2, 0f),
                daily(WeatherSource.OPEN_METEO, d2, 0f),
                daily(WeatherSource.SILURIAN, d2, 0.90f),
            ),
            emptyList(),
            lat,
            lon,
            today,
            nowMs,
            zone,
        )
        assertFalse(minorityOnly[0].isWettest)
        assertTrue("When all medians are 0, highest max gets wettest star", minorityOnly[1].isWettest)
    }

    @Test
    fun `table formatting strips repeated unit suffix and collapses single-source or equal ranges`() {
        assertEquals(".61–1.4in", UpcomingRainfallTable.formatRange(inches(0.61f), inches(1.35f), 7, Locale.US))
        assertEquals("0–1.2in", UpcomingRainfallTable.formatRange(0f, inches(1.19f), 3, Locale.US))
        assertEquals("—", UpcomingRainfallTable.formatRange(inches(1.0f), inches(1.0f), 1, Locale.US))
        assertEquals(".85in", UpcomingRainfallTable.formatRange(inches(0.85f), inches(0.85f), 4, Locale.US))
        assertEquals("15–34mm", UpcomingRainfallTable.formatRange(15f, 34f, 5, Locale.GERMANY))

        val summary = UpcomingRainfall.DaySummary(
            date = today.plusDays(5),
            medianMm = inches(1.21f),
            minMm = inches(1.03f),
            maxMm = inches(2.14f),
            coveringSources = 5,
            totalEnabledSources = 7,
            wetSources = 5,
            isWettest = true,
            barFraction = 0.565f,
            minBarFraction = 0.481f,
            maxBarFraction = 1f,
        )
        val cells = UpcomingRainfallTable.cells(summary, today = today, selectedDate = today.plusDays(5), locale = Locale.US)
        assertTrue(cells.day.startsWith(UpcomingRainfallTable.WETTEST_STAR))
        assertEquals("1.2in", cells.median)
        assertEquals("1–2.1in", cells.range)
        assertEquals("5/7", cells.sources)
        assertTrue(cells.isSelected)

        // Wide layout includes bar; very narrow layout drops bar without negative widths.
        val wide = UpcomingRainfallTable.layout(
            tableWidth = 360f,
            dayHeader = "Day", medianHeader = "Median", rangeHeader = "Range", sourcesHeader = "Src",
            cells = listOf(cells),
            minGap = 8f, minBarWidth = 44f, maxBarWidth = 140f,
            measure = { text, _ -> text.length * 7f },
        )
        assertTrue(wide.showBar)
        assertTrue(wide.barWidth in 44f..140f)

        val narrow = UpcomingRainfallTable.layout(
            tableWidth = 180f,
            dayHeader = "Day", medianHeader = "Median", rangeHeader = "Range", sourcesHeader = "Src",
            cells = listOf(cells),
            minGap = 8f, minBarWidth = 44f, maxBarWidth = 140f,
            measure = { text, _ -> text.length * 7f },
        )
        assertFalse(narrow.showBar)
        assertEquals(0f, narrow.barWidth, 0.01f)
    }
}
