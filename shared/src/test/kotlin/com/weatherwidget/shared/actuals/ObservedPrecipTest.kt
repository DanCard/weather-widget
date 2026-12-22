package com.weatherwidget.shared.actuals

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.PrecipTrace
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Stations are combined per hour (nearest known gauge), never added
 * (plans/261021-observed-rain-combine-stations-not-sum.md). Each multi-station case fails on the
 * old summing code.
 */
@Category(ShortDuration::class)
class ObservedPrecipTest {

    private val zone = ZoneId.of("America/Los_Angeles")
    private val date = LocalDate.of(2026, 10, 21)
    private val p0012Mm = 0.12f * 25.4f

    private fun at(hour: Int, minute: Int, day: LocalDate = date): Long =
        LocalDateTime.of(day, java.time.LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private fun row(
        station: String,
        distanceKm: Float,
        timestamp: Long,
        raw: String? = null,
        precipMm: Float? = null,
        api: WeatherSource = WeatherSource.NWS,
    ) = ObservationReading(
        stationId = station,
        stationName = station,
        timestamp = timestamp,
        temperature = 60f,
        condition = "",
        locationLat = 37.42,
        locationLon = -122.08,
        distanceKm = distanceKm,
        api = api.id,
        precipAmountMm = precipMm,
        isMetar = raw != null,
        rawMetar = raw,
    )

    /** A routine AO2 report at [minute] past each hour in [hours]; wet hours carry `P0012`. */
    private fun ao2Station(
        id: String,
        distanceKm: Float,
        minute: Int,
        hours: IntRange,
        wetHours: Set<Int> = emptySet(),
    ) = hours.map { h ->
        val wet = h in wetHours
        val p = if (wet) " P0012" else ""
        row(
            id, distanceKm, at(h, minute),
            raw = "$id 21${"%02d".format(h)}${"%02d".format(minute)}Z AUTO 00000KT 10SM OVC020 15/12 A2990 RMK AO2$p",
            precipMm = if (wet) p0012Mm else null,
        )
    }

    private fun hour(h: Int) = LocalDateTime.of(date, java.time.LocalTime.of(h, 0))

    @Test
    fun `three stations catching the same shower are one shower, not three`() {
        val rows = ao2Station("KNUQ", 3.8f, 55, 10..16, wetHours = setOf(14)) +
            ao2Station("KPAO", 6.1f, 47, 10..16, wetHours = setOf(14)) +
            ao2Station("KSJC", 15.9f, 53, 10..16, wetHours = setOf(14))
        val totals = ObservedPrecip.daily(rows, date, zone)
        assertEquals(p0012Mm, totals.total!!, 0.001f) // the old code: 9.14 mm
        assertEquals(p0012Mm, totals.day!!, 0.001f)
    }

    @Test
    fun `a dry nearest gauge outranks a wet one farther away`() {
        val rows = ao2Station("KNUQ", 3.8f, 55, 12..13) +
            ao2Station("KSJC", 15.9f, 53, 12..13, wetHours = setOf(12))
        val byHour = ObservedPrecip.byHour(rows, zone)
        assertEquals(0f, byHour[hour(12)]!!, 0f)
        assertEquals(0f, ObservedPrecip.daily(rows, date, zone).total!!, 0f)
    }

    @Test
    fun `a station without a rain gauge says nothing, so the next station decides`() {
        // KPAO is a manual station: no AO2, and no P group means "not reported", not dry.
        val kpao = listOf(10, 11, 12).map { h -> row("KPAO", 6.1f, at(h, 47), raw = "KPAO 21${h}47Z 33006KT 10SM BKN100 18/13 A2986") }
        val rows = kpao + ao2Station("KSJC", 15.9f, 53, 10..12, wetHours = setOf(12))
        assertEquals(p0012Mm, ObservedPrecip.byHour(rows, zone)[hour(12)]!!, 0.001f)
    }

    @Test
    fun `a gauge reported out of service is unknown, not dry`() {
        val rows = listOf(10, 11, 12).map { h ->
            row("KNUQ", 3.8f, at(h, 55), raw = "KNUQ 21${h}55Z AUTO 00000KT 9SM CLR 17/11 A2987 RMK AO2 PNO")
        }
        assertNull(ObservedPrecip.daily(rows, date, zone).total)
    }

    @Test
    fun `no station knew anything means null, every station dry means zero`() {
        val unknown = listOf(row("KNUQ", 3.8f, at(12, 0))) // a 5-minute ASOS row: no report, no amount
        assertNull(ObservedPrecip.daily(unknown, date, zone).total)
        val dry = ao2Station("KNUQ", 3.8f, 55, 0..23)
        val totals = ObservedPrecip.daily(dry, date, zone)
        assertEquals(0f, totals.total!!, 0f)
        assertEquals(0f, totals.night!!, 0f)
    }

    /** KMIA 2026-10-20, verbatim: the SPECI's P0002 is repeated in the next routine report. */
    @Test
    fun `a SPECI and the routine report after it are one amount, not two`() {
        val rows = ao2Station("KMIA", 5f, 53, 5..7) + listOf(
            row("KMIA", 5f, at(8, 45), raw = "KMIA 200845Z 34006KT 10SM -RA BKN027 BKN038 23/21 A2999 RMK AO2 RAB08 P0002 T02280211 \$", precipMm = 0.508f),
            row("KMIA", 5f, at(8, 53), raw = "KMIA 200853Z 34006KT 10SM -RA BKN027 23/21 A2999 RMK AO2 RAB08 SLP154 P0002 60002 T02280211 55006 \$", precipMm = 0.508f),
        )
        assertEquals(0.508f, ObservedPrecip.byHour(rows, zone)[hour(8)]!!, 0.001f) // the old code: 1.016
    }

    @Test
    fun `a SPECI after the routine minute counts toward the next period`() {
        val rows = ao2Station("KSJC", 15.9f, 53, 10..13) + listOf(
            row("KSJC", 15.9f, at(12, 58), raw = "KSJC 211958Z 00000KT 10SM -RA OVC110 18/11 A2986 RMK AO2 RAB56 P0001", precipMm = 0.254f),
        )
        val byHour = ObservedPrecip.byHour(rows, zone)
        assertEquals("12:53 closed a dry period", 0f, byHour[hour(12)]!!, 0f)
        assertEquals(0.254f, byHour[hour(13)]!!, 0.001f)
    }

    /**
     * KNUQ 2026-11-29, verbatim shape: reports every 20 min (:15/:35/:55), :15 slightly the most
     * common in the stored rows (desktop: 137 vs 135), `P` groups only at :55. The 19:55 `P0011`
     * closes 18:55–19:55: the 7pm hour (day window), as Android showed. The old code filed it into
     * 8pm on desktop (plans/261129-routine-minute-tie-splits-rain-hour.md).
     */
    @Test
    fun `a 20-minute station's rain goes to the hour its routine report closes`() {
        fun knuq(h: Int, m: Int, p: String = "", mm: Float? = null) = row(
            "KNUQ", 3.8f, at(h, m),
            raw = "KNUQ 30${"%02d".format(h)}${"%02d".format(m)}Z AUTO 00000KT 10SM OVC030 17/16 A2981 RMK AO2$p",
            precipMm = mm,
        )
        val rows = (10..20).flatMap { h -> listOf(knuq(h, 15), knuq(h, 35)) + if (h == 19 || h == 20) emptyList() else listOf(knuq(h, 55)) } +
            listOf(knuq(9, 15), knuq(9, 35)) + // :15 and :35 outnumber :55
            listOf(knuq(19, 55, " P0011", 2.794f), knuq(20, 55, " P0002", 0.508f))
        val byHour = ObservedPrecip.byHour(rows, zone)
        println("routine-minute KNUQ: 19h=${byHour[hour(19)]} 20h=${byHour[hour(20)]} 21h=${byHour[hour(21)]}")
        assertEquals(2.794f, byHour[hour(19)]!!, 0.001f)
        assertEquals(0.508f, byHour[hour(20)]!!, 0.001f)
    }

    @Test
    fun `with no rain groups, the routine minute is the one in 45-59, not the most common`() {
        fun r(h: Int, m: Int) = row("KNUQ", 3.8f, at(h, m), raw = "KNUQ 30${"%02d".format(h)}${"%02d".format(m)}Z AUTO 00000KT 10SM OVC030 17/16 A2981 RMK AO2")
        val rows = (10..14).flatMap { h -> listOf(r(h, 15), r(h, 35), r(h, 55)) } + listOf(r(9, 15), r(9, 35))
        // A dry 13:55 report is measured 0 for 13:00, not for 14:00.
        val byHour = ObservedPrecip.byHour(rows, zone)
        assertEquals(0f, byHour[hour(13)]!!, 0f)
        // The old rule picked :15 and filed every :35/:55 report an hour on, reaching 15:00.
        assertEquals((9..14).map(::hour).toSet(), byHour.keys)
    }

    @Test
    fun `a trace at the nearest station is a trace at the site`() {
        val rows = ao2Station("KNUQ", 3.8f, 55, 10..11) +
            row("KNUQ", 3.8f, at(12, 55), raw = "KNUQ 211955Z AUTO 00000KT 9SM OVC110 18/11 A2986 RMK AO2 P0000", precipMm = PrecipTrace.MM)
        assertTrue(PrecipTrace.isTrace(ObservedPrecip.daily(rows, date, zone).total))
    }

    @Test
    fun `stations beyond 25 km are ignored`() {
        val rows = ao2Station("KOAK", 40f, 53, 12..12, wetHours = setOf(12))
        assertNull(ObservedPrecip.daily(rows, date, zone).total)
    }

    /** Provider history: each row is its own interval, so an hour still adds them up. */
    @Test
    fun `a single synthetic interval series keeps its per-hour sums`() {
        val rows = listOf(0, 5, 10).map { m ->
            row("TOMORROW_IO_5M_HISTORY", 0f, at(13, m), precipMm = 0.1f, api = WeatherSource.TOMORROW_IO)
        } + row("OPEN_METEO_MAIN", 0f, at(13, 0), precipMm = 0.1f, api = WeatherSource.OPEN_METEO)
        val tomorrow = ObservedPrecip.rowsFor(rows, WeatherSource.TOMORROW_IO)
        assertEquals(0.3f, ObservedPrecip.byHour(tomorrow, zone)[hour(13)]!!, 0.001f)
        val meteo = ObservedPrecip.rowsFor(rows, WeatherSource.OPEN_METEO)
        assertEquals(0.1f, ObservedPrecip.byHour(meteo, zone)[hour(13)]!!, 0.001f)
    }

    @Test
    fun `rowsFor keeps a source's own series only`() {
        val rows = listOf(
            row("KNUQ", 3.8f, 1L),
            row("NWS_BLEND", 0f, 1L),
            row("SILURIAN_MAIN", 0f, 1L, api = WeatherSource.SILURIAN),
            row("TOMORROW_IO_MAIN", 0f, 1L, api = WeatherSource.TOMORROW_IO),
        )
        assertEquals(listOf("KNUQ"), ObservedPrecip.rowsFor(rows, WeatherSource.NWS).map { it.stationId })
        assertTrue(ObservedPrecip.rowsFor(rows, WeatherSource.SILURIAN).isEmpty())
        assertTrue("only the five-minute product", ObservedPrecip.rowsFor(rows, WeatherSource.TOMORROW_IO).isEmpty())
    }

    // The night of a date runs (date - 1) 8pm to date 8am, the window of its chance and of its label.

    private fun interval(hour: Int, mm: Float, day: LocalDate = date) =
        row("OPEN_METEO_MAIN", 0f, at(hour, 0, day), precipMm = mm, api = WeatherSource.OPEN_METEO)

    @Test
    fun `the night takes the preceding evening and this morning, not the following evening`() {
        val rows = listOf(
            interval(22, 2f, date.minusDays(1)), // this night (preceding evening)
            interval(3, 1f), // this night (early morning)
            interval(14, 4f), // day
            interval(22, 8f), // the next day's night
        )
        val totals = ObservedPrecip.daily(rows, date, zone)
        assertEquals(4f, totals.day!!, 0.001f)
        assertEquals(3f, totals.night!!, 0.001f)
        assertEquals("calendar day", 13f, totals.total!!, 0.001f)
    }

    @Test
    fun `the night ends where the day begins`() {
        val rows = listOf(interval(20, 2f, date.minusDays(1)), interval(7, 1f), interval(8, 8f))
        assertEquals(3f, ObservedPrecip.daily(rows, date, zone).night!!, 0.001f)
        assertEquals(8f, ObservedPrecip.daily(rows, date, zone).day!!, 0.001f)
    }

    @Test
    fun `the 8pm hour belongs to the next day's night and the 7pm hour is day`() {
        val rows = listOf(interval(19, 1f), interval(20, 2f))
        assertEquals(1f, ObservedPrecip.daily(rows, date, zone).day!!, 0.001f)
        assertEquals(2f, ObservedPrecip.daily(rows, date.plusDays(1), zone).night!!, 0.001f)
    }

    @Test
    fun `no hour of the night known leaves it null`() {
        assertNull(ObservedPrecip.daily(listOf(interval(22, 1f)), date, zone).night)
    }

    @Test
    fun `resolveDailyPrecip keeps a night measured only in the preceding evening`() {
        val rows = listOf(interval(22, 1f, date.minusDays(1)))
        val precip = ActualsAggregator.resolveDailyPrecip(rows, emptyList(), date, zone, allowForecastFallback = false)
        assertNull(precip.total)
        assertEquals(1f, precip.night!!, 0.001f)
    }

    // ---- Hourly "Act" from the actuals provider (plans/261114-hourly-actual-rain-from-actuals-provider.md) ----

    private val mixed = listOf(
        row("KNUQ", 3.8f, at(10, 0), precipMm = 2.0f, api = WeatherSource.NWS),
        row(com.weatherwidget.shared.observations.NwsBlend.STATION_ID, 0f, at(10, 0), precipMm = 9f, api = WeatherSource.NWS),
        row("KSJC", 12f, at(10, 0), precipMm = 1.5f, api = WeatherSource.METAR),
        row("OPEN_METEO_MAIN", 0f, at(10, 0), precipMm = 3.0f, api = WeatherSource.OPEN_METEO),
    )

    @Test
    fun `Silurian reads its provider's gauges, not nothing`() {
        // Desktop 2026-11-13: Silurian's graph had no Act; its actuals provider is NWS.
        val rows = ObservedPrecip.rowsForActualsOf(mixed, WeatherSource.SILURIAN, providerId = WeatherSource.NWS.id)
        println("silurian via NWS: ${rows.map { it.stationId }}")
        assertEquals(listOf("KNUQ"), rows.map { it.stationId })
        assertTrue(ObservedPrecip.rowsFor(mixed, WeatherSource.SILURIAN).isEmpty())
    }

    @Test
    fun `a source whose user picked NWS reads NWS stations, not its own model series`() {
        val viaNws = ObservedPrecip.rowsForActualsOf(mixed, WeatherSource.OPEN_METEO, providerId = WeatherSource.NWS.id)
        assertEquals(listOf("KNUQ"), viaNws.map { it.stationId })
        val own = ObservedPrecip.rowsForActualsOf(mixed, WeatherSource.OPEN_METEO, providerId = WeatherSource.OPEN_METEO.id)
        assertEquals(listOf("OPEN_METEO_MAIN"), own.map { it.stationId })
    }

    @Test
    fun `METAR as provider returns its real stations`() {
        // Outside NWS coverage a borrowing source defaults to METAR; rowsFor used to demand METAR_MAIN.
        val rows = ObservedPrecip.rowsForActualsOf(mixed, WeatherSource.GOOGLE_WEATHER, providerId = WeatherSource.METAR.id)
        assertEquals(listOf("KSJC"), rows.map { it.stationId })
    }

    /**
     * Tomorrow.io's own feed has no rain, so its hourly "Act" (Android PrecipViewHandler, desktop
     * PrecipitationGraph, HourlyActualsArchiveRun — all through the default provider) reads the gauges,
     * never its five-minute rows. plans/261120-rain-actuals-from-gauges-for-rainless-feeds.md
     */
    @Test
    fun `Tomorrow io's hourly Act reads the gauges by default`() {
        val withTomorrow = mixed + row(
            com.weatherwidget.shared.actuals.TomorrowIoActuals.FIVE_MINUTE_HISTORY_STATION_ID, 0f, at(10, 0),
            precipMm = null, api = WeatherSource.TOMORROW_IO,
        )
        com.weatherwidget.shared.observations.ActualsProviderResolver.installLocationSource { 37.417 to -122.089 }
        try {
            val rows = ObservedPrecip.rowsForActualsOf(withTomorrow, WeatherSource.TOMORROW_IO)
            println("tomorrow.io Act rows: ${rows.map { it.stationId }}")
            assertEquals(listOf("KNUQ"), rows.map { it.stationId })
        } finally {
            com.weatherwidget.shared.observations.ActualsProviderResolver.resetLocationSource()
        }
    }
}
