# Stale Midnight-Rollover Forecast Retry & Desktop Viewing Refresh on Interaction/Wake

## User Prompts

1. `Desktop: wapi missing data for saturday`
2. `When was last fetch of forecast?  Has it tried to refresh lately?  It should have tried.`
3. `yes`
4. `go`

## Verified Evidence & Root Cause

Evidence from `~/.local/share/weather-widget/weather.db` and `~/.local/state/weather-widget/autostart-20261230-200835.log` on **Thu 2026-12-31 03:55 PST** (site Mountain View `37.417,-122.089`, displayed source `WEATHER_API`):

1. **Stale midnight-rollover forecast response (WeatherAPI at `00:00:12` PST):**
   - At `2026-12-31 00:00:12.958` PST (12 s past local midnight), toggling `OPEN_METEO → WEATHER_API` ran a LONG forecast fetch (`FORECAST_FETCH source=WEATHER_API ok=true ms=173`, `REFRESH source=WEATHER_API hourly=72 daily=3`).
   - WeatherAPI's free plan returns 3 forecast days. Because the call landed 12 s after local midnight, WeatherAPI's server/edge had not rolled over yet and returned **yesterday's 3-day window**: `2026-12-30`, `2026-12-31`, `2027-01-01` (confirmed in `hourly_forecasts`: 24 rows per day for Dec 30, Dec 31, and Jan 1 all with `fetchedAt = 00:00:12`, plus `HOURLY_HISTORY_BACKFILL offered=24 stored=24` for Dec 30).
   - `ForecastPersistRun.persistDaily` filters `!date.isBefore(today)` (`2026-12-31`), so `2026-12-30` was dropped and only **2 rows** were written to `forecasts`: `2026-12-31` and `2027-01-01` — **zero rows for Saturday `2027-01-02` (`today + 2`)**.
   - Historical DB fetches on `12-15 00:00:56`, `12-29 00:00:54`, and `12-30 00:04:09` all returned all 3 days (`today..today+2`), confirming WeatherAPI rolls over within ~1 min of midnight.
   - `DailyColumnSource.chooseRow` intentionally forbids `GENERIC_GAP` climate normals on `today..today+2` (`CLIMATE_NORMAL_AFTER_DAYS = 2`), so Saturday renders completely blank while Sunday+ fall back to climate normals.
   - Because the fetch succeeded with HTTP 200, both horizon marking (`FORECAST_LONG_FETCH`) and `REFRESH` recorded a fresh fetch at `00:00:13`, putting the background forecast cadence to sleep for 10 hours (`FETCH_PLAN parts=none horizons=WEATHER_API:none(every=10h/3h)`, `FORECAST_LOOP_SLEEP sleepMin=362`).

2. **Desktop missed `ViewingForecastRefresh` (1 h on charger) after wake and popup interactions:**
   - The popup remained open across suspend (`00:01` → `03:54:33`).
   - On resume (`WAKE_EVENT reason=resume:logind` at `03:54:33`, `WAKE_EVENT reason=network:restored` at `03:54:38`), `LAUNCH_REFRESH_CHECK` saw `lastForecastFetch = 00:00:13` (~3h 54m old < 10h cadence) and ran `action=OBSERVATIONS` only.
   - At `03:54:47` the user interacted directly with the popup (`dateOffset: 0 -> -1`) and at `03:55:27` dismissed the rain-start banner (`RAIN_START_WATCH banner_dismissed`).
   - In `DesktopUiApplication.kt`, `checkViewedSource` (`ViewingForecastRefresh` + `ViewingActualsRefresh`) only ran on `LaunchedEffect(showRequestId, popupVisible)` (`popup_open`) and opening Comparison/Observations — **not** on popup interactions (navigation/zoom/view-mode/day-click/banner-dismiss), window focus gained, or post-resume catch-up while the popup remained visible. On Android, every widget `USER_INTERACTION` render triggers `ViewingForecastRefresher.onRender`.

## Design

Keep all rules, coverage checks, retry logic, and interaction predicates in `:shared`; keep `:app` and `:desktop` as thin adapters.

### Part 1: Incomplete-Horizon / Midnight-Rollover Detection & `SourceRetry` (`:shared`, Android + Desktop)

