# Forecast delta bug (`newest_only` flat-hold) and desktop hover explanation

## User Prompts

1. `Desktop: Take a screenshot: -1.0 from forecast.  When I hover over that I want an explanation.  I think it is wrong, so maybe there is a bug.`
2. `proceed`
3. `commit and push`
4. `Fold-4, when I touch the text "-0.5 from forecast" , the hourly graph zoom changes.  I was hoping instead the popup text would appear.`

## Evidence

1. **Live desktop screenshot (`Weather Widget`, `1226×967`, `TOMORROW_IO`, 2026-12-09 10:16 local):**
   - Header and pink observation dot show `55.1°` (dominant station `knuq 55.4° @ 9:55 am`).
   - Top-center blue annotation reads **`-1.0 from forecast`**, and the gray shaded ghost curve (`forecast + appliedDelta`) starts noticeably **below** both the pink dot and the white dashed forecast line.
   - Visually, the pink observed line and pink dot at 9:55 am sit **above** the white dashed forecast line — not below it.
2. **Desktop console log (`~/.local/state/weather-widget/autostart-20261209-074759.log`, 10:16:00):**
   - `CURR_TEMP_RESOLVE`: `now=2026-12-09T10:16:00.001 source=TOMORROW_IO hourlyCount=16 strictCount=16 obsTemp=55.06989 obsAt=1796838900000` (09:55:00 local).
   - `CurrentTempResolver`: `resolve:estimatedTemp=54.816` (normal interpolation between 10:00 `54.36°` and 11:00 `56.07°`).
   - `CurrentTempResolver`: `resolve:anchorDelta rawDelta=-1.0001106 observedTemp=55.06989 estimatedAtObs=56.07 nowForecast=56.07`.
   - `CURR_TEMP_RESULT`: `display=55.07 estimate=56.07 obs=55.07 delta=-1.00 estAtObs=56.07 stale=false run=newest_only runFetchedAt=1796839738556`.
3. **Live desktop SQLite (`~/.local/share/weather-widget/weather.db`, `hourly_forecasts` for 2026-12-09):**
   - **`TOMORROW_IO`:**
     - `07:11:53` run: `09:00 = 48.63°`, `10:00 = 54.36°`, `11:00 = 57.02°`, `12:00 = 59.50°`.
     - `10:08:58` run: `09:00 = 51.80°` (hindcast), `10:00 = 53.22°` (hindcast), `11:00 = 56.07°`, `12:00 = 58.48°`.
     - `SettledForecastPick` (hindcast guard) keeps pre-hour `07:11:53` for `09:00` (`48.63°`) and `10:00` (`54.36°`), and picks `10:08:58` for future `11:00` (`56.07°`) and `12:00` (`58.48°`).
     - The drawn forecast line at `09:55` is `48.63 + (55/60)*(54.36 - 48.63) = 53.88°`. Real delta = `55.07 - 53.88 = +1.19°` (`+1.2 from forecast`), NOT `-1.0`.
   - **Same bug confirmed on `OPEN_METEO` and `NWS` in `app_logs` at 10:08–10:10:**
     - **`OPEN_METEO`:** settled `09:00 = 48.3°`, `10:00 = 54.0°` (`07:11:48`), `11:00 = 55.8°` (`10:08:51`). Drawn forecast at `09:55` = `53.53°`; real delta = **`+1.55°`**, but `newest_only` held `11:00` (`55.80°`) flat back 65 min and reported **`delta = -0.73`** (wrong sign!).
     - **`NWS`:** settled `09:00 = 49.0°` (`07:12:09`), `10:00 = 54.0°` (`10:08:35`, pre-hour issuance). Drawn forecast at `09:55` = `53.58°`; real delta = **`+1.43°`**, but `newest_only` held `10:00` (`54.00°`) flat back 5 min and reported **`delta = +1.01`**.

## Root Cause

A systemic interaction between the hindcast guard (`SettledForecastPick`, `plans/261113-no-hindcasts-unless-prior-missing.md`) and `CurrentTemperatureResolver`'s mixed-run fallback (`newestRunIfObservationBracketIsOlder` + `prefersNewestRun`, `plans/261003-current-temp-delta-same-forecast-run.md`, `plans/261104-owm-delta-flat-hold-and-mid-temp-label.md`):

