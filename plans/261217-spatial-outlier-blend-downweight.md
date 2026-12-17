# Spatial peer-consensus outlier downweighting for temperature blending

## User Prompts

1. `kpao reading seems broken: https://www.weather.gov/wrh/timeseries?site=KPAO .`
2. `Temperature reading when from 52 to 66.  Should we mark it as suspect and downgrade or ignore the reading?`
3. `yes`

## Evidence & Root Cause

- Verified live METAR (`aviationweather.gov` + `api.weather.gov`) and desktop SQLite database (`~/.local/share/weather-widget/weather.db`, `~/.config/weather-widget/config.json`) on `2026-12-17 11:38 PST` (Mountain View, NWS, default `personalStationDiscount = 95%` → `personalStationWeight = 0.05`):
  - `KPAO` (manual FAA tower LAWRS station, 6.08 km):
    - `10:47` (`171847Z`): `METAR KPAO 171847Z 00000KT 5SM BR BKN008 11/08 A3030` → **51.8°F**
    - `11:15` (`171915Z`): `SPECI KPAO 171915Z 01005KT 6SM BR SCT008 19/09 A3030` → **66.2°F** (human typo `19/09` instead of `11/09` or `12/09`)
  - All 4 concurrent neighboring stations (`11:10–11:15`) sat inside a **2.2°F** band:
    - `KNUQ` (O, 3.80 km): **51.8°F**
    - `AW020` (P, 2.21 km): **53.0°F**
    - `KSJC` (O, 15.89 km): **53.6°F**
    - `LOAC1` (F, 8.31 km): **54.0°F**
- Why existing QC did not catch it: `19/09` is structurally valid and `Td <= T`, so `MetarPlausibility.check` passes it, and upstream feeds (`api.weather.gov` / `aviationweather.gov`) did not flag it (`qcFailed = 0`).
- Exact impact: at `6.08 km` as an official station, `KPAO` received **24.4%** IDW weight, pulling the 11:15 blended observation from **52.05°F → 55.49°F** (**+3.44°F**), pushing displayed current temperature to ~56°F (`CURR_TEMP_RESULT obs=55.49`), spiking the hourly pink line, and risking today's blended daily high.
- Empirical validation across **10,489** stored NWS observations (current `weather.db`: 5,309 rows + pre-prune backup `weather.db.bak-pre-prune-20261101`: 5,180 rows, Mountain View + Scottsdale) using leave-in cohort `median` and robust span `2 × MAD` (requiring `N ≥ 3` active stations):
  - **Hard zero (`dev ≥ max(12°F, 2.5 × 2×MAD)`)**: hit **1 / 10,489** rows — **only** `2026-12-17 11:15 KPAO` (`66.2°F` vs `53.6°F` median, `dev = 12.6°F`, `2×MAD = 1.2°F`), **0 false positives**.
  - **Soft taper (`max(8°F, 1.5 × 2×MAD) ≤ dev < zeroCutoff`)**: hit **6 / 10,489** rows (0.06%) — 5 hillside `LOAC1` microclimate readings (`dev = 8.2–8.6°F`) and 1 `KSJC` nocturnal reading (`dev = 8.2°F`), each gently attenuated near `1.0` without any cliff.
  - **Mathematical properties of leave-in `median` + `2 × MAD`**:
    - `O(N log N)` once per candidate timestamp.
    - Guarantees at least one station always retains `1.0×` weight (the median itself always has `dev ≤ MAD < 3 × MAD ≤ softStart`), so bimodal coastal/inland splits like `[55, 55, 70, 70]` (`med = 62.5`, `2×MAD = 15`, `softStart = 22.5`) keep `1.0×` on all stations and can never collapse to all-zero.
    - Robust against two simultaneous outliers in 5+ stations (same or opposite direction).
    - Catches both one-off typos and persistently stuck/broken sensors (unlike a pure temporal jump check, rejected in `plans/260831-metar-physical-plausibility-qc.md`).
    - Leaves stored DB rows intact, so the blend self-heals automatically if later peer readings confirm a real front.

## Design

### 1. Shared spatial outlier weighting (`:shared`)

