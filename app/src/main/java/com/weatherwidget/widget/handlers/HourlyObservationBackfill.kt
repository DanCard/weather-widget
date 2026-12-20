package com.weatherwidget.widget.handlers

import android.content.Context
import androidx.work.ExistingWorkPolicy
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.log
import com.weatherwidget.data.local.toReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.observations.BackfillLocation
import com.weatherwidget.shared.observations.HourlyBackfillGate
import com.weatherwidget.shared.observations.HourlyObservationBackfillPolicy
import com.weatherwidget.widget.StartupFetchPolicy
import com.weatherwidget.widget.WeatherWidgetWorker
import com.weatherwidget.widget.WidgetBackfillDeferral
import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.widget.WidgetWorkScheduler
import java.time.LocalDateTime
import java.time.ZoneId

internal typealias HourlyBackfillDecision = HourlyObservationBackfillPolicy.Decision

@androidx.annotation.VisibleForTesting
internal fun resolveBackfillLocation(widgetLocation: Pair<Double, Double>?): BackfillLocation =
    HourlyObservationBackfillPolicy.resolveBackfillLocation(widgetLocation)

@androidx.annotation.VisibleForTesting
internal fun backfillSiteMismatchReason(
    fetch: BackfillLocation.Anchored,
    observationsLat: Double,
    observationsLon: Double,
): String? =
    HourlyObservationBackfillPolicy.backfillSiteMismatchReason(fetch, observationsLat, observationsLon)

@androidx.annotation.VisibleForTesting
internal fun evaluateHourlyBackfillNeed(
    displaySource: WeatherSource,
    graphStart: LocalDateTime,
    graphEnd: LocalDateTime,
    observations: List<ObservationEntity>,
    now: LocalDateTime = LocalDateTime.now(),
): HourlyBackfillDecision =
    HourlyObservationBackfillPolicy.evaluateNeed(
        displaySource = displaySource,
        graphStart = graphStart,
        graphEnd = graphEnd,
        observations = observations.map { it.toReading() },
        now = now,
        zone = ZoneId.systemDefault(),
    )

@androidx.annotation.VisibleForTesting
internal fun metarCloudBreakReason(sourceObservations: List<ObservationEntity>): String? =
    HourlyObservationBackfillPolicy.metarCloudBreakReason(sourceObservations.map { it.toReading() })

@androidx.annotation.VisibleForTesting
internal fun metarCloudGapReason(sourceObservations: List<ObservationEntity>): String? =
    HourlyObservationBackfillPolicy.metarCloudGapReason(sourceObservations.map { it.toReading() })

@androidx.annotation.VisibleForTesting
internal fun backfillActualsSource(
    displaySource: WeatherSource,
    lat: Double,
    lon: Double,
    preference: (WeatherSource) -> WeatherSource? = ActualsProviderResolver.preferenceSource(),
): WeatherSource =
    HourlyObservationBackfillPolicy.backfillActualsSource(displaySource, lat, lon, preference)

internal fun hourlyBackfillSourceKey(
    displaySource: WeatherSource,
    lat: Double,
    lon: Double,
): String =
    HourlyObservationBackfillPolicy.hourlyBackfillSourceKey(displaySource, lat, lon)

internal fun observationBackfillSiteKey(lat: Double, lon: Double): String =
    HourlyObservationBackfillPolicy.observationBackfillSiteKey(lat, lon)

/**
 * Cheap pure-read pre-check for callers that would otherwise load a large observation window just
 * to feed [maybeEnqueueHourlyObservationBackfill] (the CLOUD view probe). True only when the full
 * evaluation is certain to skip ([HourlyBackfillGate.certainlyCoolingDown]).
 */
internal suspend fun hourlyBackfillCoolingDown(
    stateManager: WidgetStateManager,
    appWidgetId: Int,
    displaySource: WeatherSource,
    lat: Double,
    lon: Double,
): Boolean {
    val actualsSource = backfillActualsSource(displaySource, lat, lon)
    return HourlyBackfillGate.certainlyCoolingDown(
        nowMs = stateManager.fetchStateNowMs(),
        cooldownMs = HourlyObservationBackfillPolicy.COOLDOWN_MS,
        requestedAtMs = stateManager.missingActualsRequestedAtMs(
            appWidgetId,
            hourlyBackfillSourceKey(actualsSource, lat, lon),
        ),
        attemptedAtMs = stateManager.observationBackfillAttemptedAtMs(observationBackfillSiteKey(lat, lon)),
        attemptTracked = actualsSource != WeatherSource.WEATHER_API,
    )
}

