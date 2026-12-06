package com.weatherwidget.data.repository

import android.content.Context
import android.content.SharedPreferences
import com.weatherwidget.data.local.LocationMatch

/**
 * Global store for fetch timestamps to avoid requiring a Repository instance
 * in simple contexts like WidgetProviders.
 */
object FetchMetadata {
    private const val PREFS_NAME = "weather_fetch_metadata"
    private const val KEY_LAST_FULL_FETCH = "last_full_fetch_time"
    private const val KEY_LAST_CURRENT_TEMP_FETCH = "last_current_temp_fetch_time"
    private const val KEY_LAST_CURRENT_TEMP_FEED_PREFIX = "last_current_temp_feed_success"
    private const val KEY_LAST_USER_REFRESH = "last_user_refresh_time"
    private const val KEY_LAST_FORECAST_SOURCE_SUCCESS_PREFIX = "last_forecast_source_success"
    private const val KEY_LAST_FORECAST_SOURCE_TRY_PREFIX = "last_forecast_source_try"

    private fun getPrefs(context: Context): SharedPreferences {
        return com.weatherwidget.util.SharedPreferencesUtil.getPrefs(context, PREFS_NAME)
    }

    fun getLastFullFetchTime(context: Context): Long {
        return getPrefs(context).getLong(KEY_LAST_FULL_FETCH, 0L)
    }

    fun setLastFullFetchTime(context: Context, time: Long) {
        getPrefs(context).edit().putLong(KEY_LAST_FULL_FETCH, time).apply()
    }

    fun getLastCurrentTempFetchTime(context: Context): Long {
        return getPrefs(context).getLong(KEY_LAST_CURRENT_TEMP_FETCH, 0L)
    }

    fun setLastCurrentTempFetchTime(context: Context, time: Long) {
        getPrefs(context).edit().putLong(KEY_LAST_CURRENT_TEMP_FETCH, time).apply()
    }

    fun getLastUserRefreshTime(context: Context, key: String? = null): Long {
        val prefKey = if (key != null) "${KEY_LAST_USER_REFRESH}_${key.lowercase()}" else KEY_LAST_USER_REFRESH
        return getPrefs(context).getLong(prefKey, 0L)
    }

    fun setLastUserRefreshTime(context: Context, time: Long, key: String? = null) {
        val editor = getPrefs(context).edit().putLong(KEY_LAST_USER_REFRESH, time)
        if (key != null) {
            editor.putLong("${KEY_LAST_USER_REFRESH}_${key.lowercase()}", time)
        }
        editor.apply()
    }

    /** Clears one source/site user-refresh stamp after a failed fetch so the user can retry without waiting 10 min. */
    fun clearLastUserRefreshTime(context: Context, key: String) {
        getPrefs(context).edit().remove("${KEY_LAST_USER_REFRESH}_${key.lowercase()}").apply()
    }

    /**
     * Last current-temperature fetch for one physical site, quantized the same way the forecast
     * source success key is. The global [getLastCurrentTempFetchTime] is deliberately NOT used as
     * the freshness gate: it is location-agnostic, so a location handoff ~800 m away would inherit
     * the previous site's 5-minute cooldown and skip the refetch the new site needs.
     */
    fun getLastCurrentTempFetchTime(
        context: Context,
        latitude: Double,
        longitude: Double,
    ): Long = getPrefs(context).getLong(currentTempFetchKey(latitude, longitude), 0L)

    fun setLastCurrentTempFetchTime(
        context: Context,
        latitude: Double,
        longitude: Double,
        time: Long,
    ) {
        getPrefs(context).edit()
            .putLong(currentTempFetchKey(latitude, longitude), time)
            .apply()
        // Keep the legacy global marker current for [getLastSuccessfulCheckTimeMs].
        setLastCurrentTempFetchTime(context, time)
    }

    private fun currentTempFetchKey(latitude: Double, longitude: Double): String {
        val lat = LocationMatch.quantize(latitude)
        val lon = LocationMatch.quantize(longitude)
        return "${KEY_LAST_CURRENT_TEMP_FETCH}_${lat}_$lon"
    }

    /**
     * Last successful observation fetch for one actuals [feedId] at one physical site
     * ([com.weatherwidget.shared.util.ViewingActualsRefresh]). Per-feed + per-site so switching
     * sources that share a feed (e.g. NWS and Google borrowing NWS) shares freshness, while
     * switching to a different feed or moving sites does not inherit another feed's/site's stamp.
     */
    fun getLastCurrentTempFeedSuccessTime(
        context: Context,
        feedId: String,
        latitude: Double,
        longitude: Double,
    ): Long = getPrefs(context).getLong(forecastSourceKey(KEY_LAST_CURRENT_TEMP_FEED_PREFIX, feedId, latitude, longitude), 0L)

    fun setLastCurrentTempFeedSuccessTime(
        context: Context,
        feedId: String,
        latitude: Double,
        longitude: Double,
        time: Long,
    ) {
        getPrefs(context).edit()
            .putLong(forecastSourceKey(KEY_LAST_CURRENT_TEMP_FEED_PREFIX, feedId, latitude, longitude), time)
            .apply()
    }

    /**
     * Last non-empty successful forecast response for one provider at one physical site.
     *
     * This is deliberately separate from forecast-row `fetchedAt`: unchanged responses do not rewrite
     * rows, so row timestamps describe content age rather than the age of the latest successful check.
     */
    fun getLastForecastSourceSuccessTime(
        context: Context,
        sourceId: String,
        latitude: Double,
        longitude: Double,
    ): Long = getPrefs(context).getLong(forecastSourceSuccessKey(sourceId, latitude, longitude), 0L)

    fun setLastForecastSourceSuccessTime(
        context: Context,
        sourceId: String,
        latitude: Double,
        longitude: Double,
        time: Long,
    ) {
        getPrefs(context).edit()
            .putLong(forecastSourceSuccessKey(sourceId, latitude, longitude), time)
            .apply()
    }

    private fun forecastSourceSuccessKey(
        sourceId: String,
        latitude: Double,
        longitude: Double,
    ): String = forecastSourceKey(KEY_LAST_FORECAST_SOURCE_SUCCESS_PREFIX, sourceId, latitude, longitude)

    /** Last forecast fetch of one provider at one site, successful or not: its unforced-fetch throttle. */
    fun getLastForecastSourceTryTime(
        context: Context,
        sourceId: String,
        latitude: Double,
        longitude: Double,
    ): Long = getPrefs(context).getLong(forecastSourceKey(KEY_LAST_FORECAST_SOURCE_TRY_PREFIX, sourceId, latitude, longitude), 0L)

    fun setLastForecastSourceTryTime(
        context: Context,
        sourceIds: Collection<String>,
        latitude: Double,
        longitude: Double,
        time: Long,
    ) {
        val editor = getPrefs(context).edit()
        sourceIds.forEach { editor.putLong(forecastSourceKey(KEY_LAST_FORECAST_SOURCE_TRY_PREFIX, it, latitude, longitude), time) }
        editor.apply()
    }

    private fun forecastSourceKey(
        prefix: String,
        sourceId: String,
        latitude: Double,
        longitude: Double,
    ): String {
        val lat = LocationMatch.quantize(latitude)
        val lon = LocationMatch.quantize(longitude)
        return "${prefix}_${sourceId}_${lat}_$lon"
    }

    /**
     * The most recent successful API check of any kind.
     */
    fun getLastSuccessfulCheckTimeMs(context: Context): Long {
        return maxOf(getLastFullFetchTime(context), getLastCurrentTempFetchTime(context))
    }
}
