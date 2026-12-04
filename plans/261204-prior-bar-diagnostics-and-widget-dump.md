# Prior-bar render diagnostics, `DUMP_WIDGETS` debug hook, and forensic script

## User Prompts

1. `fold-4 : I'm surprised OWM is missing yesterday forecast bars on daily forecast view.  I thought we fetched yesterday's forecast several times yesterday.  Am I mistaken?`
2. `write session summary to notes/ dir`
3. `Is there something we can do to make this kind of anaylsys easier / faster?  Is there additional logging that should be done?`
4. `Can we do all?`
5. `I asked a dumb question, you interpreted that is approval which is not good.  Can I get a plan?`
6. `What not write to app_logs?`
7. `yes`

## Evidence & Friction Points (2026-12-04, `fold-4` OWM investigation)

See [notes/261204-fold4-owm-missing-yesterday-forecast-bars.md](../notes/261204-fold4-owm-missing-yesterday-forecast-bars.md) for the underlying findings. Three diagnostic gaps slowed that investigation:

1. **Prior-bar decisions are invisible in default logcat / desktop console logs.**
   - `DailyColumnBuilder.kt` logs `futurePrior ...` via the lambda-form `Log.v(TAG) { ... }`, which `AndroidLogSink.isLoggable` suppresses unless `adb shell setprop log.tag.DailyColumnBuilder VERBOSE` was set *before* the paint.
   - `DailyViewLogic.kt` already emits one `Log.d` per column (`prepareGraphDays: date=... shown=... older=... icon=...`), and `DailyRenderLogger.kt` already emits a single `VERBOSE` `DAILY_RENDER` summary per paint (`cloud=... cloudMissing=...`), but neither records whether each column's prior bar was drawn, dashed, or why it was skipped. Diagnosing OWM required pulling the 40 MB DB and re-implementing `PriorDayForecast` in an ad-hoc script.
2. **Rendered widgets cannot be inspected when another app is foreground.**
   - `screencap` showed Google Chat (foreground on `fold-4`) rather than widget `392`, even though the app already retains the last pushed `RemoteViews` in `WidgetViewsHistory` and can render `widget-<id>.png` via `WidgetImageCapture.capture` (used by in-app bug reports).
3. **Database forensics for fetch gaps and source enable/disable history are manual.**
   - Checking why a source lacked rows before `now − 24h` required multiple ad-hoc SQLite queries across `FORECAST_FETCH`, `SOURCE_ORDER`, `SOURCE_LIST_EDIT`, `SOURCE_FETCH_GATE`, `forecasts`, and `daily_history`.

## Plan

### 1. Shared prior-bar diagnostics in daily render logs & change-gated `app_logs` (`:shared`, `:app`, `:desktop`)

Per-render lines stay ephemeral (logcat / desktop console only) to avoid 2-minute repaint DB churn, while a **change-gated** `DAILY_PRIOR_BARS` summary persists to `app_logs` (mirroring `HeaderFitChangeLog` / `HeaderFitPersistLog`) so the state survives logcat rollover and reaches bug-report `logs.tsv` for 72 h.

- **`:shared` (`PriorBarDiag.kt`, `PriorBarChangeLog.kt`, `DailyColumnBuilder.kt`, `BugReportLogs.kt`)**:
  - Add pure-Kotlin `PriorBarDiag` with compact per-column formatters and a stable structural signature:
    - **Past columns**: `57.5/53.6(frozen)`, `57.5/53.6(live)`, `57.5/53.6(dashed,fallback)`, or `none(no_rows|incomplete,rows=N)`.
    - **Today column**: `58.0/52.0(dashed,hi=12-03T13:57,lo=12-02T04:42)` (collapsed to `at=...` when high/low share a fetch), or `none(hi=...,lo=...)`.
    - **Future columns**: `off`, `climate`, `58.1/49.0(dashed,at=12-02T04:42)`, or when skipped with `showFuturePriorBar=true`: `none(no_rows)`, `none(earliest=12-03T13:57>cutoff=12-03T05:45)`, or `none(missing_side,cutoff=...)`.
    - **Render rollup (`PriorBarDiag.summary`)**: single-field summary over visible columns matching `cloud=X/Y cloudMissing=...`, e.g. `prior=5/7(dashed=3,missing=2026-12-07(d3),2026-12-08(d4))`.
    - **Change-gated `PriorBarChangeLog`** (tag `DAILY_PRIOR_BARS`): keyed by `(scope, sourceId)` (`widget-<id>` on Android, `"desktop"` on desktop). Persists on the first render of a key in a process and whenever the **structural signature** changes (setting flag + per-date state `solid|dashed|missing|climate|off` + picked/earliest fetch timestamps, explicitly **excluding** the ticking `cutoff=HH:mm` clock so a missing future bar does not re-log every 2-minute repaint). The persisted line carries `summary` plus `nonSolid=[...]` listing every dashed/missing column's full provenance (including the `cutoff=` at the time the transition occurred); when all eligible columns are solid, `nonSolid` is omitted.
  - Add `DAILY_PRIOR_BARS` to `BugReportLogs.KEY_EVENT_TAGS` (INFO level, like `HEADER_FIT`) so bug reports keep it for 72 h.
  - Add `val priorBarDiag: String? = null` and `val priorBarSig: String? = null` (or a small `PriorBarInfo` value object) to `DailyColumn`, populated in `DailyColumnBuilder.build`.
