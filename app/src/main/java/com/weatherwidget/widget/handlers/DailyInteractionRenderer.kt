package com.weatherwidget.widget.handlers

import android.appwidget.AppWidgetManager
import android.content.Context
import android.os.SystemClock
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.local.getForecastsInRange
import com.weatherwidget.data.local.getLatestForecastsInRange
import com.weatherwidget.data.local.log
import com.weatherwidget.data.local.toHourlyForecast
import com.weatherwidget.data.repository.ClimateGapFiller
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.shared.util.PreferredSourceHome
import com.weatherwidget.util.NavigationUtils
import com.weatherwidget.util.WeatherTimeUtils
import com.weatherwidget.widget.CurrentTemperatureResolver
import com.weatherwidget.widget.DailyActualsBySource
import com.weatherwidget.widget.ObservationResolver
import com.weatherwidget.widget.WidgetPerfLogger
import com.weatherwidget.widget.WidgetPushDispatcher
import com.weatherwidget.widget.WidgetQueryWindows
import com.weatherwidget.widget.WidgetStateManager
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** Owns daily-view bounds, loading, current-temperature assembly, and RemoteViews dispatch. */
internal object DailyInteractionRenderer {
    /**
     * Gap-fill / navigation horizon — NOT the query window (that comes from
     * [DailyLoadWindowResolver]). `ClimateGapFiller` synthesizes `GENERIC_GAP` rows in memory from 12
     * cached monthly means, so extending it costs ~30 allocations and no query. Keeping it at the
     * full horizon is what preserves forward navigation reach while the DB window shrinks: nav
     * availability is computed from these rows.
     */
    private const val NAV_FORECAST_HORIZON_DAYS = WidgetQueryWindows.DAILY_FORECAST_DAYS

    data class DailyRenderRequest(
        val context: Context,
        val appWidgetId: Int,
        val refreshContext: WidgetRefreshContextResolver.Resolved,
        val now: LocalDateTime,
        val repository: WeatherRepository? = null,
        val startTimeMs: Long = SystemClock.elapsedRealtime(),
        val actionTag: String = "DAILY_REFRESH",
        val extraMetadata: String = "",
        val partialPush: Boolean = false,
        val origin: WidgetPushDispatcher.Origin = WidgetPushDispatcher.Origin.USER_INTERACTION,
    )

    data class DailyRenderData(
        val weatherListRaw: List<ForecastEntity>,
        val dailyActuals: DailyActualsBySource,
        val forecastSnapshots: Map<LocalDate, List<ForecastEntity>>? = null,
        val hourlyForecasts: List<HourlyForecastEntity>? = null,
        val currentTemps: List<ObservationEntity>? = null,
    )

    internal data class TimeBounds(
        val today: LocalDate,
        val todayStartMs: Long,
        val hourlyStartMs: Long,
        val hourlyEndMs: Long,
    )

    internal fun timeBounds(now: LocalDateTime, zoneId: ZoneId): TimeBounds {
        val today = now.toLocalDate()
        return TimeBounds(
            today = today,
            todayStartMs = today.atStartOfDay(zoneId).toInstant().toEpochMilli(),
            hourlyStartMs =
                now.minusHours(WidgetQueryWindows.HOURLY_LOOKBACK_HOURS)
                    .atZone(zoneId).toInstant().toEpochMilli(),
            hourlyEndMs =
                now.plusHours(WidgetQueryWindows.HOURLY_GRAPH_LOOKAHEAD_HOURS)
                    .atZone(zoneId).toInstant().toEpochMilli(),
        )
    }

