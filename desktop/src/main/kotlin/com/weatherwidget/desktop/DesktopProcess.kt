package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopDbPaths
import com.weatherwidget.shared.util.Log
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json

const val QUIT_TRIGGER = ".quit"
const val QUIT_PREFIX = ".quit-"
const val SHOW_TRIGGER = ".show"
const val UI_SHOW_TRIGGER = ".ui-show"
const val CONFIG_CHANGED_TRIGGER = ".config-changed"
// Direction matters for the data triggers: each one has a single producer and a single consumer,
// so neither process ever reacts to its own write (a self-echo here once clobbered the daemon's
// Stale status back to Live right after every failed fetch).
// Daemon → UI: "the DB/cache changed (fetch success OR failure) — reload and re-read status".
const val DATA_UPDATED_TRIGGER = ".data-updated"
// UI → daemon: "I ran a successful refresh() against the DB myself — pick it up".
const val REFRESH_REQUESTED_TRIGGER = ".refresh-requested"

val appLaunchId: String = UUID.randomUUID().toString()

fun appDataDir(): Path = DesktopDbPaths.defaultDbPath().parent

private fun touchTrigger(name: String) {
    runCatching {
        Files.writeString(appDataDir().resolve(name), "", java.nio.charset.StandardCharsets.UTF_8)
    }
}

// Set by the daemon once its UI notify socket is listening. `notifyDataUpdated()` pushes over it in
// addition to touching the file trigger, so the UI gets a reliable (non-lossy) signal while the file
// stays as a fallback. Null in the UI process and in tests, where the push is simply skipped.
@Volatile
var uiNotifyServerRef: UiNotifyServer? = null

fun notifySwitchRefresh(signal: SwitchRefreshSignal) {
    runCatching { uiNotifyServerRef?.pushSwitchRefresh(signal) }
}

fun notifyLocationRefresh() {
    runCatching { uiNotifyServerRef?.pushLocationRefresh() }
}

/** Forwards a system resume signal (`logind` PrepareForSleep=false / heartbeat) to the UI immediately. */
fun notifyWake() {
    runCatching { uiNotifyServerRef?.pushWake() }
}

/** Pushes a lightweight `current_status` tick to the UI after SQLite commit (no full cache reload). */
fun notifyStatusUpdated() {
    runCatching { uiNotifyServerRef?.pushStatusUpdated() }
}

fun notifyDataUpdated() {
    touchTrigger(DATA_UPDATED_TRIGGER)
    runCatching { uiNotifyServerRef?.pushDataUpdated() }
}

fun notifyRefreshRequested() = touchTrigger(REFRESH_REQUESTED_TRIGGER)

const val FRESHNESS_THRESHOLD_MS = 10 * 60 * 1000L
// A launch must re-pull the forecast once the cached forecast is older than this. Without it, a
// daemon that restarts more often than the periodic forecast loop's first delay (which waits a full
// interval before its first fetch) would refresh observations forever but never re-pull the forecast,
// freezing the multi-day daily columns at whatever coverage the last full fetch had.
//
// This is the WHILE-VIEWING threshold, not the background fetch cadence. Every caller of
// runLaunchRefresh is a moment the user is demonstrably present — app startup, resume from sleep,
// network restored, and (via startFetchLoops) switching the displayed source. It used to be 60 min
// to "align with the AC active-source forecast interval", which is the wrong reference: that number
// describes how often to fetch when NOBODY is looking. Measured 2026-08-21 11:30:58, switching the
// display to Open-Meteo logged `action=NONE forecastAgeMs=2740065` — the source the user had just
// asked to look at was 45.7 minutes stale and the switch refreshed nothing, because 45.7 < 60.
//
// Wake and network restore are not user-present moments in this sense: they refetch the forecast
// only when it is due by the normal cadence, via [determineLaunchRefreshAction]'s
// forecastStaleAfterMs.
const val FORECAST_FRESHNESS_THRESHOLD_MS = 15 * 60 * 1000L
// UI-process safety-net cache reload. The `.data-updated` trigger is the primary (interrupt-driven)
// update path; this slow poll only exists so a missed watch event or a dead watcher loop degrades
// to "up to 10 minutes stale" instead of "stale forever".
const val UI_FALLBACK_RELOAD_MS = 10 * 60 * 1000L
// The fallback loop ticks at this short cadence rather than sleeping one long [UI_FALLBACK_RELOAD_MS]
// delay(): coroutine delay() runs on the monotonic clock and freezes during suspend, so a single long
// sleep would not fire promptly on wake. A short tick fires right after resume and also lets the loop
// notice a suspend-sized wall-clock jump (isSuspendJump) and reload immediately — bounding post-wake
// staleness to one tick instead of "until the frozen 10-minute timer eventually elapses".
const val UI_FALLBACK_TICK_MS = 30 * 1000L
const val SUSPEND_RECHECK_INTERVAL_MS = 5 * 60 * 1000L

