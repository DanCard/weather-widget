package com.weatherwidget.data.repository

import com.weatherwidget.data.local.HistoryPruneSchedule
import com.weatherwidget.data.remote.GoogleWeatherApi
import android.content.Context
import androidx.annotation.VisibleForTesting
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.ClimateNormalDao
import com.weatherwidget.data.local.DailyHistoryDao
import com.weatherwidget.data.local.ForecastDao
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastDao
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.HourlyForecastHistoryDao
import com.weatherwidget.data.local.ObservationDao
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.local.ObservationRangeRead
import com.weatherwidget.data.local.getForecastsInRange
import com.weatherwidget.data.local.getLatestForecastsInRange
import com.weatherwidget.data.local.getLatestForecastsInRangeForSources
import com.weatherwidget.data.local.log
import com.weatherwidget.data.local.logException
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.data.remote.OpenMeteoApi
import com.weatherwidget.data.remote.OpenWeatherMapApi
import com.weatherwidget.data.remote.SilurianApi
import com.weatherwidget.data.remote.TomorrowIoApi
import com.weatherwidget.data.remote.WeatherApi
import com.weatherwidget.widget.ForecastFetchContext
import com.weatherwidget.widget.ForcedRefreshSatisfaction
import com.weatherwidget.widget.WidgetStateManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.MonthDay
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Public forecast-data facade.
 *
 * Fetch coordination and persistence policy live in focused collaborators. This class keeps the
 * externally used API, the full-fetch mutex/throttle, and thin DAO query delegates.
 */
