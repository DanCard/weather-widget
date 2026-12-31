package com.weatherwidget.data.remote

import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.ForecastParts
import com.weatherwidget.shared.util.DailyColumnSource
import com.weatherwidget.shared.util.PredictionDate
import java.time.LocalDate
import java.time.ZoneId

/**
 * Detects a daily forecast reply whose horizon fell short of the non-climate-normal daily window
 * (`today..today+2`, [DailyColumnSource.CLIMATE_NORMAL_AFTER_DAYS]).
 *
 * Motivated by WeatherAPI's free-plan midnight rollover lag (2026-12-31 00:00:12 PST): a fetch 12 s
 * after local midnight returned yesterday's 3-day window (`Dec 30, Dec 31, Jan 1`). Past days are
 * dropped at persist time (`ForecastPersistRun.persistDaily`), leaving `today+2` (`Jan 2`) blank
 * because `DailyColumnSource` never fills `today..today+2` with climate normals, while the
 * HTTP-200 fetch restarted the 10-hour cadence. Both platforms check [shortfall] on every daily
 * fetch and arm [com.weatherwidget.shared.util.SourceRetry.onIncompleteHorizon] silently (no error
 * banner) so the missing day heals on the retry ladder (`20 s → 1 m → 2 m → …`).
 */
object ForecastHorizonCoverage {
    const val LOG_TAG = "FORECAST_INCOMPLETE_HORIZON"

    const val REASON_MIDNIGHT_ROLLOVER = "midnight_rollover"
    const val REASON_SHORT_HORIZON = "short_horizon"

    data class Shortfall(
        val minDate: LocalDate,
        val maxDate: LocalDate,
        val expectedMaxDate: LocalDate,
        val reason: String,
    )

    /**
     * Returns a [Shortfall] when a daily fetch returned non-empty daily rows whose newest date
     * stops before `today + CLIMATE_NORMAL_AFTER_DAYS` (`today + 2`); otherwise null.
     *
     * Hourly-only fetches (`!parts.daily`) and empty daily replies return null (empty replies are
     * handled as failures/quota blocks by the caller).
     */
    fun shortfall(
        daily: List<DailyForecast>,
        parts: ForecastParts,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Shortfall? {
        if (!parts.daily || daily.isEmpty()) return null
        val dates = daily.mapNotNull { runCatching { LocalDate.parse(it.date) }.getOrNull() }
        if (dates.isEmpty()) return null
        val today = PredictionDate.of(nowMs, zone)
        val expectedMax = today.plusDays(DailyColumnSource.CLIMATE_NORMAL_AFTER_DAYS)
        val maxDate = dates.max()
        if (!maxDate.isBefore(expectedMax)) return null
        val minDate = dates.min()
        val reason = if (minDate.isBefore(today)) REASON_MIDNIGHT_ROLLOVER else REASON_SHORT_HORIZON
        return Shortfall(
            minDate = minDate,
            maxDate = maxDate,
            expectedMaxDate = expectedMax,
            reason = reason,
        )
    }

    fun logMessage(sourceId: String, shortfall: Shortfall): String =
        "source=$sourceId min=${shortfall.minDate} max=${shortfall.maxDate} " +
            "expectedMinMax=${shortfall.expectedMaxDate} reason=${shortfall.reason}"
}
