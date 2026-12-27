package com.weatherwidget.data.model

import com.weatherwidget.shared.actuals.BlendContribution

data class HourlyForecast(
    val dateTime: Long,
    val temperature: Float,
    val condition: String,
    val precipProbability: Int? = null,
    val precipAmountMm: Float? = null,
    val cloudCover: Int? = null,
    val source: String? = null,
    val fetchedAt: Long = 0L,
    // Storage-key coordinates, carried so the shared selection logic can collapse same-site
    // fragments (float-keyed rows that GPS jitter splits into per-precision silos). Null for
    // consumers that don't read from the location-keyed tables.
    val locationLat: Double? = null,
    val locationLon: Double? = null,
    /**
     * Cloud cover in the low layer only (roughly below 3 km), where Open-Meteo reports it.
     *
     * Kept separate from [cloudCover] rather than replacing it because the two answer different
     * questions and both have consumers: [cloudCover] is the total column, which is what dims the
     * sun and what the daily condition icon is derived from, while this is what someone standing
     * outside would call the cloudiness, and what the cloud graph draws on every curve.
     */
    val cloudCoverLow: Int? = null,
    /** Cloud cover in the middle layer (roughly 3-8 km), where the provider reports it. */
    val cloudCoverMid: Int? = null,
    /** Cloud cover in the high layer (roughly above 8 km), where the provider reports it. */
    val cloudCoverHigh: Int? = null,
    /**
     * Transport-only provider envelope values used when elapsed hours are re-filed as observations.
     * They are deliberately not added to the large hourly forecast tables; the resulting observation
     * row is the durable record.
     */
    val cloudEnvelopeBaseMeters: Int? = null,
    val cloudEnvelopeTopMeters: Int? = null,
    // Provider visibility (statute miles). Carried in memory from the fetch to the daily fog summary
    // (ForecastMorningFog); not stored per hour. plans/261111-daily-bar-morning-fog.md
    val visibilityMi: Float? = null,
    /**
     * Transport-only: the fetch the stitched rain fields came from, when it differs from [fetchedAt].
     * Rain keeps any pre-hour forecast while temperature follows the 6 h guard, so one stitched row can
     * mix two fetches; the rain graphs judge staleness by this. plans/261113-rain-no-hindcast-any-prior.md
     */
    val precipFetchedAt: Long? = null,
    /**
     * When the provider issued this forecast (NWS `updateTime`), stored. Null for sources that send
     * no issuance time. plans/261114-nws-issuance-time-prior.md
     */
    val issuedAt: Long? = null,
    /**
     * Stored: the last time a fetch checked this row and judged it unchanged without downloading it
     * (Google skips its hour pages when the daily forecast did not move). [fetchedAt] keeps meaning
     * "downloaded at". Only the stale-hour fade reads it ([currentAt]).
     * plans/261128-google-hour-pages-skip-when-daily-unchanged.md
     */
    val confirmedAt: Long? = null,
    /** Transport-only: [confirmedAt] of the row the stitched rain fields came from, beside [precipFetchedAt]. */
    val precipConfirmedAt: Long? = null,
    /** Forecast dew point in Fahrenheit; null when the provider omits dew point (e.g. Silurian) or for pre-migration rows. */
    val dewPointF: Float? = null,
) {
    /**
     * When this forecast was made: the issuance when known (never after the fetch, against clock
     * skew), else the fetch. [SettledForecastPick] judges "before the hour" by this, so two devices
     * holding the same NWS issuance pick alike however late either fetched it.
     */
    val madeAt: Long get() = madeAt(fetchedAt, issuedAt)

    /** When the forecast the rain fields stand on was made. */
    val rainFetchedAt: Long get() = precipFetchedAt ?: madeAt

    /**
     * When this forecast was last known current: [madeAt]'s rule with the latest check (download or
     * [confirmedAt]) in place of the download. The stale-hour fade reads this; the settled pick and
     * forecast history keep [madeAt].
     */
    val currentAt: Long get() = currentAt(fetchedAt, issuedAt, confirmedAt)

    /** [currentAt] of the row the rain fields stand on. */
    val rainCurrentAt: Long get() =
        precipFetchedAt?.let { maxOf(it, precipConfirmedAt ?: 0L) } ?: currentAt

    companion object {
        fun madeAt(fetchedAt: Long, issuedAt: Long?): Long = issuedAt?.coerceAtMost(fetchedAt) ?: fetchedAt

        fun currentAt(fetchedAt: Long, issuedAt: Long?, confirmedAt: Long?): Long {
            val checkedAt = maxOf(fetchedAt, confirmedAt ?: 0L)
            return issuedAt?.coerceAtMost(checkedAt) ?: checkedAt
        }
    }
}

