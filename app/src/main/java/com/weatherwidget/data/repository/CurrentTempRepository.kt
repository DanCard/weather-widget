package com.weatherwidget.data.repository

import com.weatherwidget.data.remote.FetchErrorCode
import android.content.Context
import android.location.Location
import android.util.Log
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.DailyHistoryDao
import com.weatherwidget.data.local.ObservationDao
import com.weatherwidget.data.local.toReading
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.local.toEntity
import com.weatherwidget.data.local.log
import com.weatherwidget.data.local.logException
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.data.remote.OpenMeteoApi
import com.weatherwidget.data.remote.ApiAccessException
import com.weatherwidget.data.remote.ApiKeyRedaction
import com.weatherwidget.data.remote.GoogleQuota
import com.weatherwidget.data.remote.OpenWeatherMapApi
import com.weatherwidget.data.remote.WeatherApi
import com.weatherwidget.data.remote.TomorrowIoApi
import com.weatherwidget.shared.observations.CurrentConditionsFetcher
import com.weatherwidget.shared.observations.CurrentConditionsRun
import com.weatherwidget.shared.util.SpatialInterpolator
import com.weatherwidget.widget.ObservationResolver
import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.util.NetworkRestrictionHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

private const val TAG = "CurrentTempRepository"

@Singleton
class CurrentTempRepository
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val observationDao: ObservationDao,
        private val appLogDao: AppLogDao,
        private val nwsApi: NwsApi,
        private val openMeteoApi: OpenMeteoApi,
        private val weatherApi: WeatherApi,
        private val widgetStateManager: WidgetStateManager,
        private val dailyHistoryDao: DailyHistoryDao,
        private val observationRepository: ObservationRepository,
        private val tomorrowIoApi: TomorrowIoApi? = null,
        private val openWeatherMapApi: OpenWeatherMapApi? = null,
        /** The header's rain-now radar input, sampled once per run (plans/261115-header-rain-now-dots.md). */
        private val radarNowSampler: com.weatherwidget.shared.observations.RadarNowSampler? = null,
        /** Aviation TAF refresher for NWS fog/stratus lift fallback (plans/261217-aviation-taf-fog-lift.md). */
        private val tafRefreshRunner: com.weatherwidget.shared.fog.TafRefreshRunner? = null,
    ) {
        /** Radar every 5 min while an echo is about, from the screen-on UI tick (shared RadarWatch). */
        private val radarWatch by lazy {
            radarNowSampler?.let { sampler ->
                com.weatherwidget.shared.observations.RadarWatch(sampler, log = { tag, message, level -> appLogDao.log(tag, message, level) })
            }
        }

        /** User-triggered radar refresh with its own 2-minute throttle (shared UserRadarRefresh). */
        private val userRadarRefresh by lazy {
            radarNowSampler?.let { sampler ->
                com.weatherwidget.shared.observations.UserRadarRefresh(sampler, log = { tag, message, level -> appLogDao.log(tag, message, level) })
            }
        }

        /**
         * One [com.weatherwidget.shared.observations.RadarWatch] tick at the active location; the
         * caller repaints after it. Null when it did not read (screen off, no echo about, not due).
         */
        suspend fun radarWatchTick(screenOn: Boolean): com.weatherwidget.shared.observations.RadarNowSampler.Refresh? {
            val watch = radarWatch ?: return null
            if (!watch.mayBeDue(screenOn)) return null
            val location = com.weatherwidget.widget.ActiveLocationResolver.resolve(
                context, widgetStateManager, com.weatherwidget.data.local.WeatherDatabase.getDatabase(context).forecastDao(),
            ) ?: return null
            if (!watch.due(location.first, location.second, screenOn)) return null
            val refresh = watch.tick(location.first, location.second, screenOn)
            if (refresh != null) {
                try {
                    com.weatherwidget.notify.RainStartNotifier.check(
                        context = context,
                        stateManager = widgetStateManager,
                        appLogDao = appLogDao,
                        lat = location.first,
                        lon = location.second,
                        origin = "radar_watch",
                        observationDao = observationDao,
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    appLogDao.logException(
                        com.weatherwidget.shared.notify.RainStartWatchRunner.LOG_TAG,
                        "check failed (radar_watch)",
                        e,
                    )
                }
            }
            return refresh
        }

        /**
         * One [com.weatherwidget.shared.observations.UserRadarRefresh] check at the active location,
         * calling [onChanged] when the rain-now level or drop count moved. Null if no sampler or location.
         */
        suspend fun userRadarRefresh(
            reason: String,
            onChanged: suspend () -> Unit = {},
        ): com.weatherwidget.shared.observations.UserRadarRefresh.Outcome? {
            val runner = userRadarRefresh ?: return null
            val location = com.weatherwidget.widget.ActiveLocationResolver.resolve(
                context, widgetStateManager, com.weatherwidget.data.local.WeatherDatabase.getDatabase(context).forecastDao(),
            ) ?: return null
            val outcome = runner.run(location.first, location.second, reason, onChanged)
            if (outcome is com.weatherwidget.shared.observations.UserRadarRefresh.Outcome.Refreshed) {
                try {
                    com.weatherwidget.notify.RainStartNotifier.check(
                        context = context,
                        stateManager = widgetStateManager,
                        appLogDao = appLogDao,
                        lat = location.first,
                        lon = location.second,
                        origin = "user_radar",
                        observationDao = observationDao,
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    appLogDao.logException(
                        com.weatherwidget.shared.notify.RainStartWatchRunner.LOG_TAG,
                        "check failed (user_radar)",
                        e,
                    )
                }
            }
            val taf = tafRefreshRunner
            if (taf != null) {
                val nowMs = System.currentTimeMillis()
                val obs = runCatching {
                    observationDao.getObservationsInRange(
                        nowMs - com.weatherwidget.shared.fog.ActiveFogLift.OBS_LOOKBACK_MS,
                        nowMs + com.weatherwidget.shared.observations.RainNow.FUTURE_SKEW_MS,
                        location.first,
                        location.second,
                        apis = com.weatherwidget.shared.fog.ActiveFogLift.STATION_APIS,
                    ).map { it.toReading() }
                }.getOrElse { emptyList() }
                val res = taf.refreshIfDue(location.first, location.second, obs)
                if (res.updated) {
                    val ids = res.snapshot?.reports?.joinToString(",") { it.icaoId }.orEmpty()
                    appLogDao.log(com.weatherwidget.shared.fog.TafRefreshRunner.LOG_TAG, "reason=$reason count=${res.snapshot?.reports?.size ?: 0} ids=$ids", "INFO")
                    com.weatherwidget.widget.WidgetRenderer.invalidateDailyPaintCache()
                    onChanged()
                }
            }
            return outcome
        }

        /** The model feeds' current conditions, shared with desktop (plans/261013-shared-current-conditions-fetch.md). */
        private val currentConditions = CurrentConditionsFetcher.of(openMeteoApi, weatherApi, openWeatherMapApi, tomorrowIoApi)
        companion object {
            private val logTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())
            private fun formatLogTime(ms: Long?): String = if (ms == null) "none" else logTimeFormatter.format(Instant.ofEpochMilli(ms))
        }

        /**
         * The run itself — feeds, throttle, freshness gate, records, `CURR_FETCH_*` rows — is `:shared`
         * [CurrentConditionsRun], which desktop runs too (plans/261013-shared-current-conditions-fetch.md
         * Phase 3). This side supplies the stores and the per-feed fetch.
         */
        private val run = CurrentConditionsRun(
            AndroidCurrentConditionsHost(
                context,
                widgetStateManager,
                appLogDao,
                fetch = { feed, latitude, longitude ->
                    fetchFromSource(feed, latitude, longitude)?.let {
                        CurrentConditionsRun.Reading(it.source, it.temperature, it.condition, it.observedAt)
                    }
                },
                errorCode = ::extractCurrentErrorCode,
            ),
            radarNow = radarNowSampler,
            tafRefresh = tafRefreshRunner,
            recentObservations = { lat, lon, nowMs ->
                observationDao.getObservationsInRange(
                    nowMs - com.weatherwidget.shared.fog.ActiveFogLift.OBS_LOOKBACK_MS,
                    nowMs + com.weatherwidget.shared.observations.RainNow.FUTURE_SKEW_MS,
                    lat,
                    lon,
                    apis = com.weatherwidget.shared.fog.ActiveFogLift.STATION_APIS,
                ).map { it.toReading() }
            },
        )

        suspend fun refreshCurrentTemperature(
            latitude: Double,
            longitude: Double,
            source: WeatherSource? = null,
            reason: String = "unspecified",
            forceRefresh: Boolean = false,
            onEnrichmentsReady: ((suspend () -> Boolean) -> Unit)? = null,
        ): Result<Int> = run.run(latitude, longitude, source, reason, forceRefresh, onEnrichmentsReady)

        private suspend fun fetchFromSource(source: WeatherSource, latitude: Double, longitude: Double): CurrentReadingPayload? =
            when (source) {
                WeatherSource.NWS -> observationRepository.fetchNwsCurrent(latitude, longitude)
                in CurrentConditionsFetcher.FEEDS -> fetchCurrentConditions(source, latitude, longitude)
                else -> null
            }

        /**
         * A model feed through the shared [CurrentConditionsFetcher]; this side stores the rows and logs.
         * A failed request the provider did not refuse is "no reading", not a source failure, as before
         * the move: only an [ApiAccessException] reaches the failure record (Phase 3 sets one rule).
         */
        private suspend fun fetchCurrentConditions(feed: WeatherSource, latitude: Double, longitude: Double): CurrentReadingPayload? {
            val result = try {
                currentConditions.fetch(feed, latitude, longitude)
            } catch (e: ApiAccessException) {
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } ?: return null
            // One shared write (ObservationWriteRun); a Tomorrow.io fetch logs its five-minute line
            // even when it brought no rows.
            val tomorrowIoHours = TomorrowIoApi.INCREMENTAL_ACTUALS_LOOKBACK_HOURS.takeIf { feed == WeatherSource.TOMORROW_IO }
            if (result.readings.isNotEmpty() || tomorrowIoHours != null) {
                writeObservations(observationDao, dailyHistoryDao, appLogDao, latitude, longitude, result.readings, tomorrowIoHours)
            }
            if (feed != WeatherSource.TOMORROW_IO) result.readings.forEach { logCurrentObservationInsert(it.toEntity()) }
            return result.current?.let { CurrentReadingPayload(it.source, it.temperature, it.condition, it.observedAt) }
        }

        private fun extractCurrentErrorCode(exception: Exception): String =
            FetchErrorCode.of(exception) { NetworkRestrictionHelper.isBackgroundDataRestricted(context) }

        private suspend fun logCurrentObservationInsert(obsEntity: ObservationEntity) {
            val nowMs = System.currentTimeMillis()
            val observedTimeStr = formatLogTime(obsEntity.timestamp)
            val fetchTimeStr = formatLogTime(obsEntity.fetchedAt)
            appLogDao.log(
                "OBS_CURRENT_INSERT",
                "source=${obsEntity.api} station=${obsEntity.stationId} timestamp=$observedTimeStr " +
                    "fetchedAt=$fetchTimeStr temp=${obsEntity.temperature} " +
                    "timestampAgeMin=${(nowMs - obsEntity.timestamp) / 60_000L} " +
                    "fetchAgeMin=${(nowMs - obsEntity.fetchedAt) / 60_000L}",
                "INFO",
            )
        }

        fun calculateDistance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
            val results = FloatArray(1)
            Location.distanceBetween(lat1, lon1, lat2, lon2, results)
            return results[0]
        }
    }

internal data class CurrentReadingPayload(
    val source: WeatherSource, 
    val temperature: Float, 
    val condition: String?, 
    val observedAt: Long?
)
