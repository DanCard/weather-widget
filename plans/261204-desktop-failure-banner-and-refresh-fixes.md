# Desktop failure banner on Daily view, borrowed-actuals status clobber, and failed Settings refresh handling

## User Prompts

1. `desktop: Meteo not updating but I'm not getting timeout error banner or something.`
2. `yes fix all 3`

## Verified Evidence (2026-12-04, `~/.local/share/weather-widget/weather.db`)

- **00:04:52 → 00:05:22**: `Settings → Refresh data` ran while `SILURIAN` was displayed (`SETTINGS_REFRESH start displayed=SILURIAN others=NWS,GOOGLE_WEATHER,OPEN_METEO`). `SILURIAN`, `NWS`, and `GOOGLE_WEATHER` succeeded; `OPEN_METEO` timed out (`FORECAST_FETCH source=OPEN_METEO ok=false ms=13304 code=TIMEOUT class=HttpRequestTimeoutException`), armed `SOURCE_RETRY` attempt 1/7 (+20 s), and showed toast **`Refreshed`** (`REFRESH_TOAST origin=settings done=Refreshed shown`).
- **00:05:36**: Second `Settings → Refresh data` skipped `OPEN_METEO` as `skip_fresh=OPEN_METEO(43s)` despite the failure.
- **00:05:40 → 00:05:53**: Retry 1/7 timed out (`code=TIMEOUT`), armed attempt 2/7 (+60 s).
- **00:06:16 & 00:06:29**: Switching to `OPEN_METEO` on the **Daily** view (`HEADER_CONTENT: source=OPEN_METEO view=DAILY`, `lastForecastFetch` ~85 min old) showed no banner (`CURR_TEMP_BANNER` never fired).
- **00:06:40**: Clicking Refresh on `OPEN_METEO` in Forecast Comparison was suppressed as `RATE_LIMITED (elapsedMin=1 waitMin=9)`.
- **00:06:51 → 00:07:05**: Retry 2/7 timed out (`code=TIMEOUT`), armed attempt 3/7 (+120 s). Mid-way through at **00:07:01**, `OBS_REFRESH source=OPEN_METEO` (using borrowed `NWS` actuals per `actualsProviders.OPEN_METEO = "NWS"`) wrote `CURRENT_TEMP_STATUS source=OPEN_METEO ok=true` twice.
- **00:09:03 → 00:09:14**: Retry 3/7 succeeded (`FORECAST_FETCH source=OPEN_METEO ok=true ms=10928`, `SOURCE_RETRY recovered`).

## Root Causes

1. **Daily view suppresses non-quota / non-429 failure banners on desktop** (`DesktopStatusBannerController.kt:114-121`): `else -> isHourly` hides `TIMEOUT`, `DNS_ERROR`, `HTTP_5xx`, auth errors, etc., whenever `ViewMode.DAILY` is active. Additionally, failed `FetchRequest.Kind.FORECAST` requests did not notify the UI (`notifyDataUpdated()` / `dataUpdateCount++`), delaying banner evaluation on manual/viewing-stale failures.
2. **Borrowed-actuals `OBS_REFRESH` overwrites the borrower's `CURRENT_TEMP_STATUS` with `ok=true`** (`DesktopWeatherRepository.kt:1090, 1116` and `DaemonRuntime.kt:1425, 1435, 1661, 1672`): legacy pre-`CurrentConditionsRun` status writes logged `CURRENT_TEMP_STATUS` for `displaySource` even when `CurrentConditionsRun` already logged per-feed status for the actual feed fetched (`NWS`) and never contacted `displaySource` (`OPEN_METEO`). Additionally, `CurrentConditionsRun.logSourceResult` logged a fake `ok=false class=Unknown` row when `reading == null && error == null`.
3. **Failed `Settings → Refresh data` (and single-source) refreshes keep the 10-min user-refresh throttle stamp and hide failures behind `"Refresh complete"`** (`DesktopUiApplication.kt:1060, 1138-1147`, `DaemonRuntime.kt:183-207`, `DaemonFetch.kt`, `SettingsActivity.kt` / `ForecastFetchCoordinator.kt`): `lastUserRefreshMs` is pre-stamped before fetching and never cleared when a source fails, and `OTHER_SOURCES` did not report `failedSourceIds` back to the UI.

## Fix Plan

1. **Show source-wide failure banners on Daily view too (`DesktopStatusBannerController`, `DaemonRuntime`, `DesktopUiApplication`)**
   - Change `else -> isHourly` to `else -> true` in `DesktopStatusBannerController.updateStatus()` so non-quota / non-429 failures (e.g. `TIMEOUT`) show the failure pill on Daily and Hourly views alike (post-wake offline warmup grace, rate-limit 60 s expiry, and daily quota midnight expiry remain intact).
   - Call `notifyDataUpdated()` on failed `FetchRequest.Kind.FORECAST` in `DaemonRuntime` and increment `dataUpdateCount++` in `DesktopUiApplication`'s refresh/viewing-stale catch blocks so the banner updates immediately on failure.
   - Update the stale comment in `DesktopWidgetPopup.kt`.

