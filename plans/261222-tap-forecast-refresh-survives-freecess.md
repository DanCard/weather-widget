# Tap Forecast Refresh Survives Samsung Freecess Freeze

Date: 2026-12-22. Status: implemented (Fold 7 verified 2026-12-22 07:18–07:19 PST).

## User Prompts

1. `Can you check fold-7 logs.  Seems to be taking a long time for tomorow.io forecast update.`
2. `yes`
3. `go`

## Evidence (Galaxy Z Fold 7, `SM-F966U1`, `RFCY61FPNZA`, version `26122201`, 2026-12-22 07:01–07:04 PST)

Tomorrow.io itself was fast (**595 ms** once it ran). The **141.5 s** wall-clock stall (`07:01:42` → `07:04:04`) came from Samsung Freecess freezing the app 555 ms after the tap broadcast finished, combined with a `CONNECTIVITY` + job-batching deadlock on the 8-second delayed WorkManager fallback:

1. **07:01:32.570 (earlier in the same toggle burst):** `WEATHER_API` inline tap refresh finished its HTTP call in 367 ms (`07:01:31.812`), but the tap broadcast had already released `goAsync()`. Freecess froze `com.weatherwidget` (`FZ : com.weatherwidget(10344) [13640] reason: Bg`) mid-paint, stalling `WEATHER_API` for **5.0 s** (`OBS_RANGE_READ total=5064ms merge=5044ms`, `TAP_FORECAST_REFRESH ms=6360`) until the next tap unfroze it at `07:01:37.610`.
2. **07:01:40.642:** Inline tap refresh for `NWS` started (`TAP_FORECAST_REFRESH source=NWS reason=stale_on_refresh_action_cache_first`) and entered `api.weather.gov` at `07:01:40.695` (holding `syncMutex`).
3. **07:01:42.853:** Toggle on widget 392 started an inline tap refresh for `TOMORROW_IO` (`TAP_FORECAST_REFRESH source=TOMORROW_IO reason=stale_on_toggle_api`), which entered `SYNC_START` at `07:01:42.858` (waiting behind `NWS` on `syncMutex`) and armed its 8 s delayed WorkManager fallback (`weather_widget_forced_TOMORROW_IO`, job `1835`, `NetworkType.CONNECTED`, non-expedited).
4. **07:01:43.063 (220 ms after tap):** `WidgetInteractionReceiver` finished `goAsync()` (as it must: AMS delivers manifest broadcasts one at a time, so holding `goAsync()` would queue subsequent taps behind the fetch — see `plans/261031-taps-not-blocked-by-refresh-or-timed-repaints.md` and `WidgetActionReceiver.kt`). At `07:01:43.066`, `ActivityManager` dropped uid `10344` from receiver state (`11`) to cached (`18`). At `07:01:43.203` the last WorkManager worker exited.
5. **07:01:43.618 (415 ms later):** Samsung Freecess froze pid `13640` (`FZ : com.weatherwidget(10344) [13640] reason: Bg`) with both inline fetches still active, setting `blockedReasons=c0` (`APP_BACKGROUND 0x40` + `OEM_DENY 0x80`). At `07:01:48.075` `InetDiagMessage` tore down live TCP sockets for uid `10344`; at `07:01:53.078` Android's cached-app freezer also froze pid `13640`.
6. **07:01:50 → 07:04:02 (139 s fallback deadlock):** In `dumpsys jobscheduler`, the instant Freecess froze uid `10344` (`-1m45s367ms`), `ConnectivityService` revoked `CONNECTIVITY` from every network-constrained job (`1648`, `1799`, `1820`, `1829`, `1830`, `1832`, `1835`). Even after `TIMING_DELAY` was evaluated 90 s late (`07:03:17`, Samsung batching: `Force batch connectivity jobs: true`, `sec_conn_max_connectivity_job_batch_delay_ms=240000`), `weather_widget_forced_TOMORROW_IO` (`1835`) and `weather_widget_forced_NWS` (`1832`) stayed `Ready: false` (`Unsatisfied constraints: CONNECTIVITY`).
7. **07:04:02.427:** The 2-minute `UiTickWorker` job (`1837`, no `CONNECTIVITY` constraint) fired and unfroze pid `13640` (`UFZ : com.weatherwidget(10344) [13640] reason: job`).
   - The frozen `NWS` HTTP calls immediately woke up with `HTTP_PHASE_FAIL ... totalMs=141564 ... SocketTimeoutException` (`FORECAST_FETCH source=NWS ok=false ms=141748`) and released `syncMutex`.
   - `TOMORROW_IO` ran at `07:04:02.644`, fetched in **595 ms** (`FORECAST_FETCH source=TOMORROW_IO ok=true ms=595`), and painted at `07:04:04.293`.

