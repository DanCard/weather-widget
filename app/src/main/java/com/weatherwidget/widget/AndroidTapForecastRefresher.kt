package com.weatherwidget.widget

import android.content.Context
import android.os.PowerManager
import android.util.Log
import androidx.work.Data
import androidx.work.ListenableWorker
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.log
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.MetarObservationSource
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.di.ApplicationIoScope
import com.weatherwidget.shared.util.RefreshNotice
import com.weatherwidget.shared.util.TapForecastRefreshRun
import com.weatherwidget.shared.util.UserRefreshRunner
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android's host for `:shared` [TapForecastRefreshRun]: a tap's one-source forecast refresh runs the
 * worker's own [FullSyncPipeline] in this process at once, on the app scope, instead of waiting for
 * a WorkManager job that Samsung may stop and never restart (Fold 4 2026-11-30,
 * plans/261130-tap-forecast-refresh-survives-samsung-job-stop.md). The WorkManager retry beside it
 * ([WidgetWorkScheduler.armTapForecastFallback]) covers a process frozen or killed mid-fetch.
 */
@Singleton
class AndroidTapForecastRefresher
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val weatherRepository: WeatherRepository,
        private val widgetStateManager: WidgetStateManager,
        private val appLogDao: AppLogDao,
        private val gpsResampler: GpsResampler,
        private val metarObservationSource: MetarObservationSource,
        private val userRefreshRunner: UserRefreshRunner,
        @ApplicationIoScope private val scope: CoroutineScope,
    ) {
        private val hourlyForecastLoader by lazy { HourlyForecastLoader(context, widgetStateManager) }
        private val dataBundleLoader by lazy { WidgetDataBundleLoader(weatherRepository, hourlyForecastLoader, context) }
        private val painter by lazy {
            WidgetPaintCoordinator(context, weatherRepository, widgetStateManager, appLogDao, hourlyForecastLoader, dataBundleLoader, gpsResampler)
        }
        private val metarRefresher by lazy { MetarObservationRefresher(context, metarObservationSource, widgetStateManager, appLogDao) }
        private val defaultPipeline by lazy {
            FullSyncPipeline(context, weatherRepository, widgetStateManager, appLogDao, gpsResampler, hourlyForecastLoader, dataBundleLoader, painter, metarRefresher)
        }

        /** A test's pipeline with relaxed collaborators; null in the app. */
        @androidx.annotation.VisibleForTesting
        internal var pipelineForTesting: FullSyncPipeline? = null

        private val pipeline: FullSyncPipeline get() = pipelineForTesting ?: defaultPipeline

        /**
         * Starts the forced fetch of [sourceId] and returns the tap's notice. [userRefresh]: the
         * widget's Refresh button ([WeatherWidgetWorker.KEY_USER_REFRESH]).
         */
        internal fun request(sourceId: String, reason: String, userRefresh: Boolean = false): RefreshNotice =
            run.request(
                host = host(userRefresh),
                runner = userRefreshRunner,
                sourceId = sourceId,
                sourceName = WeatherSource.fromId(sourceId).shortDisplayName,
                reason = reason,
            )

        /** The host one request runs against; the contract test drives it directly. */
        internal fun host(userRefresh: Boolean = false): TapForecastRefreshRun.Host = Host(userRefresh)

        private inner class Host(private val userRefresh: Boolean) : TapForecastRefreshRun.Host {
            override fun armFallback(sourceId: String, reason: String) =
                WidgetWorkScheduler.armTapForecastFallback(context, sourceId, reason, userRefresh)

            override suspend fun fetch(sourceId: String, reason: String): Boolean {
                if (WeatherDatabase.isTestingMode()) {
                    // As WeatherWidgetWorker.doWork(): never run live network syncs under an
                    // instrumented test process — a delayed broadcast (e.g. ACTION_LOCALE_CHANGED
                    // firing between tests) would otherwise fetch real weather into the shared test DB.
                    Log.w(TAG, "Dropping inline tap forecast refresh in test mode: source=$sourceId reason=$reason")
                    return true
                }
                val input = inlineInput(sourceId, reason, userRefresh, System.currentTimeMillis())
                val device = DeviceContext.measure(context, weatherRepository.lastNetworkFetchTimeMs)
                appLogDao.log("SYNC_START", input.syncStartLine(device, inline = true))
                // As the worker runs it: under a wake lock, on the low-priority sync pool that yields
                // the CPU to paints and taps.
                val result = withWakeLock {
                    withContext(WeatherWidgetWorker.syncDispatcherProvider()) {
                        pipeline.run(input, device) { FullSyncPipeline.STOP_REASON_INLINE }
                    }
                }
                return result is ListenableWorker.Result.Success
            }

            override fun log(tag: String, message: String, level: String) {
                scope.launch { appLogDao.log(tag, message, level) }
            }
        }

        private suspend fun <T> withWakeLock(block: suspend () -> T): T {
            val wakeLock = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WeatherWidget:TapForecast")
                ?.apply { setReferenceCounted(false) }
            wakeLock?.acquire(WeatherWidgetWorker.WAKELOCK_TIMEOUT_MS)
            return try {
                block()
            } finally {
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (e: Exception) {
                    Log.w(TAG, "WakeLock release failed", e)
                }
            }
        }

        companion object {
            private const val TAG = "AndroidTapForecastRefresher"

            /** The process's one rule instance: its per-source in-flight set must be shared by every tap. */
            internal val run = TapForecastRefreshRun(System::currentTimeMillis)

            /** The same input a forced WorkManager sync of [sourceId] carries ([WidgetWorkScheduler.enqueueForcedSync]). */
            internal fun inlineInput(sourceId: String, reason: String, userRefresh: Boolean, nowMs: Long): WorkInput =
                WorkInput.from(
                    Data.Builder()
                        .putBoolean(WeatherWidgetWorker.KEY_FORCE_REFRESH, true)
                        .putString(WeatherWidgetWorker.KEY_CURRENT_TEMP_REASON, reason)
                        .putLong(WeatherWidgetWorker.KEY_REQUESTED_AT_MS, nowMs)
                        .putString(WeatherWidgetWorker.KEY_TARGET_SOURCE, sourceId)
                        .putBoolean(WeatherWidgetWorker.KEY_USER_REFRESH, userRefresh)
                        .build(),
                )
        }
    }
