# Streamline Tap Forecast Fetches, WAPI Follow-ups, and Coalesced Repaints

## User Prompts

1. `Is fold-4 slow to fetch wapi update?`
2. `Yes, make a plan to stream line`
3. `do it`

## Evidence (Fold 4 `SM-F936U1`, 2026-12-19 03:14–03:15 PST)

Normally, WeatherAPI (`WEATHER_API`) is fast on the Fold 4: across 15 prior fetches (Dec 16–18), `FORECAST_FETCH` took **421–930 ms** (median ~560 ms), faster than Open-Meteo, Silurian, Google, and NWS.

During a 4-tap source cycle right after screen-on (`03:14:25.26`–`03:14:30.08`: `TOMORROW_IO → OPEN_WEATHER_MAP → SILURIAN → WEATHER_API`, all 4 ~12.2 h due), painting the updated WAPI forecast on widget 392 took **45.4 s** (`03:14:29.69` → `03:15:15.09`), and queued sync/actuals churn continued until **`03:15:33+`** (over 60 s):

1. **Network stall on Fold 4 Wi-Fi right after wake (`03:14:25.33` → `03:14:54.12`, 28.8 s):** All 4 sources stalled identically (`dnsMs ~2.07 s`, `connectMs ~8.34 s`, `tlsMs ~4.21 s`), timed out at `03:14:50.77`, and succeeded on Ktor retry in ~3.3 s (`WEATHER_API` finished first at `03:14:54.122`; `SILURIAN` last at `03:14:54.982`). Not WAPI-specific.
2. **Synchronous WAPI history + 10.4 s extremes recompute inside `NET_FETCH` (`03:14:54.98` → `03:15:07.01`, +12.0 s):**
   - `ForecastFetchCoordinator.fetchFromAllApis` ran `SourceFetchTable.runFollowUps` synchronously under `syncMutex` **before** releasing the lock or painting.
   - `WAPI_HISTORY_CHECK` (`03:14:55.510`) fetched `2026-12-18` history, and Android's `RoomWeatherApiHistoryHost.store()` synchronously called `observationRepository.recomputeDailyExtremesFromStoredObservations(2026-12-18, force = true)` on `sync-pool-2` — taking **10,392 ms** (`DAILY_RECOMPUTE_PERF date=2026-12-18 total=10392ms`).
   - Simultaneously, `charging_screen_on_catchup` on `sync-pool-1` was recomputing the exact same date (`03:15:13.044`, `total=12509ms`), saturating both `sync-pool` threads and triggering 6 concurrent GC cycles (22–49 MB each).
   - Desktop's `DesktopWeatherApiHistoryHost` already skips recompute inside `store()` and leaves it to the post-fetch pass; Android violated the `PAINT_FIRST` invariant (*no `recomputeActuals` between fetch and paint*).
3. **4 duplicate WorkManager fallback workers woke up while inline fetches were still active (`03:14:33.30`–`03:14:37.70`):**
   - Because the Wi-Fi stall exceeded `TapForecastRefreshRun.FALLBACK_DELAY_MS` (8 s), all 4 fallback jobs woke in the **same live process** while their inline fetches were still in flight.
   - `WeatherWidgetWorker.dropSatisfiedForce` only checked whether a fetch had *already finished*, not whether the inline fetch was still running, so all 4 logged `phase=fallback_run` and queued 4 duplicate `FullSyncPipeline` runs behind `syncMutex` (doubling 4 callers to 8).
4. **8-way coalesced repaint storm after `syncMutex` released (`03:15:07.01` → `03:15:28.76`, +8.1 s to first WAPI paint, +21.7 s to settle):**
   - Caller #1 (`TOMORROW_IO`) fetched all 4 due sources in one `NET_FETCH`. The other 7 waiters each hit `NET_FETCH_COALESCED (reason=satisfied_under_lock)` — and then **all 8** independently loaded snapshots/hourly/observations/actuals, repainted all 4 widgets, and ran `scheduleAfterSync` concurrently (`SYNC_PERF` `actuals=4.7–15.2 s`, `widgets=0.7–4.6 s`).
   - First post-fetch paint of WAPI on widget 392 was delayed until `03:15:15.093` (8.1 s after the data was already persisted in Room).