1. **New `:shared` rule `ForecastHorizonCoverage` (`shared/src/main/kotlin/com/weatherwidget/data/remote/ForecastHorizonCoverage.kt`):**
   - `data class Shortfall(val minDate: LocalDate, val maxDate: LocalDate, val expectedMaxDate: LocalDate, val reason: String)`
   - `fun shortfall(sourceId: String, daily: List<DailyForecast>, parts: ForecastParts, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Shortfall?`
   - Applies only when `parts.daily && daily.isNotEmpty()`.
   - Parses valid `LocalDate`s from `daily`. Computes `today = PredictionDate.of(nowMs, zone)` and `expectedMaxDate = today.plusDays(DailyColumnSource.CLIMATE_NORMAL_AFTER_DAYS)` (`today + 2`, the exact non-climate-normal boundary across all 7 providers).
   - If `maxDate.isBefore(expectedMaxDate)`, returns `Shortfall(minDate, maxDate, expectedMaxDate, reason = if (minDate.isBefore(today)) "midnight_rollover" else "short_horizon")`; otherwise `null`.
   - `const val LOG_TAG = "FORECAST_INCOMPLETE_HORIZON"` and `fun logMessage(sourceId: String, shortfall: Shortfall): String`.
   - None of the 7 real providers legitimately stops before `today + 2` on a daily fetch (`WEATHER_API` ≥ 3d, `OPEN_WEATHER_MAP` ≥ 4–5d, `TOMORROW_IO` ≥ 5–6d, `NWS` ≥ 7d, `GOOGLE_WEATHER` ≥ 10d, `SILURIAN` ≥ 14d, `OPEN_METEO` ≥ 16d).

2. **Extend `:shared` `SourceRetry` (`shared/src/main/kotlin/com/weatherwidget/shared/util/SourceRetry.kt`):**
   - Add `const val INCOMPLETE_HORIZON_CODE = "INCOMPLETE_HORIZON"` to `SourceRetry` and include it in `TRANSIENT_CODES`.
   - Add `suspend fun onIncompleteHorizon(host: Host, sourceId: String, previousPending: Pending?, trigger: String, nowMs: Long): Long?`:
     - Uses the same `mayRun`, `STREAK_GAP_MS`, `MAX_RETRIES`, `DELAYS_MS` (20 s → 1 m → 2 m → 5 m → 10 m → 30 m → 60 m), and `SOURCE_RETRY` logging as `onFailure`, but accepts `previousPending` captured **before** the current fetch recorded success so a repeated incomplete-horizon reply advances the attempt counter (`1/7 → 2/7 → … → cap`) instead of resetting to 20 s forever.
     - Today and tomorrow are persisted normally and `CURRENT_TEMP_STATUS` / `FORECAST_FETCH` remain `ok=true` — **no red error banner/pill** is shown.

3. **Fix same-millisecond retry clearing in `:shared` desktop SQLite (`DesktopWeatherDao.kt` & `DesktopSourceRetryState.kt`):**
   - Currently `DesktopSourceRetryState.pending` clears a retry whenever `lastSuccess >= loggedAt` (timestamp-only). Because `REFRESH` is written right before `SOURCE_RETRY_ARMED` on an incomplete-horizon fetch, both rows can share the same millisecond `timestamp`.
   - Update `DesktopWeatherDao` to return `(id, timestamp, message)` for `getLatestSourceRetry` and compare `(timestamp, id)` against the latest `REFRESH` row (`hasSuccessfulFetchAfter(source, timestamp, rowId)`), so a retry armed immediately after `REFRESH` stays active until a *later* `REFRESH` row is written.

