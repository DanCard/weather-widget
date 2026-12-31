# Forecast and observation cadence

Forecast freshness, Android worker wakeups, current observations, and UI repaints are separate
schedules. The shared policies below apply to Android and desktop; platform schedulers only decide
when to ask them for work.

## Forecasts: every fetch is LONG

`shared/src/main/kotlin/com/weatherwidget/data/remote/ForecastHorizonCadence.kt` is the source of
truth. Daily and hourly products are fetched together for every eligible source. Every fetch asks
for the source's full supported horizon; there is no shorter three-day forecast fetch.

| Power | Screen | Fetch interval |
|---|---|---|
| Charging or battery ≥ 70% | On | 10 hours |
| Charging or battery ≥ 70% | Off | 10 hours |
| Battery < 70% | On or off | 24 hours |

- A fetch stores every returned daily row and appends up to eight days of hourly. Daily cloud/precipitation summaries are computed from the whole download before
  hourly trimming.
- **Calendar-day hourly alignment for shifted-window providers (`DailyHourlySummaries.calendarDayRange`).**
  Tomorrow.io (`06:00→06:00` local) and Google Weather (`07:00→07:00` local) emit daily windows
  spanning two calendar days. When a fetch's hourly series covers a local calendar day (`00:00–24:00`),
  `TomorrowIoApi.alignDailyToCalendarDay` replaces both `highTemp` and `lowTemp` with the calendar-day
  hourly max/min (falling back to `00:00–09:00` `morningLow` for `lowTemp` on morning-only horizon
  days, then provider `1d` values; log `TOMORROW_IO_DAILY_ALIGN`), and
  `GoogleWeatherApi.lowsFiledUnderTheirMorning` sets `lowTemp` to the calendar-day hourly minimum
  (falling back to `00:00–09:00` `morningLow`, then shifted D−1 `minTemperature`; log
  `GOOGLE_DAILY_LOW`), keeping Google's `maxTemperature` intact so `GoogleHourPaging` still detects
  daily high changes without downloading hour pages
  ([plan](../plans/261225-calendar-day-hourly-extremes-tomorrow-google.md)).
- **Google skips its hour pages when its daily forecast did not move.** A full Google fetch is 10
  calls: current conditions, `forecast/days` (10 days in one call) and 8 `forecast/hours` pages (24 h
  each). `forecast/days` is requested first; the hour pages follow only when a day from today through
  the hourly horizon changed against the newest stored daily row (high or low ≥ 1 °F, day or night
  rain chance ≥ 10 points, a different condition, or a missing day), or the stored hours fall more
  than 24 h short of the horizon (`tail_short`) or were downloaded more than 24 h ago (`tail_old`).
  Otherwise the fetch is 2 calls, its daily lows are filed from the stored hours, and the stored hours
  that have not started are confirmed (`hourly_forecasts.confirmedAt`, below) rather than rewritten
  (`GoogleHourPaging`, gated on `tightSharedQuota`; logs `GOOGLE_HOURS_PAGES pages=0 reason=unchanged …`
  and `HOURLY_CONFIRMED rows=N`). A change in timing within a day that leaves the daily numbers alone
  waits for the 24 h ceiling. [Plan](../plans/261128-google-hour-pages-skip-when-daily-unchanged.md).
- Freshness uses one per-source, per-site LONG marker, not a forecast row's `fetchedAt`.
- Manual Refresh, source switches, location changes, and screen-on catch-up also use LONG when their
  own policy requests a forecast.