## Root Causes & Design Constraints

1. **No OS component keeps the process out of `CACHED (18)` during an inline tap fetch.**
   - `WidgetInteractionReceiver` finishes `goAsync()` at ~200 ms, and `WidgetActionReceiver` (`ACTION_REFRESH`) finishes `goAsync()` immediately on receipt.
   - **Why we must NOT hold `goAsync()`:** AMS delivers an app's manifest broadcasts one at a time (`plans/261031-taps-not-blocked-by-refresh-or-timed-repaints.md`), so holding `PendingResult` across a fetch would block rapid source toggles (`Google -> WAPI -> Meteo -> Tmrw`) and would not protect `ACTION_REFRESH` or Activity callers.
2. **Delayed non-expedited `NetworkType.CONNECTED` fallback cannot wake a Freecess-frozen process.**
   - **Why we must KEEP `NetworkType.CONNECTED`:** Per [plans/261108-samsung-freecess-stalls-now-dot.md](261108-samsung-freecess-stalls-now-dot.md), Android only lifts `blockedReasons=0x40` (`APP_BACKGROUND`) for a running job when the job declares `NetworkType.CONNECTED`.
   - Because `armTapForecastFallback` previously scheduled a **delayed (`8 s`), non-expedited** `CONNECTED` job, Freecess froze the app 500 ms after the tap (before the 8 s timer elapsed), revoking `CONNECTIVITY` (`blockedReasons=c0`) and deadlocking the fallback until `UiTickWorker` ran up to 2 min later — while Samsung also batched the non-expedited delayed job (`sec_conn_max_connectivity_job_batch_delay_ms=240000`).
3. **Live Fold 7 & WorkManager 2.9.0 verification of immediate expedited jobs:**
   - Fold 7 logcat at `07:04:06.782` → `07:04:06.784` confirmed a zero-delay `CONNECTED` WorkManager job binds `SystemJobService` and promotes uid `10344` from `18` (`CACHED`) to `8` (`BOUND_FOREGROUND_SERVICE`) in **2 ms** while unfrozen.
   - WorkManager 2.9.0 `SystemJobService.onStartJob` bytecode confirms `mJobParameters.put(id, params)` + `return true` holds the JobScheduler job active until `WeatherWidgetWorker.doWork()` completes (even if `GreedyScheduler` already started the worker in-process 1 ms earlier).
   - Fold 7 `dumpsys jobscheduler` confirms `qc_ej_limit_active_ms=1800000` (30 min/day expedited job quota for `ACTIVE` bucket; each tap fetch holds it for ~1–3 s).

## Proposed Solution

Turn the per-source tap fallback into an **immediate (`delay = 0`), expedited (`setExpedited` on API 31+), `NetworkType.CONNECTED` worker** enqueued during the tap while the process is unfrozen and `CONNECTIVITY`-satisfied:

