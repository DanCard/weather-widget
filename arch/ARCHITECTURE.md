# Weather Widget architecture

Weather Widget renders the same weather content through an Android home-screen widget and a Linux
desktop app. Its main architectural constraint is parity: maximize shared code in `:shared`—not
only weather runners and persistence policy, but also UI/interaction state machines, availability
rules, playback loops, readout/unit/time formatting, legend models, and shared visual constants—with
platforms supplying only thin UI/Canvas rendering, localization templates, storage, and lifecycle.

## Modules

| Module | Owns | Must not own |
|---|---|---|
| `:shared` | Weather models, API clients, fetch/persistence policy, actuals, history rules, graph geometry, shared workflows | Android framework types, Room, RemoteViews, Compose, widget preferences |
| `:app` | Android lifecycle, Room entities/DAOs/migrations, Hilt, WorkManager/AlarmManager/JobScheduler, activities, RemoteViews and Canvas glue | A second implementation of shared weather rules |
| `:desktop` | Compose UI, Linux power/presence/session integration, desktop process lifecycle, SQLite host implementations | Android dependencies or duplicate shared policy |

The authoritative dependency versions are in `gradle/libs.versions.toml` and the module build files.
SDK levels are in `app/build.gradle.kts`.

## Shared runners and Host contracts

Cross-platform workflows are implemented as runners in `:shared`. A runner owns the whole behavioral
rule: source and site scope, time windows, operation order, retention/gating decisions, and log events.
Each platform implements the runner's `Host` interface for database access, system state, and other
platform capabilities.

Examples include:

- `ForecastPersistRun`: ordered hourly, elapsed-backfill, and daily-row persistence.
- `CurrentConditionsRun` and `CurrentTempRun`: observation/current-temperature behavior. The run also
  fills `radar_frames` through `RadarNowSampler.fillHistory` (Host `RadarNowSampler.FrameStore`: Android
  `AndroidRadarFrameStore`, desktop `DesktopRadarFrameStore`; contract `RadarFrameStoreContract`).
- `ObservationWriteRun`: every `observations` write — own `fetchedAt`, station-type re-tag on every api,
  personal stations thinned to one row per 10 minutes over the stored window (plus each station's
  newest), the Tomorrow.io fetch line, and retired-product cleanup per api written.
- `DailyHistoryRun` and `NwsStationActualsRun`: history maintenance and station-derived actuals.
- `NwsGapFillRun`, `HourlyObservationBackfillPolicy`, `HourlyBackfillGate`, and `HourlyBackfillWindow`:
  the shared NWS station-history gap detection, 30-min attempt cooldown, gap-sized lookback window, and
  daily/recent station backfill runners used identically by Android and desktop.
- `StationNetworkRefreshRun`: the METAR station-network observation refresh — tier gating (`MetarFetchPolicy`
  over background sources), gap/deep window sizing (`MetarFetchWindow`), shared write (`ObservationWriteRun`),
  and `METAR_OBS_STORED` / `METAR_OBS_FAIL` logs. Hosts: Android `AndroidStationNetworkHost` (wrapped by
  `MetarObservationRefresher`), desktop `DesktopStationNetworkHost`.
- `DailyBlendRecomputeRun`: the stored daily blend recompute — one whole local day at a time, 9 days back,
  unchanged days skipped by observation signature, existing rows read by their exact date key.
- `WeatherApiHistoryRun` and `GoogleHistoryRun`: provider-specific history workflows.
- `SourceFetchTable`: what each source's forecast fetch requests, and (`runFollowUps`) which of the
  history runners above ride that fetch, a failed one included.
