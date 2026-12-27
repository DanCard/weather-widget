# Dew Point on Hourly Temperature Graph & Live Dense-Fog Header Icon

## User Prompts

1. "It currently feels like it is raining, but none of the radar is active.  Everything is wet, is it heavy due or something else?"
2. "Strange, I've been hearing water dripping"
3. "I wonder if we should surface fog drip some how on the widget"
4. "What do the different APIs say about fog at the current moment?"
5. "Maybe we should do somethign when temperature is below dew point?"
6. "Should the icon change when reaching due point?"
7. "Do we surface dew point anywhere in the widget?  If no, should we?"
8. "see dew point mainly for fog/wetness/frost nights like tonight , but other people might want to see it for summer or other reasons."
9. "yes both, should we only draw dew point when it is close to temperature?  Might be hard to see dew point in that case?"
10. "go ahead, with your recommendations.  I would say skip the setting and just have it on.  I would say t - tc <= 1.0 °C , but I'm just guessing."
11. "on desktop the +6.5 from forecast on hourly graph has same color as dew point?  Maybe we should change color to white or something?"
12. "Should we say something about dew point on the \"forecast comparison\" \"All sources\" window, if there is room?"
13. "What do you think about a column for current dew point delta?  Current weather icon on emulator is wrong."
14. "Why is emulator's clock wrong?  yes add: a Today-only T−Td column"

## Evidence (2026-12-27 ~04:00–04:25 PST, Mountain View)

1. **Ground truth outside:**
   - **NWS Dense Fog Advisory** active until 10:00 AM PST (visibility ≤ ¼ mi).
   - **KNUQ (Moffett Field, 03:55 & 04:15 PST):** `1/4SM FG OVC003 09/09` — 48°F temp, 48°F dew point (100% RH, 0° spread), light 3 kt breeze. Between 23:55 and 01:55 PST, KNUQ's rain gauge even tipped `0.01–0.02"/hr` (`P0001`–`P0002`) under pure `FG` dense fog.
   - **KSJC (04:12 PST)** and **KSQL (04:15 PST):** `1/4SM–1/2SM FG`, 47–48°F, 96–100% RH, 200–300 ft ceiling/vertical visibility.
   - **Radar:** Completely blank (tiny fog droplets and `KMUX` beam overshooting the 200–300 ft fog deck).
2. **What the widget header actually showed (`autostart-20261225-082440.log`, 04:13–04:22 PST):**
   - `NWS`: `icon=ic_weather_fog_light_night`, `fog=Fog lift 12p` (NWS hourly said `Patchy Fog`, 6.00 mi vis)
   - `OPEN_WEATHER_MAP`: `icon=ic_weather_cloudy`, `fog=Fog lift 10a` (OWM hourly said `Clouds`, **0.03 mi** vis!)
   - `OPEN_METEO`: hourly said `Light Fog` despite **0.06 mi** vis (`ic_weather_fog_light_night`)
   - `GOOGLE_WEATHER`: `icon=ic_weather_mostly_cloudy_night`, `fog=null` (`Mostly Cloudy`, 4.00 mi vis)
   - `TOMORROW_IO`: `icon=ic_weather_fog_night`, `fog=Fog lift 6a` (blip at 06:00)
   - `WEATHER_API`: `icon=ic_weather_fog_night`, `fog=Fog lift 7a` (`Mist`, 1.00 mi vis)
   - Our existing dense-fog drawable (`ic_weather_fog_dense.xml`, present on both Android and desktop) almost never appeared because APIs rarely send the literal text `"Dense Fog"` and `HeaderContent.kt` only overrides the forecast icon for `RainNow`, not observed dense fog.
3. **Dew point gap:** Neither dew point nor humidity is currently persisted on `hourly_forecasts` or surfaced anywhere in the UI, even though dew point is already present in `rawMetar` and returned in the same HTTP response by all 6 major forecast APIs (NWS, Open-Meteo, Tomorrow.io, OWM via temp+humidity, WeatherAPI, Google Weather).