    suspend fun navigate(
        request: DailyRenderRequest,
        isLeft: Boolean,
    ) {
        val context = request.context
        val appWidgetId = request.appWidgetId
        val database = request.refreshContext.database
        val location = request.refreshContext.location
        val stateManager = WidgetStateManager(context)
        val currentOffset = stateManager.getDateOffset(appWidgetId)
        val displaySource = stateManager.getCurrentDisplaySource(appWidgetId)
        val zoneId = ZoneId.systemDefault()
        val timeBounds = timeBounds(request.now, zoneId)
        val today = timeBounds.today
        val range = rangeFor(today, DailyLoadWindowResolver.resolve(context))
        val gapFiller = ClimateGapFiller(database.climateNormalDao())
        val cachedData = loadData(
            context = context,
            database = database,
            lat = location.lat,
            lon = location.lon,
            today = today,
            range = range,
            timeBounds = timeBounds,
            repository = request.repository,
            gapFiller = gapFiller,
            displaySourceId = displaySource.id,
            preferStoredToday = true,
        )
        val weatherList =
            gapFiller.appendGaps(
                cachedData.weatherListRaw,
                location.lat,
                location.lon,
                today,
                horizonDays = NAV_FORECAST_HORIZON_DAYS,
            )

        val appWidgetManager = AppWidgetManager.getInstance(context)
        val dimensions = WidgetSizeCalculator.getWidgetSize(context, appWidgetManager, appWidgetId)
        val numColumns = dimensions.cols
        val skipYesterday = NavigationUtils.shouldSkipYesterday(numColumns)
        val availableForecastDates =
            weatherList.map {
                LocalDate.ofEpochDay(it.targetDate / WeatherTimeUtils.MILLIS_PER_DAY)
            }.toSet()
        val availableObsDates = cachedData.dailyActuals.values.flatMap { it.keys }.toSet()
        val availableDates = (availableForecastDates + availableObsDates).distinct().sorted()
        val minDate = availableDates.firstOrNull()
        val maxDate = availableDates.lastOrNull()

        val canNavigate: Boolean
        val navDebug: String
        if (isLeft) {
            val (newLeftmost, _) =
                NavigationUtils.getVisibleDateRange(
                    today,
                    currentOffset - 1,
                    numColumns,
                    skipYesterday,
                )
            canNavigate = minDate != null && minDate.isBefore(newLeftmost.plusDays(1))
            navDebug = "LEFT: newLeftmost=$newLeftmost, minDate=$minDate"
        } else {
            val (_, newRightmost) =
                NavigationUtils.getVisibleDateRange(
                    today,
                    currentOffset + 1,
                    numColumns,
                    skipYesterday,
                )
            canNavigate = maxDate != null && maxDate.isAfter(newRightmost.minusDays(1))
            navDebug = "RIGHT: newRightmost=$newRightmost, maxDate=$maxDate"
        }
        val direction = if (isLeft) "LEFT" else "RIGHT"
        val appLogDao = database.appLogDao()
        appLogDao.log(
            "DAILY_NAV_ATTEMPT",
            "widget=$appWidgetId dir=$direction offset=$currentOffset cols=$numColumns " +
                "rows=${dimensions.rows} skipYesterday=$skipYesterday source=${displaySource.id} " +
                "minDate=$minDate maxDate=$maxDate $navDebug canNavigate=$canNavigate",
        )
        if (!canNavigate) {
            appLogDao.log(
                "DAILY_NAV_BLOCKED",
                "widget=$appWidgetId dir=$direction offset=$currentOffset cols=$numColumns " +
                    "skipYesterday=$skipYesterday source=${displaySource.id} minDate=$minDate maxDate=$maxDate",
            )
            return
        }

        val newOffset =
            if (isLeft) stateManager.navigateLeft(appWidgetId)
            else stateManager.navigateRight(appWidgetId)
        appLogDao.log(
            "DAILY_NAV_APPLY",
            "widget=$appWidgetId dir=$direction offset=$currentOffset->$newOffset source=${displaySource.id}",
        )
        render(
            request.copy(actionTag = "DAILY_NAV", extraMetadata = "dir=$direction"),
            cachedData,
        )
    }