5. **4× redundant `viewing_actuals:widget_tap` NWS fetches (`03:15:24`–`03:15:33+`, ~31 s of extra churn):**
   - `ViewingActualsRefresh` keys `lastFetchMs` by resolved `feedId` (`NWS`), but both `ViewingActualsRefresher.AndroidHost` and `DesktopViewingActualsHost` keyed the 15-minute `lastRequestMs` / `markRequested` cooldown by `sourceId`.
   - Tapping `TOMORROW_IO → OWM → SILURIAN → WEATHER_API` (all borrowing `NWS`) therefore enqueued 4 separate `force=true` NWS observation fetches + 4× full widget repaints back-to-back.

## Root Causes

1. **Blocking actuals follow-ups & duplicate recompute on the `PAINT_FIRST` path:** `SourceFetchTable.runFollowUps` executes `WEATHER_API_HISTORY` and `NWS_STATION_ACTUALS` inline before forecast paint even when `ForecastSyncOrder` chose `PAINT_FIRST`, and `RoomWeatherApiHistoryHost.store()` runs a redundant `recomputeDailyExtremes(force = true)` that duplicates the post-fetch `DailyBlendRecomputeRun`.
2. **Fallback worker blind to live in-process inline fetch:** `TapForecastRefreshRun` tracks `inFlight` as a bare `Set<String>` without an awaitable handle, so `WeatherWidgetWorker` cannot distinguish "inline fetch died with a killed process" from "inline fetch is still running in this process".
3. **Coalesced `NET_FETCH` waiters repeat the entire post-fetch pipeline:** `ForecastRepository.getWeatherData` returns a bare `Result<List<ForecastEntity>>`, giving `FullSyncPipeline` no way to know that another coroutine owns the `NET_FETCH` batch and is already painting all widgets from it.
4. **Source-keyed instead of feed-keyed viewing-actuals cooldown:** `ViewingActualsRefresh` tracks freshness per `feedId` but request cooldown per `sourceId`.

## Proposed Solution (Shared-First Across `:shared`, `:app`, and `:desktop`)

### 1. Defer actuals follow-ups on `PAINT_FIRST` and drop duplicate `RoomWeatherApiHistoryHost` recompute

- **`:shared` (`SourceFetchTable.kt`):**
  - Add `val deferOnPaintFirst: Boolean` to `SourceFetchTable.FollowUp`:
    - `PRIOR_DAY_CLOUD(afterFailedFetch = false, deferOnPaintFirst = false)` (already fire-and-forget async `launch` on both platforms).
    - `WEATHER_API_HISTORY(afterFailedFetch = false, deferOnPaintFirst = true)`.
    - `NWS_STATION_ACTUALS(afterFailedFetch = true, deferOnPaintFirst = true)`.
  - Add `data class FollowUpOutcome(val weatherApiHistoryHours: Int = 0, val deferred: Set<FollowUp> = emptySet())` and a `deferActuals: Boolean = false` parameter to `SourceFetchTable.runFollowUps(...)` (keeping a clean API):
    - When `deferActuals = false` (`INLINE` syncs): runs all eligible follow-ups immediately, identical to today.
    - When `deferActuals = true` (`PAINT_FIRST` syncs): runs only `!deferOnPaintFirst` follow-ups (`PRIOR_DAY_CLOUD`) and returns the eligible `deferOnPaintFirst` follow-ups (respecting `stored || followUp.afterFailedFetch` and `parts.daily`, so the F3–F5 "owning source's daily fetch only, never per visible source" rule stays intact).
  - Add `SourceFetchTable.runDeferredFollowUps(followUps: Set<FollowUp>, jobs: FollowUpJobs): Int` to run a deduplicated set of deferred follow-ups in `FollowUp` declaration order with the same `FOLLOW_UP_FAIL` fault isolation.
- **`:shared` (`TargetedForecastSyncRun.kt`):**
  - Extend `onFetched` and `requestTail` with `deferredFollowUps: Set<SourceFetchTable.FollowUp> = emptySet()`.
  - Schedule a tail when `stored || deferredFollowUps.isNotEmpty()` (so `NWS_STATION_ACTUALS` still runs in the tail even after a failed `PAINT_FIRST` NWS forecast fetch).
  - Accumulate `pendingFollowUps` under `lock` alongside `requested`, pass them to `Host.scheduleTail(..., followUps)` (encoded into WorkManager `Data` on Android so they survive process death, and held in `DesktopPostSyncTail` on desktop), and execute `Host.runDeferredFollowUps(followUps)` inside `runTail` **before** `DailyBlendRecomputeRun.range(...)` (and before `fillObservationHistory` or alongside observation backfills, so newly stored WAPI history observations and NWS station actuals are visible to the single `DailyBlendRecomputeRun.range` and `dailyHistoryRows` before/after comparison).
