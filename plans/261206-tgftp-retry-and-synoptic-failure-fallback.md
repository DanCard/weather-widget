# Plan: NWS `tgftp` Ktor retry + Synoptic fallback on `tgftp` failure

## User Prompts

1. `desktop vs fold-4, current temp difference`
2. `What is optimal retry strategy?  Why just one retry?  Why is there no retry?  Everything api related should have a retry.  Yes on proposed fix options`
3. `Oh if there a good fallback options or parallel requests then that is a good case for not needing a retry`

## Evidence & Root Cause

On 2026-12-06 at ~06:20 PST (Mountain View, CA, NWS displayed on both devices):
- **Desktop**: `42.2°` (`estimate=42.00`, `obs=42.23`, `delta=+0.23`)
- **Fold 4** (widgets 345 & 392): `44.0°` (`estimate=42.00`, `obs=44.03`, `delta=+2.03`)

Both devices refreshed 13 s apart (`06:14:36` Fold 4, `06:14:49` desktop after `resume:logind` + `network:restored`). Three of the four active stations matched (`AW020`, `LOAC1`, `KSJC`). The entire 1.8 °F difference came from **`KNUQ`** (3.8 km, official ASOS/METAR):
- **Fold 4**: `api.weather.gov` returned `05:35 = 42.80°`; `tgftp.nws.noaa.gov` returned in 458 ms with `05:55 = 44.60°` (`chosen=web`) → blended `obs=44.03°`.
- **Desktop**: `api.weather.gov` returned `05:35 = 42.80°`; all three concurrent `tgftp.nws.noaa.gov` requests (`KNUQ`, `KPAO`, `KSJC`) completed DNS/TCP/TLS in ~260 ms (`dnsMs=87 connectMs=110 tlsMs=62`) and stalled on TTFB (`ttfbMs=-1`) until cancelled at `5999 ms` (`SocketException:Socket closed`).

Two compounding bugs left desktop on the 20-minute-older `42.80°` KNUQ reading:

1. **Accidental defeat of `HttpRequestRetry` in `NwsMetarTextApi` (`shared/src/main/kotlin/com/weatherwidget/data/remote/NwsMetarTextApi.kt`):**
   - Commit `c0aad37df` (2026-10-15) added `REQUEST_TIMEOUT_MS = 6_000L`, `CONNECT_TIMEOUT_MS = 4_000L`, `SOCKET_TIMEOUT_MS = 6_000L`, and wrapped `httpClient.get(...)` in an outer coroutine `withTimeout(REQUEST_TIMEOUT_MS)` without wiring `timeout { ... }` into Ktor.
   - OkHttp's per-attempt socket timeout stayed at the global 15 s default (`WeatherHttpClientDefaults.SOCKET_TIMEOUT_MS`), so the outer `withTimeout(6_000L)` cancelled the coroutine and closed the socket before Ktor's `HttpTimeout` or `HttpRequestRetry` (`maxRetries = 2`) could ever retry.
   - Over the last 72 h, `tgftp.nws.noaa.gov` hit that 6 s cliff on **7.2% of desktop requests** (`113/1578`, with p50 = 262 ms and 91% < 4 s) and **5.3% of Fold 4 requests** (`37/704`, p50 = 452 ms), frequently in simultaneous 2–3 station bursts.
2. **No Synoptic fallback on `tgftp` failure when API age < 60 min (`shared/src/main/kotlin/com/weatherwidget/shared/observations/SynopticStaleStationFallback.kt`):**
   - `SynopticStaleStationFallback` only calls Synoptic when `ObservationFallbackPolicy.shouldUseWebFallback` (`STALE_AFTER_MS = 60 min`) is true.
   - After `tgftp` timed out on `KNUQ`, `KPAO`, and `KSJC`, Synoptic rescued `KSJC` (API 69 min old) and `KPAO` (567 min old), but skipped `KNUQ` because its `05:35` API row was 39 min old — even though `tgftp` explicitly failed (`FetchOutcome.Failed`), rather than succeeding or returning `NoData`.

## Proposed Fix (100% in `:shared`, applies identically to Android and Desktop)

