# One shared order for every forecast sync: who paints first, and what follows

Follow-up to `plans/261128-location-banner-clears-at-forecast-paint.md`. User asked (2026-11-28)
"Could we have avoided this if there was more shared code?", then "implement" the proposal to move the
full-sync order into one shared runner.

## Correction to the proposal

The proposal said Android's routine sync was slower than desktop's. **That was wrong.** Desktop's routine
`forecast_loop` (`DaemonRuntime.kt:1710`, `repo.refresh(...)`) is inline too: fetch → `runPostFetchBackfills`
→ publish. The paint-first difference is in the **catch-up** sync, i.e. the sync that runs because someone
is about to look.

## Survey: how each sync kind is ordered today

| Sync kind | Android (`FullSyncPipeline`) | Desktop (`DaemonRuntime`) | Same? |
|---|---|---|---|
| Routine cadence (nobody watching) | fetch → NWS gap fill + METAR → recompute → paint | fetch → recompute → publish | order yes |
| Single-source user refresh | fetch → afterFetch → **paint** → tail | same (`refreshTargeted`) | yes, shared `TargetedForecastSyncRun` |
| User location change | same as targeted (fixed earlier today) | fetch (recent obs only) → recompute → **publish** → inline gap fill → publish; own retry (`ObservationWindowRetry`) | **no** |
| Catch-up: someone is about to look | screen-on → `due_wake` full sync, **routine order** | resume / network / launch → same as location change above | **no** |
| Settings "Refresh data" | inline, paint last | inline → publish → gap fill → publish | small difference |

The difference: desktop has a third, desktop-only order (`deferObservationWindow` + inline
`refreshObservationWindow` + `ObservationWindowRetry`) for location change and catch-up. Android has no
counterpart, so its screen-on catch-up waits for the gap fill before drawing; on a new site that took 52 s.

## Design

**One `:shared` decision, two orders.** `ForecastSyncOrder.of(trigger)` in `:shared`, keyed by a shared
`SyncTrigger` enum (`ROUTINE`, `USER_ALL_SOURCES`, `USER_TARGETED`, `USER_LOCATION_CHANGE`, `CATCH_UP`):

- `INLINE`: `ROUTINE`, `USER_ALL_SOURCES`. Fetch → observation fill → recompute → paint. Unchanged.
- `PAINT_FIRST`: `USER_TARGETED`, `USER_LOCATION_CHANGE`, `CATCH_UP`. Fetch → `afterFetch` → paint →
  `TargetedForecastSyncRun` tail (gap fill with its own unreachable retry, METAR, recompute, repaint if
  changed).

`paintsFirst(...)` (added earlier today) and `isTargeted(...)` become thin calls into this, with a guard
test so neither platform can branch on its own flags again.

**Desktop**
1. Launch/resume/network/location-change refreshes with `FULL_FORECAST` go through `refreshTargeted`
   (renamed `refreshPaintFirst`), serving all effective sources, instead of `refreshWithOutcome(defer…)` +
   inline window.
2. Delete `observationWindowDeferred`, the inline `refreshObservationWindow` call at launch, and
   `ObservationWindowRetry` (the tail's `ObservationBackfillRetryPolicy` replaces it, with the same
   10 s → 1 m → 4 m steps).
3. `deferObservationWindow` stays only as the repo flag the paint-first fetch sets (recent obs only);
   there's no separate caller path any more.

**Android**
1. `WorkInput` carries a `SyncTrigger`, set by the enqueuer: `due_wake` from screen-on is `CATCH_UP`;
   location change and targeted as today; Settings is `USER_ALL_SOURCES`; the rest `ROUTINE`.
2. `FullSyncPipeline.onFetchSuccess` branches on `ForecastSyncOrder`, not on its own flags.

**Not changed:** routine order on both platforms (nobody is watching; splitting it into a second
deferred job costs a wakeup, and JobScheduler holds a 12 s job for minutes with the screen off).
Settings is aligned to inline (decision 2).

## Decisions (user, 2026-11-28)

1. Scope: catch-up + location change (Android screen-on `due_wake` becomes `CATCH_UP`). Routine stays inline.
2. Settings "Refresh data": **inline on both**. Desktop fills NWS history before its one publish, as Android
   does (was publish → fill → publish).

## Tests

- `:shared` `ForecastSyncOrderTest`: every trigger → order, exhaustive `when`.
- Guard test (both platforms): no direct `isTargeted`/`paintsFirst` branching outside the shared
  decision.
- Desktop integration: launch refresh with a suspending gap-fill host → publish happens before the fill;
  tail scheduled; unreachable NWS → tail re-armed on the shared policy (replaces
  `ObservationWindowRetry` tests).
- Android Robolectric integration: `due_wake` with `CATCH_UP` paints before any backfill; tail
  `PENDING`.
- Existing targeted / location-change tests stay green.

## Verification

Emulator: screen off → on with a forecast due → `SCREEN_ON_FORECAST` → paint before
`NWS_DAILY_BACKFILL_RESULT reason=post_sync_actuals`. Desktop: `--cli` resume kick or restart →
`LAUNCH_REFRESH` publish before `POST_SYNC_ACTUALS_RUN`. Gate:
`./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.

## Docs

`arch/forecast-and-observation-cadence.md` (targeted section becomes "Forecast sync order"),
`arch/ARCHITECTURE.md`, desktop wake notes in `arch/operations.md` (rg `obsWindow=deferred`,
`OBS_WINDOW_REFRESH`, `ObservationWindowRetry`).
