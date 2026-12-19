# Fast actual-temperature update after desktop resume (and shared NWS/HTTP hardening)

## User Prompts

1. Desktop slow to update actual temp after resume from sleep
2. Plan looks good.  Would it help if we lowered the priority of "Radar & TAF"?

## Evidence (`weather.db` + `autostart-20261218-090527.log`)

Across all 28 suspend/resume events in `~/.local/share/weather-widget/weather.db` (Dec 15–18, 2026), actual temperature took **10–14 s** to update on healthy wakes and **28–76 s** whenever any station or radar request stalled.

On the most recent wake (`2026-12-18 13:07:44`, resumed after 111 min sleep), the desktop took **75.7 s** to publish the fresh actual temperature (`55.8°F @ 10:55` → `59.0°F @ 12:55`):

| Offset | Event | Elapsed | Why |
|---|---|---:|---|
| `+0.0 s` | `WAKE_EVENT reason=resume:logind` | — | `RESUME_DETECT` schedules catch-up in **22.8 s** (`15–25 s`). |
| `+4.7 s` | `WAKE_EVENT reason=network:restored` | +4.7 s | NetworkManager confirms full connectivity (`Connectivity=4`); supersedes resume timer, yet sleeps another **3.3 s** (`3–5 s`). |
| `+8.2 s` | `CURR_FETCH_START reason=obs_refresh` | +3.5 s | Fresh client created; NWS fetch starts. |
| `+9.0 s` | 4 of 5 stations (`AW020`, `KNUQ`, `KPAO`, `KSJC`) done | +0.8 s | All 4 complete in ~240 ms. |
| `+26.6 s` | `LOAC1` `OBS_SYNOPTIC_FALLBACK` done | **+17.6 s** | `api.synopticdata.com` hits default **15 s** socket timeout + retry (no fallback cap). |
| `+41.6 s` | `LOAC1` `OBS_WINDOW_RETRY` attempt 1 | **+15.0 s** | Uncacheable `api.weather.gov/.../observations?start=&end=` hangs on **reused H2** (`23.211.139.211`) even though `latest` already proved `LOAC1` API was 297 min stale. `withStallRetry` cancels stream only (`RST_STREAM`), leaving dead H2 connection in OkHttp pool. |
| `+56.6 s` | `LOAC1` `NWS_HISTORY_FETCH_FAIL` attempt 2 → `CURR_FETCH_SOURCE_RESULT` | **+15.0 s** | Retry #2 reuses the **same** dead H2 socket; hangs 15 s again. `NWS_IDW` finally finishes and stores all 24 obs at `+56.6 s`. |
| `+71.7 s` | `opengeo.ncep.noaa.gov` `HTTP_PHASE_FAIL` | **+15.0 s** | `CurrentConditionsRun` runs `RadarNowSampler` **synchronously before returning**; OkHttp coalesces `opengeo` onto the **same** dead Akamai H2 IP (`23.211.139.211`, `reused=true`, `connectMs=-1`), hanging 15 s! |
| `+75.3 s` | `TAF_FETCH` → `CURR_FETCH_COMPLETE` | **+3.6 s** | `CurrentConditionsRun` runs `TafRefreshRunner` **synchronously after radar** before returning. |
| `+75.7 s` | `CURRENT_STATUS_PUBLISH` + UI reload | +0.4 s | Actual temp finally reaches panel & UI (**19.0 s after observations were already stored**). |

Broader DB evidence (Dec 15–18):
- **All 30 `OBS_WINDOW_RETRY` stalls** in 3 days were `recentOnly=true` (`?start=&end=`); **`getLatestObservationDetailedResult` (`?limit=10`, CDN-cached) had 0 failures** today (~95–240 ms). Live verification of `observations?limit=20` across all 5 stations returned in **191–248 ms** (`Cache-Control: public, max-age=300, s-maxage=120`), spanning **3 h 50 m – 63 h** per station (far exceeding the 90-min `RECENT_WINDOW_MINUTES` window).
- **`HTTP_PHASE_FAIL` by connection reuse:** `api.weather.gov` had **75** `h2 reused` timeouts/cancels vs 29 fresh; `opengeo.ncep.noaa.gov` had **8/8 (100%)** `h2 reused` timeouts/cancels and **0** on fresh connections.
- **Pre-suspend `obs_loop` race:** On `2026-12-16 06:10` and `2026-12-18 07:56`, during the 3–5 s post-NM pause, the old `charging_loop` woke up on the pre-suspend client (`+6.3 s`, `+7.3 s`) and was killed mid-flight (`4× IOException:Canceled`) when `restartWithFreshClients` ran 1–2 s later.

