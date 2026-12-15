# Plan: dense fog lift time (header + Forecast Comparison) and hourly ground-fog band

## User Prompts

1. > Is there anything in the weather APIs that suggest when the fog might lift?
2. > Any thoughts how to surface that info on the widget?
3. > yes, lets go with your recommendation.  Should something be put into daily forecast history?
4. > *(Design choices)*
   > - Forecast Comparison / `daily_history`: Conditional `Fog` column on foggy days (plus persist `fogClearedAt` / `observedFogClearedAt` so past days keep actual vs forecast lift time)
   > - Active indicator location: Widget header (compact tag like `Fog → 11a` shown only while observed fog is active, visible on both daily and hourly views)
   > - Displayed source misses fog: Displayed source only (blank if the displayed source missed the fog)
   > - Hourly graphs: Both temperature and cloud-cover hourly graphs (soft mist band along the bottom; on cloud cover you see ground fog lift into low stratus)
5. > Are we doing this for all fog levels or just dense and above?
6. > Lets go for dense and above only
7. > go
8. > I restarted desktop: I don't see indication in daily forecast view when fog will lift today
9. > yes *(include `≤ ¼ SM` observed dense advisory ceiling in `ActiveFogLift`/`HourlyFogBand`, and once observed dense fog is active allow the displayed source's own fog-clearing hour — e.g. NWS `Patchy Fog` → `Mostly Sunny` — while keeping non-fog sources blank)*
10. > Still don't see indication in daily forecast view when fog will lift today
11. > Lets lower font size if necessary and change that to "Fog lift 11a"  .  On pixel 7 pro: hourly graph.  Fog stops at 9 am , but I still see fog.
12. > Why did fold-4 lose the "Fog lift 11a" text?
13. > I still see fog, so would like to know when it lifts *(add dense-run hysteresis in `ActiveFogLift` & `HourlyFogBand`: once an uninterrupted fog run hits `≤ ¼ SM`, keep `Fog lift 11a` and the hourly band active while the station remains in fog proper `≤ 1 SM`/`FG`, clearing immediately once visibility rises above `1 SM`)*

## Evidence

Live Mountain View database (`~/.local/share/weather-widget/weather.db`, 2026-12-15 ~08:33 PST):

1. **Observed dense fog right now:**
   - `KNUQ` (3.8 km, nearest official station): `07:55` & `08:15` `M1/4SM FG OVC002 09/09` (`0.125 mi`, `FogLevel.DENSE`).
2. **Forecast lift times across sources for today:**
   - **Open-Meteo:** `Light Fog` with `0.06–0.31 mi` (`DENSE`) through `10:00`, lifting sharply to `7.58 mi` (`Overcast`) at **`11:00`**. Low cloud (`cloudCoverLow`) then thins `100%` (11:00) → `92%` (12:00) → `61%` (13:00) → `13%` (14:00) → `0%` (15:00).
   - **Tomorrow.io:** `Fog` with `0.10 mi` (`DENSE`) through `10:00`, lifting to `7.6 mi` (`Cloudy`) at **`11:00`**.
   - **OpenWeatherMap:** `0.13 mi` (`DENSE`) `09:00–11:00`, lifting to `1.8 mi` at `12:00`.
   - **NWS / Google Weather / Silurian / WeatherAPI:** did not forecast dense fog (`visMi` `6.0–10.0 mi`).
3. **Why dense-only (`FogLevel.DENSE`, `< ¼ SM`) is the right gate:**
   - Across Nov 9 – Dec 15 in Mountain View, `HINT` (7 days) and `LIGHT` mist (11 days) occurred on ~half of mornings, and `FOG` (`¼–1 SM`) is forecast on 5 consecutive days this week (Wed–Sun), whereas `DENSE` (`< ¼ SM`) occurred on only 3 mornings in ~5 weeks. Gating all three new surfaces to **`FogLevel.DENSE` (`level >= 4`)** keeps them high-signal and clutter-free.
4. **Shared compute already finds `firstClear`:**
   - Both `ForecastMorningFog.forWindow` and `ObservedMorningFog.forDate` already locate `firstClear` to compute `topTempF`, so capturing `clearedAtMs` requires no extra scan.

## Design

Maximize `:shared` ownership so Android and desktop stay thin shells with identical rules and visuals.

### 1. Persist fog lift time (`MorningFog.clearedAtMs`, Room v94 → v95, desktop SQLite v46 → v47)

- **`MorningFog`** ([MorningFog.kt](file:///home/dcar/projects/weather-widget/shared/src/main/kotlin/com/weatherwidget/shared/fog/MorningFog.kt)):
  - Add `val clearedAtMs: Long? = null` (epoch ms of the first hour/report below `MorningFog.heightLevel` after the last foggy hour/report; `null` while fog is ongoing past the latest reading/noon or when there is no fog).
  - `ForecastMorningFog.forWindow`: sets `clearedAtMs = firstClear?.dateTime`.
  - `ObservedMorningFog.forDate`: sets `clearedAtMs = firstClear?.timestamp`.
  - `MorningFog.combine(a, b)`: takes `listOfNotNull(a.clearedAtMs, b.clearedAtMs).maxOrNull()`.
  - `MorningFog.fromColumns(...)` gains optional `clearedAtMs: Long? = null` (backward compatible; `NONE` stores `null`).
- **Database schema (`ADD COLUMN` only — `minSdk` SQLite safe):**
  - `forecasts.fogClearedAt INTEGER` and `daily_history.observedFogClearedAt INTEGER`.
  - Android Room: bump `WeatherDatabase` `94 → 95`, add `MIGRATION_94_95`, export `app/schemas/.../95.json`, wire `ForecastEntity`, `DailyHistoryEntity`, `DailyHistoryDao.updateBlendIfUnchanged`, and `RoomDailyBlendRecomputeHost`.
  - Desktop SQLite: bump `DesktopWeatherDatabase.SCHEMA_VERSION` `46 → 47`, add `FORECAST_FOG_CLEARED_AT_COLUMN` / `DAILY_HISTORY_FOG_CLEARED_AT_COLUMN`, wire `DesktopWeatherDao` (`upsertForecasts`, `upsertDailyHistory`, `updateBlendIfUnchanged`, readers).
  - Shared models: add `fogClearedAt: Long? = null` to `DailyForecast` (`ForecastTypes.kt`) and `observedFogClearedAt: Long? = null` to `DailyHistory` (`DailyHistory.kt`).
  - Bump `DailyBlendRecomputeRun.WRITE_RULES_VERSION` `9 → 10` so tracked days inside the retention window populate `observedFogClearedAt`.

### 2. Active dense fog lift indicator in the widget header (`ActiveFogLift` + `HeaderContent` + `HeaderFit`)

- **New `:shared` resolver `ActiveFogLift.kt`** (`shared/.../fog/ActiveFogLift.kt`):
  - Mirrors `RainNow` for freshness (`RainNow.STATION_MAX_AGE_MS = 75 min`, `RainNow.FUTURE_SKEW_MS = 5 min`, nearest official fog-capable station via `ObservedMorningFog.canSpeakToFog`, skipping unconfirmed spikes older than `ObservedMorningFog.ACTIVE_MS = 45 min`).
  - **Active gate (dense only):** active only when the nearest station's latest fresh report decodes to **`level >= FogLevel.DENSE`** (`< 0.25 mi`). The instant a station reports `< DENSE` (or ages out), returns `null`.
  - **Lift time (displayed source only, strict isolation):** scans the displayed source's own `hourly` rows from `now` truncated to the hour forward through the end of the fog window (`+12 h`):
    - Requires at least one **`level >= FogLevel.DENSE`** hour at or after the current hour (or the just-started hour) in the displayed source's hourly rows — if the displayed source did not forecast dense fog (e.g., Google Weather / WeatherAPI / NWS today), returns **`null`**.
    - Finds the first subsequent hour below `FogLevel.FOG` (`firstClear`), returning `Lift(clearedAtMs, visibilityMi)`.
  - **Shared formatting:** `ActiveFogLift.formatHeaderLabel(lift, zone, use24HourClock, fogWord)` → compact string such as `"Fog →11a"` (12h) or `"Fog →11:00"` (24h), using `DailyRainLabels.formatPeakHour` (with localized `"Fog"` string resource on Android so `LocalizationTest` stays clean).
- **`HeaderContent` + `HeaderFit`** (`:shared`):
  - `HeaderContent.Content` gains `val fogLiftText: String? = null` (passed via `activeFogLift: ActiveFogLift.Lift? = null` in `HeaderContent.build(...)`, logged in `HEADER_CONTENT`).
  - `HeaderFit.Measured` gains `val fogLift: Float = 0f`; `HeaderFit.Plan` gains `val showFogLift: Boolean = false`.
  - Priority: offered after `delta` / `rain` and before `date` / `"from yest"` caption, with `narrowButtons = false` (so it never pushes action buttons off narrow widgets, and drops gracefully if the header is too tight). When `showFogLift` is true, `"from yest"` caption stays hidden (same rule as rain %).
- **Platform shells (thin rendering only):**
  - **Desktop (`DesktopWidgetHeader.kt`):** compute `activeFogLift` alongside `rainNow`, measure and render `content.fogLiftText` in soft fog-white (`#D0DAE2`) beside `precipText` when `fit.showFogLift`.
  - **Android Daily (`DailyHeaderResolver.kt` + `DailyForecastHeaderRenderer.kt` + `HeaderWidthChecker.kt`):** draw `fogLiftText` onto the header Canvas right after `precipText` in the matching cool fog-white paint (`#D0DAE2`).
  - **Android Hourly & Fullscreen (`TemperatureHeaderStateBuilder.kt`, `PrecipViewHandler.kt`, `CloudCoverViewHandler.kt`, `HourlyHeaderBinder.kt`, `HeaderRemoteViewsBinder.kt`, `FullscreenWidgetActivity.kt`):** add `R.id.fog_lift_text` (`visibility="gone"` by default) beside `R.id.precip_probability` in `widget_weather.xml` and `activity_fullscreen_widget.xml`, bound via `HeaderRemoteViewsBinder.bindFogLift(...)`.

### 3. Hourly ground-fog band on Temperature & Cloud-Cover graphs (`HourlyFogBand`)

- **New `:shared` planner `HourlyFogBand.kt`** (`shared/.../fog/HourlyFogBand.kt`):
  - **Input:** displayed source's `hourly` rows covering the visible graph window (`minTimeMs..maxTimeMs`), plus `observations` (for the displayed source's actuals provider) for past hours `< currentHourStartMs`, and `nowMs`.
  - **Per-hour dense fog evaluation (dense only, `level >= FogLevel.DENSE`):**
    - Past hours (`< currentHourStartMs`): nearest fog-capable station in that hour (`ObservedMorningFog.nearestPerHour`, spike-filtered via `ObservedMorningFog.spikes`); included only if `level >= FogLevel.DENSE`.
    - Current & future hours (`>= currentHourStartMs`): displayed source's own `ForecastMorningFog.hourFog(hour)`; included only if `level >= FogLevel.DENSE`.
  - **Geometry (`HourlyFogBand.plan(...)`):**
    - Groups contiguous dense-fog hours into spans `[startMs, endMs]`, each carrying per-hour visibility (or span samples) mapped through `FogOpacity.alpha` (`65%` at 200 m, `78%` at 100 m, `90%` at ≤ 30 m pea-soup).
    - Emits layered translucent rounded horizontal mist ovals/strips anchored at `graphBottom`, rising **`BAND_HEIGHT_FRACTION = 0.24f`** of `graphHeight`, denser at the ground (`graphBottom`) and fading smoothly upward to `0%` (same nested-layer compositing math as `FogPatch` so Android `Canvas` and desktop Compose `Canvas` render pixel-identically and never rely on shaders that launchers might flatten).
    - Softly feathers left/right span edges (onset and lift) over ~half an hour so fog rolls in and lifts smoothly at the exact forecast/observed hour.
  - **Draw order:** painted **after** the night/day background shading and **before** the curves/actual lines/labels on both **Temperature** and **Cloud Cover** graphs (`TemperatureGraphRenderer.kt`, `CloudCoverGraphRenderer.kt`, desktop `TemperatureGraph.kt`, `CloudCoverGraph.kt`). On Cloud Cover, you see the dense ground-fog band at the bottom lifting cleanly into the low-cloud fill at 11 AM.

### 4. Forecast Comparison conditional `Fog` column (`DaySourceComparison`)

- **Per-row data (`DaySourceComparison.Row`):**
  - Add `val denseFog: MorningFog? = null` — populated from **each source's own forecast fog** (`row.hourlySummary.fog` else `ForecastMorningFog.forDate(sourceHours)`), kept **only when `level >= FogLevel.DENSE`**.
  - Keeping each row strictly on its own forecast lets you compare at a glance which sources predicted dense fog and when each thinks it lifts (e.g., today: Open-Meteo `100m →11a`, Tomorrow.io `160m →11a`, OWM `210m →12p`, NWS/Google/Silurian/WeatherAPI `—`).
- **Observed dense fog baseline (`DaySourceComparison.ObservedFogSummary`):**
  - On today / past days where `daily_history` has `observedFogLevel >= FogLevel.DENSE`, return a compact summary line for the table header/legend: e.g., `Observed fog: 200m (active)` on today while ongoing, or `Observed fog: 200m (cleared 10:35a)` once cleared.
- **Formatting (`DaySourceComparison.Cells`):**
  - New `fog: String` cell: formats visibility in meters (or concise `≤30m` / `100m` / `200m`) + lift hour if known, e.g. **`100m →11a`** (or `200m` if ongoing past noon; `—` when that source had no dense fog).
  - New `SortColumn.FOG(firstDescending = false)` (placed beside `CLOUD`; sorts densest visibility first, ties by lift time, `—` last).
- **Conditional visibility & responsive layout (`DaySourceComparison.layout`):**
  - `showFog`: **`true` only when at least one row has `denseFog != null`**. On non-dense-fog days (the vast majority of days), the table is 100% unchanged.
  - When `showFog` is true, `Fog` participates in responsive fit (dropping gracefully only if the screen is too narrow even after dropping `Now` and `Amount`, never overflowing).
- **Localization & both UIs:**
  - Android: add `source_compare_col_fog`, `source_compare_legend_fog`, `source_compare_observed_fog_active`, `source_compare_observed_fog_cleared`, and `header_fog_word` in `values/strings.xml` (and follow repository localization test rules).
  - Wire identically in `DaySourceComparisonTable.kt` (desktop) and `ForecastComparisonActivity.kt` (Android).

### 5. Living documentation updates

- [arch/ARCHITECTURE.md](file:///home/dcar/projects/weather-widget/arch/ARCHITECTURE.md): document `ActiveFogLift` in the header, `HourlyFogBand` on Temperature & Cloud Cover graphs, and `DaySourceComparison`'s conditional dense `Fog` column.
- [arch/daily-history-extremes.md](file:///home/dcar/projects/weather-widget/arch/daily-history-extremes.md): add `observedFogClearedAt` to the `daily_history` column table and update the `WRITE_RULES_VERSION` note (`10`).

## Verification & Testing

### New Unit / UI Tests
- `ActiveFogLiftTest` (`:shared`):
  - Active `KNUQ M1/4SM` (`DENSE`) + Open-Meteo dense fog clearing at 11:00 → `"Fog →11a"` (12h) / `"Fog →11:00"` (24h).
  - Active `KNUQ M1/4SM` + Google Weather / NWS (no dense fog forecast) → `null` (strict displayed-source-only).
  - Station reporting `1/4SM FG` (`FOG`, not `DENSE`) or `3SM BR` (`LIGHT`) → `null` (dense-only gate).
  - Stale station report (`> 75 min` old) or unconfirmed spike (`> 45 min` old) or newer clear report → `null`.
- `HourlyFogBandTest` (`:shared`):
  - Contiguous dense-fog hours produce layered strips along `graphBottom` with opacity matching `FogOpacity.alpha` (`200 m` 65%, `100 m` 78%, `30 m` 90%) and vertical fade to 0%.
  - `FOG` (`¼–1 SM`) and `LIGHT` mist hours draw nothing (dense-only gate).
  - Past hours use observed METAR dense fog (with spike suppression) while future hours use displayed source's forecast dense fog.
- `HeaderContentTest` & `HeaderFitTest` (`:shared`):
  - Verify `fogLiftText` flows into `HeaderContent.Content` and `HEADER_CONTENT` log line; `HeaderFit` keeps `showFogLift` when room allows, suppresses `"from yest"` beside it, never squeezes action buttons, and drops it cleanly on narrow widgets.
- `DaySourceComparisonTest` (`:shared`):
  - Conditional `Fog` column hidden on non-dense-fog days (`FOG`, `LIGHT`, `NONE`); shown when any source has `DENSE` fog; formats `100m →11a` / `—`; sorts densest first; observed dense fog summary line formats active vs cleared time.
- `ForecastMorningFogTest` & `ObservedMorningFogTest` (`:shared`):
  - Verify `clearedAtMs` equals `firstClear` timestamp (and `null` when ongoing).

### New Integration Tests
- `WeatherDatabaseMigrationTest` (`:app` instrumented, real SQLite): test `MIGRATION_94_95` preserves existing rows and adds `forecasts.fogClearedAt` and `daily_history.observedFogClearedAt`; `MigrationSqliteCompatGuardTest` verifies `minSdk` SQLite compatibility.
- `DesktopFogStorageTest` (`:desktop`, real SQLite):
  - Test desktop v46 → v47 migration keeps existing rows and adds both `clearedAt` columns.
  - End-to-end `DailyBlendRecomputeRun` + `ForecastPersistRun` + `DaySourceComparison.load` on real SQLite verifying `observedFogClearedAt` and `fogClearedAt` round-trip and drive the conditional `Fog` column and observed summary.
- `DesktopHourlyFogBandTest` / Android Robolectric renderer test: verify Temperature and Cloud Cover graphs render the ground-fog band without colliding with curves/labels and remain clean when no dense fog is present.

### Existing Tests Updated
- `ForecastPersistHostContract` / `DailyBlendRecomputeHostContract`: verify `clearedAtMs` round-trips cleanly through both Android Room and Desktop SQLite hosts.
- `HeaderContentTest` / `HeaderFitTest` / `DaySourceComparisonTest` / `DesktopForecastComparisonSourcesTest`: update column count/layout expectations where needed (existing non-foggy day tests must keep the exact same columns since `Fog` is conditional).

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Visually verify on the live desktop app and Android emulator (Mountain View):
  - Daily & Hourly headers on Open-Meteo / Tomorrow.io vs NWS / Google Weather (active dense fog lift tag + strict source isolation).
  - Hourly Temperature & Cloud Cover graphs showing the ground-fog band lifting at 11 AM.
  - Forecast Comparison ("All sources for Tue Dec 15") showing the conditional `Fog` column and observed dense fog summary line, and confirming a clear day (e.g., Tue Dec 22) has no `Fog` column.
