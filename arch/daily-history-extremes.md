# Daily-history temperatures and provenance

`daily_history` combines several kinds of value in one daily row. They are related, but they are not
interchangeable measurements.

## Field meanings

| Fields | Meaning |
|---|---|
| `computedHighTemp` / `computedLowTemp` | Location actual: the shared observation/analysis blend for the site |
| `apiHighTemp` / `apiLowTemp` | Provider or station actual selected for the row, when available |
| `forecastHighTemp` / `forecastLowTemp` | Frozen forecast used for the past-day comparison |
| `priorForecastHighTemp` / `priorForecastLowTemp` | Previous day's forecast for this date, selected at the shared cutoff rules |
| `nativeDailyHighTemp` / `priorNativeDailyHighTemp` | NWS native daily `MaxT` paired with `forecastHighTemp` (same-day) and `priorForecastHighTemp` (yesterday's forecast), archived so multi-season accuracy of NWS hourly-max vs. native `MaxT` can be compared across 18 months (`NwsDailyMapper` uses the combined hourly max for NWS daily `highTemp` whenever local hours 12–16 are covered, keeping `MinT` for lows; `plans/261210-nws-daily-high-from-hourly-and-archive-native-max.md`). Null for non-NWS rows and pre-migration rows |
| `actualsSource`, `apiStationId`, `apiStationDistanceKm`, `lastWriter` | Provenance used for selection and auditing |
| `observedFogLevel` / `observedFogTopTemp` / `observedFogVisibilityMi` / `observedFogPredawn` / `observedFogClearedAt` | The morning's observed fog from the source's actuals provider (`ObservedMorningFog`): level code (0 = none, 1 hint … 4 dense), burn-off °F, lowest visibility, whether every foggy report came before sunrise (drawn petite; null on rows written before the column reads as daylight fog), and epoch ms of the first clear report after the fog (null while ongoing or pre-migration). Written by `DailyBlendRecomputeRun`; a recompute that cannot judge fog keeps the stored values |

A missing provider actual must remain null rather than being silently replaced with a forecast.
Display fallbacks and accuracy-baseline fallback are separate decisions with their own shared rules.

## Location blend

The blend combines retained observation/analysis rows with hourly context through shared actuals
code, including `ActualTemperatureSeriesBuilder` and `ActualsAggregator`. Station selection,
quality control, inverse-square distance (`1/d²`), personal/RAWS station weighting, coverage, and
gap handling all affect the result. Both temperature blend estimators
(`ActualTemperatureSeriesBuilder` and `SpatialInterpolator`) apply the shared Gaussian time-decay
factor in `ObservationOrigin.timeDecayFactor` (`σ = 45 min`, hard cutoff at `BLEND_MAX_AGE_MS = 3 h`;
`plans/261216-gaussian-temperature-blend-time-decay.md`): flat near zero so normal METAR reporting
cadences keep nearby official stations dominant, and steep past an hour so stalled stations yield
cleanly to fresh observations. For active cohorts of at least 3 stations, both estimators also apply
the shared blend-time spatial peer-consensus outlier taper (`SpatialOutlierWeight.multipliers`;
`plans/261217-spatial-outlier-blend-downweight.md`): using leave-in cohort `median` and `2 × MAD`,
stations stay at full weight up to `max(8 °F, 1.5 × 2×MAD)`, taper smoothly via Tukey biweight
between there and `max(12 °F, 2.5 × 2×MAD)` (`SUSPECT`), and drop to `0.0` at or beyond the upper
cutoff (`IGNORED`, also blocked from winning the `NEAR_ZERO_KM` snap and skipped as a
`before`/`after` interpolation or extrapolation anchor for other timestamps so a single bad report
cannot create twin humps on either side of its timestamp). Stored rows are never
mutated, so the blend self-heals if peers confirm a genuine front, and the Blend tab and station
cards mark suspect/ignored stations on both platforms.
Hourly forecasts can provide change-over-gap context; this is why the blend is not automatically the
same thing as an independent thermometer measurement. The stored recompute takes that hourly by one
shared rule on both platforms (`ActualsAggregator.aggregateStored`): every source at the site over the
same window as the observations, so each source's row extrapolates against its own forecast.

The recompute itself is `DailyBlendRecomputeRun` on both platforms: one whole local day at a time
(observations over the day ± 24 h), reaching 9 days back, skipping a day whose observation signature
and resolved actuals providers are unchanged since it was last reduced (forced on the repair paths), and reading the day's existing
rows by their exact date key before `DailyBlendWrite` plans field-limited updates. Rows are filed
under the rounded site (`DailyHistoryKey`); the 2026-10-25 migration merged older raw-fix fragments,
newest first with gaps filled from the others.

`StoredBlendGuard` keeps a past day's stored high/low only when the provider's readings miss the
pre-dawn or afternoon window. `DailyBlendRecomputeRun.WRITE_RULES_VERSION` is part of the skip
signature; bump it when the write rules change so days with unchanged readings are rebuilt once.

### The daily view's actuals read

`DailyActualsAssembler.assemble` (both platforms) returns stored past rows plus a live blend of today
for the **caller's sources only**: a source that borrows a listed source's provider is not blended
(`ActualsAggregator.aggregate(sources = …)`). The recompute passes no list and still builds every
displayable source, which accuracy needs. Within one `aggregate` call, observed rain is reduced once
per provider's rows and date, and the forecast fallback stays per source (`AggregateStats.rainReductions`).

Rain has its own provider (`ActualsProviderResolver.rainProviderIdFor`/`rainProviderIdAt`): the
source's actuals provider when that feed measures rain (`WeatherSource.actualsCarryRain`), else the
gauges — NWS inside NWS coverage, METAR elsewhere. Tomorrow.io's five-minute history (Tomorrow.io
rejects rain fields at `timestep=5m`) and OpenWeatherMap carry no rain, so their past-day amounts,
today's measured amount and the hourly "Act" (`ObservedPrecip.rowsForActualsOf`, also
`HourlyActualsArchiveRun`) read the gauges while their temperatures stay their own. Past days never
fall back to forecast rain, so before this their rows held NULL rain and the daily label showed the
forecast chance. `ActualsFeedPolicy.rainFeedFor` makes the fetch side ask for the gauges too
(`requiresFeed`, `currentTempFeeds`, `borrowers`, `SourceFetchGate.actualsFeeds`); the recompute's
skip signature includes the rain providers (`plans/261120-rain-actuals-from-gauges-for-rainless-feeds.md`).

