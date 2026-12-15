package com.weatherwidget.data.local

import androidx.room.Entity
import androidx.room.Index

/**
 * Daily high/low temperature extremes per (date, source, location).
 *
 * Rows prefer official provider-supplied extremes when available and otherwise fall back
 * to the highest and lowest stored observations for that local day.
 */
@Entity(
    tableName = "daily_history",
    primaryKeys = ["date", "source", "locationLat", "locationLon"],
    indices = [
        Index(value = ["date", "locationLat", "locationLon"]),
    ],
)
data class DailyHistoryEntity(
    val date: Long,             // UTC midnight epoch millis (e.g., 2026-03-18T00:00:00Z)
    val source: String,         // WeatherSource.id (NWS, OPEN_METEO, etc.)
    val locationLat: Double,
    val locationLon: Double,
    // Blended extreme from the IDW observation pipeline ("Location actual"). Null for forecast-only
    // rows (DailyHistoryWriter.FORECAST_ONLY_ROW): sources with no actuals product never fabricate
    // observations, so the null IS the "no actuals" marker and accuracy/scoring code must skip them.
    val computedHighTemp: Float?, // °F
    val computedLowTemp: Float?,  // °F
    val condition: String,
    val updatedAt: Long,        // epoch ms, used for cleanup
    val precipAmountMm: Float? = null, // Daily observed precipitation amount in mm (total)
    val precipDayMm: Float? = null, // Daytime (8AM-8PM) observed precipitation in mm
    val precipNightMm: Float? = null, // Observed mm over the night starting on this date (8PM to next 8AM)
    // Resolved (as-displayed) forecast rain chance %, snapshotted while the day was current so
    // history replays what the widget showed instead of NWS's raw 6am/6pm period fields (see
    // DailyRainLabels.resolveDailyLabelPrecip). Null for rows written before this feature.
    val forecastDayPrecipChance: Int? = null,
    val forecastNightPrecipChance: Int? = null,
    // Frozen forecast-overlay values (yellow accuracy bar) and noon cloud %, snapshotted while the
    // day was current so the daily bar view can render past days from this row alone (see
    // DailyHistoryFreeze). High/low move as a unit. Null for rows written before this feature.
    val forecastHighTemp: Float? = null,
    val forecastLowTemp: Float? = null,
    val forecastPrecipAmountMm: Float? = null,
    val noonCloudPercent: Int? = null,
    val apiHighTemp: Float? = null,  // °F — API-reported observed high; null when source provides no native actuals
    val apiLowTemp: Float? = null,   // °F — API-reported observed low; null when source provides no native actuals
    // Which station produced apiHighTemp/apiLowTemp, when they came from station observations
    // (NWS via StationDailyExtremes). Null for sources whose api actuals are a gridded product
    // and for rows written before v59. Legacy Open-Meteo model rows are removed by cleanup.
    val apiStationId: String? = null,
    val apiStationDistanceKm: Float? = null,
    // Where the NWS actuals on this row came from — see DailyActualsSource. Doubles as the marker
    // that a past day has been resolved, which is what freezes its blend against later recomputes.
    // Null for non-NWS rows and for rows written before v60.
    val actualsSource: String? = null,
    // Which code path last wrote this row — see DailyHistoryWriter. Diagnostic only.
    val lastWriter: String? = null,
    // When the blended high/low was reached (epoch ms); moves with computedHigh/LowTemp. A past
    // day's forecast overlay is settled to the last forecast fetched before it — see
    // ForecastOverlaySettle. Null for forecast-only rows and rows written before v72.
    val computedHighAt: Long? = null,
    val computedLowAt: Long? = null,
    // Frozen "yesterday's forecast" (left bar of a past day's triple bar): low from the newest fetch
    // before 07:00 the previous day, high from the newest before 17:00 — see PriorDayForecast.
    // Null when no fetch preceded the cutoff, and for rows written before v73.
    val priorForecastHighTemp: Float? = null,
    val priorForecastLowTemp: Float? = null,
    // The provider's observed morning fog (ObservedMorningFog): level, burn-off °F, lowest visibility.
    // Null = not computed; level 0 = no fog. v86. plans/261111-daily-bar-morning-fog.md
    val observedFogLevel: Int? = null,
    val observedFogTopTemp: Float? = null,
    val observedFogVisibilityMi: Float? = null,
    // True when every foggy report came before sunrise (drawn petite). v88.
    val observedFogPredawn: Boolean? = null,
    // Epoch ms of the first clear report after the morning's observed fog. v95.
    val observedFogClearedAt: Long? = null,
    /**
     * The hour (epoch ms) [forecastDayPrecipChance] peaked: frozen with it as a pair, so a past day
     * keeps its peak-hour label. Null for rows frozen before the column (Room 89 / desktop v41).
     * plans/261113-today-rain-peak-never-hidden.md
     */
    val forecastDayPrecipPeakAt: Long? = null,
    /**
     * NWS's native daily `MaxT` paired with [forecastHighTemp] (same-day) and
     * [priorForecastHighTemp] (yesterday's forecast), archived so multi-season accuracy of NWS
     * hourly-max vs native `MaxT` can be evaluated across 18 months. Null for non-NWS rows and rows
     * written before Room v94 / desktop v46.
     * plans/261210-nws-daily-high-from-hourly-and-archive-native-max.md
     */
    val nativeDailyHighTemp: Float? = null,
    val priorNativeDailyHighTemp: Float? = null,
)