## Root Causes

1. **Duplicate uncacheable NWS `?start=&end=` call on `recentOnly=true` cycles (`:shared`)**: `NwsStationBundles` fetches `observations?limit=10` (CDN-cached, fast), discards 9 of 10 rows, and then issues a second uncacheable `observations?start=<now-90m>&end=<now>` request per station that hits NWS's slow origin and stalls 15–30 s.
2. **Radar and TAF block actual-temperature publish (`:shared`)**: `CurrentConditionsRun.runLocked` runs `sampleRadar` and `refreshTaf` sequentially *after* `fetchFeeds` and *before* returning to callers (`DesktopWeatherRepository.refreshObservations` and Android `WeatherWidgetWorker`), holding back actual-temp publish/paint by 2–19 s even though neither radar nor TAF affects temperature.
3. **Stalled HTTP/2 connection poisoning (`:shared` + `:desktop` / `:app`)**: When a reused H2 stream stalls (`ttfbMs = -1`) and times out or is cancelled by `withStallRetry`, OkHttp only sends `RST_STREAM` and leaves the dead H2 connection in `ConnectionPool` for 30 s, trapping subsequent retries and Akamai-coalesced `opengeo.ncep.noaa.gov` calls.
4. **Uncapped `SynopticApi` fallback timeout (`:shared`)**: Unlike `NwsMetarTextApi` (5 s socket / 12.5 s request / 1 retry), `SynopticApi.fetchSynopticObservations` inherits the global 15 s socket / 30 s request / 2 retries and also retries with a token refetch on *any* failure (including transport timeouts).
5. **Excessive post-resume / post-network-restore delays & `obs_loop` race (`:desktop`)**: `NETWORK_RESTORE_KICK_DELAY_MS` (3–5 s after NM already reports full connectivity) and `RESUME_KICK_DELAY_MS` (15–25 s when NM does not toggle) add 3–25 s before fetching starts, and the old `obs_loop` can race `WAKE_CLIENT_RESET` during the pause.

## Proposed Fix

### 1. Single-call recent NWS observations (`:shared`, both platforms)

- Add `NwsApi.RecentObservations(observations: List<Observation>, rawFeatureCount: Int)` and `NwsApi.getRecentObservationsResult(stationId: String, limit: Int = RECENT_OBSERVATIONS_LIMIT)` (`RECENT_OBSERVATIONS_LIMIT = 20`, covering ≥100 min for 5-min stations and ≥20 h for hourly stations via a CDN-cached URL). Keep `getLatestObservationDetailedResult` delegating to it (or sharing its parser) for backward compatibility.
- Extend `NwsStationLatestFetcher` (optional `recentObservations` seam; existing `latestObservation`-only callers keep working) so `StationLatest` carries the parsed recent batch (`recentRows`, `coversWindowSinceMs`, `apiOutcome`).
- In `NwsStationBundles.stationPass`: when `recentOnly == true` and the single `?limit=20` call already resolves the `[windowStart, windowEnd]` window — specifically:
  - `apiOutcome` is `Success` and (`rawFeatureCount < limit` OR oldest feature timestamp `<= windowStart`), OR
  - `apiOutcome` is `NoData`, OR
  - `apiOutcome` is `Failed` (no value in issuing a second `api.weather.gov` call that stalls 15–30 s; fall back directly to `webRows` and preserve `shouldTouchObservationFetchedAt` semantics)
  — build the station's history directly from those rows filtered to `[windowStart, windowEnd]` plus the existing `ObservationFallbackPolicy.shouldUseWebFallback` web merge, **skipping the duplicate `?start=&end=` HTTP call**.
- Only fall back to `historyFetcher.fetch(...)` when `recentOnly == false` (7-day full pull / gap fill) or when a hyper-dense (<4 min) station returned `limit` features whose oldest timestamp is still `> windowStart`.
- Wire both `DesktopWeatherService` (`:desktop`) and `NwsObservationSource` (`:app`) to supply `getRecentObservationsResult`.