/**
 * The forecast loop's first plan waits this long after (re)start: the launch / catch-up refresh that
 * runs beside it owns the first minutes, and planning at once would fetch the same source twice.
 * After a startup or an automatic catch-up the loop plans as soon as that refresh finishes instead
 * ([forecastLoopWaitsForLaunch]); this is then only the cap.
 */
const val FORECAST_LOOP_STARTUP_SETTLE_MS = 5 * 60 * 1000L

/**
 * Whether the forecast loop's first plan follows the launch refresh's end rather than the fixed
 * [FORECAST_LOOP_STARTUP_SETTLE_MS] (2026-10-19, performance/261019-desktop-notebook-morning-forecast.md):
 * after a resume the other sources waited 5 min — a source switch in that time showed last night's
 * forecast. Only for [STARTUP_REASON] and automatic catch-ups: a source or location change keeps the
 * fixed settle, because clicking through sources restarts the loop each time and a loop fetch begun
 * between two clicks would be cancelled half-billed.
 */
fun forecastLoopWaitsForLaunch(reason: String): Boolean = reason == STARTUP_REASON || isAutomaticCatchUp(reason)

/**
 * Oldest forecast an automatic catch-up (resume, network restore) leaves alone, whatever the battery
 * (2026-10-19, performance/261019-desktop-notebook-morning-forecast.md). Below 70 % the cadence is
 * 24 h, so a notebook opened on battery could show an 18 h-old forecast; a resume is the user arriving
 * with the screen on, not a background wake, and one fetch of the displayed source costs little
 * beside the screen. The background loops keep the cadence.
 */
const val CATCH_UP_FORECAST_MAX_AGE_MS = 8 * 3_600_000L

/**
 * Cadence of the current-status tick: the daemon re-resolves + republishes `current_status`, then
 * pushes [STATUS_TICK_BYTE] over `ui-notify.sock` so the UI advances its displayed clock and
 * re-reads the committed row in the same wakeup burst (eliminating the `:00.000` race where an
 * independent UI timer read the previous tick's row before SQLite committed).
 *
 * The daemon loop (and the UI's disconnected fallback timer) stay boundary-aligned
 * (`delay(STATUS_TICK_MS - System.currentTimeMillis() % STATUS_TICK_MS)`), keeping published
 * values tracking wall-clock time without drifting by the accumulated cost of each tick.
 *
 * 120s rather than 60s: the panel shows a rounded interpolated temperature, which essentially never
 * moves a whole degree inside two minutes, so the extra resolution bought nothing visible and cost a
 * wakeup per minute. See `plans/260817-desktop-idle-cpu-blend-memoization.md`.
 */
const val STATUS_TICK_MS = 120_000L

/**
 * Tracks the desktop UI's [STATUS_TICK_MS] wall-clock state and detects when a monotonic `delay()`
 * missed its scheduled boundary across system suspend.
 *
 * `kotlinx.coroutines.delay()` runs on `CLOCK_MONOTONIC`, which freezes during suspend. On wake,
 * the UI's 2-minute status ticker can still have up to [STATUS_TICK_MS] remaining, leaving `nowMs`
 * stuck at a pre-sleep timestamp while reloaded observations already contain newer readings (causing
 * `TemperatureGraph` / `ActualTemperatureSeriesBuilder` to clip the actuals line at the pre-sleep
 * time and hide the fetch dot). Calling [sync] on every cache reload, snapshot publish, wake signal,
 * popup show, or resume tick updates `nowMs` immediately and signals [SyncResult.resyncTicker]
 * whenever wall clock has crossed (or stepped backward past) the pending tick boundary, so the
 * frozen `delay()` is cancelled and re-locked to the next [STATUS_TICK_MS] wall-clock boundary
 * without adding idle wakeups.
 */