1. Because `SettledForecastPick` freezes started hours (`09:00`, `10:00`) to pre-hour fetches while future hours (`11:00+`) take the latest fetch (`10:08`), **every fetch during an hour now creates a `fetchedAt` boundary at `hourStart(now) + 1h` for every provider**.
2. `newestRunIfObservationBracketIsOlder` passes whenever `run.first().dateTime <= hourStart(now) + 1h` — it **never checks whether the newest run actually contradicts the older run at the seam** (even though its own comment states "when the observation sits on an older run that the newest run contradicts").
3. `estimateFromRun(candidateRun, observedAt)` then holds the future hour (`11:00 = 56.07°`) **flat backwards 65 minutes to `09:55`**, and `prefersNewestRun` compares `|obs(09:55) − forecast(11:00)|` (`1.00°`) against `|obs(09:55) − forecast(09:55)|` (`1.19°`).
4. On any rising morning curve where actuals run slightly warm (`+1°` to `+3°`), the future hour (`11:00`) sits closer to the `09:55` observation purely due to normal diurnal warming. `prefersNewestRun` switches to `newest_only`, flipping the sign of `from forecast` (`+1.2` → `-1.0`), shifting the ghost line below the forecast line, and flattening `displayTemp` to `lastObservedTemp` (`55.07°` instead of `56.01°`). The symmetric flip happens on falling evenings when actuals run slightly cool.

## Design

### 1. Fix mixed-run seam guard in `:shared` (`CurrentTemperatureResolver.kt`)

Keep the 2026-10-03 OWM overheating protection (where a stale `10:35` run said `16:00 = 81.1°` and a fresh `16:42` run jumped to `17:00 = 94.7°`, a `+13.6°` cliff that double-counted `+9.7°` into `100.4°F`/`110°F`) while preventing normal smooth fetches from ever flat-holding a future hour backwards:

