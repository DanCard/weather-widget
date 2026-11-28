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
 *   [forecastStaleWhileViewingMs] at ≥ 70 % or on a charger (user, 2026-11-01; Google 4 h since
 *   2026-11-28).
 *
 * Until 2026-10-08 the forecast used the 15 minutes too ("cloud-while-viewing"), which fetched the
 * whole forecast — 3 billed Google `forecast/hours` pages — up to four times an hour per client.
 *
 * Shared by Android and desktop so the two cannot drift.
 */
object ViewingRefreshPolicy {
    const val ACTUALS_STALE_WHILE_VIEWING_MS = 15 * 60 * 1000L

    /** How old a viewed forecast may be at ≥ 70 % or on a charger. */
    const val FORECAST_STALE_WHILE_VIEWING_MS = 2 * 60 * 60 * 1000L

    /**
     * The same for a source with a tight shared quota ([WeatherSource.tightSharedQuota], Google):
     * every fetch spends a small daily quota shared by all devices. User, 2026-11-28, after Google's
     * 100/day ran out: "2 hour staleness moves to 4 hours for metered APIs", then narrowed to Google,
     * the only provider that has refused requests.
     */
    const val TIGHT_QUOTA_FORECAST_STALE_WHILE_VIEWING_MS = 4 * 60 * 60 * 1000L

    /** [FORECAST_STALE_WHILE_VIEWING_MS], or [TIGHT_QUOTA_FORECAST_STALE_WHILE_VIEWING_MS] for a tight-quota [source]. */
    fun forecastStaleWhileViewingMs(source: WeatherSource): Long =
        if (source.tightSharedQuota) TIGHT_QUOTA_FORECAST_STALE_WHILE_VIEWING_MS else FORECAST_STALE_WHILE_VIEWING_MS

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
     */
    fun decide(
        lastActualsAtMs: Long?,
        lastForecastAtMs: Long?,
        forecastIntervalMs: Long?,
        nowMs: Long,
    ): Decision = Decision(
        refreshActuals = lastActualsAtMs == null || nowMs - lastActualsAtMs > ACTUALS_STALE_WHILE_VIEWING_MS,
        refreshForecast = lastForecastAtMs != null && forecastIntervalMs != null &&
            nowMs - lastForecastAtMs >= forecastIntervalMs,
    )

    /** Forecast half of [decide], for paths whose actuals have their own loop (desktop wake). */
    fun forecastDue(lastForecastAtMs: Long?, forecastIntervalMs: Long?, nowMs: Long): Boolean =
        decide(nowMs, lastForecastAtMs, forecastIntervalMs, nowMs).refreshForecast
}