internal class DesktopStatusClock(
    initialNowMs: Long,
    private val periodMs: Long = STATUS_TICK_MS,
) {
    var scheduledBoundaryMs: Long = nextBoundaryMs(initialNowMs, periodMs)
        private set

    data class SyncResult(
        val nowMs: Long,
        val previousBoundaryMs: Long,
        val resyncTicker: Boolean,
    )

    /**
     * Advances the clock to [nowMs] and reports whether the background ticker missed its scheduled
     * boundary (or the wall clock jumped backward past one full period) and must be restarted.
     */
    fun sync(nowMs: Long): SyncResult {
        val prevBoundary = scheduledBoundaryMs
        val needsResync = hasMissedBoundary(nowMs)
        if (needsResync) {
            scheduledBoundaryMs = nextBoundaryMs(nowMs, periodMs)
        }
        return SyncResult(
            nowMs = nowMs,
            previousBoundaryMs = prevBoundary,
            resyncTicker = needsResync,
        )
    }

    /**
     * Records a daemon-driven [STATUS_TICK_BYTE] push at [nowMs] and advances [scheduledBoundaryMs]
     * to the next wall-clock boundary. Only flags [SyncResult.resyncTicker] when at least one full
     * [periodMs] was skipped (or wall clock jumped backward past one period), so normal boundary
     * ticks do not emit spurious "UI clock resynced" logs.
     */
    fun recordTick(nowMs: Long): SyncResult {
        val prevBoundary = scheduledBoundaryMs
        val skippedPeriod = nowMs >= prevBoundary + periodMs || (prevBoundary - nowMs) > periodMs
        scheduledBoundaryMs = nextBoundaryMs(nowMs, periodMs)
        return SyncResult(
            nowMs = nowMs,
            previousBoundaryMs = prevBoundary,
            resyncTicker = skippedPeriod,
        )
    }

    /**
     * Computes the delay until the next [periodMs] wall-clock boundary from [nowMs] and records that
     * boundary as [scheduledBoundaryMs]. Always in `1..periodMs`.
     */
    fun scheduleNextDelayMs(nowMs: Long): Long {
        val delayMs = delayToNextBoundaryMs(nowMs, periodMs)
        scheduledBoundaryMs = nowMs + delayMs
        return delayMs
    }

    /**
     * True when [nowMs] has reached or passed the currently scheduled boundary, or jumped backward
     * by more than one full [periodMs].
     */
    fun hasMissedBoundary(nowMs: Long): Boolean =
        nowMs >= scheduledBoundaryMs || (scheduledBoundaryMs - nowMs) > periodMs

    companion object {
        fun delayToNextBoundaryMs(nowMs: Long, periodMs: Long = STATUS_TICK_MS): Long =
            periodMs - Math.floorMod(nowMs, periodMs)

        fun nextBoundaryMs(nowMs: Long, periodMs: Long = STATUS_TICK_MS): Long =
            nowMs + delayToNextBoundaryMs(nowMs, periodMs)
    }
}

// Resume-from-suspend detection. The fetch loops sleep on coroutine `delay()`, which schedules
// against CLOCK_MONOTONIC and freezes during suspend, so they do NOT fire on wake. We detect resume
// and kick one catch-up refresh. Two detectors race; [RESUME_DEBOUNCE_MS] collapses them
// into a single fetch per wake.
const val HEARTBEAT_INTERVAL_MS = 30_000L
// A heartbeat tick whose wall-clock gap exceeds interval + slack (~90s) means we were suspended.
// Mirrors ~/bin/sys-logging.sh's RESUME_DETECT_THRESHOLD_MS (75s) time-jump heuristic.
const val SUSPEND_JUMP_SLACK_MS = 60_000L
const val RESUME_DEBOUNCE_MS = 2 * 60 * 1000L

// How long a client replaced by startFetchLoops stays open for callers still holding it. Twice the
// client's 30 s request timeout, so any request it accepted can finish or time out on its own.
const val REPLACED_CLIENT_CLOSE_GRACE_MS = 60_000L

// Hold-off before the resume kick's catch-up fetch. Right after wake the network stack is still
// coming up (on this workstation NetworkManager reports Connectivity=4 at ~4.7 s); if NM fires
// during this pause, kickNetworkRestoredRefresh cancels this job and fetches right away. When NM
// does not toggle (wired ethernet, already-up link, dead gdbus stream), a 5–7 s hold-off avoids
// stalling actual temperature for 15–25 s while OFFLINE_RETRY_DELAYS_MS still heals any DNS lag.
// Delay + jitter must stay well under [RESUME_DEBOUNCE_MS] so a kick finishes its pause before
// the next one is accepted (plans/261218-desktop-fast-actual-temp-after-resume.md).
const val RESUME_KICK_DELAY_MS = 5_000L
const val RESUME_KICK_JITTER_MS = 2_000L

