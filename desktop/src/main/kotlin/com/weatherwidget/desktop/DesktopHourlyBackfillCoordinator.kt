package com.weatherwidget.desktop

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.HourlyObservationBackfillPolicy
import com.weatherwidget.shared.observations.NwsGapFillRun
import com.weatherwidget.shared.observations.ObservationBackfillRetryPolicy
import com.weatherwidget.shared.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId

private const val TAG = "DesktopHourlyBackfill"

/**
 * Desktop coordinator for `:shared` [HourlyObservationBackfillPolicy] + [NwsGapFillRun.recent] +
 * [ObservationBackfillRetryPolicy], mirroring Android's `HourlyObservationBackfill` +
 * `WeatherWidgetWorker.handleObservationBackfillWork` without delaying fast wake temperature
 * publish (plans/261220-shared-hourly-observation-gap-backfill.md).
 */
internal class DesktopHourlyBackfillCoordinator(
    private val scope: CoroutineScope,
    private val log: suspend (tag: String, message: String, level: String) -> Unit,
    private val isExternalPending: () -> Boolean = { false },
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val zoneId: () -> ZoneId = ZoneId::systemDefault,
    private val retryDelaysMs: LongArray = ObservationBackfillRetryPolicy.RETRY_DELAYS_MS,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = Any()
    private val requestedAtBySourceKey = HashMap<String, Long>()
    private val attemptedAtBySiteKey = HashMap<String, Long>()
    private val activeJobsBySiteKey = HashMap<String, Job>()

    /**
     * Stamps the site's cooldown after another path (e.g. `NwsGapFillRun.dailyForSources` in
     * `postSyncTail` or Settings refresh) actually fetched NWS station history for this site.
     */
    fun markSiteAttempted(lat: Double, lon: Double, now: Long = nowMs()) {
        if (!lat.isFinite() || !lon.isFinite()) return
        val siteKey = HourlyObservationBackfillPolicy.observationBackfillSiteKey(lat, lon)
        synchronized(lock) {
            attemptedAtBySiteKey[siteKey] = now
        }
    }

    /**
     * Evaluates the site's stored [observations] over the last 72 h using `:shared`
     * [HourlyObservationBackfillPolicy.plan], and if an NWS observation gap needs repair, launches
     * a single-flight background backfill via [runBackfill] with [ObservationBackfillRetryPolicy]
     * retries. Returns the launched [Job], or `null` when skipped or already running.
     */
    suspend fun maybeLaunch(
        lat: Double,
        lon: Double,
        displaySource: WeatherSource,
        observations: List<ObservationReading>,
        reason: String,
        stillSameSite: () -> Boolean,
        stillDisplayed: () -> Boolean,
        runBackfill: suspend (lookbackHours: Long) -> NwsGapFillRun.RecentResult,
        onRowsStored: suspend () -> Unit,
    ): Job? {
        if (isExternalPending()) {
            Log.v(TAG, "${HourlyObservationBackfillPolicy.TAG_SKIP} trigger=$reason source=${displaySource.id} reason=pending_post_sync_tail")
            return null
        }

        val now = nowMs()
        val zone = zoneId()
        val nowLocal = Instant.ofEpochMilli(now).atZone(zone).toLocalDateTime()
        val graphStart = nowLocal.minusHours(HourlyObservationBackfillPolicy.DEFAULT_LOOKBACK_HOURS)

        val plan = HourlyObservationBackfillPolicy.plan(
            authoritativeLocation = lat to lon,
            observationsLat = lat,
            observationsLon = lon,
            displaySource = displaySource,
            graphStart = graphStart,
            graphEnd = nowLocal,
            observations = observations,
            nowMs = now,
            zone = zone,
            requestedAtMs = { sourceKey -> synchronized(lock) { requestedAtBySourceKey[sourceKey] ?: 0L } },
            attemptedAtMs = { siteKey -> synchronized(lock) { attemptedAtBySiteKey[siteKey] ?: 0L } },
            isPending = { siteKey ->
                synchronized(lock) { activeJobsBySiteKey[siteKey]?.isActive == true } || isExternalPending()
            },
        )

        when (plan) {
            is HourlyObservationBackfillPolicy.Plan.Skip -> {
                val src = HourlyObservationBackfillPolicy.sourceLog(displaySource, plan.actualsSource)
                if (plan.healthy) {
                    Log.v(TAG, "${HourlyObservationBackfillPolicy.TAG_SKIP} trigger=$reason $src reason=${plan.reason}")
                } else {
                    log(
                        HourlyObservationBackfillPolicy.TAG_SKIP,
                        "trigger=$reason $src reason=${plan.reason}",
                        plan.level,
                    )
                }
                return null
            }
            is HourlyObservationBackfillPolicy.Plan.Request -> {
                // Desktop handles WeatherAPI history via WeatherApiHistoryRun; only NWS uses NwsGapFillRun.recent.
                if (plan.actualsSource != WeatherSource.NWS) return null
                val src = HourlyObservationBackfillPolicy.sourceLog(displaySource, plan.actualsSource)

                var launched: Job? = null
                synchronized(lock) {
                    if (activeJobsBySiteKey[plan.siteKey]?.isActive == true) {
                        return null
                    }
                    requestedAtBySourceKey[plan.sourceKey] = now
                    val job = scope.launch(dispatcher) {
                        try {
                            log(
                                HourlyObservationBackfillPolicy.TAG_REQ,
                                "trigger=$reason $src reason=${plan.decisionReason} " +
                                    "gate=${plan.gateReason} lookbackHours=${plan.lookbackHours}",
                                "INFO",
                            )
                            executeWithRetries(
                                plan = plan,
                                triggerReason = reason,
                                stillSameSite = stillSameSite,
                                stillDisplayed = stillDisplayed,
                                runBackfill = runBackfill,
                                onRowsStored = onRowsStored,
                            )
                        } finally {
                            synchronized(lock) {
                                if (activeJobsBySiteKey[plan.siteKey] === launched) {
                                    activeJobsBySiteKey.remove(plan.siteKey)
                                }
                            }
                        }
                    }
                    launched = job
                    activeJobsBySiteKey[plan.siteKey] = job
                }
                return launched
            }
        }
    }

    private suspend fun executeWithRetries(
        plan: HourlyObservationBackfillPolicy.Plan.Request,
        triggerReason: String,
        stillSameSite: () -> Boolean,
        stillDisplayed: () -> Boolean,
        runBackfill: suspend (lookbackHours: Long) -> NwsGapFillRun.RecentResult,
        onRowsStored: suspend () -> Unit,
    ) {
        val backfillReason = "$triggerReason reason=${plan.decisionReason}"
        var attempt = 0
        while (true) {
            if (!stillSameSite()) return
            // Stamp attempt BEFORE fetching, matching Android WeatherWidgetWorker: a throwing or
            // failed fetch still counts toward the 30-min cooldown so it cannot spin every tick.
            synchronized(lock) {
                attemptedAtBySiteKey[plan.siteKey] = nowMs()
            }
            val result = try {
                runBackfill(plan.lookbackHours)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log(
                    HourlyObservationBackfillPolicy.TAG_EXCEPTION,
                    "reason=$backfillReason attempt=$attempt error=${e::class.simpleName}:${e.message}",
                    "WARN",
                )
                Log.w(TAG, "Hourly observation backfill failed ($backfillReason): ${e.message}")
                return
            }

            log(
                HourlyObservationBackfillPolicy.TAG_RESULT,
                HourlyObservationBackfillPolicy.resultLogMessage(backfillReason, attempt, result),
                if (result.unreachable) "WARN" else "INFO",
            )

            if (result.rowsFetched > 0 && stillDisplayed()) {
                try {
                    onRowsStored()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Post-backfill publish failed ($backfillReason): ${e.message}")
                }
            }

            if (!result.unreachable || attempt >= retryDelaysMs.size) {
                return
            }
            val delayMs = retryDelaysMs[attempt]
            attempt++
            log(
                ObservationBackfillRetryPolicy.LOG_TAG,
                ObservationBackfillRetryPolicy.logMessage(backfillReason, attempt, delayMs),
                "INFO",
            )
            delay(delayMs)
        }
    }
}