    /**
     * The daily home button on the preferred source: jump to the window that starts at yesterday
     * with today second ([PreferredSourceHome.homeDateOffset]). Cache-only, like the arrows.
     * See `plans/261015-daily-home-button-recentres-today.md`.
     */
    suspend fun recenterToday(request: DailyRenderRequest) {
        val context = request.context
        val appWidgetId = request.appWidgetId
        val stateManager = WidgetStateManager(context)
        val currentOffset = stateManager.getDateOffset(appWidgetId)
        val numColumns =
            WidgetSizeCalculator.getWidgetSize(context, AppWidgetManager.getInstance(context), appWidgetId).cols
        val homeOffset = PreferredSourceHome.homeDateOffset(numColumns)
        stateManager.setDateOffset(appWidgetId, homeOffset)
        request.refreshContext.database.appLogDao().log(
            "DAILY_RECENTER_TODAY",
            "widget=$appWidgetId offset=$currentOffset->$homeOffset cols=$numColumns",
        )
        render(request.copy(actionTag = "DAILY_RECENTER_TODAY", extraMetadata = "offset=$homeOffset"))
    }

    /** What [assemble] loaded for one interaction paint, with each stage's time for DAILY_INTERACTION_PERF. */
    private class Assembled(
        val stateManager: WidgetStateManager,
        val loaded: DailyRenderData,
        val finalWeatherList: List<com.weatherwidget.data.local.ForecastEntity>,
        val forecastSnapshots: Map<LocalDate, List<com.weatherwidget.data.local.ForecastEntity>>,
        val hourlyForecasts: List<com.weatherwidget.data.local.HourlyForecastEntity>,
        val currentTemps: List<com.weatherwidget.data.local.ObservationEntity>,
        val currentTempHourlyForecasts: List<com.weatherwidget.data.local.HourlyForecastEntity>,
        val observation: ObservationResolver.ObservedCurrentTemperature?,
        val stageMs: List<Pair<String, Long>>,
    )

