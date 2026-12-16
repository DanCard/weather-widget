# Plan: per-hour fog intensity on hourly graphs, live clear-station damping, and METAR light-mist elapsed-hour veto

## User Prompts

1. > Tell me about meteo api and fog.  I don't see a start indicator.  Visual indicates heavy fog, but I don't see fog.
2. > > Open-Meteo's 0.00 mi (0 m) at 8 AM triggers the maximum pea-soup
   > at 8 am?
3. > I see that fog is 100m from 6am to 7am.  I wonder if we can use that to tone down current false fog indicator
4. > Can we also change the hourly indicates to indicate more or less fog?
5. > *(Design choices)*
   > - Hourly ground-fog band levels: Show fog proper (`<= 1 SM` / `FG`) and up with scaled height & opacity; keep light mist (`> 1 SM`) hidden and header/comparison dense-only
   > - Live clear-station damping: Damp strongly when current hour forecasts dense (`< ¼ SM`, `0.35×`) and gently when moderate fog (`¼–1 SM`, `0.65×`); also suppress busted current hour on hourly graph
   > - Elapsed-hour veto: Yes — also let METAR-observed light mist veto elapsed forecast hours (clears Tomorrow.io's false 3–5 AM dense fog today)

## Evidence

Live Mountain View database (`~/.local/share/weather-widget/weather.db`, 2026-12-16 ~06:40 PST):

1. **Observed (`KNUQ`, 3.8 km):**
   - Overnight `00:15–03:15`: `2 1/2SM`–`6SM BR` (`FogLevel.LIGHT`, cleared `03:35`).
   - Current `06:15`: `8SM CLR 03/03` (clear sky, `FogLevel.HINT` only — no fog proper).
2. **Open-Meteo (fetched `06:31:49`):**
   - `06:00` `100 m`, `07:00` `100 m`, `08:00` `0 m`, `09:00` `100 m`, `10:00` `100 m`, `11:00` `7.58 mi` (`Overcast`).
   - Today's daily ellipse draws at `90%` pea-soup alpha even though Open-Meteo's `06:00` `100 m` dense fog is already contradicted by KNUQ `8SM CLR`.
   - `HourlyFogBand` merges `06:00–11:00` into one flat `Span(minVisibilityMi = 0.0f)` at uniform `26%` height and `90%` alpha, including right under the pink `now` dot at `06:00`.
3. **NWS (fetched `06:10:41`):**
   - `06:00` `0.49 mi` (`FOG`), `07:00` `0.72 mi` (`FOG`), `08:00` `0.24 mi` (`DENSE`), `09:00` `0.50 mi` (`FOG`), `10:00` `2.01 mi`.
   - `HourlyFogBand` draws nothing for `06:00`, `07:00`, `09:00` and only a single isolated 1-hour blob at `08:00`.
4. **Tomorrow.io (fetched Dec 15 `21:26:50`):**
   - Forecast dense `0.0 mi` fog at `03:00–05:00` (all elapsed while KNUQ reported `6–9SM CLR`), clearing at `06:00`.
   - Because KNUQ had `2.5 SM BR` (`LIGHT`, level 2) at `00:15–03:15`, `DailyMorningFog.forColumn` skipped the `observed <= HINT` past-hour veto and still draws a `90%` pre-dawn pea-soup ellipse.

## Design

All rules, damping math, and progressive mist-bank geometry live in `:shared` so Android and desktop stay thin shells with identical rendering.

### 1. Live clear-station contradiction damping (`LiveFogContradiction` in `:shared`)

New shared helper (in `shared/src/main/kotlin/com/weatherwidget/shared/fog/LiveFogContradiction.kt`):

- **Constants:**
  - `DENSE_CONTRADICTION_DAMPING = 0.35f` (when current hour forecasts `>= FogLevel.DENSE`, e.g. Open-Meteo `100 m` while KNUQ is `8SM CLR`: `90% × 0.35 ≈ 31.5%`).
  - `FOG_CONTRADICTION_DAMPING = 0.65f` (when current hour forecasts `FogLevel.FOG`, e.g. NWS `0.49 mi` while KNUQ is `8SM CLR`: `52% × 0.65 ≈ 33.8%`).
- **Resolution (`evaluate(observations, hourly, displaySourceId, nowMs, zone)`):**
  - Uses the same provider-first fresh METAR / station selection as `ActiveFogLift` (`RainNow.STATION_MAX_AGE_MS = 75 min`, `FUTURE_SKEW_MS = 5 min`, spike-filtered via `ObservedMorningFog.spikes`).
  - Returns `Result(alphaScale, currentHourContradicted, observedClearNow)`:
    1. If no fresh fog-capable station exists, or the nearest fresh station reports `>= FogLevel.FOG` (`≤ 1 SM` / `FG`): `Result(1f, false, false)` (no damping; full strength immediately when real fog arrives).
    2. Otherwise (`observedClearNow = true`, station reports `> 1 SM` and no `FG`): inspect the displayed source's `currentHourMs` row via `ForecastMorningFog.hourFog`:
       - `>= FogLevel.DENSE` → `Result(DENSE_CONTRADICTION_DAMPING, currentHourContradicted = true, observedClearNow = true)`
       - `== FogLevel.FOG` → `Result(FOG_CONTRADICTION_DAMPING, currentHourContradicted = true, observedClearNow = true)`
       - `< FogLevel.FOG` or missing (model agrees skies are clear right now, fog only starts later) → `Result(1f, currentHourContradicted = false, observedClearNow = true)`
- **`MorningFog` + `FogOpacity` (`MorningFog.kt`):**
  - Add in-memory `val alphaScale: Float = 1f` to `MorningFog` (never persisted to SQLite; defaults to `1f`).
  - `FogOpacity.alpha(fog)` multiplies visibility alpha by `fog.alphaScale.coerceIn(0f, 1f)`.
  - Both `DailyBarRenderer` (Android) and `DailyForecastGraph` (desktop) automatically render the damped ellipse via `FogPatch.plan(...)` with zero renderer changes.

### 2. Daily column elapsed-hour veto & live damping (`FogPatch.kt` + `DailyColumnBuilder.kt`)

- **METAR light-mist elapsed-hour veto (`DailyMorningFog.forColumn`):**
  - Add `vetoElapsedWhenLight: Boolean = false` parameter.
  - When `observed != null && (observed.level <= FogLevel.HINT || (observed.level == FogLevel.LIGHT && vetoElapsedWhenLight))`, use `aheadOfNow()` instead of whole-morning `row`.
  - In `DailyColumnBuilder.resolveFog`, set `vetoElapsedWhenLight = ActualsProviderResolver.providerIdFor(WeatherSource.fromId(displaySourceId)) in ActiveFogLift.STATION_APIS` (METAR-backed stations `NWS` / `METAR`). This clears Tomorrow.io's false elapsed `03:00–05:00` dense fog on both Today and past days while preserving the 2026-11-11 word-only non-METAR regression guard (`vetoElapsedWhenLight = false`).
- **Live damping on Today (`DailyColumnBuilder`):**
  - Add optional `observations: List<ObservationReading> = emptyList()` to `DailyColumnBuilder.build(...)`.
  - On `isToday` only, when `observed == null || observed.level < FogLevel.FOG` (never damp real observed `FOG`/`DENSE` that already happened earlier today!) and `resolved.fog` has `level >= FogLevel.FOG`:
    - Evaluate `LiveFogContradiction.evaluate(observations, sourceHours, displaySourceId, nowMs, zone)`.
    - If `alphaScale < 1f`, attach `alphaScale` to `resolved.fog` (ensuring damped alpha never drops below `observed`'s own un-damped alpha, e.g. `6.9%` overnight mist).
  - Log `scale=` in `DAILY_FOG` verbose line when `< 1f`.
- **Platform observation pass-through (zero extra DB queries on widget hot path):**
  - **Desktop (`DesktopDailyForecastModel.kt`):** pass `observations = forecast.raw.rawObservations`.
  - **Android (`DailyViewLogic.kt`, `DailyGraphRenderer.kt`, `FullscreenWidgetActivity.kt`):** pass `observations = ctx.recentObservations.map { it.toReading() }` (already loaded by `DailyViewHandler` for the 36 h overlay window) through `GraphDayRequest.observations` into `DailyColumnBuilder.build(...)`; in `FullscreenWidgetActivity`, load recent observations via `AndroidActiveFogLift.loadRecentObservations(...)`.

### 3. Hourly ground-fog band: `<= 1 SM` / `FG`, progressive per-hour height & opacity, and live damping (`HourlyFogBand.kt`)

- **Include `FogLevel.FOG` and up (`<= 1 SM` / `FG`) on the hourly band** (keeping `LIGHT` mist `> 1 SM` hidden, and keeping `ActiveFogLift` header tags and `DaySourceComparison` `Fog` column strictly **dense-only**):
  - **Past hours (`< currentHourStartMs`):** nearest fog-capable station in that hour (spike-filtered) with `fog.first >= FogLevel.FOG`; uses that hour's lowest observed visibility (or `FogLevel.standInVisibility(fog.first)`).
  - **Current hour (`== currentHourStartMs`):**
    - If a fresh station report in the current hour exists and reports `>= FogLevel.FOG`: use observed visibility.
    - Else if `LiveFogContradiction` says `observedClearNow` (fresh station `<= 75 min` says clear `> 1 SM`) and the displayed source forecasts `>= FogLevel.FOG` at `currentHourStartMs`: **suppress the busted current hour** (do not paint fog under the pink `now` dot).
    - Else fall back to the displayed source's `ForecastMorningFog.hourFog` (`>= FogLevel.FOG`).
  - **Future hours (`> currentHourStartMs`):** displayed source's own `ForecastMorningFog.hourFog` with `fog.first >= FogLevel.FOG`.
  - **Contradiction damping scoped strictly to the current contiguous forecast fog run:** when `contradiction.currentHourContradicted` is true, apply `contradiction.alphaScale` (`0.35f` or `0.65f`) ONLY to the contiguous `>= FOG` forecast hours immediately following `currentHourStartMs` (e.g., today `07:00–10:00`), leaving tomorrow's independent fog event (`Dec 17 03:00–11:00`) at full `1.0f`!
  - **Active observed dense-fog hysteresis:** unchanged (bridges across `now` through `forecastLiftTimeMs` at full `1.0f` when `ActiveFogLift.activeObservedDenseRun != null`).
- **Per-hour varying height & opacity without seams (`HourlyFogBand.Span` & `HourlyFogBand.plan`):**
  - Add `data class HourSample(val startMs: Long, val endMs: Long, val visibilityMi: Float, val alphaScale: Float = 1f)` and optional `val samples: List<HourSample> = emptyList()` + `val alphaScale: Float = 1f` on `Span` (backward compatible with existing `Span(startMs, endMs, minVisibilityMi)` call sites and tests).
  - **Height scales continuously with optical density (`bandHeightFraction(visibilityMi, alphaScale)`):**
    - `1.0 SM` (`24%` alpha): **`0.10f`** of `graphHeight` (low subtle mist)
    - `0.125 SM` (`200 m`, `65%` alpha): **`0.22f`** of `graphHeight`
    - `0.0621 SM` (`100 m`, `78%` alpha): **`0.26f`** of `graphHeight`
    - `<= 0.0186 SM` (`≤ 30 m` pea-soup, `90%` alpha): **`0.32f`** of `graphHeight`
    - When damped (`alphaScale < 1f`), gently lowers height by `0.55f + 0.45f * alphaScale` so contradicted forecasts also hug lower than confirmed fog.
  - **Seamless progressive-level oval stacking in `HourlyFogBand.plan(...)`:**
    - Within each contiguous `Span`, sort distinct target `(alpha, height)` tiers from lightest to densest.
    - Draw the base tier across the full contiguous span `[startMs, endMs]` (zero seams).
    - For each denser tier above it, group contiguous samples at or above that tier into sub-spans and emit layered ovals carrying the exact remaining opacity (`1 - (1 - targetAlpha) / (1 - reachedAlpha)`) rising smoothly to the taller tier height, with gentle edge feathering (`<= 0.45 * hourWidthPx`).
    - Result: Open-Meteo swells noticeably taller & denser at `08:00` (`0 m`) than at `07:00`/`09:00` (`100 m`), and NWS rises smoothly from a low faint `0.72 mi` mist bank into its `0.24 mi` peak at `08:00` and tapers back through `0.50 mi` at `09:00` — using the exact same `List<HourlyFogBand.Oval>` pipeline on both Android and desktop.

### 4. Living documentation

- Update [arch/ARCHITECTURE.md](file:///home/dcar/projects/weather-widget/arch/ARCHITECTURE.md) to document:
  - METAR light-mist elapsed-hour veto in `DailyMorningFog`,
  - `LiveFogContradiction` damping on Today's daily ellipse (`0.35×` for contradicted `DENSE`, `0.65×` for contradicted `FOG`),
  - `HourlyFogBand` covering `≤ 1 SM` / `FG` with per-hour progressive height + opacity and current-hour clear-station suppression + contiguous-run damping.

## Verification & Testing

### New Unit / UI Tests
- `LiveFogContradictionTest` (`:shared`):
  - Fresh KNUQ `8SM CLR` + Open-Meteo `06:00` `100 m` (`DENSE`) → `alphaScale = 0.35f`, `currentHourContradicted = true`.
  - Fresh KNUQ `8SM CLR` + NWS `06:00` `0.49 mi` (`FOG`) → `alphaScale = 0.65f`, `currentHourContradicted = true`.
  - Fresh KNUQ `8SM CLR` + forecast `06:00` clear and `08:00` `100 m` → `alphaScale = 1.0f`, `currentHourContradicted = false`.
  - Fresh KNUQ `1/2SM FG` (`>= FOG`) + Open-Meteo `06:00` `100 m` → `alphaScale = 1.0f` (lifts immediately once real fog arrives).
  - Stale KNUQ (`> 75 min` old) or empty observations → `alphaScale = 1.0f`.
- `FogPatchTest` & `DailyColumnFogTest` (`:shared`):
  - Tomorrow.io live Dec 16 case (`observed = LIGHT 2.5 mi predawn`, `vetoElapsedWhenLight = true`, Tomorrow.io `03–05` `0.0 mi` elapsed) → vetoes elapsed `03–05` dense fog, leaving `LIGHT` mist.
  - Non-METAR word-only regression guard (`observed = LIGHT`, `vetoElapsedWhenLight = false`, `row = DENSE`) → still returns `DENSE`.
  - Live Dec 16 Open-Meteo (`KNUQ 8SM CLR`, Open-Meteo `06–10` `100 m / 0 m`) → Today column fog damped to `alphaScale = 0.35f` (`~31.5%` alpha), while tomorrow (`Dec 17`) stays full `1.0f` (`78%` alpha).
  - Morning that already observed real `FOG`/`DENSE` earlier today is NOT damped by a later clear report.
- `HourlyFogBandTest` (`:shared`):
  - Includes `FogLevel.FOG` (`0.49 mi` / `0.72 mi` / `0.50 mi`) while still excluding `LIGHT` mist (`2.5 mi BR`).
  - Progressive intensity stacking: Open-Meteo `100 m / 0 m / 100 m` produces a taller, denser peak at `08:00` than at `07:00`/`09:00` with exact compounded alpha (`78%` on shoulders, `90%` at `08:00`) and distinct heights (`26%` vs `32%`).
  - Live clear KNUQ at `06:15` suppresses Open-Meteo's busted `06:00` hour under the `now` dot, damps today's contiguous `07:00–10:00` run (`0.35×`), and leaves tomorrow's `Dec 17 03:00–11:00` fog at full `1.0×`.

### New Integration Tests
- `DesktopFogStorageTest` (`:desktop`, real SQLite): end-to-end daily + hourly fog evaluation with real SQLite rows mirroring Mountain View Dec 16 (KNUQ `2.5 SM BR` overnight + `8SM CLR` at `06:15`, Open-Meteo `06–10` `100 m / 0 m`, Tomorrow.io `03–05` `0 m`) verifying Tomorrow.io's elapsed dense fog is vetoed, Open-Meteo's Today ellipse is damped to `0.35×`, and `HourlyFogBand` suppresses `06:00` and swells at `08:00`.

### Existing Tests Updated
- `HourlyFogBandTest` (`:shared`): update tests asserting `0.50 mi` (`FOG`) is excluded or flat `BAND_HEIGHT_FRACTION` on `200 m`/`30 m` spans to reflect the new `<= 1 SM` inclusion and density-scaled band height (`22%` at `200 m`, `26%` at `100 m`, `32%` at `≤ 30 m`).

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Capture and visually inspect both desktop window and Android widget screenshots on **Open-Meteo**, **NWS**, and **Tomorrow.io** (Daily view + Hourly Temperature & Cloud Cover views).
