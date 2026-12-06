# Unified Battery-Aware Viewing Actuals Refresh (Android & Desktop)

## User Prompts

1. What is the update schedule for actual temperature when screen on, and on battery?
2. Does it behave differently than above if interacting with the widget?
3. What do you think about updating actual temp once an hour if battery is above 35%, only viewed source?
4. What do you think about updating actual temp once an hour if battery is above 35%, only viewed source, if interacting with widget?
5. Battery based updates for android and desktop should work the same.  Please unify.  Proceed.

## Problem & Evidence

Background current-temperature / observation loops already share one battery-aware rule in `:shared` (`CurrentTempCadence.kt`), but **interaction-triggered** actuals updates currently diverge between Android and desktop and leave a gap on mid-range battery:

1. **Android gap at 36–69% battery:**
   - Below 70% battery, the 20-minute screen-on loop stops (`CurrentTempCadence`), and at ≤ 65% the 45-minute opportunistic JobScheduler band stops too.
   - Tapping the widget does not refresh actual temperature unless the *forecast* is > 4 hours old (`RefreshScheduler.refreshIfStale`), which also omitted `targetSourceId` (fetching all visible sources on battery) and bypassed even ≤ 35% battery.
   - `CloudCoverViewHandler.maybeRefreshWhileViewing` had a Cloud-only 15-minute `ViewingRefreshPolicy.decide` check (`userInteraction = false`), which beat the 20-minute battery cadence at ≥ 70% and was policy-blocked below 70%.
2. **Desktop ignores battery on interaction & return:**
   - `DaemonRuntime.kickObservationCatchUp("genmon:click")` and `kickObservationCatchUp("presence:return")` used `DesktopFetchStrategy.shouldCatchUpObservations` with a hardcoded 10-minute threshold and no battery check at all (fetching even at ≤ 35% battery).
   - `determineLaunchRefreshAction` and `locationChangeLaunchAction` also checked `FRESHNESS_THRESHOLD_MS` (10 minutes) regardless of battery level.
   - `DesktopUiApplication.checkViewedSource` checked `ViewingForecastRefresh` on `popup_open`, `history_open`, and `observations_open`, but did not run a unified viewing actuals check.

## Unified Design

### Shared Policy (`:shared`)

1. **`ViewingRefreshPolicy.actualsStaleWhileViewingMs(isCharging, batteryLevel)`** — single source of truth for interaction-triggered actuals freshness across Android and desktop:

   | Power | Viewing / interaction staleness threshold | Scope |
   |---|---|---|
   | Charging (plugged in) | **10 minutes** (`CurrentTempCadence.CHARGING_SCREEN_ON_MINUTES`) | Viewed source only |
   | Battery ≥ 70% | **20 minutes** (`CurrentTempCadence.BATTERY_SCREEN_ON_MINUTES`) | Viewed source only |
   | Battery 36–69% (`> 35%`) | **60 minutes** (`ACTUALS_LOW_BATTERY_STALE_MS`) | Viewed source only |
   | Battery ≤ 35% | **None** (`null`) | — |

   Constants:
   - `ACTUALS_LOW_BATTERY_MIN_PERCENT = 35` (strictly above 35%, i.e., 36–69%)
   - `ACTUALS_LOW_BATTERY_STALE_MS = 60 * 60 * 1000L`
   - `ACTUALS_RETRY_COOLDOWN_MS = 15 * 60 * 1000L` (matching `FORECAST_RETRY_COOLDOWN_MS` so failing providers are not retried on every tap)

2. **`ViewingActualsRefresh`** (`shared/src/main/kotlin/com/weatherwidget/shared/util/ViewingActualsRefresh.kt`):
   - Sibling of `ViewingForecastRefresh` with `LOG_TAG = "VIEWING_ACTUALS"` and a platform `Host` interface (`isCharging`, `batteryLevel`, `viewedSourceIds()`, `lastFetchMs(sourceId)`, `lastRequestMs(sourceId)`, `markRequested(sourceId, atMs)`, `fetch(sourceId)`, `log(tag, message)`).
   - Resolves the threshold from `ViewingRefreshPolicy.actualsStaleWhileViewingMs(host.isCharging, host.batteryLevel)`. When `null` (≤ 35% battery), returns `emptyList()`.
   - Otherwise filters `viewedSourceIds()` by `(last == null || nowMs - last >= limitMs)` and `(requested == null || nowMs - requested >= ACTUALS_RETRY_COOLDOWN_MS)`, marks requested before calling `fetch(id)`, and logs one `VIEWING_ACTUALS` line per requested source.