    /**
     * The load stages of [render]. Split out (2026-11-19) so their locals and suspension points live
     * in their own frame (plans/261119-split-oversized-android-suspend-functions.md).
     */
    private suspend fun assemble(
        request: DailyRenderRequest,
        preloaded: DailyRenderData?,
        pipelineStartMs: Long,
    ): Assembled {
        var stageStartMs = pipelineStartMs
        val context = request.context
        val database = request.refreshContext.database
        val location = request.refreshContext.location
        val lat = location.lat
        val lon = location.lon
        val timeBounds = timeBounds(request.now, ZoneId.systemDefault())
        val today = timeBounds.today
        val range = rangeFor(today, DailyLoadWindowResolver.resolve(context))
        val forecastDao = database.forecastDao()
        val hourlyDao = database.hourlyForecastDao()
        val gapFiller = ClimateGapFiller(database.climateNormalDao())
        val stateManager = WidgetStateManager(context)
        val displaySource = stateManager.getCurrentDisplaySource(request.appWidgetId)
        val preferStoredToday = request.actionTag == "TOGGLE_API" || request.actionTag == "HOME"
        val loaded = preloaded ?: loadData(
            context = context,
            database = database,
            lat = lat,
            lon = lon,
            today = today,
            range = range,
            timeBounds = timeBounds,
            repository = request.repository,
            gapFiller = gapFiller,
            displaySourceId = displaySource.id,
            preferStoredToday = preferStoredToday,
        )
        val dailyDataMs = SystemClock.elapsedRealtime() - stageStartMs
        stageStartMs = SystemClock.elapsedRealtime()
        val finalWeatherList =
            gapFiller.appendGaps(
                loaded.weatherListRaw,
                lat,
                lon,
                today,
                horizonDays = NAV_FORECAST_HORIZON_DAYS,
            )
        val gapFillMs = SystemClock.elapsedRealtime() - stageStartMs
        stageStartMs = SystemClock.elapsedRealtime()
        val forecastSnapshots = loaded.forecastSnapshots
            ?: loadSnapshots(forecastDao, gapFiller, range, lat, lon, today)
        val snapshotsMs = SystemClock.elapsedRealtime() - stageStartMs

        stageStartMs = SystemClock.elapsedRealtime()
        val hourlyForecasts = loaded.hourlyForecasts ?: hourlySourceIds(context).let { sources ->
            com.weatherwidget.widget.HourlyForecastLoader.withHistory(
                database = database,
                startMs = timeBounds.hourlyStartMs,
                endMs = timeBounds.hourlyEndMs,
                lat = lat,
                lon = lon,
                sources = sources,
            )
        }
        val hourlyMs = SystemClock.elapsedRealtime() - stageStartMs
        stageStartMs = SystemClock.elapsedRealtime()
        val currentTemps = loaded.currentTemps ?: (
            request.repository?.getMainObservationsWithComputedNwsBlend(
                lat,
                lon,
                timeBounds.todayStartMs,
            ) ?: database.observationDao().getLatestMainObservations(
                lat,
                lon,
                timeBounds.todayStartMs,
            )
        )
        val observationsMs = SystemClock.elapsedRealtime() - stageStartMs
        stageStartMs = SystemClock.elapsedRealtime()
        val currentTempInputHourly =
            GraphDataLoader.loadCurrentTempInputHourlyForecasts(
                hourlyDao,
                database.hourlyForecastHistoryDao(),
                displaySource,
                lat,
                lon,
                request.now,
            )
        val currentTempHourlyForecasts = GraphDataLoader.nowCentred(currentTempInputHourly, request.now)
        val currentHourlyMs = SystemClock.elapsedRealtime() - stageStartMs
        stageStartMs = SystemClock.elapsedRealtime()
        val observation =
            CurrentTempResolver.observe(
                repository = request.repository,
                lat = lat,
                lon = lon,
                displaySource = displaySource,
                hourlyForecasts = GraphDataLoader.currentTempInput(currentTempInputHourly, request.now),
                now = request.now,
                personalStationWeight = stateManager.getPersonalStationWeight(),
            )
        val currentResolveMs = SystemClock.elapsedRealtime() - stageStartMs

        return Assembled(
            stateManager = stateManager,
            loaded = loaded,
            finalWeatherList = finalWeatherList,
            forecastSnapshots = forecastSnapshots,
            hourlyForecasts = hourlyForecasts,
            currentTemps = currentTemps,
            currentTempHourlyForecasts = currentTempHourlyForecasts,
            observation = observation,
            stageMs = listOf(
                "dailyDataMs" to dailyDataMs,
                "gapFillMs" to gapFillMs,
                "snapshotsMs" to snapshotsMs,
                "hourlyMs" to hourlyMs,
                "observationsMs" to observationsMs,
                "currentHourlyMs" to currentHourlyMs,
                "currentResolveMs" to currentResolveMs,
            ),
        )
    }

    /** [render]'s snapshot read when nothing was preloaded: past latest, recent all, prior candidates. */
    private suspend fun loadSnapshots(
        forecastDao: com.weatherwidget.data.local.ForecastDao,
        gapFiller: ClimateGapFiller,
        range: DailyRange,
        lat: Double,
        lon: Double,
        today: LocalDate,
    ): Map<LocalDate, List<com.weatherwidget.data.local.ForecastEntity>> {
        val pastSnapshots =
            forecastDao.getLatestForecastsInRange(
                range.historyStart,
                range.pastSnapshotEnd,
                lat,
                lon,
            )
        val recentSnapshots =
            forecastDao.getAllForecastsInRange(
                range.recentSnapshotStart,
                range.forecastEnd,
                lat,
                lon,
            )
        val priorCandidates =
            forecastDao.getPriorForecastCandidates(range.historyStart, range.pastSnapshotEnd, lat, lon)
        return gapFiller.appendGapsToSnapshots(
            (pastSnapshots + recentSnapshots + priorCandidates).distinct()
                .groupBy {
                    LocalDate.ofEpochDay(
                        it.targetDate / WeatherTimeUtils.MILLIS_PER_DAY,
                    )
                },
            lat,
            lon,
            today,
            horizonDays = NAV_FORECAST_HORIZON_DAYS,
        )
    }