- **Zero tap blocking:** `WidgetInteractionReceiver` and `WidgetActionReceiver` still release `goAsync()` immediately as before.
- **Covers every tap path uniformly:** `ACTION_TOGGLE_API`, viewing-stale taps, `ACTION_REFRESH` (`WidgetActionReceiver`), and Activity refreshes all go through `TapForecastRefreshRun` → `armTapForecastFallback`.
- **Unfreeze + network lease with zero duplicate fetches:** `TapForecastRefreshRun.request()` inserts `inFlight[sourceId]` **before** calling `armFallback`. The immediate expedited `WeatherWidgetWorker` starts in ~2 ms (holding process state `8` and lifting `blockedReasons=0x40` so Freecess cannot freeze the process or kill its sockets), enters `AndroidTapForecastRefresher.run.awaitInFlight(sourceId)` with zero DB/network/paint overhead, and exits immediately (`phase=fallback_skip cause=inline_succeeded`) as soon as the inline fetch finishes and paints.
- **Preserves the Nov 30 Fold 4 Samsung Olaf fix:** The inline fetch still runs independently on `UserRefreshRunner` (`@ApplicationIoScope`); if Olaf stops the worker, only `awaitInFlight()` cancels, never the inline fetch. Each source keeps its own unique work name (`weather_widget_forced_<SOURCE>`).

### 1. `:shared` (`TapForecastRefreshRun.kt`)

- Set `FALLBACK_DELAY_MS = 0L` (was `8_000L`) and update KDoc to document why the tap fallback starts immediately as an expedited `CONNECTED` lease/fallback on Android rather than waiting 8 s.

### 2. `:app` (`WidgetWorkScheduler.kt`)

- Add `expedited: Boolean = false` and `sdkInt: Int = Build.VERSION.SDK_INT` to `enqueueForcedSync` and `enqueueFullSync`. When `expedited && initialDelayMs == 0L && sdkInt >= Build.VERSION_CODES.S`, apply `setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)` (matching `LocationUpdater`, `HourlyOnDemandWorker`, and `CurrentTempUpdateScheduler`; below API 31 `WeatherWidgetWorker` has no foreground-service notification).
- Update `armTapForecastFallback(context, sourceId, reason, userRefresh = false, sdkInt = Build.VERSION.SDK_INT)`:
  - When no unfinished work exists in `weather_widget_forced_<SOURCE>`: enqueue with `policy = ExistingWorkPolicy.KEEP`, `initialDelayMs = TapForecastRefreshRun.FALLBACK_DELAY_MS` (`0L`), `tapFallback = true`, `expedited = true`, `NetworkType.CONNECTED`, returning `Fallback(State.ARMED)`.
  - When unfinished work exists and is **not** `STALLED` (`RUNNING` or freshly `ENQUEUED` without a stop reason): keep it untouched (AGENTS.md Rule 5: never cancel a running worker) and return `Fallback(State.PENDING, detail)`.
  - When unfinished work exists and **is** `STALLED` (`state == ENQUEUED`, `runAttemptCount > 0`, `stopReason != STOP_REASON_NOT_STOPPED` — guaranteed NOT `RUNNING`): replace it (`ExistingWorkPolicy.REPLACE`) with a fresh immediate expedited `CONNECTED` request AND still return `Fallback(State.STALLED, detail)` so `FORCED_SYNC_STALLED` is logged while clearing the wedged job so future leases work once Olaf ends.

### 3. `:app` (`WeatherWidgetWorker.kt`)

- Move the `requested.tapFallback && requested.targetSourceId != null` `awaitInFlight` guard **above** `deferForStartupCooldown(requested)`:
  - Awaiting `awaitInFlight` performs no DB reads or CPU work; placing it before `deferForStartupCooldown` ensures a cold-start tap fetch still gets the expedited unfreeze+network lease instead of being deferred 6 s while Freecess freezes the inline fetch.
  - If `inlineOk == true`, logs `phase=fallback_skip cause=inline_succeeded` and returns `Result.success()` immediately.
  - If `inlineOk != true` (process died and restarted, or inline fetch failed), proceeds through `deferForStartupCooldown` → `dropSatisfiedForce` → `phase=fallback_run` as before.

### 4. Living Documentation