`ObservedPrecip.byHour` files a gauge report into the hour of the routine hourly report that closes its
period: the station's routine minute is the one its hourly precip groups (`P`) were filed at, else its
most common minute in :45–:59, else its most common minute (ties to the later). KNUQ files every 20
minutes (:15/:35/:55), and a bare "most common minute" once split one shower differently on Android and
desktop (`plans/261129-routine-minute-tie-splits-rain-hour.md`). An `AO2` period with no `P` group and
no `PNO` counts as measured dry (`0 mm`) only when the station reported no active precipitation in that
period (`RA`/`DZ`/`SN`/etc. or remarks `RAB`/`RAE`); active precipitation without a `P` group is treated
as unknown so a nearby working gauge can supply the hour. In addition, `ObservedPrecip` evaluates each
report station's rolling `±24 h` window (`GAUGE_QC_WINDOW_HOURS`) for clogged/silent tipping-bucket
gauges (`GaugeFault`, logged on transitions as `OBSERVED_PRECIP_GAUGE_QC`): `SILENT_DURING_RAIN`
(`>= 2` non-drizzle active-precip hours missing `P` while max rain-hour amount stays `<= 0.60 mm`) or
`DRY_TRICKLE` (`>= 3` consecutive or `>= 4` total dry-weather hours emitting tiny `<= 0.85 mm` `P`
trickles with no precip wx/remarks, leaving healthy gauges with broken present-weather sensors intact).
A suspect station is quarantined for that period so the next nearest working gauge within 25 km takes
over, and healthy days before a clog or after maintenance remain trusted
(`plans/261230-clogged-rain-gauge-and-active-rain-precip-qc.md`). Android's `PrecipViewHandler` pads
its hourly observation read by `GAUGE_QC_CONTEXT_MS` (24 h) to match desktop's multi-day snapshot and
`ActualsAggregator`'s `±24 h` window.

