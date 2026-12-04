# Sim Loop: Always Use Open-Meteo + Total Accumulation Layer (Phase 1)

Date: 2026-12-04

## User Prompts

1. `Brainstorm on ideas on how to fix the sim loop button.  I'm thinking just use open meteo all the time.  Any other ideas?`
2. `Lets start with 1 then after 1 finished move to 2`
3. `Can you document somewhere or in the plan the different brainstorm ideas you had?`
4. `Is there an option to increase shared code between android and desktop?  Why have different code for pill availability and routing?`
5. `yes`
6. `Can you write to agents.md and or elsewhere to always try to maximize shared code?`

## Brainstormed Options & Future Roadmap

Four candidate directions were evaluated before committing to **Option 1 (Phase 1)** followed by **Option 2 (Phase 2)**:

1. **Option 1 — Open-Meteo Always + Upgrades *(Phase 1 — this plan)***
   - **Core idea:** Route the Sim Loop pill unconditionally to the existing Open-Meteo rain map (`RainGridRepository`, 15×15 grid, Wide ±8° / Detail ±2°, 48 h forecast) on both platforms, globally for every source, and retire the dead `ajoros.github.io` WeatherNext viewer.
   - **Pros:** Already built and tested cross-platform; global coverage; zero backend or API keys; offline Natural Earth `BaseMap`; smooth value-level temporal + Catmull-Rom spatial interpolation.
   - **Cons:** Coarse spatial spacing (~120 km Wide, ~30 km Detail) softens convective showers; 225-point cold query takes ~10–20 s and consumes 225/600 per-minute IP quota; free API is non-commercial.
   - **Follow-on upgrades within Open-Meteo:**
     - **Total Accumulation layer (`RainLayer.TOTAL`)** at zero extra API cost *(included in Phase 1)*.
     - Optional **15-min nowcast zoom (0–6 h)** via `minutely_15` where native (US/Western Europe) on a tighter grid (e.g., 11×11 = 121 pts).
     - Optional **`models=` picker** (`best_match`, `gfs`, `ecmwf`, `icon`) to compare models in the same viewer.

2. **Option 2 — Free Government Forecast Map Services *(Phase 2 — next after Phase 1)***
   - **Core idea:** Reuse the app's existing WMS / XYZ tile + `BaseMap` rendering pipeline (`RadarFeed` / `RadarRepository`) to fetch real high-resolution numerical-model precipitation / simulated-radar map tiles from public meteorological agencies (free, no key, permissive licenses safe for Play Store):
     - **IEM HRRR Simulated Reflectivity (`mesonet.agron.iastate.edu`, US/CONUS):** 3 km HRRR `REFD` (simulated reflectivity) and `REFP` (reflectivity + rain/snow/ice precip type) TMS PNG tiles in **15-minute steps out to 18 h** (`hrrr::REFD-F<MINUTES>-0/{z}/{x}/{y}.png`). Fast pre-rendered tiles that look like future radar.
     - **ECCC MSC GeoMet (`geo.weather.gc.ca/geomet`, North America + Global, Gov. of Canada Open Data):** OGC WMS supporting `EPSG:4326` + `TIME=...` (same protocol as NWS radar) with **HRDPS (~2.5 km)**, **RDPS (~10 km, North America)**, and **GDPS (~15 km, Global)** precipitation + surface pressure/isobar layers.
     - **DWD GeoServer (`maps.dwd.de/geoserver`, Europe + Global, CC BY 4.0):** OGC WMS serving **ICON / ICON-EU / ICON-D2** precipitation forecast layers (strong European coverage, including Ukraine).
   - **Hybrid shape:** Probe latency, availability, and tile/WMS schemas live; integrate behind a shared provider/source switcher in the rain map viewer (e.g., high-res regional HRRR / GeoMet / DWD paired with Open-Meteo for global 48 h / chance-of-rain coverage).

3. **Option 3 — Unified "Past Radar → Future Sim" Timeline (Merge Radar + Sim Loop)**
   - **Core idea:** Combine the **Radar** pill (−2 h observed NWS/RainViewer radar) and **Sim loop** pill (+18–48 h forecast) into a single continuous map viewer, freeing graph space on the precipitation widget.
   - **Optional 0 → +60 min bridge:** Client-side radar extrapolation (phase-correlation advection on the newest observed radar frames, sketched in `notes/261021-free-radar-nowcast-sources.md`) to bridge live radar smoothly into model forecast hours.