data class DailyForecast(
    val date: String,
    val highTemp: Float?,
    val lowTemp: Float?,
    val condition: String,
    val iconToken: String? = null,
    val precipProbability: Int? = null,
    val precipAmountMm: Float? = null,
    val isClimateNormal: Boolean = false,
    // Read time only, never persisted: a future day with a real low and no real high took its high
    // from the climate normal (PartialForecastDays.fillPartialFutureDays); its bar's top half is green.
    val highIsClimateNormal: Boolean = false,
    // Source this row was produced for, and NWS's native 12-hour daytime/nighttime period rain
    // chances — used as a fallback by the shared daily rain-label selection
    // (DailyRainLabels.resolveDailyLabelPrecip) when hourly rows are missing, keeping desktop and
    // Android identical.
    val source: String? = null,
    val daytimePrecipProbability: Int? = null,
    val nighttimePrecipProbability: Int? = null,
    // What the daily view reads from hourly rows (DailyHourlySummaries), stored on the row so hourly
    // is kept to 72 h only: noon cloud % and the 8am–8pm / 8pm–8am rain maxima.
    val noonCloudPercent: Int? = null,
    val hourlyDayPrecipMax: Int? = null,
    val hourlyNightPrecipMax: Int? = null,
    // Epoch ms of the first hour holding hourlyDayPrecipMax (the daily view's peak-hour label).
    val hourlyDayPrecipPeakAt: Long? = null,
    // Each window's chance of rain in at least one hour (CombinedRainChance), carried with its max.
    // Null before v91 / desktop v43. plans/261117-google-combined-daily-rain-chance.md
    val hourlyDayPrecipCombined: Int? = null,
    val hourlyNightPrecipCombined: Int? = null,
    // The morning's fog from the same hours (ForecastMorningFog): level, burn-off °F, lowest visibility.
    val fogLevel: Int? = null,
    val fogTopTemp: Float? = null,
    val fogVisibilityMi: Float? = null,
    // True when every foggy hour came before sunrise (MorningFog.predawn, drawn petite).
    val fogPredawn: Boolean? = null,
    // Epoch ms of the first clear hour after the morning's fog (MorningFog.clearedAtMs); null before v95 / desktop v47.
    val fogClearedAt: Long? = null,
    // NWS only: epoch ms the day's daytime period ends; a row whose period is over is not stored
    // (DailyForecastWrite). Never persisted.
    val periodEndMs: Long? = null,
    // NWS only: provider's native daily maxTemperature/period high before hourly-max override,
    // preserved alongside highTemp for multi-season accuracy comparison on daily_history.
    // Null for other providers and rows written before Room v94 / desktop v46.
    // plans/261210-nws-daily-high-from-hourly-and-archive-native-max.md
    val nativeDailyHighTemp: Float? = null,
    // Read back only (never written from here): when the stored row was first fetched and when a fetch
    // last confirmed it (`lastConfirmedAt`; an unchanged forecast is stored once and re-stamped). Lets
    // the shown row stand as "yesterday's forecast" (PriorDayForecast) when it has not changed since.
    val fetchedAt: Long? = null,
    val lastConfirmedAt: Long? = null,
) {
    val hourlySummary: com.weatherwidget.shared.util.DailyHourlySummaries.Summary
        get() = com.weatherwidget.shared.util.DailyHourlySummaries.Summary(
            noonCloudPercent, hourlyDayPrecipMax, hourlyNightPrecipMax, hourlyDayPrecipPeakAt,
            dayPrecipCombined = hourlyDayPrecipCombined,
            nightPrecipCombined = hourlyNightPrecipCombined,
            fog = com.weatherwidget.shared.fog.MorningFog.fromColumns(fogLevel, fogTopTemp, fogVisibilityMi, fogPredawn, fogClearedAt),
        )

    fun withHourlySummary(summary: com.weatherwidget.shared.util.DailyHourlySummaries.Summary): DailyForecast = copy(
        noonCloudPercent = summary.noonCloudPercent,
        hourlyDayPrecipMax = summary.dayPrecipMax,
        hourlyNightPrecipMax = summary.nightPrecipMax,
        hourlyDayPrecipPeakAt = summary.dayPrecipPeakAt,
        hourlyDayPrecipCombined = summary.dayPrecipCombined,
        hourlyNightPrecipCombined = summary.nightPrecipCombined,
        fogLevel = summary.fog?.level,
        fogTopTemp = summary.fog?.topTempF,
        fogVisibilityMi = summary.fog?.visibilityMi,
        fogPredawn = com.weatherwidget.shared.fog.MorningFog.predawnColumn(summary.fog),
        fogClearedAt = com.weatherwidget.shared.fog.MorningFog.clearedAtColumn(summary.fog),
    )
}