/** Wake / link-up catch-ups (`resume:*`, `network:*`): screen on, nobody asked for a forecast. */
fun isAutomaticCatchUp(reason: String): Boolean = reason.startsWith("resume:") || reason.startsWith("network:")

/**
 * A network-restore catch-up while nobody is at the machine fetches nothing: a Wi-Fi blip at 3 am on
 * an unattended workstation is not someone arriving. A resume is (someone opened the lid), and so is
 * every user-asked refresh (performance/261019-desktop-away-state-no-fetching-while-nobody-is-there.md).
 */
fun launchRefreshSkippedWhileAway(reason: String, away: Boolean): Boolean = away && reason.startsWith("network:")

/** The daemon's own launch (login autostart, a rebuild/restart, the time-zone relaunch). */
const val STARTUP_REASON = "startup"

/**
 * How old the forecast may be before a launch catch-up refetches it:
 * - automatic catch-up: the normal cadence ([cadenceMs]), but never more than
 *   [CATCH_UP_FORECAST_MAX_AGE_MS] — the user is arriving, whatever the battery;
 * - [STARTUP_REASON]: the normal cadence ([cadenceMs]; null = suspended → never). A launch is not a request for a forecast: it used to refetch anything 15 min old, ~3
 *   Google requests per restart (plans/261008-desktop-startup-respects-forecast-cadence.md). A launch
 *   with no cache still fetches (`cachePresent`), and observations still catch up;
 * - cycling the displayed source ([SOURCE_CYCLE_REASON]): [SourceToggleRefreshPolicy.staleMs], 2 h
 *   at ≥ 70 % or on a charger ([isHighBattery]) and 4 h otherwise (4 h either way for a tight-quota [source], Google), in the daily and hourly views alike (a source with no cache still fetches: `cachePresent`);
 * - otherwise the user-present [FORECAST_FRESHNESS_THRESHOLD_MS].
 */
fun launchForecastStaleAfterMs(
    reason: String,
    source: com.weatherwidget.data.model.WeatherSource,
    isHighBattery: () -> Boolean,
    isCharging: () -> Boolean = { false },
    cadenceMs: () -> Long?,
): Long = when {
    isAutomaticCatchUp(reason) -> minOf(cadenceMs() ?: Long.MAX_VALUE, CATCH_UP_FORECAST_MAX_AGE_MS)
    reason == STARTUP_REASON -> cadenceMs() ?: Long.MAX_VALUE
    reason == SOURCE_CYCLE_REASON -> com.weatherwidget.shared.util.SourceToggleRefreshPolicy.staleMs(isHighBattery(), source, isCharging = isCharging())
    reason == LOCATION_CHANGE_REASON -> cadenceMs() ?: Long.MAX_VALUE
    else -> FORECAST_FRESHNESS_THRESHOLD_MS
}

/**
 * The launch action after a Settings source-list edit ([SOURCE_LIST_EDIT_REASON]): a full fetch only
 * when the shown source has nothing to draw, otherwise nothing, not even observations
 * ([com.weatherwidget.shared.util.SourceListEdit.fetchesForecast], the same rule Android follows).
 */
fun sourceListEditLaunchAction(cachePresent: Boolean): LaunchRefreshAction =
    if (com.weatherwidget.shared.util.SourceListEdit.fetchesForecast(cachePresent)) {
        LaunchRefreshAction.FULL_FORECAST
    } else {
        LaunchRefreshAction.NONE
    }

/**
 * Whether [DaemonRuntime.runLaunchRefresh] should notify the UI after loading its own cache
 * (before deciding whether to fetch). On a source toggle or source-list edit, the UI initiated the
 * config change and already loads/caches its own snapshot; pushing a redundant `notifyDataUpdated`
 * when nothing was fetched caused 2 extra UI `loadCached()` runs per click
 * (performance/261118-desktop-api-toggle-latency.md). Any subsequent network fetch still notifies
 * when it finishes.
 */
fun launchCacheNotifiesUi(reason: String): Boolean =
    reason != SOURCE_CYCLE_REASON && reason != SOURCE_LIST_EDIT_REASON

enum class LaunchRefreshAction {
    FULL_FORECAST,
    OBSERVATIONS,
    NONE,
}