    suspend fun render(
        request: DailyRenderRequest,
        preloaded: DailyRenderData? = null,
    ) {
        val pipelineStartMs = SystemClock.elapsedRealtime()
        val a = assemble(request, preloaded, pipelineStartMs)
        val context = request.context
        val database = request.refreshContext.database
        val stageStartMs = SystemClock.elapsedRealtime()
        DailyViewHandler.updateWidget(
            context = context,
            appWidgetManager = AppWidgetManager.getInstance(context),
            appWidgetId = request.appWidgetId,
            weatherData =
                WeatherData(
                    weatherList = a.finalWeatherList,
                    forecastSnapshots = a.forecastSnapshots,
                    hourlyForecasts = a.hourlyForecasts,
                    currentTemps = a.currentTemps,
                    dailyActualsBySource = a.loaded.dailyActuals,
                ),
            observationData =
                ObservationData(
                    lastObservedTemp = a.observation?.temperature,
                    observedAt = a.observation?.observedAt,
                    deltaFromYesterday = a.observation?.deltaFromYesterday,
                    currentTempHourlyForecasts = a.currentTempHourlyForecasts,
                ),
            now = request.now,
            startupToken = null,
            stateManagerNullable = a.stateManager,
            repository = request.repository,
            partialPush = request.partialPush,
            origin = request.origin,
        )
        val renderMs = SystemClock.elapsedRealtime() - stageStartMs
        val pipelineTotalMs = SystemClock.elapsedRealtime() - pipelineStartMs
        WidgetPerfLogger.logIfSlow(
            appLogDao = database.appLogDao(),
            thresholdMs = WidgetPerfLogger.DAILY_INTERACTION_SLOW_MS,
            totalMs = pipelineTotalMs,
            appLogTag = WidgetPerfLogger.TAG_DAILY_INTERACTION_PERF,
            message = WidgetPerfLogger.kv(
                "widget" to request.appWidgetId,
                "action" to request.actionTag,
                "metadata" to request.extraMetadata.ifEmpty { "none" }.replace(' ', ','),
                "preloaded" to (preloaded != null),
                *a.stageMs.toTypedArray(),
                "renderMs" to renderMs,
                "weatherRows" to a.loaded.weatherListRaw.size,
                "snapshotRows" to a.forecastSnapshots.values.sumOf { it.size },
                "hourlyRows" to a.hourlyForecasts.size,
                "observationRows" to a.currentTemps.size,
                "totalMs" to pipelineTotalMs,
            ),
            debugTag = "DailyInteractionRenderer",
        )
        com.weatherwidget.widget.ViewingForecastRefresher.onRender(context, request.appWidgetId, request.origin)
        com.weatherwidget.widget.ViewingActualsRefresher.onRender(context, request.appWidgetId, request.origin)
        InteractionTimingLogger.log(
            database,
            request.appWidgetId,
            request.actionTag,
            request.startTimeMs,
            request.extraMetadata,
        )
    }

