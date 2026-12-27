package com.weatherwidget.data.local.desktop

import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.CloudVerticalKind

data class DesktopObservationEntity(
    val stationId: String,
    val stationName: String,
    val timestamp: Long,
    val temperature: Float,
    val condition: String,
    val locationLat: Double,
    val locationLon: Double,
    val distanceKm: Float = 0f,
    val stationType: StationType = StationType.UNKNOWN,
    val fetchedAt: Long = System.currentTimeMillis(),
    val maxTempLast24h: Float? = null,
    val minTempLast24h: Float? = null,
    val api: String,
    val precipAmountMm: Float? = null,
    val isWebFallback: Boolean = false,
    val qcFailed: Boolean = false,
    val cloudCover: Int? = null,
    val cloudCoverLow: Int? = null,
    // Actual METAR vs the interleaved ASOS 5-minute row; the cloud blend prefers METARs.
    val isMetar: Boolean = false,
    val rawMetar: String? = null,
    val cloudCoverMid: Int? = null,
    val cloudCoverHigh: Int? = null,
    val cloudBaseLowMeters: Int? = null,
    val cloudBaseMidMeters: Int? = null,
    val cloudBaseHighMeters: Int? = null,
    val cloudEnvelopeBaseMeters: Int? = null,
    val cloudEnvelopeTopMeters: Int? = null,
    val cloudVerticalKind: CloudVerticalKind = CloudVerticalKind.NONE,
    val dewPointF: Float? = null,
)

fun DesktopObservationEntity.toReading() = ObservationReading(
    stationId = stationId,
    stationName = stationName,
    timestamp = timestamp,
    temperature = temperature,
    condition = condition,
    locationLat = locationLat,
    locationLon = locationLon,
    distanceKm = distanceKm,
    stationType = stationType,
    maxTempLast24h = maxTempLast24h,
    minTempLast24h = minTempLast24h,
    api = api,
    fetchedAt = fetchedAt,
    precipAmountMm = precipAmountMm,
    isWebFallback = isWebFallback,
    qcFailed = qcFailed,
    cloudCover = cloudCover,
    cloudCoverLow = cloudCoverLow,
    isMetar = isMetar,
    rawMetar = rawMetar,
    cloudCoverMid = cloudCoverMid,
    cloudCoverHigh = cloudCoverHigh,
    cloudBaseLowMeters = cloudBaseLowMeters,
    cloudBaseMidMeters = cloudBaseMidMeters,
    cloudBaseHighMeters = cloudBaseHighMeters,
    cloudEnvelopeBaseMeters = cloudEnvelopeBaseMeters,
    cloudEnvelopeTopMeters = cloudEnvelopeTopMeters,
    cloudVerticalKind = cloudVerticalKind,
    dewPointF = dewPointF,
)

fun ObservationReading.toEntity(fetchedAt: Long) = DesktopObservationEntity(
    stationId = stationId,
    stationName = stationName,
    timestamp = timestamp,
    temperature = temperature,
    condition = condition,
    locationLat = locationLat,
    locationLon = locationLon,
    distanceKm = distanceKm,
    stationType = stationType,
    fetchedAt = fetchedAt,
    maxTempLast24h = maxTempLast24h,
    minTempLast24h = minTempLast24h,
    api = api,
    precipAmountMm = precipAmountMm,
    isWebFallback = isWebFallback,
    qcFailed = qcFailed,
    cloudCover = cloudCover,
    cloudCoverLow = cloudCoverLow,
    isMetar = isMetar,
    rawMetar = rawMetar,
    cloudCoverMid = cloudCoverMid,
    cloudCoverHigh = cloudCoverHigh,
    cloudBaseLowMeters = cloudBaseLowMeters,
    cloudBaseMidMeters = cloudBaseMidMeters,
    cloudBaseHighMeters = cloudBaseHighMeters,
    cloudEnvelopeBaseMeters = cloudEnvelopeBaseMeters,
    cloudEnvelopeTopMeters = cloudEnvelopeTopMeters,
    cloudVerticalKind = cloudVerticalKind,
    dewPointF = dewPointF,
)

/** A persistent app-log row (desktop analogue of the Android app_logs table). */
data class DesktopLogEntity(
    val timestamp: Long, // epoch ms
    val level: String,
    val tag: String,
    val message: String,
)

/**
 * Slim projection of a `forecasts` row — just the columns the accuracy calculator needs to match a
 * forecast to its actual and compute the error.
 */
data class DesktopForecastRow(
    val targetDate: Long,
    val dateOfPrediction: Long,
    val source: String,
    val highTemp: Float?,
    val lowTemp: Float?,
    val fetchedAt: Long,
    // Display payloads — only populated by reads that need them (forecast-only-row writer);
    // accuracy/evolution consumers leave the defaults.
    val condition: String = "",
    val precipAmountMm: Float? = null,
    val isClimateNormal: Boolean = false,
    // Filled by getForecastFetchesInRange (DailyHistoryRun reads); other reads leave the defaults.
    val locationLat: Double? = null,
    val locationLon: Double? = null,
    val lastConfirmedAt: Long? = null,
    val precipProbability: Int? = null,
    val daytimePrecipProbability: Int? = null,
    val nighttimePrecipProbability: Int? = null,
    val hourlyDayPrecipMax: Int? = null,
    val hourlyNightPrecipMax: Int? = null,
    val hourlyDayPrecipCombined: Int? = null,
    val hourlyNightPrecipCombined: Int? = null,
    val nativeDailyHighTemp: Float? = null,
)

data class DesktopStationCacheEntity(
    val cacheKey: String,
    val stations: String,
    val updatedAt: Long,
)

data class CurrentTempStatus(
    val timestamp: Long,
    val ok: Boolean,
    val message: String
)