Radar is not a measurement and never enters these columns. What radar saw over the site is kept in
`radar_frames` (same 18-month retention) and only labels a day or night no gauge measured rain on
([Rendering and interaction](ARCHITECTURE.md#rendering-and-interaction)).

Android's startup paint runs in two passes (`WidgetStartupCoordinator`). The first paints from
`DailyActualsAssembler.assembleStored`: stored rows through today, no blend. A source's stored today
row, as the last recompute left it, is painted with no freshness check (user decision 2026-11-18): a
check refused it on nearly every cold start, because some feed reports every few minutes. It is
reduced to the fields a live today row carries, and the late-start low gate still applies. When the
provider has no rows today, today has no actual. Otherwise
today has no actual; the forecast never stands in. The live `assemble` follows, and only widgets whose
display source's actuals changed, or whose provisional map had no today, are repainted
(`StartupActualsRefresh`, `STARTUP_LIVE_ACTUALS`). The provisional render makes no missing-actuals
refresh request (`WeatherData.actualsProvisional`); the live render makes it when one is due.
Taps and worker paints use the live read only. `performance/261118-cold-start-daily-actuals-cost.md`

The current observation table can include NWS, METAR, and provider analysis/history data.
Provenance matters: Synoptic web-fallback rows filed under NWS represent redistributed station
observations, while a forecast-only provider's elapsed forecast hours must not become measured
actuals.

Forecast Comparison draws today's Location actual from the selected source's row by one shared rule
(`ForecastComparisonViewLogic.locationActuals`): the low once `TodayLowSettle` settles it, and the high
from 2pm (`TODAY_HIGH_LINE_HOUR`) as the stored high so far, rising as the blend rewrites it. Forecast
points after the high's time are trimmed only from 5pm (`DailyDayValueResolver.isHighSettled`, the
widget today label's own cutoff, unchanged), since before then the high can still climb. The screen
decides on load, so it reloads at the next 2pm/5pm boundary (`nextTodayHighBoundary`) and whenever
`DailyBlendRecomputeRun` writes a row (it bumps `StoredDataVersion`; desktop's UI reloads on the
daemon's post-sync repaint notify). plans/261130-comparison-today-high-line-from-2pm.md. Another source's row is
never used. Rows can differ between sources: an inactive source's row stops advancing during the day,
but the screen only shows visible sources. The footer card and error graph stay past-only
(`actualsDisplay`).

## Provider/station actuals

`WeatherSource.historicalDataKind` declares what a provider's historical product represents:
station observations, reanalysis, archived provider history, recent analysis, or none. It drives
baseline eligibility; it does not assert that every product is a direct observation.

NWS station actuals are maintained by `NwsStationActualsRun` on both platforms. It runs as a follow-up
of an NWS fetch that asked for the daily part (`SourceFetchTable.runFollowUps`), even when that forecast
fetch failed: the station endpoints are separate from the gridpoint ones. Prior-day cloud rides every
Open-Meteo fetch and WeatherAPI history a daily WeatherAPI fetch; those two need a stored reply, and an
on-demand single-day fetch runs none. The runner:

1. Finds NWS dates with missing values or provenance.
2. Reads nearby stations and requests one station/day at a time from
   `/stations/{id}/observations` when needed.
3. Uses `StationDailyExtremes` coverage rules for official-station API extrema and a wider station
   pool for the location blend, with personal-station weighting.
4. Falls back to suitable stored observations when an answered request has insufficient data;
   request failure remains distinct from an empty answer.
5. Writes station provenance with the values and updates all same-site NWS fragments that need it.
   The pull's blend lands only where the stored pool cannot build the day
   (`StoredBlendGuard.storedPoolCoversDay`) or the row has none yet. Otherwise the high/low stay the
   recompute's, built from the same pool the hourly graph draws, and the recompute replaces a pulled
   blend on its next run. The pull does not freeze a day: its pool is only what the endpoint
   returns, which can drop reports. On 2026-11-07 it missed KPAO's cooler 13:47 METAR and wrote
   73.4° over a stored 71.5°.

Other providers use their own documented history/analysis products according to `HistoricalDataKind`
and the shared ingestion runners. Google Weather and Silurian are forecast-only for temperature and
cloud actuals, so their actuals are borrowed from an independently configured observation feed.
METAR is an actuals feed, not a user-selectable forecast provider.

## Forecast comparisons and upkeep

`DailyHistoryRun` owns cross-platform history maintenance:

- After a fetch, it performs the small time-sensitive rain-chance freeze (stitching hourly rows with
  `historicalLeadMs = 0L` — same on its backfills — so today's `8pm–8am` preceding-night rain window
  closing at 08:00 and yesterday's noon-cloud freeze window stay pre-hour across midnight instead of
  jumping `20:00–23:00` back 5 h while `00:00–07:00` stay pre-hour;
  `plans/261222-night-rain-preceding-evening-window.md`), ensures yesterday's forecast-only history row exists, and
  settles yesterday's forecast overlay to the solar 5-hour-prior cutoff so yesterday flips off today's live
  forecast right after midnight without waiting for charging upkeep.
- Broader month-wide maintenance runs only when due on a charger. It creates missing forecast-only
  rows, performs gated backfills, settles past forecast overlays (both actuals-backed and
  forecast-only rows), and freezes prior-day forecasts.
- Field-specific host writes protect independent actual and forecast columns from being clobbered by
  an unrelated maintenance pass.

`DailyHistoryFreeze`, `ForecastOverlaySettle`, and `PriorDayForecast` define which forecast values
are frozen. A display-only hindcast or hourly-range fallback is not rewritten into history as though
it had been captured before the day occurred. For past days (`date < today`), `ForecastOverlaySettle`
(and the live unfrozen fallback in `PastDayForecastOverlay`) settles the right (yellow) bar to the
same symmetric solar 5-hour-prior cutoffs and missing-prior rule as `AccuracyBreakdown`
(**`sunset − 5 h`** for high, capped at `computedHighAt` when earlier; **`sunrise − 5 h`** for low,
capped at `computedLowAt` when earlier; fallback **12:00 / 02:00** local when coordinates are absent
or polar): it keeps the newest usable pre-cutoff fetch when confirmed within **8 h** of the cutoff
(`AccuracyBreakdown.MAX_PRIOR_AGE_MS`, matching `HindcastGuard.hourlyMaxPriorAgeMs`), otherwise
falls back to the earliest pre-extreme fetch after the cutoff (`<= sunset` / `<= sunrise`, fallback
`17:00` / `07:00`, capped at the settled actual extreme time if earlier; or the stale pre-cutoff
fetch rather than a post-extreme hindcast). On today's column (`DailyColumnBuilder`), each side of
the yellow bar stays live/up-to-the-minute via `SameDayExtremeCutoff` (`07:00` / `17:00`) while its
extreme is ahead, then reverts independently to the same solar 5-hour-prior non-cheating pick
(`AccuracyBreakdown.pickSide`) once today's low settles (`TodayLowSettle`: `sunrise + 30 min` if
rising 3 h, else `09:00`) and once today's high settles at **17:00**
(`DailyDayValueResolver.isHighSettled`;
`plans/261210-6h-prior-historical-forecasts.md`,
`plans/261210-today-column-revert-to-non-cheat-after-extremes.md`,
`plans/261213-solar-5h-prior-cutoffs-and-audit.md`,
`plans/261214-sunset-based-high-cutoff.md`,
`plans/261220-symmetric-solar-5h-cutoffs-and-missing-prior-threshold.md`).

`ForecastEvolutionCutoff` and `DaySourceComparison` ("All sources" table) apply the exact same
`AccuracyBreakdown.pickSide` rule on **both past days and today** (rain chance curves keep their
`DailyHistoryFreeze` windows): fresh pre-cutoff priors (confirmed within **8 h** of the cutoff)
block all post-cutoff updates, while missing/stale priors (> 8 h before the cutoff) allow the single
earliest pre-extreme post-cutoff fetch (`<= sunset` / `<= sunrise`, capped at `computedHighAt` on
past days or once `isHighSettled` at 17:00, and at `computedLowAt` on past days or once
`TodayLowSettle` settles today's low) and ignore later fetches and post-extreme hindcasts (falling
back to `daily_history` on older past days whose raw `forecasts` rows have aged out). That keeps
the "All sources" table, evolution graphs, accuracy table, and settled yellow bar aligned. When
viewing today, Forecast Comparison displays a warning banner
(`ForecastComparisonViewLogic.shouldShowTodayCutoffWarning`, styled with
`DataScreenStyle.WARNING_TEXT`) explaining that forecast temperatures may not match the Today bar
because updates after today's 5h-prior cutoffs are ignored.

## Accuracy baselines and temperature accuracy

`ActualsBaselineResolver` chooses whose actuals may grade a forecast and prefers measured station
observations over derived provider products. The selected temperature field (`api*` versus
`computed*`) is a separate choice from selecting the source that supplies the baseline. Forecast-only
sources must not be graded against their own elapsed forecasts.

`AccuracyBreakdown` (`:shared`) grades each source's daily temperature forecasts over the last 30
completed days for both Android (`AccuracyCalculator`) and desktop (`DesktopAccuracyCalculator`).
High and low are picked independently via `AccuracyBreakdown.pickSide` using symmetric solar
**5-hour-prior** (`LEAD_TIME_HOURS`) cutoffs and the **8-hour** missing-prior threshold
(`MAX_PRIOR_AGE_MS`, matching `HindcastGuard.hourlyMaxPriorAgeMs`;
`plans/261208-temperature-accuracy-table-and-6h-prior.md`,
`plans/261213-solar-5h-prior-cutoffs-and-audit.md`,
`plans/261214-sunset-based-high-cutoff.md`,
`plans/261220-symmetric-solar-5h-cutoffs-and-missing-prior-threshold.md`):

- **High:** newest valid forecast fetched at or before **5 h before local `sunset`** (`sunset − 5 h`;
  fallback **12:00** local when coordinates are absent or polar), capped at `computedHighAt` when
  earlier.
- **Low:** newest valid forecast fetched at or before **5 h before local `sunrise`** (`sunrise − 5 h`;
  fallback **02:00** local when coordinates are absent or polar), capped at `computedLowAt` when
  earlier.
- **Missing/stale prior fallback:** when no usable pre-cutoff forecast was confirmed within **8 h**
  of the cutoff, the single earliest pre-extreme post-cutoff fetch (`<= sunset` / `<= sunrise`,
  capped at the settled actual extreme time) stands in; if none exists, the older pre-cutoff row
  stands provided `lastConfirmedAt` is within **48 h** (`AccuracyBreakdown.MAX_PICK_AGE_HOURS`).
- Climate normals and degenerate `high == low` rows are excluded.

Forecast Comparison renders the 30-day temperature summary on both platforms through the shared
`TemperatureAccuracyTable` model and content-sized layout (with `High` and `Low` column groups,
signed `forecast − actual` bias matching the "All sources" `Bias` column, and a legend explaining
the 5-hour-prior cutoffs using today's local solar cutoff times).

For implementation history and the measurements that motivated these rules, see the dated
`plans/260808-nws-actuals-forecast-contamination.md` and the later shared-runner investigations.
Those documents explain prior bugs; the current rules are the shared code described above.

## Rain amount accuracy

`RainAccuracyRunner` (`:shared`) grades each source's rain-amount forecast for Forecast Comparison's
accuracy card ("Rain amount" section, rendered on both platforms via the shared `RainAccuracyTable`
with a legend and viewed-day line). Android reads through
`RoomRainAccuracyHost`, desktop through `DesktopRainAccuracyHost`; `RainAccuracyHostContract` holds
both to one scenario.

- **Window:** each scored `date` spans the app's unified 24-hour rain window
  `[(date − 1) 8pm, date 8pm)` (`8pm–8am` preceding night + `8am–8pm` day), matching `"All sources"`,
  `"Upcoming rainfall"`, and the daily widget (`plans/261228-align-rain-totals-to-8pm-8pm-window.md`).
- **Predicted:** for each hour, the newest snapshot captured on the hour's previous local calendar
  day (1-day-ahead; `HistorySnapshotRetention` rule 4 keeps that row — `RainAccuracyRunner` merges
  `[(date − 1) 20:00, date 00:00)` from bucket `date − 2` with `[date 00:00, date 20:00)` from
  bucket `date − 1`).
- **Measured:** one series for every source: `ObservedPrecip.measuredRows` (NWS/METAR gauge
  reports, never the NWS blend or a provider's `<SOURCE>_MAIN` analysis) through `ObservedPrecip.byHour`.
  Hours past raw-observation retention come from the NWS `hourly_actuals` archive; live hours win.
- **Paired hours** (`RainScore`): totals sum only hours that have both a forecast and a measured
  amount. `0` is data and null is not. A day is scored with at least 20 paired hours.
- **Grade:** mean |error| over rain days (forecast or measured ≥ 0.01"), the lean (mean signed error),
  and the rain/no-rain hit rate over every scored day. Sources with fewer than 3 rain days are listed
  but not ranked.
- **★ per date:** the closest source, compared on the hours every scored source shares; ties within
  0.01" share it. There is no ★ on dry days or when only one source is scored. Today is scored after
  midnight.

## Observed morning fog

The daily bar's fog ellipse on today and past days combines observed fog with the provider's
whole-morning forecast fog (`DailyMorningFog`; `plans/261111-daily-bar-morning-fog.md`,
`plans/261111-today-fog-whole-morning.md`). When the stations saw no fog (level 0) or only a
saturation hint (level 1), forecast fog counts only from the current hour to noon. Forecast fog for hours already observed clear is dropped
(`plans/261112-observed-no-fog-vetoes-forecast.md`). `ObservedMorningFog` reads the readings whose `api` is the
source's resolved actuals provider over 00:00–12:00 local, using the nearest station that reported in
each hour. A raw METAR is foggy when the station flags `FG`/`BR`, when its visibility is at or below
⅝ SM without precipitation, or (a faint hint only) when temperature equals dewpoint with wind ≤ 5 kt
and visibility under 10 SM or cloud at or below 500 ft. When an automated station hits its `M1/4SM`
floor (`MetarDecoder.MetarReport.visibilityBelowFloor`), an obscured-sky vertical visibility refines
the effective visibility (`VV001` → 100 m, `VV000` → 30 m pea-soup; `OVC` ceilings stay at 200 m /
⅛ SM; `plans/261215-tiered-dense-fog-indicators.md`). Other rows read their condition word. The top
is midway between the last report at the morning's height level and the next report below it: on a
morning with fog proper (`FG` or ≤ 1 SM) trailing mist does not raise it, and hints never prolong real
fog (`MorningFog.heightLevel`; `plans/261111-fog-height-dense-top-bottom-weighted.md`). Today is computed live from
the same rows (`DailyActualsAssembler`), like today's blend, on every Android paint path including
widget taps. Bumping
`DailyBlendRecomputeRun.WRITE_RULES_VERSION` to 3 backfilled the days still in reach; 5 rewrote them
under the height-level rule; 6 added the pre-dawn flag; 9 added the `M1/4SM` + `VV` refinement; 10 added `observedFogClearedAt`; 12 added low-overcast + nearby-station `LIGHT`-capped corroboration (details in [ARCHITECTURE.md](ARCHITECTURE.md)).
