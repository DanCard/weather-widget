package com.weatherwidget.shared.contract

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.ClimateNormals
import com.weatherwidget.shared.util.ForecastPersistRun
import com.weatherwidget.shared.util.TempUtils
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.MonthDay
import java.time.ZoneId

/**
 * A future day whose forecast has a real low and no real high, end to end on both platforms
 * (plans/261124-partial-high-days-shared-row-choice-claude.md): an OpenWeatherMap fetch made in the
 * morning reaches only the pre-dawn hours of its last day (desktop drew 57.5° for Sunday 2026-11-29
 * against 72–75° from every other source). The real [com.weatherwidget.data.remote.OpenWeatherMapApi]
 * parses an [OwmForecastFixture] (MockEngine, no network), the real [ForecastPersistRun] writes it
 * through each platform's Host into a throwaway database, and each platform's real daily read builds
 * the column.
 *
 * Halves: `DesktopPartialHighDayContractTest` (SQLite temp file) and `RoomPartialHighDayContractTest`
 * (in-memory Room, Robolectric). Neither opens the user's database.
 *
 * Dates are relative to the real today in the system zone, because both platforms' reads take today
 * from the clock; the fixture's city offset is that zone's, so the parser and the reads agree on dates.
 */
abstract class PartialHighDayContract {

    /** A stored `forecasts` row, newest first. */
    data class Raw(val high: Float?, val low: Float?, val precipProbability: Int?)

    /** The column the daily view shows, as each platform builds it. */
    data class Shown(
        val high: Float?,
        val low: Float?,
        /** The text-mode labels as the platform prints them. */
        val highLabel: String?,
        val lowLabel: String?,
        val highIsClimateNormal: Boolean,
        /** A whole climate-normal day (both values from the normal). */
        val climateDay: Boolean,
        /** Today's forecast bar endpoints (null on future days). */
        val forecastHigh: Float? = null,
        val forecastLow: Float? = null,
    )

    interface Platform {
        fun persistHost(sourceId: String, lat: Double, lon: Double): ForecastPersistRun.Host<*>
        suspend fun storeNormals(lat: Double, lon: Double, monthlyHigh: Map<Int, Float>, monthlyLow: Map<Int, Float>)
        suspend fun rawDaily(lat: Double, lon: Double, sourceId: String, date: LocalDate): List<Raw>

        /** The column for [date] by the platform's daily read at [now] (its clock reads [now] too). */
        suspend fun shownDay(lat: Double, lon: Double, sourceId: String, date: LocalDate, now: LocalDateTime): Shown?
    }

    /** A fresh, empty database. */
    protected abstract fun open(): Platform

    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.now(zone)
    private val lastDay = today.plusDays(5)
    private val owm = WeatherSource.OPEN_WEATHER_MAP.id

    /** Monthly normals with tenths, so a climate high prints one. */
    private val monthlyHigh = (1..12).associateWith { 60.3f + it }
    private val monthlyLow = (1..12).associateWith { 40.6f + it }
    private val normals = ClimateNormals.expandMonthlyToDaily(monthlyHigh, monthlyLow)

    private fun fixture(
        at: LocalDateTime,
        slots: Int = 40,
        tempKfC: (Int, LocalDateTime) -> Double = { _, _ -> 0.0 },
    ) = OwmForecastFixture(
        fetchedAt = at.atZone(zone).toInstant(),
        offsetSeconds = zone.rules.getOffset(at).totalSeconds,
        slots = slots,
        pop = { t -> if (t.toLocalDate() == lastDay) 0.05 else 0.0 },
        tempKfC = tempKfC,
    )

    private suspend fun fetchAndPersist(
        platform: Platform,
        at: LocalDateTime,
        slots: Int = 40,
        tempKfC: (Int, LocalDateTime) -> Double = { _, _ -> 0.0 },
    ): OwmForecastFixture {
        val fixture = fixture(at, slots, tempKfC)
        val raw = fixture.api().getForecast(LAT, LON)
        println("fetch at $at: daily=${raw.daily.map { "${it.date} ${it.highTemp}/${it.lowTemp} pop=${it.precipProbability}" }}")
        @Suppress("UNCHECKED_CAST")
        val host = platform.persistHost(owm, LAT, LON) as ForecastPersistRun.Host<Any?>
        ForecastPersistRun(host).persist(
            ForecastPersistRun.Fetch(hourly = raw.hourly, daily = raw.daily, keep = null),
            nowMs = at.atZone(zone).toInstant().toEpochMilli(),
            zone = zone,
        )
        return fixture
    }

