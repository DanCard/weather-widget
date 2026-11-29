# Uniform forecast sync: one runner, "someone looking" decided at run time

Follow-up to `plans/261128-shared-forecast-sync-order.md` (commit `0833c8076`). User asked "Should there be a
uniform way of retrieving data?", then "write plan for uniform".

## Problem

`ForecastSyncOrder` (shared) chooses the order, but two things around it are still not uniform:

1. **"Someone is looking" is stamped onto the work when it's queued.** Android's screen-on catch-up sets
   `KEY_CATCH_UP` on the due-wake work. `WidgetWorkScheduler.enqueueDueWakeSync(onlyIfEarlier = true)`
   returns early when a wake is already planned sooner, so the flag is never added and that earlier wake
   runs inline. A later routine re-plan can also replace a pending catch-up wake and drop the flag.
   (Side-agent note, confirmed in the code, 2026-11-28.) Desktop has the same kind of label: `catchUp = true`
   is hard-coded for every launch reason.
2. **Desktop fetches through six call sites, each calling a different repository method:**

   | Call site (`DaemonRuntime`) | Today | Asks `ForecastSyncOrder`? |
   |---|---|---|
   | `forecast_loop` (displayed source) | `repo.refresh(parts, horizon)` inline | no |
   | `forecast_loop_other` (other visible sources) | `otherRepo.refresh(parts, horizon)` inline | no |
   | `viewing_forecast_due` | `refreshWithOutcome` inline | no |
   | launch refresh (startup/resume/network/picker/switch) | `refreshFor(launchSyncTrigger)` | yes |
   | `FORECAST` request (popup/CLI/Settings) | `refreshFor` / inline + window | yes |
   | source retries | `refreshFor(sourceRetrySyncTrigger)` | yes |
   | `OTHER_SOURCES` (Settings, other sources) | `repo.refresh` inline | no |

   Android already has one path (`FullSyncPipeline.run`) and only needs the run-time decision.

## Rule (`:shared`)

`ForecastSyncOrder.trigger` drops `catchUp` and takes `someoneLooking`, a fact read when the sync **runs**:

| Precedence | Trigger | Order |
|---|---|---|
| 1 | user location change | paint first |
| 2 | forced + one target | paint first |
| 3 | forced + all sources (Settings) | inline |
| 4 | `someoneLooking` | paint first (`watched`, was `catch_up`) |
| 5 | otherwise | inline (`routine`, nobody looking) |

`someoneLooking` per platform (the host supplies it; the rule doesn't change):

- **Android:** `DeviceContext.isScreenInteractive` at run time.
- **Desktop:** `ScreenStateDetector.isScreenOn() && !presence.isAway`, read when the sync runs.

**This changes the approved "routine stays inline" decision.** A cadence sync that runs while the screen is
on now paints first. Screen-off routine syncs stay inline, so they don't pay for a second deferred job,
which was the reason for keeping routine inline.

## Desktop: one entry point

`DaemonRuntime.runForecastSync(repo, SyncRequest)`:

- `SyncRequest`: `reason`, `targetSourceId?`, `allSources`, `userLocationChange`, `parts?`, `horizon?`,
  `deferObservationWindow`, `servedSourceIds`.
- Reads `someoneLooking`, asks `ForecastSyncOrder`, logs `SYNC_ORDER`, then runs either `refreshPaintFirst`
  (which now also passes `parts`/`horizon` through) or the inline `refreshWithOutcome`, plus the Settings
  history fill for `allSources`.
- All six call sites go through it. `refreshFor`, `launchSyncTrigger`'s hard-coded `catchUp`, and the
  private `syncTrigger` helpers fold into it. Publishing stays with the callers, since each has its own
  "still displayed" gate.
- `forecast_loop_other`: the tail serves the visible sources anyway, so a paint-first fetch of a non-displayed
  source just joins the pending tail; its publish stays skipped as today.

## Android

1. Delete `KEY_CATCH_UP`, `WorkInput.catchUp`, and `enqueueDueWakeSync(catchUp)`. `ScreenOnReceiver` goes
   back to a plain re-plan.
2. `FullSyncPipeline.syncOrder` passes `someoneLooking = device.isScreenInteractive`.

## Tests

- `ForecastSyncOrderTest`: the precedence table, including `someoneLooking` with and without forced/target
  flags.
- Android `FullSyncPipelineSyncOrderTest`: a routine sync with the screen interactive paints before
  backfills and arms the tail; screen off stays inline; Settings stays inline with the screen on. The
  side-note case: a due wake planned before screen-on, run with the screen interactive, paints first.
  This must fail on `0833c8076`.
- Desktop `DesktopForecastSyncOrderTest`: `runForecastSync`'s decision for each call-site request, looking
  vs not looking. Add a source-scan guard so `DaemonRuntime` has no `refresh(`/`refreshWithOutcome(` call
  outside `runForecastSync` and the repository, so a seventh path fails the build.
- Existing targeted / location / tail tests stay green.

## Verification

- Emulator, screen on: debug `FULL_SYNC` is forced and untargeted → routine. Add a debug `DUE_WAKE`
  action (enqueue a due wake now) → `SYNC_ORDER trigger=watched order=paint_first`, `TARGETED_SYNC
  stage=painted` before `NWS_DAILY_BACKFILL_RESULT reason=post_sync_actuals`. Same with the screen off
  → `trigger=routine order=inline`.
- Desktop: restart (startup, present) → `trigger=watched`; leave it idle until the forecast loop runs while
  away → `trigger=routine`.
- Gate: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`, reading `EXIT=` rather
  than the job's exit status.

## Docs

`arch/forecast-and-observation-cadence.md#forecast-sync-order`: the table becomes the precedence rule above,
and the note about desktop's direct inline calls goes away. Also `arch/ARCHITECTURE.md`, and
`arch/operations.md` (the debug `DUE_WAKE` hook).

## Decisions (user, 2026-11-28: "proceed with your suggestions")

1. Desktop "looking" = screen on **and** not away.
2. `CATCH_UP` renamed `WATCHED`.
3. Debug `DUE_WAKE` hook added (debug APK only).
4. Routine syncs while someone is looking now paint first (reverses "routine stays inline" from
   `plans/261128-shared-forecast-sync-order.md`); screen-off / away routine syncs stay inline.
