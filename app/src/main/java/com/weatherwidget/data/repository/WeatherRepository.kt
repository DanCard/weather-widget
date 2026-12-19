package com.weatherwidget.data.repository

import android.content.Context
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.ForecastDao
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastDao
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.local.ObservationRangeRead
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.data.remote.OpenMeteoApi
import com.weatherwidget.data.remote.WeatherApi
import com.weatherwidget.shared.util.TemperatureInterpolator
import com.weatherwidget.widget.ForecastFetchContext
import com.weatherwidget.widget.WidgetStateManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.LocalDate
import java.time.LocalDateTime
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class WeatherRepository
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val forecastRepository: ForecastRepository,
        private val currentTempRepository: CurrentTempRepository,
        private val forecastDao: ForecastDao,
        private val appLogDao: AppLogDao,
        private val observationRepository: ObservationRepository,
    ) {
        suspend fun getWeatherData(
            latitude: Double,
            longitude: Double,
            forceRefresh: Boolean = false,
            networkAllowed: Boolean = true,
            targetSourceId: String? = null,
            fetchContext: ForecastFetchContext? = null,
            requestedAtMs: Long = 0L,
        ): Result<List<ForecastEntity>> {
            return forecastRepository.getWeatherData(
                latitude, longitude, forceRefresh, networkAllowed, targetSourceId, fetchContext, requestedAtMs
            )
        }

        /** [ForecastRepository.settleClimateNormals]: run in parallel with a sync, never before its paint. */
        suspend fun settleClimateNormals(latitude: Double, longitude: Double, reason: String): Boolean =
            forecastRepository.settleClimateNormals(latitude, longitude, reason)

        /** Runs actuals follow-ups deferred from a `PAINT_FIRST` fetch, inside `TargetedForecastSyncRun.runTail`. */
        internal suspend fun runDeferredFollowUps(
            latitude: Double,
            longitude: Double,
            followUps: Set<com.weatherwidget.data.remote.SourceFetchTable.FollowUp>,
        ) = forecastRepository.runDeferredFollowUps(latitude, longitude, followUps)

        suspend fun refreshCurrentTemperature(
            latitude: Double,
            longitude: Double,
            source: WeatherSource? = null,
            reason: String = "unspecified",
            forceRefresh: Boolean = false,
            onEnrichmentsReady: ((suspend () -> Boolean) -> Unit)? = null,
        ): Result<Int> {
            return currentTempRepository.refreshCurrentTemperature(
                latitude, longitude, source, reason, forceRefresh, onEnrichmentsReady,
            )
        }

        suspend fun getCachedDataBySource(latitude: Double, longitude: Double, source: WeatherSource) = 
            forecastRepository.getCachedDataBySource(latitude, longitude, source)
            
        suspend fun getForecastForDate(date: Long, latitude: Double, longitude: Double) =
            forecastRepository.getForecastForDate(date, latitude, longitude)

        suspend fun getForecastForDateBySource(date: Long, latitude: Double, longitude: Double, source: WeatherSource) =
            forecastRepository.getForecastForDateBySource(date, latitude, longitude, source)

        suspend fun getForecastsInRange(startDate: Long, endDate: Long, latitude: Double, longitude: Double) =
            forecastRepository.getForecastsInRange(startDate, endDate, latitude, longitude)

        suspend fun getAllForecastsInRange(startDate: Long, endDate: Long, latitude: Double, longitude: Double) =
            forecastRepository.getAllForecastsInRange(startDate, endDate, latitude, longitude)

        suspend fun getAllForecastsInRangeForSources(startDate: Long, endDate: Long, latitude: Double, longitude: Double, sources: List<String>) =
            forecastRepository.getAllForecastsInRangeForSources(startDate, endDate, latitude, longitude, sources)

        suspend fun getLatestForecastsInRange(startDate: Long, endDate: Long, latitude: Double, longitude: Double) =
            forecastRepository.getLatestForecastsInRange(startDate, endDate, latitude, longitude)

        suspend fun getLatestForecastsInRangeForSources(startDate: Long, endDate: Long, latitude: Double, longitude: Double, sources: List<String>) =
            forecastRepository.getLatestForecastsInRangeForSources(startDate, endDate, latitude, longitude, sources)

        suspend fun getLatestLocation(): Pair<Double, Double>? = 
            forecastDao.getLatestWeather()?.let { it.locationLat to it.locationLon }

        val lastNetworkFetchTimeMs: Long get() = FetchMetadata.getLastFullFetchTime(context)
        val lastSuccessfulCheckTimeMs: Long get() = FetchMetadata.getLastSuccessfulCheckTimeMs(context)

        suspend fun getHistoricalNormalsByMonthDay(latitude: Double, longitude: Double) = 
            forecastRepository.getHistoricalNormalsByMonthDay(latitude, longitude)

        @androidx.annotation.VisibleForTesting
        internal suspend fun saveForecastSnapshot(
            weatherForecasts: List<ForecastEntity>,
            latitude: Double,
            longitude: Double,
            sourceId: String,
            lastConfirmedAt: Long = forecastRepository.clock(),
            nowMs: Long = forecastRepository.clock(),
            userRefresh: Boolean = false,
        ) = forecastRepository.saveForecastSnapshot(weatherForecasts, latitude, longitude, sourceId, lastConfirmedAt, nowMs, userRefresh)
        
        /** See [ForecastRepository.fetchSourceOnDemand]. */
        suspend fun fetchSourceOnDemand(
            latitude: Double,
            longitude: Double,
            source: WeatherSource,
            request: com.weatherwidget.data.remote.HourlyOnDemand.Request?,
            userRefresh: Boolean = false,
        ): Boolean = forecastRepository.fetchSourceOnDemand(latitude, longitude, source, request, userRefresh)

        @androidx.annotation.VisibleForTesting
        internal suspend fun fetchFromNws(latitude: Double, longitude: Double) = 
            forecastRepository.fetchFromNws(latitude, longitude)
            
        suspend fun backfillNwsObservationsIfNeeded(
            latitude: Double,
            longitude: Double,
            sourcesServed: Collection<WeatherSource>,
            reason: String,
        ): com.weatherwidget.shared.observations.NwsGapFillRun.Result? =
            observationRepository.backfillNwsObservationsIfNeeded(latitude, longitude, sourcesServed, reason)
        internal suspend fun backfillRecentNwsObservations(
            latitude: Double,
            longitude: Double,
            lookbackHours: Long,
        ) = observationRepository.backfillRecentNwsObservations(latitude, longitude, lookbackHours)

        internal fun blendRecomputeHost(
            latitude: Double,
            longitude: Double,
        ): com.weatherwidget.shared.actuals.DailyBlendRecomputeRun.Host =
            observationRepository.blendRecomputeHost(latitude, longitude)

        internal suspend fun getDailyHistoryInRange(
            startDate: Long,
            endDate: Long,
            latitude: Double,
            longitude: Double,
        ): List<com.weatherwidget.data.model.DailyHistory> =
            observationRepository.getDailyHistoryInRange(startDate, endDate, latitude, longitude)

        suspend fun recomputeDailyExtremesFromStoredObservations(
            latitude: Double,
            longitude: Double,
            startDate: LocalDate,
            endDateInclusive: LocalDate,
            force: Boolean = false,
        ) = observationRepository.recomputeDailyExtremesFromStoredObservations(
            latitude,
            longitude,
            startDate,
            endDateInclusive,
            force,
        )
        suspend fun getObservationsInRange(
            startTimestamp: Long,
            endTimestamp: Long,
            latitude: Double,
            longitude: Double,
            /** See [ObservationDao.readObservationsInRange]; null reads every api. */
            apis: Collection<String>?,
        ): List<ObservationEntity> =
            forecastRepository.getObservationsInRange(startTimestamp, endTimestamp, latitude, longitude, apis)

        /** [getObservationsInRange] plus freshness diagnostics; see [ObservationDao.readObservationsInRange]. */
        suspend fun readObservationsInRange(
            startTimestamp: Long,
            endTimestamp: Long,
            latitude: Double,
            longitude: Double,
            apis: Collection<String>?,
        ): ObservationRangeRead =
            forecastRepository.readObservationsInRange(startTimestamp, endTimestamp, latitude, longitude, apis)
        suspend fun getDailyActualsWithLiveToday(
            latitude: Double,
            longitude: Double,
            hourlyForecasts: List<HourlyForecastEntity>,
            activeSourceList: List<String>,
            lookbackDays: Long = DailyActualsStore.DEFAULT_LOOKBACK_DAYS,
        ): com.weatherwidget.widget.DailyActualsBySource =
            observationRepository.getDailyActualsWithLiveToday(latitude, longitude, hourlyForecasts, activeSourceList, lookbackDays)
        /** Provisional startup actuals: stored rows only, no blend. See [DailyActualsStore.getDailyActualsStored]. */
        suspend fun getDailyActualsStored(
            latitude: Double,
            longitude: Double,
            activeSourceList: List<String>,
        ): com.weatherwidget.widget.DailyActualsBySource =
            observationRepository.getDailyActualsStored(latitude, longitude, activeSourceList)
        suspend fun getMainObservationsWithComputedNwsBlend(
            latitude: Double,
            longitude: Double,
            sinceMs: Long,
        ) = observationRepository.getMainObservationsWithComputedNwsBlend(latitude, longitude, sinceMs)
        suspend fun getRecentObservations(sinceMs: Long) = observationRepository.getRecentObservations(sinceMs)

        /** After every fetch: the rain-chance freeze and yesterday's forecast-only rows (DailyHistoryRun.afterFetch). */
        suspend fun dailyHistoryAfterFetch(latitude: Double, longitude: Double) =
            forecastRepository.dailyHistoryAfterFetch(latitude, longitude)

        /** [ForecastRepository.nextForecastDue]. */
        suspend fun nextForecastDue(latitude: Double, longitude: Double, fetchContext: com.weatherwidget.widget.ForecastFetchContext) =
            forecastRepository.nextForecastDue(latitude, longitude, fetchContext)

        /** [ForecastRepository.forecastDueBySource]. */
        suspend fun forecastDueBySource(latitude: Double, longitude: Double, fetchContext: com.weatherwidget.widget.ForecastFetchContext) =
            forecastRepository.forecastDueBySource(latitude, longitude, fetchContext)

        /** The month-wide daily-history passes, once a day on a charger (DailyHistoryRun.upkeepIfDue). */
        suspend fun dailyHistoryUpkeepIfDue(latitude: Double, longitude: Double, isCharging: Boolean) =
            forecastRepository.dailyHistoryUpkeepIfDue(latitude, longitude, isCharging)

        suspend fun snapshotDisplayedRainChance(latitude: Double, longitude: Double) =
            forecastRepository.snapshotDisplayedRainChance(latitude, longitude)

        suspend fun settlePastForecastOverlays(latitude: Double, longitude: Double) =
            forecastRepository.settlePastForecastOverlays(latitude, longitude)

        suspend fun ensureForecastOnlyHistoryRows(latitude: Double, longitude: Double) =
            forecastRepository.ensureForecastOnlyHistoryRows(latitude, longitude)

        suspend fun backfillForecastChanceSnapshotsIfNeeded(latitude: Double, longitude: Double) =
            forecastRepository.backfillForecastChanceSnapshotsIfNeeded(latitude, longitude)

        suspend fun backfillFrozenDisplayColumnsIfNeeded(latitude: Double, longitude: Double) =
            forecastRepository.backfillFrozenDisplayColumnsIfNeeded(latitude, longitude)

        suspend fun repairFrozenRainChanceIfNeeded(latitude: Double, longitude: Double) =
            forecastRepository.repairFrozenRainChanceIfNeeded(latitude, longitude)
    }