2. **Only log `CURRENT_TEMP_STATUS` for the feed actually fetched (`CurrentConditionsRun`, `DesktopWeatherRepository`, `DaemonRuntime`)**
   - In `CurrentConditionsRun.logSourceResult`, log `CurrentTempStatusLog.ok(feed.id)` when `reading != null`, and `CurrentTempStatusLog.failure(feed.id, error)` only when `error != null` (do not write a synthetic `ok=false class=Unknown` when a feed succeeds without producing a blended reading).
   - Remove the redundant legacy `CurrentTempStatusLog.ok`/`failure` writes for `displaySource` from `DesktopWeatherRepository.refreshObservations()`, `DaemonRuntime.kickObservationCatchUp()`, and `DaemonRuntime`'s observation loop. Forecast fetches (`DesktopWeatherRepository.refresh()`) continue writing `CURRENT_TEMP_STATUS` for `displaySource`, while observation polls write only for the `feed` fetched by `CurrentConditionsRun` (matching Android's `AndroidCurrentConditionsHost`).

3. **Clear user-refresh throttle stamps on failure and report failed sources in Settings refresh (`:shared`, `:desktop`, `:app`)**
   - Add `failedSourceIds: List<String> = emptyList()` to `FetchResponse` (`DaemonFetch.kt`) and populate it from `SettingsRefreshAllSources.refreshOthers` outcome in `DaemonRuntime.kt`.
   - In `SettingsRefreshAllSources` (`:shared`), add a pure `outcomeText(...)` helper to format Settings all-sources refresh completion text when 0, 1, or multiple sources fail (e.g. `"Refresh complete · Meteo: Timed Out · retrying in 20 sec"` or `"Refresh complete · Failed: Meteo, Tomorrow"`).
   - In `DesktopUiApplication.kt`, clear `lastUserRefreshMsByKey` (if still matching `nowMs`) for any source that fails in single-source or Settings refresh, continue running `otherIds` even if the displayed source fails during Settings refresh, and display/log the failure-aware ending notice via `RefreshNoticeState.showAllSourcesOutcome`.
   - On Android (`FetchMetadata.kt` + `ForecastFetchCoordinator.kt`), add `clearLastUserRefreshTime(context, key)` and call it when a source's forecast fetch fails at `(latitude, longitude)` so failed sources are not rate-limited for 10 min on Android either.

## Verification

### New Unit / UI Tests
- `shared`: `SettingsRefreshAllSourcesTest` — `outcomeText` for 0 failures, 1 failure (with and without other successes, with retry wait), and multiple failures; `CurrentConditionsRunTest` — `reading == null && error == null` does not log `CURRENT_TEMP_STATUS ok=false`.
- `desktop`: `DesktopStatusBannerController` unit/integration coverage in `DesktopStatusBannerIntegrationTest` for `TIMEOUT` pill + retry time on `ViewMode.DAILY` (and clearing on recovery).
- `desktop`: `DaemonFetchTest` — `FetchResponse.failedSourceIds` round-trip serialization (empty default omitted, non-empty preserved).

### New Integration Tests
- `desktop`: `DesktopBorrowedActualsStatusIntegrationTest` (real SQLite `DesktopWeatherDao` + `DesktopWeatherRepository.refreshObservations` with `OPEN_METEO` borrowing `NWS`) — verifies a failed `OPEN_METEO` forecast status and failure streak survive a successful borrowed `NWS` `refreshObservations()` poll and still trigger `DesktopStatusBannerController` on `ViewMode.DAILY`.
- `desktop`: `DesktopSettingsRefreshFailureIntegrationTest` (real SQLite + `DaemonFetchServer` / `DaemonFetchClient`) — verifies `OTHER_SOURCES` returns `failedSourceIds`, clearing the user-refresh stamp allows immediate retry in `desktopSettingsRefreshPartition` and `UserRefreshThrottle.check`, while succeeded sources remain throttled.
- `app`: `ForecastFetchFailureThrottleRoboTest` (real `FetchMetadata` + `SettingsRefreshPartitionLoader` + `UserRefreshThrottle`) — verifies clearing the per-site user-refresh stamp on forecast failure allows immediate retry while keeping recently-fetched sources throttled.

### Existing Tests Updated
- Run full `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh` and verify live desktop runtime logs (`CURR_TEMP_BANNER`, `CURRENT_TEMP_STATUS`, `SETTINGS_REFRESH`).
