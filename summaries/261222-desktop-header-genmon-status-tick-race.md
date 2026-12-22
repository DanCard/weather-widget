# Session Summary: Desktop Header Temperature Lagging Genmon by One Status Tick

## User Prompts

1. `Desktop: Header temp says 39.9°, genmon says 40.1`
2. `yes`
3. `write a session summary to summaries/ dir`
4. `Add to the summary a high level description of the fix, or a conceptual description of the fix.`

## Root Cause

Evidence from `~/.local/state/weather-widget/autostart-20261222-071811.log`, `~/.local/share/weather-widget/weather.db` (`current_status`, WAL with `PRAGMA synchronous=2`), and live `genmon-weather-bin --format json`:

| Boundary | Daemon `CURR_TEMP_RESULT` (`current_status` write) | Genmon panel | UI `HEADER_CONTENT` |
|---|---|---|---|
| `08:22:00` | `39.03` (`39.0°`) | `39.0°` | — |
| `08:24:00` | `08:24:00.003` → `39.19` (`39.2°`) | `39.2°` | `08:24:00.096` → `39.0°` (stale from `08:22`) |
| `08:26:00` | `08:26:00.002` → `39.36` (`39.4°`) | `39.4°` | `08:26:00.061` → `39.2°` (stale from `08:24`) |
| `08:34:00` | `08:34:00.002` → `39.95` (`39.9°`) | `39.9°` | — |
| `08:36:00` | `08:36:00.003` → `40.11` (`40.1°`) | `40.1°` | `08:36:00.065` → `39.9°` (stale from `08:34`) |
| `08:37:59` | *(history window config save forced UI `remember` re-eval)* | `40.1°` | `08:37:59.520` → `40.1°` (caught up) |
| `08:38:00` | `08:38:00.002` → `40.28` (`40.3°`) | `40.3°` | Still `40.1°` (stale from `08:36`) |

Both the daemon (`DaemonRuntime.kt` loop 3a) and the UI (`DesktopUiApplication.kt`) ran independent `delay()` loops aligned to the exact same `STATUS_TICK_MS` (120 s) `:00.000` wall-clock boundary, with no daemon-to-UI notification on the periodic tick. At every 2-minute boundary, the UI woke at `:00.000`, recomposed, and queried `weatherDao.getCurrentStatus(...)` *before* the daemon finished resolving and fsyncing its SQLite `upsertCurrentStatus` transaction — consistently reading the previous tick's row and lagging genmon by 2 minutes.

### Flaky Test Found & Fixed During Gate