data class DailyForecastSnapshot(
    val date: String,
    val highTemp: Float?,
    val lowTemp: Float?,
    val condition: String,
    val iconToken: String? = null,
    val precipProbability: Int? = null,
    val precipAmountMm: Float? = null,
    val fetchedAt: Long,
    // Daytime/nighttime period chance from the original forecast — needed so the desktop daily view can
    // keep showing a past day's forecast rain chance (the snapshot is the only precip source for past
    // days, since the live `DailyForecast` list holds only today + future).
    val daytimePrecipProbability: Int? = null,
    val nighttimePrecipProbability: Int? = null,
    /** Same-day high/low the source sent after its cutoff (`forecasts.hindcast*`); past-day fallback only. */
    val hindcastHighTemp: Float? = null,
    val hindcastLowTemp: Float? = null,
    /**
     * When this forecast was last confirmed — what "stale" is judged by: the row's `lastConfirmedAt`.
     * Both platforms store an unchanged forecast once and re-stamp it (DailyForecastWrite), so
     * [fetchedAt] stays the first sighting.
     */
    val lastConfirmedAt: Long = fetchedAt,
)

data class DailyActual(
    val date: String,
    val computedHighTemp: Float,
    val computedLowTemp: Float,
    val condition: String,
    val apiHighTemp: Float? = null,
    val apiLowTemp: Float? = null,
)

/**
 * Describes how the flat vertical-cloud fields on an observation should be interpreted.
 *
 * [dbCode] is an explicit persistence contract shared by Android Room and desktop SQLite. Never
 * persist [ordinal]: enum ordering is an implementation detail and may change independently of the
 * database representation.
 */
enum class CloudVerticalKind(val dbCode: Int) {
    NONE(0),
    PROVIDER_BANDS(10),
    CUMULATIVE_LAYERS(20),
    TOTAL_ENVELOPE(30),
    OTHER(127),
    ;

    companion object {
        fun fromDbCode(dbCode: Int): CloudVerticalKind =
            entries.firstOrNull { it.dbCode == dbCode } ?: OTHER
    }
}

/**
 * A single weather observation, in the pure model layer so [ForecastSnapshot] doesn't depend on the
 * desktop persistence package. The persistence layer maps this to its own entity for storage.
 */