- `ForecastSyncOrder`: every fetching sync's trigger (location change, targeted, Settings refresh,
  watched = someone looking at run time, routine) → inline or paint-first. Desktop's single entry point is
  `DaemonRuntime.runForecastSync`; see [cadence](forecast-and-observation-cadence.md#forecast-sync-order).
- `TargetedForecastSyncRun`: the paint-first order — rain-chance freeze, paint, then a
  debounced post-sync tail for observations and the actuals recompute. Hosts: Android
  `AndroidTargetedSyncHost` (`weather_widget_post_sync_actuals` work), desktop `DesktopTargetedSyncHost`
  (`DesktopPostSyncTail`); see [cadence](forecast-and-observation-cadence.md#forecast-sync-order).
- `TapForecastRefreshRun`: a tap's one-source forecast refresh — fetched in-process at once on
  `UserRefreshRunner`, one fetch per source, never waiting on another source, with `awaitInFlight`
  so Android's immediate expedited `CONNECTED` fallback worker holds the OS unfreeze/network lease
  across the live inline fetch without duplicating the sync. Hosts:
  Android `AndroidTapForecastRefresher` (the worker's `FullSyncPipeline`, plus a per-source
  WorkManager lease/retry), desktop `requestSourceRefresh` (daemon request, no retry); see
  [cadence](forecast-and-observation-cadence.md#tap-forecast-refresh).
- `FetchPaintCoalescer`: coordinates the single post-fetch widget paint across concurrent callers
  whose forced fetch coalesced under `syncMutex` (`NET_FETCH_COALESCED` → `SYNC_PAINT_COALESCED`).
- `RainStartWatch` & `RainStartWatchRunner`: the one-shot "Notify once when rain starts" alert
  under Settings → Notifications (`RAIN_START_WATCH`; `plans/261230-rain-starting-one-shot-alert.md`).
  Built on `RainNow.resolve(...)`, requiring actively falling precipitation: nearest official
  station present weather (`RainNow.stationFallingLevel`, excluding past-hour `Pxxxx` gauge-only
  accumulations with `wx=none`), NOAA radar teal/green or stronger, or Tomorrow.io 5-minute rain
  when Tomorrow.io is displayed; weak blue `RADAR_TRACE` alone is ignored. Primes at arm time
  (`primeOnArm`), setting `waitingForDry = true` if rain is already falling so arming during a
  shower waits for a dry reading before firing on the next start; disarms before posting the
  notification (Android `RainStartNotifier` channel `rain_start_v1` + `rain_starting.ogg`; desktop
  `DesktopRainStartWatchHost` / `RainStartWatchStore` + `notifyDesktop` + `rain_starting.ogg`, plus
  a persistent dismissible banner stored in `rain-start-banner.json` and shown at the top of the
  desktop widget popup with precipitation detection details until dismissed;
  `plans/261230-desktop-rain-start-dismissible-banner.md`).
  Evaluated after observation pulls, post-publish radar enrichments, `RadarWatch` 5-minute ticks,
  and manual `UserRadarRefresh` checks.
- `SourceSwitchRunner`: a user's switch of the displayed source (API button, daily home button, and
  the Forecast Comparison and Current Observations screens' source pills). Persist then paint is the whole
  critical path; the view tally, the staleness check / refresh request and the `app_logs` row follow,
  and `SOURCE_SWITCH_E2E` times each phase. Hosts: Android `WidgetIntentActionHandler` (toggle and
  home reset, the deferred phase joining the receiver's job; screen pills via `switchFromScreen` on
  the application scope), desktop `DesktopSourceSwitch` (refresh is the daemon's `source_change`
  check). The data screens hold no source of their own: they show the main view's, so a switch in
  either place shows in both. Pill switches count as `COMPARISON` / `OBSERVATIONS` and, like the API
  button, as a choice away from the primary (`SourceViewProbability`).
  plans/261119-sync-data-screen-sources-with-main.md
- `DaySourceComparison`: the Forecast Comparison screen's "All sources for <day>" table. Each visible
  source's newest forecast for the day at the nearest site, run through `DailyColumnBuilder` with that
  source as the display source (so the high, rain %, peak hour and daily cloud cover match the widget's daily
  view), sorted by high by default; a source with no row is listed last. Columns: short name, high, low,
  Now (today only: the widget header's rain % over `headerRainLookaheadHours`, by the header's own
  `HeaderContent.headerRainProbability`, 0 % printed), Day rain %, Day Total (8am–8pm hourly sum as
  on the widget; only when some row has a positive amount and width allows), peak hour (every day
  chance's peak, with no threshold; the daily view's `PEAK_HOUR_MIN_EXCLUSIVE_PERCENT` floor does
  not apply here), night rain %, Night Total (preceding `(date − 1) 8pm–date 8am` hourly sum via
  `DailyRainLabels.nightForecastAmountMm`; dynamic — omitted when every row is zero or null, or when
  width is insufficient), cloud cover (at `DisplaySettings.cloudCoverHour`, default noon),
  conditional dense Fog (`100m →11a`), and age since `lastConfirmedAt` (dimmed past 24 h). Hosts
  return every stored fetch and the runner stitches them (`HourlyForecastStitcher.stitchBySource`),
  the header's read, so a started hour keeps its pre-hour rain forecast in both
  (`DesktopHeaderRainParityTest`, `HeaderRainParityRoboTest`). Hosts: `RoomDaySourceComparisonHost`,
  `DesktopDaySourceComparisonHost`; `DAY_SOURCE_COMPARE` logs each build. Tapping a value row
  makes that source the current source: the pill's switch (counted as `COMPARISON`), straight to
  the row; the viewed (bold) row and sources outside the visible list do nothing
  (`DaySourceComparison.rowTapTarget`; plans/261212-all-sources-row-tap-switches-source.md).
  Columns are sized to their widest text (`DaySourceComparison.layout`; each platform only measures
  text), spare width shared as even gaps. Now is offered first, on top of the widest step, and kept
  only with `HEADER_RAIN_MIN_GAP_DP` gaps ("plenty of width"); otherwise it goes before anything else.
  Next, when any row has a positive night amount, Night Total is tried at `MIN_COLUMN_GAP_DP` with
  decimal lows then whole-degree lows before dropping Night Total and stepping through the Day Total
  / low-rounding fallback (`FitStep`: whole-degree lows, then no Day Total, then both;
  `DAY_SOURCE_LAYOUT` at VERBOSE).
  Desktop lays out on every width change and Android on each render (rotation recreates the
  activity), so Now and Night Total come and go dynamically with the width. A two-level header puts
  "Rain" over the shown rain columns, Now through Night Total, with each Total beside its Day or
  Night column (`Layout.rainGroupBounds`).
  plans/261120-all-sources-header-rain-column.md, plans/261224-all-sources-night-rain-amount-column.md
  Clicking a column header sorts by it (`Sort.tapped`: same column flips, a new column starts
  descending except Source A–Z, Low lowest-first, Peak earliest-first, Fog densest-first and Age
  freshest-first); blanks stay last, ties on `Day` break by Day `Total` (`AMOUNT`) and ties on
  `Night` break by Night `Total` (`NIGHT_AMOUNT`, same direction, blank/zero amounts last within the
  tie group), and remaining ties keep the source order
  (`plans/261229-remove-combined-rain-chance-and-amount-tiers.md`). The sort is remembered (`source_compare_sort` pref / `DesktopConfig.sourceCompareSort`);
  `DAY_SOURCE_SORT` logs each tap. A "Set API order" button on the header row applies the table's
  sorted order to the user's enabled sources (`reorderedEnabledIds` / `canApplyOrder`, preserving any
  location-unavailable enabled sources) without fetching (`SourceListEdit`). A legend under the table gives one line per ambiguous column
  (`legendColumns`; wording per platform: desktop `LEGEND_TEXT`, Android `source_compare_legend_*`).
  Today only, a source whose later fetch succeeded but left today out (Silurian's UTC days after 4 PM
  Pacific: its tomorrow row confirmed more than a minute after its today row) gets `Row.noLongerSent`:
  Age reads `5h*` and the legend adds a `*` note (`showStarNote`; desktop `STAR_NOTE`, Android
  `source_compare_legend_star`). A failed refresh leaves tomorrow just as old, so it is never starred.
  The legend always ends with a line explaining the "Set API order" button (desktop `APPLY_ORDER_NOTE`,
  Android `source_compare_legend_apply_order`).
- `UpcomingRainfall`, `UpcomingRainfallTable`, & `UpcomingRainfallPlacement`: the multi-day
  "Upcoming rainfall" card in Forecast Comparison (hidden when every upcoming day is dry below
  `MEASURABLE_MM` = 0.01 in). Loads a single unified `List<DaySummary>` in one DB pass over
  `firstDate .. today + HORIZON_DAYS` (10 days ahead; `firstDate` is `today` before `today 8pm`
  local and `today + 1` from `8pm` until midnight once `today`'s `prev 8pm–8pm` window has closed,
  reintroducing the new Today row at midnight) across enabled non-gap sources (excluding climate
  normals), displaying **`Date | Day | Night | All | [Range] | [Bar] | Src`** side-by-side without
  a period toggle:
  - **`Day`** (`8am–8pm`) and **`Night`** (`prev 8pm–8am`): stitched hourly only (`dayWindowMs` /
    `nightWindowMs`, never falling back to 24h daily rows). Hourly-covered dry halves format as `0`;
    far-out days without hourly coverage format as `—`.
  - **`All`** (`prev 8pm–8pm`): stitched hourly `precipAmountMm` over `[(date − 1) 8pm, date 8pm)`
    (`historicalLeadMs = 0L`), falling back to the newest daily `precipAmountMm` beyond hourly reach.
  - **Responsive priority layout (`UpcomingRainfallTable.layout`):** shows a centered `"Median"`
    group header with hairline (`medianGroupBounds()`) over `Day | Night | All` (mirroring `"Rain"`
    in `"All sources"`), displays all 7 columns on wide viewports (desktop default, tablets,
    landscape), drops `Range` first on medium viewports (so standard portrait phones keep the
    visual solid=median / shaded=highest-source bar), and drops `[Bar]` next on narrow screens
    (omitting the bar note from the legend) so `Date | Day | Night | All | Src` stay uncrowded and
    single-line.
  - **Dynamic vertical placement (`UpcomingRainfallPlacement.decide`):** evaluated over `All`
    rainfall across the next 7 days (`today .. today + 6`):
    - `>= 4` consensus wet days (`median >= 0.01 in`) or `>= 1.0 in` total → `BELOW_ALL_SOURCES`
      (`Upcoming rainfall` → `Rain chance evolution` directly under `"All sources"`).
    - `3` consensus wet days or `>= 0.5 in` total → `BELOW_TEMP_EVOLUTION`
      (`Upcoming rainfall` → `Rain chance evolution` under High & Low evolution).
    - `2` light wet days → `ABOVE_ACCURACY`
      (`Upcoming rainfall` → `Rain chance evolution` right above `"Accuracy (last 30 days)"`).
    - `<= 1` light wet day (or dry week) → `AT_BOTTOM`
      (`Rain chance evolution` directly **above** `Upcoming rainfall` at the bottom, below Accuracy).
  Keeps dry (`0.0`) forecasts in each day's denominator/median, stars the wettest overall (`All`)
  day with `★` (ties within 0.01 in share it; falls back to max when all medians are 0), highlights
  the wettest cell in each of `Day`, `Night`, and `All` independently in bold accent blue
  (`WETTEST_TEXT_ARGB`), renders a shared proportional `All` median + min–max bar when space
  permits, highlights the currently viewed day, and navigates + scrolls to top when a day row is
  tapped/clicked. Hosts: `RoomUpcomingRainfallHost`, `DesktopUpcomingRainfallHost`; contract:
  `UpcomingRainfallHostContract` (`plans/261225-upcoming-rainfall-card-forecast-comparison.md`,
  `plans/261228-align-rain-totals-to-8pm-8pm-window.md`,
  `plans/261228-dynamic-upcoming-rainfall-and-rain-evolution-placement.md`,
  `plans/261230-upcoming-rainfall-day-night-all-columns.md`).
- **Forecast Comparison evolution graphs** (`ForecastEvolutionGeometry`, `ForecastEvolutionCutoff`,
  `ForecastEvolutionStyle`, `ForecastComparisonViewLogic`): Android (`ForecastComparisonActivity` /
  `ForecastEvolutionRenderer`) and desktop (`ForecastComparisonWindow`) share bucketing (4 h),
  symmetric solar 5-hour-prior temperature cutoffs with 8 h missing-prior fallback (`sunrise − 5 h`
  low / `sunset − 5 h` high, fallback `02:00` / `12:00` local on both past days and today, with a
  today-only warning banner via `shouldShowTodayCutoffWarning`; see
  [daily-history-extremes.md](daily-history-extremes.md)), and rain evolution curves per
  cutoffs, colors, and axes to plot **High**, **Low**, and **Rain chance evolution** for the viewed
  `(targetDate, source)`. Rain chance evolution plots **Day** (8am–8pm, solid blue; legend
  `Day (Fri 8a–8p)`) and **Night** (preceding `(date − 1) 8pm → date 8am`, dashed violet; legend
  `Night (Thu 8p–Fri 8a)`) on a fixed 0%–100% scale (`RAIN_CHANCE_AXIS`) over the trailing 7 days
  of fetches (`RAIN_EVOLUTION_WINDOW_DAYS`), resolving each snapshot
  through `resolveRainChances` (using `hourlyDayPrecipMax` / `hourlyNightPrecipMax` to match the
  daily widget and All-sources table, falling back to `daytimePrecipProbability` /
  `precipProbability` on far days) and trimming
  same-day hindcasts at `DailyHistoryFreeze.dayWindowOpen` (20:00) / `nightWindowOpen` (`date` 08:00).
  Visible in Evolution mode whenever any rain snapshot exists; hidden in temperature Error mode
  (`plans/261203-rain-chance-evolution-graph.md`, `plans/261222-night-rain-preceding-evening-window.md`).

A shared planner that leaves ordering or policy in platform glue is not equivalent; that arrangement
previously allowed Android and desktop to drift. Host contract tests exercise the same runner against
both persistence implementations. `CrossPlatformDuplicateNamesTest` also guards against reintroducing
parallel app/desktop implementations of logic that belongs in `:shared`.

## Data and location identity

Android uses Room (`WeatherDatabase.kt`); desktop uses SQLite (`DesktopWeatherDatabase.kt` and
`DesktopWeatherDao.kt`). They are separate storage implementations of shared rules, not a shared ORM.
Schema changes require paired migrations and real-SQLite tests. Exported Room schemas are under
`app/schemas/`; schema version numbers belong in code, not in this overview.

Important persisted concepts are:

- `forecasts`: daily forecasts from every retained fetch, including far-day summaries and confirmation
  timestamps used to distinguish stable forecasts from newly observed rows.
- `hourly_forecasts`: the one hourly table. Every fetch appends its hours under its fetch time and never
  changes an earlier fetch's row. `SettledForecastPick` decides which row stands for an hour.
- `observations`: station/provider observations with provenance and quality metadata, kept until archived.
- `hourly_actuals`: the frozen blended result per hour, display source, and site, kept 18 months.
- `daily_history`: settled daily actuals, frozen forecast comparisons, and source/writer provenance.
  Keyed on the rounded site (`DailyHistoryKey`, `LocationMatch.quantize`) on both platforms.
- `app_logs` and API/network usage tables: diagnostics and quota visibility.

Location is part of data identity. `LocationMatch` defines coordinate quantization and the site-match
proximity rule. Writers and readers must use it consistently: a slight coordinate change must not
strand rows at an unreachable key. Site matching is distinct from the user's fixed/follow-device
location preference.

There is no fallback coordinate when no location is available: the UI asks the user to set one and
weather fetches do not use a stand-in site. Background/automatic Android paths use passive last-known
location only; an active precise fix is reserved for the explicit foreground location action. Fixed
locations remain pinned, while follow-device mode applies a genuinely different weather site without
a candidate/readiness holding period.

Recent locations (`RecentLocation`, newest first, up to `RecentLocationsHelper.DEFAULT_MAX_ENTRIES`) are
written only by explicit choices: the pickers, "Use device location" (one `followDevice` entry, never
duplicated), and Settings' previous-location toggle. Automatic follow-device moves are not recorded.
An entry's `timestamp` is "last used": it is set when the place is chosen and again when it is left.
`PreviousLocationToggle` (`:shared`) owns Settings → Location's "Toggle to previous location: Place" button on both platforms. Its
target is the newest entry that isn't the current setting. It is shown while that entry, or the
toggle's last press (Android pref `location_toggle_used_at`, desktop `locationToggleUsedAtMs`), is
within `VISIBILITY_WINDOW_MS`. A tap runs the platform's normal location save. A follow-device target
restores follow-device mode on Android; desktop never offers one
([plan](../plans/261126-previous-location-toggle.md)).

Retention is not a flat 30-day policy. See [data pruning](data-pruning.md) for active snapshots,
settled history, observations, logs, and usage data.

## Fetch and persistence pipeline

Android entry points include `WeatherWidgetWorker`, schedulers, widget actions, and activities. Desktop
entry points are its daemon loops and UI requests. Both eventually use shared source, cadence, and
persistence rules.

At a high level:

1. Resolve the active site and determine which sources/products are due or explicitly targeted.
2. Fetch provider data, preserving partial products where policy allows and recording quota failures.
3. Persist each source through `ForecastPersistRun`: hourly rows first, then
   elapsed backfill, then daily rows and whole-download daily summaries.
4. Refresh observations/current conditions and perform due history maintenance through shared runners.
5. Repaint from stored state. UI interactions read cached data immediately and request network work
   only when the relevant policy says it is due.

Temperatures are stored at the provider's precision on every day; nothing rounds before storage, and
accuracy scores the raw difference. Display rounds: a daily column prints whole degrees only for a
future provider forecast (`DailyColumn.printsWholeDegrees`, `TempUtils.formatDayTemp`); today, past
days, climate normals and Forecast Comparison (graphs and the all-sources table) print the tenth.
A future day's high taken from the climate normal (`DailyColumn.printsWholeHighDegrees`) also prints
the tenth while its real low prints whole; which rows a future column shows and how normals complete
them is in [climate normals in columns](forecast-and-observation-cadence.md#climate-normals-in-daily-columns).

A daily column's left slot is the forecast from a day earlier (`:shared` `PriorDayForecast`,
`PriorBarSlot`). Today and past columns always draw it in their triple bar. The left bar's anchors:
- today: the newest fetch before 07:00 (low) and 17:00 (high) on D−1;
- past days: the values frozen into `daily_history`;
- future columns: only with Settings → "Show forecast from 24 h ago on future days" (default off,
  both platforms). They use the newest row first seen before now − 24 h, judged per side, however old
  (no 48 h limit: drawn live, never frozen), and no fallback to a later row (`PriorDayForecast.selectAsOf`).
  The bar is drawn at the past-day width and touches the unmoved forecast bar. It is dashed when that
  row was last confirmed over 48 h before the cutoff (`PriorDayForecast.STALE_SLACK_HOURS`, i.e. over
  72 h before now), e.g. after days without a fetch (the same 48 h slack applies to today's fixed anchors).

The y-axis (`DailyAxisTemps`) and the rain-label cap read the same `PriorBarSlot.drawn` rule.

A failed fetch, quota block, or rate limit shows a failure pill over the graph on both platforms, on
both daily and hourly views (`DesktopStatusBannerController` on desktop; `WidgetStateManager.viewWatermark`
on Android). Observation polls log `CURRENT_TEMP_STATUS` only for the feed actually fetched
(`CurrentConditionsRun`), never for a borrowing display source, so a borrowed actuals feed cannot mask
the display source's forecast failure. The pill stays until the failure or block ends: there is no
dismissal. Clicking it opens the details, worded from `:shared` `SourceErrorDetails`, which describes
the pill that opened it: headline, explanation, the provider's request, status, message and quota
details, failures in a row, last attempt and success, and the full response. Android shows them on
`SourceErrorDetailsActivity` with localized text; desktop shows them on the popup's details card with
the shared English, kept equal to `values/strings.xml` by `SourceErrorDetailsEnglishParityTest`.

Forecast cadence (every fetch LONG), observation cadence, worker wakeups, and user-triggered refreshes are
separate concerns. The current tables are in
[forecast and observation cadence](forecast-and-observation-cadence.md).

Provider metadata and source ordering come from `WeatherSource`, `WeatherSourceOrdering`, and coverage
policy. A user's enabled-source list is not rewritten merely because a source cannot serve the current
location. Actuals-only feeds are not display providers.

## Actuals and accuracy

`daily_history` distinguishes provider/station API actuals from the location blend and from frozen
forecasts. These values have different provenance and must not overwrite one another accidentally.
Shared observation, station-extremes, history, and baseline code determines which value a graph or
accuracy calculation may use; forecast-only sources must not be graded against their own forecast.

See [daily-history extremes](daily-history-extremes.md) for field meanings and writer/reader rules.

## Rendering and interaction

Shared graph code computes series, geometry, extrema, label placement, overlays, and header fit. Android
Canvas/RemoteViews and desktop Compose execute those plans with platform text measurement and drawing.
This keeps label and layout decisions testable on the JVM and minimizes platform-specific drift.

In the daily view, `DailyBottomStack` reserves the icon, low label, and bottom x-axis labels under the
coldest bar on both platforms. On tall canvases (`>= DailyDateSubLabel.MIN_CANVAS_HEIGHT_DP`, 370 dp
logical height — tall foldable widgets such as the 392 dp emulator and 465 dp Fold inner 4-row,
Android fullscreen, and tall desktop windows),
`DailyDateSubLabel` adds a compact muted day-of-month sub-row beneath the weekday names (`6`, `7`, …,
`14`, or `Jan 1` on the 1st of a month when the column fits, falling back to `1`). Compact 1–3 row
widgets (including Fold cover 3-row at 313 dp and Fold inner 3-row at 341 dp) and desktop's default
window stay single-row (`plans/261207-daily-tall-date-row.md`).

The Android widget's graph fills the widget edge to edge: `widget_weather.xml` has no root padding
and no `graph_view` side margins (`plans/261118-remove-widget-edge-padding.md`). The bitmap size,
the pill touch zones and the nav-arrow overlap read that inset from `WidgetInsets`, and
`WidgetEdgeInsetRoboTest` lays out the real XML to keep the two in step.

The hourly graph's ghost — the forecast shifted by the observed-minus-forecast delta, drawn as a
faint dotted stroke over a grey gradient fill — projects forward from the latest observation: both
stroke and fill are clipped to the right of the fetch dot and share `GhostLineGate` on both platforms
(`TemperatureGraphGhostFutureOnlyRoboTest`). The past shows only the forecast and actual lines.
The current observation (`ActualsAggregator.resolveCurrentObservation` on both Android and desktop)
anchors to the dominant station's latest reading timestamp rather than a farther, low-weight station
that happened to report more recently, keeping the header extrapolation, daily overlay, observed line
end, fetch dot, and staleness age label aligned (failing over automatically when a stalled station's
decayed IDW weight is overtaken — see [Location blend](daily-history-extremes.md#location-blend);
`plans/261206-anchor-current-observation-to-dominant-station.md`).
Both platforms reserve only the fixed fetch-dot ring and value label before primary temperature/day
labels, then place the staleness age label through shared `FetchDotLabel.placeAgeLabel` (and
`valueSideGapPx`): curve-aware **above-on-tie**, choosing between above and below by avoiding
`[GraphLabelArea.TOP, graphBottom]` clipping, text/dot obstacle collisions, the solid observed
actual curve, and forecast/ghost curves in that priority order (`plans/261209-fetch-dot-age-label-curve-avoidance.md`).
On desktop, hovering the fetch dot opens `NowDotStationsPopup` (nearest official station card),
hovering the zoomed-in staleness age label (`20m`, shown at spans `<= FetchDotLabel.AGE_LABEL_MAX_HOURS_SPAN`)
opens `FetchDotAgePopup` with desktop copy built from shared `FetchDotLabel.ageDetails` showing the
system-time difference calculation, last-fetched time (noted as not affecting the calculation), next
observation fetch time with a live second-accurate countdown read from the daemon's atomic
`~/.cache/weather-widget/fetch-schedule.txt` (`DesktopFetchSchedule`, shared `FetchScheduleSnapshot` /
`FetchScheduleFormatter`), dominant station, and observed-to-forecast transition, and hovering the
forecast-delta label (`+1.2 from forecast`) opens `ForecastDeltaPopup` built from shared
`ForecastDeltaLabel.deltaDetails` showing the observed-minus-forecast subtraction, observation time,
source/actuals providers, and any newer-run anchor note; all three share one mutually exclusive hover
target (`TemperatureGraphHover` / `TemperatureOverlayLogic`) and `NowDotPopupPositioner`, and
Android's `FullscreenWidgetActivity` mirrors all three targets on tap via `FullscreenOverlayCardBuilder`
(`plans/261206-desktop-fetch-dot-age-hover-tooltip.md`,
`plans/261209-forecast-delta-bug-and-hover-explanation.md`). Whenever NWS is the source of actuals
(`StationHistoryUrl.forContribution`), the fourth mutually exclusive `TemperatureOverlayLogic` target
(`DOMINANT_STATION`) makes the placed dominant-station label (`knuq 71.6° @ 2:35 pm`, at any span
where it is shown, wide or zoomed-in) open that station's NWS time-series web page on tap/click
without cycling hourly zoom — showing a hand pointer cursor on desktop hover and launching
`ACTION_VIEW` on Android fullscreen (`plans/261214-dominant-station-tap-opens-nws-page.md`).

Hourly-graph labels share one top limit, `GraphLabelArea.TOP` (the canvas edge, not the plot top), so
no placer carries its own exception. Unstepped lone value and ghost labels do not check for horizontal
collision with individual header items; displaced/stacked temperature labels (and upward `CurveFitPlacer`
lifts) respect `minTopPx` (`headerBandBottomPx` on Android overlay widgets, `0f` on Desktop and Android
Fullscreen) so they never climb into the header bar. When an `ACTUAL_HIGH` collides with a forecast high
(or vertical stacking would cross `minTopPx`), `ActualExtremePlacers.tryHighSideBySide` places the pair
side by side on the same row (`HIGH_SIDE_BY_SIDE_GAP_DP = 5 dp`, no vertical leader), first shifting
both labels symmetrically so the gap between them centers on the peak midpoint `(blockerX + sx) / 2`
(falling back to keeping the blocker fixed on the chronological/inward side clear of obstacles and both
curves when shifting the blocker is blocked; likewise a `FORECAST_HIGH` blocked above by a warmer
`ACTUAL_HIGH` whose below-peak slot is curve-blocked falls back side by side instead of stepping into
the header; `plans/261218-actual-high-side-by-side-forecast-high.md`).
`LabelCandidateCollector` adds a `CENTER` temperature label at the window's temporal midpoint
only when no extremum, `LOCAL` peak/valley, or NOW dot sits within `CENTER_EXCLUSION_WIDTH_FRACTION`
(±25% of graph width, the middle half; `plans/261210-center-label-yields-to-middle-half-extrema.md`).
The free-floating annotations — the forecast delta (`+0.8 from forecast`), dominant station
(`knuq 71.6° @ 2:35 pm`), and "Actual temperature data from X" — search only below Android's header
band (`GraphLabelArea.contextRect` / `GraphLabelArea.headerBandBottomPx`, wired via
`TemperatureHeaderFit.headerBandBottomPx` with `HEADER_ROW_CENTER_DP = 15 dp` matching
`widget_weather.xml`; desktop's header sits above the canvas). Both shrink (`1.0/0.8/0.6`) and are omitted when nothing fits; the actuals-source annotation also tries
two lines before it is omitted (`DominantStationLabel.placeWrapped`). Left/right edge day-of-week
labels across all Android and desktop hourly graphs share `:shared` `HourlyDayLabelPlacer`, searching
top-to-bottom within `[max(graphTop, headerBandBottomPx), graphBottom]` while avoiding plotted curves
(`curveIntrusionInLabel`, `CURVE_PAD_DP = 2 dp`) and nav arrows before falling back to obstacle-only
slots so they clear Android's header band, curves, and bottom footer row
(`plans/261208-day-label-curve-and-arrow-avoidance.md`).
The hourly footer (time/date labels plus weather icons, shared across Android widgets, Android
fullscreen, and desktop via `:shared` `HourlyFooterLayoutPlanner`) stays a single inline row on
compact/medium home-screen widgets and desktop windows (`< HourlyGraphDefaults.STACKED_FOOTER_MIN_HEIGHT_DP`,
450 dp logical height) so the curve keeps maximum vertical height, and vertically stacks each
weather icon centered above its time/date label on very tall widgets (e.g. tablet 482 dp),
fullscreen, and tall desktop canvases (`>= 450 dp` via `logicalHeightDp`), keeping the rightmost
tick's icon and trimming per-slot horizontal width to `max(textWidth, iconSize)`
(`plans/261207-stacked-hourly-footer-tall-widgets.md`). Desktop's hourly plot bottom (`HourlyFooter.graphBottom`,
shared across temperature fill, cloud-cover/precip overlays, cloud-cover graph, and precipitation graph)
reserves `HourlyGraphDefaults.FOOTER_STACKED_TOP_GAP_DP` (2 dp scaled) above the footer band, matching
Android instead of leaving oversized bottom gaps on tall windows.
The hourly temperature Y-axis uses shared pixel-based label headroom (`:shared` `TemperatureAxisScale`:
mapping the visible span — forecast, in-window actuals via `visibleSeriesTemps`, and painted future
ghost curve, expanded to `MIN_SPAN_DEGREES` = 4 °F only when nearly flat — with negative bottom padding
(`BOTTOM_EXTRA_BREATHING_INLINE_DP` = `-6 dp` for inline footers, `BOTTOM_EXTRA_BREATHING_STACKED_DP` =
`-12 dp` for stacked footers) trimming blank font-metric whitespace below digit labels so troughs and low
labels sit tight above the footer while tall canvases and zoomed-in windows stretch vertically instead of
losing space to fixed degree buffers; `plans/261207-hourly-temp-vertical-stretch.md`).
On Android home-screen widgets (`hasHeaderOverlay = true`), `TemperatureAxisScale.topHeadroomPx` reserves
`minLabelTopPx = headerBandBottomPx` above the peak label (still capped at `MAX_HEADROOM_FRACTION` on
short widgets) so top value labels clear the overlaying header row, while Desktop and Android Fullscreen
(`minLabelTopPx = 0f`) keep full top-edge stretch; Android temperature annotations and
`TemperatureLabelEngine` scale dp gaps by `unitScalePx = density * labelScale` to match paints and
headroom on downscaled bitmaps (`plans/261208-hourly-graph-header-scale-and-day-label-consistency.md`).

The daily view's rain chance for a day (`date` 8am–8pm) or night (`(date − 1)` 8pm–`date` 8am, the
night whose midnight–8am morning falls on `date`, matching daily lows;
`plans/261222-night-rain-preceding-evening-window.md`) window is always the window's max
hourly chance (`DailyRainLabels.periodMaxima`, stored on the forecast row by `DailyHourlySummaries` so
days past the hourly store keep it) across every source, with no per-source combined-chance
boosting (`plans/261229-remove-combined-rain-chance-and-amount-tiers.md`; the dormant
`forecasts.hourlyDayPrecipCombined` / `hourlyNightPrecipCombined` columns remain nullable and unused).
Label, icon, bar colour, the source-comparison popup, Rain chance evolution, and the frozen
`daily_history` chance all read that resolved max; the hourly view draws raw per-hour values.
On the daily bar and night label, a forecast `%` is replaced by the window's forecast rain amount
whenever `DailyRainLabels.shouldShowForecastAmount` holds (uniform across today, future days,
tonight, later nights, and unmeasured finished nights): `100%` with any positive amount (`> 0`),
`>= 97%` with `> 0.15 in`, `>= 95%` with `> 0.20 in`, or `>= 85%` with `> 0.25 in`.

A daily column's icon comes from `:shared` `DailyIconName.resolve` inside `DailyColumnBuilder`: the
provider's native token (else its condition text), with rain-icon tiers sized from the daytime
(`8am–8pm`) chance when known (so 00:00–07:00 overnight rain shown on the between-column night label
does not inflate a dry/clearing day's column icon; falls back to the row's `precipProbability` when
daytime chance is unknown), turned into a cloud icon when a rain icon's daytime chance falls below
the day threshold, then the partly-cloudy floor from the daily cloud % (measured at
`DisplaySettings.cloudCoverHour`). Today's
column then lets the hourly forecast win a clear conflict (`DailyIconName.todayCurrentHourOverride`):
a daily icon without precipitation turns rainy when the header's rain % — the same
`PrecipProbabilityCalculator` call over the same header rain lookahead setting — is at least 70 %,
taking the wettest hour's rain-type icon in that window (rain / storm / snow at ≥ 80 %, "chance rain"
at 70–79 %). Otherwise the current hour (the newest site row at or before now, within 3 h) decides
cloud: a clear or mostly-clear icon becomes cloudy in a ≥ 91 % hour, and a cloudy or mostly-cloudy
one becomes mostly clear (clear night after dark) in a ≤ 25 % hour; neighbouring cloud steps never
switch. The icon therefore changes with the clock at the next repaint (about every 3 minutes), and
bar colour follows the icon. Providers' daily codes can contradict their own hours (Tomorrow.io sent
code 1000 "Clear" beside a 94 % day whose rain fell 5–9am). Trace: `TODAY_ICON_HOURLY` at VERBOSE
(`plans/261120-today-icon-hourly-rain-override.md`).

Daily night rain labels (the chance or amount between two columns) are placed by one scored search,
`:shared` `NightRainLabelPlacer`, run from `DailyRainLabelLayout.layoutNights`
(`plans/261116-night-rain-label-scored-placement-redesign.md`). The hosts measure ink, not line
boxes: low labels, icons, day names, Today's large overlay (`+1.3 fcst` / `59°`), and the label
itself become 1 px row bands
(`InkScan.rowBands`; Android rasterizes in `TextInk`, desktop in `DailyForecastGraph`), so open glyph
space (under a °, a 4's crossbar, between a sun's rays) is free. Both platforms lay out and draw
Today's large overlay before night rain labels and append its ink bands to Today's night obstacles,
so both adjacent night labels (Yesterday→Today and Today→Tomorrow) route cleanly around it rather
than being covered by it or splitting Today's BELOW stack
(`plans/261230-night-rain-label-avoids-today-overlay.md`). Every candidate on a 0.5 dp grid is
scored: centring between the columns (per dp²), distance below the preferred row (~6 dp under the
higher low's ink; linear plus squared, so big drops cost more), crowding inside 2 dp, and intrusion
inside 1 dp of other ink (0.5 dp corner to corner), which is large enough that any clear spot wins.
It never rises above the preferred row except toward a 1 dp tuck when room is short, and may pass
the day names' ink top by 1.5 dp only between names. The 85 % size is used only when full size has
no clear spot. Each column `D` places its preceding night (`(D − 1) 8pm → D 8am`) in the gap to its
left; column 0's gap is the left canvas edge, so its label targets that gap clamped inside
the edge margin (`NIGHT_AT_EDGE`), not the centre of its own low. The edge margin is 4 screen dp:
Android draws a downscaled bitmap and stretches it to the widget, so `NightInput.bitmapScale` scales it
(the device density alone made it ~10 dp on the Fold 4). Labels are placed in column order,
each avoiding those already placed. Weights live
in `NightRainLabelPlacer.Weights`; `nightRainLabel position` (tag `DailyRainLabelLayout`) logs the
chosen spot, each score term, the runner-up, and every obstacle box.

The header icon is the displayed source's forecast hour (`HeaderConditionIcon`), except while rain is
falling now: then it is blue teardrops only, no cloud, `ic_weather_rain_now_1` … `_14`, the count
from `RainNow.Now.drops` (`RainNowDrops`; 1 is the single trace drop, wider drops as the count rises;
`plans/261115-header-rain-now-dots.md`, `plans/261203-light-rain-teardrops.md`,
`plans/261203-radar-gradient-drop-count.md`). `scripts/generate-rain-now-icons.py` writes the icons
into both `app/` and `desktop/` drawables; `RainNowIconParityTest` keeps the copies identical. The
shared `RainNow` rule takes the strongest of three inputs (the most drops; `RainNow.Level` is the
coarse family for logs and Android's repaint key):

- the nearest official station's newest report (NWS or METAR rows only, ≤ 25 km, ≤ 75 min;
  raw METAR present weather, `VC*` ignored, by intensity: `+RA`/TS heavy (14 drops), `RA` raining (10),
  light `-RA` (4) and drizzle (3) light (NWS words likewise: "Light Rain" 4); without rain falling, a
  measured last-hour amount above trace — METAR `Pxxxx` or NWS `precipitationLastHour` — reads light
  (3) until the station's next
  report without one, unless `ObservedPrecip.gaugeFaultAt` flags the station's gauge as clogged/suspect
  over the rolling 24 h context, which suppresses phantom dry-hour `Pxxxx` drips while keeping active
  present-weather detection intact; `plans/261129-rain-now-station-hourly-amount.md`,
  `plans/261230-clogged-rain-gauge-and-active-rain-precip-qc.md`);
- the NOAA radar mosaic pixel at the site (`RadarNowSampler`, NWS coverage only, ≤ 25 min old). NOAA
  serves a smooth colour ramp, so drops follow the pixel's hue: blue 1, cyan 2, teal 4, green 6,
  yellow-green 8, yellow 10, orange 12, red/magenta 14, linear between; greyish (saturation < 0.25)
  is 1. Its family, also by hue: greyish or blue/cyan (≥ 180°) light, teal/green/yellow raining,
  orange/red/magenta heavy. Blue counts in `RainNow` only as `RADAR_TRACE`, so any station or
  Tomorrow.io light rain outranks it; `radar_frames`, `RadarArea` (strongest echo within 2 km, ranked
  by drops) and the daily radar labels read the same family, so green stays "rain" there
  (`plans/261130-rain-now-radar-trace-drop.md`, `plans/261203-radar-gradient-drop-count.md`);
- Tomorrow.io's 5-minute history (≤ 30 min), only while Tomorrow.io is the displayed source: drizzle
  3, rain 10, heavy rain 14.

`HeaderContent.build` takes the level as a required `rainNow`; Android resolves it per render in
`AndroidRainNow` (Room rows plus the radar sample in prefs), desktop in `desktopRainNow` (the snapshot's
rows plus the daemon's `~/.cache/weather-widget/radar-now.txt`). `RAIN_NOW` logs each change of level or drop count (`level=LIGHT drops=4 …`).
A level can change with no new data (a radar sample ages out), so Android's daily view does not skip
a same-day UI-only repaint when the level or drop count resolved now differs from the painted one
(`WIDGET_PAINT state=rain_now_changed`); desktop re-reads it every minute.
Left-cluster header tap routing is shared in `HeaderTapRouting`: temperature/delta toggles `DAILY ↔ TEMPERATURE`,
rain `%` toggles `PRECIPITATION ↔ DAILY`, and the weather icon follows rain `%` while `HeaderContent.Content.isRainingNow`
is true or temperature/delta otherwise.
Header date and source placement are standardized across Daily and Hourly views on both platforms
(`HeaderFormatter`, `HeaderContent`, `HeaderFit`; `plans/261208-shared-header-date-placement.md`):
`HeaderContent.sourceLabel` is always the bare short source name (`NWS`, `Meteo`, …) in the right
cluster so right-anchored action buttons stay pinned across views and pans, while
`HeaderContent.Content.dateText` (`EEE d` — today in Daily, `centerTime.toLocalDate()` in Hourly)
sits strictly to the **left** of the action buttons (`HeaderFit.dateLeft`: prefers widget horizontal
center when it fits cleanly inside `[leftCluster + gap, effectiveRight]` — where `effectiveRight`
also reserves Daily's `HOME` button slot via `HeaderButtons.Want.dateReservedButtons` so clicking
API sources never shifts the date — and otherwise right-anchors against `effectiveRight` so
left-cluster width changes never shift it either, dropping without narrowing buttons when room is
short; Android renders it on canvas in Daily and via `header_date_center` on API 31+ in Hourly).

Hardware keyboard keys (`:shared` `WidgetKeyShortcuts`, both platforms;
`plans/261129-desktop-space-key-cycles-views.md`, `plans/261227-android-keyboard-shortcuts.md`):
main view (desktop popup & Android `FullscreenWidgetActivity`): Esc closes (or dismisses an active
overlay on Android), ←/→ pan, ↑/↓ cycle the displayed source, Space cycles the view
`DAILY → TEMPERATURE → CLOUD_COVER → PRECIPITATION → DAILY` (`GraphSelector.nextWithDaily`), `t`/`c`/`r`
jump to temperature/cloud/rain (`GraphSelector.forKey`), and Home runs the header Home button action.
Detail screens (`ForecastComparisonWindow` / `ForecastComparisonActivity` and
`CurrentObservationsWindow` / `CurrentObservationsActivity`): Esc closes, ↑/↓ cycle the displayed
source, and ←/→ step days in Forecast Comparison. Desktop intercepts view keys in
`onPreviewKeyEvent` (`handlePopupPreviewKeyEvent`, `VIEW_KEY` log) and registers Home via
`onRegisterHomeKeyHandler` (`DesktopPopupViewKeysTest`, `DesktopHomeKeyTest`); Android intercepts
via `AndroidKeyShortcuts.dispatch` in `dispatchKeyEvent` (consuming both `ACTION_DOWN` and
`ACTION_UP` so a focused button does not take Space as a click, while passing modifier combos and
focused `EditText` input through untouched).

Radar rain (`:shared` `RadarRain`, both platforms; `plans/261129-radar-observed-rain-history.md`): each
`radar_frames` row is the strongest echo within 2 km of the site (`RadarArea`, the rain-now header icon's rule;
`plans/261130-rain-now-misses-real-rain.md`). Wet
`radar_frames` summarize per hour and per day (8am–8pm) / night window. A blue echo alone is "light
echo", a blue echo a nearby station confirmed is "sprinkles", green or stronger is "rain radar". Radar
labels and measured gauge amounts are sized by **amount of rain**, never by the forecast % rain chance
(`plans/261130-rain-label-size-by-amount.md`): `DailyRainLabels.amountFontScale(mm)` is a log curve from
`AMOUNT_FONT_SCALE_MIN` at `AMOUNT_MIN_MM` (0.01 in) to `AMOUNT_FONT_SCALE_MAX` at `AMOUNT_MAX_MM` (1 in),
times `DAY_AMOUNT_FONT_SCALE` on day labels or `NIGHT_SCALE` on night ones. Radar's amount is
`RadarRain.Summary.estimatedMm()`: each wet 10-min frame at its colour's rate (`RadarRain.rateMmPerHour`:
blue / green / heavy). `DailyColumn.dailyRainRadarMm` / `nightRainRadarMm` carry the estimate and
`dailyRainMeasuredMm` / `nightRainMeasuredMm` the gauge amount a label reads; "trace" keeps
`TRACE_FONT_SCALE`, and forecast % and forecast amounts are still sized by chance and days ahead
(`rainLabelFontScale`). Radar
never gives an amount and never means "dry", and it never enters `daily_history`'s measured columns. The
daily rain labels order a measured amount, then radar, then the forecast chance %. Today and tonight show
radar once it is seen. On the day label radar never hides the chance: the % (or forecast amount) and its
peak hour stay, and `DailyColumn.dailyRainRadarLabelText` stacks above them
(`DailyRainLabelLayout.DayLabels.radar`; `plans/261130-daily-radar-label-above-chance.md`). Radar takes
the day's main slot, without a peak hour, only when no other label exists. The night label works the same
way: its % stays and `DailyColumn.nightRainRadarLabelText` (`RadarRain.Kind.nightStackLabel`, "rain" for a
green echo) goes tiny under it at `amountFontScale(radarMm) * NIGHT_SCALE * NIGHT_RADAR_STACK_SCALE`, shrunk further so it is
never wider than the %. The % is placed as if the word were absent; the word shows only where its ink is
clear of every obstacle and earlier label and inside the canvas, else it is dropped
(`DailyRainLabelLayout.Placed.below`, `nightRadarWord skipped` at VERBOSE). `DailyColumn.dailyRainLabelIsRadar` and `nightRainLabelIsRadar` carry the flag so both platforms draw
it in `RadarRain.LABEL_ARGB`. Radar yields to gauge rain within an hour of it, across the 8am split
between a day's preceding night and daytime too: a gauge's hourly period (:55 to :55) and radar's
frames need not fall on the same side of the split for one shower (`RadarRain.DayNight.yieldingToGauges`,
the neighbour hours in `radarPeriods`). The months view draws no rain.

Rainfall-first hourly precipitation graph (`RainIntensityScale`, `ObservedRainTimeline`,
`RainShowerLabels`, `RadarStripHitTest`, `PrecipScrubLogic`; both platforms;
`plans/261231-rainfall-first-hourly-precip-graph.md`,
`plans/270101-precip-hover-zones-and-future-chance-labels.md`):
observed rainfall, NOAA radar intensity, station ground truth, and forecast/Nowcast amounts share one
perceptual intensity Y-axis (`RainIntensityScale`, occupying the lower `76%` of plot height:
`Trace → Light → Lt-Mod → Mod → Heavy` via `RainNowDrops.ofRadar` `1..14` and `mm/hr`), while the
rain-chance (`%`) curve is deprioritized to a quiet secondary overlay (`1.4 dp` muted past curve `< NOW`,
`1.8 dp` clearer future curve `>= NOW`, no heavy fill, and past + future `%` labels via
`ValueLabelEngine.computePrecipPlacements` — dimmer `COLOR_PAST_CHANCE_LABEL_ARGB` in the past and
clearer `COLOR_FUTURE_CHANCE_LABEL_ARGB` in the future, bounded below `headerBandBottomPx` on Android
home-screen widgets via `ValueLabelEngine.Geometry.minTopPx` and `HourlyHeaderBinder.headerBandBottomPx`
so `100%` peaks never enter the overlaying header row, and supplementing past-peak curves with future
start and mid-taper labels so dropping future rain chance never vanishes):
- **Past (`< NOW`)**: 10-min full-height intensity bars per wet `radar_frames` row colored by the 5-tier
  NOAA ramp (with translucent actuals-orange gap-fill from Tomorrow.io 5-min history / official stations
  only when no radar frame exists within `±15 min`); a bottom-edge orange `#FF9F0A` station ground-truth
  rail spanning contiguous active METAR falling-rain reports (`-RA`/`RA`/`+RA`/`+TSRA`), ending cleanly
  before the first post-shower dry report; bright-orange gauge tip dots at hours with measured `> 0 mm`;
  and compact 2-line inline callouts above each grouped shower (`RainShowerLabels`, e.g. `12:12–1:08p` /
  `mod · .01in`).
- **Future (`>= NOW`)**: 15-min Nowcast bars and hourly forecast `precipAmountMm` bars (clipped past the
  Nowcast window so they never double-stack) rendered on the exact same `RainIntensityScale`.
- **Two-zone hover/tap & 2-line shower/forecast detail (`ObservedRainTimeline.ShowerDetail`,
  `RadarStripHitTest.detailAtRain`, `PrecipScrubLogic`)**:
  - **Lower detail zone (`RadarStripHitTest.detailZoneTop`: bottom `28%` of plot height, min `36 dp`)**:
    hovering (desktop) or tapping (Android fullscreen) over any past shower bar, gauge dot, or future
    rainfall bar shows the 2-line detail card:
    - Past showers: Line 1 gives the radar span, peak, and merged intensity ramp (`Radar 12:12–1:08p (peak 12:21p mod) · …`, condensed to `start → peak → end` whenever a long storm exceeds `ObservedRainTimeline.MAX_RAMP_SEGMENTS = 6` tier flips); Line 2 gives nearest-station ground truth, dry time, hourly gauge tip, and any stronger nearby station within 10 km (`KNUQ -RA 12:35–12:55p (dry 1:15p) · .01in (hr → 1:55p)` or `KNUQ dry` for virga).
    - Future forecast & Nowcast bars (`ObservedRainTimeline.formatFutureDetail`): Line 1 gives the predicted rate + multi-hour total (`Forecast 3–4p · trace (.002in/hr)` or `Nowcast 3:15–3:30p · light (.03in/hr)`); Line 2 gives `Rain chance 35%` / `15-min slot ...`.
    - Official rain-gauge tip dots (`ObservedRainTimeline.formatGaugeDetail`): Line 1 gives `KNUQ rain gauge · 1:55p`; Line 2 gives `.01in measured (12:55–1:55p)`.
    - Also shown for past showers on Android widget tap of `radar_strip_touch_zone` (API 31+, falling back to legacy `RadarRain.detailText` when no grouped shower is present). Both desktop hover and Android fullscreen wrap long lines cleanly on `" · "` boundaries (`RadarStripHitTest.wrapText`).
  - **Upper ~72% zone (and dry gaps in the lower zone)**: desktop hover (and Android fullscreen long-press + drag scrub) shows a compact single-line rain-probability readout pill anchored near the curve dot (`PrecipScrubLogic.resolve`, e.g. `2p · 49%` or `1p · 73% · .05in/hr`, suppressed over `Radar`/`Sim loop` pills), while upper-zone taps on Android fullscreen cycle hourly zoom cleanly.

Rain graph amount labels: in day/night mode (desktop always; Android at the zooms that use
`RainPeriodSelection.Mode.DAY_NIGHT`) each window is one block (`RainWindowLabels`, both platforms;
`plans/261129-rain-graph-grouped-window-labels.md`): a small heading that alternates every 3 minutes
between "8a–8p" / "8p–8a" and "Day" / "Night" (`RainWindowLabels.headingStyleAt`), then "Pred" and
"Act" lines (small word, full-size amount), then the radar note; empty lines are left out. A block with an
Act line sits over the window's elapsed hours, as Act did; it is placed as one box by
`RainAmountLabelPlacer.placeBox`. The window-total and per-hour modes keep single-line labels.

Precipitation graph pills (`SimLoopPill`, both platforms): **Radar** and **Sim loop** are both
offered globally for every weather source whenever the graph has a location (`SimLoopPill.availability`;
API 31+ on Android, always on desktop), placed in plot empty space by `SimLoopPill.placeRadarAndSimLoop`
(Radar first so live observed radar wins if only one fits). Tapping **Sim loop** opens the unified
rain map loop (`OpenMeteoRainLoopActivity` on Android, `OpenMeteoRainLoopWindow` on desktop), which
are thin shells over `:shared` `RainMapSession`, `RainMapFormatting`, `RainLoopTime`, `RainMapStyle`,
and offline `BaseMap`:
- Inside CONUS (`HrrrCoverage.contains`), defaults to **HRRR 3 km** simulated future radar
  (`HrrrForecastRepository`: IEM `mesonet.agron.iastate.edu` 18 h hourly `400×400` `EPSG:4326`
  transparent PNGs with per-run disk cache, `Radar` (`REFD`) intensity and `Type` (`REFP`)
  rain/snow/ice layers) with a toggle to switch to **Open-Meteo 48 h** (and a one-tap fallback on
  HRRR error) using the same Wide ±8° / Detail ±2° map framing (`plans/261204-sim-loop-hrrr-highres-maps.md`).
- Globally (and when toggled from CONUS), **Open-Meteo** (`RainGridRepository`, 1 h per-zoom disk
  cache, `RainGrid` / `RainGridRaster`) renders `Amount` (mm/h), `Chance` (%), and cumulative `Total`
  (mm) layers over Catmull-Rom spatial + linear temporal interpolation (`plans/261204-sim-loop-open-meteo-always.md`).

The header's rain percentage scans forward by `DisplaySettings.headerRainLookaheadHours` (1–8 h,
default 1 h, 6 h before 2026-11-20; installs that never moved the slider follow the default; Settings → **Header** on both platforms) from `now` in every view: panning or switching
views never changes it, and its daily fallback is always today's row
(`plans/261119-header-rain-constant-across-views.md`). Android reads it from the same now-centred rows as
the current temp (`HeaderContent.nowRowsWindowMs`: the current-temp window stretched to the longest
lookahead; the temp cuts them back to its own window), never from a view's panned graph rows. Desktop
reads its full forecast. `DayClickResolver.TODAY_LOOKAHEAD_HOURS` stays fixed at 6 h to match
`ZoomStage.WIDE`. Shared display defaults, integer slider bounds (`IntSliderSpec`), clamping, and diffs
live in `DisplaySettings` (`:shared`) and are mirrored into Android's `WeatherDisplayPreferences` and
Desktop's `DesktopSettings` (`plans/261118-header-rain-lookahead-slider.md`).

Daily cloud cover (driving the daily bar's sky split, daily icon partly-cloudy floor, and
`DaySourceComparison`'s Cloud column and legend) is measured at `DisplaySettings.cloudCoverHour`
(valid `0..23`, default `12` / noon; Settings → **Cloud cover measurement hour** on both platforms). The
Settings slider spans 8am–8pm (`DisplaySettings.CLOUD_COVER_HOUR_SLIDER`), while its companion
**"Set to current hour"** button uses `DisplaySettings.approximateCurrentHour(now)` (rounded half-up
at `:30`, unclamped `0..23`) and may set early-morning or late-night hours outside the slider; a
**"Set to default (noon)"** button resets it back to `12`.
`DailyNoonCloudCover.forColumn` reads stitched `hourly` at the configured hour first across past,
today, and future days (so changing the setting updates every day within loaded hourly immediately),
falling back to `daily_history.noonCloudPercent` / `forecasts.noonCloudPercent` when hourly is absent.
Both `ForecastPersistRun` (`DailyHourlySummaries`) and `DailyHistoryRun` (`DailyHistoryMaintenance`)
write the active `cloudCoverHour` into those existing columns (`plans/261203-cloud-cover-measurement-hour-setting.md`).

Visible cloud cover across forecast curves, actual curves, daily bars, and text readouts goes through
`VisibleCloudCover` (`:shared`): when vertical bands are present, it computes the opacity-weighted
maximum `max(low, mid, 0.40 × high)` (clamped `0..100`) so opaque low/mid overcast reads `100%`
while pure thin high cirrus dampens to `40%`, falling back to `total` when no band is reported. In
station blends (`MetarCloudBlender`), `CeilometerBlindSpot` drops an automated `CLR` whenever a
sibling reports any cloud cover strictly above `3,658 m` (12,000 ft) or a mid/high-band `BKN`/`OVC`
deck (`≥ 75%`) at or above `3,000 m` (~10,000 ft) while keeping human `SKC` and low-deck spatial
variation intact (`plans/261228-opacity-weighted-max-cloud-cover.md`).

The daily view's morning fog is a see-through ellipse over each bar's cold end, wider than the bar and
under the labels (`plans/261111-daily-bar-morning-fog.md`). `DailyColumnBuilder` resolves it through
`DailyMorningFog`, one rule for every column:

- **Observed fog** (`daily_history.observedFog*`) combines with the provider's whole-morning forecast:
  the forecast row's `fogLevel`/`fogTopTemp`/`fogVisibilityMi`/`fogPredawn` (`ForecastMorningFog`,
  computed at persist time from the fetch's hourly visibility and words over 00:00–12:00, carried
  forward like noon cloud), else the stored hours. A download that starts after midnight is judged on
  the stored newest-per-hour rows, which the persist reads from the fog window's 00:00, so a later
  all-clear fetch clears an earlier fetch's fog
  (`plans/261117-today-fog-stale-forecast-and-nws-metar-history-fill.md`). A fetch made after the fog keeps it on today and
  past days (`plans/261111-today-fog-whole-morning.md`).
- **Observed no fog** (level 0), **only a saturation hint** (level 1, no fog or mist reported), **or
  METAR-backed light mist** (level 2, `> 1 SM` `BR` when the actuals provider is `NWS`/`METAR`): the
  stations win for the hours already gone. Only forecast fog from the current hour to noon counts,
  combined with the observed mist/hint, so after noon and on past days elapsed false dense forecasts
  are vetoed (`plans/261112-observed-no-fog-vetoes-forecast.md`,
  `plans/261216-hourly-fog-intensity-and-live-damping.md`).
- **Live clear-station damping (Today only, `LiveFogContradiction`):** when no real fog proper
  (`>= FOG`) has been observed yet today and the nearest fresh station (`≤ 75 min`, spike-filtered)
  reports clear skies (`> 1 SM`, no `FG`) while the displayed source's **current hour** already
  forecasts fog, Today's forecast ellipse opacity is damped (`0.35×` when the current hour forecasts
  `DENSE < ¼ SM`, `0.65×` when it forecasts `FOG ¼–1 SM`, never below observed mist's own opacity).
  Models agreeing with clear skies now (fog only starting later), real observed fog, and future days
  stay at `1.0×`, and damping lifts immediately once a station reports `≤ 1 SM` / `FG`.
- **No observation** (future days): the forecast alone.

`ObservedMorningFog` counts a foggy station report (above the hint) only while it is **active**, meaning
it is its station's latest report and less than 45 minutes old, or once the same station's previous or
next report **confirms** it by being foggy too. A lone report between clear ones (KNUQ 2026-11-16
`M1/4SM HZ` between 8 SM and 10 SM CLR) shows while it is current and then drops out of the level,
visibility and top. When the nearest station itself reports no fog/mist and is not precipitating, two
combined low-ceiling signals still qualify as **at most `FogLevel.LIGHT`** (soft mist tier, never
`FOG`/`DENSE`): (1) a local `BKN`/`OVC`/`VV` ceiling `≤ 1,000 ft` (`305 m`) corroborated by another
non-spike station within `10 km` reporting non-precipitating `FG`/`BR` within `±45 min` (`vis ≥ 1.5 SM`),
or (2) a confirmed/active local very-low ceiling `≤ 500 ft` (`152.4 m`) with visibility `< 10 SM`
(`vis 3–6 SM`; `plans/261217-low-overcast-fog-corroboration-and-lift.md`). Today's fog is recomputed live,
so no stored state is involved; `FOG_SPIKE_DROPPED` (VERBOSE) logs each one the daily recompute drops
(`plans/261116-isolated-fog-report-counts-only-while-active.md`).

`FogPatch` plans the nested ovals (height from the low to the burn-off temperature of the fog proper,
layers gathered toward the low so the top fades, opacity and width from the lowest visibility via
`FogOpacity` / `FogPatch.style`; `plans/261215-tiered-dense-fog-indicators.md`): the full dense visual
(90 % alpha, 1.30× width, power 2.0) is reserved for ≤ 30 m pea-soup fog, stepping down by optical
density through 100 m (78 % / 1.24×) and 200 m / ⅛ SM (65 % / 1.18×) to 42 % at 1 SM (1.10×); mist
above 1 SM stays a soft 32–40 % band (1.10×) with a gentler outer falloff (power 1.15 at ≥ 1 SM,
ramping smoothly to 2.0 by 200 m so light mist reads clearly past Today's bars on pure-black OLED
and desktop), and a
saturation-only hint draws nothing. Whenever Today draws visible fog, its frosted-glass column
highlight panel is omitted (`TodayColumnHighlight.shouldDrawPanel`) so the panel's ~12 % white fill
and vertical edges do not mask faint mist against the dark background. Fog whose every hour or report came before that day's sunrise at the site
(`MorningFog.predawn`) draws petite: ⅓ the height and ½ the width, opacity unchanged. Combined fog is
pre-dawn only when both sides are. `DailyBarRenderer` and `DailyForecastGraph` only fill the ovals.

Fog/low-stratus lift/start time and hourly ground fog (`plans/261215-dense-fog-lift-and-hourly-fog-band.md`,
`plans/261216-upcoming-dense-fog-header-tag.md`, `plans/261217-low-overcast-fog-corroboration-and-lift.md`):
- **Header (`ActiveFogLift` + `HeaderContent` + `HeaderFit`):** three priorities sharing the same
  compact header slot (9 dp / 8 sp, `#D0DAE2`, suppresses `"from yest"`, narrows buttons to
  `minButtonWidth` on phone widths, drops when it still cannot fit, strictly isolated to the
  displayed source):
  - **Header icon precedence (`HeaderContent.build`, `plans/261227-dew-point-and-dense-fog-header-icon.md`, `plans/261227-header-icon-observed-cloud-cover.md`):**
    1. `RainNow` (live rain/drizzle/radar/gauge `Pxxxx` → blue raindrops, highest priority).
    2. Live observed dense fog (`ActiveFogLift.resolveHeaderState(...).observedDenseActive`: nearest
       fresh station in an active `≤ ¼ SM FG` run across all displayed sources) → `ic_weather_fog_dense`.
    3. Forecast icon (`HeaderConditionIcon`), which also upgrades non-precipitation hourly rows with
       `visibilityMi ≤ 0.25 mi` (e.g., OWM `"Clouds"` at 0.03 mi, Open-Meteo `"Light Fog"` at 0.06 mi)
       to `ic_weather_fog_dense`, and applies fresh blended station cloud cover
       (`MetarCloudBlender.latestObservedCloudCover`, via `HeaderFogState.observedCloudCover`) as a
       cloudiness floor on sky-only and chance-of-rain icons (`max(forecast, observed)`) so real
       observed overcast overrides an optimistic sunny/partly-cloudy forecast without letting an
       `AUTO CLR` blind spot erase high clouds. Clear saturated nights (`10SM CLR T==Td`) keep their
       clear icon.
  1. **Active dense-fog lift (`Kind.LIFT`, `"Fog lift 11a"`):** while the nearest fresh station
     reports dense fog (`≤ ¼ SM`, `≤ 75 min`, spike-filtered) — or remains in fog proper (`≤ 1 SM` /
     `FG`) within an uninterrupted dense-fog run (up to 6 h lookback; clears immediately once
     visibility rises above `1 SM`) — and the displayed source itself forecasts fog with a clear hour
     ahead (`< MorningFog.heightLevel(strongest)`).
  2. **Upcoming dense-fog start (`Kind.START`, `"Fog 8a"`):** when observed dense fog is **not**
     active, if the displayed source itself forecasts dense fog (`< ¼ SM`) starting strictly after the
     current hour within 6 h — and neither the current hour nor an uninterrupted `>= FOG` run leading
     into it already reached dense fog — stopping as soon as the start hour arrives (localized via
     `source_compare_col_fog` on Android).
  3. **Active low-stratus / corroborated light-fog lift (`Kind.LIFT`, `"Fog lift 1p"`):** when neither
     Priority 1 nor Priority 2 fired and the nearest fresh station reports non-precipitating fog
     proper (`>= FOG`), local low ceiling (`≤ 1,000 ft`) + local or nearby (`≤ 10 km`) `FG`/`BR`, or
     confirmed very-low ceiling (`≤ 500 ft`) + `< 10 SM`, scans the displayed source's daytime hourly
     forecast (`sunrise − 2 h` to `sunset`, within 10 h) for fog clearing first, else
     `cloudCoverLow ?: cloudCover` dropping from `≥ 60%` now to `< 50%` before sunset. Sources that
     forecast neither fog nor overcast clearing now show nothing — except **NWS**, which falls back to
     the nearest corroborating NWS Aviation TAF (`TafLiftResolver` over cached `TafSnapshot`, within
     `35 km`, `≤ 6 h` old; `plans/261217-aviation-taf-fog-lift.md`) when NWS's gridded hourly forecast
     missed active dense fog (Priority 1) or daytime low stratus (Priority 3), ignoring transient
     `TEMPO`/`PROB` groups and returning the first prevailing `FM` (`timeFromMs`) or `BECMG`
     (`timeToMs`) clearing period (no `FG`/`BR`, vis `> 3 SM`, ceiling `> 1,500 ft`). TAF refresh
     cadence and cache stores (`AndroidTafStore`, `FileTafStore`) live in
     [forecast-and-observation-cadence.md](forecast-and-observation-cadence.md).
- **Hourly ground-fog band (`HourlyFogBand`):** Temperature and Cloud Cover graphs draw a clipped
  layered mist band along `graphBottom` for **fog proper and up (`≤ 1 SM` / `FG`)** — light mist
  (`> 1 SM`) stays off — with **per-hour height and opacity** scaling via seamless progressive
  level-set half-ellipses (`1 SM` → `10%` height / `42%` alpha, `200 m` → `22%` / `65%`, `100 m` →
  `26%` / `78%`, `≤ 30 m` → `32%` / `90%`). Past hours read observed METARs; while observed dense fog
  is active, it bridges continuously through `now` and through the displayed source's clearing hour;
  when a fresh clear station contradicts the current hour's forecast fog, the busted current hour is
  suppressed under the `now` dot and the contiguous forecast fog run immediately following it is
  damped (`0.35×` / `0.65×`, height softened proportionally), leaving tomorrow's independent fog
  untouched (`plans/261216-hourly-fog-intensity-and-live-damping.md`).
- **Forecast Comparison (`DaySourceComparison`):** a conditional `Fog` column (`100m →11a`, `—`,
  sortable densest-first) appears only on days where at least one source forecasts dense fog, paired
  with a legend summary of observed dense fog (`Observed dense fog: 200m (active)` / `(cleared 10:35a)`)
  backed by persisted `forecasts.fogClearedAt` and `daily_history.observedFogClearedAt`; on **Today**
  only, a lowest-priority `T−Td` column (`SortColumn.DEW_SPREAD`, drops first before `Now` when narrow,
  sortable smallest-spread-first, tinted teal at `≤ 1.0 °C` / icy blue on frost) shows each source's
  interpolated forecast temperature-minus-dew-point spread now when width allows (`HEADER_RAIN_MIN_GAP_DP`),
  paired with a ground-truth `Observed T−Td` summary line (`Observed T−Td: 0.0° (KNUQ 50°/50°)`) from
  the nearest fresh observation (`OBSERVED_DEW_MAX_AGE_MS`, 2 h; shown whenever the column is visible or
  observed air is saturated).
- **Hourly dew-point curve & saturation/frost halo (`DewPointSeries`, `DewPointMath`;
  `plans/261227-dew-point-and-dense-fog-header-icon.md`):** always rendered on the Hourly Temperature
  graph on both Android (`DewPointCurveRenderer`) and desktop (`TemperatureGraph`), **clipped strictly
  to the temperature graph's own Y-axis** (never stretching `minTemp` downward on dry days). Past hours
  read observed `observations.dewPointF` (with `rawMetar` fallback for pre-migration rows; nearest
  official station + >75 min secondary gap fill, split across >3 h gaps) as a thin solid muted-teal line
  (`#4DD0E1`); future hours read `hourly_forecasts.dewPointF` (ingested from all 7 sources: NWS,
  Open-Meteo `dew_point_2m`, Silurian `dewpoint_temperature`, Tomorrow.io `dewPoint`, OWM
  `main.humidity` via Magnus-Tetens, WeatherAPI `dewpoint_f`, Google `dewPoint`) as a short-dashed
  teal line starting on the forecast curve at the latest observation timestamp (no vertical cliff). Wherever `T - Td ≤ 1.0 °C` (`1.8 °F`), a soft saturation halo draws behind
  the overlapping curves (teal `#4DD0E1`, shifting to icy blue `#80D8FF` when `T ≤ 34 °F` for frost risk).
  Desktop surfaces `DewPointMath.formatHoverReadout` / `formatHoverPill` (`Dew 55° · 1pm` /
  `Dew 48° · Saturated · 8am`) in both `NowDotStationsPopup` and the curve-hover pill. On tall /
  fullscreen canvases (`plotHeightDp >= DewPointLegend.MIN_PLOT_HEIGHT_DP`, 180 dp) where the
  dew-point curve enters the visible Y-axis, shared `DewPointLegend` places a tiny muted-teal
  `— Dew point` legend last via `GraphEmptySpaceFinder` (omitted on compact 1–2 row widgets, dry
  days, or crowded plots; `plans/261227-hourly-dew-point-legend.md`).

Android's `WeatherWidgetProvider` and interaction coordinators route widget actions, serialize
interactions per widget, load cached state, and paint through the widget render pipeline. RemoteViews
cannot describe arbitrary touch regions, so renderers and click routing must agree on the same geometry.
Bitmap or label changes therefore require runtime visual and interaction verification, not only unit
tests.

The desktop popup mirrors the shared views and state but uses Compose and desktop navigation/window
hosts. Settings and behavior changes normally require both platform UIs.

Android also ships a full-screen interactive viewer (`FullscreenWidgetActivity` + `FullscreenWeatherView`
+ `FullscreenOverlayCardBuilder`, opened directly from `MainActivity` or from the optional lowest-priority
`HeaderButton.FULLSCREEN` expand icon on the home-screen widget; `plans/261206-fullscreen-interactive-widget-desktop-parity.md`)
for desktop interactive parity on touch devices. Both desktop (`DesktopWidgetPopup`, `NowDotStationsPopup`,
`CloudCoverGraph`, `PrecipitationGraph`) and Android full-screen share the pure `:shared` interactive
modules:
- `HourlyZoomCurve`: continuous `zoomFactor in 0f..1f` span curve (~4 h tight to 30 d back / 7 d forward),
  anchored to `ZoomStage` (`WIDE` 18 h → `NARROW` 4 h → `TWO_DAY` 48 h → `WIDE`, always all three stops
  with no Hourly Zoom settings controls; `plans/261209-remove-hourly-zoom-settings.md`).
- `InteractiveWeatherState` & `InteractiveWeatherController`: pan, continuous zoom, body-tap `ZoomStage`
  cycling, history-biased daily zoom-out with seamless `DAILY ↔ MONTHS` transitions (`MonthsZoomController`),
  header tap routing, Home, and Back rules (on Android Fullscreen, Back steps `MONTHS → DAILY` or closes
  directly from Hourly/Daily; Home stays visible in Daily view on the primary API too — stepping back
  from Hourly/Months/non-primary/panned-away Daily as usual, and exiting Fullscreen via `finish()` once
  in Daily view on the primary API with today in view; leaving Fullscreen or switching source syncs
  changed `viewMode`, offsets, and nearest `ZoomStage` back to the owning home-screen widget and repaints
  it; `plans/261210-sync-fullscreen-display-mode-to-widget.md`,
  `plans/261214-fullscreen-daily-primary-home-exits.md`).
- `GraphPopupPositioner`, `TemperatureOverlayLogic`, `CloudScrubLogic`, `PrecipScrubLogic`, and `RadarStripHitTest`: shared
  hit-testing, station selection, scrub-readout clamping, and floating overlay placement (Now-dot nearest
  official station card, live 1-second `20m` observation age card, forecast-delta explanation card,
  clickable NWS dominant-station link via `StationHistoryUrl.forContribution`, live 1-second header
  source schedule card backed on Android by `AndroidFetchScheduleReader` → `FetchScheduleSnapshot` with
  live 1-second `refreshLight` pref re-reads and `StoredDataSeen` live reloads while open, Cloud Cover
  scrub pill, and Precipitation inline radar-strip shower detail pill).
- `FullscreenHeaderSpacing` (built on `HeaderButtonZone`): width-responsive right-side header button zones
  and symmetric source-pill margins (`52 dp × 44 dp` touch targets with `10 dp` pill margins on wide screens
  such as Fold inner displays, clamping smoothly toward `26 dp` / `2 dp` on narrow cover screens;
  `plans/261207-fullscreen-header-button-spacing.md`).
- `NoticePillStyle` & `PopupNoticeSlot`: shared visual tokens (compact bottom-center dark rounded pill,
  fixed `14 sp`) and single-slot notice precedence (`noHourly > location/history > refresh`) used across
  desktop (`NoticePill` / `RefreshNoticePill` in `DesktopWidgetPopup` and data windows) and Android
  (`widget_message_banner` in `widget_weather.xml`, `fullscreen_banner` in `FullscreenWidgetActivity`,
  pinned to `NoticePillStyle` by `NoticePillTokenParityTest`;
  `plans/261214-unified-notice-pill-cross-platform.md`).

## Desktop process model

The packaged desktop app uses a long-lived daemon and an ephemeral UI process:

- The daemon owns weather storage, fetch loops, configuration, power/network/presence monitoring, tray
  integration, and the panel IPC sockets (`weather.sock` for legacy XFCE genmon Pango XML and
  `weather-panel.sock` for multi-format `genmon`/`waybar`/`polybar`/`plain`/`json` via
  `PanelOutputFormatter` and `PanelIpcServer`).
- The UI process hosts Compose windows and exits when its last window closes; the daemon can remain
  alive to serve background work and panel requests.
- The UI process fetches nothing that stores data. Every refresh, viewing refresh, location change,
  on-demand hourly day and deep-history pull is a `FetchRequest` line over `fetch-request.sock`; the
  daemon runs it on its own scope (`FETCH_REQUEST start|done|reply_dropped`), so closing the last window
  mid-fetch costs nothing. The UI reloads from the database when the reply comes. Display-only network
  (radar, rain loop, location lookups) stays in the UI. `UserRefreshScopeGuardTest` pins this.
- Last-launch-wins uses `.quit-<launchId>` trigger files, with file watching and a polling fallback.
- Settings → **Desktop & Startup** (`SettingsSection.DESKTOP_INTEGRATION`, desktop-only) exposes an
  in-app XDG autostart toggle (`DesktopAutostart` managing
  `${XDG_CONFIG_HOME:-$HOME/.config}/autostart/weather-widget-desktop.desktop`) and copy-ready
  `weather-widget-panel` commands. Development autostart can also launch the repo-local
  `createDistributable` output through `scripts/desktop-app-launcher-and-autostart.sh`.

Operational commands and IPC details are in [operations](operations.md).

## Observability

The shared `Log` router separates ephemeral traces from persistent diagnostics. VERBOSE is for frequent
render/poll events and is not persisted; DEBUG and above can reach `app_logs`, so those events must be
sparse and useful in queries.

Android's `ProcessExitLogger` records `ApplicationExitInfo`, including native/process deaths that a JVM
crash handler cannot explain. Sync stages, widget lifecycle/interactions, fetch plans, source gates,
and history maintenance have structured log tags. Use these plus database state and screenshots as the
first evidence when investigating runtime behavior.

## Verification

The test pyramid is pure JVM logic first, Robolectric for Android dependencies, MockK only where
coupling is unavoidable, and instrumented tests for real rendering/view/SQLite behavior. Shared Host
contract suites pin cross-platform persistence parity. See [testing strategy](testing-strategy.md) for
categories and commands, and [operations](operations.md) for safe device inspection.
