# Session Summary: Forecast Comparison `T−Td` Investigation, Forecast Legend Clarity & `Observed T−Td` Ground-Truth Line

## User Prompts

1. `Fold - 7 : nws: t-td column says 3.9° ?  Why?`
2. `What do you think about using observed values instead of forecast?`
3. `The legend for that column says current temp, that doesn't suggest to me a forecasted temp.`
4. `Are you saying silurian doesn't have current temp or current dewpoint?`
5. `For legend wording, how does below sound?`
   `T−Td forecasted temp minus last reading dew point ...`
6. `ok, lets go with your recommendation`
7. `write a session summary to summaries/ dir`

## Verified Evidence & Root Cause

Live evidence captured from Fold 7 (`RFCY61FPNZA`, SM-F966U1, `2026-12-27 11:55 PST`, Mountain View `37.417, -122.089`), live `api.weather.gov` grid `MTR 93,87`, and `https://earth.weather.silurian.ai/api/v1/openapi.json`:

1. **Why Fold 7 showed `3.9°` for NWS in the `T−Td` column:**
   - The Forecast Comparison "All sources" table's `T−Td` column (`DaySourceComparison.currentDewSpread`) linearly interpolates each source's **own hourly forecast** (`temperature` and `dewPointF`) at `now`.
   - NWS's latest hourly issuance (`10:26 AM`, fetched `11:51 AM`) forecast:
     - `11:00 AM`: `T = 54.0°F`, `Td = 51.0°F` (`10.56°C`) → spread `3.0°F` (*Patchy Fog*)
     - `12:00 PM`: `T = 57.0°F`, `Td = 53.0°F` (`11.67°C`) → spread `4.0°F` (*Mostly Sunny*)
   - Interpolated at `11:55 AM` (`55/60`): `T = 56.75°F`, `Td = 52.83°F` → **`T − Td = 3.92°F` → `3.9°`**.
   - Meanwhile, NWS's forecast was running **`5.4°F` too warm** compared to live airport observations under persistent `OVC005` stratus:
     - `KNUQ` (2.4 mi, `11:35 AM`): `50.0° / 50.0°` (`10/10`) → **`0.0°`**
     - `KPAO` (3.8 mi, `11:47 AM`): `51.8° / 51.8°` (`11/11`) → **`0.0°`**
     - `KSJC` (9.9 mi, `11:30 AM`): `50.0° / 48.2°` → **`1.8°`**
   - The existing legend text (`T−Td current temp minus dew point; ≤ 1°C (1.8°F) is saturated (fog/dew/frost)`) omitted the word "forecast", making it read like live observed temperature instead of each source's forecast.

2. **Why observed values shouldn't replace the per-row forecast column:**
   - Only **4 of the 7 sources** store their own dew-point observations in `observations` (`NWS` METARs `0.0°`, `OPEN_METEO_MAIN` `1.6°`, `TOMORROW_IO_5M_HISTORY` `1.3°`, `WEATHER_API_MAIN` `5.2°`).
   - `GOOGLE_WEATHER`, `SILURIAN` (whose OpenAPI spec exposes only `/forecast/hourly` and `/forecast/daily` for lat/lon points, with no current-conditions or point-observation endpoint), and `OPEN_WEATHER_MAP` carry no native observations and borrow station METARs for actuals.
   - Keeping the `T−Td` column forecast-only while adding a bold **`Observed T−Td`** ground-truth line above the legend mirrors how `Fog` + `Observed dense fog` already work in the same table, preserves apples-to-apples provider comparison, and surfaces station truth directly.

## High-Level Description of Changes

- **Explicit forecast legend wording (Android all 20 locales + Desktop)**: Updated the `T−Td` legend entry from `"current temp minus dew point"` to `"forecast temp minus forecast dew point now; ≤ 1°C (1.8°F) is saturated (fog/dew/frost)"` so it is unmistakable that both `T` and `Td` in the column come from each source's hourly forecast.
- **Shared `Observed T−Td` ground-truth line above the legend (Android + Desktop)**: Added a Today-only `Observed T−Td: 0.0° (KNUQ 50°/50°)` summary line directly beneath `Observed dense fog`, powered by shared station-ranking and formatting logic in `:shared` (`DaySourceComparison`). The spread value tints teal when saturated (`≤ 1.0°C` / `1.8°F`) or icy blue on frost risk, and displays whenever the `T−Td` column is visible or observed air is saturated on narrower screens.

## Summary of Changes

