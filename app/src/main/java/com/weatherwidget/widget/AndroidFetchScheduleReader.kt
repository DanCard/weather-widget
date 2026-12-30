package com.weatherwidget.widget

import android.content.Context
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.shared.util.FetchScheduleSnapshot

/**
 * Builds a `:shared` [FetchScheduleSnapshot] from Android's persisted observation and forecast
 * scheduling state so full-screen inspection cards display the same second-accurate live countdowns
 * as desktop (`FetchScheduleFormatter`).
 */
internal object AndroidFetchScheduleReader {
    internal data class ObservationSchedule(
        val nextAtMs: Long?,
        val paused: Boolean,
    )

    /**
     * Reads only the observation loop's next fetch time and pause state from prefs + sticky battery
     * broadcast (zero DB queries). Safe to call on 1-second overlay ticks.
     */
    internal fun readObservationSchedule(
        context: Context,
        widgetStateManager: WidgetStateManager,
    ): ObservationSchedule {
        val battery = BatterySnapshotProvider.snapshot(context)
        val fetchContext = DataFreshness.deviceFetchContext(context, widgetStateManager)
        val obsLoopInterval = CurrentTempFetchPolicy.loopIntervalMinutes(
            isCharging = battery.isCharging,
            isScreenInteractive = fetchContext.isScreenInteractive,
            batteryLevel = battery.batteryLevel,
            watchArmed = widgetStateManager.hasAnyNotificationWatchArmed(),
        )
        val rawObsNextMs = if (battery.isCharging) {
            CurrentTempUpdateScheduler.nextScheduledChargingObsMs(context)
        } else {
            BatteryObservationAlarm.pendingNominalAtMs(context)
        }
        val obsPaused = obsLoopInterval == null && rawObsNextMs == null
        return ObservationSchedule(nextAtMs = rawObsNextMs, paused = obsPaused)
    }

    /**
     * Refreshes pref-backed schedule fields (next observation fetch, pause state, planned due-wake,
     * armed per-source retries) onto an existing [FetchScheduleSnapshot] without querying SQLite.
     * Covers the ~1 s window after `CurrentConditionsRun` bumps `StoredDataVersion` before
     * `WidgetLoopScheduler.manageCurrentTempLoopAfterRun` writes `KEY_NEXT_CHARGING_OBS_AT_MS`, as
     * well as plug/unplug and retry changes while a schedule overlay stays open.
     */
    internal fun refreshLight(
        context: Context,
        widgetStateManager: WidgetStateManager,
        current: FetchScheduleSnapshot,
        nowMs: Long = System.currentTimeMillis(),
    ): FetchScheduleSnapshot {
        val obs = readObservationSchedule(context, widgetStateManager)
        val updatedBySource = current.forecastNextBySourceMs.toMutableMap()
        widgetStateManager.getVisibleSourcesOrder().forEach { source ->
            val retryAt = widgetStateManager.getSourceRetry(source)?.atMs?.takeIf { it > 0L }
            if (retryAt != null) {
                val existing = updatedBySource[source.id]
                if (existing == null || retryAt < existing) {
                    updatedBySource[source.id] = retryAt
                }
            }
        }
        val earliestEntry = updatedBySource.entries.minByOrNull { it.value }
        val plannedWakeMs = WidgetWorkScheduler.plannedDueWakeAtMs(context)
        val forecastNextAtMs = listOfNotNull(earliestEntry?.value, plannedWakeMs).minOrNull()
        return current.copy(
            observationNextAtMs = obs.nextAtMs,
            observationPaused = obs.paused,
            forecastNextAtMs = forecastNextAtMs,
            forecastNextSourceId = earliestEntry?.key ?: current.forecastNextSourceId,
            forecastNextBySourceMs = updatedBySource,
            updatedAtMs = nowMs,
        )
    }

    suspend fun read(
        context: Context,
        repository: WeatherRepository,
        widgetStateManager: WidgetStateManager,
        latitude: Double,
        longitude: Double,
        nowMs: Long = System.currentTimeMillis(),
    ): FetchScheduleSnapshot {
        val fetchContext = DataFreshness.deviceFetchContext(context, widgetStateManager)
        val obs = readObservationSchedule(context, widgetStateManager)

        val dueBySource = runCatching {
            repository.forecastDueBySource(latitude, longitude, fetchContext)
        }.getOrDefault(emptyMap()).toMutableMap()

        // Fold armed per-source failure retries into the map (whichever is earlier wins).
        widgetStateManager.getVisibleSourcesOrder().forEach { source ->
            val retryAt = widgetStateManager.getSourceRetry(source)?.atMs?.takeIf { it > 0L }
            if (retryAt != null) {
                val current = dueBySource[source.id]
                if (current == null || retryAt < current) {
                    dueBySource[source.id] = retryAt
                }
            }
        }

        val earliestEntry = dueBySource.entries.minByOrNull { it.value }
        val plannedWakeMs = WidgetWorkScheduler.plannedDueWakeAtMs(context)
        val forecastNextAtMs = listOfNotNull(earliestEntry?.value, plannedWakeMs).minOrNull()

        return FetchScheduleSnapshot(
            observationNextAtMs = obs.nextAtMs,
            observationPaused = obs.paused,
            forecastNextAtMs = forecastNextAtMs,
            forecastNextSourceId = earliestEntry?.key,
            forecastNextBySourceMs = dueBySource,
            updatedAtMs = nowMs,
        )
    }
}
