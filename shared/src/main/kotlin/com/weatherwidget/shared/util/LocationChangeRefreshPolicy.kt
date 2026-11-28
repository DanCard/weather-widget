package com.weatherwidget.shared.util

/**
 * Whether a user-chosen location change refetches the forecast of the source on screen (desktop's
 * daemon, the one fetcher for a picker move or the previous-location toggle). Android needs no rule
 * of its own: its location-change sync is never forced, so each source follows its cadence at the
 * new site (`FullSyncPipeline`).
 *
 * The new site's cached graph is shown at once when it has one ([LocationChangePaintPolicy]); the
 * forecast is refetched only when that site has nothing to draw, or when the displayed source's
 * forecast **at that site** is past the normal background cadence ([ForecastHorizonCadence], 10 h
 * on a charger or at ≥ 70 %). A move is not a look: looking is what [ViewingForecastRefresh] judges
 * (2 h, 4 h metered), on the popup open or a screen that follows. User, 2026-11-28: "Location toggle
 * shouldn't fetch, instead one of the other methods should fetch, such as older than 10 hours, or
 * viewing older than 4 hours."
 *
 * It was every move until 2026-11-21 (NWS refetched at 86 min old on a switch back to Mountain
 * View), then the source-switch limit (2 h at ≥ 70 % or on a charger, else 4 h) until 2026-11-28,
 * which still refetched Google on most Scottsdale ↔ Mountain View toggles. Observations are not
 * decided here; each platform's usual observation freshness still applies.
 * plans/261121-location-change-honours-fresh-cache.md
 */
object LocationChangeRefreshPolicy {
    const val TAG = "LOCATION_CHANGE_REFRESH"

    data class Decision(
        val fetchForecast: Boolean,
        /** The cadence the move was judged by; null = none scheduled now (only a site with nothing to draw fetches). */
        val staleAfterMs: Long?,
        val forecastAgeMs: Long?,
        val drawableCache: Boolean,
    ) {
        fun logLine(sourceIds: String): String =
            "action=${if (fetchForecast) "fetch" else "keep_cache"} source=$sourceIds drawableCache=$drawableCache " +
                "forecastAgeMs=$forecastAgeMs staleAfterMs=$staleAfterMs"
    }

    /**
     * [lastForecastFetchMs]: the displayed source's last fetch at the new site (null when it has none
     * there). [drawableCache]: the new site's cache is what the screen now shows. [cadenceMs]: the
     * background cadence now (`ForecastHorizonCadence.intervalMs`).
     */
    fun decide(
        drawableCache: Boolean,
        lastForecastFetchMs: Long?,
        nowMs: Long,
        cadenceMs: Long?,
    ): Decision {
        val age = lastForecastFetchMs?.let { nowMs - it }
        val fetch = !drawableCache || age == null || (cadenceMs != null && age >= cadenceMs)
        return Decision(fetch, cadenceMs, age, drawableCache)
    }
}
