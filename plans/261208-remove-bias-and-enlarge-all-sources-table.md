# Remove Bias Column and Increase Font Size in "All Sources" Table

## User Prompts

1. `"Forecast Comparison" : remove Bias column since it is in the temperature accuracy table and increase font size in "Forecast Comparison" table`

## Evidence & Current Behavior

1. **Duplicate Bias column (`DaySourceComparison.kt`, `ForecastComparisonActivity.kt`, `DaySourceComparisonTable.kt`):**
   - The top `"All sources for <day>"` table in Forecast Comparison currently shows a 30-day high `Bias` column (`SortColumn.BIAS`) and queries 30-day accuracy via `Host.highBias(...)`.
   - Now that the Temperature Accuracy table on the same screen displays both High and Low `Bias` (using the same 6h-prior rule and `forecast − actual` sign), the `Bias` column in `"All sources"` is redundant and consumes ~40dp of horizontal table width.
2. **Current font sizes:**
   - `"All sources for <day>"` uses `12sp` for group header (`Rain`), column headers, rows, and legend on both Android (`ForecastComparisonActivity.kt`, `activity_forecast_comparison.xml`) and desktop (`DaySourceComparisonTable.kt`).
   - Removing `Bias` frees enough width on a 360dp phone (~312dp table width) to bump the table to `14sp` and the legend to `13sp` while keeping the standard 8 columns (`Source`, `High`, `Low`, `Day`, `Peak`, `Night`, `Cloud`, `Age`) at full precision (`FitStep.ALL`), and keeping all 10 columns (including `Now` and `Total`) comfortably fitting on desktop.

## Proposed Design

### 1. Remove `Bias` from Shared `DaySourceComparison` (`:shared`)

- Remove `SortColumn.BIAS` from `DaySourceComparison.SortColumn`, `LEGEND_COLUMNS`, `Row.highBias`, `Cells.bias`, `Host.highBias(...)`, and `build(... highBias ...)`.
  - Saved preferences containing `"BIAS:desc"` / `"BIAS:asc"` automatically fall back to `Sort.DEFAULT` (`HIGH:desc`) via `Sort.decode`.
  - Keep `DaySourceComparison.formatBias(...)` since `TemperatureAccuracyTable` reuses it.
- Add shared font-size constants to `DaySourceComparison`:
  - `TABLE_FONT_SP = 14f` (was `12f`)
  - `LEGEND_FONT_SP = 13f` (was `12f`)
- Simplify `RoomDaySourceComparisonHost` (no longer needs `highBias` / `accuracyBias`) and `DesktopDaySourceComparisonHost` (no longer needs `biasBySource`) and `DaySourceComparisonHostContract`.

### 2. Platform UI Updates (`:app`, `:desktop`)

- **Android (`ForecastComparisonActivity.kt`, `activity_forecast_comparison.xml`, `strings.xml` + 19 locales):**
  - Remove `R.string.source_compare_col_bias` from the `"All sources"` header list and `R.string.source_compare_legend_bias` from the legend map (keeping `source_compare_col_bias` because the Temperature and Rain accuracy tables use it; removing unused `source_compare_legend_bias` from all 20 `strings.xml` files).
  - Render `"All sources"` header, `Rain` group label, and rows at `DaySourceComparison.TABLE_FONT_SP` (`14sp`) and measure with `comparisonTextMeasurer(DaySourceComparison.TABLE_FONT_SP)`.
  - Bump `source_comparison_legend` in `activity_forecast_comparison.xml` from `12sp` → `13sp`.
- **Desktop (`DaySourceComparisonTable.kt`, `ForecastComparisonWindow.kt`):**
  - Remove `"Bias"` from `HEADERS` and `SortColumn.BIAS` from `LEGEND_TEXT`; remove `biasBySource` plumbing in `ForecastComparisonWindow.kt`.
  - Render `RainGroupLabel`, `TableRow`, and `TextMeasurer` at `DaySourceComparison.TABLE_FONT_SP.sp` (`14.sp`), and `source_compare_legend` at `DaySourceComparison.LEGEND_FONT_SP.sp` (`13.sp`, `lineHeight = 18.sp`).

## Verification Plan

### New Unit / UI Tests
- Add a test in `shared/src/test/kotlin/com/weatherwidget/shared/graph/DaySourceComparisonTest.kt` verifying legacy saved `"BIAS:desc"` sort strings decode cleanly to `Sort.DEFAULT` (`HIGH:desc`).

### New Integration Tests
- Existing `RoomDaySourceComparisonHostContractTest` and `DesktopDaySourceComparisonHostContractTest` continue validating both SQLite hosts against `DaySourceComparisonHostContract` without `highBias`.

### Existing Tests Updated
- Update `DaySourceComparisonTest.kt`, `DaySourceComparisonHostContract.kt`, `RoomDaySourceComparisonHostContractTest.kt`, `DesktopDaySourceComparisonHostContractTest.kt`, `HeaderRainParityRoboTest.kt`, `DesktopHeaderRainParityTest.kt`, `ForecastComparisonSourcesRoboTest.kt`, `CloudCoverHourPersistenceIntegrationTest.kt`, and `DesktopCloudCoverHourIntegrationTest.kt` to match the updated 10-column `DaySourceComparison` signature.
- Run `LocaleResourceParityTest` to verify all 20 `strings.xml` files stay in parity.

### Runtime & Gate Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Visually verify the `"All sources"` table (no `Bias` column, `14sp` table / `13sp` legend) on `emulator-5554` and the live desktop window.