    private fun lastDayLocalSlots(fixture: OwmForecastFixture) =
        fixture.slotTimes.map(fixture::local).filter { it.toLocalDate() == lastDay }

    @Test
    fun `a morning fetch's cut-off last day shows its real low under the climate normal's high`() = runBlocking {
        val platform = open()
        platform.storeNormals(LAT, LON, monthlyHigh, monthlyLow)
        val morning = today.atTime(8, 35)
        val fixture = fetchAndPersist(platform, morning)
        val slots = lastDayLocalSlots(fixture)
        println("last day $lastDay slots: ${slots.map { it.hour }}")
        assertTrue("an 08:35 fetch stops in the morning of today+5: ${slots.map { it.hour }}", slots.maxOf { it.hour } in 5..14)

        val raw = platform.rawDaily(LAT, LON, owm, lastDay)
        println("raw $lastDay: $raw")
        val stored = raw.first()
        assertNull("no afternoon slot: no high stored (was the pre-dawn max)", stored.high)
        val realLow = slots.minOf { OwmForecastFixture.diurnal(it) }.toFloat()
        assertEquals(realLow, stored.low!!, 0.01f)
        assertEquals("rain chance kept as parsed", 5, stored.precipProbability)

        val shown = platform.shownDay(LAT, LON, owm, lastDay, morning.plusMinutes(1))
        println("shown $lastDay: $shown")
        assertNotNull("today+5 is drawn", shown)
        val normalHigh = normals.getValue(MonthDay.from(lastDay)).first
        assertEquals(normalHigh, shown!!.high!!, 0.01f)
        assertEquals(realLow, shown.low!!, 0.01f)
        assertTrue("green top half", shown.highIsClimateNormal)
        assertFalse("a real day, not a climate day", shown.climateDay)
        assertEquals("the climate high keeps its tenth", TempUtils.formatDayTemp(normalHigh, false, wholeDegrees = false), shown.highLabel)
        assertEquals("the real low prints whole degrees", TempUtils.formatDayTemp(realLow, false, wholeDegrees = true), shown.lowLabel)
    }

    @Test
    fun `a cut-off last day whose available hourly forecast exceeds the climate normal shows the forecast high normally`() = runBlocking {
        val platform = open()
        // Climate normal high (50.3°–62.3°) sits below the morning hourly max on lastDay.
        val coolMonthlyHigh = (1..12).associateWith { 45.3f + it * 0.1f }
        val coolMonthlyLow = (1..12).associateWith { 35.6f + it * 0.1f }
        platform.storeNormals(LAT, LON, coolMonthlyHigh, coolMonthlyLow)
        val morning = today.atTime(8, 35)
        val fixture = fetchAndPersist(platform, morning)
        val slots = lastDayLocalSlots(fixture)
        assertTrue("an 08:35 fetch stops in the morning of today+5: ${slots.map { it.hour }}", slots.maxOf { it.hour } in 5..14)

        val stored = platform.rawDaily(LAT, LON, owm, lastDay).first()
        assertNull("DB still stores null high for a LOW_ONLY day", stored.high)

        val hourlyMax = slots.maxOf { OwmForecastFixture.diurnal(it) }.toFloat()
        val normalHigh = ClimateNormals.expandMonthlyToDaily(coolMonthlyHigh, coolMonthlyLow)
            .getValue(MonthDay.from(lastDay)).first
        assertTrue("precondition: hourly max ($hourlyMax) > climate normal ($normalHigh)", hourlyMax > normalHigh)

        val shown = platform.shownDay(LAT, LON, owm, lastDay, morning.plusMinutes(1))
        println("shown $lastDay (hourlyMax=$hourlyMax > normal=$normalHigh): $shown")
        assertNotNull("today+5 is drawn", shown)
        assertEquals(hourlyMax, shown!!.high!!, 0.01f)
        assertFalse("uses forecast high normally (not green top half)", shown.highIsClimateNormal)
        assertFalse("not a whole climate day", shown.climateDay)
        assertEquals("normal forecast high prints whole degrees", TempUtils.formatDayTemp(hourlyMax, false, wholeDegrees = true), shown.highLabel)
    }