- **`:app` (`DailyViewLogic.kt`, `PriorBarDiagnosticRow.kt`, `DailyForecastGraphRenderer.kt`, `DailyRenderLogger.kt`, `DailyViewHandler.kt`, `DailyGraphRenderer.kt`)**:
  - Append ` prior=${column.priorBarDiag}` to the existing per-column `Log.d` line in `DailyViewLogic.sharedColumn` (logcat-only).
  - Add `PriorBarDiagnosticRow` (mirroring `CloudCoverDiagnosticRow`) implemented by `DailyForecastGraphRenderer.DayData`.
  - Append `PriorBarDiag.summary(...)` to the existing `VERBOSE` `DAILY_RENDER` line in `DailyRenderLogger.logDailyRenderSummary` (logcat-only).
  - Persist `DAILY_PRIOR_BARS` at `INFO` to `app_logs` via `appLogDao.log(...)` only when `PriorBarChangeLog.shouldPersist(...)` returns true.
- **`:desktop` (`DesktopDailyForecastModel.kt`)**:
  - Emit one `Log.d` console line (`dailyPrior source=<id> <summary> cols=<date=diag ...>`) whenever daily columns are built.
  - Persist `DAILY_PRIOR_BARS` at `INFO` via `AppLog.i(...)` (routed through `DesktopAppLogQueue`, never blocking UI) only when `PriorBarChangeLog.shouldPersist(...)` returns true.

### 2. Debug-only `DUMP_WIDGETS` adb hook (`app/src/debug/`)

- Add `DebugWidgetDumpReceiver` in `app/src/debug/java/com/weatherwidget/debug/` and register it in `app/src/debug/AndroidManifest.xml` (`android:exported="true"`, `android:permission="android.permission.DUMP"`, absent from release builds).
- Action: `com.weatherwidget.debug.DUMP_WIDGETS` (optional `--ei appWidgetId <id>`; omit to dump all active `WeatherWidgetProvider` widgets).
- Runs `WidgetImageCapture.capture` on the main thread (required for `RemoteViews` inflation) inside `goAsync()` + `Dispatchers.Main.immediate`, writes `cache/debug_widgets/widget-<id>.png` and `cache/debug_widgets/manifest.txt` on `Dispatchers.IO` (cleaning stale `widget-*.png` when dumping all), finishes `pending.finish()` in `finally`, and logs `DUMP_WIDGETS widget=<id> status=<ok|missing> path=... <note>` at `Log.i`.
- Pullable via `adb -s <serial> exec-out run-as com.weatherwidget cat cache/debug_widgets/widget-<id>.png > /tmp/widget-<id>.png` with no screen interaction and no `screencap` multi-display warning prefix.

### 3. Read-only forensic script (`scripts/inspect-prior-bars.py`)

- Standard-library Python 3 script (zero external deps, read-only) supporting:
  - `--serial <adb-serial>` (pulls `weather_database{,-wal,-shm}` + `active_weather_location.xml` into a temporary directory, auto-detects device timezone via `persist.sys.timezone`)
  - `--db <path>` (defaults to desktop `~/.local/share/weather-widget/weather.db`; also works on extracted bug-report `weather_database.db`, copied to temp dir so live WAL is never locked)
  - `--source <id-or-alias>` (`OWM`, `NWS`, `SILURIAN`, `OPEN_METEO`, etc.), plus optional `--now`, `--tz`, `--lat`/`--lon`, `--days-back`, `--days-forward`, `--lookback-hours`, `--gap-hours`.