3. **Per-feed, per-site observation fetch stamps (`CurrentConditionsRun` + platform stores):**
   - Add `Host.recordFeedFetch(feed: WeatherSource, latitude: Double, longitude: Double, atMs: Long) = Unit` to `CurrentConditionsRun.Host` and call it in `fetchFeeds` when a feed produces a reading.
   - **Android (`FetchMetadata`):** Add `getLastCurrentTempFeedSuccessTime(context, feedId, lat, lon)` / `setLastCurrentTempFeedSuccessTime(context, feedId, lat, lon, time)`. Stamped by `AndroidCurrentConditionsHost.recordFeedFetch` and `MetarObservationRefresher.refreshIfDue` (when `result.fetched > 0`).
   - **Desktop (`DesktopWeatherDao`):** Add `OBSERVATION_FETCH_MARKER_TAG = "OBS_FEED_FETCH"`, `observationFetchMarkerPrefix`, `recordObservationFeedFetch`, and `getLastObservationFeedFetch`. Stamped by `DesktopCurrentConditionsHost.recordFeedFetch` and `DesktopWeatherRepository.refreshObservations` for `STATION_NETWORK_FEEDS` (`METAR`).
   - Both platform `ViewingActualsRefresh.Host` implementations resolve `sourceId` to its actuals feed at `(lat, lon)` via `ActualsFeedPolicy.feedFor(...)`, so switching between sources sharing a feed (e.g., NWS and Google borrowing NWS) shares freshness without redundant fetches, while switching to a source with a different feed (e.g., Tomorrow.io) refreshes that feed if stale.

### Android Wiring (`:app`)

1. **`ViewingActualsRefresher.kt`** (new):
   - Thin Android host over `WidgetStateManager`, `FetchMetadata`, `BatterySnapshotProvider`, and `AppLogDao`.
   - `onRender(context, appWidgetId, origin)` runs only on `Origin.USER_INTERACTION` (called alongside `ViewingForecastRefresher.onRender` in `DailyInteractionRenderer` and `GraphInteractionRenderer`, covering Daily, Temperature, Cloud, and Rain views).
   - `onScreenOpen(context, source, lat, lon, trigger)` called alongside `ViewingForecastRefresher.onScreenOpen` in `ForecastComparisonActivity` and `CurrentObservationsActivity`.
   - Enqueues `CurrentTempUpdateScheduler.enqueueImmediateUpdate(context, reason = "viewing_actuals:$trigger", opportunistic = false, force = true, targetSourceId = sourceId, userInteraction = true)` — silent, targets only the viewed source, passes `CurrentTempFetchPolicy.shouldFetchNow` at 36–69% battery without starting a background loop (`PostRunLoopAction.NO_RESCHEDULE`).
2. **`WeatherWidgetWorker.kt` & `MetarObservationRefresher.kt`:**
   - Return `StationNetworkRefreshRun.Result` from `MetarObservationRefresher.refreshIfDue` and count `metarResult.fetched > 0` in `CurrentFetchOutcome` so a METAR-only viewing actuals fetch repaints the widget instead of skipping repaint when `CurrentConditionsRun` attempts 0 non-station feeds.
3. **`CloudCoverViewHandler.kt`:**
   - Pass battery/screen-aware `actualsStaleMs` (`CurrentTempCadence.loopIntervalMinutes(...)?.times(60_000L)`) into `ViewingRefreshPolicy.decide` so non-interaction Cloud renders match the shared loop cadence (10m charging, 20m ≥ 70%, none < 70%) instead of a separate 15-min Android-only rule.
4. **`RefreshScheduler.kt`:**
   - In `refreshIfStale`, pass `targetSourceId = targetSourceId` to `CurrentTempUpdateScheduler.enqueueImmediateUpdate` and gate that current-temp enqueue on `ViewingRefreshPolicy.actualsStaleWhileViewingMs(battery.isCharging, battery.batteryLevel) != null` so > 4 h stale forecast taps also respect the > 35% battery floor and target only the viewed source.

### Desktop Wiring (`:desktop`)

1. **`DesktopViewingActualsHost.kt`** (new):
   - Thin desktop host over `DesktopWeatherDao`, `PowerDetector.PowerState`, and a process request-cooldown map, reading `maxOf(dao.getLastObservationFeedFetch(feedId, lat, lon), dao.getLatestObservationFetchedAt(lat, lon, feedId))`.
2. **`DesktopFetchStrategy.kt`:**
   - Update `shouldCatchUpObservations` to take `(isCharging, batteryLevel, lastFetchMs, nowMs)` and delegate to `ViewingRefreshPolicy.actualsStaleWhileViewingMs(isCharging, batteryLevel)`.