fun determineLaunchRefreshAction(
    cachePresent: Boolean,
    lastObservationFetchMs: Long?,
    lastForecastFetchMs: Long?,
    nowMs: Long = System.currentTimeMillis(),
    /** [launchForecastStaleAfterMs]: the cadence on startup / wake / link-up, else the user-present 15 min. */
    forecastStaleAfterMs: Long = FORECAST_FRESHNESS_THRESHOLD_MS,
    /** Battery-aware observation threshold ([com.weatherwidget.shared.util.ViewingRefreshPolicy.actualsStaleWhileViewingMs]); null disables observation catch-up (battery ≤ 35 %). */
    observationStaleAfterMs: Long? = FRESHNESS_THRESHOLD_MS,
): LaunchRefreshAction {
    if (!cachePresent) return LaunchRefreshAction.FULL_FORECAST
    // A stale forecast takes priority: a full forecast fetch also refreshes observations, so it
    // supersedes an observations-only refresh.
    val forecastIsStale = lastForecastFetchMs == null ||
        (nowMs - lastForecastFetchMs) >= forecastStaleAfterMs
    if (forecastIsStale) return LaunchRefreshAction.FULL_FORECAST
    if (observationStaleAfterMs == null) return LaunchRefreshAction.NONE
    val observationsAreFresh = lastObservationFetchMs != null &&
        (nowMs - lastObservationFetchMs) < observationStaleAfterMs
    return if (observationsAreFresh) LaunchRefreshAction.NONE else LaunchRefreshAction.OBSERVATIONS
}

/**
 * True when a logind `PrepareForSleep` D-Bus signal line indicates the machine is *waking*
 * (`false` = resuming; `true` = about to sleep). Matches `gdbus monitor` output lines such as
 * `/org/freedesktop/login1: org.freedesktop.login1.Manager.PrepareForSleep (false)`.
 */
fun isResumeSignalLine(line: String): Boolean =
    line.contains("PrepareForSleep") && line.contains("false")

/**
 * True when a D-Bus ScreenSaver `ActiveChanged` signal line indicates the screen has *woken up* / unblanked
 * (`false` = unblanked/unlocked; `true` = screen blanked/locked). Matches `gdbus monitor` output lines such as
 * `/org/freedesktop/ScreenSaver: org.freedesktop.ScreenSaver.ActiveChanged (false)`.
 */
fun isScreenWakeSignalLine(line: String): Boolean =
    line.contains("ActiveChanged") && line.contains("false")

/**
 * True when a UPower `PropertiesChanged` line may have changed the power state the forecast cadences
 * read: the manager's `OnBattery`, or a device's `Online` (line power), `Percentage` or `State`
 * (battery). Matches `gdbus monitor --system --dest org.freedesktop.UPower` lines such as
 * `/org/freedesktop/UPower/devices/line_power_AC: org.freedesktop.DBus.Properties.PropertiesChanged
 * ('org.freedesktop.UPower.Device', {'Online': <true>}, @as [])`. The caller still compares the cadence
 * tier, since `Percentage` arrives every percent.
 */
fun isPowerChangeSignalLine(line: String): Boolean =
    line.contains("PropertiesChanged") &&
        POWER_CHANGE_PROPERTIES.any { line.contains("'$it'") }

private val POWER_CHANGE_PROPERTIES = listOf("OnBattery", "Online", "Percentage", "State")

/**
 * True when a heartbeat tick's wall-clock gap is far larger than the scheduled interval, which only
 * happens when the process was frozen by a system suspend (coroutine `delay()` runs on the monotonic
 * clock and cannot itself produce such a jump).
 */
fun isSuspendJump(expectedElapsedMs: Long, actualElapsedMs: Long, slackMs: Long): Boolean =
    actualElapsedMs > expectedElapsedMs + slackMs

// Network-restored detection. A catch-up fetch kicked right after resume/login often races the
// network stack and fails with a DNS error; a failed fetch never updates lastSuccessfulFetch, so
// re-running the launch refresh once connectivity returns re-fetches exactly what is still stale.
// Primary recovery is a gdbus NetworkManager monitor (interrupt-driven, mirrors the logind resume
// detector); [OFFLINE_RETRY_DELAYS_MS] is only belt-and-suspenders for a dead gdbus stream or NM
// reporting connected before DNS actually resolves.
const val NETWORK_RESTORE_DEBOUNCE_MS = 30_000L
val OFFLINE_RETRY_DELAYS_MS = listOf(5_000L, 15_000L)

const val OBSERVATION_CATCH_UP_DEBOUNCE_MS = 15_000L

// Brief settle pause after NetworkManager confirms full connectivity (CONNECTED_GLOBAL /
// Connectivity=4): 0.5–1.0 s lets routing/DNS settle without adding 3–5 s of idle delay to
// post-resume actual-temperature updates; OFFLINE_RETRY_DELAYS_MS heals any rare DNS lag.
// Delay + jitter must stay well under NETWORK_RESTORE_DEBOUNCE_MS so a kick finishes its pause
// before the next one is accepted (plans/261218-desktop-fast-actual-temp-after-resume.md).
const val NETWORK_RESTORE_KICK_DELAY_MS = 500L
const val NETWORK_RESTORE_KICK_JITTER_MS = 500L