    @Test
    fun `an evening fetch that reaches the afternoon replaces the cut-off row with a real high`() = runBlocking {
        val platform = open()
        platform.storeNormals(LAT, LON, monthlyHigh, monthlyLow)
        fetchAndPersist(platform, today.atTime(8, 35))
        val evening = today.atTime(18, 5)
        val fixture = fetchAndPersist(platform, evening)
        val slots = lastDayLocalSlots(fixture)
        assertTrue("an 18:05 fetch reaches the afternoon of today+5: ${slots.map { it.hour }}", slots.maxOf { it.hour } >= 15)

        println("raw $lastDay: ${platform.rawDaily(LAT, LON, owm, lastDay)}")
        val shown = platform.shownDay(LAT, LON, owm, lastDay, evening.plusMinutes(1))
        println("shown $lastDay: $shown")
        assertEquals("the newest row's real high; no cleanup needed", slots.maxOf { OwmForecastFixture.diurnal(it) }.toFloat(), shown!!.high!!, 0.01f)
        assertFalse(shown.highIsClimateNormal)
        assertFalse(shown.climateDay)
    }

    @Test
    fun `a last day with no morning slot is not stored and shows the whole climate normal`() = runBlocking {
        val platform = open()
        platform.storeNormals(LAT, LON, monthlyHigh, monthlyLow)
        val morning = today.atTime(8, 35)
        // 38 slots end before 05:00 on today+5 (or before it).
        val fixture = fetchAndPersist(platform, morning, slots = 38)
        println("last day $lastDay slots: ${lastDayLocalSlots(fixture).map { it.hour }}")
        assertTrue(lastDayLocalSlots(fixture).all { it.hour < 5 })

        assertEquals("no OWM row for today+5", emptyList<Raw>(), platform.rawDaily(LAT, LON, owm, lastDay))
        val shown = platform.shownDay(LAT, LON, owm, lastDay, morning.plusMinutes(1))
        println("shown $lastDay: $shown")
        val normal = normals.getValue(MonthDay.from(lastDay))
        assertTrue("whole climate day", shown!!.climateDay)
        assertFalse(shown.highIsClimateNormal)
        assertEquals(normal.first, shown.high!!, 0.01f)
        assertEquals(normal.second, shown.low!!, 0.01f)
    }

    @Test
    fun `before the normals are cached a cut-off day draws its low alone`() = runBlocking {
        val platform = open()
        val morning = today.atTime(8, 35)
        val fixture = fetchAndPersist(platform, morning)
        val shown = platform.shownDay(LAT, LON, owm, lastDay, morning.plusMinutes(1))
        println("shown $lastDay (no normals): $shown")
        assertNotNull("a low-only day is drawable", shown)
        assertNull(shown!!.high)
        assertEquals(lastDayLocalSlots(fixture).minOf { OwmForecastFixture.diurnal(it) }.toFloat(), shown.low!!, 0.01f)
        assertFalse(shown.highIsClimateNormal)
        assertFalse(shown.climateDay)
    }

    // --- Head-cut today (Fold-4 2026-12-07 12:46 replay; plans/261207-owm-today-partial-coverage.md) ---

