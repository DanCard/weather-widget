# Tap-started forecast refreshes survive a Samsung job stop

Date: 2026-11-30. Status: implemented (Fold 4 verified 2026-11-30 07:52: four toggles, each source fetched in-process in 1–3 s, retries skipped, nothing BLOCKED).

## User report

"fold-4 seems to be having a hard time updating."

## Evidence (Galaxy Z Fold 4, SM-F936U1, RFCT70G352Y, on Wi-Fi)

Sources: `backups/20261130_043702_sm-f936u1_RFCT70G352Y`, the app's WorkManager DB pulled with
`run-as` (`no_backup/androidx.work.workdb`), and live logcat.

1. 04:34:16 Refresh tap → `STALE_REFRESH_ENQUEUE target=WEATHER_API policy=KEEP` → forced sync
   `6e2ef861` (`weather_widget_one_time`). `FORECAST_FETCH source=WEATHER_API ok=true` 04:34:18;
   paint done 04:34:19 (`SYNC_ORDER order=paint_first`). The worker kept running its post-fetch
   stages (`weather_fetched`, `hourly_fetched`, backfill).
2. 04:34:21.036 system `OlafRestriction: olaf state update: state=true`; JobScheduler released the
   app's `SystemJobService` wakelocks; `WM-WorkerWrapper … 6e2ef861 … was cancelled`. Workspec
   `stop_reason=11` (`STOP_REASON_BACKGROUND_RESTRICTION`), `run_attempt_count=1`, back to ENQUEUED.
   The app logged only `SYNC_CANCELLED stopReason=-256`.
3. The head then had **no `SystemIdInfo` row and no JobScheduler job**. `FreecessController
   restrictJobsByOlaf: restrict=true, uid=10365` and `FreecessHandler freeze com.weatherwidget`
   every 6 s afterwards.
4. Toggles to NWS (04:34:38), Silurian (04:35:01) and OWM (04:35:11) each became an
   `enqueueForcedSync` follow-up (`APPEND_OR_REPLACE` on the same unique name) → BLOCKED (state 4)
   behind `6e2ef861` (dependency chain 6e2ef861 ← NWS ← SILURIAN ← OWM). Each showed
   `REFRESH_TOAST queued=BOTH|FORECAST … shown`. No forecast fetch ran from 04:34:19 until a
   force-stop at 04:42; same pattern at 00:06 (Silurian toggle never fetched).
5. Recovery (2026-11-30 04:42, user-approved): `am force-stop` + debug PRUNE broadcast to start
   the process → WorkManager rescheduled; head SUCCESS 04:44:24, then NWS 04:44:26, SILURIAN
   04:44:32, OWM 04:44:36, all `ok=true`.

## Root cause

Two app-side design choices turn one OEM job stop into a stall of every later tap refresh:

- **One shared chain.** Every forced sync uses the unique name `weather_widget_one_time`; a
  targeted follow-up is appended behind whatever is unfinished there
  (`WidgetWorkScheduler.enqueueForcedSync`, added 2026-10-15 so KEEP stopped dropping targeted
  requests). A stopped head blocks all its followers indefinitely.
- **Tap refresh depends on a job starting.** Samsung Olaf/Freecess can stop and then refuse to start
  the app's jobs while the user is still looking at the widget; the tap's own process time
  (`goAsync`) is the one window the app is guaranteed.

The notice claims `queued` because `refreshIfStale`/`ViewingForecastRefresher` only check whether
the enqueue call succeeded.

Uncertain, and the fix does not depend on it: why WorkManager 2.9.0 left the re-enqueued head
with no JobScheduler job (likely in-process GreedyScheduler run + OEM stop).

## Proposed fix

### 1. Run a tap's targeted forecast fetch inline, inside the tap's window (Android)

Widget-tap targeted refreshes (`refreshIfStale` with a target, `ViewingForecastRefresher.onRender`,
toggle-API) start the one-source fetch in-process through `UserRefreshRunner` (app scope) from the
receiver's `goAsync` coroutine, instead of enqueuing `WeatherWidgetWorker`. On success the existing
`TargetedForecastSyncRun.onFetched` paints and requests the tail (unchanged).

The receiver awaits the fetch up to a deadline (**8 s**, inside the ~10 s broadcast budget). If the
fetch has not finished by then, or fails with a transport error, it enqueues the WorkManager
fallback (§2). A still-running inline fetch and its fallback coalesce under the repository's
existing lock (`ForcedRefreshSatisfaction.isSatisfiedByCompletedFetch`), so the source is fetched
once.

Untargeted forced syncs (Settings → Refresh data, location change, debug FULL_SYNC) stay on
WorkManager: they are long, and only Settings refreshes all sources.

### 2. One unique name per targeted source for the fallback

The fallback uses `weather_widget_forced_<SOURCE_ID>` with `KEEP` (a pending one for the same source
already covers the request). Drop the `APPEND_OR_REPLACE` follow-up chain and
`needsForcedFollowUp`. A stopped job then stalls only its own source, and a later tap on that source
runs inline again (§1) regardless.

### 3. Honest notice

- `Queued(FORECAST)` only when the inline fetch has started (or the fallback was newly enqueued).
- If the same source already has fallback work that was stopped (`runAttemptCount > 0`, not
  running), log `FORCED_SYNC_STALLED source=… stopReason=… ageMin=…` and run inline anyway.
- `SYNC_CANCELLED` logs the WorkManager stop reason (`getStopReason()`), not just `-256`, so an
  OEM stop (11) is distinguishable from our own cancellation in `app_logs`.

### 4. :shared

The decision "inline within a deadline, else defer; which notice to show" goes in a small
`:shared` rule (`TapForecastRefreshRun` with a `Host` for `fetchInline`, `enqueueDeferred`,
`stalledDeferred`, `log`). Desktop's `requestSourceRefresh` already fetches in-process; it adopts the
same rule with `enqueueDeferred` = no-op, so the notice logic and logging match on both platforms.

## Tests

- `:shared` unit: `TapForecastRefreshRun` — inline success within deadline (no defer), deadline
  passed (defer once), stalled deferred work (inline + `FORCED_SYNC_STALLED`), notice per branch.
- Android integration (Robolectric + `work-testing` `TestDriver`, real `WidgetWorkScheduler`):
  forced fallback for A is enqueued and stopped; a tap for B must be ENQUEUED (not BLOCKED) under its
  own name and runnable; a second tap for A keeps the existing fallback.
- Android integration: `TapForecastRefreshRun` wired to the Android host with a real Room DB and a
  fake source client — inline fetch stores rows and paints, logs `FORECAST_FETCH`.
- Update/remove the `needsForcedFollowUp` tests; `UserRefreshScopeGuardTest` must include the new
  call site.

## Verification

- Fold 4 and Pixel: toggle through four stale sources quickly; each source must log `FORECAST_FETCH`
  within a few seconds of its own tap, with no `weather_widget_one_time` BLOCKED rows in the WM DB.
- Emulator: `adb shell cmd jobscheduler` cannot trigger Olaf, so simulate the stop by freezing the
  app (`am freeze`/`cmd activity freeze`) right after the first tap, then tap another source.
- Desktop: `./scripts/buildStart-desktop.sh`, source refresh from the widget, check logs/notice.
- End-of-task gate: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.

## Docs

Update `arch/forecast-and-observation-cadence.md` (tap-refresh path, per-source fallback names) and
`arch/operations.md` (Samsung section: Olaf `stop_reason=11`, how to read the WM DB; link the
Freecess plan).