// How long after a wake/network event an offline-classified current-temp failure is presented as
// "waiting for network to warm up" instead of a hard error. Sized to cover the resume hold-off
// (≤25s) + the offline retry backoff (5s+15s) + the network-restored kick pause (≤5s), with slack.
const val NETWORK_WARMUP_GRACE_MS = 90_000L

/**
 * True while a failed fetch should be blamed on post-wake network warm-up rather than surfaced as
 * an error: [lastWakeEventMs] (the newest RESUME_DETECT / NETWORK_DETECT row) is within
 * [graceMs] of now. Anchored to the wake event, NOT the failure row — a genuinely dead network
 * keeps producing *fresh* failures every fetch cycle, which must escalate to the real error banner
 * once the grace window after the last wake has passed.
 */
fun isNetworkWarmupWindow(
    lastWakeEventMs: Long?,
    nowMs: Long = System.currentTimeMillis(),
    graceMs: Long = NETWORK_WARMUP_GRACE_MS,
): Boolean = lastWakeEventMs != null && (nowMs - lastWakeEventMs) in 0 until graceMs

/**
 * Delay before offline-failure retry [attempt] (0-based), or null when the failure is not
 * offline-classified or the schedule is exhausted (normal final-failure handling applies).
 */
fun offlineRetryDelayMs(attempt: Int, isOffline: Boolean): Long? =
    if (isOffline) OFFLINE_RETRY_DELAYS_MS.getOrNull(attempt) else null

/**
 * True when a NetworkManager D-Bus signal line indicates full connectivity was (re)gained.
 * Matches `gdbus monitor` output such as
 * `/org/freedesktop/NetworkManager: org.freedesktop.NetworkManager.StateChanged (uint32 70,)`
 * (NM_STATE_CONNECTED_GLOBAL) and `PropertiesChanged` lines containing `'Connectivity': <uint32 4>`
 * (NM_CONNECTIVITY_FULL). State 70 requires a non-digit follower so a larger number cannot match.
 */
fun isNetworkRestoredSignalLine(line: String): Boolean {
    if (line.contains("'Connectivity': <uint32 4>")) return true
    if (!line.contains("StateChanged")) return false
    val marker = "uint32 70"
    val idx = line.indexOf(marker)
    if (idx < 0) return false
    return line.getOrNull(idx + marker.length)?.isDigit() != true
}

fun isPackaged(): Boolean = System.getProperty("jpackage.app-path") != null

const val MIN_REFRESH_DELAY_MS = 10 * 60 * 1000L
const val DEFAULT_REFRESH_DELAY_MS = 15 * 60 * 1000L

fun computeRefreshDelayMs(hourly: List<com.weatherwidget.data.model.HourlyForecast>?): Long {
    if (hourly.isNullOrEmpty()) return DEFAULT_REFRESH_DELAY_MS
    val updatesPerHour = com.weatherwidget.shared.util.TemperatureInterpolator.getUpdatesPerHour(hourly)
    val intervalMs = (3600_000L / updatesPerHour).coerceAtLeast(MIN_REFRESH_DELAY_MS)
    return intervalMs
}

class DesktopClients(private val weatherDao: com.weatherwidget.data.local.desktop.DesktopWeatherDao? = null) {
    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    val httpClient = DesktopHttpClient.newWeatherClient(json, weatherDao, isForeground = true)

    fun close() {
        httpClient.close()
    }
}


fun signalIncumbentToQuit(dir: Path, launchId: String) {
    Files.createDirectories(dir)
    if (Files.exists(dir)) {
        Files.list(dir).use { paths ->
            paths.forEach { path ->
                val name = path.fileName.toString()
                if (name == QUIT_TRIGGER || name.startsWith(QUIT_PREFIX)) {
                    runCatching { Files.deleteIfExists(path) }
                }
            }
        }
    }
    val trigger = dir.resolve("$QUIT_PREFIX$launchId")
    Files.writeString(
        trigger,
        "",
        java.nio.charset.StandardCharsets.UTF_8
    )
}

/** How often a daemon actively re-checks whether a newer instance has superseded it. */
const val INSTANCE_RECHECK_INTERVAL_MS = 30_000L