4. **Option 4 — Self-Hosted WeatherNext 3 Renderer (Personal / Opt-In Only)**
   - **Core idea:** Render `0.1°` `imerg_tp_1hr`, MSLP/isobars, and cumulative rain frames from the user's verified free WeatherNext 3 access (`gs://weathernext3_statistics_spatial` or Earth Engine; see `notes/261204-weathernext-3-access-and-exploration.md`) via a scheduled job (home server, GitHub Actions, or Cloud Run).
   - **Constraint:** WeatherNext's Terms of Use prohibit redistributing real-time rendered maps to Play Store users without written permission (`weathernext@google.com`), so this is only viable as a personal/custom-URL option rather than a public default.

## Problem & Evidence

- The WeatherNext frame host (`https://ajoros.github.io/ai-weather-guy`, defined in `WeatherNextForecastClient.kt`) has been permanently down (HTTP 404) since 2026-10-20.
- Both platforms still route every non-`OPEN_METEO` source to the dead WeatherNext viewer:
  - Android (`app/src/main/java/com/weatherwidget/widget/handlers/PrecipViewHandler.kt` L620–626, L500): sets `simLoopIsOpenMeteo = displaySource == WeatherSource.OPEN_METEO`; every other source opens `RainForecastActivity` (dead 404 screen requiring a second click on "Use Open-Meteo rain map") and hides the pill completely outside `WeatherNextAvailability.showPill(lat, lon)` (North America & Pacific).
  - Desktop (`desktop/src/main/kotlin/com/weatherwidget/desktop/PrecipitationGraph.kt` L385–388 and `DesktopUiApplication.kt` L1659–1688, L1778): same split (`simLoopOpensOpenMeteo`), routing non-`OPEN_METEO` sources to `RainForecastWindow` and hiding the pill outside WeatherNext's map.
- Meanwhile, the Open-Meteo rain map (`RainGridRepository`, `RainGrid`, `RainGridRaster`, `BaseMap`, `OpenMeteoRainLoopActivity`, `OpenMeteoRainLoopWindow`) already works globally on both platforms from a single cached multi-location request, with Wide (±8°) and Detail (±2°) zooms, Amount (`mm/h`) and Chance (`%`) layers, and smooth Catmull-Rom + temporal value interpolation.
- This is **Phase 1** of the Sim Loop overhaul. **Phase 2** (separate follow-up plan after Phase 1 ships) will probe and integrate free high-resolution government forecast map services (e.g., IEM HRRR 3 km simulated reflectivity, ECCC MSC GeoMet WMS, DWD GeoServer ICON WMS).

## Goals (Phase 1)

1. **Always open the Open-Meteo rain map from the Sim Loop pill** on both Android and desktop, for every weather source and every location globally (same availability rule as the Radar pill: any valid location; API 31+ on Android).
2. **Add a Total Accumulation layer (`RainLayer.TOTAL`)** to the Open-Meteo rain map at zero extra API cost, computed as the running cumulative precipitation across the fetched 48-hour grid (matching the storm-total view that `qpf_acc` provided in the old WeatherNext viewer).
3. **Retire the dead `ajoros.github.io` WeatherNext viewer and client code** (moving the shared `formatUtcToLocal` helper used by both Open-Meteo viewers into `:shared` `com.weatherwidget.shared.rainmap.RainLoopTime`, and updating `RadarActivity.EXTRA_LAT`/`EXTRA_LON` to reference `OpenMeteoRainLoopActivity`), leaving `RainLoopLoadError` intact for Open-Meteo and Phase 2 providers.
4. **Keep Android & desktop UI consistent** (3 layer buttons: Amount / Chance / Total + Zoom toggle, proper legend units `in`/`mm` vs `in/h`/`mm/h`, localized strings in all 20 Android locales, and compact button sizing so all 4 buttons fit cleanly on narrow phone screens).

## Design

### 1. Shared `:shared` (`com.weatherwidget.shared.rainmap` & `com.weatherwidget.shared.graph`)

Maximize shared code across Android and desktop so both platforms are thin UI/Canvas shells:

