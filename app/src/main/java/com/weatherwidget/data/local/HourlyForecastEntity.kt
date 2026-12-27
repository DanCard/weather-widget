package com.weatherwidget.data.local

import androidx.room.Entity
import androidx.room.Ignore
import androidx.room.Index

/**
 * The one hourly table: every fetch appends its hours under its own label and never changes a row
 * another fetch wrote (`plans/261101-one-hourly-forecast-table.md`). Which row stands for an hour is
 * [com.weatherwidget.data.model.SettledForecastPick]; [HistorySnapshotRetention] prunes the rest.
 */
@Entity(
    tableName = "hourly_forecasts",
    primaryKeys = ["dateTime", "source", "locationLat", "locationLon", "timestampToGroupPredictions"],
    indices = [Index(value = ["locationLat", "locationLon", "source", "dateTime", "fetchedAt"])],
)
data class HourlyForecastEntity(
    val dateTime: Long, // Epoch ms
    val locationLat: Double,
    val locationLon: Double,
    val temperature: Float, // Temperature in Fahrenheit
    val condition: String, // Weather condition (e.g., "Cloudy", "Rain")
    val source: String, // Database storage: "NWS", "OPEN_METEO", or "Generic". Use WeatherSource.fromId() to convert.
    val precipProbability: Int? = null, // Precipitation probability percentage (0-100)
    val cloudCover: Int? = null, // Total-column cloud cover percentage (0-100)
    val precipAmountMm: Float? = null, // Hourly precipitation amount in millimeters
    val fetchedAt: Long, // When this data was fetched
    // Appended, not slotted next to cloudCover: this entity is built positionally in ~50 test files.
    val cloudCoverLow: Int? = null, // Low-layer only (0-100); what the cloud graph draws
    val cloudCoverMid: Int? = null, // Mid-layer only (0-100)
    val cloudCoverHigh: Int? = null, // High-layer only (0-100)
    // The fetch time. Rows from before 2026-10-24 carry the start of a 4 h / 12 h window.
    val timestampToGroupPredictions: Long = fetchedAt,
    // Provider visibility (statute miles): today's fog still ahead (ForecastMorningFog). v87.
    val visibilityMi: Float? = null,
    // Provider issuance (NWS updateTime); the settled pick compares madeAt. v90.
    val issuedAt: Long? = null,
    // Last time a fetch checked this row and judged it unchanged (Google's skipped hour pages). v92.
    // Only the stale-hour fade reads it (currentAt). plans/261128-google-hour-pages-skip-when-daily-unchanged.md
    val confirmedAt: Long? = null,
    // Forecast dew point in Fahrenheit; null when unreported (e.g. Silurian) or pre-v96. v96.
    val dewPointF: Float? = null,
) {
    /** Same as `HourlyForecast.madeAt`: issuance when known, never after the fetch. */
    val madeAt: Long get() = com.weatherwidget.data.model.HourlyForecast.madeAt(fetchedAt, issuedAt)

    /** Same as `HourlyForecast.currentAt`: [madeAt] or a later check that found the row unchanged. */
    val currentAt: Long get() = com.weatherwidget.data.model.HourlyForecast.currentAt(fetchedAt, issuedAt, confirmedAt)

    /**
     * Not a column: the fetch the stitched rain fields came from, when it differs from [fetchedAt]
     * (`HourlyForecast.precipFetchedAt`). Set by [toEntity]; `copy()` drops it.
     */
    @Ignore
    var precipFetchedAt: Long? = null

    /** Not a column: the rain row's [confirmedAt] (`HourlyForecast.precipConfirmedAt`); `copy()` drops it. */
    @Ignore
    var precipConfirmedAt: Long? = null

    /** When the forecast the rain fields stand on was made. */
    val rainFetchedAt: Long get() = precipFetchedAt ?: madeAt

    /** Same as `HourlyForecast.rainCurrentAt`. */
    val rainCurrentAt: Long get() = precipFetchedAt?.let { maxOf(it, precipConfirmedAt ?: 0L) } ?: currentAt
}

fun HourlyForecastEntity.toHourlyForecast() = com.weatherwidget.data.model.HourlyForecast(
    dateTime = dateTime,
    temperature = temperature,
    condition = condition,
    precipProbability = precipProbability,
    cloudCover = cloudCover,
    cloudCoverLow = cloudCoverLow,
    cloudCoverMid = cloudCoverMid,
    cloudCoverHigh = cloudCoverHigh,
    precipAmountMm = precipAmountMm,
    source = source,
    fetchedAt = fetchedAt,
    locationLat = locationLat,
    locationLon = locationLon,
    visibilityMi = visibilityMi,
    precipFetchedAt = precipFetchedAt,
    issuedAt = issuedAt,
    confirmedAt = confirmedAt,
    precipConfirmedAt = precipConfirmedAt,
    dewPointF = dewPointF,
)

/**
 * Map a stitched [com.weatherwidget.data.model.HourlyForecast] back to an entity for the downstream
 * graph pipeline. Coordinates are always present (they came from a DB row) but fall back to the
 * query centre defensively.
 *
 * Shared by `GraphDataLoader` and `HourlyForecastLoader` deliberately: those two loaders reading the
 * same DB must produce identical rows, and a private per-loader copy of this conversion is exactly
 * the kind of drift that let a 13-day-old coordinate fragment win in one loader and lose in the
 * other (plans/260806-today-column-stale-fragment-delta-opus.md).
 */
fun com.weatherwidget.data.model.HourlyForecast.toEntity(
    fallbackLat: Double,
    fallbackLon: Double,
): HourlyForecastEntity =
    HourlyForecastEntity(
        dateTime = dateTime,
        locationLat = locationLat ?: fallbackLat,
        locationLon = locationLon ?: fallbackLon,
        temperature = temperature,
        condition = condition,
        source = source ?: com.weatherwidget.data.model.WeatherSource.GENERIC_GAP.id,
        precipProbability = precipProbability,
        cloudCover = cloudCover,
        cloudCoverLow = cloudCoverLow,
        cloudCoverMid = cloudCoverMid,
        cloudCoverHigh = cloudCoverHigh,
        precipAmountMm = precipAmountMm,
        fetchedAt = fetchedAt,
        visibilityMi = visibilityMi,
        issuedAt = issuedAt,
        confirmedAt = confirmedAt,
        dewPointF = dewPointF,
    ).also {
        it.precipFetchedAt = precipFetchedAt
        it.precipConfirmedAt = precipConfirmedAt
    }