4. **Wire into both platforms' single forecast-fetch funnels:**
   - **Desktop (`DesktopWeatherRepository.kt` + `DaemonRuntime.kt`):**
     - Add `val horizonShortfall: ForecastHorizonCoverage.Shortfall? = null` to `DesktopWeatherRepository.RefreshOutcome`, computed from `ForecastHorizonCoverage.shortfall(weatherSource, result.daily, fetchParts, now)`.
     - In `DaemonRuntime.runForecastSync`: capture `priorRetry = sourceRetryState.pending(request.sourceId)` before running the fetch; if `outcome.horizonShortfall != null`, log `FORECAST_INCOMPLETE_HORIZON` (WARN) and call `SourceRetry.onIncompleteHorizon(retryHost(wake = request.reason != "forecast_loop" && request.reason != SourceRetry.REASON), request.sourceId, priorRetry, trigger = request.reason, nowMs = now)`.
     - In `DaemonRuntime.runDueSourceRetries`: only call `SourceRetry.logRecovered` when `outcome.horizonShortfall == null`.
   - **Android (`ForecastFetchCoordinator.kt`):**
     - In `fetchSingleSource` / `safeFetch` flow: capture `priorRetry = widgetStateManager.getSourceRetry(source)` before `recordSourceFetchSuccess(source)` clears it; after persisting, check `ForecastHorizonCoverage.shortfall(source.id, result.daily, parts, clock())`.
     - When non-null, log `FORECAST_INCOMPLETE_HORIZON` (WARN) and call `SourceRetry.onIncompleteHorizon(AndroidSourceRetryHost(context, widgetStateManager, appLogDao), source.id, priorRetry, trigger = tag, nowMs = clock())`.
     - `FullSyncPipeline` already checks `widgetStateManager.getSourceRetry(...) == null` before logging `SOURCE_RETRY recovered`, so repeated incomplete replies won't falsely log recovery.

### Part 2: Desktop `ViewingForecastRefresh` & `ViewingActualsRefresh` on Popup Interactions, Focus, and Wake-While-Visible

1. **Shared popup-interaction classifier in `:desktop` (or `:shared` `InteractiveWeatherState`):**
   - Add a pure, tested helper `DesktopViewingTriggers` (`desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopViewingTriggers.kt`):
     - `fun isViewingInteractionConfigChange(prev: DesktopConfig?, next: DesktopConfig, saveSource: String): Boolean`:
       - Returns `true` when `saveSource == "popup"` and `prev != null` and the user changed navigation/view state (`dateOffset`, `hourlyOffset`, `dailyExtraHistory`, `zoomFactor`, `viewMode`) **without** changing `displaySource` or `(lat, lon)` (source switches already run `SourceToggleRefreshPolicy`, and location changes run `LocationChangeRefreshPolicy`; window geometry drags `windowX/Y/Width/Height` are ignored).
     - `WakeViewingGate` (pure state machine, unit-tested): tracks when a suspend/resume wake arrived while `popupVisible == true`, so the UI defers `checkViewedSource("popup_wake", ...)` until the daemon's post-wake catch-up completes (first `socket:data` / data update after wake, or a fallback settle delay `POST_WAKE_FALLBACK_MS = 10_000L`) — avoiding firing into offline Wi-Fi at `resume:logind` before `network:restored` and burning the 15-minute `FORECAST_RETRY_COOLDOWN_MS`.
2. **Wire triggers in `DesktopUiApplication.kt` & `DesktopWindowHosts.kt`:**
   - Guard `checkViewedSource` with a lightweight `AtomicBoolean` (`viewingCheckInFlight`) and run DB freshness checks off the UI thread (`withContext(Dispatchers.IO)`), so rapid scroll/pan ticks never pile up queries or block Compose frames.
   - Trigger `checkViewedSource` on:
     - `popup_open` (existing: `LaunchedEffect(showRequestId, popupVisible)`),
     - `popup_interaction`:
       - `saveConfigAndNotify` when `isViewingInteractionConfigChange(prev, effective, source)` is `true`,
       - daily column tap (`onDayClickAudit`),
       - dismissing the rain-start alert banner (`onDismissRainStartBanner`),
     - `popup_focus`: AWT `WindowFocusListener.windowGainedFocus` on `PopupWindowHost` (only after initial open, respecting `ViewingRefreshPolicy` 1h/2h/4h limits + 15m cooldown),
     - `popup_wake`: via `WakeViewingGate` when `socket:wake` or `isSuspendJump` fires while `popupVisible == true`, released on post-wake daemon data update (or 10 s settle fallback).
   - Keep `SourceToggleRefreshPolicy` untouched for source switches (no double-fetch, no viewing banner on toggle).

### Part 3: Living Documentation