1. Add a pure seam-contradiction check `hasContradictoryRunSeam` (used whenever `candidateRun.first().dateTime > observedAt`, i.e., whenever switching would flat-hold `run.first()` backwards):
   - Locate `seamPrev` at `runFirst.dateTime - 1h` in the settled hourly series.
   - Compute `seamStep = runFirst.temperature - seamPrev.temperature`.
   - Compute available adjacent hourly slopes inside each run:
     - `slopeBefore = seamPrev.temperature - rowAt(runFirst - 2h).temperature` (when present)
     - `slopeAfter = rowAt(runFirst + 1h).temperature - runFirst.temperature` (when present in `candidateRun`)
   - Measure how far `seamStep` juts outside the interval `[minSlope, maxSlope]` of available adjacent slopes (zero if inside `[minSlope, maxSlope]`, so smooth sunrise acceleration, mid-morning slowing, or peak/trough turns all yield `0°` discrepancy).
   - Require BOTH:
     - `seamDiscrepancy * (observed - olderRunEstimate) > 0f` (same-sign double-count hazard: the old run's error and the seam jump point in the same direction), AND
     - `abs(seamDiscrepancy) >= MIN_RUN_SEAM_JUMP_F` (`1.0f` °F when the newer run's delta keeps the same sign as `observed - olderRunEstimate`, preserving 2026-10-30 Open-Meteo `ForecastDeltaIncident`'s `+1.4°` seam jump → `+2.48` delta) OR `>= MIN_SIGN_FLIP_SEAM_JUMP_F` (`4.0f` °F when switching would flip the delta's sign, preserving 2026-10-03 OWM's `+11.7°` cliff while preventing diurnal warming/cooling + small updates from inverting `from forecast`).
   - Verify against all real cases:
     - **2026-12-09 Tomorrow.io**: `seamStep = +1.71°`, neighbors `[+2.41°, +5.73°]`, `seamDiscrepancy = -0.70°` (opposite sign to `+1.19°`, `< 4.0°`) → **no switch** → `+1.2 from forecast`, `displayTemp = 56.0°`.
     - **2026-12-09 Open-Meteo**: `seamStep = +1.80°`, neighbors `[+2.40°, +5.70°]`, `seamDiscrepancy = -0.60°` → **no switch** → `+1.5 from forecast`.
     - **2026-12-09 NWS**: `seamStep = +5.0°`, neighbors `[+5.0°, +5.0°]`, `seamDiscrepancy = 0.0°` → **no switch** → `+1.4 from forecast`.
     - **2026-10-03 OWM Desktop & Emulator**: `seamStep = +13.6°`, neighbors `[-2.3°, +1.9°]`, `seamDiscrepancy = +11.7°` (`>= 4.0°`, same sign as `+9.7°`/`+14.6°`) → **switches**, preserving `90.4°F`/`95.4°F` instead of `100.4°F`/`110°F`.
     - **2026-11-04 OWM**: `runFirst = 13:00 > hourStart(11:15) + 1h` → still rejected before seam check.
2. Expose exact provenance on `CurrentTemperatureResolution`, `CurrentTempRun.Result`, and `ResolvedView` (all optional with `null` defaults, no DB migration needed):
   - `forecastTempAtObservation: Float? = null` (the exact `estimatedAtObservationTime` subtracted from `observedTemp`)
   - `forecastAnchorTimeMs: Long? = null` (normally `observedAt`, or `newestRun.first().dateTime` when `newest_only` engages)
   - `ResolvedView.currentObservedTemp: Float? = null` (the exact `observedTemp` used in the subtraction)
   - Wire these through `DesktopWeatherRepository` into `ResolvedView` and `DesktopWidgetPopup` → `TemperatureGraph`.

### 2. Shared explanation model & hit-testing in `:shared`

1. **`ForecastDeltaLabel.kt` (`:shared`):**
   - Add `data class DeltaDetails`:
     - `deltaLabel: String` (e.g. `"+1.2°"`, reusing `formatValue`)
     - `observedTempText: String` (e.g. `"55.1°"`)
     - `forecastTempText: String` (e.g. `"53.9°"`)
     - `calculationDeltaText: String` (e.g. `"+1.2°"`, using 2 decimal places for all three numbers **only** when 1-decimal rounding would make `observed − forecast` appear off by `0.1°`, mirroring `FetchDotLabel.ageDetails`'s seconds-on-mismatch rule)
     - `observedTimeText: String?` (e.g. `"9:55 am"`)
     - `forecastAnchorTimeText: String?` (non-null only when `forecastAnchorTimeMs != null && forecastAnchorTimeMs != observedAtMs`, so a rare `newest_only` fallback is surfaced transparently)
     - `forecastSourceName: String` (e.g. `"Tomorrow.io"`)
     - `actualsSourceName: String` (e.g. `"NWS"`)
   - Add `fun deltaDetails(...)`: pure, unit-aware (`useCelsius` scales delta via `TempUtils.displayDelta` and temps via `TempUtils.display`), locale-aware.
   - Add optional `box: GraphRect? = null` to `ForecastDeltaLabel.Outcome` so callers/tests can inspect the exact placed bounds without extra callbacks.
2. **`TemperatureOverlayLogic.kt` (`:shared`):**
   - Add `FORECAST_DELTA` to `TemperatureOverlayLogic.Target`.
   - Add `data class DeltaLabelGeometry(val bounds: GraphRect)` and `hitDeltaLabel(...)`.
   - Extend `resolveTarget(...)` with optional `delta: DeltaLabelGeometry? = null` and `deltaSlopPx: Float = MOUSE_AGE_SLOP_PX`, arbitrating cleanly and mutually exclusively among `NOW_DOT`, `FETCH_DOT_AGE`, and `FORECAST_DELTA` (exact bounds hits win before slop hits; touch overlap picks nearest center).
   - Add the exhaustive `Target.FORECAST_DELTA -> Unit` branch in Android's `FullscreenWidgetActivity.kt` (hover UI is scoped to desktop per the prompt; `:shared` logic is ready if Android fullscreen tap-to-explain is desired later).

### 3. Desktop hover explanation popup (`NowDotStationsPopup.kt` + `TemperatureGraph.kt`)

1. Add `ForecastDeltaTarget` (plain non-state holder written during `Canvas` draw and cleared whenever the delta label is hidden or not placed — matching `NowDotTarget` and `FetchDotAgeTarget` so mouse moves never trigger `TemperatureGraph` recomposition or re-run the blend).
2. Add `FORECAST_DELTA` to `enum class TemperatureGraphHover` and `FORECAST_DELTA_POPUP_TAG = "forecast_delta_popup"`.
3. Update `resolveTemperatureGraphHover` and `Modifier.temperatureGraphHoverInput` to include `deltaTarget`.
4. Add `formatForecastDeltaExplanation(details: ForecastDeltaLabel.DeltaDetails)` and `@Composable fun ForecastDeltaPopup(...)` as a sibling of the `Canvas` inside `TemperatureGraph`'s `Box` (same non-flickering `Layout` + `NowDotPopupPositioner` pattern and dark translucent card styling as `FetchDotAgePopup`):
   - **Title:** `Forecast delta: +1.2°`
   - **Calculation:** `Observed 55.1° − Forecast 53.9° = +1.2°` (colored with the label's temperature color or soft cyan/pink accent)
   - **Source & time line:** `At 9:55 am · Tomorrow.io forecast vs NWS observations` (or `At 9:55 am · NWS` when forecast and actuals share the same provider)
   - **Optional anchor note** (only if `forecastAnchorTimeText != null`): `Forecast anchored to newer 5:00 pm run (earlier run contradicted it)`
   - **Body:** `Difference between the blended observed temperature (pink dot) and the interpolated hourly forecast (white dashed line) at the observation time. The shaded future curve shifts the forecast by this amount.`

### 4. Living documentation

- Update `arch/ARCHITECTURE.md` under **Rendering and interaction** to note the third mutually exclusive desktop hover overlay (`ForecastDeltaPopup`, backed by shared `ForecastDeltaLabel.deltaDetails` and `TemperatureOverlayLogic.Target.FORECAST_DELTA`).

## Verification

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/widget/CurrentTemperatureResolverMixedRunTest.kt`:
  - Repro fixtures from 2026-12-09 live DB for `TOMORROW_IO` (`09:00=48.63`, `10:00=54.36` @ `07:11`, `11:00=56.07`, `12:00=58.48` @ `10:08`, `obs=55.07 @ 09:55`, `now=10:16`) asserting `appliedDelta ≈ +1.19`, `forecastTempAtObservation ≈ 53.88`, `displayTemp ≈ 56.01`, `forecastAnchorTimeMs == obsAt`.
  - Repro fixtures for `OPEN_METEO` (asserting `+1.55`, not `-0.73`) and `NWS` (asserting `+1.43`, not `+1.01`).
  - Symmetric falling-evening fixture (actual slightly cooler than forecast across a smooth fetch boundary keeps negative delta instead of flipping positive).
  - Contradictory seam check unit tests (smooth slope / peak / inflection vs `>= 4°F` same-sign cliff vs opposite-sign jump).
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/ForecastDeltaLabelTest.kt`:
  - `deltaDetails` in °F and °C, 1-decimal exact arithmetic, 2-decimal fallback when 1-decimal rounding would disagree by `0.1°`, `forecastAnchorTimeText` present only when anchored to a different time, and source/actuals provider naming.
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/InteractiveOverlayLogicTest.kt`:
  - `TemperatureOverlayLogic.resolveTarget` arbitration with `FORECAST_DELTA`, `FETCH_DOT_AGE`, and `NOW_DOT`.
- `desktop/src/test/kotlin/com/weatherwidget/desktop/NowDotStationsPopupTest.kt`:
  - `forecastDeltaHitTest` (inside bounds, within slop, outside slop, cleared target), `resolveTemperatureGraphHover` 3-way mutual exclusion, and `formatForecastDeltaExplanation` copy formatting (normal vs same-provider vs newest-run anchor note).

### New Integration Tests
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopUiTest.kt`:
  - Render `TemperatureGraph` with real observations, settled hourly forecasts, and `appliedDelta` / `currentObservedTemp` / `forecastTempAtObservation` from `CurrentTempRun.run`; capture `ForecastDeltaLabel.Outcome.box`.
  - Move mouse over the placed `+1.2 from forecast` label and assert `forecast_delta_popup` appears with `"Forecast delta: +1.2°"` and `"Observed 55.1° − Forecast 53.9° = +1.2°"`, while `now_dot_stations_popup` and `fetch_dot_age_popup` are absent.
  - Move mouse onto the now dot and away, asserting mutually exclusive transitions and dismissal.

### Existing Tests Updated
- `shared/src/test/kotlin/com/weatherwidget/widget/CurrentTemperatureResolverMixedRunTest.kt`: confirm both 2026-10-03 OWM desktop (`90.36`) and emulator (`95.36`) tests, 2026-11-04 OWM test, and agreeing-runs test continue to pass unchanged.
- `desktop/src/test/kotlin/com/weatherwidget/desktop/NowDotStationsPopupTest.kt`: update calls to `resolveTemperatureGraphHover` for the 3rd target parameter (defaulted or explicit).

### Runtime Verification
- Run end-of-task cross-platform gate: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh` (since `:shared` `CurrentTemperatureResolver` affects both Android and desktop).
- Capture a screenshot of the live desktop `Weather Widget` window on `TOMORROW_IO` confirming the delta is now positive (`+… from forecast`, matching the graph) AND move the cursor over the `from forecast` label to capture a second screenshot verifying the hover explanation card renders cleanly with readable calculation, no flicker, and no overlap.