    internal suspend fun loadData(
        context: Context,
        database: com.weatherwidget.data.local.WeatherDatabase,
        lat: Double,
        lon: Double,
        today: LocalDate,
        range: DailyRange,
        timeBounds: TimeBounds? = null,
        repository: WeatherRepository? = null,
        gapFiller: ClimateGapFiller? = null,
        displaySourceId: String? = null,
        preferStoredToday: Boolean = false,
    ): DailyRenderData {
        // Scope single-widget taps to the tapped widget's display source instead of blending all
        // installed widgets' sources (performance/261118-android-api-toggle-tail-latency.md).
        val sources = if (displaySourceId != null) {
            listOf(displaySourceId, com.weatherwidget.data.model.WeatherSource.GENERIC_GAP.id).distinct()
        } else {
            hourlySourceIds(context)
        }
        val actualsSources = if (displaySourceId != null) listOf(displaySourceId) else sources
        val key =
            WidgetInteractionCache.Key.of(
                lat,
                lon,
                today.toEpochDay(),
                range.window.historyDays,
                range.window.forecastDays,
                sources,
            )
        val loaded =
            WidgetInteractionCache.getOrLoad(key) {
                val forecastDao = database.forecastDao()
                val hourlyDao = database.hourlyForecastDao()
                val weatherListRaw =
                    forecastDao.getForecastsInRange(
                        range.historyStart,
                        range.forecastEnd,
                        lat,
                        lon,
                    )
                val forecastSnapshots = if (gapFiller != null) {
                    val pastSnapshots =
                        forecastDao.getLatestForecastsInRange(
                            range.historyStart,
                            range.pastSnapshotEnd,
                            lat,
                            lon,
                        )
                    val recentSnapshots =
                        forecastDao.getAllForecastsInRange(
                            range.recentSnapshotStart,
                            range.forecastEnd,
                            lat,
                            lon,
                        )
                    val priorCandidates =
                        forecastDao.getPriorForecastCandidates(range.historyStart, range.pastSnapshotEnd, lat, lon)
                    gapFiller.appendGapsToSnapshots(
                        (pastSnapshots + recentSnapshots + priorCandidates).distinct()
                            .groupBy {
                                LocalDate.ofEpochDay(
                                    it.targetDate / WeatherTimeUtils.MILLIS_PER_DAY,
                                )
                            },
                        lat,
                        lon,
                        today,
                        horizonDays = NAV_FORECAST_HORIZON_DAYS,
                    )
                } else null

                val hourlyForecasts = if (timeBounds != null) {
                    com.weatherwidget.widget.HourlyForecastLoader.withHistory(
                        database = database,
                        startMs = timeBounds.hourlyStartMs,
                        endMs = timeBounds.hourlyEndMs,
                        lat = lat,
                        lon = lon,
                        sources = sources,
                    )
                } else null

                // The worker's own read (DailyActualsStore → :shared DailyActualsAssembler): the
                // Android-only DailyActualsLoader this replaced had no today's fog, so every tap
                // repainted Today without it (Fold 4, 2026-11-11).
                // On TOGGLE_API / HOME taps, serve live actuals from RAM if cached, else use the
                // fast stored today row (DailyActualsStore.getDailyActualsStored, ~20 ms) instead
                // of blocking the tap for 400-1,341 ms on a live blend.
                // performance/261118-android-api-toggle-tail-latency.md
                val dailyActuals = if (preferStoredToday) {
                    val weight = WidgetStateManager(context).getPersonalStationWeight()
                    com.weatherwidget.data.repository.DailyActualsStore.getCachedLive(
                        observationDao = database.observationDao(),
                        latitude = lat,
                        longitude = lon,
                        activeSourceList = actualsSources,
                        personalStationWeight = weight,
                        todayEpochDay = today.toEpochDay(),
                    ) ?: (
                        repository?.getDailyActualsStored(lat, lon, actualsSources)
                            ?: com.weatherwidget.data.repository.DailyActualsStore.forDatabase(context, database)
                                .getDailyActualsStored(lat, lon, actualsSources)
                        )
                } else {
                    val actualsHourly = hourlyForecasts ?: actualsHourlyFallback(database, lat, lon, sources)
                    repository?.getDailyActualsWithLiveToday(lat, lon, actualsHourly, actualsSources)
                        ?: com.weatherwidget.data.repository.DailyActualsStore.forDatabase(context, database)
                            .getDailyActualsWithLiveToday(lat, lon, actualsHourly, actualsSources)
                }

                val currentTemps = if (timeBounds != null) {
                    repository?.getMainObservationsWithComputedNwsBlend(
                        lat,
                        lon,
                        timeBounds.todayStartMs,
                    ) ?: database.observationDao().getLatestMainObservations(
                        lat,
                        lon,
                        timeBounds.todayStartMs,
                    )
                } else null

                WidgetInteractionCache.Data(
                    weatherListRaw = weatherListRaw,
                    dailyActuals = dailyActuals,
                    forecastSnapshots = forecastSnapshots,
                    hourlyForecasts = hourlyForecasts,
                    currentTemps = currentTemps,
                )
            }
        return DailyRenderData(
            weatherListRaw = loaded.weatherListRaw,
            dailyActuals = loaded.dailyActuals,
            forecastSnapshots = loaded.forecastSnapshots,
            hourlyForecasts = loaded.hourlyForecasts,
            currentTemps = loaded.currentTemps,
        )
    }