- **`SimLoopPill.kt` (pill availability):**
  - Add `SimLoopPill.Availability(val offerRadar: Boolean, val offerSimLoop: Boolean)` and `SimLoopPill.availability(hasLocation: Boolean, platformSupported: Boolean = true): Availability`. Both `PrecipViewHandler` (Android) and `PrecipitationGraph` (desktop) call this single rule instead of maintaining parallel availability logic.
  - Update KDoc on `placeRadarAndSimLoop` (Sim Loop is now global too; Radar still gets placement priority first so observed radar is never dropped when space is tight).
- **`RainLoopTime.kt` (new):**
  - Extract `formatUtcToLocal(...)` and its `localPattern` / `DateTimeFormatter` cache verbatim from `WeatherNextForecastClient.kt` so neither platform depends on the retired WeatherNext package.
- **`RainGrid.kt`:**
  - Add `TOTAL` to `enum class RainLayer { AMOUNT, CHANCE, TOTAL }`.
  - Add precomputed `cumulativeMm: Array<FloatArray>` on `RainGrid` (`cumulativeMm[0][i] = mm[0][i]`, `cumulativeMm[h][i] = cumulativeMm[h - 1][i] + mm[h][i]`).
  - `values(layer)` returns `mm`, `chance`, or `cumulativeMm`. Because `cumulativeMm` is monotonic per grid cell across hours, `valueAt(...)` and `RainGridRaster.field(...)` automatically perform smooth linear temporal + bounded Catmull-Rom spatial interpolation without special-casing.
- **`RainGridRaster.kt` (`RainColorScale`):**
  - Add `TOTAL_STOPS` (mm cumulative over the 48 h forecast window, aligned with typical storm totals up to ~4 in / 100 mm):
    - `1f` (~0.04 in): `0x8C97F58D`
    - `5f` (~0.2 in): `0xB451F051`
    - `15f` (~0.6 in): `0xC82D7DEE`
    - `30f` (~1.2 in): `0xD2FFC03D`
    - `60f` (~2.4 in): `0xDCFF6100`
    - `100f` (~4.0 in): `0xE6E41800`
  - `stops(layer)` dispatches `AMOUNT -> AMOUNT_STOPS`, `CHANCE -> CHANCE_STOPS`, `TOTAL -> TOTAL_STOPS`.
- **`RainMapSession.kt` (new — shared state machine & load/playback controller):**
  - Owns `TICK_MS = 35L`, `RainMapState` (`grid`, `layer`, `detail`, `pos`, `nowPos`, `playing`, `secondsPerHour`, `loading`, `error`), `advanceTick()` (wrapping end → `nowPos`), `seekTo(pos)`, `jumpToNow()`, `togglePlay()`, `selectLayer(layer)`, `setSpeed(secondsPerHour)`, `toggleZoom(lat, lon)`, and `load(lat, lon)` via `RainGridRepository`.
  - Preserves `pos` on zoom switches, initializes `pos = nowPos` on first load, and **reverts `detail` when a zoom-switch fetch fails** (fixing an existing desktop bug where a failed zoom toggle left the button out of sync with the displayed map).
- **`RainMapFormatting.kt` (new — shared readout, units, and legend model):**
  - `useInches(locale)` (single place for the US/GB check).
  - `formatRateNumber(mm, useInches)` and `formatTotalNumber(mm, useInches)`.
  - `readout(grid, layer, pos, locale, use24HourClock, zoneId)` returning structured `Readout(validTimeText, primaryNumber, unitKind, chancePercent)` so Android plugs values into localized `R.string.*` and desktop renders the English text with zero duplicated math.
  - `legend(layer, useInches)` returning `Legend(swatches: List<Swatch>, unitKind: UnitKind)` where `UnitKind` is `RATE_IN`, `RATE_MM`, `TOTAL_IN`, `TOTAL_MM`, or `NONE`.
- **`RainMapStyle.kt` (new — shared visual constants):**
  - Shared ARGB colors and dp dimensions for map land background, coast/lake/country/state lines, pin outer/inner circles, and active/idle control buttons, used by both `RainMapView` (Android Canvas) and `RainMapCanvas` (Compose Canvas).
- **Retire dead `ajoros.github.io` WeatherNext classes in `:shared`:**
  - Remove `shared/src/main/kotlin/com/weatherwidget/data/remote/weathernext/` (`WeatherNextAvailability.kt`, `WeatherNextCoordinateProjector.kt`, `WeatherNextDomain.kt`, `WeatherNextForecastClient.kt`, `WeatherNextFrameCache.kt`, `WeatherNextLayer.kt`, `WeatherNextModels.kt`) and `shared/src/main/kotlin/com/weatherwidget/shared/rainmap/WeatherNextLoop.kt`.
  - Keep `RainLoopLoadError.kt` (still used by Open-Meteo and ready for Phase 2 multi-frame providers; update KDoc comment).