## Design Decisions

### 1. How Dew Point Is Drawn on the Hourly Temperature Graph

**Why NOT "only draw when close to temperature":**
- When `Td` is right next to `T` (like tonight's 48°F / 48°F), the dew-point line overlaps the temperature line (`FORECAST_NEUTRAL` dashed white / `OBSERVED` solid rose pink). Hiding `Td` everywhere else removes the visual cue of the curve *climbing to meet* `T` in the evening and *peeling away* after sunrise, leaving an overlapping fragment that's hard to notice or interpret.
- For users in humid summer climates (`T = 85°F, Td = 70°F`), a 15°F spread is very muggy — "only when close" would hide dew point right when they want it.

**Chosen visual rule (shared in `:shared`, rendered identically on Android and desktop):**
1. **Always draw the dew-point curve across the visible window when enabled, clipped strictly to the Temperature graph's own Y-range** (dew point **never** expands `minTemp` downward):
   - Dry afternoon (`T = 85°F, Td = 40°F`): the curve drops quietly below `graphBottom` and causes zero clutter or Y-axis squashing.
   - Fog / heavy-dew / frost night (`T = 48°F, Td = 48°F`): the curve visibly rises to touch the temperature curve, hugs it through saturation, and separates as morning warming dries surfaces out.
   - Muggy summer day (`T = 82°F, Td = 70°F`): the curve rides visibly below the temperature curve inside the chart.
2. **Solve the `Td ≈ T` overlap problem with a saturation highlight:**
   - Wherever `T - Td ≤ 1.8°F` (`1.0°C`, saturated / near-saturated — heavy dew, wet fog, or frost): draw a soft translucent **halo/ribbon** behind the curve (`#4DD0E1` teal at ~28% alpha, ~5 dp wide), shifting to **icy blue** (`#80D8FF` at ~34% alpha) when `T ≤ 34°F` (frost risk). Even when `Td` lies directly on top of the rose-pink actuals or white forecast line, the saturated stretch stands out immediately.
3. **Curve styling (distinct from white forecast, dotted ghost, and rose-pink actual):**
   - **Observed dew point (past, up to latest METAR/obs):** thin solid muted teal (`#4DD0E1` @ 65% alpha, ~1.2 dp), split across >3 h gaps like actual temperatures.
   - **Forecast dew point (future):** thin dotted/short-dashed muted teal (`#4DD0E1` @ 55% alpha, ~1.1 dp).
4. **Hover / detail readout (desktop `TemperatureGraph` hover):**
   - When hovering an hour with dew-point data, include `Td` and a compact status cue when notable (e.g., `Dew 48° · Saturated` when `T - Td ≤ 1.8°F`, `Dew 31° · Frost` when saturated and `T ≤ 34°F`, or `Dew 69° · Muggy` when `Td ≥ 65°F`).
5. **Always on (no Settings toggle):**
   - Per user preference ("skip the setting and just have it on"), dew point is always enabled without adding a Settings toggle; non-axis-expanding clipping keeps dry days clean automatically.

### 2. Live Dense-Fog Header Icon Override (Both Platforms, All Views)

1. **Shared icon priority in `HeaderContent.build(...)`:**
   - **Priority 1:** `RainNow` (`rainNow != null`) → blue raindrops (`ic_weather_rain_now_*`), **unchanged** (preserves `plans/261129-rain-now-station-hourly-amount.md` for shallow rain under radar beam).
   - **Priority 2 (new):** Active observed dense fog (`observedDenseFog == true`, resolved by shared `ActiveFogLift.isObservedDenseActive(observations, displaySourceId, nowMs)` using the existing `activeObservedDenseRun` rule: nearest fresh official station reporting `≤ ¼ SM FG` or `FogLevel.DENSE` with hysteresis through uninterrupted `>= FOG`) → **`ic_weather_fog_dense`** (already exists on Android & desktop).
     - Applies across all displayed sources (including Google Weather and Silurian, just like `RainNow`), because observed dense fog at the local airport is live ground truth rather than a forecast claim.
   - **Priority 3:** Forecast-based icon (`HeaderConditionIcon.iconName(...)`) — also upgrade a non-precipitation hourly forecast row whose `visibilityMi != null && visibilityMi <= 0.25f` (such as OWM's `Clouds` at 0.03 mi or Open-Meteo's `Light Fog` at 0.06 mi) to `IC_FOG_DENSE` so forecast icons match their own dense-fog visibility even when the text label is generic.
2. **Header log line:** Extend `HEADER_CONTENT` log line only minimally if needed (e.g. `icon=ic_weather_fog_dense` already records the outcome cleanly).

### 3. Shared Data, API Ingestion & Schema Changes

1. **Shared model (`ForecastTypes.kt`):**
   - Add `val dewPointF: Float? = null` to `HourlyForecast` and `ObservationReading`.
2. **Dew-point math helper (`:shared`, e.g. `DewPointMath.kt`):**
   - Magnus-Tetens conversion `dewPointFromTempAndHumidityF(tempF: Float, relativeHumidityPct: Float): Float?` (clamped so `Td ≤ T`, rejecting non-finite/out-of-range RH).
   - Shared unit/format helpers (`formatDewPoint`, spread classification: saturated `≤ 2.5°F`, frost `T ≤ 34°F && spread ≤ 2.5°F`, muggy `Td ≥ 65°F`).
3. **API ingestion (zero extra HTTP requests):**
   - **NWS (`NwsApi.kt`, `NwsForecastReply.kt`, `NwsHourlyGridMerge.kt`):** Parse `dewpoint.value` (`wmoUnit:degC` → °F) from `/forecast/hourly` periods and `properties.dewpoint` from `/gridpoints` for elapsed/merged hours.
   - **Open-Meteo (`OpenMeteoApi.kt`):** Add `dew_point_2m` to the existing `hourly=` parameter (already returns °F via `temperature_unit=fahrenheit`).
   - **Tomorrow.io (`TomorrowIoApi.kt`):** Parse `values["dewPoint"]` (already °F with `units=imperial`) for hourly forecast and 5-min history.
   - **OpenWeatherMap (`OpenWeatherMapApi.kt`):** Compute `dewPointF` from `main.temp` + `main.humidity` via `DewPointMath` and linearly interpolate across each 3-hour step (clamped `≤ temp`).
   - **WeatherAPI (`WeatherApi.kt`):** Parse `hourObj["dewpoint_f"]`.
   - **Google Weather (`GoogleWeatherApi.kt`):** Parse `obj.degrees("dewPoint")`.
   - **Silurian (`SilurianApi.kt`):** Leave `null` (no dew-point or humidity field in current hourly schema; verify during implementation if `dew_point`/`relative_humidity` is present and parse if so).
   - **Observations (`MetarObservationMapper.kt`, `NwsObservationMapper.kt`, `SynopticApi.kt`):** Populate `dewPointF` from decoded METAR `bestDewpointCelsius` (and NWS observation `dewpoint.value`), with `DewPointSeries` also falling back to `MetarDecoder.decode(rawMetar)?.bestDewpointCelsius` for pre-migration observation rows already in the DB!
4. **Database migrations (both platforms, SQLite `minSdk`-safe `ALTER TABLE ... ADD COLUMN`):**
   - **Android Room (`WeatherDatabase.kt`):** Bump v95 → v96 (`MIGRATION_95_96`):
     - `ALTER TABLE hourly_forecasts ADD COLUMN dewPointF REAL DEFAULT NULL`
     - `ALTER TABLE observations ADD COLUMN dewPointF REAL DEFAULT NULL`
     - Update `HourlyForecastEntity`, `ObservationEntity`, entity mappers, and export schema `96.json`.
   - **Desktop SQLite (`DesktopWeatherDatabase.kt`, `DesktopWeatherDao.kt`):** Bump `SCHEMA_VERSION` 47 → 48:
     - `addColumnIfMissing(stmt, "hourly_forecasts", "dewPointF", "REAL")`
     - `addColumnIfMissing(stmt, "observations", "dewPointF", "REAL")`
     - Wire column into insert/upsert/select queries (and `HourlyForecastSql` / `HourlyTableMerge` if referenced).
5. **Shared Dew-Point Series & Geometry (`:shared` `com.weatherwidget.shared.graph.DewPointSeries`):**
   - Resolves past observed dew-point points (from nearest fresh station / blended observations matching the displayed source's actuals provider, falling back to `rawMetar` for historical rows) and future forecast dew-point points (from displayed source's `HourlyForecast.dewPointF`, clamped `≤ temperature`).
   - Splits observed series across >3 h gaps (same rule as `ActualTemperatureLineSegments`).
   - Computes contiguous saturation spans (`T - Td ≤ 1.8°F` / `1.0°C`, tagged `isFrost = T ≤ 34°F`) and shared visual style constants (`LINE_ARGB`, `OBSERVED_ALPHA`, `FORECAST_ALPHA`, `SATURATION_HALO_ARGB`, `FROST_HALO_ARGB`, `SATURATION_SPREAD_F`, `FROST_TEMP_F`).
   - Thin rendering calls in Android (`TemperatureGraphSeriesRenderer.kt` + `TemperatureGraphRenderer.kt`) and Desktop (`TemperatureGraph.kt`), both drawing inside `clipRect(top..graphBottom)` without altering `TemperatureAxisScale`.

## Verification & Testing Plan

### New Integration Tests
1. **Room Migration 95 → 96 Test (`app` instrumented / MigrationTest):** Create a v95 Room DB with existing `hourly_forecasts` and `observations` rows, run `MIGRATION_95_96`, verify existing rows read back with `dewPointF = null` and new rows with `dewPointF` round-trip cleanly.
2. **Desktop SQLite Migration 47 → 48 & DAO Round-Trip Test (`shared`):** Open a v47 desktop SQLite DB, run `DesktopWeatherDatabase.initialize()`, verify `dewPointF` columns exist on `hourly_forecasts` and `observations` and round-trip through `DesktopWeatherDao`.
3. **API Client Pipeline Integration Tests (`shared`, Ktor `MockEngine`):** Verify dew-point parsing end-to-end across NWS (`/forecast/hourly` + `/gridpoints`), Open-Meteo (`dew_point_2m`), Tomorrow.io (`dewPoint`), OWM (temp + humidity Magnus derivation + 3h interpolation), WeatherAPI (`dewpoint_f`), and Google Weather (`dewPoint`).
4. **Cross-Platform Header Dense-Fog Integration Test (`shared` + `desktop`):** Replay tonight's 2026-12-27 `KNUQ` (`1/4SM FG 09/09`) + NWS (`Patchy Fog`), OWM (`Clouds` 0.03 mi), and Google (`Mostly Cloudy`) rows through `HeaderContent.build` and verify `IC_FOG_DENSE` is returned when `rainNow == null`, while `RainNow` still takes precedence when active.

### New Unit / UI Tests
1. **`DewPointMathTest` (`shared`):** Magnus formula accuracy across cold/fog/muggy/dry cases, clamping `Td ≤ T`, invalid RH handling, and saturation/frost/muggy classification thresholds.
2. **`DewPointSeriesTest` (`shared`):** Past observed points (both stored `dewPointF` and `rawMetar` fallback), >3 h gap splitting, forecast points, clamping `Td ≤ T`, saturation span detection (`≤ 2.5°F`), frost span tagging (`≤ 34°F`), and no-op when `showDewPoint = false` or source has no dew point (Silurian).
3. **`HeaderDenseFogIconTest` (`shared`):** Live observed dense fog overrides NWS/OWM/Open-Meteo/Google/Silurian to `IC_FOG_DENSE`; clear/light mist does not override; `RainNow` outranks dense fog; forecast `visibilityMi ≤ 0.25f` upgrades non-precip forecast icon to `IC_FOG_DENSE`.
4. **Settings & Persistence Tests (`shared` + `app` + `desktop`):** `DisplaySettings.showDewPoint` default, `diffFrom`, Android `WeatherDisplayPreferences` round-trip, Desktop `config.json` round-trip & merge reconciliation.
5. **Rendering Smoke Tests (`app` Robolectric / instrumented + `desktop` Compose):** Temperature graph renders cleanly with `showDewPoint = true` across dry (clipped below axis), saturated (overlapping + halo), frost (`≤ 34°F`), and missing-data (Silurian) scenarios without shifting the temperature Y-axis.

### Existing Tests Updated
- `MigrationSqliteCompatGuardTest` (automatically validates `MIGRATION_95_96` SQLite compatibility).
- `HeaderContentTest` / `HeaderConditionIconTest` (pass new optional `observedDenseFog` / `visibilityMi` behavior where needed).
- `DisplaySettingsTest` / `DesktopConfigReconcileTest` (include `showDewPoint` field in full-settings diff/reconcile assertions).
- `OpenMeteoApiTest` (expect `dew_point_2m` in requested `hourly=` query parameter if strictly asserted).

### Living Docs & Runtime Verification
- Update `arch/ARCHITECTURE.md` (header icon precedence, hourly temperature dew-point curve + `DisplaySettings.showDewPoint`, and API dew-point ingestion) and `arch/forecast-and-observation-cadence.md` if observation/header rules are referenced there (check via `rg` in `arch/` to avoid duplication).
- Visual verification on **both** a running Android emulator (Temperature graph + Daily/Hourly headers with dense fog & dew point) and the **desktop app** (`scripts/buildStart-desktop.sh`), plus the full cross-platform gate:
  `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`

## Decisions Finalized (2026-12-27)

1. **Always on:** No Settings toggle added; dew point is always drawn on the Hourly Temperature graph (clipped to the temperature Y-axis).
2. **Saturation halo threshold:** `T - Td ≤ 1.0°C` (`1.8°F`), with frost tint when `T ≤ 34°F`.
3. **Header icon:** Override to `ic_weather_fog_dense` for observed dense fog (`≤ ¼ mi FG`) and non-precipitation forecasts with `visibilityMi ≤ 0.25 mi`; clear-night `T == Td` stays clear on the header icon.
4. **Forecast-delta label color (`ForecastDeltaLabel.colorArgb`):** Switch from cold-blue thermostat tint (`#5AC8FA`, which clashed with the cyan dew-point curve on cold mornings) to neutral white (`WeatherColors.FORECAST_NEUTRAL`, `#FFFFFFFF`), matching the white forecast curve and desktop's daily `+6.5 fcst` overlay across both platforms.
5. **Today-only `T−Td` column in Forecast Comparison (`DaySourceComparison`):** Lowest-priority optional column (drops first before `Now` when narrow; shown at `HEADER_RAIN_MIN_GAP_DP` when room allows) showing each source's current interpolated `T − Td` spread (1 decimal below 10°, whole degrees at 10°+; tinted teal `#4DD0E1` when `≤ 1.0°C` / `1.8°F` and icy blue `#80D8FF` when frost `T ≤ 34°F`), sortable smallest-spread-first with blanks last, with localized legend text across all 20 Android locales and desktop.
6. **Follow-up polish (verified from live desktop screenshots & API probe):**
   - Removed the `lastObs → future` handoff bridge in `DewPointSeries.build` so observed and forecast dew-point lines never draw a vertical cliff/saturation wall at `NOW` when actuals diverge from the forecast; the forecast dew-point curve starts cleanly on the forecast curve interpolated at `latestObservedMs`.
   - Wired Silurian's `dewpoint_temperature` (with `humidity` Magnus-Tetens fallback) in `SilurianApi.kt` so all 7 forecast sources carry dew point.
