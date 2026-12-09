package com.weatherwidget.widget

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The correction `observed − estimate(observed at)` must be measured against the same forecast run
 * as `estimate(now)`. Desktop, 2026-10-03, OWM displayed: OWM's free forecast never refreshes a slot
 * once it has passed, so 13:00-16:00 came from a 10:35 run that ran ~10° cool and 17:00+ from the
 * 16:42 run. The resolver showed 100.37°F (estimate 90.67 + delta 9.70, estAtObs 80.66) against a
 * Synoptic observation of 90.36. Plan: plans/261003-current-temp-delta-same-forecast-run.md.
 */
@Category(ShortDuration::class)
class CurrentTemperatureResolverMixedRunTest {
    private val zone = ZoneId.systemDefault()
    private val day = LocalDateTime.of(2026, 10, 3, 0, 0)
    private fun ms(hour: Int, minute: Int = 0) = day.withHour(hour).withMinute(minute).atZone(zone).toInstant().toEpochMilli()

    private val staleRunAt = ms(10, 35)
    private val freshRunAt = ms(16, 42)

    private fun owm(hour: Int, temp: Float, fetchedAt: Long) = HourlyForecast(
        dateTime = ms(hour), temperature = temp, condition = "Clear",
        source = WeatherSource.OPEN_WEATHER_MAP.id, fetchedAt = fetchedAt,
    )

    /** The desktop's rows at 16:42: past slots from the 10:35 run, 17:00+ from the 16:42 run. */
    private val desktopRows = listOf(
        owm(5, 64f, staleRunAt), owm(6, 63.5f, staleRunAt), owm(7, 63f, staleRunAt), owm(8, 64f, staleRunAt),
        owm(9, 67f, staleRunAt), owm(10, 70f, staleRunAt), owm(11, 73f, staleRunAt), owm(12, 75.5f, staleRunAt),
        owm(13, 77.7f, staleRunAt), owm(14, 77.3f, staleRunAt), owm(15, 79.2f, staleRunAt), owm(16, 81.1f, staleRunAt),
        owm(17, 94.7f, freshRunAt), owm(18, 92.4f, freshRunAt), owm(19, 90.1f, freshRunAt), owm(20, 87f, freshRunAt),
    )

    private fun resolve(rows: List<HourlyForecast>, now: LocalDateTime, obs: Float, obsAt: Long) =
        CurrentTemperatureResolver.resolve(
            now = now,
            displaySource = WeatherSource.OPEN_WEATHER_MAP,
            hourlyForecasts = rows,
            lastObservedTemp = obs,
            observedAt = obsAt,
        )

    @Test
    fun `a correction measured on a stale run is not added to a fresh one`() {
        val result = resolve(desktopRows, now = day.withHour(16).withMinute(42).withSecond(10), obs = 90.36f, obsAt = ms(15, 47))

        val display = result.displayTemp!!
        // Old code: 100.37. Both estimates now come from the 16:42 run (17:00 held flat before it).
        assertEquals("display tracks the observation", 90.36f, display, 1.0f)
        assertTrue("never hotter than any input (obs 90.36, forecast max 94.7): $display", display < 94.7f)
    }

    @Test
    fun `emulator case - 110 degrees becomes the observation`() {
        val result = resolve(desktopRows, now = day.withHour(16).withMinute(49), obs = 95.36f, obsAt = ms(15, 48))

        assertEquals(95.36f, result.displayTemp!!, 1.0f)
    }

    @Test
    fun `when the observation is bracketed by the newest run, nothing changes`() {
        // One run for every hour (the usual NWS shape).
        val oneRun = desktopRows.map { it.copy(fetchedAt = freshRunAt) }

        assertNull(CurrentTemperatureResolver.newestRunIfObservationBracketIsOlder(oneRun, WeatherSource.OPEN_WEATHER_MAP.id, ms(15, 47)))
    }

    // NWS refreshes each hour while it is current, so consecutive hours come from different fetches
    // that agree. The newest run must not replace them: here the older run matches the observation
    // exactly, and the falling 20:00 -> 21:00 trend has to survive.
    @Test
    fun `agreeing runs across a fetch boundary keep the forecast trend`() {
        val rows = listOf(owm(20, 74f, ms(19, 30)), owm(21, 70f, ms(20, 30)))

        val result = resolve(rows, now = day.withHour(20).withMinute(30), obs = 73f, obsAt = ms(20, 15))

        assertTrue("trend down from the observation: ${result.displayTemp}", result.displayTemp!! < 73f)
    }