1. **[DaySourceComparison.kt](../shared/src/main/kotlin/com/weatherwidget/shared/graph/DaySourceComparison.kt)**:
   - Added `ObservedDewSpread`, `ObservedDewSpreadDisplay`, `OBSERVED_DEW_MAX_AGE_MS` (2 h), `Row.observedDewSpread`, and default `Host.recentObservations(...)`.
   - Added `resolveObservedDewSpread(observations, nowMs)` ranking fresh valid observations within 2 h: (1) nearest official weather station (`HistoricalDataKind.STATION_OBSERVATION` + `StationType.OFFICIAL` within 25 km, newest reading per station resilient to `distanceKm` jitter), (2) nearest non-official station (PWS/CWOP within 25 km), (3) newest provider-native analysis row with `stationLabel = null` (omitting synthetic IDs like `OPEN_METEO_MAIN`), with `rawMetar` dew-point fallback via `DewPointSeries.resolveObservationDewPointF`.
   - Added `observedDewSpreadSummary`, `shouldShowObservedDewSpread` (shown whenever `showDewSpread` is true or observed air is saturated), and `formatObservedDewSpread` (°F/°C formatting and saturation/frost accent color).
   - Wired `load(...)` and `build(...)` to query and attach `observedDewSpread` on Today only.
2. **Android ([RoomDaySourceComparisonHost.kt](../app/src/main/java/com/weatherwidget/ui/RoomDaySourceComparisonHost.kt), [ForecastComparisonActivity.kt](../app/src/main/java/com/weatherwidget/ui/ForecastComparisonActivity.kt), 20 `values*/strings.xml`)**:
   - Injected `ObservationDao` into `ForecastComparisonActivity` and `RoomDaySourceComparisonHost` to implement `recentObservations`.
   - Rendered the bold `Observed T−Td: %1$s (%2$s)` summary line (with saturation/frost tint on the spread) in `sourceComparisonLegend`.
   - Updated `source_compare_legend_dew_spread` and added `source_compare_observed_dew_spread` across all 20 locales in `app/src/main/res/values*/strings.xml`.
3. **Desktop ([DaySourceComparisonTable.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/DaySourceComparisonTable.kt))**:
   - Implemented `DesktopDaySourceComparisonHost.recentObservations` using `DesktopWeatherDao.getObservationsInRange`.
   - Rendered the matching bold `Observed T−Td` summary line (with accent tint on the spread) in `legendText` and updated `LEGEND_TEXT[SortColumn.DEW_SPREAD]`.
4. **Living Docs ([ARCHITECTURE.md](../arch/ARCHITECTURE.md))**:
   - Updated the Forecast Comparison (`DaySourceComparison`) section to document the forecast-now `T−Td` column and the paired `Observed T−Td` ground-truth summary line.
5. **Tests**:
   - [DaySourceComparisonTest.kt](../shared/src/test/kotlin/com/weatherwidget/shared/graph/DaySourceComparisonTest.kt): Unit tests for `resolveObservedDewSpread` (station tier ranking, provider-native `OFFICIAL` deprioritization, `distanceKm` jitter handling, stale/QC/`NWS_BLEND` filtering, PWS/`rawMetar`/provider fallbacks), °F/°C formatting, accent colors, and `shouldShowObservedDewSpread`.
   - [DaySourceComparisonHostContract.kt](../shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/DaySourceComparisonHostContract.kt), [RoomDaySourceComparisonHostContractTest.kt](../app/src/test/java/com/weatherwidget/ui/RoomDaySourceComparisonHostContractTest.kt), [DesktopDaySourceComparisonHostContractTest.kt](../desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopDaySourceComparisonHostContractTest.kt): Cross-platform real Room + real desktop SQLite integration test verifying Today selects `KNUQ` (`0.0°`, `50°/50°`) over `OPEN_METEO_MAIN` and farther `KPAO`, while future days omit `observedDewSpread`.
   - [DesktopForecastComparisonSourcesTest.kt](../desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopForecastComparisonSourcesTest.kt): Compose UI test verifying the rendered legend includes `Observed T−Td: 0.0° (KNUQ 50°/50°)` and `T−Td forecast temp minus forecast dew point now`.
   - Updated `RoomDaySourceComparisonHost` test call sites in [HeaderRainParityRoboTest.kt](../app/src/test/java/com/weatherwidget/ui/HeaderRainParityRoboTest.kt) and [CloudCoverHourPersistenceIntegrationTest.kt](../app/src/test/java/com/weatherwidget/data/repository/CloudCoverHourPersistenceIntegrationTest.kt).

## Verification

- **Full cross-platform gate & deploy** (`./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`):
  - **8,174 JVM unit tests passed** (4,132 shared, 1,173 desktop, 890 short + 330 medium + 1,623 long + 26 localization Android).
  - **135 / 135 Android emulator tests passed** on `Generic_Foldable_API36` (40 s).
  - Installed debug APK on all **5 connected Android devices** (including Fold 7); dex budget clean (`0 of 33,588` methods over limit).
  - Desktop distributable rebuilt and restarted cleanly (`Window shown.`); verified live desktop SQLite DB holds fresh `KNUQ` (`50.0°/50.0°`, `3.8 km`, `stationType=1`) matching `Observed T−Td: 0.0° (KNUQ 50°/50°)`.