- Update [arch/forecast-and-observation-cadence.md](file:///home/dcar/projects/weather-widget/arch/forecast-and-observation-cadence.md) to document:
  - Incomplete-horizon / midnight-rollover detection (`ForecastHorizonCoverage`, `FORECAST_INCOMPLETE_HORIZON`) feeding `SourceRetry` (`INCOMPLETE_HORIZON`) on both platforms without surfacing an error banner.
  - Desktop's `ViewingForecastRefresh` / `ViewingActualsRefresh` triggers covering popup interactions, focus gain, and post-resume settle while visible (matching Android's widget-tap parity).
- Check [arch/operations.md](file:///home/dcar/projects/weather-widget/arch/operations.md) via `rg` for any duplicated viewing-refresh or retry descriptions and link to the canonical doc rather than duplicating.

## Verification

### New Integration Tests
1. `DesktopIncompleteHorizonRetryIntegrationTest` (`:desktop`, real SQLite `DesktopWeatherDatabase` + `DesktopWeatherRepository` + `DesktopSourceRetryState`):
   - Simulates WeatherAPI returning `[2026-12-30, 2026-12-31, 2027-01-01]` at `2026-12-31 00:00:12`; verifies `forecasts` persists Dec 31 & Jan 1, `FORECAST_INCOMPLETE_HORIZON` is logged, `DesktopSourceRetryState.pending("WEATHER_API")` remains active even when `REFRESH` and `SOURCE_RETRY_ARMED` share the same millisecond timestamp, a second stale retry advances `attempt` `1 → 2` (not looping at 1), and a subsequent rolled-over reply `[2026-12-31, 2027-01-01, 2027-01-02]` stores Saturday and clears the pending retry.
2. `AndroidIncompleteHorizonRetryRoboTest` (`:app`, Robolectric + real Room `WeatherDatabase` + `ForecastFetchCoordinator` + `WidgetStateManager`):
   - Verifies the Android path stores Dec 31 & Jan 1, logs `FORECAST_INCOMPLETE_HORIZON`, keeps `CURRENT_TEMP_STATUS` / `recordSourceFetchSuccess` free of failure error state, arms `SourceRetry` (attempt 1 → attempt 2 on repeated stale reply), and clears retry once `2027-01-02` arrives.

### New Unit / UI Tests
1. `ForecastHorizonCoverageTest` (`:shared`):
   - Covers `WEATHER_API` stale midnight rollover (`[yesterday, today, tomorrow]` → `Shortfall(reason="midnight_rollover")`), valid 3-day reply (`[today..today+2]` → `null`), short horizon starting today (`[today, tomorrow]` → `Shortfall(reason="short_horizon")`), `Open-Meteo` with `past_days=7` reaching `today+14` (`null`), `ForecastParts.HOURLY` (`null`), and empty daily list (`null`).
2. `SourceRetryTest` additions (`:shared`):
   - `onIncompleteHorizon` advances streak from `previousPending` (`1 → 2 → … → cap`), respects `battery_screen_off`, and recognizes `INCOMPLETE_HORIZON_CODE` as transient.
3. `DesktopViewingTriggersTest` (`:desktop`):
   - `isViewingInteractionConfigChange` returns `true` for `dateOffset`, `hourlyOffset`, `dailyExtraHistory`, `zoomFactor`, `viewMode`, and `false` for source switches, location changes, window drags/resizes, and non-popup saves.
   - `WakeViewingGate` defers on wake while visible, fires once on post-wake data update (not twice if fallback also expires), ignores wake when popup is hidden, and fires on fallback when no data update arrives.

### Existing Tests Updated
- Update `SourceRetryHostContract` / `DesktopSourceRetryHostContractTest` if needed to verify same-millisecond `(timestamp, id)` ordering between `REFRESH` and `SOURCE_RETRY_ARMED`.
- Verify `DesktopForecastFetchGuardTest` and all existing `ForecastFetchCoordinator*` / `ViewingForecast*` tests pass without regression.

### Runtime Verification & End-of-Task Gate
1. Run full cross-platform gate and deploy desktop:
   `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`
2. Verify live on desktop:
   - Check `~/.local/share/weather-widget/weather.db` and `~/.local/state/weather-widget/autostart-*.log` to confirm `WEATHER_API` now has `2027-01-02` (Saturday) populated and `DAILY_PRIOR_BARS` / daily view no longer shows Saturday blank.
   - Verify desktop popup interaction logs `VIEWING_FORECAST` when stale (> 1 h on charger) and respects the 15-min cooldown.