    @Test
    fun `newest run is chosen only when it is closer to the observation`() {
        assertTrue(CurrentTemperatureResolver.prefersNewestRun(observed = 90.36f, olderRunEstimate = 80.66f, newestRunEstimate = 94.7f))
        assertTrue(!CurrentTemperatureResolver.prefersNewestRun(observed = 73f, olderRunEstimate = 73f, newestRunEstimate = 70f))
    }

    @Test
    fun `the newest run is held flat before its first slot and interpolated after`() {
        val run = CurrentTemperatureResolver.newestRunIfObservationBracketIsOlder(desktopRows, WeatherSource.OPEN_WEATHER_MAP.id, ms(15, 47), ms(16, 42))!!

        assertEquals(listOf(ms(17), ms(18), ms(19), ms(20)), run.map { it.dateTime })
        assertEquals(94.7f, CurrentTemperatureResolver.estimateFromRun(run, ms(15, 47)), 0.001f)
        assertEquals(93.55f, CurrentTemperatureResolver.estimateFromRun(run, ms(17, 30)), 0.01f)
    }

    // 2026-11-04 desktop OWM: obs 64.2 at 11:15 while the 08:27 run (the drawn line) said ~58.4. The
    // 10:27 run only starts at 13:00, so holding it flat back to 11:15 gave a +1.7 delta, not ~+5.8.
    @Test
    fun `a newer run that starts after the current interval does not replace the drawn line`() {
        val early = ms(8, 27)
        val late = ms(10, 27)
        val rows = listOf(
            owm(10, 57.2f, early), owm(11, 58.1f, early), owm(12, 59.0f, early),
            owm(13, 59.9f, early), owm(13, 62.6f, late), owm(14, 62.3f, late), owm(15, 62.1f, late),
        ).filterNot { it.dateTime == ms(13) && it.fetchedAt == early }

        val id = WeatherSource.OPEN_WEATHER_MAP.id
        assertNull(CurrentTemperatureResolver.newestRunIfObservationBracketIsOlder(rows, id, ms(11, 15), ms(11, 15)))

        val result = resolve(rows, now = day.withHour(11).withMinute(15), obs = 64.2f, obsAt = ms(11, 15))
        // drawn line at 11:15 = 58.1 + 0.25 * 0.9 = 58.325
        assertEquals(64.2f - 58.325f, result.appliedDelta!!, 0.05f)
    }

    // 2026-12-09 live desktop Tomorrow.io: SettledForecastPick kept 09:00 and 10:00 from the 07:11
    // fetch while 11:00+ used the 10:08 fetch. The two runs agreed smoothly (+1.71° step between
    // +5.73° and +2.41° neighbor slopes), yet newest_only held 11:00 (56.07°) flat back 65 minutes
    // to 09:55 and flipped a +1.19° delta to -1.00°.
    @Test
    fun `smooth settled-hour fetch boundary on rising morning does not flip Tomorrow_io delta negative`() {
        val early = ms(7, 11)
        val late = ms(10, 8)
        fun tmrw(hour: Int, temp: Float, fetchedAt: Long) = HourlyForecast(
            dateTime = ms(hour), temperature = temp, condition = "Clear",
            source = WeatherSource.TOMORROW_IO.id, fetchedAt = fetchedAt,
        )
        val rows = listOf(
            tmrw(8, 42.48f, early),
            tmrw(9, 48.63f, early),
            tmrw(10, 54.36f, early),
            tmrw(11, 56.07f, late),
            tmrw(12, 58.48f, late),
            tmrw(13, 60.84f, late),
        )
        val obsAt = ms(9, 55)
        val result = CurrentTemperatureResolver.resolve(
            now = day.withHour(10).withMinute(16),
            displaySource = WeatherSource.TOMORROW_IO,
            hourlyForecasts = rows,
            lastObservedTemp = 55.07f,
            observedAt = obsAt,
        )
        // Drawn forecast at 09:55 = 48.63 + 55/60 * (54.36 - 48.63) = 53.8825
        // Drawn forecast at 10:16 = 54.36 + 16/60 * (56.07 - 54.36) = 54.816
        assertEquals(53.88f, result.forecastTempAtObservation!!, 0.02f)
        assertEquals(obsAt, result.forecastAnchorTimeMs)
        assertEquals(1.19f, result.appliedDelta!!, 0.02f)
        assertEquals(56.00f, result.displayTemp!!, 0.03f)
    }