3. **`DaemonRuntime.kt`:**
   - `genmon:click` (panel click) runs through `ViewingActualsRefresh` with `DesktopViewingActualsHost` and `PowerDetector.getPowerState()`, coalescing fetches via `launchRefreshJobs.fetchOnce(LaunchRefreshJobs.observationKey(cfg))`.
   - `presence:return` (returning from away) uses `CurrentTempCadence.screenOnCatchUp` (10m charging, 20m ≥ 70%, none < 70%) to match Android's screen-on catch-up.
   - `handleFetchRequest(FetchRequest.Kind.OBSERVATIONS)` also coalesces via `launchRefreshJobs.fetchOnce(LaunchRefreshJobs.observationKey(cfg))` so simultaneous `genmon:click` + `popup_open` never double-fetch.
   - `runLaunchRefresh` passes `observationStaleAfterMs = ViewingRefreshPolicy.actualsStaleWhileViewingMs(power.isCharging, power.batteryLevel)` to `determineLaunchRefreshAction` and `locationChangeLaunchAction`.
4. **`DesktopProcess.kt` & `DesktopLocationRefreshResult.kt`:**
   - Add `observationStaleAfterMs: Long? = FRESHNESS_THRESHOLD_MS` to `determineLaunchRefreshAction` and `locationChangeLaunchAction`; when `null` (≤ 35% battery), do not return `LaunchRefreshAction.OBSERVATIONS`.
5. **`DesktopUiApplication.kt`:**
   - In `checkViewedSource` (`popup_open`, `history_open`, `observations_open`), run `ViewingActualsRefresh.run(...)` silently via `DesktopViewingActualsHost` sending `FetchRequest.Kind.OBSERVATIONS` to the daemon.

## Verification & Testing Plan

### New Integration Tests
- **`ViewingActualsHostContract`** (`shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/ViewingActualsHostContract.kt`): shared contract test verifying both platforms agree on never-fetched reads, request cooldowns, per-feed/per-site recording, and battery tiers (charging 10m, ≥ 70% 20m, 36–69% 60m, ≤ 35% none).
- **`PrefsViewingActualsHostContractTest`** (`app/src/test/java/com/weatherwidget/widget/PrefsViewingActualsHostContractTest.kt`): Robolectric SharedPreferences + `FetchMetadata` half of `ViewingActualsHostContract`.
- **`DesktopViewingActualsHostContractTest`** (`desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopViewingActualsHostContractTest.kt`): real SQLite `DesktopWeatherDao` half of `ViewingActualsHostContract`.
- **`ViewingActualsRefresherRoboTest`** (`app/src/test/java/com/weatherwidget/widget/ViewingActualsRefresherRoboTest.kt`): Robolectric integration test verifying Android widget tap and screen-open behavior across battery levels (50% → hourly viewed-source only; 35% → none; 80% → 20m; charging → 10m; 15m retry cooldown; shared feed dedup).

### New Unit / UI Tests
- **`ViewingActualsRefreshTest`** (`shared/src/test/kotlin/com/weatherwidget/shared/util/ViewingActualsRefreshTest.kt`): pure JVM tests covering all battery boundaries (0%, 35%, 36%, 65%, 69%, 70%, 100%, charging), cooldown enforcement, multi-source isolation, and log formatting.

### Existing Tests Updated
- **`ViewingRefreshPolicyTest.kt`** (`:shared`): add coverage for `actualsStaleWhileViewingMs` across all battery/charging boundaries and `decide` with explicit `actualsStaleMs` (including `null`).
- **`DesktopFetchStrategyTest.kt`** (`:desktop`): update catch-up tests for unified battery-aware `shouldCatchUpObservations`.
- **`DesktopProcessTest.kt` / `DesktopLocationChangeRefreshTest.kt`** (`:desktop`): add cases verifying `observationStaleAfterMs = null` (≤ 35% battery) and `60 min` (36–69% battery) in `determineLaunchRefreshAction` and `locationChangeLaunchAction`.
- **`ViewingRefreshRoboTest.kt`** (`:app`): verify Cloud Cover background watchdog respects passed/device actuals cadence.
- **`RefreshSchedulerTest.kt`** (if applicable, `:app`): verify stale-forecast tap current-temp enqueue respects `targetSourceId` and > 35% battery floor.

### Runtime & Gate Verification
- Update `arch/forecast-and-observation-cadence.md` (and check `arch/` for any duplicated constants).
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live desktop daemon + Android emulator runtime logs confirm `VIEWING_ACTUALS` / battery-aware behavior.
