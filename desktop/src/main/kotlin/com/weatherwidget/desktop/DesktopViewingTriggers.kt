package com.weatherwidget.desktop

/**
 * Pure rules governing when desktop popup interactions and post-suspend wakes trigger
 * [com.weatherwidget.shared.util.ViewingForecastRefresh] / [com.weatherwidget.shared.util.ViewingActualsRefresh].
 *
 * Mirrors Android's per-interaction `ViewingForecastRefresher.onRender` while keeping source
 * switches on `SourceToggleRefreshPolicy`, location changes on `LocationChangeRefreshPolicy`,
 * window drags zero-I/O, and post-resume checks out of the offline Wi-Fi warm-up race.
 */
internal object DesktopViewingTriggers {
    /** Fallback wait after a wake signal if no daemon data update arrives first (e.g. obs still fresh). */
    const val POST_WAKE_FALLBACK_MS = 10_000L

    /**
     * True when a config save from the popup reflects an active viewing interaction (panning days or
     * hours, toggling daily extra history, zooming, or switching view modes) on the same source and
     * site. Excludes source switches, location changes, window geometry drags, and non-popup saves.
     */
    fun isViewingInteractionConfigChange(
        prev: DesktopConfig?,
        next: DesktopConfig,
        saveSource: String,
    ): Boolean {
        if (saveSource != "popup" || prev == null) return false
        if (prev.displaySource != next.displaySource) return false
        if (prev.lat != next.lat || prev.lon != next.lon) return false
        return prev.dateOffset != next.dateOffset ||
            prev.hourlyOffset != next.hourlyOffset ||
            prev.dailyExtraHistory != next.dailyExtraHistory ||
            prev.zoomFactor != next.zoomFactor ||
            prev.viewMode != next.viewMode
    }
}

/**
 * Coordinates a single post-resume viewing check when the popup stayed open across suspend.
 *
 * A `resume:logind` wake arrives seconds before NetworkManager reports connectivity restored;
 * firing immediately into offline Wi-Fi would fail and burn the 15-minute viewing retry cooldown.
 * Instead, [onWake] arms a pending token that is consumed once — either when the daemon's post-wake
 * data update lands ([consumeOnDataUpdate]) or when the [DesktopViewingTriggers.POST_WAKE_FALLBACK_MS]
 * settle timer expires ([consumeOnFallback]).
 */
internal class WakeViewingGate {
    private var nextId: Long = 0L
    private var pendingWakeId: Long = 0L

    @Synchronized
    fun onWake(popupVisible: Boolean): Long? {
        if (!popupVisible) {
            pendingWakeId = 0L
            return null
        }
        nextId += 1L
        pendingWakeId = nextId
        return pendingWakeId
    }

    @Synchronized
    fun consumeOnDataUpdate(popupVisible: Boolean): Boolean {
        if (pendingWakeId == 0L || !popupVisible) return false
        pendingWakeId = 0L
        return true
    }

    @Synchronized
    fun consumeOnFallback(wakeId: Long, popupVisible: Boolean): Boolean {
        if (wakeId == 0L || pendingWakeId != wakeId || !popupVisible) return false
        pendingWakeId = 0L
        return true
    }

    @Synchronized
    fun onPopupHidden() {
        pendingWakeId = 0L
    }
}
