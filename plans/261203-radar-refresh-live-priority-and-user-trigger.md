# Rain-now radar: live read priority, drop-count repaints, and user-triggered radar refresh

## User Prompts

1. `Why do number of current rain dots on fold-4 and desktop not the same currently?`
2. `I hit refresh on both fold-4 and desktop.  Shouldn't that refresh the radar / sync the radar?`
3. `should we do both 1 and 2?`
4. `Yes, and change radar throttle to 5 minutes or less.`
5. `forecast throttle can remain at 10 minutes`

## Evidence & Root Cause (2026-12-03, Mountain View 37.417,-122.089)

1. **Fold 4 showed 1 drop (`ic_weather_rain_now_1`) while desktop showed 6 drops (`ic_weather_rain_now_6`) even after hitting Refresh on both.**
   - Both devices refreshed radar live (`user_refresh:observations` at 15:52:48 on desktop, `user_observations_screen` at 15:53:05 on Fold 4) and received the exact same NOAA pixel: `rgba=78,126,178,255` (`LIGHT`, 1 drop). Both had the same dry nearest station (`KNUQ@3.8km`).
   - Desktop's `radar_frames` had `15:44:15` green (`14,206,20`, `RAINING`, 6 drops) as its newest row; at `15:52:48`, `15:52:48 - 15:44:15 = 8m33s < 9m` (`STEP_MS - STEP_SLACK_MS`), so `fillHistory` stored 0 frames.
   - `RadarNowSampler.refresh` then promoted desktop's 8.5-minute-old `15:44:15` green frame over the fresh `15:52:48` live blue read (`frame outranks read`), writing `14,206,20` back to `~/.cache/weather-widget/radar-now.txt`. Fold 4 had stored `15:49:49` blue, so its live blue read stood. Desktop only dropped to 1 drop at `15:57:57` when `radar_watch` finally stored the `15:55:59` blue frame.
   - Since `read()` and `fillHistory()` now query the exact same ±2 km quantized `RadarArea` box, a successful live `read()` is always NOAA's newest mosaic frame; overriding it with an older stored `radar_frames` row creates up to ~9 minutes of stale drop counts and cross-device drift.
2. **Main widget / popup / Settings Refresh did not refresh radar.**
   - Those paths run forecast syncs (`AndroidTapForecastRefresher` / `FullSyncPipeline`, `DesktopForecastSync`) and never call `RadarNowSampler.refresh`, and a 10-minute forecast-throttled tap skips network work completely.
   - Fold 4 also saw four 30-second NOAA timeouts (`RADAR_NOW_FAIL`) between 15:38 and 15:51, so user-triggered radar refresh must run non-blocking without stalling or failing forecast refreshes.
3. **Same-level drop-count changes did not trigger repaints, and desktop `WidgetHeader` cached `rainNow` per minute.**
   - `RadarWatch`, `CurrentConditionsRun`, and `DaemonRuntime.tickRadarWatch` checked `after?.level() != refresh.before`, missing drop-count changes within the same `RainNow.Level` (e.g. `RAINING` 4 → 8 drops).
   - `DesktopWidgetHeader` keyed `remember` for `rainNow` on `(forecast.raw, ..., nowEpoch / 60_000L)`, so a mid-minute radar-only update where `forecast.raw` was unchanged waited up to 59 s to repaint.

## Design & Changes

### 1. Trust a successful live radar read (`:shared` `RadarNowSampler`)
- In `RadarNowSampler.refresh`:
  - **When `read != null`:** store `read` directly (`fromFrame = false`). Do not let an older stored `radar_frames` row override a fresher live read.
  - **When `read == null`** (e.g. NOAA `GetMap` timed out, as happened on Fold 4 at 15:41 and 15:51): fall back to `base = current(lat, lon)`, and if `fillHistory` succeeded and stored/has a newest frame within `RADAR_MAX_AGE_MS` whose `frameTimeMs` is strictly newer than `base?.sampledAtMs` (or when `base == null`), promote that frame (`fromFrame = true`, `areaEcho = frame.isWet || (base?.areaEcho == true)`).
- Extend `RadarNowSampler.Refresh` with `beforeDrops: Int?` and `val changed: Boolean` (`after?.level() != before || after?.drops() != beforeDrops`).
- Update `RadarWatch`, `CurrentConditionsRun`, and `DaemonRuntime.tickRadarWatch` to check `refresh.changed` instead of only `after?.level() != refresh.before` so within-level drop-count changes bump `StoredDataVersion`, log `RADAR_NOW` (including `drops=`), and push a desktop repaint.

