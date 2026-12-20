# Shared hourly observation gap backfill and full recent-batch retention

## User Prompts

1. desktop: Why does desktop drop actual temp to 42.4 near 2 am? Fold-7 doesn't.
2. The dip at 2am disappeared on desktop
3. fix it
4. Please maximize shared code. No reason for differences between desktop and android

## Evidence (`weather.db`, `autostart-20261219-132923.log`, Fold-7 DB)

On `2026-12-20`, desktop slept 5.2 h (`~22:12` → `03:25:37`, `heartbeat gap=18803s`) while `OPEN_METEO`'s forecast was `6.0 h` old (< its `8 h` staleness cutoff):

| Time | Platform | Event |
|---|---|---|
| `03:03:36–03:03:46` | Fold-7 | `OBS_HOURLY_BACKFILL` (`NwsGapFillRun.recent`, `reason=latest_gap_min=97`, 57 rows across 5 stations) populated `KNUQ` (`00:15..01:55`, `44.6°F`) and `KSJC` (`00:00..01:53`, `44.6–48.2°F`). |
| `03:25:43` | Desktop | `LAUNCH_REFRESH_CHECK reason=network:restored action=OBSERVATIONS` ran `NwsStationBundles.fetch(..., recentOnly = true)` with `RECENT_WINDOW_MINUTES = 90` (`01:55:43..03:25:43`). That cutoff missed `KNUQ`'s `01:55:00` reading by **43 s** and `KSJC`'s `01:53:00` reading by **2 m 43 s**, leaving `KNUQ` (`02:15..03:15`) and `KSJC` (`02:10..03:05`) with a > 4 h hole before `02:05` (exceeding `ActualTemperatureSeriesBuilder`'s 3 h interpolation/extrapolation cap). |
| `03:25:44` | Desktop | At `02:05`, both official stations dropped out (`null`), leaving only discounted stations `AW020` (`PERSONAL`, 2.21 km, `42.01°F`) and `LOAC1` (`RAWS`, 8.31 km, `47.92°F`). Their `0.05` PWS weight cancelled out (`93.4% AW020`, `6.6% LOAC1`), producing **`42.3987°F` (`42.4°F`)** (`ACTUAL_LOW: 42.4 @ 02:05`; `DAILY_HISTORY_BLEND computed_lo=42.398724`). |
| `03:28:33` | Desktop | After user source toggles triggered `POST_SYNC_ACTUALS_RUN`, `NwsGapFillRun.dailyForSources` backfilled `AW020` (339 rows) first — `computed_lo` stayed `42.36558°F` (`42.4°F`) because `KNUQ` was still missing `01:55`. |
| `03:28:34` | Desktop | `NwsGapFillRun.dailyForSources` backfilled `KNUQ` (164 rows, adding `00:15..01:55` at `44.6°F`) — `KNUQ` immediately regained ~86% weight at `02:05` and `computed_lo` jumped **`42.36558°F → 44.295288°F` (`44.3°F`)**, matching Fold-7. |

## Root Causes

1. **Free CDN-cached `limit=20` rows are discarded past 90 min (`:shared` `NwsStationBundles.preFetchedRecentWindow`)**:
   On every `recentOnly=true` cycle (both platforms), `NwsApi.getRecentObservationsResult` already fetches 20 rows per station in one CDN-cached HTTP call (~6.5 h of `KNUQ`, ~3.3 h of `AW020`, ~1.7 h of `KSJC`, ~20 h of `KPAO`/`LOAC1`). `preFetchedRecentWindow` checked `coversWindowSince(startMs)` and then filtered to `ts in startMs..maxMs`, throwing away `KNUQ`'s `01:55`, `01:35`, `00:55`, `00:35`, `00:15` rows that were already in memory.
2. **Hourly observation gap detection & backfill (`HourlyObservationBackfill` + `HourlyBackfillGate` + `NwsGapFillRun.recent`) exists only in `:app` (Android), not in `:shared` / `:desktop`**:
   - When `0833c8076` unified `ForecastSyncOrder`, desktop's post-wake NWS gap fill moved into `TargetedForecastSyncRun`'s `postSyncTail`, which only runs after `FULL_FORECAST` syncs. When desktop wakes into `LaunchRefreshAction.OBSERVATIONS` (forecast still fresh), `obs_loop`, or `LaunchRefreshAction.NONE`, desktop never checks for observation gaps and never runs `NwsGapFillRun.recent(...)`.
   - Meanwhile, Android's `evaluateHourlyBackfillNeed` (`app/.../HourlyObservationBackfill.kt`) and `HourlyBackfillGate` (`app/.../HourlyBackfillGate.kt`) are pure JVM logic sitting in `:app` instead of `:shared`.
3. **Official-station gap blind spot in `evaluateHourlyBackfillNeed` (both platforms)**:
   `evaluateHourlyBackfillNeed` checked `max_gap_min > 75` and `day_start_uncovered` over *all* NWS stations combined. When personal/RAWS stations (`AW020`, `LOAC1` via Synoptic's 12 h fallback) have dense readings while official stations (`KNUQ`, `KSJC`) have a > 75 min gap or uncovered start of today, the combined series looks gap-free while the 95%-discounted PWS takes ~93% weight (the same blind spot `PastDayCoverage.dayHasOfficialGap` fixed for `NwsGapFillRun.daily`).

## Proposed Fix (Maximize `:shared`, Zero Platform Drift)

### 1. Retain all valid rows from the already-fetched `limit=20` batch (`:shared`)

- In `shared/src/main/kotlin/com/weatherwidget/shared/observations/NwsStationBundles.kt` (`preFetchedRecentWindow`):
  - When `batch` is `FetchOutcome.Success` and `batch.value.coversWindowSince(startMs)` is true, retain all valid observations with `ts <= maxMs` (instead of dropping rows `< startMs`).
  - Stale stations still trigger `ObservationFallbackPolicy.shouldUseWebFallback` unchanged (staleness checks `maxOfOrNull { it.timestamp }`), while merging fresh web rows alongside the station's older API rows.
  - Zero extra HTTP requests on either platform; heals 2–6+ h sleep/Doze gaps on the first fast wake fetch.

### 2. Consolidate hourly observation gap detection, gating, and windowing into `:shared`

- Move `HourlyBackfillGate` from `app/.../HourlyBackfillGate.kt` to `shared/src/main/kotlin/com/weatherwidget/shared/observations/HourlyBackfillGate.kt` (adding canonical `COOLDOWN_MS = 30 * 60 * 1000L`).
- Extract all pure gap-detection, location-anchor, key, and planning logic from `app/.../HourlyObservationBackfill.kt` into `shared/src/main/kotlin/com/weatherwidget/shared/observations/HourlyObservationBackfillPolicy.kt` operating on `ObservationReading`:
  - `HourlyBackfillDecision(shouldRequest, reason, gapAgeMin = null)`
  - `BackfillLocation` (`Anchored`, `Unanchored`), `resolveBackfillLocation`, `backfillSiteMismatchReason`
  - `backfillActualsSource`, `hourlyBackfillSourceKey`, `observationBackfillSiteKey`
  - `evaluateNeed(displaySource, graphStart, graphEnd, observations, now, zone)`:
    - Scopes `sourceObservations` to `timestamp in graphStartMs..sourceWindowEndMs` (so callers passing a wider multi-day snapshot, like desktop's 6-day cache, only judge the requested 72 h repair window).
    - Preserves all existing rules (`weatherapi_history_sparse`, `no_nws_observations`, `singleton_stations`, `latest_gap_min > 45`, `max_gap_min > 75`, `day_start_uncovered`, `metar_cloud_sparse`, `cloud_series_break_min`).
    - Adds official-station coverage checks (when `officialObservations.isNotEmpty()`, reusing `MAX_OFFICIAL_GAP_MS = 75 min` and `TodayActualsCoverage`):
      - `official_latest_gap_min > 75`
      - `official_gap_min > 75` (interior gap among official stations)
      - `official_day_start_uncovered` (official stations missed start of today while personal/RAWS reported)
    - Populates `gapAgeMin` (minutes from the start of the detected gap to `sourceWindowEndMs`) for `latest_gap_min`, `max_gap_min`, `official_latest_gap_min`, `official_gap_min`, `day_start_uncovered`, and `official_day_start_uncovered` so `HourlyBackfillWindow.lookbackHours(decision)` pulls the minimal window covering the gap + 2 h margin (e.g. `8 h` after a 5 h sleep) instead of always 72 h.
  - `plan(...)`: runs location anchor → actuals provider → site mismatch → `evaluateNeed` → `HourlyBackfillGate.decide` → `HourlyBackfillWindow.lookbackHours`, returning a single sealed `Plan` (`Skip` / `Request`) shared by both platforms.
- Update `shared/src/main/kotlin/com/weatherwidget/shared/observations/HourlyBackfillWindow.kt` with `lookbackHours(decision: HourlyBackfillDecision, defaultHours)` and extend `GAP_MIN_REGEX` for `official_latest_gap_min` / `official_gap_min` while keeping existing `lookbackHours(reason)` behavior backward-compatible.
- Shrink Android's `app/src/main/java/com/weatherwidget/widget/handlers/HourlyObservationBackfill.kt` into a thin shell (`ObservationEntity.toReading()`, `WidgetStateManager`, `WidgetWorkScheduler`, `appLogDao`) delegating 100% of policy/gate/window decisions to `:shared`.

### 3. Wire desktop to the same shared gap detector + `NwsGapFillRun.recent` + retry schedule (`:desktop`)

- Add `DesktopWeatherRepository.backfillRecentNwsObservations(lookbackHours, now)` delegating directly to `NwsGapFillRun.recent(nwsGapFillHost(now), latitude, longitude, lookbackHours, now, ZoneId.systemDefault())` (1-for-1 mirror of Android's `NwsObservationBackfiller.backfillRecentNwsObservations`).
- Add a thin `DesktopHourlyBackfillCoordinator` (using `:shared` `HourlyObservationBackfillPolicy.plan`, `HourlyBackfillGate`, `NwsGapFillRun.recent`, and `ObservationBackfillRetryPolicy`):
  - Single-flight per quantized site, tracking `requestedAtMs`, `attemptedAtMs`, and active job state.
  - Also stamps `attemptedAtMs` when `NwsGapFillRun.dailyForSources` runs (via `postSyncTail` or Settings refresh) and treats an active/pending `postSyncTail` as `isPending = true` so the two never duplicate NWS fetches.
  - Runs asynchronously **after** fast actual-temperature publish (never delaying wake publish!) in `DaemonRuntime`:
    - `LaunchRefreshAction.OBSERVATIONS` and `LaunchRefreshAction.NONE` (wake, `network:restored`, startup, source change)
    - Presence/catch-up observation refreshes and `obs_loop` ticks
  - Evaluates the snapshot's already-loaded `raw.rawObservations` over `[now - 72h, now]` (zero extra DB query when healthy; skips logging `coverage_ok` to `app_logs` on routine ticks to avoid noise, while logging `OBS_HOURLY_BACKFILL_REQ` / `_START` / `_STATION` / `_DONE` / `_RETRY` identically to Android).
  - Reloads cached state, republishes panel/status, and calls `notifyDataUpdated()` when `rowsFetched > 0` while `stillDisplayed()`.
  - Retries `unreachable == true` on `:shared` `ObservationBackfillRetryPolicy.RETRY_DELAYS_MS` (`10 s → 1 m → 4 m`), stopping if the site changes.

### 4. Living documentation updates

- Update `arch/forecast-and-observation-cadence.md` (recent-batch retention, shared `HourlyObservationBackfillPolicy` + `HourlyBackfillGate`, desktop post-publish gap repair matching Android).
- Update `arch/ARCHITECTURE.md` if shared observation runners/policies table references `HourlyObservationBackfill`.

## Verification Plan

### New Integration Tests
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopHourlyBackfillIntegrationTest.kt`: real SQLite `DesktopWeatherDao` + `DesktopWeatherRepository` + `DesktopHourlyBackfillCoordinator` + `NwsGapFillRun.recent` reproducing the Dec 20 scenario (5.2 h sleep gap where `AW020` is at `02:05` `42.0°F` and `KNUQ` starts at `02:15` `44.6°F`): verifies gap detection triggers `NwsGapFillRun.recent` with gap-sized lookback, heals `KNUQ` (`00:15..01:55`), raises `daily_history` low from `42.4°F` to `44.3°F`, respects the 30-min cooldown on the next tick, and retries unreachable failures on `ObservationBackfillRetryPolicy`.
- `shared/src/test/kotlin/com/weatherwidget/shared/observations/NwsStationBundlesRecentBatchIntegrationTest.kt`: add case verifying a `recentOnly=true` `limit=20` fetch retains older-than-90m rows (e.g. `120m` ago) from the already-fetched batch with 0 extra HTTP requests while still falling back to web when the station's newest reading is stale.

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/observations/HourlyObservationBackfillPolicyTest.kt`: pure JVM tests for `evaluateNeed` and `plan`:
  - `official_gap_min`, `official_latest_gap_min`, and `official_day_start_uncovered` fire when personal/RAWS stations are dense but official stations have a > 75 min hole or uncovered day start;
  - Personal-only sites (zero official stations) do NOT fire official-gap triggers;
  - Wider multi-day observation lists (e.g. desktop's 6-day cache) ignore gaps older than `graphStart`;
  - Gap-age-sized `lookbackHours` returns ~8 h for a 5 h overnight sleep instead of 72 h.
- `shared/src/test/kotlin/com/weatherwidget/shared/observations/HourlyBackfillGateTest.kt` (moved from `:app` to `:shared` so the shared gate is tested in `:shared`).

### Existing Tests Updated
- `shared/src/test/kotlin/com/weatherwidget/shared/observations/NwsStationBundlesRecentBatchIntegrationTest.kt`: update assertion on `KNUQ`/`LOAC1` `historical` sizes to reflect keeping all valid rows from the `limit=20` batch.
- `app/src/test/java/com/weatherwidget/widget/handlers/HourlyObservationBackfillLocationTest.kt`, `HourlyObservationBackfillBorrowerTest.kt`, `HourlyObservationBackfillCloudGapTest.kt`, `HourlyObservationBackfillCooldownTest.kt`, `BorrowedActualsBackfillDecisionTest.kt`: keep passing against the thin Android wrapper delegating to `:shared`.

### Runtime Verification & End-of-Task Gate
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live desktop logs (`~/.local/state/weather-widget/autostart-*.log` and `weather.db` `app_logs`) and Android emulator/device logs to confirm no regressions and healthy wake/gap behavior.
