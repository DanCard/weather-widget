package com.weatherwidget.widget

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.weatherwidget.di.RepositoryEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Non-blocking user-triggered radar refresh on Android
 * (plans/261203-radar-refresh-live-priority-and-user-trigger.md).
 *
 * Runs on the app-owned IO scope so slow NOAA timeouts never delay a widget repaint or forecast
 * refresh, and enqueues a UI-only repaint only when the rain-now level or drop count changed.
 */
internal object AndroidUserRadarRefresh {
    private const val TAG = "AndroidUserRadarRefresh"

    /** Test seam so Robolectric tests can verify triggers without Hilt/network. */
    @Volatile
    @VisibleForTesting
    internal var triggerHook: ((Context, String) -> Unit)? = null

    fun trigger(context: Context, reason: String) {
        triggerHook?.let { hook ->
            hook(context, reason)
            return
        }
        val appContext = context.applicationContext
        val entryPoint = try {
            EntryPointAccessors.fromApplication(appContext, RepositoryEntryPoint::class.java)
        } catch (e: Exception) {
            Log.w(TAG, "EntryPoint unavailable for radar refresh reason=$reason: ${e.message}")
            return
        }
        entryPoint.applicationIoScope().launch {
            try {
                entryPoint.currentTempRepository().userRadarRefresh(reason) {
                    WidgetWorkScheduler.enqueueUiRepaint(appContext, reason = "radar_user_refresh")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "User radar refresh failed reason=$reason: ${e.message}")
            }
        }
    }
}