data class ObservationReading(
    val stationId: String,
    val stationName: String,
    val timestamp: Long, // epoch ms
    val temperature: Float, // Fahrenheit
    val condition: String,
    val locationLat: Double,
    val locationLon: Double,
    val distanceKm: Float = 0f,
    val stationType: StationType = StationType.UNKNOWN,
    val maxTempLast24h: Float? = null, // Fahrenheit
    val minTempLast24h: Float? = null, // Fahrenheit
    val api: String,
    val fetchedAt: Long = System.currentTimeMillis(),
    val precipAmountMm: Float? = null,
    val isWebFallback: Boolean = false,
    // Reading failed the upstream QC check (see NwsApi.Observation.qcFailed). Stored and shown
    // in the stations UI for transparency, but excluded from blends and extrema.
    val qcFailed: Boolean = false,
    /**
     * True when this reading came from an actual METAR rather than the ASOS 5-minute feed.
     *
     * `/stations/{id}/observations` interleaves both, distinguishable only by a populated
     * `rawMessage`. The METAR's sky condition is a 30-minute rolling ceilometer assessment; the
     * 5-minute rows are instantaneous single-point samples that flip CLR<->SCT as the beam passes
     * in and out of scattered cloud. They answer different questions, and only the METAR answers
     * "how cloudy is it". See [com.weatherwidget.shared.actuals.MetarCloudBlender].
     *
     * False for every non-NWS row and for rows written before the column existed; those keep
     * resolving by nearest-to-the-hour exactly as before.
     */
    val isMetar: Boolean = false,
    /**
     * Total-column and low-layer cloud cover, 0-100.
     *
     * Nullable because most rows have neither: NWS station observations carry a layer list rather
     * than a percent, and only the Open-Meteo backfill populates these today. A missing value must
     * stay missing — a zero here would be an observation of a clear sky nobody made.
     */
    val cloudCover: Int? = null,
    val cloudCoverLow: Int? = null,
    /**
     * The original raw METAR report string (e.g. `KSJC 231653Z ... RMK ...`), preserved for
     * diagnostics, inspection, and re-parsing. Null when observation did not originate from a METAR.
     */
    val rawMetar: String? = null,
    /** Middle/high graph values when this observation supplies them; null is unknown, never clear. */
    val cloudCoverMid: Int? = null,
    val cloudCoverHigh: Int? = null,
    /** Representative reported base in each graph band, rounded to whole metres. */
    val cloudBaseLowMeters: Int? = null,
    val cloudBaseMidMeters: Int? = null,
    val cloudBaseHighMeters: Int? = null,
    /** Provider-wide vertical envelope, distinct from an independently measured cloud band. */
    val cloudEnvelopeBaseMeters: Int? = null,
    val cloudEnvelopeTopMeters: Int? = null,
    val cloudVerticalKind: CloudVerticalKind = CloudVerticalKind.NONE,
    /** Observed dew point in Fahrenheit; null when unreported or for pre-migration rows (METAR rows also carry it in [rawMetar]). */
    val dewPointF: Float? = null,
)