/**
 * True if the app dir contains a `.quit-<launchId>` signal from a *different* (newer) launch than
 * [myLaunchId]. The newest launcher's `signalIncumbentToQuit` leaves exactly its own token in the
 * dir, so an older daemon that missed the WatchService event can still discover it by polling this.
 * Best-effort safety net for the lossy file-watch interrupt — not a replacement for it.
 */
fun supersededByNewerInstance(dir: Path, myLaunchId: String): Boolean {
    if (!Files.exists(dir)) return false
    return runCatching {
        Files.list(dir).use { paths ->
            paths.anyMatch { path ->
                val name = path.fileName.toString()
                name.startsWith(QUIT_PREFIX) && name.substring(QUIT_PREFIX.length) != myLaunchId
            }
        }
    }.getOrDefault(false)
}

fun launchUiProcess(): Process {
    val command = mutableListOf<String>()
    if (isPackaged()) {
        val appPath = System.getProperty("jpackage.app-path") ?: throw IllegalStateException("jpackage.app-path not set in packaged mode")
        command.add(appPath)
        command.add("ui")
    } else {
        val javaCmd = ProcessHandle.current().info().command().orElse("java")
        val cp = System.getProperty("java.class.path") ?: ""
        command.add(javaCmd)
        command.add(AWT_X11_ADD_OPENS)
        command.add("-cp")
        command.add(cp)
        command.add("com.weatherwidget.desktop.MainKt")
        command.add("ui")
    }
    Log.i("DesktopProcess", "Launching UI process: $command")
    val pb = ProcessBuilder(command)

    // Start from a clean, minimal environment for the GUI child, then forward only what it needs.
    // CRITICAL: XDG_CONFIG_HOME / XDG_DATA_HOME must be carried over — the app derives config.json
    // (DesktopConfig) and weather.db + the trigger files + weather.sock (DesktopDbPaths) from them.
    // If they were set for the daemon but dropped here, the UI process would resolve a *different*
    // data dir and silently stop sharing state with the daemon (wrong DB, .ui-show never arrives).
    val env = pb.environment()
    val passthrough = listOf(
        "DISPLAY", "XAUTHORITY",            // X11 connection
        "HOME", "PATH", "LD_LIBRARY_PATH",  // process basics + native libs
        "XDG_CONFIG_HOME", "XDG_DATA_HOME", // app config/data dirs (where daemon & UI rendezvous)
        "XDG_RUNTIME_DIR",                  // session runtime dir (GUI/portals)
        "DBUS_SESSION_BUS_ADDRESS",         // desktop session bus (GTK/portals)
    )
    val preserved = passthrough.mapNotNull { key -> env[key]?.let { key to it } }
    env.clear()
    preserved.forEach { (key, value) -> env[key] = value }

    return pb.inheritIO().start()
}

/** Daemon arg: the predecessor had a UI open, so spawn one at start instead of waiting for `.show`. */
const val REOPEN_UI_ARG = "reopen-ui"

internal const val JPACKAGE_LAUNCHER_ENV = "_JPACKAGE_LAUNCHER"

/** How long a restarting daemon waits for its successor's `.quit-<launchId>` takeover signal. */
const val SUCCESSOR_TAKEOVER_TIMEOUT_MS = 20_000L

/**
 * Starts a fresh daemon to replace this one (a system timezone change; see [SystemTimeZoneWatch]).
 * Same executable as [launchUiProcess], but the FULL environment and no `ui` arg: it is a daemon,
 * and the launcher's DISPLAY/XAUTHORITY resolution must carry over. It outlives this process — the
 * JVM sets no parent-death signal — and inherits the autostart log via inheritIO.
 */
fun launchSuccessorDaemon(reopenUi: Boolean): Process {
    val command = mutableListOf<String>()
    if (isPackaged()) {
        command.add(System.getProperty("jpackage.app-path") ?: throw IllegalStateException("jpackage.app-path not set in packaged mode"))
    } else {
        command.add(ProcessHandle.current().info().command().orElse("java"))
        command.add("-cp")
        command.add(System.getProperty("java.class.path") ?: "")
        command.add("com.weatherwidget.desktop.MainKt")
    }
    if (reopenUi) command.add(REOPEN_UI_ARG)
    Log.i("DesktopProcess", "Launching successor daemon: $command")
    val pb = ProcessBuilder(command)
    // The jpackage launcher marks its own environment with this before loading the JVM; a child that
    // inherits it makes the launcher act as plain `java`, reading our args as JVM options/main class
    // ("Unrecognized option: --reopen-ui", then "Could not find or load main class reopen-ui" — both
    // timezone restarts on 2026-09-30). launchUiProcess avoids it only because it clears the env.
    pb.environment().remove(JPACKAGE_LAUNCHER_ENV)
    return pb.inheritIO().start()
}