internal suspend fun maybeEnqueueHourlyObservationBackfill(
    context: Context,
    database: WeatherDatabase,
    stateManager: WidgetStateManager,
    appWidgetId: Int,
    displaySource: WeatherSource,
    graphStart: LocalDateTime,
    graphEnd: LocalDateTime,
    observations: List<ObservationEntity>,
    repositoryPresent: Boolean,
    observationsLat: Double,
    observationsLon: Double,
) {
    if (!repositoryPresent) return

    val plan = HourlyObservationBackfillPolicy.plan(
        authoritativeLocation = stateManager.getStoredWidgetLocation(appWidgetId),
        observationsLat = observationsLat,
        observationsLon = observationsLon,
        displaySource = displaySource,
        graphStart = graphStart,
        graphEnd = graphEnd,
        observations = observations.map { it.toReading() },
        nowMs = stateManager.fetchStateNowMs(),
        zone = ZoneId.systemDefault(),
        defaultLookbackHours = WeatherWidgetWorker.DEFAULT_OBSERVATION_BACKFILL_HOURS,
        requestedAtMs = { sourceKey -> stateManager.missingActualsRequestedAtMs(appWidgetId, sourceKey) },
        attemptedAtMs = { siteKey -> stateManager.observationBackfillAttemptedAtMs(siteKey) },
        isPending = { WidgetWorkScheduler.hasUnfinishedObservationBackfill(context) },
    )

    val sourceLogFragment = HourlyObservationBackfillPolicy.sourceLog(displaySource, when (plan) {
        is HourlyObservationBackfillPolicy.Plan.Skip -> plan.actualsSource
        is HourlyObservationBackfillPolicy.Plan.Request -> plan.actualsSource
    })

    when (plan) {
        is HourlyObservationBackfillPolicy.Plan.Skip -> {
            database.appLogDao().log(
                HourlyObservationBackfillPolicy.TAG_SKIP,
                "widget=$appWidgetId $sourceLogFragment reason=${plan.reason}",
                plan.level,
            )
            return
        }
        is HourlyObservationBackfillPolicy.Plan.Request -> {
            val delayMs = StartupFetchPolicy.historyRepairDelayMs()
            if (plan.actualsSource == WeatherSource.WEATHER_API) {
                RefreshScheduler.enqueueForcedRefresh(
                    context = context,
                    reason = "weatherapi_history_sparse widget=$appWidgetId",
                    policy = ExistingWorkPolicy.KEEP,
                    initialDelayMs = delayMs,
                    targetSourceId = WeatherSource.WEATHER_API.id,
                )
                stateManager.markMissingActualsRefreshRequested(appWidgetId, plan.sourceKey)
                database.appLogDao().log(
                    HourlyObservationBackfillPolicy.TAG_REQ,
                    "widget=$appWidgetId $sourceLogFragment mode=provider_history " +
                        "reason=${plan.decisionReason} graphStart=$graphStart graphEnd=$graphEnd delayMs=$delayMs",
                    "INFO",
                )
                return
            }

            val backfillReason =
                "temperature_graph_sparse_history widget=$appWidgetId reason=${plan.decisionReason}"
            val enqueue = WidgetWorkScheduler.enqueueRequiredObservationBackfill(
                context = context,
                latitude = plan.lat,
                longitude = plan.lon,
                lookbackHours = plan.lookbackHours,
                reason = backfillReason,
                initialDelayMs = delayMs,
            )
            WidgetBackfillDeferral.recordEnqueued(plan.lat, plan.lon, plan.lookbackHours, backfillReason)
            stateManager.markMissingActualsRefreshRequested(appWidgetId, plan.sourceKey)
            database.appLogDao().log(
                HourlyObservationBackfillPolicy.TAG_REQ,
                "widget=$appWidgetId $sourceLogFragment reason=${plan.decisionReason} gate=${plan.gateReason} " +
                    "lookbackHours=${plan.lookbackHours} graphStart=$graphStart graphEnd=$graphEnd delayMs=$delayMs " +
                    "outcome=${enqueue.outcome.logValue} (${enqueue.detail}) requestId=${enqueue.request.id}",
                "INFO",
            )
        }
    }
}