- New pure object `shared/src/main/kotlin/com/weatherwidget/shared/observations/SpatialOutlierWeight.kt`:
  - `MIN_STATIONS = 3` (below 3 active stations, return `1.0` for every station).
  - `SOFT_MIN_DEVIATION_F = 8.0`, `SOFT_SPAN_MULTIPLIER = 1.5`.
  - `ZERO_MIN_DEVIATION_F = 12.0`, `ZERO_SPAN_MULTIPLIER = 2.5`.
  - `enum class Status { NORMAL, SUSPECT, IGNORED }` (`1.0` → `NORMAL`, `0.0 < m < 1.0` → `SUSPECT`, `0.0` → `IGNORED`).
  - `multipliers(temperatures: List<Float>): DoubleArray`:
    - Computes cohort `median` and `mad = median(|t_i - median|)`, `span = 2.0 * mad`.
    - `softStart = max(8.0, 1.5 * span)`, `zeroCutoff = max(12.0, 2.5 * span)`.
    - For each `t_i`, `dev = |t_i - median|`:
      - `dev <= softStart` → `1.0`
      - `dev >= zeroCutoff` → `0.0`
      - Otherwise smooth Tukey biweight ramp: `u = (dev - softStart) / (zeroCutoff - softStart)`, `(1.0 - u * u)^2`.
    - Defensive fallback: if all multipliers are `0.0`, return all `1.0`s.
  - `statusOf(multiplier: Double): Status`
  - `classifyLatestRows(rows, nowMs, personalStationWeight, ...)`: applies the exact same active-cohort selection as `SpatialInterpolator` (`!qcFailed`, `age < BLEND_MAX_AGE_MS`, within `MAX_SPREAD_MS = 1 h` of newest, eligible under `personalStationWeight`) and returns `Map<String, Status>` keyed by `stationId` for station cards on both platforms.

### 2. Wire into both shared temperature blends (`:shared`)

- `ActualTemperatureSeriesBuilder.blendObservationSeries` & `computeWeightedBlend`:
  - Pre-screen raw station readings (`findIgnoredOutlierAnchors`) against concurrent eligible stations (`≤ LATEST_COHORT_SPREAD_MS`) so any hard-ignored (`0.0`) reading is skipped as a `before`/`after` interpolation or extrapolation anchor for *other* timestamps (preventing linear interpolation across `10:47 → 11:15 typo → 11:47` from creating twin humps on both sides of the spike), while still emitting it at its own timestamp so it appears transparently as `0.0% !` in `BlendBreakdown`.
  - Compute `SpatialOutlierWeight.multipliers` across the active (`decay > 0.0`) stations in `ranked`.
  - Apply before the `NEAR_ZERO_KM` snap (skip zeroed outliers from winning the snap; when a `NEAR_ZERO_KM` station is `SUSPECT`, fall through to the weighted blend rather than snapping 100% to it) and multiply each candidate's `w` by `outlierMultiplier`.
  - Carry per-candidate `outlierFactor: Double = 1.0` on `BlendContribution` (default `1.0` for backward compatibility) so `BlendBreakdown` and `BlendTableFormatter` know the exact factor used in the blend.
- `SpatialInterpolator.interpolateIDW`:
  - Apply the exact same `SpatialOutlierWeight.multipliers` over the active (`decay > 0.0`) stations in `cohort` (including before the `NEAR_ZERO_KM` snap) so `NwsBlend.current` / `NwsBlend.fetchReading` stay 100% aligned with `ActualTemperatureSeriesBuilder`.
- Bump `DailyBlendRecomputeRun.WRITE_RULES_VERSION` (`12` → `13`) so existing `daily_history` rows computed while an unflagged outlier was present rebuild once automatically on both platforms.

### 3. Cross-platform UI visibility (`:shared`, `:app`, `:desktop`)

- **Blend tab** (`BlendTableFormatter` in `:shared`, `BlendTableView.kt` on Desktop, `CurrentObservationsActivity.kt` on Android):
  - Add `outlierStatus: SpatialOutlierWeight.Status = NORMAL` to `BlendTableRow`.
  - Format `weightShare` with a compact `" !"` suffix when `outlierStatus != NORMAL` (e.g., `"0.0% !"` for ignored, `"6.2% !"` for suspect) so column width stays within `"100.0%"` on narrow phones and works identically in `renderText`.
  - Add one legend line explaining `! = suspect spatial outlier (downgraded; 0.0% = ignored)`.
  - Tint `raw`, `valueFedToBlend`, and `weightShare` red (`ObsStyle.error` / `BLEND_COLOR_ERROR`) when `IGNORED`, and amber (`EXTRAPOLATED_TINT` / `BLEND_COLOR_DERIVED`) when `SUSPECT` on both Android and Desktop.