    internal data class DailyRange(
        val historyStart: Long,
        val forecastEnd: Long,
        val pastSnapshotEnd: Long,
        val recentSnapshotStart: Long,
        /** The window that produced these bounds; part of the interaction-cache key. */
        val window: NavigationUtils.DailyLoadWindow,
    )

    /**
     * Display source of every installed widget plus `GENERIC_GAP` — the only sources any hourly
     * consumer on this path accepts. Restricting in SQL rather than in memory: unfiltered, the
     * hourly queries returned every source the app has ever fetched.
     */
    /**
     * Hourly rows for today's live blend when the caller loaded none (navigation's metadata-only
     * load): the window around now, through the same stitched read the tap render uses.
     */
    private suspend fun actualsHourlyFallback(
        database: com.weatherwidget.data.local.WeatherDatabase,
        lat: Double,
        lon: Double,
        sources: List<String>,
    ): List<HourlyForecastEntity> {
        val now = LocalDateTime.now()
        val zone = ZoneId.systemDefault()
        return com.weatherwidget.widget.HourlyForecastLoader.withHistory(
            database = database,
            startMs = now.minusHours(WidgetQueryWindows.HOURLY_LOOKBACK_HOURS).atZone(zone).toInstant().toEpochMilli(),
            endMs = now.plusHours(WidgetQueryWindows.HOURLY_GRAPH_LOOKAHEAD_HOURS).atZone(zone).toInstant().toEpochMilli(),
            lat = lat,
            lon = lon,
            sources = sources,
        )
    }

    private fun hourlySourceIds(context: Context): List<String> {
        val stateManager = WidgetStateManager(context)
        val ids = runCatching {
            AppWidgetManager.getInstance(context).getAppWidgetIds(
                android.content.ComponentName(context, com.weatherwidget.widget.WeatherWidgetProvider::class.java),
            )
        }.getOrNull() ?: IntArray(0)
        return (
            ids.map { stateManager.getCurrentDisplaySource(it).id } +
                com.weatherwidget.data.model.WeatherSource.GENERIC_GAP.id
            ).distinct()
    }

    internal fun rangeFor(today: LocalDate, window: NavigationUtils.DailyLoadWindow) =
        DailyRange(
            historyStart =
                today.minusDays(window.historyDays).toEpochDay() *
                    WeatherTimeUtils.MILLIS_PER_DAY,
            forecastEnd =
                today.plusDays(window.forecastDays).toEpochDay() *
                    WeatherTimeUtils.MILLIS_PER_DAY,
            pastSnapshotEnd =
                today.minusDays(2).toEpochDay() * WeatherTimeUtils.MILLIS_PER_DAY,
            recentSnapshotStart =
                today.minusDays(1).toEpochDay() * WeatherTimeUtils.MILLIS_PER_DAY,
            window = window,
        )
}