### 2. Android `:app`

- **Pill availability & routing (`PrecipViewHandler.kt`, `SimLoopTouchTarget.kt`):**
  - `simLoopOffered = SimLoopTouchTarget.supported() && simLoopLocation != null` (global, all sources).
  - Always target `OpenMeteoRainLoopActivity::class.java` (update `SimLoopTouchTarget.apply` default `target` and `EXTRA_LAT`/`EXTRA_LON` constants to `OpenMeteoRainLoopActivity`).
  - Log `SIM_LOOP_PILL ... reason=placed|no_space|no_location|api<31 map=open_meteo`.
  - Update `RadarActivity.kt` `EXTRA_LAT`/`EXTRA_LON` to reference `OpenMeteoRainLoopActivity`.
- **Viewer UI (`OpenMeteoRainLoopActivity.kt`, `activity_open_meteo_rain_loop.xml`):**
  - Add `btn_layer_total` (`Total`) beside `Amount` and `Chance`, using compact horizontal padding (`minWidth="0dp"`, `minimumWidth="0dp"`, `paddingStart/End="10dp"`, `maxLines="1"`) so `Amount`, `Chance`, `Total`, and `Zoom in/out` fit cleanly on one row even on 320–360 dp widths and longer locales.
  - Switch `RainLoopTime.formatUtcToLocal(...)`.
  - Update `rebuildLegend()`:
    - `AMOUNT`: `amountLabel` + unit `in/h` or `mm/h` (`rain_map_unit_in` / `rain_map_unit_mm`).
    - `CHANCE`: `%` stops, no trailing unit.
    - `TOTAL`: `amountLabel` + unit `in` or `mm` (`rain_map_unit_total_in` / `rain_map_unit_total_mm`).
  - Update `tvHere` readout:
    - On `AMOUNT` / `CHANCE`: `Here: 0.05 in/h · 65%` (existing `rain_map_here`).
    - On `TOTAL`: `Here: 0.42 in total · 65%` (new `rain_map_here_total`, showing cumulative total up to the scrub position alongside chance).
- **Retire dead WeatherNext Android files:**
  - Remove `RainForecastActivity.kt`, `WeatherNextGoneStore.kt`, `res/layout/activity_rain_forecast.xml`, the `RainForecastActivity` entry in `AndroidManifest.xml`, and `provideWeatherNextForecastClient` in `AppModule.kt`.
- **Strings (all 20 `values*/strings.xml` locales):**
  - Add localized `rain_map_layer_total`, `rain_map_unit_total_mm`, `rain_map_unit_total_in`, `rain_map_here_total` in all 20 locale files (verified by `LocaleResourceParityTest`).
  - Remove WeatherNext-only strings (`sim_loop_use_open_meteo`, `sim_loop_model_run_unavailable`, `rain_loop_model_run`, `rain_loop_domain_*`, `rain_loop_layer_*`, `rain_loop_legend_*`, `rain_loop_prev`, `rain_loop_next`, `rain_loop_title_short`, `sim_loop_retry`) across all 20 locale files, while keeping shared strings used by `OpenMeteoRainLoopActivity`, `RadarActivity`, and `RainLoopErrorText` (`sim_loop_button`, `sim_loop_no_location`, `sim_loop_error_*`, `rain_loop_current_location`, `rain_loop_loading`, `rain_loop_valid`, `rain_loop_play`, `rain_loop_pause`, `rain_map_*`).

### 3. Desktop `:desktop`

- **Pill availability & routing (`PrecipitationGraph.kt`, `DesktopUiApplication.kt`):**
  - Set `simLoopOffered = true` unconditionally in `PrecipitationGraph.kt` (matching `radarOffered`).
  - Open `OpenMeteoRainLoopWindow` unconditionally when `simLoopVisible && currentConfig != null`; remove `simLoopForceOpenMeteo`, `simLoopOpensOpenMeteo`, `RainForecastWindow.kt`, and `DesktopWeatherNextGoneStore.kt`.