### 2. Shared user-triggered radar refresh with ≤ 5 min throttle (`:shared` `UserRadarRefresh`)
- Add a shared runner `UserRadarRefresh` in `:shared` (`shared/src/main/kotlin/com/weatherwidget/shared/observations/UserRadarRefresh.kt`):
  - **Throttle:** `THROTTLE_MS = 2 * 60_000L` (2 minutes, matching NOAA's ~2-minute mosaic publish cadence and ≤ 5 minutes; `RadarWatch.INTERVAL_MS` remains 5 minutes, and forecast `UserRefreshThrottle.THROTTLE_MINUTES` remains 10 minutes).
  - Checks `sampler.current(lat, lon)?.checkedAtMs`: if checked within `THROTTLE_MS`, skips (logs `RADAR_USER_REFRESH` at VERBOSE `outcome=throttled`).
  - Single-flight per process (`AtomicBoolean` in-flight guard) so overlapping taps don't stack concurrent NOAA calls (`outcome=in_flight`).
  - Calls `sampler.refresh(lat, lon, reason)`:
    - If `refresh.changed`: bumps `StoredDataVersion`, logs `RADAR_NOW` at INFO, and invokes `onChanged()` for a repaint.
    - If `refresh.history?.noteworthy == true`: logs `RADAR_HISTORY` at DEBUG and bumps `StoredDataVersion` on wet/corroborated frames.
    - Swallows non-cancellation exceptions (logging at WARN) so NOAA timeouts never disrupt user refresh flows.

### 3. Wire user-triggered radar refresh on both platforms (non-blocking, even when forecast-throttled)
- **Android (`:app`):**
  - Expose `triggerUserRadarRefresh(reason: String)` on `CurrentTempRepository` (or a thin singleton using `@ApplicationIoScope`, `ActiveLocationResolver`, `UserRadarRefresh`, and `WidgetWorkScheduler.enqueueUiRepaint(context, reason = "radar_user_refresh")` on change).
  - Fire asynchronously (non-blocking) on user-initiated refresh taps, **both when allowed and when throttled / `ALL_FRESH`**:
    1. Widget Refresh (`WidgetRefreshCoordinator.refresh`, `userInitiated = true`)
    2. Settings → Refresh data (`SettingsActivity`)
    3. Forecast Comparison Refresh (`ForecastComparisonActivity`)
    4. Observations Refresh (`CurrentObservationsActivity`) when throttled (when allowed, `CurrentConditionsRun` already runs `radarNowSampler.refresh`).
- **Desktop (`:desktop`):**
  - Add `FetchRequest.Kind.RADAR` in `DaemonFetch.kt` and handle it in `DaemonRuntime` through the shared `UserRadarRefresh` (on `daemonScope` / `Dispatchers.IO`), calling `notifyDataUpdated()` when `refresh.changed` is true.
  - In `DesktopUiApplication`: add a fire-and-forget `triggerUserRadarRefresh(origin: String)` helper (runs on `uiScope`, does not set `refreshInFlight`, does not show failure toasts) and invoke it on:
    1. Popup / panel / Settings Refresh (`requestFullRefresh` — allowed, throttled, and `ALL_FRESH`)
    2. Forecast Comparison Refresh (`requestSourceRefresh` — allowed and throttled)
    3. Observations Refresh (`requestObservationsRefresh` — when throttled; when allowed, `Kind.OBSERVATIONS` already samples radar).
  - Pass `dataUpdateCount` into `WidgetPopup` → `WidgetHeader` (`DesktopWidgetHeader.kt`) and include it in `remember(...)` for `rainNow`, so a mid-minute radar-only update repaints the header immediately.

### 4. Living Documentation
- Update `arch/forecast-and-observation-cadence.md` (radar live-read priority over older stored frames, timeout fallback, `UserRadarRefresh` 2-minute throttle on user Refresh even while forecast-throttled, drop-count repaint trigger).
- Deduplicate any repeated descriptions across `arch/` (`rg` check).

## Verification

### New Integration Tests
- **Shared (`RadarWatchTest` / `UserRadarRefreshTest`):** Ktor `MockEngine` + real `RadarNowSampler` + `FrameStore` + `UserRadarRefresh` + `RainNow`:
  - Replay of 2026-12-03 15:52: stored `15:44:15` green frame + live `15:52:48` blue read (`stored=0`) → live blue read wins (`fromFrame=false`, 1 drop, `RADAR_TRACE`).
  - Live `GetMap` failure (`503`/timeout) + `fillHistory` returns newer frame → promotes the newer frame (`fromFrame=true`).
  - Within-level drop-count change (e.g. `RAINING` 4 drops → 8 drops) sets `Refresh.changed = true`, bumps `StoredDataVersion`, and invokes `onChanged()`.
  - `UserRadarRefresh` enforces 2-minute throttle via `checkedAtMs`, coalesces concurrent in-flight requests, and triggers `onChanged()` when drops change.
- **Desktop (`DaemonFetchRadarIntegrationTest` or in existing daemon/desktop integration test):** Real `DesktopWeatherDatabase` + `FileRadarNowStore` + `DaemonRuntime` `FetchRequest.Kind.RADAR` handling updates `radar-now.txt`, honors 2-minute throttle, and notifies UI on change.
- **Android (`WidgetRefreshRadarRoboTest` / Robolectric):** `WidgetRefreshCoordinator.refresh(..., userInitiated = true)` triggers user radar refresh both when forecast refresh is allowed and when forecast refresh is rate-limited.

### New Unit / UI Tests
- **Desktop (`DesktopWidgetHeaderTest` / `DesktopUiTest`):** Changing `radar-now.txt` and bumping `dataUpdateCount` within the same minute updates the header's rain-now icon immediately.

### Existing Tests Updated
- `shared/src/test/kotlin/com/weatherwidget/shared/observations/RadarWatchTest.kt`: update the two tests that asserted an already-stored 7-minute-old green frame overrode a successful live dry read (now test timeout fallback for `fromFrame=true` and verify clear-skies live dry read stops `RadarWatch` immediately without needing the `clock += RADAR_MAX_AGE_MS` workaround).

### Runtime & Gate Verification
- `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`
- Live runtime check on connected Fold 4 + desktop: tap Refresh while forecast-throttled and verify `RADAR_NOW` / `RADAR_USER_REFRESH` logs, `radar_now.xml` / `radar-now.txt`, and identical rain-now drop counts on both platforms.