Running `./scripts/unit-tests.sh` hit a failure in `ForecastRepositorySnapshotDisplayedRainChanceTest > snapshot stores hourly window max night chance over NWS raw period field` (`expected:<14> but was:<null>`). The test pinned `repository.clock = { beforeEightAm }` (06:00 AM), but `DailyHistorySnapshotter` hardcoded `System.currentTimeMillis()` / `LocalDate.now()` instead of using `ForecastRepository.clock` — causing the test to fail whenever executed after 08:00 AM local time (once today's 8 pm–8 am night window closed).

## Conceptual Fix

Instead of having both the daemon and the UI wake up independently on the same 2-minute wall-clock boundary and race over the SQLite `current_status` table, the daemon is now the single driver of the status tick while connected:

- **Strict happens-before ordering**: At each 2-minute boundary (and after cached publishes on source toggles), the daemon resolves the temperature, commits `current_status` to SQLite, refreshes genmon, and *then* pushes a lightweight 1-byte `'S'` signal over the existing `ui-notify.sock` channel.
- **Lightweight UI consumption**: Upon receiving `'S'`, the UI advances its wall clock and re-reads only the single `current_status` row—guaranteeing it sees the exact same committed temperature as genmon in the same CPU wakeup burst, with one recomposition and without triggering full observation/history reloads.
- **Disconnected safety net**: While connected to `ui-notify.sock`, the UI's own 2-minute boundary timer stays dormant (preventing any competing `:00.000` wakeup or stale flash); if the daemon disconnects or restarts, the local boundary timer automatically resumes as a fallback.

For the Android test flake, the conceptual fix was completing clock injection: `DailyHistorySnapshotter` now reads time through the same injectable `clock` owned by `ForecastRepository` instead of calling `System.currentTimeMillis()` directly, making rain-chance window freeze tests deterministic at any time of day.

## Summary of Changes

1. **[UiNotifyChannel.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/UiNotifyChannel.kt)**:
   - Added `STATUS_TICK_BYTE` (`'S'`) and `UiNotifyServer.pushStatusUpdated()`.
   - Added `onStatusUpdated` and `onConnectionChanged` callbacks on `UiNotifyClient`, coalescing `'S'` per read without triggering a full `"push"` `loadCached()` reload.
2. **[DesktopProcess.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopProcess.kt)**:
   - Added `notifyStatusUpdated()` helper forwarding `pushStatusUpdated()` over `ui-notify.sock`.
   - Added `DesktopStatusClock.recordTick(nowMs)` so normal daemon-driven boundary pushes advance `scheduledBoundaryMs` without flagging `resyncTicker` (still flagging resync if an entire period was skipped or wall clock stepped backward).
3. **[DaemonRuntime.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/DaemonRuntime.kt)**:
   - Called `notifyStatusUpdated()` immediately *after* `panelPublisher.refreshCurrentStatus()` + `panelPublisher.triggerPanelRefresh()` on each `STATUS_TICK_MS` tick.
   - Called `notifyStatusUpdated()` after `panelPublisher.publishForecastState(cached)` + `panelPublisher.triggerPanelRefresh()` in `runLaunchRefresh` when `launchCacheNotifiesUi(reason)` is false (source toggles / source-list edits), keeping the header locked to genmon without a redundant UI `loadCached()`.
4. **[DesktopUiApplication.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopUiApplication.kt)**:
   - Handled `UiNotifyClient.onStatusUpdated` by advancing `nowMs`, calling `statusClock.recordTick(now)`, and bumping a lightweight `statusUpdateCount` keyed into `publishedStatus` (without bumping `dataUpdateCount`, avoiding unnecessary Observations/History window reloads every 2 minutes).
   - Tracked `uiNotifyConnected` (guarded with an `AtomicBoolean` in `DisposableEffect` so a disposed client cannot clobber its successor's state) and gated the UI's local `STATUS_TICK_MS` boundary `LaunchedEffect` to run only as a fallback when disconnected from `ui-notify.sock`.
5. **[DailyHistorySnapshotter.kt](../app/src/main/java/com/weatherwidget/data/repository/DailyHistorySnapshotter.kt)** & **[ForecastRepository.kt](../app/src/main/java/com/weatherwidget/data/repository/ForecastRepository.kt)**:
   - Forwarded `clock = { clock() }` from `ForecastRepository` into `DailyHistorySnapshotter` and replaced hardcoded `System.currentTimeMillis()` / `LocalDate.now()` calls with `clock()`.
6. **[DesktopStatusClockTest.kt](../desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopStatusClockTest.kt)** & **[UiNotifyChannelTest.kt](../desktop/src/test/kotlin/com/weatherwidget/desktop/UiNotifyChannelTest.kt)**:
   - Added unit tests for `DesktopStatusClock.recordTick` (normal boundary, mid-period push, and skipped-period resync).
   - Added a real Unix-socket + real SQLite integration test verifying `pushStatusUpdated()` delivers the newly committed `current_status` row without a full `"push"` reload and tracks connect/disconnect transitions.
7. **[operations.md](../arch/operations.md)**:
   - Documented the daemon's `S` status-tick push on `ui-notify.sock` and the UI's disconnected fallback ticker under *Desktop operation*.

## Verification

- **Full cross-platform gate** (`./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`):
  - **8,094 JVM unit tests passed** (4,083 shared, 1,159 desktop, 2,852 Android including `ForecastRepositorySnapshotDisplayedRainChanceTest`).
  - **134/134 emulator tests passed** on `Generic_Foldable_API36`; `installDebug` installed on 4 connected devices; dex budget 0 of 32,949 methods over limit.
  - Desktop distributable rebuilt and restarted cleanly.
- **Live 2-minute boundary verification** (`08:50:00` in `~/.local/state/weather-widget/autostart-20261222-084837.log`):
  - `08:50:00.004` — Daemon resolved & committed `current_status`: `41.73°F` (`41.7°`).
  - `08:50:00.142` — UI logged `HEADER_CONTENT: source=NWS view=TEMPERATURE icon=ic_weather_clear temp=41.7° delta=-7.3` (single recomposition, zero lag, no resync log spam).
  - `genmon-weather-bin --format json` returned `41.7° -7.3` — exact match with header and SQLite `current_status`.
