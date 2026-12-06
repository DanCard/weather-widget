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
    suspend fun read(
        context: Context,
        repository: WeatherRepository,
        widgetStateManager: WidgetStateManager,
        latitude: Double,
        longitude: Double,
        nowMs: Long = System.currentTimeMillis(),
    ): FetchScheduleSnapshot {
        val battery = BatterySnapshotProvider.snapshot(context)
        val fetchContext = DataFreshness.deviceFetchContext(context, widgetStateManager)
        val obsLoopInterval = CurrentTempFetchPolicy.loopIntervalMinutes(
            isCharging = battery.isCharging,
            isScreenInteractive = fetchContext.isScreenInteractive,
            batteryLevel = battery.batteryLevel,
            watchArmed = widgetStateManager.notifyOnDominantTempChange(),
        )
        val rawObsNextMs = if (battery.isCharging) {
            CurrentTempUpdateScheduler.nextScheduledChargingObsMs(context)
        } else {
            BatteryObservationAlarm.pendingNominalAtMs(context)
        }
        val obsPaused = obsLoopInterval == null && rawObsNextMs == null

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
            observationNextAtMs = rawObsNextMs,
            observationPaused = obsPaused,
            forecastNextAtMs = forecastNextAtMs,
            forecastNextSourceId = earliestEntry?.key,
            forecastNextBySourceMs = dueBySource,
            updatedAtMs = nowMs,
        )
    }
}
