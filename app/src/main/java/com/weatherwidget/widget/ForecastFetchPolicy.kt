package com.weatherwidget.widget

import com.weatherwidget.data.remote.SourceFetchTable
import com.weatherwidget.shared.util.BatteryTier
import com.weatherwidget.shared.util.FetchPaintCoalescer
import com.weatherwidget.shared.util.NonPrimaryObservationPolicy
import java.util.concurrent.atomic.AtomicReference

/**
 * Per-call outcome populated by `ForecastRepository.getWeatherData` via [ForecastFetchContext.outcomeSink]
 * so `FullSyncPipeline` can coordinate coalesced paints and deferred follow-ups without changing
 * `getWeatherData`'s return type.
 */
data class ForecastFetchOutcome(
    val ownedPaintSession: FetchPaintCoalescer.PaintSession? = null,
    val coalescedPaintSession: FetchPaintCoalescer.PaintSession? = null,
    val fetchedSourceIds: Set<String> = emptySet(),
    val deferredFollowUps: Set<SourceFetchTable.FollowUp> = emptySet(),
)

/** Per-invocation holder passed in [ForecastFetchContext.outcomeSink]. */
class FetchOutcomeSink {
    private val ref = AtomicReference<ForecastFetchOutcome?>(null)
    var outcome: ForecastFetchOutcome?
        get() = ref.get()
        set(value) {
            ref.set(value)
        }
}

/**
 * Caller-supplied state used by [ForecastFetchPolicy] to decide which sources are due.
 * The repository is Android-coupled but this context lets it stay decision-free.
 */
data class ForecastFetchContext(
    val isCharging: Boolean,
    val isScreenInteractive: Boolean,
    val batteryLevel: Int,
    val activeSourceIds: Set<String>,
    /**
     * A tapped day past Google's routine 72 h: the deeper `forecast/hours` horizon that reaches it
     * ([com.weatherwidget.data.remote.HourlyOnDemand]); null on every other sync.
     */
    val hourlyAhead: com.weatherwidget.data.remote.HourlyOnDemand.Request? = null,
    /**
     * The user's manual Refresh: the displayed sources ([activeSourceIds]) write their daily rows even
     * when unchanged. Every fetch is LONG ([com.weatherwidget.data.remote.ForecastHorizonCadence]).
     */
    val userRefresh: Boolean = false,
    /** Settings → Refresh data: no recently-viewed gate ([com.weatherwidget.shared.util.SettingsRefreshAllSources]). */
    val allSources: Boolean = false,
    /** With [allSources]: sources still fresh at the click, judged by their cadence instead of forced. */
    val skipSourceIds: Set<String> = emptySet(),
    /**
     * The next predicted unplug ([com.weatherwidget.shared.util.UnplugPredictor]): on a charger, a fetch
     * comes due in the lead before it ([com.weatherwidget.data.remote.ForecastHorizonCadence.preWakeAtMs]).
     * Null when none is predicted.
     */
    val wakeAtMs: Long? = null,
    /**
     * True on `PAINT_FIRST` syncs so [SourceFetchTable.FollowUp.deferOnPaintFirst] jobs
     * (`WEATHER_API_HISTORY`, `NWS_STATION_ACTUALS`) are returned in [ForecastFetchOutcome.deferredFollowUps]
     * for `TargetedForecastSyncRun.runTail` instead of blocking the forecast paint.
     */
    val deferActualsFollowUps: Boolean = false,
    /** Optional per-call sink populated by `ForecastRepository.getWeatherData`. */
    val outcomeSink: FetchOutcomeSink? = null,
)

/**
 * Pure decision functions for scheduling per-source forecast fetches. Which horizon is due is
 * [com.weatherwidget.data.remote.ForecastHorizonCadence] (`:shared`, also used by desktop).
 */
object ForecastFetchPolicy {
    /**
     * The periodic worker is a backstop, not the scheduler: every full sync enqueues one due-time sync
     * at the shared [com.weatherwidget.data.remote.ForecastSchedule]'s wake ([WidgetWorkScheduler.enqueueDueWakeSync]),
     * as desktop's forecast loop sleeps on it. This catches a lost due-time sync; screen-on catches it
     * sooner (plans/261028-screen-off-cadence-and-due-time-wakes.md). Was 60 min on a charger or
     * ≥ 80 %, 240 min ≥ 70 %, battery tiers below.
     */
    const val BACKSTOP_TICK_MINUTES = com.weatherwidget.data.remote.ForecastSchedule.MAX_SLEEP_MS / 60_000L

    private const val DEFAULT_GRACE_MS = 120_000L

    fun isDue(
        lastFetchTimeMs: Long,
        intervalMinutes: Long,
        nowMs: Long,
        graceMs: Long = DEFAULT_GRACE_MS,
    ): Boolean {
        return nowMs - lastFetchTimeMs >= (intervalMinutes * 60_000L) - graceMs
    }

    fun nonPrimaryObservationIntervalMinutes(isCharging: Boolean, isScreenInteractive: Boolean): Long? =
        NonPrimaryObservationPolicy.intervalMinutes(isCharging, isScreenInteractive)
}