data class RawFetch(
    val hourly: List<HourlyForecast> = emptyList(),
    /**
     * The issuance's already-elapsed hours when the provider serves them *separately* from
     * [hourly] (NWS: the raw grid, since `/forecast/hourly` starts at the current hour). Providers
     * whose [hourly] already reaches back (Open-Meteo `past_days`, Silurian `include_past`) leave
     * this empty. History-only material for the elapsed-hour backfill; never the live table.
     */
    val elapsedHourly: List<HourlyForecast> = emptyList(),
    /** Optional provider history at its native sub-hour cadence, when provenance permits actuals. */
    val subHourly: List<HourlyForecast> = emptyList(),
    /** Open-Meteo: the next ~3 h of 15-minute precipitation (the nowcast), from the same reply. */
    val nowcast: com.weatherwidget.shared.nowcast.NowcastSeries? = null,
    val daily: List<DailyForecast> = emptyList(),
    val rawObservations: List<ObservationReading> = emptyList(),
    val dailyActuals: Map<String, DailyHistory> = emptyMap(),
    val dailySnapshots: Map<String, List<DailyForecastSnapshot>> = emptyMap(),
    val providerCurrentTemp: Float? = null,
    val providerCurrentCondition: String? = null,
    val providerCurrentObservedAt: Long? = null,
    val providerCurrentCloudCover: Int? = null,
    val providerCurrentCloudCoverLow: Int? = null,
    val providerCurrentCloudCoverMid: Int? = null,
    val providerCurrentCloudCoverHigh: Int? = null,
    /**
     * Forecast products the provider refused until a known time (a per-product daily quota), mapped
     * to that time. The fetch still succeeded for the rest: e.g. Google's `forecast/hours` quota
     * spent while `forecast/days` still answers. Views show only their own product's block.
     */
    val quotaRefused: Map<ForecastProduct, QuotaRefusal> = emptyMap(),
    /**
     * The 429 body when a short-window limit (per minute) refused a later hourly page and the pages
     * before it were kept ([com.weatherwidget.data.remote.RateLimitNotice]): the fetch succeeded, but
     * is bannered as incomplete for a minute.
     */
    val partialRateLimitDetail: String? = null,
    /**
     * Google: the hour pages were skipped because the daily forecast did not move
     * ([com.weatherwidget.data.remote.GoogleHourPaging]); [hourly] is empty and the stored hours
     * that have not started are to be confirmed ([HourlyForecast.confirmedAt]).
     */
    val hourlyConfirmedUnchanged: Boolean = false,
    /** Desktop: the site's cached climate normals by calendar day, for the months view's band. */
    val climateNormals: Map<java.time.MonthDay, Pair<Float, Float>> = emptyMap(),
    /** Desktop: how far back each source's daily history reaches at this site (months view hint). */
    val historyDepths: List<com.weatherwidget.shared.months.SourceDepth> = emptyList(),
)

/** A product refused until [untilMs]; [detail] is the provider's 429 body, for the error page. */
data class QuotaRefusal(val untilMs: Long, val detail: String)

/**
 * The two forecast products a provider can refuse separately, named by the view that shows them.
 * Provider-neutral so renderers never name a provider.
 */
enum class ForecastProduct { HOURLY, DAILY }

/**
 * What to display now, produced by the resolver. The five fields this holds are the only display
 * state in the pipeline; they must come from a single resolution owner, never from a raw fetch.
 */
data class ResolvedView(
    val currentTemp: Float? = null,
    val currentCondition: String? = null,
    val currentObservedAt: Long? = null,
    val appliedDelta: Float? = null,
    val deltaFromYesterday: Float? = null,
    val currentObservedTemp: Float? = null,
    val forecastTempAtObservation: Float? = null,
    val forecastAnchorTimeMs: Long? = null,
)

