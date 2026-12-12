package com.weatherwidget.shared.util

import com.weatherwidget.data.model.WeatherSource

/**
 * What to refresh while the user is looking at the app (screen on: Android's graph render, desktop's
 * screen-on observation loop). User's rule, 2026-10-08:
 *
 * - **Current temp / actuals** of the viewed source refresh once older than
 *   [ACTUALS_STALE_WHILE_VIEWING_MS]. That is what the 15 minutes was always for.
 * - **The forecast** refreshes only once it is due by the normal background cadence — never sooner
 *   because the screen is on: Android cannot tell which widget is on screen. A tap or an opened popup
 *   is the one known look; [ViewingForecastRefresh] holds that source to
 *   [forecastStaleWhileViewingMs] (1 h on a charger, 2 h at ≥ 70 % off a charger, 4 h for Google;
 *   user, 2026-11-01, 2026-11-28, 2026-12-11).
 *
 * Until 2026-10-08 the forecast used the 15 minutes too ("cloud-while-viewing"), which fetched the
 * whole forecast — 3 billed Google `forecast/hours` pages — up to four times an hour per client.
 *
 * Shared by Android and desktop so the two cannot drift.
 */
object ViewingRefreshPolicy {
    const val ACTUALS_STALE_WHILE_VIEWING_MS = 15 * 60 * 1000L

    /** Strictly above this battery percent (i.e. 36–69 %) an interaction refreshes viewed actuals hourly. */
    const val ACTUALS_LOW_BATTERY_MIN_PERCENT = 35

    /** Interaction actuals staleness threshold on battery 36–69 % (1 hour). */
    const val ACTUALS_LOW_BATTERY_STALE_MS = 60 * 60 * 1000L

    /** Wait after a viewing actuals request before retrying the same source on a subsequent tap. */
    const val ACTUALS_RETRY_COOLDOWN_MS = 15 * 60 * 1000L

    /**
     * Unified battery-aware staleness threshold for interaction-triggered actuals refreshes
     * ([ViewingActualsRefresh]), shared across Android and desktop:
     * - Charging (plugged in): 10 minutes
     * - Battery ≥ 70 %: 20 minutes
     * - Battery 36–69 % (> 35 %): 60 minutes (1 hour)
     * - Battery ≤ 35 %: null (no automatic interaction actuals fetch)
     */
    fun actualsStaleWhileViewingMs(isCharging: Boolean, batteryLevel: Int): Long? = when {
        isCharging -> CurrentTempCadence.CHARGING_SCREEN_ON_MINUTES * 60_000L
        batteryLevel >= BatteryTier.SCREEN_ON_OBSERVATION_MIN_BATTERY_PERCENT ->
            CurrentTempCadence.BATTERY_SCREEN_ON_MINUTES * 60_000L
        batteryLevel > ACTUALS_LOW_BATTERY_MIN_PERCENT -> ACTUALS_LOW_BATTERY_STALE_MS
        else -> null
    }

    /** How old a viewed non-metered forecast may be while charging (plugged in and interacted with). */
    const val CHARGING_FORECAST_STALE_WHILE_VIEWING_MS = 60 * 60 * 1000L

    /** How old a viewed forecast may be at ≥ 70 % off a charger. */
    const val FORECAST_STALE_WHILE_VIEWING_MS = 2 * 60 * 60 * 1000L

    /**
     * The same for a source with a tight shared quota ([WeatherSource.tightSharedQuota], Google):
     * every fetch spends a small daily quota shared by all devices. User, 2026-11-28, after Google's
     * 100/day ran out: "2 hour staleness moves to 4 hours for metered APIs", then narrowed to Google,
     * the only provider that has refused requests.
     */
    const val TIGHT_QUOTA_FORECAST_STALE_WHILE_VIEWING_MS = 4 * 60 * 60 * 1000L

    /**
     * [CHARGING_FORECAST_STALE_WHILE_VIEWING_MS] (1 h) on a charger, [FORECAST_STALE_WHILE_VIEWING_MS]
     * (2 h) off a charger at ≥ 70 %, or [TIGHT_QUOTA_FORECAST_STALE_WHILE_VIEWING_MS] (4 h) for a
     * tight-quota [source] (Google) either way.
     */
    fun forecastStaleWhileViewingMs(source: WeatherSource, isCharging: Boolean = false): Long = when {
        source.tightSharedQuota -> TIGHT_QUOTA_FORECAST_STALE_WHILE_VIEWING_MS
        isCharging -> CHARGING_FORECAST_STALE_WHILE_VIEWING_MS
        else -> FORECAST_STALE_WHILE_VIEWING_MS
    }

    /** The wait after a viewing fetch request: a failure records no fetch, so it would otherwise retry on every look. */
    const val FORECAST_RETRY_COOLDOWN_MS = 15 * 60 * 1000L

    data class Decision(val refreshActuals: Boolean, val refreshForecast: Boolean) {
        val any: Boolean get() = refreshActuals || refreshForecast
    }

    /**
     * @param lastActualsAtMs last current-temp/actuals fetch for the viewed source; null = never.
     * @param lastForecastAtMs last forecast fetch for the viewed source. Null is **not** due: "no
     *   forecast yet" belongs to the missing-data paths, and treating it as due would fetch on every
     *   paint of a source with nothing to show.
     * @param forecastIntervalMs the normal cadence now; null when nothing is scheduled.
     * @param actualsStaleMs actuals staleness threshold; null disables actuals refresh (e.g. battery cutoff).
     */
    fun decide(
        lastActualsAtMs: Long?,
        lastForecastAtMs: Long?,
        forecastIntervalMs: Long?,
        nowMs: Long,
        actualsStaleMs: Long? = ACTUALS_STALE_WHILE_VIEWING_MS,
    ): Decision = Decision(
        refreshActuals = actualsStaleMs != null && (lastActualsAtMs == null || nowMs - lastActualsAtMs > actualsStaleMs),
        refreshForecast = lastForecastAtMs != null && forecastIntervalMs != null &&
            nowMs - lastForecastAtMs >= forecastIntervalMs,
    )

    /** Forecast half of [decide], for paths whose actuals have their own loop (desktop wake). */
    fun forecastDue(lastForecastAtMs: Long?, forecastIntervalMs: Long?, nowMs: Long): Boolean =
        decide(nowMs, lastForecastAtMs, forecastIntervalMs, nowMs).refreshForecast
}