    // 2026-12-09 live desktop Open-Meteo and NWS at 10:08–10:10: both were also corrupted by
    // newest_only flat-holding the next hour back onto 09:55.
    @Test
    fun `smooth settled-hour fetch boundary preserves true delta for Open-Meteo and NWS`() {
        val early = ms(7, 11)
        val late = ms(10, 8)
        fun row(source: WeatherSource, hour: Int, temp: Float, fetchedAt: Long) = HourlyForecast(
            dateTime = ms(hour), temperature = temp, condition = "Clear",
            source = source.id, fetchedAt = fetchedAt,
        )

        val omRows = listOf(
            row(WeatherSource.OPEN_METEO, 9, 48.3f, early),
            row(WeatherSource.OPEN_METEO, 10, 54.0f, early),
            row(WeatherSource.OPEN_METEO, 11, 55.8f, late),
            row(WeatherSource.OPEN_METEO, 12, 58.2f, late),
        )
        val omResult = CurrentTemperatureResolver.resolve(
            now = day.withHour(10).withMinute(10),
            displaySource = WeatherSource.OPEN_METEO,
            hourlyForecasts = omRows,
            lastObservedTemp = 55.07f,
            observedAt = ms(9, 55),
        )
        // 48.3 + 55/60 * 5.7 = 53.525 -> delta = +1.545 (old code produced -0.73)
        assertEquals(1.545f, omResult.appliedDelta!!, 0.02f)

        val nwsRows = listOf(
            row(WeatherSource.NWS, 8, 44.0f, early),
            row(WeatherSource.NWS, 9, 49.0f, early),
            row(WeatherSource.NWS, 10, 54.0f, late),
            row(WeatherSource.NWS, 11, 59.0f, late),
        )
        val nwsResult = CurrentTemperatureResolver.resolve(
            now = day.withHour(10).withMinute(9),
            displaySource = WeatherSource.NWS,
            hourlyForecasts = nwsRows,
            lastObservedTemp = 55.01f,
            observedAt = ms(9, 55),
        )
        // 49.0 + 55/60 * 5.0 = 53.583 -> delta = +1.427 (old code produced +1.01)
        assertEquals(1.427f, nwsResult.appliedDelta!!, 0.02f)
    }

    @Test
    fun `smooth settled-hour fetch boundary on falling evening does not flip negative delta positive`() {
        val early = ms(15, 10)
        val late = ms(17, 8)
        val rows = listOf(
            owm(16, 62.0f, early),
            owm(17, 57.0f, early),
            owm(18, 53.0f, late),
            owm(19, 50.0f, late),
        )
        val result = resolve(rows, now = day.withHour(17).withMinute(15), obs = 55.5f, obsAt = ms(16, 55))
        // Drawn forecast at 16:55 = 62.0 + 55/60 * (-5.0) = 57.417 -> delta = -1.917 (not +2.5 from 18:00)
        assertEquals(-1.92f, result.appliedDelta!!, 0.03f)
        assertEquals(ms(16, 55), result.forecastAnchorTimeMs)
    }

    @Test
    fun `contradictory run seam exposes newer-run anchor time and rejects opposite-sign jumps`() {
        val owmResult = resolve(desktopRows, now = day.withHour(16).withMinute(42).withSecond(10), obs = 90.36f, obsAt = ms(15, 47))
        assertEquals(ms(17), owmResult.forecastAnchorTimeMs)
        assertEquals(94.7f, owmResult.forecastTempAtObservation!!, 0.01f)

        // Opposite sign: old run was too warm (obs 78 vs 80.66 = -2.66), while seam jumped UP (+13.6).
        // No double-count hazard; must stay on the drawn curve instead of jumping to 94.7.
        val run = CurrentTemperatureResolver.newestRunIfObservationBracketIsOlder(
            desktopRows,
            WeatherSource.OPEN_WEATHER_MAP.id,
            ms(15, 47),
            ms(16, 42),
        )!!
        assertTrue(
            !CurrentTemperatureResolver.hasContradictoryRunSeam(
                hourlyForecasts = desktopRows,
                sourceId = WeatherSource.OPEN_WEATHER_MAP.id,
                candidateRun = run,
                observed = 78.0f,
                olderRunEstimate = 80.66f,
                nowMs = ms(16, 42),
            ),
        )

        // Small (+1.5°) upward revision on a rising morning must not flip a +3.3° delta negative.
        val early = ms(7, 11)
        val late = ms(10, 8)
        val mildRevisionRows = listOf(
            owm(9, 48.0f, early),
            owm(10, 52.0f, early),
            owm(11, 57.5f, late), // +5.5° step vs +4.0° neighbor slopes => +1.5° discrepancy
            owm(12, 61.5f, late),
        )
        val mildResult = resolve(mildRevisionRows, now = day.withHour(10).withMinute(15), obs = 55.0f, obsAt = ms(9, 55))
        // Drawn forecast at 09:55 = 48 + 55/60 * 4 = 51.67 -> delta = +3.33 (not -2.5 from 11:00)
        assertEquals(3.33f, mildResult.appliedDelta!!, 0.03f)
    }
}