/** Full snapshot: raw data + resolved display values, for consumers that need both. */
data class ForecastSnapshot(
    /** The source this snapshot holds. Desktop's config moves first on a switch, so the two can differ. */
    val sourceId: String,
    val raw: RawFetch,
    val resolved: ResolvedView,
    /**
     * Day-ago cloud-cover predictions by top-of-hour epoch ms, backing the cloud graph's frozen
     * forecast curve (see `PriorDayCloudForecast`). Empty when the prior-run fetch has not run or
     * failed — the curve then falls back to the live value and marks itself unfrozen, so an empty
     * map degrades the display rather than breaking it.
     */
    val priorDayCloudForecast: Map<Long, Int> = emptyMap(),
    /** Source-isolated low-cloud history by its native timestamps (hourly or sub-hourly). */
    val retroCloudActual: Map<Long, Int> = emptyMap(),
    /**
     * Day-ago mid/high band predictions, from our own hourly snapshots rather than the Previous
     * Runs API, which serves no band data (see `PriorDayBandForecast`). Empty for every source but
     * Open-Meteo, and for hours the app was not running a day beforehand.
     */
    val priorDayBandForecast: Map<Long, com.weatherwidget.shared.graph.CloudBands> = emptyMap(),
    /** Observed low/mid/high layers by native timestamp; provider bands or blended station layers. */
    val retroCloudBands: Map<Long, com.weatherwidget.shared.graph.CloudBands> = emptyMap(),
    /** Dominant station contribution for borrowed cloud actuals. */
    val dominantCloudContribution: BlendContribution? = null,
    /**
     * Every source's live hourly rows at the site, for the desktop header's rain % reserve
     * (`HeaderContent.precipLabels`). Empty where nothing reserves.
     */
    val allSourcesHourly: List<HourlyForecast> = emptyList(),
    /** Archived hours of this source behind the raw observations ([HourlyActualsHistory]). */
    val hourlyActuals: List<HourlyActual> = emptyList(),
    /**
     * Wet radar frames over the site for the stored history (`radar_frames`), read by the daily
     * radar labels and the rain graph's ticks (plans/261129-radar-observed-rain-history.md).
     */
    val radarFrames: List<com.weatherwidget.shared.radar.RadarFrameRow> = emptyList(),
)

sealed class DataStatus {
    data object Loading : DataStatus()
    /**
     * A user-chosen location changed to a site with nothing cached, and its first fetch is in
     * flight. Distinct from [Loading] so the UI can name the place — the confirmation the user who
     * just picked it is waiting for. See `LocationChangePaintPolicy`.
     */
    data class FetchingLocation(val placeName: String) : DataStatus()
    data class Live(val updatedAt: Long) : DataStatus()
    data class Stale(val updatedAt: Long, val reason: StaleReason) : DataStatus()
    data object NoData : DataStatus()
    data class Error(val message: String) : DataStatus()
}

enum class StaleReason { OFFLINE, SOURCE_ERROR }

// Name-based half of [isOfflineException], usable where only the class name survives (e.g. the
// CURRENT_TEMP_STATUS app_logs rows the desktop UI reads back across the process boundary).
fun isOfflineExceptionName(name: String): Boolean =
    name.contains("ConnectException") ||
        name.contains("UnknownHostException") ||
        // Ktor CIO surfaces DNS failure as java.nio.channels.UnresolvedAddressException, whose
        // message is null — the message fallbacks in isOfflineException can never catch it.
        name.contains("UnresolvedAddressException") ||
        name.contains("SocketTimeoutException") ||
        name.contains("NoRouteToHostException") ||
        name.contains("NetworkUnreachableException")

fun isOfflineException(e: Throwable): Boolean {
    if (isOfflineExceptionName(e::class.qualifiedName ?: "")) return true
    val msg = e.message?.lowercase() ?: return false
    return msg.contains("connection refused") ||
        msg.contains("connection timed out") ||
        msg.contains("no route to host") ||
        msg.contains("network is unreachable") ||
        msg.contains("failed to connect") ||
        msg.contains("resolve")
}

fun deriveDataStatus(
    cachePresent: Boolean,
    lastFetchMs: Long?,
    refreshFailed: Boolean,
    failureIsOffline: Boolean,
    now: Long = System.currentTimeMillis(),
): DataStatus {
    if (!cachePresent && !refreshFailed) return DataStatus.Loading
    if (!cachePresent && refreshFailed) return DataStatus.NoData
    val updatedAt = lastFetchMs ?: now
    return if (refreshFailed) {
        val reason = if (failureIsOffline) StaleReason.OFFLINE else StaleReason.SOURCE_ERROR
        DataStatus.Stale(updatedAt, reason)
    } else {
        DataStatus.Live(updatedAt)
    }
}