fun DailyHistoryEntity.toDailyHistory() = com.weatherwidget.data.model.DailyHistory(
    date = date,
    source = source,
    locationLat = locationLat,
    locationLon = locationLon,
    computedHighTemp = computedHighTemp,
    computedLowTemp = computedLowTemp,
    condition = condition,
    updatedAt = updatedAt,
    precipAmountMm = precipAmountMm,
    precipDayMm = precipDayMm,
    precipNightMm = precipNightMm,
    forecastDayPrecipChance = forecastDayPrecipChance,
    forecastNightPrecipChance = forecastNightPrecipChance,
    forecastHighTemp = forecastHighTemp,
    forecastLowTemp = forecastLowTemp,
    forecastPrecipAmountMm = forecastPrecipAmountMm,
    noonCloudPercent = noonCloudPercent,
    apiHighTemp = apiHighTemp,
    apiLowTemp = apiLowTemp,
    apiStationId = apiStationId,
    apiStationDistanceKm = apiStationDistanceKm,
    actualsSource = actualsSource,
    lastWriter = lastWriter,
    computedHighAt = computedHighAt,
    computedLowAt = computedLowAt,
    priorForecastHighTemp = priorForecastHighTemp,
    priorForecastLowTemp = priorForecastLowTemp,
    observedFogLevel = observedFogLevel,
    observedFogTopTemp = observedFogTopTemp,
    observedFogVisibilityMi = observedFogVisibilityMi,
    observedFogPredawn = observedFogPredawn,
    observedFogClearedAt = observedFogClearedAt,
    forecastDayPrecipPeakAt = forecastDayPrecipPeakAt,
    nativeDailyHighTemp = nativeDailyHighTemp,
    priorNativeDailyHighTemp = priorNativeDailyHighTemp,
)

fun com.weatherwidget.data.model.DailyHistory.toEntity() = DailyHistoryEntity(
    date = date,
    source = source,
    locationLat = locationLat,
    locationLon = locationLon,
    computedHighTemp = computedHighTemp,
    computedLowTemp = computedLowTemp,
    condition = condition,
    updatedAt = updatedAt,
    precipAmountMm = precipAmountMm,
    precipDayMm = precipDayMm,
    precipNightMm = precipNightMm,
    forecastDayPrecipChance = forecastDayPrecipChance,
    forecastNightPrecipChance = forecastNightPrecipChance,
    forecastHighTemp = forecastHighTemp,
    forecastLowTemp = forecastLowTemp,
    forecastPrecipAmountMm = forecastPrecipAmountMm,
    noonCloudPercent = noonCloudPercent,
    apiHighTemp = apiHighTemp,
    apiLowTemp = apiLowTemp,
    apiStationId = apiStationId,
    apiStationDistanceKm = apiStationDistanceKm,
    actualsSource = actualsSource,
    lastWriter = lastWriter,
    computedHighAt = computedHighAt,
    computedLowAt = computedLowAt,
    priorForecastHighTemp = priorForecastHighTemp,
    priorForecastLowTemp = priorForecastLowTemp,
    observedFogLevel = observedFogLevel,
    observedFogTopTemp = observedFogTopTemp,
    observedFogVisibilityMi = observedFogVisibilityMi,
    observedFogPredawn = observedFogPredawn,
    observedFogClearedAt = observedFogClearedAt,
    forecastDayPrecipPeakAt = forecastDayPrecipPeakAt,
    nativeDailyHighTemp = nativeDailyHighTemp,
    priorNativeDailyHighTemp = priorNativeDailyHighTemp,
)