- Update [arch/forecast-and-observation-cadence.md](arch/forecast-and-observation-cadence.md) (`#tap-forecast-refresh`): document that Android's per-source tap fallback is now immediate (`delay = 0`), expedited on API 31+, and keeps `NetworkType.CONNECTED` to hold the unfreeze+network lease across the inline fetch while `goAsync()` releases immediately.
- Update [arch/operations.md](arch/operations.md) (Samsung Freecess / Olaf section): document the immediate expedited `CONNECTED` tap-fallback lease and why `NetworkType.CONNECTED` cannot be dropped (`blockedReasons=0x40`) and `goAsync()` cannot be held (AMS broadcast serialization).

## Files Expected to Change

### `:shared`
- `shared/src/main/kotlin/com/weatherwidget/shared/util/TapForecastRefreshRun.kt`

### `:app`
- `app/src/main/java/com/weatherwidget/widget/WidgetWorkScheduler.kt`
- `app/src/main/java/com/weatherwidget/widget/WeatherWidgetWorker.kt`

### Living Docs
- `arch/forecast-and-observation-cadence.md`
- `arch/operations.md`

## Verification & Testing Plan

### New Integration Tests
1. **Android `WidgetWorkScheduler` immediate expedited fallback test (`WidgetWorkSchedulerCollisionTest`, Robolectric + real `WorkManagerTestInitHelper`):**
   - Verify `armTapForecastFallback` on API 31+ enqueues `weather_widget_forced_<SOURCE>` with `initialDelay == 0`, `expedited == true`, `NetworkType.CONNECTED`, `KEY_TAP_FALLBACK == true`, and on API 30 with `expedited == false`.
   - Verify when an existing `ENQUEUED` work in `weather_widget_forced_<SOURCE>` is `STALLED` (`runAttemptCount > 0`, `stopReason == 11`), `armTapForecastFallback` replaces it with a fresh immediate expedited request while still returning `Fallback.State.STALLED` (so `FORCED_SYNC_STALLED` logs).
   - Verify when work in `weather_widget_forced_<SOURCE>` is `RUNNING`, `armTapForecastFallback` returns `PENDING` and never cancels or replaces the running worker (AGENTS.md Rule 5).
2. **Android `WeatherWidgetWorkerTapFallbackTest` startup-cooldown integration test (Robolectric + real Room DB + `AndroidTapForecastRefresher.run`):**
   - With an active `StartupCooldown` (cold process, `remainingMs > 0`), launch a `tapFallback` worker while an inline fetch is in flight: verifies it awaits `awaitInFlight` directly (not deferred by `SYNC_DEFERRED_STARTUP`), logs `phase=fallback_skip cause=inline_succeeded`, and returns `Result.success()` once the inline fetch succeeds.

### New Unit / UI Tests
- Covered by the `:shared` `TapForecastRefreshRunTest` (asserting `FALLBACK_DELAY_MS == 0L` and existing in-flight/await invariants) and `WidgetWorkSchedulerCollisionTest` (`describeUnfinishedForced` + expedited SDK gating).

### Existing Tests Updated
- `WidgetWorkSchedulerCollisionTest` (verify immediate expedited fallback constraints and `STALLED` replacement).
- `WeatherWidgetWorkerTapFallbackTest` (add active startup-cooldown coverage alongside existing `awaitInFlight` tests).

### Runtime & End-of-Task Verification
- **Fold 7 (`RFCY61FPNZA`) live verification:** Install debug build, toggle through stale sources (including Tomorrow.io and NWS) with no further touches after the last toggle, and verify in logcat + `app_logs`:
  - `ActivityManager: Changes in <uid> ... to 8` (expedited `SystemJobService` bound immediately at tap time).
  - No `FreecessController: FZ` mid-fetch; `FORECAST_FETCH` + `TARGETED_SYNC stage=painted` + `TAP_FORECAST_REFRESH phase=done` + `phase=fallback_skip cause=inline_succeeded` all complete in ~1–3 s without waiting for `UiTickWorker`.
  - Rapid consecutive taps remain fast (`INTERACTION_E2E` ~200 ms, `queue` < 50 ms).
- **End-of-task gate:** `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