### 1. Wire Ktor per-request `HttpTimeout` + 1 fast retry in `NwsMetarTextApi`
- Remove the outer coroutine `withTimeout(REQUEST_TIMEOUT_MS)` in `NwsMetarTextApi.fetchLatest`.
- Pass Ktor per-request `timeout { ... }` (guarded by `httpClient.pluginOrNull(HttpTimeout) != null`, matching `OpenMeteoApi`):
  - `CONNECT_TIMEOUT_MS = 4_000L` (DNS+TCP+TLS p99 is < 1 s)
  - `SOCKET_TIMEOUT_MS = 5_000L` (clears >91% of healthy `tgftp` calls on attempt 1 while detecting a hung backend 1 s sooner than 6 s)
  - `REQUEST_TIMEOUT_MS = 12_500L` (fits attempt 1 [5 s] + backoff [~1–2 s] + attempt 2 [5 s] cleanly inside Ktor's total request budget)
- Extract a small reusable helper in `WeatherHttpClientDefaults` (`configureRetry(config, maxRetries, retryDelay)`) so `NwsMetarTextApi` can cap its per-request `retry { ... }` at `MAX_RETRIES = 1` (2 attempts total) while preserving `WeatherHttpClientDefaults.isRetryable` logging and `exponentialDelay` (in Ktor, a bare `retry { maxRetries = 1 }` resets `retryOnExceptionIf`).
  - **Why 1 retry (2 attempts) rather than 0 or 2:**
    - 1 retry recovers transient single-socket `tgftp` blips in ~6.5–7.5 s on NWS's free server without calling Synoptic.
    - Because `tgftp` often stalls in multi-station bursts AND we now have an independent, fast fallback (`api.synopticdata.com`, ~250–450 ms, which itself has `WeatherHttpClientDefaults`'s full `maxRetries = 2`), capping `tgftp` at 1 retry fails over to Synoptic in ~11–12 s rather than burning 22–24 s on a doomed 3rd attempt.
- Keep `HttpRequestTimeoutException` / `SocketTimeoutException` / `IOException` mapped to `FetchOutcome.failed(e)` (and preserve `CancellationException` rethrow).

### 2. Fall back to Synoptic on primary web-leg failure in `ObservationFallbackPolicy` + `SynopticStaleStationFallback`
- Add `ObservationFallbackPolicy.SynopticFallbackTrigger` (`STALE`, `PRIMARY_FAILED`) and `synopticFallbackTrigger(stationIndex, newestObservationMs, nowMs, primaryFailed)`:
  - Returns `null` when `stationIndex >= MAX_WEB_FALLBACK_STATIONS`.
  - Returns `STALE` when `isStale(newestObservationMs, nowMs)` (existing >60 min rule).
  - Returns `PRIMARY_FAILED` when `primaryFailed` is true (primary `tgftp` leg returned `FetchOutcome.Failed` — timeout, transport error, or HTTP 5xx; **not** `FetchOutcome.NoData` for non-METAR stations like `AW020`/`LOAC1`).
- Update `SynopticStaleStationFallback.wrap` to use `synopticFallbackTrigger(...)` and log `trigger=stale|primary_failed` on `OBS_SYNOPTIC_FALLBACK`.
- Downstream merge is unchanged: `NwsStationLatestFetcher` still runs `NwsObservationPlanner.mergeLatest`, so Synoptic replaces `api.weather.gov` only when its observation timestamp is strictly newer (and if Synoptic also fails, `api.weather.gov` is preserved).

### 3. Living Documentation
- Update `arch/forecast-and-observation-cadence.md` under **Transport timeouts, Ktor retries, and Open-Meteo HTTP fallback** to document `NwsMetarTextApi`'s per-request timeout/retry override (`4 s / 5 s / 12.5 s`, `maxRetries = 1`) and `SynopticStaleStationFallback`'s failover on `tgftp` failure (`trigger=primary_failed`).

## Verification Plan

### New Integration Tests
- `shared/src/test/kotlin/com/weatherwidget/data/remote/NwsMetarTextApiTest.kt`:
  - Real `WeatherHttpClientDefaults.install` Ktor `HttpClient` + `MockEngine`: first request throws `SocketTimeoutException` (or `IOException`), second returns `200 OK` KNUQ fixture → `NwsMetarTextApi.fetchLatest` retries once and returns `FetchOutcome.Success`.
  - Two consecutive `SocketTimeoutException`s → stops after `MAX_RETRIES = 1` (exactly 2 attempts, not 3) and returns `FetchOutcome.Failed`.
- `app/src/test/java/com/weatherwidget/data/repository/NwsCurrentWebLegIntegrationTest.kt` (real Room SQLite + `NwsCurrentObservationUpdater` + `NwsMetarTextApi` + `SynopticStaleStationFallback`):
  - Reproduces today's exact `KNUQ` scenario: `api.weather.gov` has a 39-min-old reading (`< 60 min`), `tgftp` fails with timeout/503 → Synoptic fallback fires with `trigger=primary_failed`, stores the newer `KNUQ` reading (`isWebFallback = true`), and logs `OBS_SYNOPTIC_FALLBACK ... trigger=primary_failed` + `OBS_WEB_API_DELTA ... chosen=web`.

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/observations/ObservationFallbackPolicyTest.kt`:
  - `synopticFallbackTrigger` returns `PRIMARY_FAILED` when `primaryFailed=true` and `apiNewestMs` is 39 min old (`< 60 min`), returns `null` when `stationIndex >= MAX_WEB_FALLBACK_STATIONS`, and returns `STALE` when both stale and failed.
- `shared/src/test/kotlin/com/weatherwidget/shared/observations/SynopticStaleStationFallbackTest.kt`:
  - Primary `FetchOutcome.Failed` with 39-min-old `apiNewestMs` calls Synoptic (`trigger=primary_failed`) and returns fresher Synoptic row.
  - Primary `FetchOutcome.NoData` with 39-min-old `apiNewestMs` still does NOT call Synoptic (preserves non-METAR station behavior).
  - Primary `FetchOutcome.Failed` beyond `MAX_WEB_FALLBACK_STATIONS` does NOT call Synoptic.

### Existing Tests Updated
- Verify existing `NwsMetarTextApiTest`, `SynopticStaleStationFallbackTest`, `ObservationFallbackPolicyTest`, `NwsCurrentWebLegIntegrationTest`, and `DesktopNwsWebLegTest` pass without regression (adjust any exact log-prefix assertion only if `trigger=` affects it).

### End-of-Task Gate & Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Trigger a live observation refresh on desktop and check `app_logs` (`OBS_WEB_API_DELTA`, `CURRENT_STATUS_PUBLISH`) and Fold 4 / emulator widget render to confirm clean fetches and consistent readings.