- **`:app` (`WeatherApiHistoryBackfiller.kt`, `ForecastFetchCoordinator.kt`, `ForecastRepository.kt`, `FullSyncPipeline.kt`, `AndroidTargetedSyncHost.kt`, `WidgetWorkScheduler.kt`, `WorkInput.kt`):**
  - Remove `recompute(date)` from `RoomWeatherApiHistoryHost.store()` so Android matches `DesktopWeatherApiHistoryHost`: storing 24 new `WEATHER_API` observation rows changes yesterday's `observationSignature`, so the immediately following `DailyBlendRecomputeRun` (in `FullSyncPipeline.recomputeActuals` for `INLINE`, or in `TargetedForecastSyncRun.runTail` for `PAINT_FIRST`) recomputes yesterday **once**, never inside `syncMutex`.
  - Pass `deferActualsFollowUps = paintsFirst` from `FullSyncPipeline` → `WeatherRepository` / `ForecastRepository` → `ForecastFetchCoordinator.fetchFromAllApis`, collect the returned `deferredFollowUps`, and pass them to `WidgetTargetedSync.run.onFetched(...)`.
  - Implement `AndroidTargetedSyncHost.runDeferredFollowUps(followUps)` via `SourceFetchTable.runDeferredFollowUps` using `weatherRepository.followUpJobs(lat, lon)`.
- **`:desktop` (`DesktopWeatherRepository.kt`, `DaemonRuntime.kt`, `DesktopTargetedSync.kt`):**
  - When `DesktopWeatherRepository.refreshWithOutcome(..., deferActuals = true)` runs (`PAINT_FIRST`), pass `deferActuals = true` to `SourceFetchTable.runFollowUps`, return `deferredFollowUps` on `RefreshOutcome`, and pass them into `targetedSync.onFetched(...)` in `DaemonRuntime.refreshPaintFirst`.
  - Implement `DesktopTargetedSyncHost.runDeferredFollowUps(followUps)` using the same `SourceFetchTable.runDeferredFollowUps`.
  - Note: on a failed `PAINT_FIRST` NWS fetch on desktop, catch the error, schedule the tail with `NWS_STATION_ACTUALS` (or run deferred follow-up scheduling in the `catch` path), then rethrow — preserving `afterFailedFetch = true`.

### 2. Fallback workers await an active in-process tap fetch before running

- **`:shared` (`TapForecastRefreshRun.kt`):**
  - Replace `inFlight: MutableSet<String>` with `inFlight: ConcurrentHashMap<String, CompletableDeferred<Boolean>>`.
  - Complete the deferred in `runFetch`'s `finally` block with `ok` (or `false` on error/cancellation) and remove it from `inFlight`.
  - Expose `suspend fun awaitInFlight(sourceId: String): Boolean?` — returns `null` if no inline fetch for `sourceId` is currently active in this process, otherwise suspends until it finishes and returns its `ok` boolean.
- **`:app` (`WeatherWidgetWorker.kt`):**
  - When `requested.tapFallback && requested.targetSourceId != null`, before `dropSatisfiedForce`:
    1. Call `val inlineOk = AndroidTapForecastRefresher.run.awaitInFlight(requested.targetSourceId)`.
    2. If `inlineOk == true`, log `TAP_FORECAST_REFRESH source=${requested.targetSourceId} reason=${requested.currentTempReason} phase=fallback_skip cause=inline_succeeded` and return `Result.success()`.
    3. If `inlineOk == false` or `null`, proceed to `dropSatisfiedForce` (which still skips if another batch satisfied it, `cause=satisfied`) and otherwise execute `phase=fallback_run`.
  - Process death safety: while suspending on `awaitInFlight`, the worker has not returned `Result.success()`, so if the process is killed WorkManager restarts the worker in the new process where `awaitInFlight` returns `null` and it rescues the fetch. If Samsung Olaf stops the worker while awaiting, only the fallback's `await()` cancels; the inline fetch on `ApplicationIoScope` continues unaffected.

### 3. Coalesce redundant post-fetch paints behind `syncMutex`