- Prints three sections:
  1. `FORECAST_FETCH` timeline with explicit `GAP` callouts for gaps ≥ `--gap-hours` (default 12 h).
  2. Source enable/disable & fetch-gate transitions (`SOURCE_LIST_EDIT` add/remove for that source, `SOURCE_ORDER` add/remove, and collapsed `SOURCE_FETCH_GATE` `ON` / `OFF(on-demand)` / `ABSENT(disabled)` transitions).
  3. Per-day `PriorDayForecast` resolution table (`PAST`, `TODAY`, `FUTURE`) mirroring `PriorDayForecast.kt` (`resolvePast`, `select`, `selectAsOf`, `isPickStale`, `isFuturePickStale`), showing exact status (`SOLID`, `DASHED`, `MISSING`, `NONE`), temperatures, timestamps, and exact reason (including when a missing future bar will appear).

### 4. Living documentation (`arch/operations.md`)

- Document `com.weatherwidget.debug.DUMP_WIDGETS` under **Debug-build adb hooks**.
- Document `DAILY_PRIOR_BARS` (change-gated `app_logs` + 72 h bug-report key event), `DAILY_RENDER` / `prepareGraphDays` `prior=`, `SOURCE_ORDER` / `SOURCE_LIST_EDIT` / `SOURCE_FETCH_GATE` checks, and `scripts/inspect-prior-bars.py` concisely under **Device and emulator evidence**.

## Verification

### New Unit / UI Tests
- `shared`: `PriorBarDiagTest` — unit tests for `formatPast` (frozen, live, dashed fallback, no rows, incomplete), `formatToday` (solid, dashed, same-fetch collapse, missing side), `formatFuture` (off, climate, solid, dashed, `earliest>cutoff`, missing side, no rows), `summary` (all solid, dashed count, missing dates list, `showFuturePriorBar=false`), `PriorBarChangeLog` (persists first render, suppresses duplicate renders even as `now`/`cutoff` ticks forward minute-by-minute, persists again when a missing bar appears or dashed turns solid, isolates keys per widget + source), and `BugReportLogs` retaining `DAILY_PRIOR_BARS` in the 72 h key-event window.

### New Integration Tests
- `app`: `DailyRenderPriorDiagTest` — exercises `DailyViewLogic.prepareGraphDays` + shared `DailyColumnBuilder` + `DailyRenderLogger` (with real in-memory Room `AppLogDao`) reproducing the Dec 2–4 OWM 33h-gap scenario: verifies past frozen/live, today dashed, Sat/Sun dashed, Mon/Tue `earliest>cutoff` missing, rollup `prior=5/7(dashed=3,missing=...)`, and that `DAILY_PRIOR_BARS` writes once on initial render, skips on a repeat render 2 min later, and writes a second row once `now` crosses `13:57` and Mon/Tue turn solid.
- `app`: `DebugWidgetDumpReceiverRoboTest` (Robolectric) — verifies `DebugWidgetDumpReceiver` captures recorded `WidgetViewsHistory` views through `WidgetImageCapture`, writes valid PNG files + `manifest.txt` under `cache/debug_widgets/`, handles missing history gracefully, cleans stale PNGs on full dump, and honors `--ei appWidgetId`.

### Existing Tests Updated
- Check `BugReportLogsTest` (if it asserts exact `KEY_EVENT_TAGS` contents) and update if needed; verify existing daily render and bug-report image tests remain green.

### Runtime & Gate Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify on an attached emulator/device and desktop:
  1. `adb logcat -d | grep -E "DAILY_RENDER|prepareGraphDays"` shows the new `prior=` fields cleanly, and `app_logs` contains a single `DAILY_PRIOR_BARS` row per widget+source state (no 2-minute spam).
  2. `com.weatherwidget.debug.DUMP_WIDGETS` writes valid `cache/debug_widgets/widget-<id>.png` files and inspect one visually.
  3. `scripts/inspect-prior-bars.py` runs cleanly against both a live Android device (`--serial`) and desktop (`--db`).
  4. Desktop console log (`~/.local/state/weather-widget/autostart-*.log`) shows `dailyPrior` and desktop `app_logs` gets change-gated `DAILY_PRIOR_BARS` rows.