- **Viewer UI (`OpenMeteoRainLoopWindow.kt`):**
  - Add `RainLayer.TOTAL to "Total"` button beside `Amount` and `Chance`.
  - Switch to `RainLoopTime.formatUtcToLocal(...)`.
  - Match Android legend (`in` / `mm` on `TOTAL`, `in/h` / `mm/h` on `AMOUNT`) and "Here:" readout (`Here: 0.42 in total · 65%` on `TOTAL`).

### 4. Living Documentation

- Update `arch/ARCHITECTURE.md` (Rendering and interaction) to document the precipitation graph's **Sim loop** pill (global, all sources, Open-Meteo `RainGridRepository` with 1 h per-zoom disk cache, Wide ±8° / Detail ±2°, `Amount` / `Chance` / `Total` layers, Catmull-Rom spatial + linear temporal interpolation).
- Audit `arch/` via `rg` to ensure no stale WeatherNext / `ajoros.github.io` references remain.

## Verification Plan

### New Integration Tests
- **`RainMapTest` (`:shared`):** End-to-end `RainGridRepository` (Ktor `MockEngine` → disk cache → parsed `RainGrid`) + `RainGridRaster.render` verifying `RainLayer.TOTAL` produces monotonic cumulative precipitation across hours, interpolates smoothly between hours, and preserves exact totals when served from disk cache.
- **`OpenMeteoRainLoopActivityRobolectricTest` (`:app`, Robolectric):** Launch real `OpenMeteoRainLoopActivity` with `EXTRA_LAT`/`EXTRA_LON` and mock Ktor `HttpClient`, verify initial `Amount` render, click `Chance` and `Total` buttons verifying legend units (`in/h` → `%` → `in`) and `Here:` text update, toggle `Zoom in`/`Zoom out`, and verify error + tap-to-retry behavior.

### New Unit / UI Tests
- **`RainLoopTimeTest` (`:shared`):** Verify `RainLoopTime.formatUtcToLocal` formatting across 12h/24h clocks, locales, and invalid/null inputs (migrated & preserved from `WeatherNextTest`).
- **`RainMapTest` (`:shared`):** Unit tests for `RainGrid.cumulativeMm`, `RainLayer.TOTAL` interpolation via `valueAt`, and `RainColorScale.TOTAL_STOPS` transparency/monotonicity.

### Existing Tests Updated
- **`PrecipTouchRoutingRoboTest` (`:app`):** Assert Sim Loop pill is visible and launches `OpenMeteoRainLoopActivity` for all sources (`NWS`, `SILURIAN`, `OPEN_METEO`) and global locations (Mountain View and Kyiv).
- **`PrecipitationGraphPillsTest` (`:desktop`):** Update Kyiv / `SILURIAN` test to verify both `Radar` and `Sim loop` pills are now offered globally and do not overlap.
- **`RainLoopErrorRoutingTest` (`:desktop`):** Keep `RainLoopLoadError.englishText()` assertions; remove obsolete `simLoopOpensOpenMeteo` assertions.
- **`WidgetActivityPendingIntentFlagsGuardTest` (`:app`):** Confirm pinned request code `5600` and flags (`FLAG_ACTIVITY_NEW_TASK or FLAG_ACTIVITY_CLEAR_TOP`) remain intact with the new default target.
- **`LocaleResourceParityTest` (`:app`):** Verify 100% key parity across all 20 locales after adding the new `rain_map_*` strings and removing dead WeatherNext-only strings.
- Remove tests that solely tested the deleted `ajoros.github.io` WeatherNext classes (`WeatherNextTest`, `WeatherNextAvailabilityTest`, `WeatherNextFrameCacheTest`, `WeatherNextLoopTest`, `RainForecastActivityRobolectricTest`, `RainForecastLayerSwitchTest`, `DesktopWeatherNextGoneStoreTest`).

### Runtime Verification & End-of-Task Gate
1. Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
2. **Android emulator verification:** Switch widget to a non-Open-Meteo source (e.g., NWS / Google), open the precipitation graph, confirm the Sim Loop pill renders and opens `OpenMeteoRainLoopActivity` directly, and capture screenshots verifying `Amount`, `Chance`, `Total`, and `Zoom in` buttons fit cleanly without clipping.
3. **Desktop verification:** Open the desktop popup on a non-Open-Meteo source, switch to precipitation graph, click **Sim loop**, and confirm `OpenMeteoRainLoopWindow` opens directly with `Amount`, `Chance`, `Total`, and `Zoom in/out` working.