/**
 * The absolute path [launchUiProcess] would exec (the command's first element), or null when it
 * cannot be determined. Used to detect that the running distributable was deleted out from under a
 * live daemon: the daemon keeps running on its now-deleted inode (still serving the panel socket and
 * fetching data) but can no longer `posix_spawn` the UI window — every genmon click then fails
 * silently with "No such file or directory".
 */
fun uiLaunchExecutablePath(): String? = runCatching {
    if (isPackaged()) System.getProperty("jpackage.app-path")
    else ProcessHandle.current().info().command().orElse(null)
}.getOrNull()

/** True when the UI launcher binary is gone (e.g. a `clean`/rebuild removed the distributable). */
fun isUiLauncherMissing(): Boolean {
    val path = uiLaunchExecutablePath() ?: return false // unknown → don't cry wolf
    return !Files.exists(Path.of(path))
}

/**
 * Best-effort desktop notification via `notify-send` (XFCE's notifyd), with optional bundled
 * audio playback via `pw-play` / `paplay`. Fire-and-forget: never throws and is a no-op when
 * `notify-send` or the audio player is absent, matching the project's best-effort/interrupt-driven
 * preference — a missing notifier or audio tool must never take down the daemon.
 */
fun notifyDesktop(
    summary: String,
    body: String,
    urgency: String = "normal",
    soundResource: String? = null,
): String {
    val notify = runCatching {
        ProcessBuilder("notify-send", "-u", urgency, "-a", "Weather Widget", summary, body).start()
        "started"
    }.getOrElse {
        Log.w("DesktopProcess", "notify-send failed: ${it.message}")
        "failed"
    }
    val sound = soundResource?.let { playDesktopSound(it) } ?: "none"
    return "notify=$notify sound=$sound"
}

internal fun extractSoundResource(
    resourcePath: String,
    targetDir: Path = appDataDir().resolve("sounds"),
): Path? {
    val fileName = resourcePath.substringAfterLast('/').takeIf { it.isNotBlank() } ?: return null
    val dest = targetDir.resolve(fileName)
    val bytes = object {}.javaClass.getResourceAsStream(resourcePath)?.use { it.readBytes() } ?: return null
    if (!Files.exists(dest) || Files.size(dest) != bytes.size.toLong()) {
        Files.createDirectories(targetDir)
        Files.write(dest, bytes)
    }
    return dest
}

/**
 * Plays a bundled sound and returns a short outcome for the caller's log row: the player that
 * started, `missing_resource`, `no_player`, or `error`. Every failure is also logged here, so a
 * silent notification is never silent in the logs.
 */
private fun playDesktopSound(resourcePath: String): String =
    runCatching {
        val file = extractSoundResource(resourcePath)
        if (file == null) {
            Log.w("DesktopProcess", "Sound resource $resourcePath not found on the classpath; notification will be silent")
            return@runCatching "missing_resource"
        }
        val pathStr = file.toAbsolutePath().toString()
        for (player in listOf("pw-play", "paplay")) {
            val failure = runCatching { ProcessBuilder(player, pathStr).start() }.exceptionOrNull()
                ?: return@runCatching player.also { Log.i("DesktopProcess", "Playing $pathStr via $it") }
            Log.w("DesktopProcess", "$player could not start for $pathStr: ${failure.message}")
        }
        Log.w("DesktopProcess", "No desktop audio player (pw-play/paplay) available for $resourcePath")
        "no_player"
    }.getOrElse {
        Log.w("DesktopProcess", "Desktop sound playback failed ($resourcePath): ${it.message}")
        "error"
    }

/**
 * Trigger files the daemon's WatchService missed because they were written after this process
 * started but before the watch was registered. A WatchService only reports changes made after
 * registration, so a panel click or a UI refresh request in that window was lost.
 *
 * A trigger last modified before [processStartMs] is a leftover from an earlier run and is not
 * returned. Order is config, then refresh, then show, so a show acts on the reloaded state.
 */
fun pendingStartupTriggers(appDir: Path, processStartMs: Long): List<String> =
    listOf(CONFIG_CHANGED_TRIGGER, REFRESH_REQUESTED_TRIGGER, SHOW_TRIGGER).filter { name ->
        val file = appDir.resolve(name)
        runCatching { Files.exists(file) && Files.getLastModifiedTime(file).toMillis() >= processStartMs }
            .getOrDefault(false)
    }
