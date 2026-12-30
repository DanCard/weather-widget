package com.weatherwidget.widget

import android.content.SharedPreferences
import com.weatherwidget.shared.notify.RainStartWatchState

/**
 * Persistence for the one-shot "notify once when rain starts" watch.
 *
 * The armed flag and `waitingForDry` live in one store because arming must always reset
 * `waitingForDry` before arm-time priming decides whether rain is already falling.
 */
internal class RainStartWatchPreferences(
    private val prefs: SharedPreferences,
) {
    fun load(): RainStartWatchState =
        RainStartWatchState(
            armed = prefs.getBoolean(KEY_ARMED, false),
            waitingForDry = prefs.getBoolean(KEY_WAITING_FOR_DRY, false),
        )

    fun save(state: RainStartWatchState) {
        prefs.edit().apply {
            putBoolean(KEY_ARMED, state.armed)
            if (state.armed && state.waitingForDry) {
                putBoolean(KEY_WAITING_FOR_DRY, true)
            } else {
                remove(KEY_WAITING_FOR_DRY)
            }
        }.apply()
    }

    fun isArmed(): Boolean = prefs.getBoolean(KEY_ARMED, false)

    fun setArmed(armed: Boolean) {
        save(RainStartWatchState(armed = armed))
    }

    companion object {
        const val KEY_ARMED = "notify_rain_start"
        private const val KEY_WAITING_FOR_DRY = "notify_rain_start_waiting_for_dry"
    }
}
