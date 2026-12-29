package com.weatherwidget.shared.graph

import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.DailyForecastSnapshot
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.DaySourceComparison.SortColumn
import com.weatherwidget.test.category.ShortDuration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** The Forecast Comparison "All sources for <day>" rule (plans/261105-all-sources-day-comparison.md). */
@Category(ShortDuration::class)
class DaySourceComparisonTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val now = LocalDateTime.of(2026, 11, 5, 10, 0)
    private val nowMs = now.atZone(zone).toInstant().toEpochMilli()
    private val tomorrow = LocalDate.of(2026, 11, 6)
    private val lat = 37.422
    private val lon = -122.084
    private val minute = 60_000L
    private val hour = 3_600_000L

    private fun stored(
        source: WeatherSource,
        high: Float?,
        low: Float? = 50f,
        lastConfirmedAt: Long = nowMs - 30 * minute,
        fetchedAt: Long = lastConfirmedAt,
        rowLat: Double = lat,
        rowLon: Double = lon,
        precip: Int? = null,
        dayMax: Int? = null,
        nightMax: Int? = null,
        peakAt: Long? = null,
        noonCloud: Int? = null,
        amountMm: Float? = null,
        climateNormal: Boolean = false,
    ): DaySourceComparison.StoredRow {
        val f = DailyForecast(
            date = tomorrow.toString(), highTemp = high, lowTemp = low, condition = "Cloudy",
            precipProbability = precip, precipAmountMm = amountMm, isClimateNormal = climateNormal,
            source = source.id, noonCloudPercent = noonCloud, hourlyDayPrecipMax = dayMax,
            hourlyNightPrecipMax = nightMax, hourlyDayPrecipPeakAt = peakAt,
            fetchedAt = fetchedAt, lastConfirmedAt = lastConfirmedAt,
        )
        val s = DailyForecastSnapshot(
            date = f.date, highTemp = high, lowTemp = low, condition = f.condition,
            precipProbability = precip, precipAmountMm = amountMm, fetchedAt = fetchedAt,
            lastConfirmedAt = lastConfirmedAt,
        )
        return DaySourceComparison.StoredRow(f, s, rowLat, rowLon)
    }

    private fun build(
        sources: List<WeatherSource>,
        stored: List<DaySourceComparison.StoredRow>,
        hourly: List<HourlyForecast> = emptyList(),
        date: LocalDate = tomorrow,
    ) = DaySourceComparison.build(
        date = date, now = now, lat = lat, lon = lon, sources = sources, stored = stored,
        history = emptyList(), hourly = hourly, use24HourClock = false, zone = zone,
    ).also { rows ->
        println("DaySourceComparisonTest rows: " + rows.joinToString { "${it.source.id}=${it.high}/${it.low} day=${it.dayRainPercent} peak=${it.dayPeakLabel} cloud=${it.noonCloudPercent}" })
    }

    @Test
    fun `sorts by high descending, ties keep the source order, a source without a row comes last`() {
        val sources = listOf(
            WeatherSource.TOMORROW_IO, WeatherSource.NWS, WeatherSource.OPEN_METEO,
            WeatherSource.WEATHER_API, WeatherSource.GOOGLE_WEATHER,
        )
        val rows = build(
            sources,
            listOf(
                stored(WeatherSource.NWS, 66f),
                stored(WeatherSource.OPEN_METEO, 67f),
                stored(WeatherSource.WEATHER_API, 67f),
                stored(WeatherSource.GOOGLE_WEATHER, 68f),
            ),
        )
        assertEquals(
            listOf(WeatherSource.GOOGLE_WEATHER, WeatherSource.OPEN_METEO, WeatherSource.WEATHER_API, WeatherSource.NWS, WeatherSource.TOMORROW_IO),
            rows.map { it.source },
        )
        val missing = rows.last()
        assertFalse(missing.hasForecast)
        assertNull(missing.high)
        assertNull(missing.lastConfirmedAt)
    }

    @Test
    fun `newest fetch wins over an older one with a higher high`() {
        val rows = build(
            listOf(WeatherSource.OPEN_METEO),
            listOf(
                stored(WeatherSource.OPEN_METEO, 75f, lastConfirmedAt = nowMs - 10 * hour),
                stored(WeatherSource.OPEN_METEO, 64f, lastConfirmedAt = nowMs - 1 * hour),
            ),
        )
        assertEquals(64f, rows.single().high)
    }

    @Test
    fun `climate normal and generic gap rows never stand for a source`() {
        val rows = build(
            listOf(WeatherSource.OPEN_METEO, WeatherSource.GENERIC_GAP),
            listOf(
                stored(WeatherSource.OPEN_METEO, 60f, climateNormal = true),
                stored(WeatherSource.GENERIC_GAP, 61f),
            ),
        )
        assertEquals(listOf(WeatherSource.OPEN_METEO), rows.map { it.source })
        assertFalse(rows.single().hasForecast)
    }

    @Test
    fun `a newer row at a GPS-excursion fragment does not displace the nearest site's row`() {
        val rows = build(
            listOf(WeatherSource.NWS),
            listOf(
                stored(WeatherSource.NWS, 66f, lastConfirmedAt = nowMs - 2 * hour),
                // 0.05° away: inside the coarse box, a different site.
                stored(WeatherSource.NWS, 80f, lastConfirmedAt = nowMs - 5 * minute, rowLat = lat + 0.05),
            ),
        )
        assertEquals(66f, rows.single().high)
        assertEquals(nowMs - 2 * hour, rows.single().lastConfirmedAt)
    }

    @Test
    fun `rain uses the widget's stored hourly max over the provider daily chance, with the peak hour above 0 percent`() {
        val peak = tomorrow.atTime(14, 0).atZone(zone).toInstant().toEpochMilli()
        val rows = build(
            listOf(WeatherSource.OPEN_METEO, WeatherSource.GOOGLE_WEATHER),
            listOf(
                stored(WeatherSource.OPEN_METEO, 67f, precip = 20, dayMax = 60, nightMax = 25, peakAt = peak),
                stored(WeatherSource.GOOGLE_WEATHER, 66f, precip = 10, dayMax = 10, nightMax = 0, peakAt = peak),
            ),
        )
        val meteo = rows.first { it.source == WeatherSource.OPEN_METEO }
        assertEquals(60, meteo.dayRainPercent)
        assertEquals(25, meteo.nightRainPercent)
        assertEquals("2pm", meteo.dayPeakLabel)
        assertEquals("the Peak column sorts on the instant the label names", peak, meteo.dayPeakAt)
        val google = rows.first { it.source == WeatherSource.GOOGLE_WEATHER }
        assertEquals(10, google.dayRainPercent)
        // The daily view hides a 10% day's hour (PEAK_HOUR_MIN_EXCLUSIVE_PERCENT); the table does not
        // (user, 2026-11-20).
        assertEquals("2pm", google.dayPeakLabel)
        assertEquals(peak, google.dayPeakAt)
    }

    /** plans/261113-today-rain-peak-never-hidden.md: a past date's Peak cell replays the frozen hour. */
    @Test
    fun `a past date's peak cell shows the hour frozen with its chance`() {
        val yesterday = now.toLocalDate().minusDays(1)
        val peak = yesterday.atTime(15, 0).atZone(zone).toInstant().toEpochMilli()
        val history = listOf(
            com.weatherwidget.data.model.DailyHistory(
                date = yesterday.toEpochDay() * 86_400_000L, source = WeatherSource.NWS.id,
                locationLat = lat, locationLon = lon, computedHighTemp = 64f, computedLowTemp = 50f,
                condition = "Rain", updatedAt = 1L, forecastDayPrecipChance = 70, forecastDayPrecipPeakAt = peak,
            ),
        )
        val rows = DaySourceComparison.build(
            date = yesterday, now = now, lat = lat, lon = lon, sources = listOf(WeatherSource.NWS), stored = emptyList(),
            history = history, hourly = emptyList(), use24HourClock = false, zone = zone,
        )
        val nws = rows.single()
        println("past date row: day=${nws.dayRainPercent} peak=${nws.dayPeakLabel} peakAt=${nws.dayPeakAt}")
        assertEquals(70, nws.dayRainPercent)
        assertEquals("3pm", nws.dayPeakLabel)
        assertEquals(peak, nws.dayPeakAt)
        assertEquals("3pm", DaySourceComparison.cells(nws, nowMs, useCelsius = false).peak)
    }

    @Test
    fun `noon cloud comes from the source's own hourly noon, else its forecast row`() {
        val noon = tomorrow.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val hourly = listOf(
            HourlyForecast(noon, 65f, "Cloudy", cloudCover = 80, source = WeatherSource.OPEN_METEO.id, fetchedAt = nowMs, locationLat = lat, locationLon = lon),
            // Another source's noon must not leak into Google's row.
            HourlyForecast(noon, 65f, "Cloudy", cloudCover = 5, source = WeatherSource.NWS.id, fetchedAt = nowMs, locationLat = lat, locationLon = lon),
        )
        val rows = build(
            listOf(WeatherSource.OPEN_METEO, WeatherSource.GOOGLE_WEATHER),
            listOf(
                stored(WeatherSource.OPEN_METEO, 67f, noonCloud = 30),
                stored(WeatherSource.GOOGLE_WEATHER, 66f, noonCloud = 35),
            ),
            hourly = hourly,
        )
        assertEquals(80, rows.first { it.source == WeatherSource.OPEN_METEO }.noonCloudPercent)
        assertEquals(35, rows.first { it.source == WeatherSource.GOOGLE_WEATHER }.noonCloudPercent)
    }

    @Test
    fun `age is from lastConfirmedAt, so a re-confirmed old fetch reads as fresh`() {
        val rows = build(
            listOf(WeatherSource.NWS, WeatherSource.OPEN_WEATHER_MAP),
            listOf(
                stored(WeatherSource.NWS, 66f, fetchedAt = nowMs - 3 * 24 * hour, lastConfirmedAt = nowMs - 40 * minute),
                stored(WeatherSource.OPEN_WEATHER_MAP, 64f, lastConfirmedAt = nowMs - 26 * hour),
            ),
        )
        val nws = DaySourceComparison.cells(rows.first { it.source == WeatherSource.NWS }, nowMs, useCelsius = false)
        assertEquals("40m", nws.age)
        assertFalse(nws.ageIsStale)
        val owm = DaySourceComparison.cells(rows.first { it.source == WeatherSource.OPEN_WEATHER_MAP }, nowMs, useCelsius = false)
        assertEquals("1d", owm.age)
        assertTrue(owm.ageIsStale)
        assertEquals("OWM", owm.source)
        assertEquals("64°", owm.high)
    }

    @Test
    fun `cells print short names, rain and its peak hour in separate columns, and blank for a zero amount`() {
        val peak = tomorrow.atTime(13, 0).atZone(zone).toInstant().toEpochMilli()
        val rows = build(
            listOf(WeatherSource.SILURIAN),
            listOf(stored(WeatherSource.SILURIAN, 65f, low = 49f, dayMax = 30, nightMax = 20, peakAt = peak, noonCloud = 45, amountMm = 0f)),
        )
        val c = DaySourceComparison.cells(rows.single(), nowMs, useCelsius = false)
        assertEquals("Silur", c.source)
        assertEquals("49°", c.low)
        assertEquals("30%", c.dayRain)
        assertEquals("1pm", c.peak)
        assertEquals(listOf("Silur", "65°", "49°", "—", "30%", "—", "1pm", "20%", "—", "45%", "—", "—", "30m"), c.values())
        assertEquals("20%", c.nightRain)
        assertEquals("45%", c.cloud)
        assertEquals("", c.amount)
        assertEquals("", c.nightAmount)
    }

    @Test
    fun `0 percent daytime rain leaves Peak blank with no dash, while missing data still shows a dash`() {
        val peak = tomorrow.atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
        val rows = build(
            listOf(WeatherSource.NWS, WeatherSource.SILURIAN),
            listOf(
                stored(WeatherSource.NWS, 65f, low = 49f, dayMax = 0, nightMax = 0, peakAt = peak),
                // SILURIAN has no forecast at all
            ),
        )
        val nws = rows.first { it.source == WeatherSource.NWS }
        assertNull(nws.dayPeakLabel)
        assertNull(nws.dayPeakAt)
        val nwsCells = DaySourceComparison.cells(nws, nowMs, useCelsius = false)
        assertEquals("", nwsCells.values()[SortColumn.PEAK.ordinal])

        val silur = rows.first { it.source == WeatherSource.SILURIAN }
        val silurCells = DaySourceComparison.cells(silur, nowMs, useCelsius = false)
        assertEquals("—", silurCells.values()[SortColumn.PEAK.ordinal])
    }

    @Test
    fun `formatAge boundaries`() {
        assertEquals("0m", DaySourceComparison.formatAge(30_000L))
        assertEquals("59m", DaySourceComparison.formatAge(59 * minute))
        assertEquals("1h", DaySourceComparison.formatAge(60 * minute))
        assertEquals("23h", DaySourceComparison.formatAge(24 * hour - 1))
        assertEquals("1d", DaySourceComparison.formatAge(24 * hour))
    }

    @Test
    fun `formatBias signs and celsius`() {
        assertEquals("+2.1°", DaySourceComparison.formatBias(2.1, useCelsius = false))
        assertEquals("−1.2°", DaySourceComparison.formatBias(-1.2, useCelsius = false))
        assertEquals("0.0°", DaySourceComparison.formatBias(-0.01, useCelsius = false))
        assertEquals("+1.0°", DaySourceComparison.formatBias(1.8, useCelsius = true))
    }

    /** Every character 7 units wide, bold 8: the widths below are easy to count. */
    private val fakeMeasure: (String, Boolean) -> Float = { text, bold -> text.length * if (bold) 8f else 7f }
    private val layoutHeaders = listOf("Source", "High", "Low", "Now", "Day", "Total", "Peak", "Night", "Total", "Cloud", "Fog", "T−Td", "Age")
    private val nonFogColumns = SortColumn.entries.indices.toList() - DaySourceComparison.FOG_COLUMN - DaySourceComparison.NIGHT_AMOUNT_COLUMN - DaySourceComparison.DEW_SPREAD_COLUMN

    private fun layoutCells(amount: String = "0.25\"", nightAmount: String = "") = listOf(
        DaySourceComparison.Cells("Google", "55.8°", "48.2°", "100%", "9am", "75%", amount, "99%", "0m", false, lowWhole = "48°", nightAmount = nightAmount),
        DaySourceComparison.Cells("NWS", "60°", "47°", "100%", "8am", "98%", "", "99%", "0m", false, lowWhole = "47°", nightAmount = ""),
    )

    /** Content widths with [fakeMeasure]: header vs bold cells, per shown column. */
    private fun contentSum(layout: DaySourceComparison.Layout, cells: List<DaySourceComparison.Cells>): Float =
        layout.columns.indices.sumOf { i ->
            maxOf(fakeMeasure(layoutHeaders[layout.columns[i]], false), cells.maxOf { fakeMeasure(layout.values(it)[i], true) }).toDouble()
        }.toFloat()

    @Test
    fun `layout shows every column with decimals when they fit, spare width as even gaps`() {
        val cells = layoutCells()
        val layout = DaySourceComparison.layout(600f, 6f, layoutHeaders, cells, fakeMeasure)
        println("DaySourceComparisonTest wide layout: $layout")
        assertEquals(DaySourceComparison.FitStep.ALL, layout.step)
        assertEquals("no Now or Fog values: neither offered", nonFogColumns - DaySourceComparison.HEADER_RAIN_COLUMN, layout.columns)
        assertEquals("48.2°", layout.values(cells[0])[2])
        assertEquals(600f, layout.widths.sum(), 0.01f)
        // Source keeps its content width ("Google" bold = 48); every other column carries the same gap.
        assertEquals(48f, layout.widths[0], 0.01f)
        val gap = (600f - contentSum(layout, cells)) / 8
        assertEquals(contentSum(layout, cells) + 8 * gap, layout.widths.sum(), 0.01f)
    }

    @Test
    fun `layout rounds Low before dropping Amount, then drops Amount`() {
        val cells = layoutCells()
        val all = contentSum(DaySourceComparison.Layout(DaySourceComparison.FitStep.ALL, nonFogColumns - DaySourceComparison.HEADER_RAIN_COLUMN, emptyList()), cells)
        val whole = contentSum(DaySourceComparison.Layout(DaySourceComparison.FitStep.WHOLE_LOWS, nonFogColumns - DaySourceComparison.HEADER_RAIN_COLUMN, emptyList()), cells)
        println("DaySourceComparisonTest content all=$all wholeLows=$whole")
        assertTrue(whole < all)

        // Just too narrow for decimals at the minimum gap, wide enough for whole lows.
        val rounded = DaySourceComparison.layout(all + 8 * 6f - 1f, 6f, layoutHeaders, cells, fakeMeasure)
        assertEquals(DaySourceComparison.FitStep.WHOLE_LOWS, rounded.step)
        assertEquals(listOf("Google", "55.8°", "48°"), rounded.values(cells[0]).take(3))
        assertTrue(rounded.showAmount)

        // Too narrow even for whole lows: Amount goes, decimals come back.
        val noAmount = DaySourceComparison.layout(whole + 8 * 6f - 1f, 6f, layoutHeaders, cells, fakeMeasure)
        assertEquals(DaySourceComparison.FitStep.NO_AMOUNT, noAmount.step)
        assertFalse(DaySourceComparison.AMOUNT_COLUMN in noAmount.columns)
        assertEquals(8, noAmount.values(cells[0]).size)
        assertEquals("48.2°", noAmount.values(cells[0])[2])
        assertEquals("Cloud", noAmount.headers(layoutHeaders)[6])
        assertEquals("rain group spans Day..Night once Total drops", 3..5, noAmount.rainGroupSpan())
    }

    @Test
    fun `layout never shows Amount when no row has one, and shrinks proportionally when nothing fits`() {
        val cells = layoutCells(amount = "")
        val wide = DaySourceComparison.layout(600f, 6f, layoutHeaders, cells, fakeMeasure)
        assertEquals(DaySourceComparison.FitStep.NO_AMOUNT, wide.step)

        val tiny = DaySourceComparison.layout(100f, 6f, layoutHeaders, cells, fakeMeasure)
        println("DaySourceComparisonTest tiny layout: $tiny")
        assertEquals(DaySourceComparison.FitStep.NO_AMOUNT_WHOLE_LOWS, tiny.step)
        assertEquals(100f, tiny.widths.sum(), 0.01f)
        assertTrue(tiny.widths.all { it > 0f })
    }

    @Test
    fun `load reads the day plus its night and skips generic gap as a source`() = runBlocking {
        val calls = mutableListOf<String>()
        val host = object : DaySourceComparison.Host {
            override suspend fun visibleSources() = listOf(WeatherSource.NWS, WeatherSource.GENERIC_GAP)
            override suspend fun forecastRows(targetDateEpoch: Long, lat: Double, lon: Double): List<DaySourceComparison.StoredRow> {
                calls += "forecastRows $targetDateEpoch"
                return listOf(stored(WeatherSource.NWS, 66f))
            }
            override suspend fun dailyHistory(targetDateEpoch: Long, lat: Double, lon: Double): List<DailyHistory> = emptyList()
            override suspend fun hourly(startMs: Long, endMs: Long, lat: Double, lon: Double, sourceIds: List<String>): List<HourlyForecast> {
                calls += "hourly $startMs $endMs $sourceIds"
                return emptyList()
            }
        }
        val rows = DaySourceComparison.load(host, tomorrow, lat, lon, now, zone, use24HourClock = false)
        println("DaySourceComparisonTest calls: $calls")
        assertEquals(listOf(WeatherSource.NWS), rows.map { it.source })
        assertEquals("forecastRows ${tomorrow.toEpochDay() * 86_400_000L}", calls[0])
        val start = tomorrow.minusDays(1).atTime(20, 0).atZone(zone).toInstant().toEpochMilli()
        val end = tomorrow.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        assertEquals("hourly $start $end [NWS, Generic]", calls[1])
    }

    // --- Age star: a today row the source no longer sends (plans/261113-all-sources-age-star-for-dropped-today.md) ---

    private val today = now.toLocalDate()

    private fun buildToday(stored: List<DaySourceComparison.StoredRow>, nextDay: List<DaySourceComparison.StoredRow>, date: LocalDate = today) =
        DaySourceComparison.build(
            date = date, now = now, lat = lat, lon = lon, sources = listOf(WeatherSource.NWS, WeatherSource.SILURIAN),
            stored = stored, history = emptyList(), hourly = emptyList(),
            use24HourClock = false, zone = zone, nextDay = nextDay,
        ).also { rows -> println("age star rows: " + rows.joinToString { "${it.source.id} noLongerSent=${it.noLongerSent} cell=${DaySourceComparison.cells(it, nowMs, false).age}" }) }

    @Test
    fun `age star - today row older than tomorrow's from a later fetch is starred, the note shows`() {
        // Desktop 2026-11-13: Silurian today confirmed 12:10, tomorrow 16:59 (UTC days after 4 PM).
        val rows = buildToday(
            stored = listOf(stored(WeatherSource.NWS, 63f, lastConfirmedAt = nowMs - minute), stored(WeatherSource.SILURIAN, 64f, lastConfirmedAt = nowMs - 5 * hour)),
            nextDay = listOf(stored(WeatherSource.NWS, 65f, lastConfirmedAt = nowMs - minute), stored(WeatherSource.SILURIAN, 66f, lastConfirmedAt = nowMs - 12 * minute)),
        )
        val cells = rows.associate { it.source to DaySourceComparison.cells(it, nowMs, useCelsius = false) }
        assertEquals("5h*", cells.getValue(WeatherSource.SILURIAN).age)
        assertEquals("1m", cells.getValue(WeatherSource.NWS).age)
        assertTrue(DaySourceComparison.showStarNote(cells.values.toList()))
    }

    @Test
    fun `age star - a failed refresh (tomorrow just as old) is not starred`() {
        val rows = buildToday(
            stored = listOf(stored(WeatherSource.SILURIAN, 64f, lastConfirmedAt = nowMs - 5 * hour)),
            nextDay = listOf(stored(WeatherSource.SILURIAN, 66f, lastConfirmedAt = nowMs - 5 * hour + 2_000L)),
        )
        val cells = rows.map { DaySourceComparison.cells(it, nowMs, useCelsius = false) }
        assertEquals("5h", cells.first { it.source == WeatherSource.SILURIAN.shortDisplayName }.age)
        assertFalse(DaySourceComparison.showStarNote(cells))
    }

    @Test
    fun `age star - none without a tomorrow row, none on a past day`() {
        val todayRows = listOf(stored(WeatherSource.SILURIAN, 64f, lastConfirmedAt = nowMs - 5 * hour))
        assertFalse(buildToday(todayRows, nextDay = emptyList()).any { it.noLongerSent })
        assertFalse(
            "past day",
            buildToday(todayRows, nextDay = listOf(stored(WeatherSource.SILURIAN, 66f, lastConfirmedAt = nowMs - minute)), date = today.minusDays(1))
                .any { it.noLongerSent },
        )
    }

    @Test
    fun `age star - load reads tomorrow's rows only when the day is today`() = runBlocking {
        val asked = mutableListOf<Long>()
        val todayEpoch = today.toEpochDay() * 86_400_000L
        val host = object : DaySourceComparison.Host {
            override suspend fun visibleSources() = listOf(WeatherSource.SILURIAN)
            override suspend fun forecastRows(targetDateEpoch: Long, lat: Double, lon: Double): List<DaySourceComparison.StoredRow> {
                asked += targetDateEpoch
                val confirmed = if (targetDateEpoch == todayEpoch) nowMs - 5 * hour else nowMs - minute
                return listOf(stored(WeatherSource.SILURIAN, 64f, lastConfirmedAt = confirmed))
            }
            override suspend fun dailyHistory(targetDateEpoch: Long, lat: Double, lon: Double): List<DailyHistory> = emptyList()
            override suspend fun hourly(startMs: Long, endMs: Long, lat: Double, lon: Double, sourceIds: List<String>): List<HourlyForecast> = emptyList()
        }
        val rows = DaySourceComparison.load(host, today, lat, lon, now, zone, use24HourClock = false)
        assertEquals(listOf(todayEpoch, todayEpoch + 86_400_000L), asked)
        assertTrue(rows.single().noLongerSent)
        asked.clear()
        DaySourceComparison.load(host, tomorrow, lat, lon, now, zone, use24HourClock = false)
        assertEquals("a future day reads only its own rows", 1, asked.size)
    }

    // --- Column sort (plans/261112-all-sources-column-sort.md) ---

    private fun row(
        source: WeatherSource, order: Int, high: Float? = null, low: Float? = null, day: Int? = null,
        night: Int? = null, peakAt: Long? = null, amount: Float? = null, cloud: Int? = null, confirmed: Long? = null,
    ) = DaySourceComparison.Row(
        source, high, low, day, night, peakAt?.let { "${it}h" }, peakAt, amount, cloud, confirmed, sourceOrder = order,
    )

    private val sortRows = listOf(
        row(WeatherSource.NWS, 0, high = 66f, low = 50f, day = 20, night = 70, peakAt = 15L, amount = 0f, cloud = 90, confirmed = 3_000L),
        row(WeatherSource.OPEN_METEO, 1, high = 68f, low = 48f, day = 60, night = null, peakAt = 9L, amount = 2.5f, cloud = 30, confirmed = 1_000L),
        row(WeatherSource.GOOGLE_WEATHER, 2, high = 66f, low = 52f, day = 60, night = 10, amount = 1.0f, cloud = null, confirmed = 2_000L),
        row(WeatherSource.SILURIAN, 3),
    )

    private fun ids(sort: DaySourceComparison.Sort) =
        DaySourceComparison.sort(sortRows.shuffled(java.util.Random(7)), sort).map { it.source.id }
            .also { println("DaySourceComparisonTest sort ${sort.encode()}: $it") }

    @Test
    fun `each column sorts both ways with blanks last and ties in source order`() {
        fun s(col: DaySourceComparison.SortColumn, desc: Boolean) = DaySourceComparison.Sort(col, desc)
        assertEquals(listOf("OPEN_METEO", "NWS", "GOOGLE_WEATHER", "SILURIAN"), ids(s(SortColumn.HIGH, true)))
        assertEquals(listOf("NWS", "GOOGLE_WEATHER", "OPEN_METEO", "SILURIAN"), ids(s(SortColumn.HIGH, false)))
        assertEquals(listOf("GOOGLE_WEATHER", "NWS", "OPEN_METEO", "SILURIAN"), ids(s(SortColumn.LOW, true)))
        assertEquals(listOf("OPEN_METEO", "NWS", "GOOGLE_WEATHER", "SILURIAN"), ids(s(SortColumn.LOW, false)))
        // Day rain: Meteo (2.5mm) and Google (1.0mm) tie at 60% and break by Day rain amount.
        assertEquals(listOf("OPEN_METEO", "GOOGLE_WEATHER", "NWS", "SILURIAN"), ids(s(SortColumn.DAY_RAIN, true)))
        assertEquals(listOf("NWS", "GOOGLE_WEATHER", "OPEN_METEO", "SILURIAN"), ids(s(SortColumn.DAY_RAIN, false)))
        // Peak: earliest first; no peak hour last both ways.
        assertEquals(listOf("OPEN_METEO", "NWS", "GOOGLE_WEATHER", "SILURIAN"), ids(s(SortColumn.PEAK, false)))
        assertEquals(listOf("NWS", "OPEN_METEO", "GOOGLE_WEATHER", "SILURIAN"), ids(s(SortColumn.PEAK, true)))
        assertEquals(listOf("NWS", "GOOGLE_WEATHER", "OPEN_METEO", "SILURIAN"), ids(s(SortColumn.NIGHT_RAIN, true)))
        assertEquals(listOf("GOOGLE_WEATHER", "NWS", "OPEN_METEO", "SILURIAN"), ids(s(SortColumn.NIGHT_RAIN, false)))
        // A zero amount prints blank, so it sorts with the blanks.
        assertEquals(listOf("OPEN_METEO", "GOOGLE_WEATHER", "NWS", "SILURIAN"), ids(s(SortColumn.AMOUNT, true)))
        assertEquals(listOf("GOOGLE_WEATHER", "OPEN_METEO", "NWS", "SILURIAN"), ids(s(SortColumn.AMOUNT, false)))
        assertEquals(listOf("NWS", "OPEN_METEO", "GOOGLE_WEATHER", "SILURIAN"), ids(s(SortColumn.CLOUD, true)))
        // Age ascending = freshest (newest lastConfirmedAt) first.
        assertEquals(listOf("NWS", "GOOGLE_WEATHER", "OPEN_METEO", "SILURIAN"), ids(s(SortColumn.AGE, false)))
        assertEquals(listOf("OPEN_METEO", "GOOGLE_WEATHER", "NWS", "SILURIAN"), ids(s(SortColumn.AGE, true)))
        // Source: by short name (Google, Meteo, NWS, Silur), never blank.
        assertEquals(listOf("GOOGLE_WEATHER", "OPEN_METEO", "NWS", "SILURIAN"), ids(s(SortColumn.SOURCE, false)))
        assertEquals(listOf("SILURIAN", "NWS", "OPEN_METEO", "GOOGLE_WEATHER"), ids(s(SortColumn.SOURCE, true)))
    }

    @Test
    fun `build keeps the default high sort and numbers rows in source order`() {
        val sources = listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.SILURIAN)
        val rows = build(sources, listOf(stored(WeatherSource.NWS, 66f), stored(WeatherSource.OPEN_METEO, 68f)))
        assertEquals(listOf(WeatherSource.OPEN_METEO, WeatherSource.NWS, WeatherSource.SILURIAN), rows.map { it.source })
        assertEquals(listOf(1, 0, 2), rows.map { it.sourceOrder })
    }

    @Test
    fun `a tap flips the sorted column and starts another in its first direction`() {
        val start = DaySourceComparison.Sort.DEFAULT
        assertEquals(DaySourceComparison.Sort(SortColumn.HIGH, true), start)
        assertEquals(DaySourceComparison.Sort(SortColumn.HIGH, false), start.tapped(SortColumn.HIGH))
        assertEquals("lowest low first", DaySourceComparison.Sort(SortColumn.LOW, false), start.tapped(SortColumn.LOW))
        assertEquals(DaySourceComparison.Sort(SortColumn.LOW, true), start.tapped(SortColumn.LOW).tapped(SortColumn.LOW))
        assertEquals(DaySourceComparison.Sort(SortColumn.DAY_RAIN, true), start.tapped(SortColumn.DAY_RAIN))
        assertEquals(DaySourceComparison.Sort(SortColumn.DAY_RAIN, false), start.tapped(SortColumn.DAY_RAIN).tapped(SortColumn.DAY_RAIN))
        assertEquals(DaySourceComparison.Sort(SortColumn.AGE, false), start.tapped(SortColumn.AGE))
        assertEquals(DaySourceComparison.Sort(SortColumn.SOURCE, false), start.tapped(SortColumn.SOURCE))
        assertEquals("earliest peak first", DaySourceComparison.Sort(SortColumn.PEAK, false), start.tapped(SortColumn.PEAK))
    }

    @Test
    fun `stored sort text round-trips and anything unknown reads as the default`() {
        for (col in SortColumn.entries) for (desc in listOf(true, false)) {
            val sort = DaySourceComparison.Sort(col, desc)
            assertEquals(sort, DaySourceComparison.Sort.decode(sort.encode()))
        }
        assertEquals("DAY_RAIN:desc", DaySourceComparison.Sort(SortColumn.DAY_RAIN, true).encode())
        listOf(null, "", "RAIN:desc", "BIAS:desc", "HIGH", "HIGH:up").forEach {
            assertEquals(it.toString(), DaySourceComparison.Sort.DEFAULT, DaySourceComparison.Sort.decode(it))
        }
    }

    @Test
    fun `header arrow marks only the sorted column`() {
        val sort = DaySourceComparison.Sort(SortColumn.DAY_RAIN, true)
        assertEquals("Rain ▾", DaySourceComparison.headerLabel("Rain", SortColumn.DAY_RAIN, sort))
        assertEquals("Rain ▴", DaySourceComparison.headerLabel("Rain", SortColumn.DAY_RAIN, sort.tapped(SortColumn.DAY_RAIN)))
        assertEquals("High", DaySourceComparison.headerLabel("High", SortColumn.HIGH, sort))
        assertEquals(13, SortColumn.entries.size)
        assertEquals(5, DaySourceComparison.AMOUNT_COLUMN)
        assertEquals(8, DaySourceComparison.NIGHT_AMOUNT_COLUMN)
        assertEquals(3, DaySourceComparison.HEADER_RAIN_COLUMN)
        assertEquals(10, DaySourceComparison.FOG_COLUMN)
        assertEquals(11, DaySourceComparison.DEW_SPREAD_COLUMN)
        assertEquals(DaySourceComparison.AMOUNT_COLUMN, SortColumn.AMOUNT.ordinal)
        assertEquals(DaySourceComparison.NIGHT_AMOUNT_COLUMN, SortColumn.NIGHT_AMOUNT.ordinal)
        assertEquals(DaySourceComparison.DEW_SPREAD_COLUMN, SortColumn.DEW_SPREAD.ordinal)
    }

    @Test
    fun `legend explains the ambiguous columns in column order, Amount only while shown`() {
        val all = DaySourceComparison.legendColumns(showAmount = true)
        println("DaySourceComparisonTest legend: $all")
        assertEquals(
            listOf(
                SortColumn.DAY_RAIN, SortColumn.AMOUNT, SortColumn.PEAK, SortColumn.NIGHT_RAIN,
                SortColumn.CLOUD, SortColumn.AGE,
            ),
            all,
        )
        assertEquals(all - SortColumn.AMOUNT, DaySourceComparison.legendColumns(showAmount = false))
        assertEquals(listOf(SortColumn.HEADER_RAIN) + all, DaySourceComparison.legendColumns(showAmount = true, showHeaderRain = true))
        assertEquals(
            listOf(
                SortColumn.DAY_RAIN, SortColumn.AMOUNT, SortColumn.PEAK, SortColumn.NIGHT_RAIN,
                SortColumn.NIGHT_AMOUNT, SortColumn.CLOUD, SortColumn.AGE,
            ),
            DaySourceComparison.legendColumns(showAmount = true, showNightAmount = true),
        )
        assertEquals(
            listOf(
                SortColumn.DAY_RAIN, SortColumn.PEAK, SortColumn.NIGHT_RAIN,
                SortColumn.NIGHT_AMOUNT, SortColumn.CLOUD, SortColumn.AGE,
            ),
            DaySourceComparison.legendColumns(showAmount = false, showNightAmount = true),
        )
    }

    // ---- Now column: the header's rain % (plans/261120-all-sources-header-rain-column.md) ----

    private fun todayHourly(source: WeatherSource, chances: Map<Int, Int>, rowLat: Double = lat, rowLon: Double = lon) =
        chances.map { (h, p) ->
            HourlyForecast(
                today.atTime(h, 0).atZone(zone).toInstant().toEpochMilli(), 60f, "Cloudy", precipProbability = p,
                source = source.id, fetchedAt = nowMs, locationLat = rowLat, locationLon = rowLon,
            )
        }

    private fun storedToday(source: WeatherSource, high: Float) = stored(source, high).let {
        it.copy(forecast = it.forecast.copy(date = today.toString()), snapshot = it.snapshot.copy(date = today.toString()))
    }

    private fun buildToday(hourly: List<HourlyForecast>, lookahead: Int, sources: List<WeatherSource> = listOf(WeatherSource.OPEN_METEO)) =
        DaySourceComparison.build(
            date = today, now = now, lat = lat, lon = lon, sources = sources,
            stored = sources.map { storedToday(it, 65f) }, history = emptyList(), hourly = hourly,
            use24HourClock = false, zone = zone, rainLookaheadHours = lookahead,
        ).also { rows -> println("DaySourceComparisonTest today rows: " + rows.joinToString { "${it.source.id} now=${it.headerRainPercent} day=${it.dayRainPercent}" }) }

    /** The header's calculator reads the system zone; pin it to the test's. */
    private fun <T> inTestZone(block: () -> T): T {
        val zone0 = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(zone))
        try {
            return block()
        } finally {
            java.util.TimeZone.setDefault(zone0)
        }
    }

    @Test
    fun `Now is the header's chance over its lookahead, not the day's max`() = inTestZone {
        // 20 % for the next hours, 80 % at 3 pm: Day reads 80, Now (1 h from 10 am) 20; a 6 h lookahead reaches 3 pm.
        val hourly = todayHourly(WeatherSource.OPEN_METEO, (8..20).associateWith { if (it == 15) 80 else 20 })
        val oneHour = buildToday(hourly, lookahead = 1).single()
        assertEquals(20, oneHour.headerRainPercent)
        assertEquals(80, oneHour.dayRainPercent)
        assertEquals(80, buildToday(hourly, lookahead = 6).single().headerRainPercent)
        assertEquals("20%", DaySourceComparison.cells(oneHour, nowMs, useCelsius = false).headerRain)
    }

    @Test
    fun `Now matches HeaderContent for the same rows, and prints 0 percent`() = inTestZone {
        run {
            val hourly = todayHourly(WeatherSource.OPEN_METEO, mapOf(9 to 0, 10 to 0, 11 to 40, 12 to 0)) +
                todayHourly(WeatherSource.NWS, (8..14).associateWith { 0 })
            val rows = buildToday(hourly, lookahead = 1, sources = listOf(WeatherSource.OPEN_METEO, WeatherSource.NWS))
            for (row in rows) {
                val header = com.weatherwidget.shared.util.HeaderContent.headerRainProbability(
                    hourly.filter { it.source == row.source.id }, row.source.id, now, 1,
                )
                assertEquals(row.source.id, header, row.headerRainPercent)
            }
            val nws = rows.first { it.source == WeatherSource.NWS }
            assertEquals(0, nws.headerRainPercent)
            assertEquals("0 % prints (the header hides it; a table blank reads as no data)", "0%", DaySourceComparison.cells(nws, nowMs, false).headerRain)
        }
    }

    @Test
    fun `Now is blank on any day but today`() {
        val hourly = (8..20).map { h ->
            HourlyForecast(
                tomorrow.atTime(h, 0).atZone(zone).toInstant().toEpochMilli(), 60f, "Rain", precipProbability = 90,
                source = WeatherSource.OPEN_METEO.id, fetchedAt = nowMs, locationLat = lat, locationLon = lon,
            )
        }
        val row = build(listOf(WeatherSource.OPEN_METEO), listOf(stored(WeatherSource.OPEN_METEO, 64f)), hourly = hourly).single()
        assertNull(row.headerRainPercent)
        assertEquals("", DaySourceComparison.cells(row, nowMs, false).headerRain)
    }

    private fun nowCells() = layoutCells().mapIndexed { i, c -> c.copy(headerRain = if (i == 0) "100%" else "5%") }

    @Test
    fun `layout adds Now only with plenty of width, dropping it before lows round or Total drops`() {
        val cells = nowCells()
        val withNow = contentSum(DaySourceComparison.Layout(DaySourceComparison.FitStep.ALL, nonFogColumns, emptyList(), true), cells)
        val without = contentSum(DaySourceComparison.Layout(DaySourceComparison.FitStep.ALL, nonFogColumns - DaySourceComparison.HEADER_RAIN_COLUMN, emptyList()), cells)
        println("DaySourceComparisonTest Now content with=$withNow without=$without")
        val minGap = 6f
        val plentyGap = minGap * DaySourceComparison.HEADER_RAIN_MIN_GAP_DP / DaySourceComparison.MIN_COLUMN_GAP_DP

        val wide = DaySourceComparison.layout(withNow + 9 * plentyGap, minGap, layoutHeaders, cells, fakeMeasure)
        assertTrue(wide.showHeaderRain)
        assertEquals(nonFogColumns, wide.columns)
        assertEquals("100%", wide.values(cells[0])[3])
        assertEquals("Rain spans Now..Total", 3..7, wide.rainGroupSpan())
        // The label starts at Now's text, clear of Low's (not at Now's gap), and ends at Total's right edge.
        val (start, width) = wide.rainGroupBounds()!!
        val nowGap = wide.widths[3] - wide.contentWidths[3]
        println("DaySourceComparisonTest rain group start=$start width=$width nowGap=$nowGap")
        assertTrue("Now has a gap to skip", nowGap >= plentyGap)
        assertEquals(wide.widths.take(3).sum() + nowGap, start, 0.01f)
        assertEquals(wide.widths.take(8).sum(), start + width, 0.01f)

        // Room for Now at the normal gap but not at the plenty gap: Now goes, decimals and Total stay.
        val tight = DaySourceComparison.layout(withNow + 9 * plentyGap - 1f, minGap, layoutHeaders, cells, fakeMeasure)
        assertFalse(tight.showHeaderRain)
        assertEquals(DaySourceComparison.FitStep.ALL, tight.step)
        assertFalse(DaySourceComparison.HEADER_RAIN_COLUMN in tight.columns)
        assertEquals("Rain spans Day..Total", 3..6, tight.rainGroupSpan())

        // Growing back (a desktop window widened, a phone rotated) brings it back.
        assertTrue(DaySourceComparison.layout(withNow + 9 * plentyGap + 50f, minGap, layoutHeaders, cells, fakeMeasure).showHeaderRain)
    }

    @Test
    fun `layout offers Now on top of the no-Total step when no row has an amount`() {
        val cells = nowCells().map { it.copy(amount = "") }
        val wide = DaySourceComparison.layout(800f, 6f, layoutHeaders, cells, fakeMeasure)
        assertTrue(wide.showHeaderRain)
        assertEquals(DaySourceComparison.FitStep.NO_AMOUNT, wide.step)
        assertEquals(nonFogColumns - DaySourceComparison.AMOUNT_COLUMN, wide.columns)
    }

    @Test
    fun `Now sorts wettest first and round-trips its stored sort`() {
        val rows = listOf(
            row(WeatherSource.NWS, 0).copy(headerRainPercent = 10),
            row(WeatherSource.OPEN_METEO, 1).copy(headerRainPercent = null),
            row(WeatherSource.SILURIAN, 2).copy(headerRainPercent = 60),
        )
        val sort = DaySourceComparison.Sort.DEFAULT.tapped(SortColumn.HEADER_RAIN)
        assertEquals(DaySourceComparison.Sort(SortColumn.HEADER_RAIN, true), sort)
        assertEquals(listOf(WeatherSource.SILURIAN, WeatherSource.NWS, WeatherSource.OPEN_METEO), DaySourceComparison.sort(rows, sort).map { it.source })
        assertEquals(sort, DaySourceComparison.Sort.decode("HEADER_RAIN:desc"))
        assertEquals("pre-existing saved sorts still decode", DaySourceComparison.Sort(SortColumn.AMOUNT, true), DaySourceComparison.Sort.decode("AMOUNT:desc"))
    }

    @Test
    fun `amount is the widget's 8am to 8pm hourly sum, not the row's midnight-to-midnight total`() {
        val hourly = (8..23).map { h ->
            HourlyForecast(
                tomorrow.atTime(h, 0).atZone(zone).toInstant().toEpochMilli(), 64f, "Rain", precipProbability = 30,
                precipAmountMm = 0.1f, source = WeatherSource.OPEN_METEO.id, fetchedAt = nowMs, locationLat = lat, locationLon = lon,
            )
        }
        val rows = build(
            listOf(WeatherSource.OPEN_METEO, WeatherSource.NWS),
            listOf(stored(WeatherSource.OPEN_METEO, 67f, amountMm = 2.5f), stored(WeatherSource.NWS, 66f, amountMm = 3.0f)),
            hourly = hourly,
        )
        val meteo = rows.first { it.source == WeatherSource.OPEN_METEO }
        val nws = rows.first { it.source == WeatherSource.NWS }
        println("DaySourceComparisonTest amount: meteo=${meteo.amountMm} nws=${nws.amountMm}")
        assertEquals(1.2f, meteo.amountMm!!, 1e-4f)
        assertNull("no stored hours cover 8am-8pm: blank, never the row total", nws.amountMm)
    }

    @Test
    fun `reorderedEnabledIds applies table order and preserves location-unavailable enabled sources`() {
        val enabled = listOf("NWS", "OPEN_METEO", "SILURIAN", "GOOGLE_WEATHER")
        val sortedAll = listOf(
            row(WeatherSource.GOOGLE_WEATHER, 3),
            row(WeatherSource.SILURIAN, 2),
            row(WeatherSource.NWS, 0),
            row(WeatherSource.OPEN_METEO, 1),
        )
        assertEquals(
            listOf("GOOGLE_WEATHER", "SILURIAN", "NWS", "OPEN_METEO"),
            DaySourceComparison.reorderedEnabledIds(enabled, sortedAll),
        )
        assertTrue(DaySourceComparison.canApplyOrder(enabled, sortedAll))

        // Abroad: NWS is enabled but not in the table; reordering must keep NWS rather than dropping it.
        val sortedAbroad = listOf(
            row(WeatherSource.SILURIAN, 1),
            row(WeatherSource.GOOGLE_WEATHER, 2),
            row(WeatherSource.OPEN_METEO, 0),
        )
        assertEquals(
            listOf("SILURIAN", "GOOGLE_WEATHER", "OPEN_METEO", "NWS"),
            DaySourceComparison.reorderedEnabledIds(enabled, sortedAbroad),
        )
        assertTrue(DaySourceComparison.canApplyOrder(enabled, sortedAbroad))
    }

    @Test
    fun `canApplyOrder is false when already in table order or only one row`() {
        val enabled = listOf("NWS", "OPEN_METEO", "SILURIAN")
        val matching = listOf(
            row(WeatherSource.NWS, 0),
            row(WeatherSource.OPEN_METEO, 1),
            row(WeatherSource.SILURIAN, 2),
        )
        assertFalse(DaySourceComparison.canApplyOrder(enabled, matching))
        assertFalse(DaySourceComparison.canApplyOrder(listOf("NWS"), listOf(row(WeatherSource.NWS, 0))))
        // Non-enabled source in sortedRows is ignored (never accidentally enabled).
        val withExtra = listOf(
            row(WeatherSource.TOMORROW_IO, 0),
            row(WeatherSource.NWS, 1),
            row(WeatherSource.OPEN_METEO, 2),
            row(WeatherSource.SILURIAN, 3),
        )
        assertEquals(enabled, DaySourceComparison.reorderedEnabledIds(enabled, withExtra))
        assertFalse(DaySourceComparison.canApplyOrder(enabled, withExtra))
    }

    @Test
    fun `Cloud column reads the configured cloudCoverHour instead of hardcoded noon`() = inTestZone {
        val hourly = listOf(
            HourlyForecast(
                today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(), 65f, "Clear",
                cloudCover = 10, source = WeatherSource.OPEN_METEO.id, fetchedAt = nowMs, locationLat = lat, locationLon = lon,
            ),
            HourlyForecast(
                today.atTime(15, 0).atZone(zone).toInstant().toEpochMilli(), 65f, "Cloudy",
                cloudCover = 85, source = WeatherSource.OPEN_METEO.id, fetchedAt = nowMs, locationLat = lat, locationLon = lon,
            ),
            HourlyForecast(
                today.atTime(22, 0).atZone(zone).toInstant().toEpochMilli(), 58f, "Partly Cloudy",
                cloudCover = 40, source = WeatherSource.OPEN_METEO.id, fetchedAt = nowMs, locationLat = lat, locationLon = lon,
            ),
        )
        fun cloudAt(h: Int) = DaySourceComparison.build(
            date = today, now = now, lat = lat, lon = lon,
            sources = listOf(WeatherSource.OPEN_METEO),
            stored = listOf(storedToday(WeatherSource.OPEN_METEO, 68f)),
            history = emptyList(), hourly = hourly,
            use24HourClock = false, zone = zone, cloudCoverHour = h,
        ).single().noonCloudPercent

        assertEquals(10, cloudAt(12))
        assertEquals(85, cloudAt(15))
        assertEquals(40, cloudAt(22))
    }

    @Test
    fun `today uses solar 5h-prior cutoffs for high and low immediately to match evolution graphs`() {
        fun at(d: LocalDate, h: Int, m: Int = 0) = d.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
        val row0750 = storedToday(WeatherSource.OPEN_WEATHER_MAP, 54.9f).let {
            val fa = at(today, 7, 50)
            it.copy(
                forecast = it.forecast.copy(lowTemp = 50.5f, fetchedAt = fa, lastConfirmedAt = fa),
                snapshot = it.snapshot.copy(lowTemp = 50.5f, fetchedAt = fa, lastConfirmedAt = fa),
            )
        }
        val row1448 = storedToday(WeatherSource.OPEN_WEATHER_MAP, 56.1f).let {
            val fa = at(today, 14, 48)
            it.copy(
                forecast = it.forecast.copy(lowTemp = 50.5f, fetchedAt = fa, lastConfirmedAt = fa),
                snapshot = it.snapshot.copy(lowTemp = 50.5f, fetchedAt = fa, lastConfirmedAt = fa),
            )
        }
        val rowYesterday = storedToday(WeatherSource.OPEN_WEATHER_MAP, 59.7f).let {
            val fa = at(today.minusDays(1), 19, 17)
            it.copy(
                forecast = it.forecast.copy(lowTemp = 48.0f, fetchedAt = fa, lastConfirmedAt = at(today.minusDays(1), 21, 24)),
                snapshot = it.snapshot.copy(lowTemp = 48.0f, fetchedAt = fa, lastConfirmedAt = at(today.minusDays(1), 21, 24)),
            )
        }

        val rows = DaySourceComparison.build(
            date = today,
            now = today.atTime(15, 4),
            lat = lat,
            lon = lon,
            sources = listOf(WeatherSource.OPEN_WEATHER_MAP),
            stored = listOf(rowYesterday, row0750, row1448),
            history = emptyList(),
            hourly = emptyList(),
            use24HourClock = false,
            zone = zone,
        )
        val owm = rows.single()
        assertEquals(54.9f, owm.high)
        assertEquals(48.0f, owm.low)
    }

    @Test
    fun `forecast comparison blocks post-cutoff updates when fresh prior exists and uses earliest pre-extreme fallback when stale or missing`() {
        fun at(d: LocalDate, h: Int, m: Int = 0) = d.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
        fun rowFor(date: LocalDate, source: WeatherSource, high: Float?, low: Float?, fetchedAt: Long) =
            stored(source, high, low = low, lastConfirmedAt = fetchedAt, fetchedAt = fetchedAt).let {
                it.copy(
                    forecast = it.forecast.copy(date = date.toString()),
                    snapshot = it.snapshot.copy(date = date.toString()),
                )
            }

        val hourMs = 3_600_000L
        val highCut = com.weatherwidget.shared.stats.AccuracyBreakdown.highCutoffMs(today, zone, lat, lon)
        val lowCut = com.weatherwidget.shared.stats.AccuracyBreakdown.lowCutoffMs(today, zone, lat, lon)
        val sunsetMs = com.weatherwidget.shared.stats.AccuracyBreakdown.highExtremeLimitMs(today, zone, lat, lon)
        val sunriseMs = com.weatherwidget.shared.stats.AccuracyBreakdown.lowExtremeLimitMs(today, zone, lat, lon)

        // Source A (TODAY): fresh priors (<= 8h before cutoffs) -> post-cutoff updates must be blocked.
        // Source B (TODAY): stale high prior (> 8h) + missing low prior -> earliest pre-extreme post-cutoff stands in, later ones blocked.
        // Source C (TODAY): only post-extreme hindcasts -> High and Low stay null ("—").
        val todayRows = DaySourceComparison.build(
            date = today,
            now = today.atTime(14, 20),
            lat = lat,
            lon = lon,
            sources = listOf(WeatherSource.TOMORROW_IO, WeatherSource.OPEN_METEO, WeatherSource.NWS),
            stored = listOf(
                rowFor(today, WeatherSource.TOMORROW_IO, 56.4f, 40.5f, lowCut - 3 * hourMs),
                rowFor(today, WeatherSource.TOMORROW_IO, 57.0f, 39.9f, highCut - 3 * hourMs),
                rowFor(today, WeatherSource.TOMORROW_IO, 61.0f, 38.0f, highCut + hourMs),
                rowFor(today, WeatherSource.OPEN_METEO, 55.0f, null, highCut - 10 * hourMs),
                rowFor(today, WeatherSource.OPEN_METEO, null, 41.2f, lowCut + hourMs),
                rowFor(today, WeatherSource.OPEN_METEO, null, 39.0f, lowCut + 3 * hourMs),
                rowFor(today, WeatherSource.OPEN_METEO, 58.5f, null, highCut + hourMs),
                rowFor(today, WeatherSource.OPEN_METEO, 62.0f, null, highCut + 3 * hourMs),
                rowFor(today, WeatherSource.NWS, 63.0f, 38.5f, sunsetMs + hourMs),
            ),
            history = emptyList(),
            hourly = emptyList(),
            use24HourClock = false,
            zone = zone,
        )
        val tmrw = todayRows.first { it.source == WeatherSource.TOMORROW_IO }
        assertEquals("fresh pre-cutoff high prior blocks post-cutoff update", 57.0f, tmrw.high)
        assertEquals("fresh pre-cutoff low prior blocks post-cutoff update", 40.5f, tmrw.low)
        val meteo = todayRows.first { it.source == WeatherSource.OPEN_METEO }
        assertEquals("stale high prior falls back to earliest pre-sunset fetch", 58.5f, meteo.high)
        assertEquals("missing low prior falls back to earliest pre-sunrise fetch", 41.2f, meteo.low)
        val nws = todayRows.first { it.source == WeatherSource.NWS }
        assertNull("post-sunset hindcast-only source must have null high", nws.high)
        assertNull("post-sunrise hindcast-only source must have null low", nws.low)
        assertTrue("sanity: sunrise before sunset", sunriseMs < sunsetMs)

        // Past day with raw forecasts still stored: same 8-hour missing-prior rule applies symmetrically.
        val yesterday = today.minusDays(1)
        val prevHighCut = com.weatherwidget.shared.stats.AccuracyBreakdown.highCutoffMs(yesterday, zone, lat, lon)
        val prevLowCut = com.weatherwidget.shared.stats.AccuracyBreakdown.lowCutoffMs(yesterday, zone, lat, lon)
        val pastHistory = listOf(
            DailyHistory(
                date = yesterday.toEpochDay() * 86_400_000L,
                source = WeatherSource.TOMORROW_IO.id,
                locationLat = lat,
                locationLon = lon,
                computedHighTemp = 57.0f,
                computedLowTemp = 41.0f,
                condition = "Clear",
                updatedAt = 1L,
                forecastHighTemp = 55.5f,
                forecastLowTemp = 40.8f,
                computedHighAt = at(yesterday, 15, 0),
                computedLowAt = at(yesterday, 6, 30),
            ),
        )
        val pastRows = DaySourceComparison.build(
            date = yesterday,
            now = today.atTime(14, 20),
            lat = lat,
            lon = lon,
            sources = listOf(WeatherSource.TOMORROW_IO),
            stored = listOf(
                rowFor(yesterday, WeatherSource.TOMORROW_IO, 56.4f, 40.5f, prevLowCut - 2 * hourMs),
                rowFor(yesterday, WeatherSource.TOMORROW_IO, 55.5f, 40.8f, prevHighCut + hourMs),
            ),
            history = pastHistory,
            hourly = emptyList(),
            use24HourClock = false,
            zone = zone,
        )
        // High prior (at prevLowCut - 2h) is > 8h before prevHighCut -> falls back to earliest pre-extreme (55.5f);
        // Low prior is 2h before prevLowCut (<= 8h, fresh) -> keeps 40.5f.
        assertEquals(55.5f, pastRows.single().high)
        assertEquals(40.5f, pastRows.single().low)
    }

    @Test
    fun `today running computedHighAt before 5pm does not prematurely drop a valid pre-9am forecast`() {
        fun at(d: LocalDate, h: Int, m: Int = 0) = d.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
        val row0700 = storedToday(WeatherSource.TOMORROW_IO, 56.4f).let {
            val fa = at(today, 7, 0)
            it.copy(
                forecast = it.forecast.copy(lowTemp = 40.8f, fetchedAt = fa, lastConfirmedAt = fa),
                snapshot = it.snapshot.copy(lowTemp = 40.8f, fetchedAt = fa, lastConfirmedAt = fa),
            )
        }
        // At 08:30 AM, actual.computedHighAt is only the running morning high so far (06:00 AM).
        val runningActual = DailyHistory(
            date = today.toEpochDay() * 86_400_000L,
            source = WeatherSource.TOMORROW_IO.id,
            locationLat = lat,
            locationLon = lon,
            computedHighTemp = 45.0f,
            computedLowTemp = 38.0f,
            condition = "Clear",
            updatedAt = at(today, 8, 25),
            computedHighAt = at(today, 6, 0),
            computedLowAt = at(today, 5, 30),
        )
        val rows = DaySourceComparison.build(
            date = today,
            now = today.atTime(8, 30),
            lat = lat,
            lon = lon,
            sources = listOf(WeatherSource.TOMORROW_IO),
            stored = listOf(row0700),
            history = listOf(runningActual),
            hourly = emptyList(),
            use24HourClock = false,
            zone = zone,
        )
        assertEquals("07:00 pre-9am high must survive running morning computedHighAt", 56.4f, rows.single().high)
    }

    @Test
    fun `conditional Fog column appears only when a source has dense fog and sorts densest first`() {
        val headers = listOf("Source", "High", "Low", "Now", "Day", "Total", "Peak", "Night", "Total", "Cloud", "Fog", "T−Td", "Age")
        val measure: (String, Boolean) -> Float = { text, _ -> text.length * 7f }
        val nonDenseRows = listOf(
            DaySourceComparison.Row(WeatherSource.NWS, 60f, 44f, 0, 0, null, null, null, 40, 1000L, sourceOrder = 0),
            DaySourceComparison.Row(WeatherSource.OPEN_METEO, 59f, 45f, 0, 0, null, null, null, 50, 1000L, sourceOrder = 1),
        )
        val nonDenseCells = nonDenseRows.map { DaySourceComparison.cells(it, 2000L, useCelsius = false) }
        val nonDenseLayout = DaySourceComparison.layout(460f, 5f, headers, nonDenseCells, measure)
        assertFalse("Fog column hidden when no source has dense fog", nonDenseLayout.showFog)
        assertFalse(DaySourceComparison.FOG_COLUMN in nonDenseLayout.columns)

        val denseRows = listOf(
            DaySourceComparison.Row(
                WeatherSource.NWS, 60f, 44f, 0, 0, null, null, null, 40, 1000L, sourceOrder = 0,
            ),
            DaySourceComparison.Row(
                WeatherSource.TOMORROW_IO, 59f, 45f, 0, 0, null, null, null, 80, 1000L, sourceOrder = 1,
                denseFog = com.weatherwidget.shared.fog.MorningFog(com.weatherwidget.shared.fog.FogLevel.DENSE, 52.5f, 0.10f),
                denseFogLabel = "150m →11a",
            ),
            DaySourceComparison.Row(
                WeatherSource.OPEN_METEO, 59f, 45f, 0, 0, null, null, null, 95, 1000L, sourceOrder = 2,
                denseFog = com.weatherwidget.shared.fog.MorningFog(com.weatherwidget.shared.fog.FogLevel.DENSE, 52.4f, 0.0621f),
                denseFogLabel = "100m →11a",
            ),
        )
        val denseCells = denseRows.map { DaySourceComparison.cells(it, 2000L, useCelsius = false) }
        val denseLayout = DaySourceComparison.layout(460f, 5f, headers, denseCells, measure)
        assertTrue("Fog column shown when any source has dense fog", denseLayout.showFog)
        assertTrue(DaySourceComparison.FOG_COLUMN in denseLayout.columns)

        // Sorting by FOG puts densest visibility first (Open-Meteo 0.0621 < Tomorrow.io 0.10) and blank NWS last.
        val sorted = DaySourceComparison.sort(denseRows, DaySourceComparison.Sort(DaySourceComparison.SortColumn.FOG, descending = false))
        assertEquals(listOf(WeatherSource.OPEN_METEO, WeatherSource.TOMORROW_IO, WeatherSource.NWS), sorted.map { it.source })
    }

    // ---- Dynamic Night Total column (plans/261224-all-sources-night-rain-amount-column.md) ----

    @Test
    fun `nightAmountMm sums preceding 8pm to 8am hourly amounts separately from daytime 8am to 8pm`() {
        // Preceding night ((tomorrow - 1) 20:00 .. tomorrow 07:00): 12 hours * 0.5 mm = 6.0 mm.
        // Daytime (tomorrow 08:00 .. 19:00): 12 hours * 0.25 mm = 3.0 mm.
        // NWS: all 0.0 mm over the night -> nightAmountMm = 0f, formatted cell is blank.
        val meteoNight = (0 until 12).map { offset ->
            HourlyForecast(
                tomorrow.minusDays(1).atTime(20, 0).plusHours(offset.toLong()).atZone(zone).toInstant().toEpochMilli(),
                50f, "Rain", precipProbability = 80, precipAmountMm = 0.5f,
                source = WeatherSource.OPEN_METEO.id, fetchedAt = nowMs, locationLat = lat, locationLon = lon,
            )
        }
        val meteoDay = (8 until 20).map { h ->
            HourlyForecast(
                tomorrow.atTime(h, 0).atZone(zone).toInstant().toEpochMilli(),
                62f, "Rain", precipProbability = 60, precipAmountMm = 0.25f,
                source = WeatherSource.OPEN_METEO.id, fetchedAt = nowMs, locationLat = lat, locationLon = lon,
            )
        }
        val nwsNight = (0 until 12).map { offset ->
            HourlyForecast(
                tomorrow.minusDays(1).atTime(20, 0).plusHours(offset.toLong()).atZone(zone).toInstant().toEpochMilli(),
                50f, "Clear", precipProbability = 0, precipAmountMm = 0f,
                source = WeatherSource.NWS.id, fetchedAt = nowMs, locationLat = lat, locationLon = lon,
            )
        }
        val rows = build(
            listOf(WeatherSource.OPEN_METEO, WeatherSource.NWS, WeatherSource.SILURIAN),
            listOf(
                stored(WeatherSource.OPEN_METEO, 66f),
                stored(WeatherSource.NWS, 65f),
                stored(WeatherSource.SILURIAN, 64f),
            ),
            hourly = meteoNight + meteoDay + nwsNight,
        )
        val meteo = rows.first { it.source == WeatherSource.OPEN_METEO }
        val nws = rows.first { it.source == WeatherSource.NWS }
        val silur = rows.first { it.source == WeatherSource.SILURIAN }
        assertEquals(3.0f, meteo.amountMm!!, 1e-4f)
        assertEquals(6.0f, meteo.nightAmountMm!!, 1e-4f)
        assertEquals(0f, nws.nightAmountMm!!, 1e-4f)
        assertNull(silur.nightAmountMm)

        assertTrue(DaySourceComparison.cells(meteo, nowMs, useCelsius = false).nightAmount.isNotEmpty())
        assertEquals("zero night amount formats blank", "", DaySourceComparison.cells(nws, nowMs, useCelsius = false).nightAmount)
        assertEquals("null night amount formats blank", "", DaySourceComparison.cells(silur, nowMs, useCelsius = false).nightAmount)
    }

    @Test
    fun `layout omits Night Total when all rows are zero or null even at wide width`() {
        val rows = listOf(
            row(WeatherSource.NWS, 0, high = 64f, low = 48f).copy(nightAmountMm = 0f),
            row(WeatherSource.OPEN_METEO, 1, high = 65f, low = 49f).copy(nightAmountMm = null),
        )
        val cells = rows.map { DaySourceComparison.cells(it, nowMs, useCelsius = false) }
        val wide = DaySourceComparison.layout(1000f, 6f, layoutHeaders, cells, fakeMeasure)
        assertFalse(wide.showNightAmount)
        assertFalse(DaySourceComparison.NIGHT_AMOUNT_COLUMN in wide.columns)
    }

    @Test
    fun `layout steps down Night Total dynamically with both Day Total and Night Total`() {
        val cells = layoutCells(amount = ".25in", nightAmount = ".40in")
        val bothCols = SortColumn.entries.indices.toList() - DaySourceComparison.FOG_COLUMN - DaySourceComparison.HEADER_RAIN_COLUMN - DaySourceComparison.DEW_SPREAD_COLUMN
        val bothAll = contentSum(DaySourceComparison.Layout(DaySourceComparison.FitStep.ALL, bothCols, emptyList(), showNightAmount = true), cells)
        val bothWhole = contentSum(DaySourceComparison.Layout(DaySourceComparison.FitStep.WHOLE_LOWS, bothCols, emptyList(), showNightAmount = true), cells)
        val dayOnlyCols = bothCols - DaySourceComparison.NIGHT_AMOUNT_COLUMN
        val dayOnlyAll = contentSum(DaySourceComparison.Layout(DaySourceComparison.FitStep.ALL, dayOnlyCols, emptyList()), cells)
        val gapsBoth = bothCols.size - 1
        val gapsDayOnly = dayOnlyCols.size - 1

        // 1. Wide: both Day Total and Night Total shown with decimal lows; Rain group spans Day..Night Total.
        val wide = DaySourceComparison.layout(bothAll + gapsBoth * 6f, 6f, layoutHeaders, cells, fakeMeasure)
        assertTrue(wide.showAmount)
        assertTrue(wide.showNightAmount)
        assertEquals(DaySourceComparison.FitStep.ALL, wide.step)
        assertEquals(bothCols, wide.columns)
        assertEquals("Rain spans Day..Night Total", 3..7, wide.rainGroupSpan())

        // 2. Slightly narrower: rounds Low to whole degrees to keep both totals.
        val whole = DaySourceComparison.layout(bothAll + gapsBoth * 6f - 1f, 6f, layoutHeaders, cells, fakeMeasure)
        assertTrue(whole.showAmount)
        assertTrue(whole.showNightAmount)
        assertEquals(DaySourceComparison.FitStep.WHOLE_LOWS, whole.step)
        assertEquals("48°", whole.values(cells[0])[2])

        // 3. Too narrow for both totals even with whole lows: Night Total drops, Day Total stays, decimal lows return.
        val dropNight = DaySourceComparison.layout(bothWhole + gapsBoth * 6f - 1f, 6f, layoutHeaders, cells, fakeMeasure)
        assertTrue(dropNight.showAmount)
        assertFalse(dropNight.showNightAmount)
        assertEquals(DaySourceComparison.FitStep.ALL, dropNight.step)
        assertFalse(DaySourceComparison.NIGHT_AMOUNT_COLUMN in dropNight.columns)
        assertEquals("48.2°", dropNight.values(cells[0])[2])
        assertEquals("Rain retracts to Day..Night", 3..6, dropNight.rainGroupSpan())

        // 4. Even narrower: Day Total rounds lows then drops too; tiny width never includes Night Total.
        val tiny = DaySourceComparison.layout(100f, 6f, layoutHeaders, cells, fakeMeasure)
        assertFalse(tiny.showNightAmount)
        assertFalse(tiny.showAmount)
        assertTrue(dayOnlyAll < bothAll)
        assertTrue(gapsDayOnly < gapsBoth)
    }

    @Test
    fun `layout with dry day and wet night shows Night Total when room allows and drops it when narrow`() {
        val cells = layoutCells(amount = "", nightAmount = ".40in")
        val nightOnlyCols = SortColumn.entries.indices.toList() - DaySourceComparison.FOG_COLUMN - DaySourceComparison.HEADER_RAIN_COLUMN - DaySourceComparison.AMOUNT_COLUMN - DaySourceComparison.DEW_SPREAD_COLUMN
        val nightAll = contentSum(DaySourceComparison.Layout(DaySourceComparison.FitStep.NO_AMOUNT, nightOnlyCols, emptyList(), showNightAmount = true), cells)
        val nightWhole = contentSum(DaySourceComparison.Layout(DaySourceComparison.FitStep.NO_AMOUNT_WHOLE_LOWS, nightOnlyCols, emptyList(), showNightAmount = true), cells)
        val gaps = nightOnlyCols.size - 1

        // Wide enough for Night Total + decimal lows.
        val wide = DaySourceComparison.layout(nightAll + gaps * 6f, 6f, layoutHeaders, cells, fakeMeasure)
        assertFalse(wide.showAmount)
        assertTrue(wide.showNightAmount)
        assertEquals(DaySourceComparison.FitStep.NO_AMOUNT, wide.step)
        assertTrue(DaySourceComparison.NIGHT_AMOUNT_COLUMN in wide.columns)
        assertEquals("48.2°", wide.values(cells[0])[2])
        assertEquals("Rain spans Day..Night Total", 3..6, wide.rainGroupSpan())

        // Slightly tighter: rounds Low to whole degrees to keep Night Total.
        val whole = DaySourceComparison.layout(nightAll + gaps * 6f - 1f, 6f, layoutHeaders, cells, fakeMeasure)
        assertTrue(whole.showNightAmount)
        assertEquals(DaySourceComparison.FitStep.NO_AMOUNT_WHOLE_LOWS, whole.step)
        assertEquals("48°", whole.values(cells[0])[2])

        // Too narrow even with whole lows: Night Total drops and decimal lows return.
        val dropped = DaySourceComparison.layout(nightWhole + gaps * 6f - 1f, 6f, layoutHeaders, cells, fakeMeasure)
        assertFalse(dropped.showNightAmount)
        assertEquals(DaySourceComparison.FitStep.NO_AMOUNT, dropped.step)
        assertFalse(DaySourceComparison.NIGHT_AMOUNT_COLUMN in dropped.columns)
        assertEquals("48.2°", dropped.values(cells[0])[2])
        assertEquals("Rain retracts to Day..Night", 3..5, dropped.rainGroupSpan())
    }

    @Test
    fun `Night Total sorts wettest first with zero and null last and round-trips its stored sort`() {
        val rows = listOf(
            row(WeatherSource.NWS, 0).copy(nightAmountMm = 0f),
            row(WeatherSource.OPEN_METEO, 1).copy(nightAmountMm = 12.5f),
            row(WeatherSource.GOOGLE_WEATHER, 2).copy(nightAmountMm = 3.2f),
            row(WeatherSource.SILURIAN, 3).copy(nightAmountMm = null),
        )
        val firstTap = DaySourceComparison.Sort.DEFAULT.tapped(SortColumn.NIGHT_AMOUNT)
        assertEquals(DaySourceComparison.Sort(SortColumn.NIGHT_AMOUNT, descending = true), firstTap)
        assertEquals(
            listOf(WeatherSource.OPEN_METEO, WeatherSource.GOOGLE_WEATHER, WeatherSource.NWS, WeatherSource.SILURIAN),
            DaySourceComparison.sort(rows, firstTap).map { it.source },
        )
        val secondTap = firstTap.tapped(SortColumn.NIGHT_AMOUNT)
        assertEquals(
            listOf(WeatherSource.GOOGLE_WEATHER, WeatherSource.OPEN_METEO, WeatherSource.NWS, WeatherSource.SILURIAN),
            DaySourceComparison.sort(rows, secondTap).map { it.source },
        )
        assertEquals(firstTap, DaySourceComparison.Sort.decode("NIGHT_AMOUNT:desc"))
        assertEquals(secondTap, DaySourceComparison.Sort.decode("NIGHT_AMOUNT:asc"))
    }

    @Test
    fun `Today-only T-Td spread interpolates at now, tints saturated and frost, sorts smallest first, and drops before Now`() {
        val now = LocalDateTime.of(2026, 12, 27, 4, 30)
        val zone = ZoneId.of("America/Los_Angeles")
        val h4 = LocalDateTime.of(2026, 12, 27, 4, 0).atZone(zone).toInstant().toEpochMilli()
        val h5 = LocalDateTime.of(2026, 12, 27, 5, 0).atZone(zone).toInstant().toEpochMilli()
        val hourly = listOf(
            HourlyForecast(h4, 48f, "Fog", source = "NWS", dewPointF = 48f, locationLat = 37.417, locationLon = -122.089),
            HourlyForecast(h5, 48f, "Fog", source = "NWS", dewPointF = 47f, locationLat = 37.417, locationLon = -122.089),
            HourlyForecast(h4, 33f, "Fog", source = "OPEN_METEO", dewPointF = 32f, locationLat = 37.417, locationLon = -122.089),
            HourlyForecast(h5, 33f, "Fog", source = "OPEN_METEO", dewPointF = 32f, locationLat = 37.417, locationLon = -122.089),
            HourlyForecast(h4, 60f, "Clear", source = "GOOGLE_WEATHER", dewPointF = 46f, locationLat = 37.417, locationLon = -122.089),
            HourlyForecast(h5, 60f, "Clear", source = "GOOGLE_WEATHER", dewPointF = 46f, locationLat = 37.417, locationLon = -122.089),
            HourlyForecast(h4, 50f, "Cloudy", source = "SILURIAN", dewPointF = null, locationLat = 37.417, locationLon = -122.089),
        )

        // 1. Interpolation at 04:30 (halfway between 04:00 spread 0° and 05:00 spread 1° -> 0.5°F)
        val nwsDew = DaySourceComparison.currentDewSpread(hourly, "NWS", now, zone)
        assertEquals(48f, nwsDew!!.first, 0.01f)
        assertEquals(0.5f, nwsDew.second, 0.01f)
        assertEquals(null, DaySourceComparison.currentDewSpread(hourly, "SILURIAN", now, zone))

        // 2. Formatting and tinting: saturated -> teal, frost -> icy blue, dry -> default (null)
        val rows = listOf(
            row(WeatherSource.GOOGLE_WEATHER, 0).copy(currentTempF = 60f, currentDewSpreadF = 14f),
            row(WeatherSource.NWS, 1).copy(currentTempF = 48f, currentDewSpreadF = 0.5f),
            row(WeatherSource.OPEN_METEO, 2).copy(currentTempF = 33f, currentDewSpreadF = 1.0f),
            row(WeatherSource.SILURIAN, 3).copy(currentTempF = null, currentDewSpreadF = null),
        )
        val nowMs = now.atZone(zone).toInstant().toEpochMilli()
        val cellsBySource = rows.associate { it.source to DaySourceComparison.cells(it, nowMs, useCelsius = false) }
        assertEquals("0.5°", cellsBySource.getValue(WeatherSource.NWS).dewSpread)
        assertEquals(DewPointSeries.LINE_ARGB, cellsBySource.getValue(WeatherSource.NWS).dewSpreadColorArgb)
        assertEquals("1.0°", cellsBySource.getValue(WeatherSource.OPEN_METEO).dewSpread)
        assertEquals(DewPointSeries.FROST_HALO_ARGB, cellsBySource.getValue(WeatherSource.OPEN_METEO).dewSpreadColorArgb)
        assertEquals("14°", cellsBySource.getValue(WeatherSource.GOOGLE_WEATHER).dewSpread)
        assertEquals(null, cellsBySource.getValue(WeatherSource.GOOGLE_WEATHER).dewSpreadColorArgb)
        assertEquals("", cellsBySource.getValue(WeatherSource.SILURIAN).dewSpread)

        // 3. First tap sorts smallest (most saturated) spread first, blanks (Silurian) last.
        val firstTap = DaySourceComparison.Sort.DEFAULT.tapped(SortColumn.DEW_SPREAD)
        assertEquals(DaySourceComparison.Sort(SortColumn.DEW_SPREAD, descending = false), firstTap)
        assertEquals(
            listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.GOOGLE_WEATHER, WeatherSource.SILURIAN),
            DaySourceComparison.sort(rows, firstTap).map { it.source },
        )

        // 4. Layout shows T−Td alongside Now when wide, and drops T−Td before Now when tightened.
        val cellsWithBoth = layoutCells(amount = "").map { it.copy(headerRain = "20%", dewSpread = "0.5°") }
        val wide = DaySourceComparison.layout(900f, 6f, layoutHeaders, cellsWithBoth, fakeMeasure)
        assertTrue(wide.showHeaderRain)
        assertTrue(wide.showDewSpread)
        assertTrue(DaySourceComparison.DEW_SPREAD_COLUMN in wide.columns)
        assertTrue(SortColumn.DEW_SPREAD in DaySourceComparison.legendColumns(showAmount = false, showHeaderRain = true, showDewSpread = true))

        // Width just too tight for Now + T−Td at plentyGap (12) -> drops T−Td while keeping Now.
        val nowOnlyCols = SortColumn.entries.indices.toList() - DaySourceComparison.FOG_COLUMN -
            DaySourceComparison.NIGHT_AMOUNT_COLUMN - DaySourceComparison.AMOUNT_COLUMN - DaySourceComparison.DEW_SPREAD_COLUMN
        val nowOnlyContent = contentSum(DaySourceComparison.Layout(DaySourceComparison.FitStep.NO_AMOUNT, nowOnlyCols, emptyList(), showHeaderRain = true), cellsWithBoth)
        val midWidth = nowOnlyContent + (nowOnlyCols.size - 1) * 12f + 1f
        val mid = DaySourceComparison.layout(midWidth, 6f, layoutHeaders, cellsWithBoth, fakeMeasure)
        assertTrue(mid.showHeaderRain)
        assertFalse(mid.showDewSpread)
        assertFalse(DaySourceComparison.DEW_SPREAD_COLUMN in mid.columns)
    }

    @Test
    fun `resolveObservedDewSpread ranks nearest fresh official station ahead of provider analysis and formats display`() {
        val now = LocalDateTime.of(2026, 12, 27, 11, 55)
        val zone = ZoneId.of("America/Los_Angeles")
        val nowMs = now.atZone(zone).toInstant().toEpochMilli()
        val min = 60_000L

        fun obs(
            stationId: String,
            api: String,
            ageMin: Long,
            tempF: Float,
            dewF: Float?,
            distanceKm: Float,
            stationType: com.weatherwidget.data.model.StationType = com.weatherwidget.data.model.StationType.OFFICIAL,
            qcFailed: Boolean = false,
            rawMetar: String? = null,
        ) = com.weatherwidget.data.model.ObservationReading(
            stationId = stationId,
            stationName = stationId,
            timestamp = nowMs - ageMin * min,
            temperature = tempF,
            condition = "Overcast",
            locationLat = 37.417,
            locationLon = -122.089,
            distanceKm = distanceKm,
            stationType = stationType,
            api = api,
            qcFailed = qcFailed,
            rawMetar = rawMetar,
            dewPointF = dewF,
        )

        // Real 2026-12-27 Fold 7 mix: OPEN_METEO_MAIN has distanceKm=0 and OFFICIAL stationType,
        // AW020 PWS is closer (2.2 km), KPAO is newer (8m ago) but farther (6.1 km), KNUQ has two
        // rows with slight distanceKm jitter (older 40m ago @ 3.80 km, newer 20m ago @ 3.82 km).
        val pool = listOf(
            obs("OPEN_METEO_MAIN", "OPEN_METEO", ageMin = 10, tempF = 52.1f, dewF = 50.5f, distanceKm = 0f),
            obs("TOMORROW_IO_5M_HISTORY", "TOMORROW_IO", ageMin = 5, tempF = 50.6f, dewF = 49.3f, distanceKm = 0f),
            obs("AW020", "NWS", ageMin = 60, tempF = 49.0f, dewF = 47.6f, distanceKm = 2.2f, stationType = com.weatherwidget.data.model.StationType.PERSONAL),
            obs("KNUQ", "NWS", ageMin = 40, tempF = 49.0f, dewF = 48.0f, distanceKm = 3.80f),
            obs("KNUQ", "NWS", ageMin = 20, tempF = 50.0f, dewF = 50.0f, distanceKm = 3.82f),
            obs("KPAO", "NWS", ageMin = 8, tempF = 51.8f, dewF = 51.8f, distanceKm = 6.1f),
            obs("NWS_BLEND", "NWS", ageMin = 1, tempF = 50.4f, dewF = 50.4f, distanceKm = 0f),
            obs("KXXX", "NWS", ageMin = 5, tempF = 50.0f, dewF = 45.0f, distanceKm = 1.0f, qcFailed = true),
        )
        val picked = DaySourceComparison.resolveObservedDewSpread(pool, nowMs)!!
        assertEquals("KNUQ", picked.stationLabel)
        assertEquals(50.0f, picked.tempF, 0.01f)
        assertEquals(50.0f, picked.dewPointF, 0.01f)
        assertEquals(0.0f, picked.spreadF, 0.01f)
        assertEquals(nowMs - 20 * min, picked.timestampMs)

        // Formatting: saturated -> teal, frost -> icy blue, dry -> default (null); °C supported.
        val dispF = DaySourceComparison.formatObservedDewSpread(picked, useCelsius = false)
        assertEquals("0.0°", dispF.spreadText)
        assertEquals("KNUQ 50°/50°", dispF.detailText)
        assertEquals(DewPointSeries.LINE_ARGB, dispF.accentColorArgb)

        val dispC = DaySourceComparison.formatObservedDewSpread(picked, useCelsius = true)
        assertEquals("0.0°", dispC.spreadText)
        assertEquals("KNUQ 10°/10°", dispC.detailText)

        val frostObs = DaySourceComparison.ObservedDewSpread(tempF = 32f, dewPointF = 31f, stationLabel = "KPAO", timestampMs = nowMs)
        assertEquals(DewPointSeries.FROST_HALO_ARGB, DaySourceComparison.formatObservedDewSpread(frostObs, useCelsius = false).accentColorArgb)

        val dryObs = DaySourceComparison.ObservedDewSpread(tempF = 72f, dewPointF = 50f, stationLabel = "KNUQ", timestampMs = nowMs)
        val dispDry = DaySourceComparison.formatObservedDewSpread(dryObs, useCelsius = false)
        assertEquals("22°", dispDry.spreadText)
        assertEquals(null, dispDry.accentColorArgb)

        // Visibility rule: shown whenever column is visible, or on narrow screens when saturated.
        assertTrue(DaySourceComparison.shouldShowObservedDewSpread(dryObs, showDewSpread = true))
        assertFalse(DaySourceComparison.shouldShowObservedDewSpread(dryObs, showDewSpread = false))
        assertTrue(DaySourceComparison.shouldShowObservedDewSpread(picked, showDewSpread = false))
        assertFalse(DaySourceComparison.shouldShowObservedDewSpread(null, showDewSpread = true))

        // Stale official station (> 2 h) falls back to fresh PWS; rawMetar fallback works; provider-native drops synthetic stationId.
        val pwsFallback = DaySourceComparison.resolveObservedDewSpread(
            listOf(
                obs("KNUQ", "NWS", ageMin = 150, tempF = 50f, dewF = 50f, distanceKm = 3.8f),
                obs("AW020", "NWS", ageMin = 30, tempF = 49f, dewF = 47.6f, distanceKm = 2.2f, stationType = com.weatherwidget.data.model.StationType.PERSONAL),
            ),
            nowMs,
        )!!
        assertEquals("AW020", pwsFallback.stationLabel)

        val metarFallback = DaySourceComparison.resolveObservedDewSpread(
            listOf(obs("KNUQ", "METAR", ageMin = 15, tempF = 50f, dewF = null, distanceKm = 3.8f, rawMetar = "KNUQ 271935Z AUTO 00000KT 7SM OVC005 10/10 A3025")),
            nowMs,
        )!!
        assertEquals("KNUQ", metarFallback.stationLabel)
        assertEquals(0.0f, metarFallback.spreadF, 0.05f)

        val providerFallback = DaySourceComparison.resolveObservedDewSpread(
            listOf(obs("OPEN_METEO_MAIN", "OPEN_METEO", ageMin = 10, tempF = 52.1f, dewF = 50.5f, distanceKm = 0f)),
            nowMs,
        )!!
        assertEquals(null, providerFallback.stationLabel)
        assertEquals("52°/51°", DaySourceComparison.formatObservedDewSpread(providerFallback, useCelsius = false).detailText)
    }

    @Test
    fun `day rain sort breaks ties by day amount and night rain sort breaks ties by night amount`() {
        // Five sources all at 100% day rain: positive amounts order by amount in sort direction,
        // zero/null amounts sort last within the tie group (falling back to sourceOrder).
        val dayTied = listOf(
            row(WeatherSource.NWS, 0, day = 100, amount = 5.0f),
            row(WeatherSource.OPEN_METEO, 1, day = 100, amount = 12.0f),
            row(WeatherSource.SILURIAN, 2, day = 100, amount = null),
            row(WeatherSource.TOMORROW_IO, 3, day = 100, amount = 0f),
            row(WeatherSource.GOOGLE_WEATHER, 4, day = 100, amount = 5.0f),
            row(WeatherSource.WEATHER_API, 5, day = 80, amount = 30.0f),
        )
        assertEquals(
            listOf(
                WeatherSource.OPEN_METEO, // 100%, 12 mm
                WeatherSource.NWS, // 100%, 5 mm (order 0)
                WeatherSource.GOOGLE_WEATHER, // 100%, 5 mm (order 4)
                WeatherSource.SILURIAN, // 100%, null (order 2)
                WeatherSource.TOMORROW_IO, // 100%, 0 mm (order 3)
                WeatherSource.WEATHER_API, // 80%
            ),
            DaySourceComparison.sort(dayTied.shuffled(java.util.Random(3)), DaySourceComparison.Sort(SortColumn.DAY_RAIN, true)).map { it.source },
        )
        assertEquals(
            listOf(
                WeatherSource.WEATHER_API, // 80%
                WeatherSource.NWS, // 100%, 5 mm (order 0)
                WeatherSource.GOOGLE_WEATHER, // 100%, 5 mm (order 4)
                WeatherSource.OPEN_METEO, // 100%, 12 mm
                WeatherSource.SILURIAN, // 100%, null (order 2)
                WeatherSource.TOMORROW_IO, // 100%, 0 mm (order 3)
            ),
            DaySourceComparison.sort(dayTied.shuffled(java.util.Random(3)), DaySourceComparison.Sort(SortColumn.DAY_RAIN, false)).map { it.source },
        )

        // Same for Night rain -> Night amount.
        val nightTied = listOf(
            row(WeatherSource.NWS, 0, night = 90).copy(nightAmountMm = 3.0f),
            row(WeatherSource.OPEN_METEO, 1, night = 90).copy(nightAmountMm = 15.0f),
            row(WeatherSource.SILURIAN, 2, night = 90).copy(nightAmountMm = null),
            row(WeatherSource.TOMORROW_IO, 3, night = 90).copy(nightAmountMm = 0f),
            row(WeatherSource.GOOGLE_WEATHER, 4, night = 90).copy(nightAmountMm = 3.0f),
            row(WeatherSource.WEATHER_API, 5, night = 40).copy(nightAmountMm = 25.0f),
        )
        assertEquals(
            listOf(
                WeatherSource.OPEN_METEO,
                WeatherSource.NWS,
                WeatherSource.GOOGLE_WEATHER,
                WeatherSource.SILURIAN,
                WeatherSource.TOMORROW_IO,
                WeatherSource.WEATHER_API,
            ),
            DaySourceComparison.sort(nightTied.shuffled(java.util.Random(5)), DaySourceComparison.Sort(SortColumn.NIGHT_RAIN, true)).map { it.source },
        )
        assertEquals(
            listOf(
                WeatherSource.WEATHER_API,
                WeatherSource.NWS,
                WeatherSource.GOOGLE_WEATHER,
                WeatherSource.OPEN_METEO,
                WeatherSource.SILURIAN,
                WeatherSource.TOMORROW_IO,
            ),
            DaySourceComparison.sort(nightTied.shuffled(java.util.Random(5)), DaySourceComparison.Sort(SortColumn.NIGHT_RAIN, false)).map { it.source },
        )
    }
}