- **`:shared` (`FetchPaintCoalescer.kt` — pure JVM):**
  - Encapsulates a completed network fetch's paint session (`PaintSession(fetchId, completedAtMs, fetchedSourceIds, paintResult: CompletableDeferred<Boolean>)`) with:
    - `complete(painted: Boolean)` (idempotent, ensures `false` on cancellation/failure in `finally`).
    - `awaitPainted(): Boolean`.
  - Pure decision helper `shouldSkipPaint(coalescedSession: PaintSession?, hasLocationBanner: Boolean, uiOnly: Boolean): Boolean` — true when `coalescedSession != null && !hasLocationBanner && !uiOnly`.
- **`:app` (`ForecastRepository.kt`, `WeatherRepository.kt`, `FullSyncPipeline.kt`):**
  - Attach a `FetchPaintCoalescer.PaintSession` to `ForecastRepository.lastCompletedFetch` (created when `fetchAndRecord` succeeds under `syncMutex`).
  - Expose `getWeatherDataWithOutcome(...)` (with existing `getWeatherData(...)` delegating for callers/tests) returning:
    - `forecasts: List<ForecastEntity>`
    - `ownedPaintSession: PaintSession?` (non-null only for the coroutine that performed `fetchAndRecord`)
    - `coalescedPaintSession: PaintSession?` (non-null only when `NET_FETCH_COALESCED reason=satisfied_under_lock` fired)
    - `fetchedSourceIds: Set<String>` (all sources stored by that batch)
    - `deferredFollowUps: Set<SourceFetchTable.FollowUp>`
  - In `FullSyncPipeline`:
    - **Owner (`ownedPaintSession != null`):** wraps `onFetchSuccess` in `try { ... ownedPaintSession.complete(true) } finally { ownedPaintSession.complete(false) }`. In `onPaintFirstFetchSuccess`, passes `sourceIds = (input.targetSourceId?.let(::setOf) ?: activeSourceList.toSet()) + outcome.fetchedSourceIds` and `outcome.deferredFollowUps` to `WidgetTargetedSync.run.onFetched(...)` so one `paintAll()` paints every widget with its current source and one `requestTail` covers all fetched sources.
    - **Coalesced waiter (`shouldSkipPaint(...) == true`):** skips `loadAndBackfill`, `recomputeActuals`, `paintAll`, and `scheduleAfterSync`; awaits `coalescedPaintSession.awaitPainted()`:
      - If `true`: logs `SYNC_PAINT_COALESCED target=${input.targetSourceId ?: "all"} fetched=${coalescedPaintSession.fetchedSourceIds.joinToString(",")} ownerPainted=true`, calls `SyncDoneNotice.announce(context, widgetStateManager, input, syncOk = true)` (so the user's currently displayed source still gets its owner-scoped `"WAPI refreshed"` notice!), and returns `Result.success()`.
      - If `false` (owner threw or was cancelled before finishing paint): falls through and runs `onFetchSuccess` normally so widgets are never left unpainted.

### 4. Key `ViewingActualsRefresh` request cooldown by actuals `feedId`

- **`:shared` (`ViewingActualsRefresh.kt`):**
  - Add `fun feedIdFor(sourceId: String): String = sourceId` to `ViewingActualsRefresh.Host`.
  - In `ViewingActualsRefresh.run`:
    - Resolve `val feedId = host.feedIdFor(id)` and check `host.lastRequestMs(feedId)` / call `host.markRequested(feedId, nowMs)`.
    - Deduplicate multiple eligible sources in one `run()` call that share the same `feedId`.
- **`:app` (`ViewingActualsRefresher.kt`) and `:desktop` (`DesktopViewingActualsHost.kt`):**
  - Override `feedIdFor(sourceId)` to `ViewingActualsRefresh.feedIdFor(sourceId, lat, lon) ?: sourceId`.
  - Both hosts then share the 15-minute request cooldown across display sources backed by the same actuals feed (e.g. `TOMORROW_IO`, `OWM`, `SILURIAN`, `WAPI` borrowing `NWS`), while keeping independent cooldowns for distinct feeds.

## Files Expected to Change

### `:shared`
- `shared/src/main/kotlin/com/weatherwidget/data/remote/SourceFetchTable.kt`
- `shared/src/main/kotlin/com/weatherwidget/shared/util/TargetedForecastSyncRun.kt`
- `shared/src/main/kotlin/com/weatherwidget/shared/util/TapForecastRefreshRun.kt`
- `shared/src/main/kotlin/com/weatherwidget/shared/util/FetchPaintCoalescer.kt` (new)
- `shared/src/main/kotlin/com/weatherwidget/shared/util/ViewingActualsRefresh.kt`
- `shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/TargetedForecastSyncHostContract.kt`
- `shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/ViewingActualsHostContract.kt`

### `:app`
- `app/src/main/java/com/weatherwidget/data/repository/WeatherApiHistoryBackfiller.kt`
- `app/src/main/java/com/weatherwidget/data/repository/ForecastFetchCoordinator.kt`
- `app/src/main/java/com/weatherwidget/data/repository/ForecastRepository.kt`
- `app/src/main/java/com/weatherwidget/data/repository/WeatherRepository.kt`
- `app/src/main/java/com/weatherwidget/widget/FullSyncPipeline.kt`
- `app/src/main/java/com/weatherwidget/widget/AndroidTargetedSyncHost.kt`
- `app/src/main/java/com/weatherwidget/widget/WeatherWidgetWorker.kt`
- `app/src/main/java/com/weatherwidget/widget/WidgetWorkScheduler.kt`
- `app/src/main/java/com/weatherwidget/widget/WorkInput.kt`
- `app/src/main/java/com/weatherwidget/widget/ViewingActualsRefresher.kt`

### `:desktop`
- `desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopWeatherRepository.kt`
- `desktop/src/main/kotlin/com/weatherwidget/desktop/DaemonRuntime.kt`
- `desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopTargetedSync.kt`
- `desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopViewingActualsHost.kt`

### Living Documentation
- `arch/forecast-and-observation-cadence.md` (update `Forecast sync order`, `TapForecastRefreshRun` fallback skip on live inline fetch, `ViewingActualsRefresh` feed-keyed cooldown, and `SourceFetchTable` deferred follow-ups in the tail)
- `arch/operations.md` (document `SYNC_PAINT_COALESCED`, `phase=fallback_skip cause=inline_succeeded`)

## Verification & Testing Plan

### New Integration Tests
1. **Android `FullSyncPipeline` + real `ForecastRepository` coalesced burst test (Robolectric + real Room DB):**
   - Trigger 4 concurrent forced targeted syncs (`TOMORROW_IO`, `OPEN_WEATHER_MAP`, `SILURIAN`, `WEATHER_API`) while `TOMORROW_IO` holds `syncMutex` and fetches all 4.
   - Verify:
     - `fetchFromAllApis` runs once, skips `WEATHER_API_HISTORY` on `PAINT_FIRST`, and returns `deferredFollowUps = setOf(WEATHER_API_HISTORY)`.
     - `painter.updateAllWidgets` runs **exactly once** (owner only); the 3 coalesced waiters log `SYNC_PAINT_COALESCED`, announce their own `SyncDoneNotice`, and skip duplicate paints/DB loads.
     - If the owner throws/cancels before completing paint, a coalesced waiter falls through and paints.
     - When `TargetedForecastSyncRun.runTail` executes later, `WeatherApiHistoryBackfiller` stores yesterday's 24 hourly observation rows and `DailyBlendRecomputeRun` recomputes yesterday's `daily_history` row once from SQLite.
2. **Android `WeatherWidgetWorker` tap-fallback awaits live inline fetch (Robolectric + real Room DB + `AndroidTapForecastRefresher.run`):**
   - Start an in-flight inline tap refresh gated on a `CompletableDeferred`, launch the `tapFallback = true` `WeatherWidgetWorker` concurrently:
     - When inline succeeds → fallback logs `phase=fallback_skip cause=inline_succeeded`, never calls `FullSyncPipeline`, returns `Result.success()`.
     - When inline fails (`false`) → fallback proceeds to `phase=fallback_run` and fetches.
     - When no inline is in flight (simulated fresh process after kill) → fallback runs `phase=fallback_run` as before.
3. **Desktop `DesktopTargetedSyncIntegrationTest` (real SQLite `DesktopWeatherDatabase` + `DesktopWeatherRepository` + `DaemonRuntime.runForecastSync`):**
   - Verify a `PAINT_FIRST` WeatherAPI refresh publishes the fresh forecast without calling `history.json` before paint, and then `DesktopPostSyncTail` runs `WEATHER_API_HISTORY` before `DailyBlendRecomputeRun` and updates yesterday's `daily_history` row.
   - Verify an `INLINE` (`Settings → Refresh data`) WeatherAPI refresh still runs `WEATHER_API_HISTORY` inline before its single publish.

### New Unit / UI Tests
1. **`:shared` `FetchPaintCoalescerTest`:**
   - Owner `complete(true)` unblocks multiple concurrent waiters with `true`.
   - Owner `complete(false)` (or double-complete after failure) unblocks waiters with `false`.
   - `shouldSkipPaint` respects `hasLocationBanner` and `uiOnly` guards.
2. **`:shared` `TapForecastRefreshRunTest` additions:**
   - `awaitInFlight` returns `null` when idle, suspends and returns `true` on success, returns `false` on failure/cancellation, and returns `null` again after completion.
3. **`:shared` `SourceFetchTableTest` additions:**
   - `runFollowUps(..., deferActuals = true)` runs `PRIOR_DAY_CLOUD` immediately, defers `WEATHER_API_HISTORY` (only when `parts.daily && stored`) and `NWS_STATION_ACTUALS` (when `parts.daily`, even when `stored = false`), and `runDeferredFollowUps` executes them in order with `FOLLOW_UP_FAIL` isolation.
4. **`:shared` `TargetedForecastSyncRunTest` additions:**
   - `deferredFollowUps` are deduplicated across a burst of `onFetched` calls, passed to `scheduleTail`, executed in `runTail` before `DailyBlendRecomputeRun.range`, and trigger a tail even when `stored = false` if `deferredFollowUps` is non-empty (e.g. failed NWS fetch with `NWS_STATION_ACTUALS`).
5. **`:shared` `ViewingActualsRefreshTest` & `ViewingActualsHostContract` additions:**
   - Two display sources sharing the same actuals feed (`feedIdFor`) share the 15-minute request cooldown; a source with a different feed is unaffected.

### Existing Tests Updated
- `app/src/test/java/com/weatherwidget/data/repository/WeatherApiHistoryBackfillerTest.kt` (remove expectation that `RoomWeatherApiHistoryHost.store()` invokes `observationRepository.recomputeDailyExtremesFromStoredObservations` directly; assert observations are stored without inline recompute).
- `app/src/test/java/com/weatherwidget/data/repository/RoomWeatherApiHistoryHostContractTest.kt` (remove unused `recompute` lambda parameter).
- `app/src/test/java/com/weatherwidget/widget/AndroidTargetedSyncHostContractTest.kt` and `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopTargetedSyncHostContractTest.kt` (wire new `runDeferredFollowUps` and `scheduleTail(..., followUps)` contract methods).
- `app/src/test/java/com/weatherwidget/widget/WeatherWidgetWorkerTapFallbackTest.kt` and `app/src/test/java/com/weatherwidget/widget/FullSyncPipelineSyncOrderTest.kt` (align mocks/signatures with `getWeatherDataWithOutcome` and `deferActualsFollowUps`).
- `app/src/test/java/com/weatherwidget/widget/PrefsViewingActualsHostContractTest.kt` and `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopViewingActualsHostContractTest.kt` (implement `feedIdFor` / shared-feed cooldown contract check).

### Runtime & End-of-Task Verification
1. Full cross-platform gate + deploy:
   ```bash
   ./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh
   ```
2. **Android runtime check** (emulator / Fold 4):
   - Toggle across multiple stale sources ending on `WEATHER_API`; inspect `app_logs` to verify:
     - `FORECAST_FETCH` completes and `TARGETED_SYNC stage=painted` lands without `WAPI_HISTORY_CHECK` or `DAILY_RECOMPUTE_PERF` preceding `NET_FETCH_COMPLETE`.
     - Any coalesced waiters log `SYNC_PAINT_COALESCED` rather than redundant `WIDGET_PAINT` waves.
     - Any 8 s fallback worker waking while inline is active logs `phase=fallback_skip cause=inline_succeeded`.
     - `POST_SYNC_ACTUALS_RUN` (~12 s later) executes `WAPI_HISTORY_CHECK` + `WAPI_HISTORY_RESULT` followed by a single `DailyBlendRecomputeRun`.
     - At most one `VIEWING_ACTUALS` request fires per shared actuals feed across the tap burst.
3. **Desktop runtime check:**
   - Switch to `WEATHER_API` in the desktop app, inspect `~/.local/share/weather-widget/weather.db` `app_logs` (`SOURCE_SWITCH_E2E`, `TARGETED_SYNC`, `POST_SYNC_ACTUALS_RUN`, `WAPI_HISTORY_*`) to verify `PAINT_FIRST` publishes before `WAPI_HISTORY` and the tail runs `WAPI_HISTORY` + recompute afterward.