- **Station cards** (`ObservationOrigin.of` in `:shared`, `ObservationAdapter.kt` + `FullscreenOverlayCardBuilder.kt` on Android, `CurrentObservationsWindow.kt` + `NowDotStationsPopup.kt` on Desktop):
  - Add `OUTLIER` and `SUSPECT` to `ObservationOrigin.Kind` (`QC_FAILED` > `STALE` > `OUTLIER` > `SUSPECT` > `WEB`/`API`).
  - Pass each visible station's `SpatialOutlierWeight.Status` (computed from the visible station list via `SpatialOutlierWeight.classifyLatestRows`) into `ObservationOrigin.of`.
  - Badge text: `"Outlier"` (red) / `"Suspect"` (amber); unlike `QC_FAILED`/`STALE`, keep displaying the station's reported temperature (tinted red/amber) so the user can immediately see *why* it was flagged (e.g. `66°` next to `52–54°` neighbors).
  - Add `station_origin_outlier` and `station_origin_suspect` across `app/src/main/res/values/strings.xml` and all 19 `values-*` locales to keep `LocaleResourceParityTest` green.

### 4. Living documentation (`arch/`)

- Update `arch/daily-history-extremes.md` (`## Location blend`) to document `SpatialOutlierWeight` alongside `ObservationOrigin.timeDecayFactor`.

## Verification

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/observations/SpatialOutlierWeightTest.kt`:
  - Pin `< 3` stations untouched, today's exact 5-station KPAO scene (`66.2°F` → `0.0`, 4 peers → `1.0`), 3-station official-only KPAO scene (`[51.8, 53.6, 66.2]` → `0.0` for `66.2`, `1.0` for both peers), soft taper continuity between `8°F` and `12°F`, bimodal coastal/inland split `[55, 55, 70, 70]` (all `1.0`), linear gradient `[50, 60, 70]` (all `1.0`), two simultaneous outliers in 5 stations, and `classifyLatestRows` freshness/cohort alignment.
- `shared/src/test/kotlin/com/weatherwidget/shared/actuals/BlendBreakdownCaptureTest.kt`:
  - Verify `BlendTableFormatter` marks ignored/suspect contributions with `" !"` and `outlierStatus`, and keeps normal rows unchanged.
- `desktop/src/test/kotlin/com/weatherwidget/desktop/BlendTableViewTest.kt` / `NowDotStationsPopupTest.kt` (and Android `ObservationAdapter` / `CurrentObservationsActivityRobolectricTest` as applicable):
  - Verify outlier/suspect badge and temperature rendering on both platforms.

### New Integration Tests
- End-to-end blend + aggregator + `NwsBlend` integration test (real `ActualTemperatureSeriesBuilder`, `ActualsAggregator.resolveCurrentObservation` + `aggregate`, and `SpatialInterpolator` / `NwsBlend.current`) using the real 2026-12-17 11:15 Mountain View KPAO scene:
  - Asserts `KPAO 66.2°F` receives `0.0%` weight in both `ActualTemperatureSeriesBuilder` and `NwsBlend.current`, blended current temp stays ~`52.05°F` (not `55.49°F`), KPAO stays zeroed when extrapolated forward to 11:35, and today's aggregated daily high is not inflated by the 66.2°F spike.
  - Asserts a broken `NEAR_ZERO_KM` station with ≥ 2 agreeing peers cannot hijack 100% of the blend.

### Existing Tests Updated
- Update any tests pinning `ObservationOrigin.Kind` exhaustive `when` branches, `BlendTableFormatter.LEGEND`, or `DailyBlendRecomputeRun.WRITE_RULES_VERSION`.

### Runtime Verification
- Run full cross-platform gate: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live desktop DB / `app_logs` (`CURR_TEMP_RESULT`, `current_status`, `daily_history`) and inspect the live desktop app / Android emulator to confirm KPAO's 66.2°F reading no longer skews the blend and is marked as an outlier.