### 2. Decouple radar & TAF to run post-publish at lower priority (`:shared`, both platforms)

- In `CurrentConditionsRun`:
  - Split enrichments out into `runEnrichments(latitude, longitude, reason, onUpdated)`: runs `sampleRadar` and `refreshTaf` **in parallel** with each other, bumps `StoredDataVersion`, and invokes `onUpdated` if either changed stored data (`radar.changed || history.wet > 0 || history.corroborated > 0` or `taf.updated`).
  - Add an optional `enrichmentLauncher: ((suspend () -> Unit) -> Unit)?` and `onEnrichmentUpdated: (suspend () -> Unit)?` (matching `ClimateNormalsRun`'s non-blocking post-paint pattern), OR expose `runEnrichments` so callers can trigger it right **after** publishing/painting actual temperature (avoiding even SQLite write-lock / CPU / Akamai socket contention while actual temp is recomputed, published, and rendered!).
  - Once `fetchFeeds` finishes, record `host.setLastRunMs` and log `CURR_FETCH_COMPLETE`, then return immediately when enrichments are deferred (or run `runEnrichments` inline in parallel when `deferEnrichments = false`, keeping synchronous callers/tests working).
- **Desktop (`DesktopWeatherRepository` + `DaemonRuntime`)**: `refreshObservations(deferEnrichments = true)` returns immediately after storing obs, recomputing extremes, and resolving the snapshot; `DaemonRuntime` publishes the new actual temperature to the panel and UI first, then launches `runEnrichments` asynchronously on `daemonScope` (background priority, `stillDisplayed()`-guarded `onUpdated` reloads cached state, publishes, and notifies UI only if radar/TAF changed).
- **Android (`CurrentTempRepository` + `WeatherWidgetWorker`)**: in `handleCurrentTempOnlyWork`, `fetchCurrentTemp` runs `refreshCurrentTemperature(..., deferEnrichments = true)`, `painter.refreshWidgetsFromCache()` paints the new actual temperature first, and then `launch(SyncDispatcher.dispatcher)` inside the worker's structured `coroutineScope` runs `runEnrichments` on background-priority threads — keeping WorkManager alive until radar/TAF finish while giving temperature fetch + widget paint strictly higher priority, and triggering a paint-only `WidgetWorkScheduler.enqueueUiRepaint` only if radar/TAF changed.

### 3. Evict stalled reused HTTP/2 connections (`:shared` + `:desktop` + `:app`)

- In `HttpPhaseEventListener` (`:shared`): accept an optional `onStalledReusedH2: (() -> Unit)? = null` callback. In `callFailed`, when `reused && protocol == "h2" && ttfbMs < 0L && totalMs >= STALLED_H2_EVICT_MS` (`4_000L`), invoke `onStalledReusedH2()`.
- Wire `connectionPool.evictAll()` into `onStalledReusedH2` in both `DesktopHttpClient.newOkHttpClient` (`:desktop`) and `AppModule.provideHttpClient` (`:app`), plus call `evictAll()` in `DesktopWeatherService.stallRetriedHistoryFetcher`'s `onRetry` hook before attempt 2. `evictAll()` closes only idle connections (never active streams), immediately breaking the Akamai H2 zombie-socket cascade across retries and `opengeo.ncep.noaa.gov` coalescing with zero background radio wakeups on Android.

### 4. Cap `SynopticApi` fallback timeout & gate token refetch (`:shared`, both platforms)

- In `SynopticApi.executeFetchSynopticObservations`: apply the same per-request fallback timeout/retry cap already used by `NwsMetarTextApi` (`CONNECT_TIMEOUT_MS = 4_000L`, `SOCKET_TIMEOUT_MS = 5_000L`, `REQUEST_TIMEOUT_MS = 12_500L`, `MAX_RETRIES = 1`, guarded with `httpClient.pluginOrNull(...)`).
- In `SynopticApi.fetchSynopticObservations`: only refetch the `mesoToken` and retry when `initial.reason` indicates a Synoptic API rejection (`"synoptic:"`), not a transport timeout.

### 5. Faster desktop wake/network-restore hold-off & `obs_loop` race guard (`:desktop`)

- In `DesktopProcess.kt`:
  - Reduce `NETWORK_RESTORE_KICK_DELAY_MS` from `3_000L` → `500L` and `NETWORK_RESTORE_KICK_JITTER_MS` from `2_000L` → `500L` (0.5–1.0 s settle after NM confirms `Connectivity=4`; `OFFLINE_RETRY_DELAYS_MS` still heals any rare DNS lag).
  - Reduce `RESUME_KICK_DELAY_MS` from `15_000L` → `5_000L` and `RESUME_KICK_JITTER_MS` from `10_000L` → `2_000L` (5–7 s fallback when NM does not emit a restore event; still satisfies `>= 5_000L` and `NETWORK_WARMUP_GRACE_MS` invariants).
- In `DaemonRuntime.kt`:
  - Guard the `obs_loop` fetch pass against `catchUpRefreshJob?.isActive == true`: if a wake/network-restore client reset is already scheduled to fire in a few seconds, skip starting a doomed fetch on the pre-suspend HTTP client (log `OBS_LOOP_SKIP reason=wake_catchup_pending`) and let `restartWithFreshClients` run cleanly.

## Verification & Testing Plan

### New Integration Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/observations/NwsStationBundlesRecentBatchIntegrationTest.kt` (real `NwsApi` + `NwsStationLatestFetcher` + `NwsStationHistoryFetcher` + `NwsStationBundles` over Ktor `MockEngine`): verifies that `recentOnly=true` fetches `observations?limit=20` **once per station** with **zero** `?start=&end=` calls when the batch covers the 90-min window (including stale stations like `LOAC1`), preserves web/Synoptic fallback and `shouldTouchObservationFetchedAt` semantics, and falls back to `?start=&end=` only when `limit=20` is full and newer than `windowStart` or when `recentOnly=false`.
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopObservationsAsyncEnrichmentIntegrationTest.kt` (real SQLite `DesktopWeatherDatabase` + `DesktopWeatherRepository` + `CurrentConditionsRun` with a slow/stalling `RadarNowSampler` and `TafRefreshRunner`): verifies `refreshObservations` persists and returns the fresh actual temperature immediately without waiting on radar/TAF, and that `onEnrichmentUpdated` fires once radar/TAF completes with a change.

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/data/remote/HttpPhaseEventListenerEvictionTest.kt`: verifies `onStalledReusedH2` fires only for `reused=true` + `protocol=h2` + `ttfbMs=-1` + `totalMs >= 4_000L`, and does not fire on fresh connections, HTTP/1.1, fast cancels, or post-TTFB failures.
- `shared/src/test/kotlin/com/weatherwidget/data/remote/SynopticApiFallbackTimeoutTest.kt`: verifies `SynopticApi` applies fallback timeout caps and does NOT refetch token / double-retry on transport timeouts, while still refetching token on `RESPONSE_CODE != 1` (`synoptic:`) rejections.
- `shared/src/test/kotlin/com/weatherwidget/shared/observations/CurrentConditionsRunEnrichmentTest.kt`: verifies async `enrichmentLauncher` returns after `fetchFeeds` while radar & TAF run in parallel and trigger `onEnrichmentUpdated` only on changes, and inline mode runs radar & TAF concurrently.

### Existing Tests Updated
- `desktop/src/test/kotlin/com/weatherwidget/desktop/RefreshDelayTest.kt`: update `NETWORK_RESTORE_KICK_DELAY_MS` lower-bound assertion (`>= 500L`) and verify warmup grace invariant still holds.
- `shared/src/test/kotlin/com/weatherwidget/shared/observations/NwsStationBundlesTest.kt` and `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopRefreshObservationsTest.kt`: verify compatibility with updated `NwsStationLatestFetcher` / `CurrentConditionsRun` defaults.

### Living Documentation Updates
- Update `arch/forecast-and-observation-cadence.md` (document single-call `observations?limit=20` recent pass, async non-blocking radar/TAF enrichments in `CurrentConditionsRun`, Synoptic fallback timeout cap, and H2 stall pool eviction).
- Update `arch/operations.md` (document updated desktop wake/network-restore hold-off and H2 stall eviction diagnostics).

### End-of-Task Gate & Live Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live on desktop: check `app_logs` (`CURR_FETCH_COMPLETE`, `OBS_WINDOW_RETRY`, `CURRENT_STATUS_PUBLISH`) and trigger a network toggle / resume test to confirm single-call NWS obs (~0.3–0.5 s), immediate actual-temp publish ahead of radar/TAF, and ~6 s end-to-end resume update.