    @Test
    fun `an afternoon fetch with a stale previous-evening prior keeps the real morning low instead of the evening min`() = runBlocking {
        val platform = open()
        val prevEvening = today.minusDays(1).atTime(20, 52)
        val priorFixture = fetchAndPersist(platform, prevEvening)
        val fullTodaySlots = priorFixture.slotTimes.map(priorFixture::local).filter { it.toLocalDate() == today }
        val trueMorningLow = fullTodaySlots.minOf { OwmForecastFixture.diurnal(it) }.toFloat()

        // 12:46 fetch is > 6 h after 06:00 and its slots start at 13:00+ (no morning low).
        val afternoon = today.atTime(12, 46)
        val afternoonFixture = fetchAndPersist(platform, afternoon)
        val afternoonSlots = afternoonFixture.slotTimes.map(afternoonFixture::local).filter { it.toLocalDate() == today }
        assertTrue("afternoon slots start after the morning low window: ${afternoonSlots.map { it.hour }}", afternoonSlots.minOf { it.hour } > 7)
        val afternoonHigh = afternoonSlots.maxOf { OwmForecastFixture.diurnal(it) }.toFloat()
        val eveningMin = afternoonSlots.minOf { OwmForecastFixture.diurnal(it) }.toFloat()
        assertTrue("precondition: evening min ($eveningMin) sits well above morning low ($trueMorningLow)", eveningMin > trueMorningLow + 5f)

        val raw = platform.rawDaily(LAT, LON, owm, today)
        println("raw today (stale prior + 12:46): $raw")
        assertEquals("keeps today's new afternoon high", afternoonHigh, raw.first().high!!, 0.01f)
        assertEquals("keeps yesterday evening's real morning low", trueMorningLow, raw.first().low!!, 0.01f)

        val shown = platform.shownDay(LAT, LON, owm, today, afternoon.plusMinutes(1))
        println("shown today (stale prior + 12:46): $shown")
        assertNotNull(shown)
        assertEquals(afternoonHigh, shown!!.forecastHigh!!, 0.01f)
        assertEquals(trueMorningLow, shown.forecastLow!!, 0.01f)
    }

    @Test
    fun `an evening-only fetch omits today and leaves the earlier stored today row standing`() = runBlocking {
        val platform = open()
        // 03:30 has minHour <= 6 (04/05/06) in every 3h UTC alignment, so today is FULL.
        val morning = today.atTime(3, 30)
        val morningFixture = fetchAndPersist(platform, morning)
        val fullTodaySlots = morningFixture.slotTimes.map(morningFixture::local).filter { it.toLocalDate() == today }
        val expectedHigh = fullTodaySlots.maxOf { OwmForecastFixture.diurnal(it) }.toFloat()
        val expectedLow = fullTodaySlots.minOf { OwmForecastFixture.diurnal(it) }.toFloat()

        val evening = today.atTime(20, 52)
        val eveningFixture = fetchAndPersist(platform, evening)
        val eveningSlots = eveningFixture.slotTimes.map(eveningFixture::local).filter { it.toLocalDate() == today }
        assertTrue("20:52 slots start after the afternoon high window: ${eveningSlots.map { it.hour }}", eveningSlots.all { it.hour > 17 })

        val raw = platform.rawDaily(LAT, LON, owm, today)
        println("raw today (03:30 + 20:52): $raw")
        assertEquals("20:52 wrote no bogus evening row for today", 1, raw.size)
        assertEquals(expectedHigh, raw.single().high!!, 0.01f)
        assertEquals(expectedLow, raw.single().low!!, 0.01f)

        val shown = platform.shownDay(LAT, LON, owm, today, evening.plusMinutes(1))
        println("shown today (03:30 + 20:52): $shown")
        assertNotNull(shown)
        assertEquals(expectedHigh, shown!!.forecastHigh!!, 0.01f)
        assertEquals(expectedLow, shown.forecastLow!!, 0.01f)
    }