- On a charger, a forecast also comes due 45 minutes before the device is predicted to leave the
  charger (see [pre-unplug fetch](#pre-unplug-fetch)), and the overnight fetch that would be overwritten
  first is skipped.
- **A source the user reaches for stays within 1 hour on a charger, 2 hours at battery ≥ 70% off a
  charger, and 4 hours for Google either way.** Google is the one source with
  `WeatherSource.tightSharedQuota`: a small daily quota shared by every device, and the only
  provider that has refused requests (`ViewingRefreshPolicy.forecastStaleWhileViewingMs`,
  2026-11-28, 2026-12-11). Neither
  platform can tell what is on screen, so a screen coming on never fetches. Tapping a widget (Android),
  opening/focusing/interacting inside the popup or resuming with the popup visible after the daemon's
  post-wake catch-up settles (`DesktopViewingTriggers` / `WakeViewingGate`, desktop; source switches
  and window drags excluded), or opening Forecast Comparison or Observations (both) checks that one source,
  and past the limit forces a fetch of it alone (`ViewingForecastRefresh`; log `VIEWING_FORECAST`). "Last
  fetched" is the newest of the fetch marker and the source's last successful check. A refresh repaint or
  resize is not a tap, so it checks nothing. Any refresh a tap or click starts, a source switch or arrow
  included, shows the queued and completed messages; a tap that starts none shows nothing. A request
  blocks another for that source for 15 minutes, so a failing provider is not retried on every tap.
- Android Forecast Comparison also fetches the first visible source whose last 3 days still lack
  `daily_history` after a local recompute (`HistoryGapRefresh`; reason `history_missing_extremes_<SOURCE>`).
  That source alone, at most once per source per 5 minutes: only Settings → Refresh data refetches every
  source, and a gap the provider cannot fill would otherwise be re-asked on every load. Desktop has no
  automatic fetch here.
- A screen-on moves the next wake to the screen-on due time (Android `SCREEN_ON_FORECAST`). The desktop
  forecast loop re-plans on every screen wake, which has the same effect. Since 2026-11-05 screen-on and
  screen-off share the 10-hour interval, so this no longer moves the wake earlier; a source the user
  reaches for still refreshes within 1 hour on a charger, 2 hours off a charger (Google 4).
- Switching to a source fetches its forecast when it is at least 1 hour old on a charger, 2 hours old
  at battery ≥ 70% off a charger, otherwise 4 hours; Google 4 hours either way (`SourceToggleRefreshPolicy`; desktop
  `LAUNCH_REFRESH_CHECK reason=source_change`). A location change does not use this limit; see
  [Targeted and early refreshes](#targeted-and-early-refreshes).
- Adding, removing or reordering sources (in Settings or via Forecast Comparison's "Set API order")
  fetches nothing on either platform, even when a
  removal moves the display to the next source; only a shown source with no cache at all fetches
  (`SourceListEdit`, log `SOURCE_LIST_EDIT`). Android repaints; desktop restarts its loops on the new
  list without a launch fetch (`LAUNCH_REFRESH_CHECK reason=source_list_edit action=NONE`) and leaves
  a launch refresh already running alone.
- `SourceFetchGate` excludes sources not viewed recently from routine background work. Targeted user
  actions and on-demand hourly requests are separate from this background gate.

The previous LONG/SHORT design is documented only in dated performance investigations; it is not the
current behavior.

## Pre-unplug fetch

`shared/src/main/kotlin/com/weatherwidget/shared/util/PreUnplugFetchRunner.kt` owns the rule on both
platforms; each platform supplies a host (Android prefs + WorkManager + the clock app's alarm, desktop
file + forecast-loop wake, no alarms). A fetch ahead of an unplug is the only one a charger saves the
battery; a device that stays plugged in fetches at screen-on instead.

- `ChargeHistory` records every charge session of at least 15 minutes (exact power event, else the last
  charging sighting at most 45 minutes earlier) and every fired clock alarm, for 8 weeks.
- `UnplugPredictor` clusters unplug times of day (30 minutes apart at most) and judges each cluster's
  window by recency-weighted hit rate (half-life 3 weeks). A day is a hit when an unplug fell in the
  window and a miss when the device was charging at its start and stayed so; days off the charger count
  as neither.

| Evidence | Lookback | Active when |
|---|---|---|
| Weekly (same weekday) | 8 weeks | ≥ 2 hits and rate ≥ 0.5 |
| Daily (weekdays or weekend days) | 21 days | ≥ 4 hits and rate ≥ 0.5 |
| Clock alarm (±30 min of its time) | 8 weeks | Beta(1, 1) mean of "unplugged within 90 min" > 0.5 |

- The prediction is the earliest active candidate within 14 hours: a pattern's earliest observed unplug,
  or a trusted alarm plus its earliest learned follow. A bare alarm with no history predicts nothing.
- The check is armed 40 minutes before it (45-minute lead, 5 minutes of slack); the cadence fetches only
  if the last fetch is at least 3 hours older than the predicted unplug.
- Logs: `UNPLUG_RECORDED`, `UNPLUG_PATTERNS` (daily), `PRE_UNPLUG_FETCH` (armed/cancelled; Android also
  `action=alarm_changed` per alarm broadcast), `PRE_UNPLUG_OUTCOME` (hit with minutes early/late, miss,
  unknown). The sync reason is `pre_unplug`.

## Background wakes (both platforms)

Both platforms wake when the next fetch is due, from the shared `ForecastSchedule`: the earliest
`ForecastHorizonCadence` due time across the background sources (including the pre-unplug lead),
floored at 1 minute, 15 minutes after a failed fetch, and capped at 24 hours (`MAX_SLEEP_MS`, the longest
forecast interval — a backstop for a planner bug, not a poll).

- **Desktop:** the forecast loop sleeps on it (`FORECAST_LOOP_SLEEP`). Power-tier changes (UPower, or
  the daemon's 5-minute charger sighting if the monitor is dead), screen wakes, resume and network
  restore wake it sooner.
- **Android:** every full sync enqueues one delayed `due_wake` sync at the planned wake
  (`WidgetWorkScheduler.enqueueDueWakeSync`, logged `FORECAST_DUE_WAKE`; append rather than replace
  while that work is running). With none pending (after an install or upgrade), a current-temp run plans
  one (`trigger=missing`). The periodic worker is a 24-hour backstop (`periodic_1440m`). A screen-on
  with no viewed source past its limit brings the due-time sync forward to the 4-hour screen-on due
  time (`SCREEN_ON_FORECAST outcome=replanned`).
- **Android start:** a widget update that finds the forecast stale queues one delayed sync
  (`WidgetStartupCoordinator`, `reason=on_update_stale`), so an install or emulator start fetches
  without waiting for the planned wake.
- Duties that ride a full sync (NWS gap fill, daily-history upkeep, snapshot prune) are once-a-day or
  idempotent and run on the next fetch; the battery location floor stays in the 45-minute
  opportunistic job, which still runs when it no longer fetches.

## Current observations and temperature

`shared/src/main/kotlin/com/weatherwidget/shared/util/CurrentTempCadence.kt` governs the displayed
source's current-temperature/recent-observation fetches:

| Power | Screen on | Screen off | Screen off, notification watch armed |
|---|---|---|---|
| Charging | 10 minutes | 60 minutes | 30 minutes |
| Battery ≥ 70% | 20 minutes | None | 45 minutes |
| Battery 66–69% | 45 minutes | None | None |
| Battery ≤ 65% | None | None | None |

The screen-off watch column applies whenever either one-shot notification watch under Settings →
Notifications is armed (`DominantTempWatch` or `RainStartWatch`; Android
`WidgetStateManager.hasAnyNotificationWatchArmed`, desktop `DaemonRuntime.anyWatchArmed`).
The dominant-station watch (`:shared` `DominantTempWatch`) records its
baseline **when the switch is turned on**, from the reading on screen
(`DominantTempWatch.primeBaseline`; Android `DominantTempChangeNotifier.primeBaseline`, desktop UI
`DominantTempWatchStore.primeBaseline`). Each later observation fetch compares against it and fires
once. Only when no station was usable at arm time does the first post-fetch check record the
baseline instead (log `DOMINANT_TEMP_WATCH ... origin=arm` / `arm_no_baseline`).
The rain-starting watch (`:shared` `RainStartWatch` / `RainStartWatchRunner`) likewise primes at
arm time (`primeOnArm`; Android `RainStartNotifier.primeOnArm`, desktop UI `DesktopRainStartWatchHost`),
setting `waitingForDry = true` if qualifying rain (`RainNow.Level >= LIGHT`) is already falling so
an ongoing shower does not immediately fire; it evaluates after observation fetches, post-publish
radar enrichments, 5-minute `RadarWatch` ticks, and manual `UserRadarRefresh` checks (log
`RAIN_START_WATCH ...`).

**Interaction-triggered actuals refresh (`ViewingActualsRefresh`, both platforms; [plan](../plans/261206-unified-battery-viewing-actuals-refresh.md)):**
When the user actively interacts with the widget or opens Forecast Comparison / Observations (Android widget taps and screen opens; desktop panel clicks, popup/screen opens, and launch/source/location observation catch-ups), the **viewed source alone** refreshes its actuals feed at the current site (`ActualsFeedPolicy.feedFor`) silently without adding any background wakes (`ViewingRefreshPolicy.actualsStaleWhileViewingMs`; log `VIEWING_ACTUALS`):

| Power | Interaction actuals staleness threshold | Scope |
|---|---|---|
| Charging | 10 minutes | Viewed source only |
| Battery ≥ 70% | 20 minutes | Viewed source only |
| Battery 36–69% (> 35%) | 60 minutes | Viewed source only |
| Battery ≤ 35% | None | — |

A request blocks another for that actuals feed for 15 minutes (`ViewingRefreshPolicy.ACTUALS_RETRY_COOLDOWN_MS`, keyed by resolved `feedId` via `ViewingActualsRefresh.Host.feedIdFor`), so a failing provider is not retried on every tap and rapid toggles across sources borrowing the same feed (e.g. Tomorrow.io, OWM, Silurian, WeatherAPI borrowing NWS) issue one actuals refresh rather than one per display source. Freshness is likewise tracked per actuals feed and quantized site (`FetchMetadata.getLastCurrentTempFeedSuccessTime` on Android; `OBS_FEED_FETCH` / `observations.fetchedAt` on desktop), so sources sharing a feed share both freshness and cooldown while switching to a different feed refreshes it when stale. Desktop's `presence:return` (returning from away, without a panel click) follows `CurrentTempCadence.screenOnCatchUp` (10 min charging, 20 min ≥ 70%, none < 70%) to match Android's screen-on catch-up. Android's > 4 h stale-forecast tap check (`RefreshScheduler.refreshIfStale`) also targets the viewed source alone and skips its current-temp enqueue at ≤ 35% battery.

Nobody sees a screen-off reading: a screen-on fetches when the last one is a full screen-on interval
old (charging ≥ 10 minutes, battery ≥ 20 minutes) and otherwise re-plans the loop so its next run is
that interval after the last fetch (`CurrentTempCadence.screenOnCatchUp` → `SCHEDULE`; a pass chosen
with the screen off would otherwise wait out its 60 minutes with the screen on), and history is refilled (NWS gap fill; every forecast fetch takes
Tomorrow.io's last 23 hours). The armed one-shot notification is the exception. The opportunistic
45-minute band never fetches on a charger (the loop covers it).

An unplug the app did not hear is placed at the last charging sighting if it is within the screen-off
charging interval plus 15 minutes (`ChargeHistory.MAX_ESTIMATE_GAP_MS`); a screen-on is a sighting too.

Android's delayed current-temp loop work keeps its `CONNECTED` constraint: JobScheduler lifts the
background network block (`blockedReasons=0x40`) for a running job only when the job declares one.
While Samsung Freecess has the app frozen (`blockedReasons=0xc0`, OEM deny), the job cannot become
ready until something unfreezes the app; the screen-on `UiTickWorker` does that every ~2 minutes.

Android uses charging WorkManager, battery screen-on alarms, and an opportunistic JobScheduler band;
desktop uses its observation loop. The desktop loop counts each wait from the last observation fetch
(`CurrentTempCadence.remainingMs`) and re-plans on a wake: the ScreenSaver D-Bus unblank, a screen
off → on edge seen by the 60-s presence read (`DesktopPresence`; the only signal when a monitor leaves
DPMS standby without a lock), or a plug/unplug. Each plan logs `OBS_LOOP_PLAN screenOn=… intervalMin=…
waitSec=… [wake=…]` to `app_logs`. A loop restart (every source switch or settings save) keeps that
deadline: the restarted loop waits for its launch refresh (at most 2 min, logged as `OBS_LOOP_START`),
then counts from the last observation fetch, never from the restart. Screen-on catch-up fetches only when the relevant observation age
and battery policy permit it. Other enabled sources follow `NonPrimaryObservationPolicy`, not the
displayed source's table.

Each `CurrentConditionsRun` that passes its freshness gate also reads the NWS radar mosaic once
around the site for the header's rain-now teardrops (`RadarNowSampler.refresh`; one WMS `GetMap` PNG to
`opengeo.ncep.noaa.gov`, the Radar view's host; none outside NWS coverage) and refreshes nearby Aviation
TAFs when due (`TafRefreshRunner`, `AviationWeatherApi.fetchTafs` over the `~39 km`
`AviationWeatherBbox.forLocation` box into `AndroidTafStore` / desktop `FileTafStore` at
`~/.cache/weather-widget/taf-cache.json`; contract `TafStoreContract`;
`plans/261217-aviation-taf-fog-lift.md`). On interactive and loop observation paths on both platforms
(`onEnrichmentsReady` in `CurrentConditionsRun`; desktop `DaemonRuntime`, Android `WeatherWidgetWorker`),
radar and TAF run **in parallel after the new actual temperature is published/painted** (on Android via
`SyncDispatcher` background-priority threads) and trigger a follow-up publish/repaint only if either
changes stored data — so slow NOAA GeoServer or TAF calls never hold back actual temperature
(`plans/261218-desktop-fast-actual-temp-after-resume.md`). TAF cadence: **45 min** while active fog or
low overcast is observed (`ActiveFogLift.hasActiveFogOrLowStratus`), **3 h** when clear/idle, and
**15 min** backoff on transient failures while keeping the stored snapshot (used as an NWS-only fallback
in `ActiveFogLift` / `TafLiftResolver`, see [ARCHITECTURE.md](ARCHITECTURE.md)). The radar image is
21×21 px over ±10 km of the site's quantized point, decoded in `:shared` (`SmallPng`) and read by
`RadarArea`: the site's value is the strongest echo within 2 km, and `areaEcho` says whether any echo is in the
image. `radar_frames` stores the same site value, so the header icon and the daily radar labels agree.
Because both reads query the same ±2 km quantized `RadarArea`, a successful live read is stored directly
and never overridden by an older stored `radar_frames` row (`plans/261203-radar-refresh-live-priority-and-user-trigger.md`);
only when the live `GetMap` fails (e.g. a NOAA timeout) does a fresher history frame fetched in the same
pass fill in (`fromFrame=true`, keeping the frame's own time). The refresh stores its result once. It
follows the run's cadence; a changed rain level or drop count (`Refresh.changed`) bumps `StoredDataVersion`
and logs `RADAR_NOW` (`drops=… wasDrops=…`), a failure `RADAR_NOW_FAIL`. A sample counts for 25 minutes,
the 20-minute screen-on battery interval plus slack. Every run that stamps the gate samples: desktop's
`DesktopWeatherRepository` defaults to its `DesktopWeatherService`'s sampler, so the daemon's non-primary
side runs cannot consume the gate and skip the next run's sample
(`plans/261129-rain-now-station-hourly-amount.md`).

**Radar watch** (`RadarWatch`, both platforms; `plans/261130-rain-now-misses-real-rain.md`): while the
screen is on and the last read saw an echo within 10 km, a radar-only read every 5 minutes. It rides
existing screen-on ticks and adds no schedule: desktop's daemon 60-second presence loop while not away
(a changed level or drop count pushes the UI repaint), Android's screen-on `UiTick` before its repaint.
It logs `RADAR_NOW reason=radar_watch` on a level or drop-count change.

**User-triggered radar refresh** (`UserRadarRefresh`, both platforms;
`plans/261203-radar-refresh-live-priority-and-user-trigger.md`): tapping Refresh on the widget/popup,
Settings, Forecast Comparison, or a throttled Observations screen also fires a free, non-blocking NOAA
radar check — even when forecasts are 10-minute throttled or already up to date. It has its own
2-minute throttle (`UserRadarRefresh.THROTTLE_MS`, counted from `RadarNowSample.checkedAtMs`, matching
NOAA's ~2-minute frame cadence) and single-flight protection so slow NOAA timeouts never delay or fail a
forecast refresh. On Android it runs on `@ApplicationIoScope` (`AndroidUserRadarRefresh`) and enqueues a
UI repaint on change; on desktop the UI sends `FetchRequest.Kind.RADAR` to the daemon, which pushes a
data update and `WidgetHeader` re-reads `radar-now.txt` immediately via `dataUpdateCount`.

The same run then fills `radar_frames` (`RadarNowSampler.fillHistory`): one `GetCapabilities` lists
NOAA's frames (about two hours, every ~2 minutes), and one `GetMap` with `time=` reads each frame
a full 10 minutes after the newest stored one, three at a time. It then marks wet frames of the last
26 hours that an NWS station within 25 km confirms: a rain report or a measured amount, traces
included, within an hour (`RadarRain.corroboratedFrameTimes`). A run with wet or newly confirmed frames
logs `RADAR_HISTORY` at DEBUG and bumps `StoredDataVersion`; failures log `RADAR_HISTORY_FAIL`. Radar
that fell between runs more than two hours apart is lost: desktop on a charger never has such gaps, but
Android on battery with the screen off does. Only NWS radar coverage is sampled. What the frames show is
under [Rendering and interaction](ARCHITECTURE.md#rendering-and-interaction)
(`plans/261129-radar-observed-rain-history.md`).

A forecast fetch never carries station observations or a current reading: NWS's is the forecast only
on both platforms (`NwsForecastReply`). Desktop's full refresh adds the shared
`ActualsFeedPolicy.fullRefreshFetch` observation pull for the displayed source's feed — NWS displaying
itself included — taking the recent window when stored rows reach the last hour and the week only on a
real gap. Routine `recentOnly=true` NWS cycles (`NwsStationBundles`, both platforms) fetch each station's
CDN-cached `observations?limit=20` batch once (`NwsApi.getRecentObservationsResult`) and reuse those rows
to satisfy both `latest` and the 90-minute `RECENT_WINDOW_MINUTES` window whenever the batch covers the
window (or returned `NoData`/`Failed`), avoiding a duplicate uncacheable `?start=&end=` origin request
(`plans/261218-desktop-fast-actual-temp-after-resume.md`). Every valid row from the batch within the
3-day `NwsGapFillRun.BACKFILL_DAYS` horizon is retained (not trimmed to 90 min), healing multi-hour
sleep/Doze gaps for free while still triggering stale-station web fallback (`plans/261220-shared-hourly-observation-gap-backfill.md`); only `recentOnly=false` pulls or hyper-dense
stations whose oldest row in `limit=20` is still newer than `windowStart` issue `?start=&end=`. Both platforms resolve NWS observation stations through the shared 24-hour site-keyed cache
(`NwsStationDiscovery`, keyed by `LocationMatch.quantize`; SQLite `station_cache` on desktop,
`weather_prefs` on Android), skipping `/points/` on cache hits and falling back to an expired entry
(`NWS_STATION_CACHE_STALE`) if `/points/` or `/stations` fails.

The station network a source can borrow (METAR) sizes its routine pull from the gap since
the newest row stored for that feed at the site, plus a 30-minute margin, between 2 and 24 hours; with
nothing stored, or a gap of a day or more, it asks for the whole day (`MetarFetchWindow` in whole hours
for Aviation Weather's `hours=`). A switch of a source's actuals to
METAR therefore pulls 24 h on its first observations-only refresh, and a wake after a long sleep fills
the sleep. Full refreshes (desktop's recovery pull, Android's full sync) always take the whole day
(`plans/261121-metar-gap-fetch-window.md`). Logged as `BORROWED_METAR_FETCH hours=…` (desktop console) and
`METAR_OBS_STORED hours=…` (Android).

Recent NWS station history is filled by the shared `NwsGapFillRun` daily pass. Every trigger enters
through `NwsGapFillRun.dailyForSources` — Android's inline full sync, the post-sync tail of every
paint-first sync on both platforms ([Forecast sync order](#forecast-sync-order)), and a user Refresh on
both platforms (desktop Settings → Refresh before its publish; Android's widget Refresh on fresh data
enqueues it alone as `WORK_NAME_HISTORY_GAP_FILL`, since a stale tap's sync runs it already). That entry owns the source gate: it runs when any visible source takes its
actuals from NWS (`ActualsFeedPolicy.requiresFeed`), not only the displayed one. Once per device boot
and site, it first reconciles the NWS station rows with the stations' own METARs
(`NwsGapFillRun.reconcileOncePerBoot` → `reconcileMetars`): one Aviation Weather
request for the nearest five METAR stations' last 72 h, storing as `api=NWS isWebFallback=1` every report
no NWS row has for that station and time, then recomputing those days. It logs one
`NWS_METAR_RECONCILE stations=… fetched=… added=… days=…` line (`unreachable=true` on failure, after which
the pass continues). This fills a hole in one station while others reported, which the merged need check
below cannot see (`plans/261117-nws-station-rows-reconciled-with-own-metars.md`). The boot is Android's
`Settings.Global.BOOT_COUNT` or Linux's `/proc/sys/kernel/random/boot_id`; the boot that last
reconciled each site is kept in the `nws_metar_reconcile_boot` preferences on Android and in
`<database>.metar-reconcile-boot` beside desktop's database. Every pass reconciles until a boot is
marked done, which needs an answered reconcile at least 2 h (`RECONCILE_SETTLE_MS`) after boot, since NWS
adds reports 60–80 min late. That pass logs `NWS_METAR_RECONCILE boot_done boot=… site=…`, and later
passes in the same boot skip it. One reconcile runs at a time per process, so a pass that overlaps another
(a Refresh during a full sync) waits and then sees the marker (`plans/261117-metar-reconcile-once-per-device-boot.md`). The pass itself runs
only when day−2, yesterday or (from 02:00) today has no NWS `daily_history` row, a past day's NWS rows
stop before 14:00 (`pastDayLacksAfternoonCoverage`), or a day's official-station rows leave a hole of
over 75 min (one hourly METAR cycle plus a late report), today counted up to now (`dayHasOfficialGap`,
so a wake after a night asleep refills the night even though personal stations covered it through the
Synoptic fallback and the wake fetch stored a few stray official rows); then it asks up to five
stations, nearest first, for the last 3 days and stops once every needed day is complete. Apart from a
boot's reconcile, a complete week makes no request. When a station's api.weather.gov history is stale (newest report over 60 min old,
first five stations), its web fallback asks Aviation Weather for that station's METAR reports over the
window (`NwsMetarHistoryWeb`, one request, at most 72 h), else NWS's latest-METAR text file (one report).
The recovered reports join the API rows as `api=NWS isWebFallback=1` for times the API lacks; an API row
keeps its own time (`plans/261117-today-fog-stale-forecast-and-nws-metar-history-fill.md`). Until then the
fallback returned only the newest report, so a stale nearest station left its hours to a farther one. Logs, identical on both platforms: one `NWS_DAILY_BACKFILL_RESULT
reason=… need=… rows=…` line per run plus the per-station `NWS_DAILY_BACKFILL_*` lines.
Hourly observation gap detection and repair are shared across both platforms
(`:shared` `HourlyObservationBackfillPolicy`, `HourlyBackfillGate`, `HourlyBackfillWindow`, and
`NwsGapFillRun.recent`; logged `OBS_HOURLY_BACKFILL_*`; `plans/261220-shared-hourly-observation-gap-backfill.md`).
It runs on Android's widget/graph renders and asynchronously after desktop's fast actual-temperature
publish (wake/launch `OBSERVATIONS`/`NONE`, catch-up, and `obs_loop` via `DesktopHourlyBackfillCoordinator`),
checking the 72 h window for missing rows, singleton stations, > 45 min trailing gaps, > 75 min
interior gaps, uncovered start of today, official-station holes (`official_gap_min` /
`official_latest_gap_min` > 75 min, `official_day_start_uncovered`, so dense personal/RAWS rows cannot
hide a missing official station), and cloud-series breaks. Lookback is sized to the gap's age plus a
2 h margin (`HourlyBackfillWindow`: `ceil(gapAgeMin / 60) + 2` h, clamped to `3..72` h; empty sites
keep 72 h), gated by a 30-minute per-site attempt cooldown (`HourlyBackfillGate`). On Android, while
`ENQUEUED` (never `RUNNING`), each widget interaction pushes its start out by 20 s up to a
90 s cap (`BackfillDeferralPolicy`, logged `OBS_HOURLY_BACKFILL_DEFERRED`), and it yields at start if a
user-initiated forecast sync is active; on desktop it skips when `DesktopPostSyncTail` is already
pending/running and coordinates its site cooldown with `NwsGapFillRun.dailyForSources`. A paint-first forecast sync defers its observation fill and actuals
recompute to a debounced tail; see [Forecast sync order](#forecast-sync-order). `PriorDayCloudRun` runs asynchronously off the forecast-paint critical path on both
platforms (enqueuing a UI repaint on Android only when new rows are stored). A fill that never reached NWS —
station lookup failed or every station failed, not an answered-but-empty one — retries on the shared
`ObservationBackfillRetryPolicy` (10 s → 1 m → 4 m): Android as delayed worker requests, desktop as coroutine
delays, stopping if the site changes (`OBS_HOURLY_BACKFILL_RETRY` on both).

Interpolating a current temperature from cached hourly rows is a UI operation, not a network fetch.
Repaints can therefore be more frequent than observation requests without changing provider usage.

## Forecast sync order

<a id="targeted-forecast-syncs"></a>`:shared` `ForecastSyncOrder` decides what runs between a sync's fetch and
its paint, logged once per fetch as `SYNC_ORDER trigger=… order=… reason=…`
(`plans/261128-shared-forecast-sync-order.md`, `plans/261128-uniform-forecast-sync.md`). Each platform
supplies facts about the request and one fact read **when the sync runs**: whether someone is looking
(Android: screen interactive; desktop: screen on and not away). That fact is never stamped onto queued
work: a screen-on label on Android's due wake was lost whenever an earlier wake was already planned.
Android has one sync path (`FullSyncPipeline`); every desktop forecast fetch goes through
`DaemonRuntime.runForecastSync` (`DesktopSyncRequest`; `DesktopForecastFetchGuardTest`).

| Precedence | Trigger | When | Order |
|---|---|---|---|
| 1 | `user_location_change` | setup-screen change / picker move | paint first |
| 2 | `user_targeted` | forced fetch of one source: toggle, viewing-stale tap, tap to refresh, popup/CLI refresh, source switch, source retry | paint first |
| 3 | `user_all_sources` | Settings → Refresh data (Android `KEY_ALL_SOURCES`; desktop `observationWindow = true` and its other-sources pass) | inline |
| 4 | `watched` | any other sync while someone is looking: cadence, due wake, desktop startup / resume / network | paint first |
| 5 | `routine` | the same with nobody looking | inline |

**Inline:** fetch → observation fill (NWS history, METAR) → actuals recompute → one paint. Desktop's
Settings Refresh fills NWS history before its single publish, as Android does.

**Paint first:** the rest of this section (`:shared` `TargetedForecastSyncRun`,
`plans/261123-shared-targeted-sync-paint-then-tail.md`, `plans/261123-targeted-sync-tail-parity.md`). A
location change's "Getting weather for {place}…" banner ends at the paint (`LOCATION_FETCH_PENDING
action=banner_cleared reason=forecast_painted`); Android's location sync used to backfill a new site's
history first, 52 s of a 69 s sync on 2026-11-28 (`plans/261128-location-banner-clears-at-forecast-paint.md`).
A one-source refresh asks the tail for that source; a location change or a desktop launch refresh asks for
every visible source. Desktop's resume used to publish, then pull the NWS window inline with its own retry
loop; the tail's fill and its unreachable retry replace both.

1. **Fast path:** fetch (with only non-blocking `SourceFetchTable` follow-ups such as async
   `PRIOR_DAY_CLOUD`; actuals follow-ups `WEATHER_API_HISTORY` and `NWS_STATION_ACTUALS` are deferred to
   the tail via `SourceFetchTable.FollowUp.deferOnPaintFirst`, and `RoomWeatherApiHistoryHost.store` stores
   observations without an inline extremes recompute, matching desktop), then `DailyHistoryRun.afterFetch`
   (the rain-chance freeze must see every fetch), then the paint from cached actuals, then a tail request
   (`TARGETED_SYNC stage=painted|tail_scheduled [followUps=…]`). On Android, concurrent callers whose
   forced fetch coalesces under `ForecastRepository.syncMutex` (`NET_FETCH_COALESCED`) wait on the owner's
   `:shared` `FetchPaintCoalescer.PaintSession` instead of repeating DB loads and full-widget repaints,
   logging `SYNC_PAINT_COALESCED` and announcing their own source-scoped refresh notice once the owner
   paints (falling through to paint if the owner fails or cancels). On Android the run returns here, so a
   source's next forced sync starts at once.
2. **Tail** (`POST_SYNC_ACTUALS_RUN` / `_RESULT changed= ms=`): serves the requested sources plus every
   visible one, with `:shared` owning every step:
   - any deferred `SourceFetchTable` actuals follow-ups (`WEATHER_API_HISTORY`, `NWS_STATION_ACTUALS`,
     carried through WorkManager `Data` on Android and `DesktopPostSyncTail` on desktop; scheduled even
     after a failed `PAINT_FIRST` NWS fetch because `NWS_STATION_ACTUALS.afterFailedFetch = true`);
   - the NWS history fill (`NwsGapFillRun.dailyForSources`); when NWS is unreachable, the runner re-arms
     the tail on `ObservationBackfillRetryPolicy` delays (10 s → 1 m → 4 m, logged
     `OBS_HOURLY_BACKFILL_RETRY reason=post_sync_actuals`);
   - `StationNetworkRefreshRun` (METAR, both tiers, deep 24 h window);
   - `DailyBlendRecomputeRun.range(today − MAX_DAYS_BACK .. today)` plus platform repairs and upkeep;
   - one repaint only if the `daily_history` rows in that window changed. A failed step logs
     `POST_SYNC_ACTUALS_FAIL` and the rest still run.
3. **Debounce:** the tail runs 12 s after the newest request of a burst, never more than 60 s after the
   burst's first, so `Google → Meteo → Silurian` costs one tail. Nothing is replaced or cancelled
   (AGENTS.md rule 6): a pending tail is kept and re-arms itself for the rest of the 12 s when it comes due
   early (`POST_SYNC_ACTUALS_DEFERRED reason=settling`); a request while one runs queues one more after it.
4. **Yield:** a tail that comes due while any user-forced sync runs or within 5 s of a user interaction
   (Android widget tap; desktop fetch request or source switch) re-arms 20 s later
   (`POST_SYNC_ACTUALS_DEFERRED reason=busy`), for at most 90 s.

The timer is the only per-platform part: Android's `weather_widget_post_sync_actuals` unique work (`KEEP`,
or `APPEND_OR_REPLACE` behind a running tail), desktop's `DesktopPostSyncTail` coroutine in the daemon.

## Targeted and early refreshes

A day tap or graph navigation can request missing hourly coverage through `HourlyOnDemand` rather
than forcing every source to sync. Only this site's stored rows (`LocationMatch.sameSite`) count as
covering a day or as a recent fetch, on both platforms — the view shows the site's rows, so a nearby
town's rows in the read box must not skip a fetch. Coverage counts the hours the view draws, not the
whole day: ≥2 distinct hours of the shown source inside the view, or every view hour when the view
shows fewer (a one-hour edge sliver, e.g. WIDE at 3 PM ending on tomorrow's 00:00, needs only that
hour) (`NoHourlyChecker.hasHourlyForDay`;
a tap judges `DayClickResolver.dayTapView`, WIDE around noon). A tap on a day no fetch can cover stays
on the daily view under "No hourly forecast for {day} — data ends …" (`DayTap.Outcome.NoData`); a
fetchable day opens empty under "Fetching…". An hourly view of future hours the source has no data for,
reached by panning, draws the same text on the graph once any banner with it clears
(`NoHourlyChecker.emptyViewDay`; `HOURLY_EMPTY_NOTICE`; `plans/261115-hourly-empty-window-message.md`).
<a id="source-banners"></a>**Source banners follow the displayed source** (both platforms; :shared `SourceBanner`;
`plans/261128-source-banners-follow-displayed-source.md`). A banner that speaks for one source — these
no-hourly banners and that source's refresh notices ("Silur refreshed") — records its owner and is drawn
only while that source is displayed; a source-neutral one ("Getting weather for {place}…", Settings'
all-sources refresh) shows under any source. Judged at draw time (Android
`WidgetStateManager.getShownTransientMessage`, desktop `RefreshNoticeState.textFor`), so every way the
source changes hides it at once; switching back within its lifetime shows it again. A hidden banner does
not make the slot "busy" for the new source's notice. An on-demand hourly fetch that completes after a
switch shows nothing and drops its "Fetching…" (Android `CLICK_DAILY_NO_HOURLY … superseded
source_switched`; desktop's no-hourly state is keyed on the displayed source). Hidden banners log
`SOURCE_BANNER_HIDDEN` at VERBOSE.
User Refresh, source switches, history-specific refills, and
location changes have their own targeted scope. These paths do not make routine forecast cadence
equivalent to "fetch everything on every interaction."

<a id="tap-forecast-refresh"></a>**A tap's one-source forecast refresh runs in-process at once** (both platforms; `:shared`
`TapForecastRefreshRun`; `plans/261130-tap-forecast-refresh-survives-samsung-job-stop.md`,
`plans/261222-tap-forecast-refresh-survives-freecess.md`). The widget's
Refresh, a source toggle onto a stale source, and a viewing-stale tap start the forced fetch of that source
on `UserRefreshRunner` (Android: the worker's own `FullSyncPipeline`, `SYNC_START … inline=true`; desktop:
the daemon `FetchRequest`). One fetch per source at a time: a second tap on a source still fetching shows
"in progress" and starts nothing; taps on different sources never wait on each other. Each logs
`TAP_FORECAST_REFRESH source=… reason=… phase=start fallback=…`, then `phase=done|failed ms=…`.
Android also arms an immediate (`TapForecastRefreshRun.FALLBACK_DELAY_MS = 0`), expedited (API 31+)
`NetworkType.CONNECTED` WorkManager lease/retry of the same source under that source's own unique work
(`weather_widget_forced_<SOURCE>`, `KEEP`, input `tap_fallback`). Enqueuing it during the tap while the
process is unfrozen and `CONNECTIVITY`-satisfied lets `SystemJobService` bind within milliseconds and keep
the process out of Samsung Freecess with network access (`blockedReasons=0x40` lifted) after `goAsync()`
releases (holding `goAsync()` would serialize subsequent taps in AMS, and a delayed `CONNECTED` job
deadlocks once Freecess freezes the UID with `blockedReasons=c0`; Fold 7 2026-12-22). Because
`TapForecastRefreshRun.request` registers `inFlight` before arming the worker, the worker immediately
awaits `TapForecastRefreshRun.awaitInFlight` (before `deferForStartupCooldown`, with zero DB/network work)
and exits as soon as the inline fetch succeeds (`phase=fallback_skip cause=inline_succeeded`), or falls
through to retry if it fails. Otherwise it ends at once if the source was already fetched since the tap
(`phase=fallback_skip cause=satisfied`), and runs the forced sync if not (`phase=fallback_run`, e.g. the
process was killed mid-fetch). A non-stalled worker already waiting or running for the source is kept;
one the system stopped and never restarted (`ENQUEUED` with an attempt counted and a stop reason set,
never `RUNNING`) logs `FORCED_SYNC_STALLED` and is replaced with a fresh immediate expedited request
while the tap's in-process fetch runs anyway. On the Fold 4 (2026-11-30) Samsung's Olaf restriction
stopped the head of the old shared chain (`stop_reason=11`) and three later source taps sat `BLOCKED`
behind it while their notices said "queued".

A user location change (setup screen / location picker / previous-location toggle) shows the new site's
cached graph at once when it has one. A move is not a look: on both platforms only the background cadence
refetches on a move, and a later look applies the viewing limit above (user, 2026-11-28). Android never forces a location-change sync: each source fetches only when its own cadence says it
is due at the new site (per-site markers). A site with nothing to draw has no hourly fetched there within a day,
which every cadence (at most 24 h) makes due. On desktop the
displayed source is refetched only when that site has nothing to draw or its forecast **at that site** is
past the background cadence (`LocationChangeRefreshPolicy`, `ForecastHorizonCadence.intervalMs`;
log tag `LOCATION_CHANGE_REFRESH … staleAfterMs=<cadence>`); otherwise the launch check refreshes observations as usual.
On desktop the daemon's `.config-changed` launch refresh is the only fetch for a picker move; the window sends
none. It records `LOCATION_REFRESH_RESULT site=… ok=…` and pushes an `L` byte on `ui-notify.sock`
(`DesktopLocationRefreshResult`). A window showing the interstitial or the banner waits up to 150 s for a
result for its site recorded since the pick, then shows the place's failure message if the result failed or
none came (`plans/261121-location-change-honours-fresh-cache.md`).

### Climate normals (future-day fallback)

Normals are site data, kept for the current site only ([retention](data-pruning.md)), so a return to a
site after a visit elsewhere has none even when its forecast is fresh. `:shared`
`ClimateNormalsRun.ensureForSite` owns when they are warmed and what follows, on both platforms:

- **When:** on **every routine refresh** (full syncs and current-conditions runs) and every site change,
  **in parallel with** that run's fetch and paint, never before them:
  - Android: every network-allowed `FullSyncPipeline` run and every non-blocked `handleCurrentTempOnlyWork`
    run, as a child coroutine, so the worker finishes after it (non-primary and observation-backfill runs
    stay excluded);
  - desktop: every daemon launch refresh (launch, resume, location change, source change) and every
    current-conditions tick (observation loop and catch-up).

  Neither a forecast fetch nor a sync waits on the archive.
- **Cost & retry:** cache-first, so a settled site costs one database read. Single-flight per process
  keeps overlapping settles to one Open-Meteo archive request. A failed fetch (`CLIMATE_WARM_FAIL`) is
  retried on the next routine refresh (following the cadence tables above, with no dedicated timer,
  backoff, or cooldown).
- **After:** newly cached normals call the host's `onNormalsCached` and log
  `CLIMATE_REPAINT key=… reason=…`. A failing hook logs `CLIMATE_REPAINT_FAIL`.
  - **Desktop:** reloads, publishes, and notifies the UI process, only while that refresh's site and
    source are still displayed.
  - **Android:** bumps `StoredDataVersion` and enqueues a paint-only repaint
    (`WidgetWorkScheduler.enqueueUiRepaint`, `APPEND_OR_REPLACE`).

See `plans/261122-climate-normals-warm-and-repaint-shared.md`.

#### Climate normals in daily columns

One shared rule per step, both platforms (`plans/261124-partial-high-days-shared-row-choice-claude.md`):

- **Row per date** (`DailyColumnSource.chooseRow`; Android `DailyViewHandler.buildWeatherByDate`):
  today … today+2 show the display source's row only. Later dates show the display source's row
  when it has a low; otherwise a complete `GENERIC_GAP` (climate-normal) row; otherwise the source's
  row as it is.
- **Partial future rows** (`PartialForecastDays.fillPartialFutureDays`, at read time, never stored):
  - a real low and no high keeps the low and checks the same source's available hourly forecast for
    that date: if the hourly max is already warmer than the climate normal's high (`hourlyHigh > normal.first`),
    it uses `hourlyHigh` as a normal forecast high (`highIsClimateNormal = false`, climbing as later
    fetches arrive). Otherwise it takes the normal's high, `highIsClimateNormal`, whose bar's top
    half is green (`AdaptiveBarStrokes` `climateTopHalf`, `WeatherColors.CLIMATE_NORMAL_GREEN`),
    with the sky's clear/cloud/rain shares scaled into the bottom half. This covers every source,
    including NWS's last, low-only day (before 2026-11-24 drawn low-only);
  - a high and no low takes both values from the normal (`isClimateNormal`);
  - with no normals cached yet, a low-only day draws its low alone (`PartialForecastDays.isDrawableFuture`)
    until the normals repaint it.
- **OpenWeatherMap's partial days** (`OwmDailyCoverage`, `OpenWeatherMapApi`):
  the free `/2.5/forecast` is 40 forward-only three-hour slots from fetch time, so both ends of the
  batch are cut off at a different hour on every fetch (`OpenWeatherMapApi` uses published `main.temp`
  verbatim without stripping OWM's internal `temp_kf`). Every date (including today) is classified by its local slot hour span
  `[minHour..maxHour]` against the morning low (`minHour <= 6 && maxHour >= 5`, so no post-`06:00`
  fetch—including `06:00–06:59` in `01/04/07` PST/EST zones—can pass as `FULL`) and afternoon high
  (`15/16/17`, `minHour <= 17 && maxHour >= 15`) windows:
  - neither covered → `OMIT` (no row stored: the climate normal fills a cut-off last day; an
    earlier stored row stands for today on evening fetches);
  - morning low only (`maxHour` 05–14 on the cut-off last day) → `LOW_ONLY` (`highTemp` NULL,
    filled at read time, rain chance as parsed);
  - afternoon high only (`minHour` 07–17 on today after the pre-dawn low slot passes) → `HIGH_ONLY`
    (`lowTemp` NULL, so `SameDayExtremeCutoff` / `keptTodayLow` keep the stored morning low rather
    than replacing it with a post-`06:00` or evening minimum);
  - both covered → `FULL`.
  `OWM_PARTIAL_DAY date=… minHour=… maxHour=… action=…` (`:shared` `Log.d`) goes to logcat on
  Android and the console on desktop, not to `app_logs`. Similarly,
  `PartialForecastDays.todayForecastRange` only falls back to today's hourly max/min when the
  hourly series covers the corresponding diurnal window (`coversHigh` / `coversLow`), so a
  first-time post-`06:00` or afternoon fetch with no prior daily row never fabricates today's low.

### Interaction cache and the stored-data version

Android's widget interaction path (`DailyInteractionRenderer`) reads its daily rows, actuals,
snapshots and hourly through `WidgetInteractionCache`, kept 60 s per site, day, load window and
hourly source set, so a source switch never reads another source's hours. Its actuals come from the
same `DailyActualsStore.getDailyActualsWithLiveToday` (`:shared` `DailyActualsAssembler`) as worker
paints, so a tap draws the same today — live fog, gated low — as the refresh before it
(`plans/261111-tap-render-today-fog-shared-actuals.md`). Only the startup paint draws a provisional
today first ([the daily view's actuals read](daily-history-extremes.md#the-daily-views-actuals-read)). The hourly temperature graph, by contrast, always paints with its observation read, at startup and on every tap: an actuals-free first frame drew the past hours' forecast in the actual line's place and then swapped in the observed line, which read as a fake actual line (Fold 4, 2026-11-27). An entry also ends at the next stored-data write: the shared write runners (`ForecastPersistRun`,
`CurrentConditionsRun`, `NwsGapFillRun`) bump `StoredDataVersion` after they store rows, and
`VersionedTtlCache` (`:shared`) misses on any bump since the entry's load began. So the UI-only
repaint a screen sends after its fetch (History, Observations) draws the fetched rows, without each
sender having to clear the cache. Worker paints and user-initiated widget refreshes still clear it
outright. Desktop keeps no such cache; its windows reload on `dataUpdateCount`. The trace is
`STORED_DATA_VERSION reason=… version=…` at VERBOSE, off by default on Android
(`adb shell setprop log.tag.STORED_DATA_VERSION VERBOSE`); a cache reload shows as a non-trivial
`DailyInteractionRenderer … dailyDataMs=` on the repaint after a fetch.

### Unforced fetch throttle (Android, 10 minutes per source)

An unforced Android sync drops from its `ForecastFetchPlan` any due source tried at that site in the
last 10 minutes (`Plan.withoutRecentlyTried`; `FetchMetadata` stores each try, successful or not). The
limit is per source: fetching others never holds back one that is due. Held sources log
`NET_FETCH_THROTTLED sources=…`. Forced fetches and a site with no cached forecast skip the limit.

A forced sync of one source queues under its own unique work (`WidgetWorkScheduler.forcedWorkName`:
`weather_widget_forced_<SOURCE>`; untargeted forced syncs keep `weather_widget_one_time`), so it never
waits behind a sync for another source, and `KEEP` joins only a sync already forced for the same source.
Two forced fetches of one source that overlap coalesce under the repository lock
(`ForcedRefreshSatisfaction`). Missing-actuals refreshes force only the displayed source. Taps fetch
in-process first ([tap forecast refresh](#tap-forecast-refresh)). A stale-source tap's 30 s debounce
(`RefreshScheduler.refreshIfStale`) is per reason and source, so toggling NWS then Silurian refreshes both.

### User-initiated refresh throttle (10-minute limit)

User-initiated manual refresh triggers (Android widget tap-to-refresh, Settings "Refresh data",
Forecast Comparison refresh, Observations refresh, and Desktop UI refresh buttons) bypass routine
background cadence checks so that an explicit user tap can fetch immediately. However, a source's
forecast refreshes at most once every 10 minutes on both platforms (`UserRefreshThrottle`): a request is
refused when the source was refreshed by the user **or fetched by anything** (popup open, viewing refresh,
cadence, Settings → Refresh data) within 10 minutes. The fetch time is the later of the LONG-fetch marker and
the last successful check at the site on Android, the site's `FORECAST_LONG_FETCH` marker on desktop
(`DesktopWeatherDao.getLastSuccessfulFetch(source, lat, lon)`). The user-refresh time is per site too
(`UserRefreshStampKey`: source at the `LocationMatch`-quantized site). Freshness is always the displayed
site's: a fetch or a user refresh at the previous location never makes a source look fresh after a move, so Settings → Refresh data,
the launch check and the viewing refresh fetch what is stale at the new site
(`plans/261121-desktop-location-change-freshness-and-config-clobber.md`,
`plans/261122-user-refresh-stamps-per-site.md`). The Observations
refresh counts only its own user refreshes (observations scope); the forecast fetch time does not apply.

- **Throttled (< 10 minutes since the source's last user refresh or fetch)**:
  - Forecast network syncs and gap fills for that source are suppressed (the free 2-minute-throttled
    `UserRadarRefresh` still runs asynchronously).
  - A user-visible notice is shown (Android home widget / Fullscreen bottom-center pill, in-app
    `Toast.LENGTH_SHORT` on Settings/History/Observations, or Compose `NoticePill` / `RefreshNoticePill`
    on Desktop — all styled from `:shared` `NoticePillStyle` and resolved in one slot via
    `PopupNoticeSlot`; a notice naming a source shows only under it, see [source banners](#source-banners)):
    `"Not doing because last refresh was X minute(s) ago, and wait another Y minute(s) before asking for a refresh"`.
  - Logged with `USER_REFRESH_THROTTLED source=… elapsedMin=… waitMin=…` and `REFRESH_TOAST … none=RATE_LIMITED source=…`.
- **Settings → Refresh data applies the rule per source** (`SettingsRefreshAllSources.partition`): at the
  click it splits the usable sources into fresh (skipped) and stale (fetched), logged as
  `SETTINGS_REFRESH partition fetch=… skip_fresh=NWS(75s),…`. One fresh source never blocks the rest. A
  skipped source is skipped whole (its observations too); on Android it is passed to the worker
  (`KEY_SKIP_SOURCES`) and left to its normal cadence. When every source is fresh nothing is queued and the
  notice reads "Already up to date" (`REFRESH_TOAST … none=ALL_FRESH`).
- **Allowed (≥ 10 minutes or first user refresh for that source)**:
  - Last user refresh timestamp for that source at this site is recorded under its `UserRefreshStampKey`
    (`FetchMetadata` prefs on Android, in-memory `lastUserRefreshMsByKey` on Desktop). If a source's fetch
    fails, its user-refresh stamp is cleared (`FetchMetadata.clearLastUserRefreshTime` on Android;
    `lastUserRefreshMsByKey` removal on Desktop) so the user can retry failed sources without waiting 10
    minutes (a genuinely fresh source remains throttled by its last successful fetch time).
  - Immediate forced forecast sync and history gap fill are enqueued.
  - A three-second notice names the source and says the refresh is queued; another says how it ended
    ("NWS refreshed"). A failure names the fetched source, why, and how long until it is retried
    ("Meteo: Timed Out · retrying in 1 min" — a wait, `RetryWait`, not a clock time; "Couldn't refresh
    NWS" only when the reason is unknown). The persistent failure banner keeps the clock time below.
    Desktop's source-switch notice takes the fetched source from the daemon's `SWITCH_REFRESH_RESULT`
    row, not the source displayed when the fetch ends. The queued notice shows before the cache repaint, which
    can take seconds. Only Settings' Refresh data covers every source: when all succeed it says
    "Refresh complete"; on desktop, when one or more sources fail it surfaces them
    (`SettingsRefreshAllSources.outcomeText`, e.g. `"Refresh complete · Meteo: Timed Out · retrying in 20 sec"`
    or `"Refresh complete · Failed: Meteo, Tomorrow"`). Every other refresh request forces one source.
- **Data screens reload when stored data changes, on return and while open.** Settings → Refresh data starts
  on top of the screen that opened it, and slower sources (or a source retry a minute later) land after the
  user is back on it. Android's Forecast Comparison and Fullscreen (`FullscreenWidgetActivity`) remember the
  process's `StoredDataVersion` at each load (`StoredDataSeen.markLoaded`, before the read) and collect
  `StoredDataSeen.reloads()` while RESUMED: one reload on return if it moved while away (`trigger=resume`),
  then one per later write (`trigger=live`, not debounced, so each source or observation fetch shows as it
  lands). Paused under another screen, they do nothing. Each loader cancels its previous load, so a slower,
  older read never paints over a newer one. Each reload logs
  `SCREEN_RELOAD screen=<history|fullscreen> reason=stored_data_changed trigger=<resume|live>` at INFO.
  Fullscreen's 1-second schedule/age overlay ticks also re-read pref-backed next-fetch times via
  `AndroidFetchScheduleReader.refreshLight` (zero DB queries), covering the ~1 s gap between
  `CurrentConditionsRun`'s `StoredDataVersion` bump and `CurrentTempUpdateScheduler` writing the next
  charging-loop time. Source Error Details rebuilds itself (`recreate()`) and so reloads on return only.
  Weather Observations re-collects its Room flows when it returns to STARTED, and desktop windows reload on
  the daemon's data-updated signal.
- **Forecast Comparison also reloads when Settings changes the source list.** A removed source writes
  nothing, so the stored-data reload never fires for it (and an added one only once its first fetch lands).
  Each load records the enabled list; Android compares it on every resume, desktop keys its load on the live
  config's list. Add, remove or reorder reloads once in place (no "Loading…"), and a removed viewed source falls
  to the first enabled one (`ForecastComparisonViewLogic.sourcesChangedSinceLoad` / `sourceForList`). Logs
  `HISTORY_SOURCES_CHANGED_RELOAD from=<ids> to=<ids>` at INFO.
- **Passive events are exempt**:
  - Background periodic worker ticks, power connect/disconnect events, screen unlock repaints
    (`EXTRA_PASSIVE = true`), and UI-only ticks do not check, update, or get blocked by this throttle.

### Transport timeouts, Ktor retries, and Open-Meteo HTTP fallback

1. **Shared `HttpClient` defaults (`WeatherHttpClientDefaults` in `:shared`, used by `AppModule.kt` and `DesktopHttpClient.kt`):**
   - `HttpTimeout`: `requestTimeoutMillis = 30_000`, `connectTimeoutMillis = 10_000`, `socketTimeoutMillis = 15_000` (keeping `socketTimeoutMillis < requestTimeoutMillis` lets a stalled socket trigger a retry within the 30 s budget).
   - `HttpRequestRetry`: `maxRetries = 2` with `exponentialDelay(base = 2.0, maxDelayMs = 2_000)` on `ConnectTimeoutException`, `SocketTimeoutException`, `HttpRequestTimeoutException`, and `IOException` (logged under `HttpRetry`).
   - Endpoint overrides: `NwsMetarTextApi` (`tgftp.nws.noaa.gov`) and `SynopticApi` (`api.synopticdata.com`) both use `connectTimeoutMillis = 4_000`, `socketTimeoutMillis = 5_000`, `requestTimeoutMillis = 12_500`, and `maxRetries = 1` via `WeatherHttpClientDefaults.configureRetry` (one fast retry on transient stalls; `tgftp` fails over in ~11–12 s to `SynopticStaleStationFallback`, which triggers Synoptic for the nearest 5 stations both when `ObservationFallbackPolicy.isStale` (> 60 min) and whenever the primary `tgftp` leg returns `FetchOutcome.Failed`, logged as `OBS_SYNOPTIC_FALLBACK … trigger=stale|primary_failed`; `plans/261206-tgftp-retry-and-synoptic-failure-fallback.md`, `plans/261218-desktop-fast-actual-temp-after-resume.md`). `SynopticApi` refetches the browser `mesoToken` only on Synoptic API rejections (`synoptic:`), never on transport timeouts. `RadarRepository` and `HrrrForecastRepository` use `20_000` ms with `noRetry()`; `RainGridRepository` uses `45_000` ms with `noRetry()`.
   - **Stalled reused HTTP/2 pool eviction (`HttpPhaseEventListener`):** when a `reused=true` `h2` call hangs with no response headers (`ttfbMs = -1`) for ≥ `4_000` ms before failing or cancelling, both platforms (`AppModule`, `DesktopHttpClient`) evict idle sockets via `ConnectionPool.evictAll()` (and desktop's `withStallRetry` also evicts before retrying), preventing a blackholed Akamai H2 connection from trapping retries or coalesced `opengeo.ncep.noaa.gov` calls (`plans/261218-desktop-fast-actual-temp-after-resume.md`).
2. **Open-Meteo short-window endpoints (`OpenMeteoApi` `getForecast`, `getCurrent`, `getPriorDayCloudForecast`):**
   - **Initial HTTPS attempt:** `connectTimeoutMillis = 3_000`, `socketTimeoutMillis = 4_000`, `requestTimeoutMillis = 5_000` with `noRetry()` so a stalled TLS/HTTPS attempt fails over in 4–5 s instead of burning 15–17 s.
   - **Delayed HTTP fallback (`getWithHttpFallback`):** on `HttpRequestTimeoutException`, `ConnectTimeoutException`, `SocketTimeoutException`, `SSLException`, or `IOException`, logs `https failed after …ms, retrying over http in 250ms`, waits `250` ms (`DEFAULT_HTTP_FALLBACK_DELAY_MS`), and retries over `http://` (`connect=3_000`, `socket=4_000`, `request=9_000` ms, with normal `HttpRequestRetry`, scoped on Android to `api.open-meteo.com` and `previous-runs-api.open-meteo.com` in `app/src/main/res/xml/network_security_config.xml`). When the HTTP fallback succeeds, logs `OPEN_METEO_HTTP_FALLBACK host=… httpsMs=… httpMs=… cause=…` to `app_logs`.
   - **Per call, never sticky:** the HTTP retry happens once, for that call only; the next call starts over with HTTPS. `CancellationException` is rethrown immediately, and `getHistoricalDailyTemps` remains HTTPS-only. If both HTTPS and HTTP fail, the failure hands off to `SourceRetry` below.

### Failed-fetch retry (`SourceRetry`, shared)

A forecast fetch of any enabled source, shown on screen or not, that fails with a transient code
(`TIMEOUT`, `DNS_ERROR`, `CONN_REFUSED`, `SOCKET_ERROR`, `SSL_ERROR`, `HTTP_5xx`) — or succeeds HTTP-200
on a daily fetch whose newest returned date stops before `today + 2` (`ForecastHorizonCoverage`,
`INCOMPLETE_HORIZON`, e.g. WeatherAPI's midnight rollover lag returning `[yesterday, today, tomorrow]`
and leaving `today + 2` blank because climate normals start after `today + 2`, logged
`FORECAST_INCOMPLETE_HORIZON` at WARN with today/tomorrow persisted cleanly and no error banner;
[plans/261231-midnight-rollover-short-forecast-and-desktop-viewing-refresh.md](../plans/261231-midnight-rollover-short-forecast-and-desktop-viewing-refresh.md))
— arms a retry of that
source after 20 s, 1, 2, 5, 10, 30 and 60 minutes (`SourceRetry.DELAYS_MS`, 7 per failure streak, 1 h 48 min
in all; the 30/60 min tail covers provider outages such as Open-Meteo's HTTPS stall on 2026-11-24). A retry counts as
due only within `SourceRetry.DUE_GRACE_MS` (2 s) of its time, never the forecast cadence's 2 min grace, which
made the short retries due on arming
([plans/261117-source-retry-due-grace.md](../plans/261117-source-retry-due-grace.md)); a complete success ends the streak
and logs `SOURCE_RETRY recovered source=… attempt=…/7 elapsedMs=…`, and a failure
more than an hour after the last retry starts a fresh one. On desktop, `DesktopSourceRetryState`
compares `(timestamp, id)` against `REFRESH` rows so an `INCOMPLETE_HORIZON` retry armed in the same
millisecond after `REFRESH` stays pending until a later `REFRESH` succeeds. Quotas, rate limits, 4xx and `NO_COVERAGE`
are not retried here. On battery with the screen off a retry is neither armed nor run
(`reason=battery_screen_off`, `fire_skip`); a skipped retry ends its chain, so the long tail only
runs while the device is charging or in use. Without it, a tap-stale
source that timed out waited for its background cadence (hours).

- Android: prefs `source_retry_at_<id>`/`_delay_`/`_attempt_` (cleared on success) and a delayed
  forced sync targeted at the source (`weather_widget_source_retry_<id>`, reason `source_retry`,
  silent).
- Desktop: a `SOURCE_RETRY_ARMED` contract row (`consumed=true` once it came due); the forecast loop sleeps toward it
  (`FORECAST_LOOP_SLEEP reason=SOURCE_RETRY next=<source>`, the earliest armed retry of any source, with a
  1 s floor instead of the cadence's 1 min: `SourceRetry.loopSleepMs`) and fetches
  that source in full when it is due (a refresh-all's failed source is fetched through its own repository).
  During a `source_change` / `location_change` settle (`FORECAST_LOOP_START`, `retriesDuringSettle=<n>`),
  the loop still holds the 5 min cadence gate (`endedBy=settle`) while firing due retries on time via
  `LaunchRefreshJobs.launchRetry` (so follow-up source clicks do not cancel an in-flight retry, and
  `fetchOnce` skips duplicates if a launch refresh is already running for that source/site).
  The UI's fetches run in the daemon too (`fetch-request.sock`), so their failures arm the same retry.
- `SOURCE_RETRY scheduled|skip` logs every decision on both platforms. The failure pill's detail reads
  "Timed Out · retrying 9:20 PM" while the retry is ahead, the failure time otherwise.

### Multi-widget render prioritization and interaction preemption

On devices with multiple home-screen widgets (or foldables like Galaxy Z Fold across cover and inner displays), widget updates avoid competing with the user's active view:

- **Priority ordering (`WidgetPaintPrioritizer`)**: Batch repaints (worker sync completion, screen-on catch-up, cache refreshes) render the most-recently-interacted widget at index 0. Remaining widgets are ordered by form factor relevance (e.g. inner vs. cover display on foldables matching `smallestScreenWidthDp >= 600`) so the viewed widget receives fresh pixels first.
- **Interaction preemption (`WidgetUpdateTracker.cancelOtherJobs`)**: When a user interaction arrives for widget $A$, background render coroutines for any widget $B \neq A$ are immediately cancelled, freeing CPU and thread resources for the user-facing interaction. Logged with `WIDGET_INTERACTION_PREEMPTION active=… cancelled=…`.
- **Same-widget paint replacement (`WidgetUpdateTracker.trackJob`)**: `UI_PAINT` (startup cache paint, `uiOnly=true` repaints) and `BACKGROUND_SYNC` (fresh-data worker paints) do not cancel each other on the same widget — a `uiOnly=true` repaint skips `DAILY` widgets, so cancelling an in-flight `BACKGROUND_SYNC` mid-render would strand them on pre-fetch data. `INTERACTION` and a newer `BACKGROUND_SYNC` still supersede an active `BACKGROUND_SYNC`.
- **Debounced preemption settlement (`WidgetPreemptionSettler`)**: Preempted widgets are tracked and repainted from memory cache 3 seconds after interactions settle; a later tap restarts the wait (`WIDGET_PREEMPTION_SETTLE widgets=…`), guaranteeing secondary widgets do not remain stranded on stale bitmaps.
- **Refresh broadcasts release immediately (`WidgetActionReceiver`)**: Every `ACTION_REFRESH` finishes its `goAsync()` result right after launching its work. Android delivers this app's manifest broadcasts one at a time, so holding the result through a repaint queues every tap behind it.
- **Timed repaints wait for the user (`TimedRepaintGate`, shared)**: `ui_update_alarm`, `clear_refresh_notice`, the Android startup follow-up, and desktop's fallback reload defer during an interaction or user refresh and for 3 seconds after it (`TIMED_REPAINT_DEFERRED`). A trigger deferred for 30 seconds runs anyway (`TIMED_REPAINT_FORCED`). Android hands deferred widgets to `WidgetPreemptionSettler`; desktop retries on its next tick. Resume reloads, location changes, user refreshes, and fetch results are never gated.
- **UI tick (`UIUpdateScheduler`, `UiTick`)**: the `ui_update_alarm` tick (2 minutes on a charger) is a delayed unique `UiTickWorker` job (`ui_tick`, no constraints) while the screen is on, and an `RTC` `setAndAllowWhileIdle` alarm while it is off (`UI_TICK_SCHEDULED via=job|alarm`, VERBOSE). Samsung Freecess freezes the idle widget process and holds all its alarms, wakeup ones included, until a tap or screen change; a job start unfreezes it. A tick that reschedules itself while running appends a successor rather than replacing itself (`UiTick.tickWorkPolicy`).
- **One repaint per banner (`FetchBanner.show`)**: A UI repaint paints every widget, so a banner schedules one however many widgets show it.

Android screen-on receivers registered at runtime work only while the process is alive. Manifest
`USER_PRESENT` delivery has measured unreliable, and manifest `ACTION_SCREEN_ON` registration is not
a substitute for the runtime receiver.

## Started hours and stale forecasts

An hour that has not started shows the newest fetch. A started hour (`SettledForecastPick`, `:shared`)
uses `cutoffMs = hourMs - leadMs` resolved in `HourlyForecastStitcher`:
- **Historical days (`date < today`):** `leadMs = 5 h` (`SettledForecastPick.HISTORICAL_LEAD_MS`) for
  temperature, cloud, and rain (`plans/261210-6h-prior-historical-forecasts.md`,
  `plans/261213-solar-5h-prior-cutoffs-and-audit.md`).
- **Today (`date == today`):** the current clock hour stays `leadMs = 0` (keeping `NOW` and
  `CurrentTemperatureResolver` anchored pre-hour), and today's rain stays `leadMs = 0` so daily/header
  rain % does not jump mid-day; completed earlier hours keep `leadMs = 0` during cheat time and revert
  to `leadMs = 5 h` once each typical extreme time passes — morning hours (`00:00–08:00`) at **09:00**
  (`TodayLowSettle.ABSOLUTE_CUTOFF_HOUR`) and remaining completed hours at **17:00**
  (`DailyDayValueResolver.isHighSettled`), mirroring `DailyColumnBuilder`
  (`plans/261212-cheat-forecast-hourly-revert-and-strict-comparison.md`).

Each pick keeps the last
forecast made at or before `cutoffMs`, unless that forecast is missing or older than the hourly
hindcast guard (`HindcastGuard.hourlyMaxPriorAgeMs`, 8 h before `cutoffMs`); then the **earliest**
fetch after `cutoffMs` stands in, and later fetches do not move it. With only a stale prior and
nothing after, the stale prior stays. Both ages are fixed (the temporary Settings → Experimental
slider was removed 2026-12-10). Rain chance and rain amount are stricter: a started hour keeps any
pre-cutoff forecast, however old, and takes a later fetch only when none exists. The stitched row
records that fetch in
`precipFetchedAt` (and that row's `confirmedAt` as `precipConfirmedAt`), and the rain graphs dim by it. Archived `forecastPrecipAmountMm` is the 00–24 sum
of the stitched hours ([plan](../plans/261113-rain-no-hindcast-any-prior.md)). A device that slept
keeps its old rain prior, so devices can disagree there.
"Before the hour" means *made* before it: the provider's issuance time when it sends one (NWS
`updateTime`, stored as `hourly_forecasts.issuedAt`; `HourlyForecast.madeAt`), else the fetch time.
A 03:10 fetch of a 02:30 NWS issuance is a prior for 3 am, so devices holding the same NWS issuance
agree. No other source sends an issuance time ([plan](../plans/261114-nws-issuance-time-prior.md)).
Dimming measures age from the same made-at time. Today's daily low after 07:00 and high after 17:00 follow the same rule
(`SameDayExtremeCutoff.settle`); a held sent value goes to `hindcastLowTemp` / `hindcastHighTemp`, and
the writer logs `SNAPSHOT_SKIP_HINDCAST` (held) or `SNAPSHOT_HINDCAST_ACCEPTED` (prior missing).
Those daily priors are this source's rows on the same site (`LocationMatch.sameSite`, the GPS-jitter
tolerance), not only the exact quantized key, so a fix a few metres off after a cutoff does not count as
"no prior". The log lines' `neighbour_rows` counts the jitter-key rows read. Dedup and re-stamps stay on
the exact key ([plan](../plans/261119-hindcast-guard-same-site-priors.md)).
([plan](../plans/261113-no-hindcasts-unless-prior-missing.md); the 2026-10-27 freeze had no age limit
and was removed 2026-11-04.) Every fetch also files the elapsed hours
its payload still carries (NWS gridpoint since the issuance, Open-Meteo `past_days`, Silurian
`include_past`, Tomorrow.io 23 h; `ElapsedForecastBackfill`), so a device that slept recovers them on
its next fetch ([plan](../plans/261104-file-every-elapsed-hour.md)). Hours older than a source's
look-back keep the last forecast the device fetched, and devices can still disagree there. The hourly
temperature, rain-chance, and cloud graphs on both platforms draw an hour's forecast line at
reduced opacity when the drawn forecast was made more than 3 h before the hour (`:shared`
`StaleForecastSpans`, reading `currentAt`). "Made" is the download (NWS: its issuance), or a later
fetch that checked the row and found it unchanged without downloading it: `hourly_forecasts.confirmedAt`,
set only by Google's skipped hour pages (above). `fetchedAt` keeps the download time, so the settled
pick and forecast history are unchanged by a confirmation. The cloud graph's day-ago prediction is
never dimmed.
See [plans/261104-dim-stale-pre-hour-forecasts.md](../plans/261104-dim-stale-pre-hour-forecasts.md).

## Related code

- Forecast cadence: `ForecastHorizonCadence.kt`
- Background wakes: `ForecastSchedule.kt`; Android `WidgetWorkScheduler.enqueueDueWakeSync`,
  `FullSyncPipeline.kt`, `ScreenOnReceiver.kt`; desktop `DaemonRuntime.kt` forecast loop
- Pre-unplug fetch: `PreUnplugFetchRunner.kt`, `UnplugPredictor.kt`, `ChargeHistory.kt`; Android
  `PreUnplugFetchScheduler.kt`, desktop `DaemonRuntime.kt` / `DesktopChargeHistoryStore.kt`
- Observation cadence: `CurrentTempCadence.kt`, `NonPrimaryObservationPolicy.kt`, `ViewingActualsRefresh.kt`, and `ViewingRefreshPolicy.kt`
- Targeted hourly coverage: `HourlyOnDemand.kt` and `HourlyOnDemandRun.kt`
- User-initiated refresh throttle: `UserRefreshThrottle.kt`
- Hourly writes: `ForecastPersistRun.kt`
- Desktop planning: `ForecastSchedule.kt` and `DesktopForecastPlanner.kt`
