package com.weatherwidget.widget

import kotlinx.coroutines.launch

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.*
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.WeatherWidgetApp
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.repository.FetchMetadata
import com.weatherwidget.data.repository.MetarObservationSource
import com.weatherwidget.shared.util.MetarFetchPolicy
import com.weatherwidget.data.local.log
import com.weatherwidget.data.local.logException
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.WeatherRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

@HiltWorker
class WeatherWidgetWorker
    @AssistedInject
    constructor(
        @Assisted private val context: Context,
        @Assisted workerParams: WorkerParameters,
        private val weatherRepository: WeatherRepository,
        private val widgetStateManager: WidgetStateManager,
        private val appLogDao: AppLogDao,
        private val gpsResampler: GpsResampler,
        private val metarObservationSource: MetarObservationSource,
    ) : CoroutineWorker(context, workerParams) {

        private val hourlyForecastLoader by lazy { HourlyForecastLoader(context, widgetStateManager) }
        private val dataBundleLoader by lazy { WidgetDataBundleLoader(weatherRepository, hourlyForecastLoader, context) }
        private val painter by lazy {
            WidgetPaintCoordinator(context, weatherRepository, widgetStateManager, appLogDao, hourlyForecastLoader, dataBundleLoader, gpsResampler)
        }
        private val fullSyncPipeline by lazy {
            FullSyncPipeline(context, weatherRepository, widgetStateManager, appLogDao, gpsResampler, hourlyForecastLoader, dataBundleLoader, painter, metarRefresher)
        }

        private val metarRefresher by lazy {
            MetarObservationRefresher(context, metarObservationSource, widgetStateManager, appLogDao)
        }

        private val nowcastRefresher by lazy { NowcastRefresher(context, widgetStateManager, appLogDao) }

        // ---- orchestration ----

        override suspend fun doWork(): Result {
            if (WeatherDatabase.isTestingMode()) {
                // The app's own queued work can come due while an instrumented test owns the process;
                // it is dropped here. Warn (app_logs would go to the test database): an observation
                // backfill lost this way is re-requested by HourlyBackfillGate on the next gap check.
                Log.w(
                    TAG,
                    "Dropping work in test mode: backfill=${inputData.getBoolean(KEY_OBSERVATION_BACKFILL_ONLY, false)} " +
                        "reason=${inputData.getString(KEY_OBSERVATION_BACKFILL_REASON) ?: inputData.getString(KEY_CURRENT_TEMP_REASON)}",
                )
                return Result.success()
            }

            // Enqueued by a test process that has since exited. The check above cannot catch this:
            // the flag it reads belongs to THIS process, which is a normal one. See
            // KEY_ENQUEUED_IN_TESTING.
            if (inputData.getBoolean(KEY_ENQUEUED_IN_TESTING, false)) {
                appLogDao.log(
                    "SYNC_SKIP_TEST_ENQUEUED",
                    "Dropped work enqueued under testing mode. " +
                        "reason=${inputData.getString(KEY_OBSERVATION_BACKFILL_REASON) ?: inputData.getString(KEY_CURRENT_TEMP_REASON) ?: "unspecified"} " +
                        "backfill=${inputData.getBoolean(KEY_OBSERVATION_BACKFILL_ONLY, false)} " +
                        "lat=${inputData.getDouble(KEY_BACKFILL_LAT, Double.NaN)} " +
                        "lon=${inputData.getDouble(KEY_BACKFILL_LON, Double.NaN)}",
                    "WARN",
                )
                return Result.success()
            }

            ProcessExitLogger.logRecentExitsOnce(context, appLogDao)

            val requested = WorkInput.from(inputData)
            // When the in-process tap fetch is still running in this live process, await it BEFORE
            // deferForStartupCooldown: awaiting consumes zero DB/CPU work and keeps this expedited
            // CONNECTED job bound as an OS unfreeze + network lease across the inline fetch (even
            // right after a cold start; Fold 7 2026-12-22,
            // plans/261222-tap-forecast-refresh-survives-freecess.md). If this process dies
            // mid-await, WorkManager restarts the worker in a fresh process where awaitInFlight
            // returns null and the fallback rescues the fetch.
            if (requested.tapFallback && requested.targetSourceId != null) {
                val inlineOk = AndroidTapForecastRefresher.run.awaitInFlight(requested.targetSourceId)
                if (inlineOk == true) {
                    appLogDao.log(
                        com.weatherwidget.shared.util.TapForecastRefreshRun.TAG,
                        "source=${requested.targetSourceId} reason=${requested.currentTempReason} phase=fallback_skip cause=inline_succeeded",
                        "INFO",
                    )
                    return Result.success()
                }
            }
            deferForStartupCooldown(requested)?.let { return it }
            deferForInteraction(requested)?.let { return it }
            val input = dropSatisfiedForce(requested)
            // The retry of a tap's in-process fetch: nothing left to do once that fetch succeeded.
            if (requested.tapFallback && requested.forceRefresh && !input.forceRefresh) {
                appLogDao.log(
                    com.weatherwidget.shared.util.TapForecastRefreshRun.TAG,
                    "source=${input.targetSourceId} reason=${input.currentTempReason} phase=fallback_skip cause=satisfied",
                    "INFO",
                )
                return Result.success()
            }
            if (requested.tapFallback) {
                appLogDao.log(
                    com.weatherwidget.shared.util.TapForecastRefreshRun.TAG,
                    "source=${input.targetSourceId} reason=${input.currentTempReason} phase=fallback_run attempt=$runAttemptCount",
                    "INFO",
                )
            }
            val device = measureDeviceContext()
            if (device.isScreenInteractive) UsageHoursTracker.sight(context) else UsageHoursTracker.advance(context)
            PreUnplugFetchScheduler.runner(context).observePower(device.isCharging)
            appLogDao.log("SYNC_START", input.syncStartLine(device))

            // No global "just fetched, skip" gate here. Per-source freshness is enforced one layer
            // down, in ForecastRepository.getWeatherData → ForecastFetchCoordinator.requiresNetworkFetch
            // (per-source isStale against the same fetchContext). A global timestamp can defer a
            // genuinely stale source for the whole cooldown window (code-review M4).

            // Emitted here rather than at Application.onCreate: the migration runs before the database
            // is safe to touch, so it leaves its report in prefs for the first worker run to persist.
            // This block owns the database half of that migration too — purging the forecast rows filed
            // at the retired sentinel, which prefs-clearing alone left free to resurrect it. It sits
            // above every ActiveLocationResolver.resolve() call in this file on purpose.
            completeLegacyDefaultMigration()

            if (input.uiOnlyRefresh) {
                return fullSyncPipeline.run(input, device) { stopReason }
            }

            // Everything that is not a repaint runs on the low-priority sync pool, so it yields the
            // CPU to paints and taps (SyncDispatcher). The UI-only repaint above stays where it was.
            return withSyncWakeLock {
                kotlinx.coroutines.withContext(syncDispatcherProvider()) {
                    if (input.observationBackfillMode) {
                        handleObservationBackfillWork(input)
                    } else if (input.postSyncActuals) {
                        handlePostSyncActualsWork(input)
                    } else if (input.currentTempOnly) {
                        handleCurrentTempOnlyWork(input, device).also {
                            // Bootstraps the due-time sync after an install/upgrade on a charger; a no-op once one is pending.
                            runCatching { DueWakePlanner.plan(context, weatherRepository, widgetStateManager, appLogDao, onlyIfMissing = true) }
                                .onFailure { e -> if (e is kotlinx.coroutines.CancellationException) throw e else Log.w(TAG, "Due-wake planning failed", e) }
                        }
                    } else if (input.nonPrimaryCurrentTempOnly) {
                        handleNonPrimaryCurrentTempOnlyWork(input, device)
                    } else {
                        fullSyncPipeline.run(input, device) { stopReason }
                    }
                }
            }
        }

        /** The tail of a targeted forecast sync: `:shared` [com.weatherwidget.shared.util.TargetedForecastSyncRun.runTail]. */
        private suspend fun handlePostSyncActualsWork(input: WorkInput): Result {
            val location = ActiveLocationResolver.resolve(context, widgetStateManager, WeatherDatabase.getDatabase(context).forecastDao())
            if (location == null) {
                appLogDao.log(com.weatherwidget.shared.util.TargetedForecastSyncRun.TAG_RESULT, "skipped=no_location", "INFO")
                return Result.success()
            }
            WidgetTargetedSync.run.runTail(targetedSyncHost(location), input.postSyncSourceIds, input.postSyncFollowUps)
            return Result.success()
        }

        internal fun targetedSyncHost(location: Pair<Double, Double>) = AndroidTargetedSyncHost(
            context, weatherRepository, widgetStateManager, appLogDao, metarRefresher, location,
        )

        private suspend fun withSyncWakeLock(block: suspend () -> Result): Result {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WeatherWidget:Sync")?.apply {
                setReferenceCounted(false)
            }
            wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
            return try {
                block()
            } finally {
                try {
                    if (wakeLock?.isHeld == true) {
                        wakeLock.release()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "WakeLock release failed", e)
                }
            }
        }

        /**
         * The startup cooldown: while a user-facing process start is still fresh, every run except a
         * UI-only repaint is turned away and replayed later ([StartupCooldown]). The repaint is the
         * one thing a cold process owes the user; everything else — fetches, observation backfills,
         * actuals recomputes — is what made the taps slow.
         *
         * Returns the result to hand back when the run was deferred, or null to proceed.
         */
        private suspend fun deferForStartupCooldown(input: WorkInput): Result? {
            if (input.uiOnlyRefresh) return null
            val cooldown = startupCooldownProvider()
            val nowElapsedMs = SystemClock.elapsedRealtime()
            val remainingMs = cooldown.remainingMs(nowElapsedMs)
            if (remainingMs <= 0L) return null
            val cause = cooldown.deferCause(nowElapsedMs)
            val delayMs = remainingMs.coerceAtLeast(StartupCooldown.MIN_DEFERRAL_MS)
            // The fetch waits; the feedback must not. A setup-screen location change saved inside
            // the cooldown (open the app cold, pick a place within 30 s) would otherwise leave the
            // previous city on screen for the whole deferral. Decide now — interstitial, or (banner
            // mode) adopt the new site's fresh cache and drop the banner; both are local reads and a
            // repaint. An adoption is carried to the replay so it is not repeated; the interstitial
            // decision is idempotent and the replay simply repeats it.
            var adopted = input.locationCacheAdopted
            input.locationChangePlace?.takeIf { !adopted }?.let { place ->
                ActiveLocationResolver.resolve(context, widgetStateManager, WeatherDatabase.getDatabase(context).forecastDao())
                    ?.let { (lat, lon) ->
                        if (input.locationChangeBanner) {
                            adopted = painter.adoptCachedNewSite(place, lat, lon)
                        } else {
                            painter.paintLocationChangeInterstitial(place, lat, lon)
                        }
                    }
            }
            val replayData = if (adopted && !input.locationCacheAdopted) {
                Data.Builder().putAll(inputData).putBoolean(KEY_LOCATION_CACHE_ADOPTED, true).build()
            } else {
                inputData
            }
            val (outcome, detail) =
                WidgetWorkScheduler.enqueueStartupDeferred(context, replayData, delayMs, excludeId = id)
            appLogDao.log(
                "SYNC_DEFERRED_STARTUP",
                "reason=${input.currentTempReason} force=${input.forceRefresh} " +
                    "currentOnly=${input.currentTempOnly} backfill=${input.observationBackfillMode} " +
                    "processAgeMs=${WeatherWidgetApp.processAgeMs()} delayMs=$delayMs cause=$cause " +
                    "outcome=${outcome.logValue} $detail",
                "INFO",
            )
            return Result.success()
        }

        /**
         * A timed repaint yields to a user who is interacting ([WidgetTimedRepaintGate]). The widgets
         * are left to [WidgetPreemptionSettler], which repaints them once taps settle, so this run
         * ends normally and re-enqueues nothing.
         *
         * Returns the result to hand back when the run was deferred, or null to proceed.
         */
        private suspend fun deferForInteraction(input: WorkInput): Result? {
            if (!input.uiOnlyRefresh) return null
            val trigger = WidgetTimedRepaintGate.triggerFor(input.currentTempReason) ?: return null
            if (WidgetTimedRepaintGate.admit(appLogDao, trigger)) return null
            val ids = AppWidgetManager.getInstance(context)
                .getAppWidgetIds(ComponentName(context, WeatherWidgetProvider::class.java))
            WidgetPreemptionSettler.recordPreempted(context, ids.toList(), weatherRepository)
            return Result.success()
        }

        /**
         * A forced request that has already been satisfied runs unforced.
         *
         * "Satisfied" = the target (one source, or the full fetch) succeeded AFTER the request was
         * made. The case this exists for: a toggle-forced sync fetched, then the install killed the
         * process during its recompute, and WorkManager re-ran the whole thing as `force=true` with
         * `lastFullFetch=26s ago` — 50 s of work for data it already had. Requests that carry no
         * request time (0) are left alone.
         */
        private suspend fun dropSatisfiedForce(input: WorkInput): WorkInput {
            if (!input.forceRefresh || input.uiOnlyRefresh || input.requestedAtMs <= 0L) return input
            val satisfiedAtMs = forcedTargetLastSuccessMs(input.targetSourceId)
            if (!ForcedRefreshSatisfaction.isSatisfied(input.requestedAtMs, satisfiedAtMs)) return input
            appLogDao.log(
                "FORCED_REFRESH_SATISFIED",
                "reason=${input.currentTempReason} target=${input.targetSourceId ?: "all"} " +
                    "requestedAt=${input.requestedAtMs} satisfiedAt=$satisfiedAtMs deferred=${input.startupDeferred}",
                "INFO",
            )
            return input.copy(forceRefresh = false)
        }

        private suspend fun forcedTargetLastSuccessMs(targetSourceId: String?): Long {
            if (targetSourceId == null) return weatherRepository.lastNetworkFetchTimeMs
            val location =
                ActiveLocationResolver.resolve(
                    context,
                    widgetStateManager,
                    WeatherDatabase.getDatabase(context).forecastDao(),
                ) ?: return 0L
            return FetchMetadata.getLastForecastSourceSuccessTime(
                context,
                targetSourceId,
                location.first,
                location.second,
            )
        }

        /**
         * Database half of [LegacyDefaultLocationMigration]: deletes the forecast rows filed at the
         * retired Google-HQ sentinel, then persists the migration's deferred report.
         *
         * Purge **before** consuming the report. The pending report is what suppresses the
         * cached-weather fallback in [ActiveLocationResolver.resolve]; consuming it after a failed
         * purge would re-open that fallback with the rows still sitting there, which is precisely the
         * resurrection this fixes. A failure therefore leaves the flag set and retries next run —
         * never fatal, since a cleanup step must not fail a sync.
         */
        private suspend fun completeLegacyDefaultMigration() {
            if (!LegacyDefaultLocationMigration.isPurgePending(context)) return
            val purged = try {
                WeatherDatabase.getDatabase(context).forecastDao().deleteForecastsAtSite(
                    LegacyDefaultLocationMigration.LEGACY_DEFAULT_LAT,
                    LegacyDefaultLocationMigration.LEGACY_DEFAULT_LON,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                appLogDao.logException(
                    "LOCATION_MIGRATION",
                    "Sentinel forecast purge failed; leaving the flag set to retry next run",
                    e,
                )
                return
            }
            LegacyDefaultLocationMigration.consumePendingReport(context)?.let { report ->
                appLogDao.log("LOCATION_MIGRATION", "$report rows_purged=$purged", "INFO")
            }
        }

        // ---- work-mode handlers ----

        private suspend fun handleObservationBackfillWork(input: WorkInput): Result =
            handleWorkerExceptions(
                appLogDao = appLogDao,
                cancellationTag = "OBS_BACKFILL_CANCELLED",
                cancellationMessage = "Observation backfill cancelled. reason=${input.backfillReason} stopReason=$stopReason",
                errorTag = com.weatherwidget.shared.observations.HourlyObservationBackfillPolicy.TAG_EXCEPTION,
                errorMessage = "Observation backfill failed (reason=${input.backfillReason})",
                onException = { Result.failure() },
            ) {
                if (!input.backfillLat.isFinite() || !input.backfillLon.isFinite()) {
                    // Enqueued without an explicit location. Skipping loses nothing; fetching would
                    // file observations under a coordinate nobody chose, and a mis-keyed row is a
                    // permanent LocationMatch fragment that selectNearestSite silently drops later.
                    appLogDao.log(
                        com.weatherwidget.shared.observations.HourlyObservationBackfillPolicy.TAG_SKIP,
                        "reason=${input.backfillReason} cause=no_location",
                        "INFO",
                    )
                    return@handleWorkerExceptions Result.success()
                }
                if (input.backfillDaily) {
                    // The daily pass is need-gated and has no retry ladder or cooldown of its own: a
                    // fill NWS never answered is asked again by the next sync or Refresh tap.
                    // The shared entry gates on the visible sources and logs NWS_DAILY_BACKFILL_RESULT.
                    val result = weatherRepository.backfillNwsObservationsIfNeeded(
                        input.backfillLat, input.backfillLon, widgetStateManager.getVisibleSourcesOrder(), input.backfillReason,
                    )
                    if ((result?.rows ?: 0) > 0) painter.refreshWidgetsFromCache()
                    return@handleWorkerExceptions Result.success()
                }
                if (WidgetBackfillDeferral.yieldIfBusy(
                        context = context,
                        appLogDao = appLogDao,
                        latitude = input.backfillLat,
                        longitude = input.backfillLon,
                        lookbackHours = input.backfillHours,
                        reason = input.backfillReason,
                        attempt = input.backfillAttempt,
                    )
                ) {
                    return@handleWorkerExceptions Result.success()
                }
                appLogDao.log(
                    "OBS_HOURLY_BACKFILL_RUN",
                    "reason=${input.backfillReason} lat=${input.backfillLat} lon=${input.backfillLon} lookbackHours=${input.backfillHours}",
                    "INFO",
                )
                // The gap check's cooldown runs from here — a backfill that actually started — not
                // from the request, so a request dropped before it ran is asked again
                // (HourlyBackfillGate). Stamped BEFORE the fetch so an attempt that throws or is killed
                // still counts: stamping after it let a crashing backfill look "dropped" and be
                // re-requested on every repaint.
                widgetStateManager.markObservationBackfillAttempted(
                    com.weatherwidget.widget.handlers.observationBackfillSiteKey(input.backfillLat, input.backfillLon),
                )
                val result = try {
                    weatherRepository.backfillRecentNwsObservations(input.backfillLat, input.backfillLon, input.backfillHours)
                } finally {
                    WidgetBackfillDeferral.policy.onBackfillFinished()
                }
                appLogDao.log(
                    com.weatherwidget.shared.observations.HourlyObservationBackfillPolicy.TAG_RESULT,
                    com.weatherwidget.shared.observations.HourlyObservationBackfillPolicy.resultLogMessage(
                        input.backfillReason, input.backfillAttempt, result,
                    ),
                    "INFO",
                )
                com.weatherwidget.shared.observations.ObservationBackfillRetryPolicy.nextRetryDelayMs(result.unreachable, input.backfillAttempt)?.let { delayMs ->
                    val nextAttempt = input.backfillAttempt + 1
                    WidgetWorkScheduler.enqueueObservationBackfillRetry(
                        context = context,
                        latitude = input.backfillLat,
                        longitude = input.backfillLon,
                        lookbackHours = input.backfillHours,
                        reason = input.backfillReason,
                        attempt = nextAttempt,
                        delayMs = delayMs,
                    )
                    appLogDao.log(
                        com.weatherwidget.shared.observations.ObservationBackfillRetryPolicy.LOG_TAG,
                        com.weatherwidget.shared.observations.ObservationBackfillRetryPolicy.logMessage(
                            input.backfillReason, nextAttempt, delayMs,
                        ),
                        "INFO",
                    )
                }
                painter.refreshWidgetsFromCache()
                Result.success()
            }

        private suspend fun handleCurrentTempOnlyWork(
            input: WorkInput,
            device: DeviceContext,
        ): Result {
            val startMs = SystemClock.elapsedRealtime()
            appLogDao.log(
                "CURR_FETCH_WORK_START",
                "id=$id reason=${input.currentTempReason} isPlugged=${device.isCharging} isInteractive=${device.isScreenInteractive} opportunistic=${input.opportunisticCurrentTemp}",
            )

            return try {
                val isManual = input.forceRefresh ||
                    input.userInteraction ||
                    input.currentTempReason.contains("manual") ||
                    input.currentTempReason.contains("force")
                // On battery a background run fetches the primary source only, whatever the request
                // was built with: a charging-loop request enqueued while plugged in carries no target
                // (= every visible source) and can run after the unplug, now that the screen-on
                // battery loop lets it through (performance/261003-observations-every-20-min-on-battery-screen-on.md).
                val targetSourceId = input.targetSourceId
                    ?: if (!isManual) {
                        CurrentTempFetchPolicy.opportunisticTargetSourceId(
                            isCharging = device.isCharging,
                            primarySourceId = widgetStateManager.getPrimarySource().id,
                        )
                    } else {
                        null
                    }
                val targetSource = targetSourceId?.let(WeatherSource::fromId)
                val location = if (CurrentTempFetchPolicy.shouldFetchNow(
                        isCharging = device.isCharging,
                        isScreenInteractive = device.isScreenInteractive,
                        isOpportunisticContext = input.opportunisticCurrentTemp,
                        batteryLevel = device.batteryLevel,
                        isManual = isManual,
                        watchArmed = widgetStateManager.hasAnyNotificationWatchArmed(),
                    )
                ) {
                    ActiveLocationResolver.resolve(context, widgetStateManager, WeatherDatabase.getDatabase(context).forecastDao())
                        ?: return painter.renderNoLocationAndFinish("current_temp_only")
                } else {
                    null
                }
                // Settle climate normals in parallel with the current-temp fetch and paint, never
                // before them: a failed archive call is retried on the next routine refresh
                // (plans/261122-climate-normals-retry-on-routine-refresh.md).
                kotlinx.coroutines.coroutineScope {
                    if (location != null) {
                        launch {
                            weatherRepository.settleClimateNormals(location.first, location.second, reason = "current_temp")
                        }
                    }
                    val outcome = if (location == null) {
                        appLogDao.log(
                            "CURR_FETCH_SKIP",
                            "reason=${input.currentTempReason} policy_blocked charging=${device.isCharging} battery=${device.batteryLevel} " +
                                "cutoff=${CurrentTempFetchPolicy.OPPORTUNISTIC_MIN_BATTERY_PERCENT} " +
                                "interactive=${device.isScreenInteractive} opportunistic=${input.opportunisticCurrentTemp}",
                            "INFO",
                        )
                        CurrentFetchOutcome.POLICY_BLOCKED
                    } else {
                        fetchCurrentTemp(input, targetSource, location)
                    }
                    val resultMessage = outcome.resultMessage
                    val fetchDurationMs = outcome.fetchDurationMs
                    val attemptedSourceCount = outcome.attemptedSourceCount
                    val nowcastFetched = outcome.nowcastFetched
                    val metarFetched = outcome.metarFetched

                    // The current-temp loop is where fresh observations actually land, so the watch is
                    // evaluated here too — waiting for the next full sync could delay the alert by hours.
                    // `location` is scoped to the fetch branch above; a policy-blocked run had no fetch
                    // and so has nothing new to compare.
                    outcome.fetchedLocation?.let { (lat, lon) ->
                        try {
                            com.weatherwidget.notify.DominantTempChangeNotifier.check(
                                context = context,
                                repository = weatherRepository,
                                stateManager = widgetStateManager,
                                appLogDao = appLogDao,
                                lat = lat,
                                lon = lon,
                                origin = "current_temp_only",
                            )
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            appLogDao.logException("DOMINANT_TEMP_WATCH", "check failed (current_temp_only)", e)
                        }
                        try {
                            com.weatherwidget.notify.RainStartNotifier.check(
                                context = context,
                                stateManager = widgetStateManager,
                                appLogDao = appLogDao,
                                lat = lat,
                                lon = lon,
                                origin = "current_temp_only",
                            )
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            appLogDao.logException(
                                com.weatherwidget.shared.notify.RainStartWatchRunner.LOG_TAG,
                                "check failed (current_temp_only)",
                                e,
                            )
                        }
                    }

                    val skipRepaint = !nowcastFetched && !metarFetched && CurrentTempFetchPolicy.shouldSkipPostRunRepaint(
                        policyBlocked = resultMessage == "skipped_policy_blocked",
                        fetchFailed = resultMessage.startsWith("fetch_failure"),
                        attemptedSourceCount = attemptedSourceCount,
                    )
                    val cacheRefreshDurationMs = if (skipRepaint) {
                        appLogDao.log(
                            "CURR_PAINT_SKIP",
                            "reason=${input.currentTempReason} result=$resultMessage attemptedSources=$attemptedSourceCount",
                            "INFO",
                        )
                        0L
                    } else {
                        val cacheRefreshStartMs = SystemClock.elapsedRealtime()
                        painter.refreshWidgetsFromCache()
                        SystemClock.elapsedRealtime() - cacheRefreshStartMs
                    }

                    // Run radar sampling + Aviation TAF refresh after actual-temp paint on
                    // background-priority threads (like settleClimateNormals above) so slow NOAA
                    // GeoServer or TAF calls never hold back the widget's updated temperature
                    // (plans/261218-desktop-fast-actual-temp-after-resume.md).
                    outcome.deferredEnrichments?.let { runEnrichments ->
                        launch(syncDispatcherProvider()) {
                            try {
                                val changed = runEnrichments()
                                outcome.fetchedLocation?.let { (lat, lon) ->
                                    try {
                                        com.weatherwidget.notify.RainStartNotifier.check(
                                            context = context,
                                            stateManager = widgetStateManager,
                                            appLogDao = appLogDao,
                                            lat = lat,
                                            lon = lon,
                                            origin = "current_temp_enrichment",
                                        )
                                    } catch (e: kotlinx.coroutines.CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        appLogDao.logException(
                                            com.weatherwidget.shared.notify.RainStartWatchRunner.LOG_TAG,
                                            "check failed (current_temp_enrichment)",
                                            e,
                                        )
                                    }
                                }
                                if (changed) {
                                    WidgetWorkScheduler.enqueueUiRepaint(context, reason = "current_temp_enrichment")
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                appLogDao.logException("CURR_ENRICHMENT", "post-paint radar/TAF failed", e)
                            }
                        }
                    }

                    WidgetLoopScheduler.manageCurrentTempLoopAfterRun(context, appLogDao, device, ignoreRunningWorkId = id)

                    val totalDurationMs = SystemClock.elapsedRealtime() - startMs
                    if (totalDurationMs > 500) {
                        appLogDao.log(
                            "SYNC_PERF_CURRENT",
                            "reason=${input.currentTempReason} total=${totalDurationMs}ms fetch=${fetchDurationMs}ms widgets=${cacheRefreshDurationMs}ms",
                            "INFO",
                        )
                    }

                    appLogDao.log(
                        "CURR_FETCH_WORK_RESULT",
                        "id=$id reason=${input.currentTempReason} result=$resultMessage",
                        "INFO",
                    )
                }
                Result.success()
            } catch (e: kotlinx.coroutines.CancellationException) {
                val durationMs = SystemClock.elapsedRealtime() - startMs
                appLogDao.log(
                    "CURR_FETCH_CANCELLED",
                    "CurrentTemp fetch cancelled. reason=${input.currentTempReason} stopReason=$stopReason durationMs=$durationMs msg=${e.message}",
                    "INFO",
                )
                throw e
            } catch (e: Exception) {
                val durationMs = SystemClock.elapsedRealtime() - startMs
                appLogDao.logException("CURR_FETCH_EXCEPTION", "CurrentTemp fetch failed (reason=${input.currentTempReason}, duration=${durationMs}ms)", e)
                WidgetLoopScheduler.manageCurrentTempLoopAfterRun(context, appLogDao, device, ignoreRunningWorkId = id)
                Result.retry()
            }
        }

        /** What [handleCurrentTempOnlyWork]'s fetch did; [fetchedLocation] null = no fetch happened. */
        private data class CurrentFetchOutcome(
            val resultMessage: String,
            val fetchDurationMs: Long,
            val attemptedSourceCount: Int,
            // The dominant-temp watch reuses the location this run actually fetched for.
            val fetchedLocation: Pair<Double, Double>?,
            // A fetched nowcast changes what the header shows even when no source was attempted.
            val nowcastFetched: Boolean,
            // A fetched METAR pull updates station-network borrowers even when CurrentConditionsRun had 0 feeds.
            val metarFetched: Boolean = false,
            // Radar + TAF enrichments deferred until after widget paint.
            val deferredEnrichments: (suspend () -> Boolean)? = null,
        ) {
            companion object {
                val POLICY_BLOCKED = CurrentFetchOutcome("skipped_policy_blocked", 0L, 0, null, false, false, null)
            }
        }

        /**
         * The fetch of [handleCurrentTempOnlyWork]: current temps, the due METAR/Synoptic pulls and the
         * nowcast. Split out (2026-11-19): the conditionally assigned `var`s it replaces are the shape
         * whose dex ART rejected (plans/261119-split-oversized-android-suspend-functions.md).
         */
        private suspend fun fetchCurrentTemp(
            input: WorkInput,
            targetSource: WeatherSource?,
            location: Pair<Double, Double>,
        ): CurrentFetchOutcome {
            val fetchStartMs = SystemClock.elapsedRealtime()
            var deferredEnrichments: (suspend () -> Boolean)? = null
            val refreshResult = weatherRepository.refreshCurrentTemperature(
                latitude = location.first,
                longitude = location.second,
                source = targetSource,
                reason = input.currentTempReason,
                forceRefresh = input.forceRefresh,
                onEnrichmentsReady = { deferredEnrichments = it },
            )
            val fetchDurationMs = SystemClock.elapsedRealtime() - fetchStartMs
            // Only fires when a no-actuals source is the DISPLAYED one, so the curve the
            // user is looking at refreshes on the same schedule as the forecast beside it.
            val metarResult = metarRefresher.refreshIfDueResult(
                setOf(MetarFetchPolicy.Tier.PRIMARY), location.first, location.second,
                reason = input.currentTempReason,
            )
            val nowcastFetched = try {
                nowcastRefresher.refreshIfDue(location.first, location.second, reason = input.currentTempReason)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                appLogDao.logException("NOWCAST_FETCH", "refresh failed (current_temp_only)", e)
                false
            }
            val attempted = refreshResult.getOrNull()
            val failure = refreshResult.exceptionOrNull()
            if (failure != null) {
                appLogDao.log("CURR_FETCH_FAIL", "reason=${input.currentTempReason} ${failure.message}", "ERROR")
            }
            return CurrentFetchOutcome(
                resultMessage = if (failure != null) "fetch_failure:${failure.message}" else "success",
                fetchDurationMs = fetchDurationMs,
                attemptedSourceCount = attempted ?: 0,
                fetchedLocation = location,
                nowcastFetched = nowcastFetched,
                metarFetched = metarResult.fetched > 0,
                deferredEnrichments = deferredEnrichments,
            )
        }

        private suspend fun handleNonPrimaryCurrentTempOnlyWork(
            input: WorkInput,
            device: DeviceContext,
        ): Result {
            val startMs = SystemClock.elapsedRealtime()
            appLogDao.log(
                "NONPRIMARY_FETCH_START",
                "id=$id reason=${input.currentTempReason} isPlugged=${device.isCharging} isInteractive=${device.isScreenInteractive}",
                "INFO",
            )

            return try {
                val appWidgetManager = AppWidgetManager.getInstance(context)
                val componentName = ComponentName(context, WeatherWidgetProvider::class.java)
                val appWidgetIds = appWidgetManager.getAppWidgetIds(componentName)
                val activeSourceIds = appWidgetIds.map { widgetStateManager.getCurrentDisplaySource(it).id }.distinct().toSet()
                // Only sources still fetched in the background (viewed in the last 8 days, or
                // displayed): the rest are on demand (SourceFetchGate). Fails open to every source.
                val visibleSources = SourceFetchGateLoader.backgroundSources(
                    context,
                    widgetStateManager,
                    ActiveLocationResolver.resolve(context, widgetStateManager, WeatherDatabase.getDatabase(context).forecastDao()),
                )
                val nonActiveSources = visibleSources.filter { it.id !in activeSourceIds }

                var resultMessage = "success"
                var fetchDurationMs = 0L

                if (nonActiveSources.isEmpty()) {
                    resultMessage = "no_non_active_visible_sources"
                } else {
                    val location = ActiveLocationResolver.resolve(context, widgetStateManager, WeatherDatabase.getDatabase(context).forecastDao())
                        ?: return painter.renderNoLocationAndFinish("non_primary_current_temp")
                    val fetchStartMs = SystemClock.elapsedRealtime()
                    var successCount = 0
                    var failCount = 0
                    for (source in nonActiveSources) {
                        val refreshResult = weatherRepository.refreshCurrentTemperature(
                            latitude = location.first,
                            longitude = location.second,
                            source = source,
                            reason = "non_primary_${input.currentTempReason}",
                            forceRefresh = input.forceRefresh,
                        )
                        refreshResult.fold(
                            onSuccess = { successCount++ },
                            onFailure = { failCount++ },
                        )
                    }
                    fetchDurationMs = SystemClock.elapsedRealtime() - fetchStartMs
                    resultMessage = "success=$successCount fail=$failCount"
                }

                // Outside the nonActiveSources guard on purpose: a consumer can be visible while
                // every widget happens to display something else, and its actuals still need
                // refreshing. Resolves the location itself for the same reason.
                if (MetarFetchPolicy.consumers(visibleSources).isNotEmpty()) {
                    ActiveLocationResolver.resolve(
                        context, widgetStateManager, WeatherDatabase.getDatabase(context).forecastDao(),
                    )?.let { (lat, lon) ->
                        metarRefresher.refreshIfDue(
                            setOf(MetarFetchPolicy.Tier.NON_PRIMARY), lat, lon,
                            reason = "nonprimary_${input.currentTempReason}",
                        )
                    }
                }

                val cacheRefreshStartMs = SystemClock.elapsedRealtime()
                painter.refreshWidgetsFromCache()
                val cacheRefreshDurationMs = SystemClock.elapsedRealtime() - cacheRefreshStartMs

                WidgetLoopScheduler.manageNonPrimaryLoopAfterRun(context, appLogDao, device)

                val totalDurationMs = SystemClock.elapsedRealtime() - startMs
                appLogDao.log(
                    "NONPRIMARY_FETCH_RESULT",
                    "id=$id reason=${input.currentTempReason} result=$resultMessage total=${totalDurationMs}ms fetch=${fetchDurationMs}ms widgets=${cacheRefreshDurationMs}ms",
                    "INFO",
                )
                Result.success()
            } catch (e: kotlinx.coroutines.CancellationException) {
                val durationMs = SystemClock.elapsedRealtime() - startMs
                appLogDao.log(
                    "NONPRIMARY_FETCH_CANCELLED",
                    "reason=${input.currentTempReason} durationMs=$durationMs msg=${e.message}",
                    "INFO",
                )
                throw e
            } catch (e: Exception) {
                val durationMs = SystemClock.elapsedRealtime() - startMs
                appLogDao.logException("NONPRIMARY_FETCH_EXCEPTION", "NonPrimary fetch failed (reason=${input.currentTempReason}, duration=${durationMs}ms)", e)
                WidgetLoopScheduler.manageNonPrimaryLoopAfterRun(context, appLogDao, device)
                Result.retry()
            }
        }

        // ---- diagnostics ----

        private fun measureDeviceContext(): DeviceContext = DeviceContext.measure(context, weatherRepository.lastNetworkFetchTimeMs)

        /**
         * Never fabricates a place name. This used to answer "Mountain View, CA" for the hard-default
         * coordinates, which is how a user with no resolvable location ended up seeing Google HQ's
         * weather labelled as their own. A coordinate string is the honest fallback.
         */
        // ---- constants ----

        companion object {
            private const val TAG = "WeatherWidgetWorker"

            // No DEFAULT_LAT/DEFAULT_LON. "No location" is the absence of coordinates, not a
            // stand-in for one; the retired Google-HQ values survive only in
            // LegacyDefaultLocationMigration, which erases them from upgrading installs.
            /** Swappable so a worker test can put the process inside or outside the cooldown. */
            @androidx.annotation.VisibleForTesting
            internal var startupCooldownProvider: () -> StartupCooldown = { WeatherWidgetApp.startupCooldown() }

            /** The pool non-repaint runs execute on; replaceable so a test can observe or inline it. */
            @androidx.annotation.VisibleForTesting
            internal var syncDispatcherProvider: () -> kotlinx.coroutines.CoroutineDispatcher = { SyncDispatcher.dispatcher }

            const val KEY_UI_ONLY_REFRESH = "ui_only_refresh"
            const val KEY_FORCE_REFRESH = "force_refresh"
            const val KEY_LOCATION_CANDIDATE_REFRESH = "location_candidate_refresh"
            const val KEY_CURRENT_TEMP_ONLY = "current_temp_only"
            const val KEY_NONPRIMARY_CURRENT_TEMP_ONLY = "nonprimary_current_temp_only"
            const val KEY_CURRENT_TEMP_OPPORTUNISTIC = "current_temp_opportunistic"
            const val KEY_CURRENT_TEMP_REASON = "current_temp_reason"
            const val KEY_USER_INTERACTION = "current_temp_user_interaction"
            const val KEY_TARGET_SOURCE = "target_source"
            const val KEY_OBSERVATION_BACKFILL_ONLY = "observation_backfill_only"
            /** The post-sync actuals tail of a targeted forecast sync (`:shared` TargetedForecastSyncRun.runTail). */
            const val KEY_POST_SYNC_ACTUALS = "post_sync_actuals"
            /** Comma-joined source ids the tail was requested for (TargetedForecastSyncRun.encodeSources). */
            const val KEY_POST_SYNC_SOURCES = "post_sync_sources"
            /** Comma-joined SourceFetchTable.FollowUp names deferred to the tail (SourceFetchTable.encodeFollowUps). */
            const val KEY_POST_SYNC_FOLLOW_UPS = "post_sync_follow_ups"
            const val KEY_OBSERVATION_BACKFILL_HOURS = "observation_backfill_hours"
            const val KEY_OBSERVATION_BACKFILL_REASON = "observation_backfill_reason"
            /** Retry number of an observation backfill (0 = first run); see [com.weatherwidget.shared.observations.ObservationBackfillRetryPolicy]. */
            const val KEY_OBSERVATION_BACKFILL_ATTEMPT = "observation_backfill_attempt"
            /** An observation backfill that runs the shared daily gap-fill pass instead of the recent one. */
            const val KEY_OBSERVATION_BACKFILL_DAILY = "observation_backfill_daily"
            const val KEY_BACKFILL_LAT = "backfill_lat"
            const val KEY_BACKFILL_LON = "backfill_lon"

            /**
             * Set at ENQUEUE time when [com.weatherwidget.data.local.WeatherDatabase.isTestingMode]
             * is true, and honoured at RUN time regardless of the flag's state then.
             *
             * Testing mode redirects the database and the preference files, but NOT WorkManager,
             * which is process-wide and persists to `no_backup/androidx.work.workdb`. A job enqueued
             * by an instrumented test therefore outlives the test process — and by the time it runs
             * the flag is off, so [doWork]'s own testing-mode guard waves it through and it fetches
             * for real against the production database. That is how a test fixture's location
             * (Austin, TX) came to own 4,744 NWS observation rows on the emulator; see
             * plans/260820-backfill-test-leak-and-selfsustaining-loop.md.
             *
             * The taint has to ride in the WorkSpec because there is no other durable link between
             * "a test enqueued this" and the later process that executes it.
             */
            const val KEY_ENQUEUED_IN_TESTING = "enqueued_in_testing"

            /**
             * Wall-clock millis when a forced sync was requested. A forced request whose target has
             * been fetched successfully SINCE this time has already been satisfied — typically the
             * request itself ran, fetched, and was killed before finishing, and WorkManager is now
             * re-running it. Absent (0) on requests from paths that do not stamp it; those keep
             * their force.
             */
            const val KEY_REQUESTED_AT_MS = "requested_at_ms"

            /** Set on a run that [StartupCooldown] deferred and re-enqueued; for logs and tests. */
            const val KEY_STARTUP_DEFERRED = "startup_deferred"

            /**
             * Place name of the setup-screen location change this forced sync was enqueued for.
             * The run paints "Getting weather for {place}…" before it fetches, when the new site
             * has nothing cached — see `WidgetPaintCoordinator.paintLocationChangeInterstitial`.
             * Worker-owned on purpose: a fire-and-forget thread from the activity outlived it, and
             * in Robolectric outlived the *test*, racing the next one's environment.
             */
            const val KEY_LOCATION_CHANGE_PLACE = "location_change_place"

            /**
             * True when the save showed [LocationChangeBanner] over the previous render instead of
             * the interstitial; the run clears it before its final paint, or swaps it for the
             * "Tap to refresh" fallback when the fetch fails.
             */
            const val KEY_LOCATION_CHANGE_BANNER = "location_change_banner"

            /**
             * Set on a banner change's startup-deferred replay when the deferral already adopted the
             * new site's cache: the replay skips the probe and repaint (4.7 s of repeated work,
             * 2026-09-29) and goes straight to its unforced refresh.
             */
            const val KEY_LOCATION_CACHE_ADOPTED = "location_cache_adopted"

            /**
             * The user's manual Refresh: the displayed source writes its daily rows even when unchanged
             * ([com.weatherwidget.shared.util.DailyForecastWrite]).
             */
            const val KEY_USER_REFRESH = "user_refresh"

            /**
             * The WorkManager retry armed beside a tap's in-process fetch
             * ([com.weatherwidget.shared.util.TapForecastRefreshRun]): it ends at once when that fetch
             * has already succeeded, and runs the forced sync only when it did not (process frozen or
             * killed mid-fetch).
             */
            const val KEY_TAP_FALLBACK = "tap_fallback"

            /**
             * Settings → Refresh data: an untargeted forced sync skips the recently-viewed gate and
             * fetches every visible source ([com.weatherwidget.shared.util.SettingsRefreshAllSources]).
             */
            const val KEY_ALL_SOURCES = "all_sources"

            /**
             * With [KEY_ALL_SOURCES]: sources fetched or refreshed within 10 minutes at the click, not
             * forced ([com.weatherwidget.shared.util.SettingsRefreshAllSources.partition]).
             */
            const val KEY_SKIP_SOURCES = "skip_sources"
            const val DEFAULT_OBSERVATION_BACKFILL_HOURS = 72L
            const val WORK_NAME_LOCATION_CANDIDATE = "weather_widget_location_candidate"
            const val WAKELOCK_TIMEOUT_MS = 60_000L
        }
    }