@Singleton
@Suppress("LongParameterList", "UNUSED_PARAMETER")
class ForecastRepository
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val forecastDao: ForecastDao,
        hourlyForecastDao: HourlyForecastDao,
        hourlyForecastHistoryDao: HourlyForecastHistoryDao,
        private val appLogDao: AppLogDao,
        nwsApi: NwsApi,
        private val openMeteoApi: OpenMeteoApi,
        weatherApi: WeatherApi,
        silurianApi: SilurianApi,
        private val widgetStateManager: WidgetStateManager,
        private val climateNormalDao: ClimateNormalDao,
        private val observationDao: ObservationDao,
        private val dailyHistoryDao: DailyHistoryDao,
        observationRepository: ObservationRepository,
        tomorrowIoApi: TomorrowIoApi? = null,
        openWeatherMapApi: OpenWeatherMapApi? = null,
        nwsForecastMapper: NwsForecastMapper,
        // Null only in unit tests that never exercise a network fetch; production DI always
        // supplies it (see AppModule.provideForecastRepository).
        nwsApiDailyActualsFetcher: NwsApiDailyActualsFetcher? = null,
        googleWeatherApi: GoogleWeatherApi? = null,
    ) {
        private val syncMutex = Mutex()

        /**
         * The last network fetch this process completed, written under [syncMutex]. A forced
         * request that queued behind it is compared against this, not against row stamps — see
         * ForcedRefreshSatisfaction.isSatisfiedByCompletedFetch. In-memory on purpose: the race it
         * resolves is between two coroutines contending for the same mutex.
         */
        @Volatile
        private var lastCompletedFetch: ForcedRefreshSatisfaction.CompletedFetch? = null
        /**
         * Wall clock for forecast snapshot writes. Tests pin it, because the same-day cutoffs
         * hold today's prior values after 07:00 / 17:00 and a real clock fails them every evening.
         */
        @VisibleForTesting
        internal var clock: () -> Long = System::currentTimeMillis

        private val snapshotStore = ForecastSnapshotStore(
            forecastDao = forecastDao,
            appLogDao = appLogDao,
            widgetStateManager = widgetStateManager,
            gapFiller = ClimateGapFiller(climateNormalDao),
            clock = { clock() },
        )
        private val hourlyStore = HourlyForecastStore(
            hourlyForecastDao = hourlyForecastDao,
            hourlyForecastHistoryDao = hourlyForecastHistoryDao,
            observationDao = observationDao,
            widgetStateManager = widgetStateManager,
            clock = { clock() },
            appLogDao = appLogDao,
            dailyHistoryDao = dailyHistoryDao,
        )
        private val dailyHistorySnapshotter = DailyHistorySnapshotter(
            context = context,
            forecastDao = forecastDao,
            hourlyForecastDao = hourlyForecastDao,
            hourlyForecastHistoryDao = hourlyForecastHistoryDao,
            dailyHistoryDao = dailyHistoryDao,
            appLogDao = appLogDao,
            clock = { clock() },
        )
        private val weatherApiHistoryBackfiller = WeatherApiHistoryBackfiller(
            weatherApi = weatherApi,
            observationDao = observationDao,
            hourlyStore = hourlyStore,
            appLogDao = appLogDao,
        )
        private val fetchCoordinator = ForecastFetchCoordinator(
            context = context,
            appLogDao = appLogDao,
            openMeteoApi = openMeteoApi,
            weatherApi = weatherApi,
            silurianApi = silurianApi,
            widgetStateManager = widgetStateManager,
            tomorrowIoApi = tomorrowIoApi,
            openWeatherMapApi = openWeatherMapApi,
            googleWeatherApi = googleWeatherApi,
            nwsForecastMapper = nwsForecastMapper,
            snapshotStore = snapshotStore,
            hourlyStore = hourlyStore,
            weatherApiHistoryBackfiller = weatherApiHistoryBackfiller,
            nwsApiDailyActualsFetcher = nwsApiDailyActualsFetcher,
            hourlyForecastHistoryDao = hourlyForecastHistoryDao,
            clock = { clock() },
        )
        private val retentionManager = WeatherRetentionManager(
            forecastDao = forecastDao,
            dailyHistoryDao = dailyHistoryDao,
            appLogDao = appLogDao,
            apiUsageDao = { com.weatherwidget.data.local.WeatherDatabase.getDatabase(context).apiUsageDao() },
            historyPrune = ::pruneHistorySnapshotsIfDue,
            sourceViewMaintenance = ::maintainSourceViews,
        )

        /**
         * Drops source_view_days past 30 days, then once a local day logs what the shared estimator
         * makes of them (`SOURCE_VIEW_PROBABILITY`), so the numbers can be watched before anything
         * acts on them. plans/261010-source-view-tracking-table.md
         */
        private suspend fun maintainSourceViews(nowMs: Long) {
            val zone = java.time.ZoneId.systemDefault()
            val dao = com.weatherwidget.data.local.WeatherDatabase.getDatabase(context).sourceViewDao()
            val cutoff = com.weatherwidget.shared.sourceview.SourceViewTally.retentionCutoffMs(nowMs, zone)
            dao.deleteOlderThan(cutoff)
            val lastLoggedMs = appLogDao.getLogsByTag(SOURCE_VIEW_PROBABILITY_TAG, 1).firstOrNull()?.timestamp
            if (!com.weatherwidget.shared.sourceview.SourceViewProbability.isDailyLogDue(lastLoggedMs, nowMs, zone)) return
            val line = com.weatherwidget.shared.sourceview.SourceViewProbability.summaryLine(
                rows = dao.getSince(cutoff).map { it.toRow() },
                trackingSince = dao.getTrackingStart()?.let { java.time.LocalDate.ofEpochDay(it / com.weatherwidget.shared.sourceview.SourceViewTally.DAY_MS) },
                today = java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate(),
                primarySourceId = widgetStateManager.getPrimarySource().id,
                sourceIds = widgetStateManager.getVisibleSourcesOrder().map { it.id },
            )
            appLogDao.log(SOURCE_VIEW_PROBABILITY_TAG, line, "INFO")
        }

        /**
         * Once a day, after the one-shot repairs that read every snapshot have run
         * (performance/260929-hourly-history-snapshot-retention.md). Only ENQUEUES: this runs inside
         * the fetch under syncMutex, and the prune itself (96 s on its first pass) must not.
         */
        private suspend fun pruneHistorySnapshotsIfDue() {
            val prefs = com.weatherwidget.util.SharedPreferencesUtil.getPrefs(context, "weather_prefs")
            val repairsDone = HISTORY_PRUNE_PREREQUISITE_FLAGS.all { prefs.getBoolean(it, false) }
            val now = System.currentTimeMillis()
            val decision = HistoryPruneSchedule.decide(now, prefs.getLong(KEY_HISTORY_PRUNE_LAST_MS, 0L), repairsDone)
            if (decision == HistoryPruneSchedule.Decision.NOT_DUE) return
            prefs.edit().putLong(KEY_HISTORY_PRUNE_LAST_MS, now).apply()
            if (decision == HistoryPruneSchedule.Decision.PREREQUISITES_PENDING) {
                appLogDao.log(HistoryPruneSchedule.LOG_TAG, HistoryPruneSchedule.SKIPPED_PREREQUISITES, "INFO")
                return
            }
            HistoryPruneWorker.enqueue(context)
            // Logged, not acted on: a phone waits for charging + idle however long that takes.
            val overdue = HistoryPruneSchedule.isOverdue(now, prefs.getLong(HistoryPruneWorker.KEY_LAST_COMPLETED_START_MS, 0L))
            appLogDao.log(HistoryPruneSchedule.LOG_TAG, "enqueued=true overdue=$overdue", "INFO")
        }
        private val climateNormalsRepository = ClimateNormalsRepository(
            climateNormalDao = climateNormalDao,
            openMeteoApi = openMeteoApi,
            appLogDao = appLogDao,
            // Newly cached normals arrive after the sync's own paint: redraw from the database.
            onCached = {
                com.weatherwidget.shared.util.StoredDataVersion.process.bump("climate_normals")
                com.weatherwidget.widget.WidgetWorkScheduler.enqueueUiRepaint(context, reason = "climate_normals")
            },
        )

        /**
         * `:shared` [com.weatherwidget.shared.util.ClimateNormalsRun.ensureForSite] for this site.
         * FullSyncPipeline runs it in parallel with every network-allowed sync's fetch and paint: a
         * return to a site whose normals retention dropped (current site only) drew no fallback days
         * until the next forecast fetch, and must not make the paint wait on the archive either.
         * Newly cached → a paint-only repaint is enqueued
         * (plans/261122-climate-normals-warm-and-repaint-shared.md).
         */
        suspend fun settleClimateNormals(latitude: Double, longitude: Double, reason: String): Boolean =
            climateNormalsRepository.ensureForSite(latitude, longitude, reason)

        private var lastFetchTime: Long
            get() = FetchMetadata.getLastFullFetchTime(context)
            set(value) = FetchMetadata.setLastFullFetchTime(context, value)

        suspend fun getWeatherData(
            latitude: Double,
            longitude: Double,
            forceRefresh: Boolean = false,
            networkAllowed: Boolean = true,
            targetSourceId: String? = null,
            fetchContext: ForecastFetchContext? = null,
            // When the caller's force was requested (WorkInput.requestedAtMs); 0 = unstamped, never
            // coalesced. Consumed under the lock below.
            requestedAtMs: Long = 0L,
        ): Result<List<ForecastEntity>> {
            val fetchStartTime = System.currentTimeMillis()
            var triedSourceIds = emptySet<String>()
            try {
                var cachedForecasts = getCachedData(latitude, longitude)
                // Background fetches skip sources not viewed in 8 days; null = fetch everything.
                // Settings → Refresh data asks for every source, so it takes no gate.
                val gate = com.weatherwidget.widget.SourceFetchGateLoader.forSync(
                    context, widgetStateManager, latitude, longitude,
                    forceRefresh = forceRefresh,
                    targetSourceId = targetSourceId,
                    allSources = fetchContext?.allSources == true,
                )
                if (
                    !forceRefresh &&
                    !fetchCoordinator.requiresNetworkFetch(
                        cachedForecasts,
                        fetchContext,
                        gate?.forecasts,
                        latitude,
                        longitude,
                    )
                ) {
                    return Result.success(cachedForecasts)
                }
                if (!networkAllowed) return Result.success(cachedForecasts)

                syncMutex.withLock {
                    cachedForecasts = getCachedData(latitude, longitude)
                    val syncPlan = planSyncUnderLock(
                        cachedForecasts, latitude, longitude, forceRefresh, targetSourceId, fetchContext, requestedAtMs,
                        gate,
                    ) ?: return Result.success(cachedForecasts)
                    val fetchPlan = syncPlan.due.mapKeys { (id, _) -> WeatherSource.entries.first { it.id == id } }
                    triedSourceIds = syncPlan.due.keys
                    return fetchAndRecord(
                        latitude, longitude, syncPlan, fetchPlan, fetchContext, targetSourceId, triedSourceIds,
                        fetchStartTime,
                    )
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                lastFetchTime = 0L
                FetchMetadata.setLastForecastSourceTryTime(context, triedSourceIds, latitude, longitude, 0L)
                appLogDao.logException(
                    "NET_FETCH_ERROR",
                    "Network fetch failed",
                    exception,
                )
                val fallbackData = getCachedData(latitude, longitude)
                return if (fallbackData.isNotEmpty()) {
                    Result.success(fallbackData)
                } else {
                    Result.failure(exception)
                }
            }
        }

        /**
         * [getWeatherData]'s decision under the lock: the plan to fetch, or null when the cache must be
         * served (nothing due, a force already satisfied, a disabled target). Split out (2026-11-19;
         * plans/261119-split-oversized-android-suspend-functions.md).
         */
        private suspend fun planSyncUnderLock(
            cachedForecasts: List<ForecastEntity>,
            latitude: Double,
            longitude: Double,
            forceRefresh: Boolean,
            targetSourceId: String?,
            fetchContext: ForecastFetchContext?,
            requestedAtMs: Long,
            gate: com.weatherwidget.shared.sourceview.SourceFetchGate.BackgroundFetch?,
        ): com.weatherwidget.data.remote.ForecastFetchPlan.Plan? {
            if (
                !forceRefresh &&
                !fetchCoordinator.requiresNetworkFetch(
                    cachedForecasts,
                    fetchContext,
                    gate?.forecasts,
                    latitude,
                    longitude,
                )
            ) {
                return null
            }
            // The time limit for FORCED requests. Every check above and below is
            // `!forceRefresh`, so a force that queued behind an in-flight fetch of this
            // site used to re-fetch every source the moment the lock was released
            // (2026-09-12 12:09:49: five sources, 10 s, 70 ms after an identical fetch
            // completed — see performance/260912-forced-sync-refetches-under-the-lock.md).
            // The worker's dropSatisfiedForce asks the same question, but at worker start,
            // before the wait; here is where the answer is known. Compared against the
            // fetch that just released the lock (site + sources + completion time), not
            // the global lastFetchTime: a fetch for the site just left must not satisfy
            // this one.
            val priorFetch = lastCompletedFetch
            if (
                forceRefresh &&
                ForcedRefreshSatisfaction.isSatisfiedByCompletedFetch(
                    requestedAtMs, priorFetch, latitude, longitude, targetSourceId,
                )
            ) {
                appLogDao.log(
                    "NET_FETCH_COALESCED",
                    "reason=satisfied_under_lock requestedAt=$requestedAtMs " +
                        "fetchCompletedAt=${priorFetch?.completedAtMs} " +
                        "fetched=${priorFetch?.sourceIds?.joinToString(",")} " +
                        "target=${targetSourceId ?: "all"}",
                    "INFO",
                )
                fetchContext?.outcomeSink?.outcome = com.weatherwidget.widget.ForecastFetchOutcome(
                    coalescedPaintSession = priorFetch?.paintSession,
                    fetchedSourceIds = priorFetch?.sourceIds.orEmpty(),
                )
                return null
            }
            val duePlan = fetchCoordinator.planSync(
                cachedForecasts = cachedForecasts,
                forceRefresh = forceRefresh,
                targetSourceId = targetSourceId,
                fetchContext = fetchContext,
                backgroundSources = gate?.forecasts,
                latitude = latitude,
                longitude = longitude,
            )
            val syncPlan = if (!forceRefresh && cachedForecasts.isNotEmpty()) {
                duePlan.withoutRecentlyTried(
                    lastTriedMs = { FetchMetadata.getLastForecastSourceTryTime(context, it, latitude, longitude) },
                    nowMs = System.currentTimeMillis(),
                    minIntervalMs = MIN_NETWORK_INTERVAL_MS,
                )
            } else {
                duePlan
            }
            (duePlan.due.keys - syncPlan.due.keys).takeIf { it.isNotEmpty() }?.let { held ->
                appLogDao.log("NET_FETCH_THROTTLED", "sources=${held.joinToString(",")}")
            }
            if (!forceRefresh && syncPlan.due.isEmpty()) return null

            appLogDao.log(
                "NET_FETCH_START",
                "force=$forceRefresh target=$targetSourceId " +
                    "ctx=${fetchContext?.let {
                        "charging=${it.isCharging}," +
                            "screen=${it.isScreenInteractive}," +
                            "batt=${it.batteryLevel}," +
                            "active=${it.activeSourceIds}"
                    } ?: "none"}",
            )
            if (
                forceRefresh &&
                fetchCoordinator.isTargetSourceDisabled(targetSourceId)
            ) {
                appLogDao.log(
                    "NET_FETCH_SKIP_DISABLED",
                    "target=$targetSourceId",
                )
                return null
            }
            return syncPlan
        }

        /** Fetches [fetchPlan] and records the completed fetch; returns the refreshed cache. */
        private suspend fun fetchAndRecord(
            latitude: Double,
            longitude: Double,
            syncPlan: com.weatherwidget.data.remote.ForecastFetchPlan.Plan,
            fetchPlan: Map<WeatherSource, com.weatherwidget.data.model.ForecastParts>,
            fetchContext: ForecastFetchContext?,
            targetSourceId: String?,
            triedSourceIds: Set<String>,
            fetchStartTime: Long,
        ): Result<List<ForecastEntity>> {
            // `FETCH_PLAN parts=… horizons=…`: one line, both platforms (:shared ForecastFetchPlan).
            appLogDao.log(com.weatherwidget.data.model.ForecastParts.PLAN_TAG, syncPlan.line, "INFO")
            val batch = fetchCoordinator.fetchFromAllApisWithOutcome(
                latitude,
                longitude,
                fetchPlan,
                fetchContext,
            )
            val storedSources = batch.storedSources
            // Retired observation products are cleaned up by each observation write
            // (ObservationWriteRun, shared with desktop), per api written.
            // Climate normals are not warmed here: FullSyncPipeline settles them in parallel with
            // this fetch and its paint ([settleClimateNormals]), so the paint never waits on the archive.
            cleanOldData()
            val totalFetchTime =
                System.currentTimeMillis() - fetchStartTime
            lastFetchTime = System.currentTimeMillis()
            FetchMetadata.setLastForecastSourceTryTime(context, triedSourceIds, latitude, longitude, lastFetchTime)
            val fetchedSourceIds = storedSources.map { it.id }.toSet()
            val paintSession = fetchContext?.outcomeSink?.let {
                com.weatherwidget.shared.util.FetchPaintCoalescer.PaintSession(
                    completedAtMs = lastFetchTime,
                    fetchedSourceIds = fetchedSourceIds,
                )
            }
            lastCompletedFetch = ForcedRefreshSatisfaction.CompletedFetch(
                lat = latitude,
                lon = longitude,
                targetSourceId = targetSourceId,
                // Only sources that answered: a source that failed (e.g. Open-Meteo
                // timing out, Pixel 2026-11-15 00:07:09) schedules a retry stamped a few ms
                // before this completion; counting the failed source here made that retry
                // "satisfied_under_lock" and it never re-fetched.
                sourceIds = fetchedSourceIds,
                completedAtMs = lastFetchTime,
                paintSession = paintSession,
            )
            fetchContext?.outcomeSink?.outcome = com.weatherwidget.widget.ForecastFetchOutcome(
                ownedPaintSession = paintSession,
                fetchedSourceIds = fetchedSourceIds,
                deferredFollowUps = batch.deferredFollowUps,
            )
            appLogDao.log(
                "NET_FETCH_COMPLETE",
                "durationMs=$totalFetchTime sources=" +
                    fetchPlan.keys.joinToString(",") { it.id },
            )
            return Result.success(getCachedData(latitude, longitude))
        }

        internal suspend fun runDeferredFollowUps(
            latitude: Double,
            longitude: Double,
            followUps: Set<com.weatherwidget.data.remote.SourceFetchTable.FollowUp>,
        ) = fetchCoordinator.runDeferredFollowUps(latitude, longitude, followUps)

        internal suspend fun dailyHistoryAfterFetch(latitude: Double, longitude: Double) =
            dailyHistorySnapshotter.afterFetch(latitude, longitude)

        /**
         * When an unforced sync next has something to fetch at the site: the shared
         * [com.weatherwidget.data.remote.ForecastSchedule.next] over the same plan a sync makes (the
         * background source gate included) — the due-time wake's target, as desktop's forecast loop
         * sleeps on it (plans/261028-screen-off-cadence-and-due-time-wakes.md).
         */
        internal suspend fun nextForecastDue(
            latitude: Double,
            longitude: Double,
            fetchContext: ForecastFetchContext,
        ): com.weatherwidget.data.remote.ForecastSchedule.Due? {
            val gate = com.weatherwidget.widget.SourceFetchGateLoader.load(context, widgetStateManager, latitude, longitude)
            val plan = fetchCoordinator.planSync(
                cachedForecasts = emptyList(),
                forceRefresh = false,
                targetSourceId = null,
                fetchContext = fetchContext,
                backgroundSources = gate?.forecasts,
                latitude = latitude,
                longitude = longitude,
            )
            return com.weatherwidget.data.remote.ForecastSchedule.next(plan.sources.mapNotNull { it.nextDue })
        }

        /** Per-source next forecast due instants from the exact same sync plan as [nextForecastDue]. */
        internal suspend fun forecastDueBySource(
            latitude: Double,
            longitude: Double,
            fetchContext: ForecastFetchContext,
        ): Map<String, Long> {
            val gate = com.weatherwidget.widget.SourceFetchGateLoader.load(context, widgetStateManager, latitude, longitude)
            val plan = fetchCoordinator.planSync(
                cachedForecasts = emptyList(),
                forceRefresh = false,
                targetSourceId = null,
                fetchContext = fetchContext,
                backgroundSources = gate?.forecasts,
                latitude = latitude,
                longitude = longitude,
            )
            return buildMap {
                plan.sources.forEach { entry ->
                    entry.nextDue?.atMs?.takeIf { it > 0L }?.let { put(entry.sourceId, it) }
                }
            }
        }

        internal suspend fun dailyHistoryUpkeepIfDue(latitude: Double, longitude: Double, isCharging: Boolean) =
            dailyHistorySnapshotter.upkeepIfDue(latitude, longitude, isCharging)

        internal suspend fun snapshotDisplayedRainChance(
            latitude: Double,
            longitude: Double,
        ) {
            dailyHistorySnapshotter.snapshotDisplayedRainChance(
                latitude,
                longitude,
            )
        }

        internal suspend fun settlePastForecastOverlays(
            latitude: Double,
            longitude: Double,
        ) {
            dailyHistorySnapshotter.settlePastForecastOverlays(latitude, longitude)
        }

        internal suspend fun ensureForecastOnlyHistoryRows(
            latitude: Double,
            longitude: Double,
        ) {
            dailyHistorySnapshotter.ensureForecastOnlyHistoryRows(
                latitude,
                longitude,
            )
        }

        internal suspend fun repairFrozenRainChanceIfNeeded(
            latitude: Double,
            longitude: Double,
        ) {
            dailyHistorySnapshotter.repairFrozenRainChanceIfNeeded(
                latitude,
                longitude,
            )
        }

        internal suspend fun backfillForecastChanceSnapshotsIfNeeded(
            latitude: Double,
            longitude: Double,
        ) {
            dailyHistorySnapshotter.backfillForecastChanceSnapshotsIfNeeded(
                latitude,
                longitude,
            )
        }

        internal suspend fun backfillFrozenDisplayColumnsIfNeeded(
            latitude: Double,
            longitude: Double,
        ) {
            dailyHistorySnapshotter.backfillFrozenDisplayColumnsIfNeeded(
                latitude,
                longitude,
            )
        }

        internal suspend fun fetchFromNws(
            latitude: Double,
            longitude: Double,
        ): com.weatherwidget.data.model.RawFetch {
            return fetchCoordinator.fetchFromNws(latitude, longitude)
        }

        /**
         * A tapped or panned-to day's hourly, from its source alone
         * ([ForecastFetchCoordinator.fetchSingleSource]). Not under [syncMutex]: the user is watching
         * the banner, and a full sync can hold the lock for 30–40 s; every write here is an upsert, so
         * running beside one is safe.
         */
        suspend fun fetchSourceOnDemand(
            latitude: Double,
            longitude: Double,
            source: WeatherSource,
            request: com.weatherwidget.data.remote.HourlyOnDemand.Request?,
            /** See [ForecastFetchContext.userRefresh]; the History screen's Refresh button. */
            userRefresh: Boolean = false,
        ): Boolean = fetchCoordinator.fetchSingleSource(
            latitude,
            longitude,
            source,
            // Battery state only matters to an hourly-limited fetch, which this is not.
            ForecastFetchContext(
                isCharging = false,
                isScreenInteractive = true,
                batteryLevel = 100,
                activeSourceIds = setOf(source.id),
                hourlyAhead = request,
                userRefresh = userRefresh,
            ),
        )

        @VisibleForTesting
        internal suspend fun saveForecastSnapshot(
            weatherForecasts: List<ForecastEntity>,
            latitude: Double,
            longitude: Double,
            sourceId: String,
            lastConfirmedAt: Long = clock(),
            nowMs: Long = clock(),
            userRefresh: Boolean = false,
        ) {
            snapshotStore.saveForecastSnapshot(
                weatherForecasts,
                latitude,
                longitude,
                sourceId,
                lastConfirmedAt,
                nowMs,
                userRefresh,
            )
        }

        suspend fun getHistoricalNormalsByMonthDay(
            latitude: Double,
            longitude: Double,
        ): Map<MonthDay, Pair<Float, Float>> {
            return climateNormalsRepository.getHistoricalNormalsByMonthDay(
                latitude,
                longitude,
            )
        }

        suspend fun getObservationsInRange(
            startTimestamp: Long,
            endTimestamp: Long,
            latitude: Double,
            longitude: Double,
            /** See [ObservationDao.readObservationsInRange]; null reads every api. */
            apis: Collection<String>?,
        ): List<ObservationEntity> {
            return observationDao.getObservationsInRange(
                startTimestamp,
                endTimestamp,
                latitude,
                longitude,
                apis,
            )
        }

        /** [getObservationsInRange] plus freshness diagnostics; see [ObservationDao.readObservationsInRange]. */
        suspend fun readObservationsInRange(
            startTimestamp: Long,
            endTimestamp: Long,
            latitude: Double,
            longitude: Double,
            apis: Collection<String>?,
        ): ObservationRangeRead {
            return observationDao.readObservationsInRange(
                startTimestamp,
                endTimestamp,
                latitude,
                longitude,
                apis,
            )
        }

        suspend fun getCachedData(
            latitude: Double,
            longitude: Double,
        ): List<ForecastEntity> {
            return snapshotStore.getCachedData(latitude, longitude)
        }

        suspend fun getCachedDataBySource(
            latitude: Double,
            longitude: Double,
            source: WeatherSource,
        ): List<ForecastEntity> {
            return snapshotStore.getCachedDataBySource(
                latitude,
                longitude,
                source,
            )
        }

        suspend fun getForecastForDate(
            date: Long,
            latitude: Double,
            longitude: Double,
        ): ForecastEntity? {
            return forecastDao.getForecastForDate(date, latitude, longitude)
        }

        suspend fun getForecastForDateBySource(
            date: Long,
            latitude: Double,
            longitude: Double,
            source: WeatherSource,
        ): ForecastEntity? {
            return forecastDao.getForecastsInRangeBySource(
                date,
                date,
                latitude,
                longitude,
                source.id,
            ).firstOrNull()
        }

        suspend fun getForecastsInRange(
            startDate: Long,
            endDate: Long,
            latitude: Double,
            longitude: Double,
        ): List<ForecastEntity> {
            return forecastDao.getForecastsInRange(
                startDate,
                endDate,
                latitude,
                longitude,
            )
        }

        suspend fun getAllForecastsInRange(
            startDate: Long,
            endDate: Long,
            latitude: Double,
            longitude: Double,
        ): List<ForecastEntity> {
            return forecastDao.getAllForecastsInRange(
                startDate,
                endDate,
                latitude,
                longitude,
            )
        }

        suspend fun getAllForecastsInRangeForSources(
            startDate: Long,
            endDate: Long,
            latitude: Double,
            longitude: Double,
            sources: List<String>,
        ): List<ForecastEntity> {
            return forecastDao.getAllForecastsInRangeForSources(
                startDate,
                endDate,
                latitude,
                longitude,
                sources,
            )
        }

        suspend fun getLatestForecastsInRange(
            startDate: Long,
            endDate: Long,
            latitude: Double,
            longitude: Double,
        ): List<ForecastEntity> {
            return forecastDao.getLatestForecastsInRange(
                startDate,
                endDate,
                latitude,
                longitude,
            )
        }

        suspend fun getLatestForecastsInRangeForSources(
            startDate: Long,
            endDate: Long,
            latitude: Double,
            longitude: Double,
            sources: List<String>,
        ): List<ForecastEntity> {
            return forecastDao.getLatestForecastsInRangeForSources(
                startDate,
                endDate,
                latitude,
                longitude,
                sources,
            )
        }

        suspend fun cleanOldData() {
            retentionManager.cleanOldData()
        }

        companion object {
            private const val KEY_HISTORY_PRUNE_LAST_MS = "history_prune_last_ms"
            private const val SOURCE_VIEW_PROBABILITY_TAG = "SOURCE_VIEW_PROBABILITY"

            /** One-shot repairs that read every snapshot; see DailyHistorySnapshotter. */
            private val HISTORY_PRUNE_PREREQUISITE_FLAGS = listOf(
                "rain_chance_backfill_done",
                "rain_chance_site_repair_done_v1",
                "frozen_display_backfill_done",
            )

            private const val MIN_NETWORK_INTERVAL_MS = 600_000L

            @VisibleForTesting
            internal val APP_LOG_PROTECTED_TAGS =
                WeatherRetentionManager.APP_LOG_PROTECTED_TAGS

            @VisibleForTesting
            internal fun siteExactExistingByDateTime(
                boxRows: List<HourlyForecastEntity>,
                lat: Double,
                lon: Double,
            ): Map<Long, HourlyForecastEntity> =
                HourlyForecastStore.siteExactExistingByDateTime(
                    boxRows,
                    lat,
                    lon,
                )
        }
    }
