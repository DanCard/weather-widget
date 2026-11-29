# Location-change banner clears at the forecast paint, not after backfills

## Report

Pixel 7 Pro, 2026-11-28: "Getting weather for Mountain View, … banner stays up a long time."

## Evidence (Pixel `app_logs`, backup `20261128_220114`)

| time | event |
|---|---|
| 21:59:49.059 | `SYNC_START force=true reason=unspecified` — the setup-screen location sync |
| 21:59:49.093 | `banner_shown under=previous_site` |
| 21:59:52.208 | `NET_FETCH_COMPLETE durationMs=3104` — all four sources fetched for Mountain View |
| 21:59:53.6 | `WIDGET_PAINT` ×3 from a coalesced `missing_actuals_NWS` sync — Mountain View drawn, **banner still on top** |
| 21:59:52 → 22:00:44 | NWS observation backfill: 5 stations, 1066 rows (`nwsObs=51604ms`) |
| 22:00:44 → 22:00:56 | actuals recompute (`recompute=8598ms repairs=3093ms`) |
| 22:00:56.349 | `banner_cleared reason=sync_success` |
| 22:00:57.734 | `SYNC_PERF total=68668ms weather=3187ms backfill=51654ms` |

The forecast was ready after 3 s; the banner stayed 67 s.

## Root cause

`FullSyncPipeline.onFetchSuccess` runs `loadAndBackfill` (NWS obs + METAR backfills) and
`recomputeActuals` **before** `paintAll`, and `paintAll` is the only place a successful sync calls
`finishLocationChangeBanner`. A new site has no observation history, so its first backfill is the
slowest one there is (3 days × 5 stations). Other syncs that painted Mountain View meanwhile do not
own the banner and leave it up, so the user sees "Getting weather for Mountain View…" over
Mountain View's own graph — the exact case the 2026-09-29 refinement ruled out.

Desktop clears on `DesktopLocationRefreshResult` (the daemon's forecast result), so it is not
gated on backfills; Android-only bug, but see step 3.

## Fix (proposed)

1. **Banner-mode location sync paints first, then backfills.** In `onFetchSuccess`, when
   `bannerPlace != null` and `weatherList` is non-empty, route through the existing paint-then-tail
   path that targeted syncs use (`onTargetedFetchSuccess` / `:shared` `TargetedForecastSyncRun`
   tail): paint from cached actuals (clears the banner), then let the debounced
   `weather_widget_post_sync_actuals` tail run the observation backfills and recompute, which repaints
   with the actuals line. A first frame without actuals is allowed (no fake actual line).
   - Alternative (smaller, Android-only): keep the inline path but insert an early
     `recomputeActuals(runRecompute=false)` + `paintAll` before `runBackfills` when `bannerPlace`
     is set. Costs one extra ~1 s paint; keeps backfill in-worker. *Claude's recommendation is the
     tail reuse — one rule, already shared, already tested.*
2. Log the clear with `reason=forecast_painted` so the gap is visible in `app_logs`.
3. Audit desktop: confirm `DesktopLocationRefreshResult.since` resolves on the forecast write, not
   after the daemon's backfill; no change expected.

## Tests

- Integration (Robolectric, real Room DB): banner-mode location sync with a backfill stub that
  suspends → assert `banner_cleared` + a widget paint happen before the backfill completes, and the
  tail enqueues. Must fail on current code.
- Existing `LocationChangePaintPolicyTest` / targeted-sync tests stay green.

## Verification

Pixel 7 Pro: change location in setup to a site with no cached history; banner gone within the
fetch time (~3–5 s), actuals line arrives later. Gate:
`./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.

## Docs

`arch/` doc covering the location-change banner and targeted-sync tail (rg `banner_cleared`,
`post_sync_actuals`).