    @Test
    fun `a post-0600 morning fetch with a stale overnight prior keeps the overnight low instead of a 0700-only slot`() = runBlocking {
        // Desktop 2026-12-08 06:14 PST replay: last fetch was 22:59 (prior_age_h=7 > 6); at 06:14
        // the first OWM slot is 07:00 (07/08/09 across the three 3h alignments) and carries a
        // positive temp_kf spike. Because minHour >= 7 is HIGH_ONLY, the overnight low stands.
        val platform = open()
        val prevNight = today.minusDays(1).atTime(22, 59)
        val priorFixture = fetchAndPersist(platform, prevNight)
        val fullTodaySlots = priorFixture.slotTimes.map(priorFixture::local).filter { it.toLocalDate() == today }
        val overnightLow = fullTodaySlots.minOf { OwmForecastFixture.diurnal(it) }.toFloat()

        val postCutoffMorning = today.atTime(6, 14)
        val morningFixture = fetchAndPersist(
            platform,
            postCutoffMorning,
            tempKfC = { idx, _ -> if (idx <= 1) 2.5 else 0.0 },
        )
        val morningSlots = morningFixture.slotTimes.map(morningFixture::local).filter { it.toLocalDate() == today }
        assertTrue("06:14 slots start at 07:00 or later: ${morningSlots.map { it.hour }}", morningSlots.minOf { it.hour } >= 7)
        val morningHigh = morningSlots.maxOf { OwmForecastFixture.diurnal(it) }.toFloat()

        val raw = platform.rawDaily(LAT, LON, owm, today)
        println("raw today (22:59 + 06:14): $raw")
        assertEquals("takes the fresh morning high", morningHigh, raw.first().high!!, 0.01f)
        assertEquals("keeps the overnight low instead of 07:00 slot", overnightLow, raw.first().low!!, 0.01f)

        val shown = platform.shownDay(LAT, LON, owm, today, postCutoffMorning.plusMinutes(1))
        println("shown today (22:59 + 06:14): $shown")
        assertNotNull(shown)
        assertEquals(morningHigh, shown!!.forecastHigh!!, 0.01f)
        assertEquals(overnightLow, shown.forecastLow!!, 0.01f)
    }

    @Test
    fun `overnight fetch with non-zero temp_kf stores OWM published main_temp verbatim`() = runBlocking {
        // Report what OWM publishes in `main.temp` without stripping its internal `temp_kf`.
        val platform = open()
        val overnight = today.atTime(1, 45)
        val kfForSlot: (Int, LocalDateTime) -> Double = { idx, _ -> if (idx <= 2) 2.5 else 0.0 }
        val fixture = fetchAndPersist(
            platform,
            overnight,
            tempKfC = kfForSlot,
        )
        val todayPublished = fixture.slotTimes.mapIndexedNotNull { idx, instant ->
            val at = fixture.local(instant)
            if (at.toLocalDate() == today) {
                (OwmForecastFixture.diurnal(at) + kfForSlot(idx, at) * 1.8).toFloat()
            } else {
                null
            }
        }
        val expectedLow = todayPublished.minOf { it }
        val expectedHigh = todayPublished.maxOf { it }

        val raw = platform.rawDaily(LAT, LON, owm, today)
        println("raw today (01:45 +temp_kf): $raw")
        assertEquals(expectedHigh, raw.first().high!!, 0.01f)
        assertEquals("published main.temp must be persisted verbatim", expectedLow, raw.first().low!!, 0.01f)
    }

    @Test
    fun `a first-time afternoon fetch with no prior stores null low and does not fabricate an evening-only forecast low`() = runBlocking {
        val platform = open()
        val afternoon = today.atTime(12, 46)
        val afternoonFixture = fetchAndPersist(platform, afternoon)
        val afternoonSlots = afternoonFixture.slotTimes.map(afternoonFixture::local).filter { it.toLocalDate() == today }
        val afternoonHigh = afternoonSlots.maxOf { OwmForecastFixture.diurnal(it) }.toFloat()

        val raw = platform.rawDaily(LAT, LON, owm, today)
        println("raw today (first-time 12:46): $raw")
        assertEquals(afternoonHigh, raw.first().high!!, 0.01f)
        assertNull("no morning low covered -> stored low is null", raw.first().low)

        val shown = platform.shownDay(LAT, LON, owm, today, afternoon.plusMinutes(1))
        println("shown today (first-time 12:46): $shown")
        assertNotNull(shown)
        assertEquals(afternoonHigh, shown!!.forecastHigh!!, 0.01f)
        assertNull("afternoon-only hourly must not fabricate today's forecast low", shown.forecastLow)
    }

    companion object {
        const val LAT = 33.645
        const val LON = -111.911
    }
}
