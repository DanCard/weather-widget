package com.weatherwidget.widget

internal data class DeviceContext(
    val isCharging: Boolean,
    val batteryLevel: Int,
    val isScreenInteractive: Boolean,
    val lastFullFetchAgeSeconds: Long,
    /** The next predicted unplug ([PreUnplugFetchScheduler.nextWake]); null when none. */
    val wakeAtMs: Long? = null,
) {
    companion object {
        /** What a sync run sees of the device now: the worker's and the in-process tap fetch's. */
        fun measure(context: android.content.Context, lastFullFetchMs: Long): DeviceContext {
            val snapshot = BatterySnapshotProvider.snapshot(context)
            val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            val lastFullFetchAge = if (lastFullFetchMs > 0) (System.currentTimeMillis() - lastFullFetchMs) / 1000 else -1
            return DeviceContext(
                isCharging = snapshot.isCharging,
                batteryLevel = snapshot.batteryLevel,
                isScreenInteractive = powerManager.isInteractive,
                lastFullFetchAgeSeconds = lastFullFetchAge,
                wakeAtMs = PreUnplugFetchScheduler.nextWake(context)?.atMs,
            )
        }
    }
}
