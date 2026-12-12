package com.weatherwidget.shared.util

import com.weatherwidget.data.model.WeatherSource

/**
 * How old the source a user toggles to may be before the toggle refreshes it, in the daily view and
 * in every hourly view (temperature, cloud, rain) alike: the viewing limit
 * ([ViewingRefreshPolicy.forecastStaleWhileViewingMs]: 1 hour on a charger, 2 hours at ≥ 70 % off
 * a charger, 4 for Google) at ≥ 70 % or on a charger, otherwise 4 hours. The refresh is a full
 * (LONG) fetch, like every other (`ForecastHorizonCadence`).
 *
 * A source with nothing to draw still fetches at once — that arm is the platforms' own
 * (Android `SourceStalenessProbe`, desktop's no-cache launch action).
 *
 * It was 15 minutes, written when every source was free: toggling through sources refetched each
 * one, and with Google billed per request three toggles cost nine `forecast/hours` pages
 * (2026-10-08). A battery below 70 % keeps 4 h, not the cadence's 24 h: the user asked to see this
 * source. That 4 h is its own constant ([LOW_BATTERY_STALE_MS]): it used to borrow the screen-on
 * background interval, which became 8 h on 2026-11-05 without changing what a toggle does.
 *
 * Shared by Android and desktop so the two cannot drift.
 */
object SourceToggleRefreshPolicy {
    /** How old a toggled-to source may be below 70 % and off a charger. */
    const val LOW_BATTERY_STALE_MS = 4 * 60 * 60 * 1000L

    fun staleMs(isHighBattery: Boolean, source: WeatherSource, isCharging: Boolean = false): Long =
        if (isHighBattery) {
            ViewingRefreshPolicy.forecastStaleWhileViewingMs(source, isCharging = isCharging)
        } else {
            maxOf(LOW_BATTERY_STALE_MS, ViewingRefreshPolicy.forecastStaleWhileViewingMs(source, isCharging = isCharging))
        }
}
