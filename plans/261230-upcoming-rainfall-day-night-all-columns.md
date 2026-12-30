# Upcoming Rainfall: Show Day, Night, and All Columns Together

## User Prompts

1. `"Forecast Comparison" : "Upcoming rainfall" : I would like to see day, night, and all at the same time, and remove the button.  Less important: range, and the blue bar.`
2. `What do you think of prioritizing the blue bar over the range?`
3. `yes`
4. `emulator: it says: "& min-max" .  Doesn't make sense to me.`
5. `emulator: in the legend for "Upcoming rainfall" it says: "& min-max" .  Doesn't make sense to me.`
6. `Sounds good.  What do you think above day night and all columns we put something that says median?`
7. `yes`
8. `Is it helpful to have "all median" in the legend?  I think we can skip it?`
9. `do it`

## Motivation & Width Analysis

Previously (`plans/261228-upcoming-rainfall-day-night-all-selector.md`), Forecast Comparison's **Upcoming rainfall** card showed a single `Median` column controlled by a `Day | Night | All` segmented button. Comparing daytime vs nighttime rain across a multi-day storm required toggling back and forth, and the extra toggle button occupied the card header.

Replacing the single `Median` column and the `Day | Night | All` button with side-by-side **`Day`**, **`Night`**, and **`All`** median columns lets the user read all three windows for every rainy day at a glance. Using the same responsive priority-drop pattern as `DaySourceComparison.layout`, the lower-priority **`[Bar]`** and **`Range`** columns stay visible where width permits and drop cleanly on narrower viewports:

| Viewport (inner table width at `16sp`) | Columns shown | Approximate text + min-gap width |
|---|---|---|
| Desktop default (`520dp` window → `~468dp`), tablets, unfolded Fold, landscape | `Date \| Day \| Night \| All \| Range \| [Bar] \| Src` | `~368dp` + `44–140dp` bar (fits all 7) |
| Medium / standard portrait phones (`~325–415dp`) | `Date \| Day \| Night \| All \| [Bar] \| Src` (`Range` dropped first) | `~278dp` + `44–140dp` bar (fits 6) |
| Narrow portrait phones / Fold cover (`< ~325dp`) | `Date \| Day \| Night \| All \| Src` (`Range` and `[Bar]` dropped) | `~270dp` (generous breathing room) |

Live check on `~/.local/share/weather-widget/weather.db` (`2026-12-30`) confirms a typical 9-day storm window spans both hourly-covered near-term days (populated `Day`, `Night`, and `All`) and daily-only far-out days (where `Day` and `Night` show `—` and `All` shows the daily fallback total).

## Proposed Design (Maximizing `:shared`)

### 1. Unified Multi-Period Row Model (`:shared`)

- **`shared/src/main/kotlin/com/weatherwidget/shared/graph/UpcomingRainfall.kt`**
  - Replace the 3-way `SummaryByPeriod` + `Period` enum + `logPeriodChange` + `loadAll`/`summarizeAll` with a single unified `List<DaySummary>` returned by `load(...)` and `summarize(...)`.
  - Keep the exact per-window calculation for each `(source, date)`:
    - **`Day`** (`8am–8pm`, `DailyRainLabels.dayWindowMs`): stitched hourly only — **never** falls back to 24h daily `precipAmountMm`.
    - **`Night`** (`prev 8pm–8am`, `DailyRainLabels.nightWindowMs`): stitched hourly only — **never** falls back to 24h daily `precipAmountMm`.
    - **`All`** (`prev 8pm–8pm`): stitched hourly over `[(date − 1) 8pm, date 8pm)` (`historicalLeadMs = 0L`), falling back to newest non-climate daily `precipAmountMm` past hourly reach.
  - Extend `DaySummary` to carry all three medians and independent wettest flags for the same day:
    - `medianMm: Float`, `minMm: Float`, `maxMm: Float`, `hasAllCoverage: Boolean` (for `All`, `Range`, and `[Bar]`).
    - `dayMedianMm: Float?` (`null` = no source has hourly coverage for that day's `8am–8pm` window → formats as `—`; `0f` when hourly-covered and dry → formats as `0`).
    - `nightMedianMm: Float?` (`null` = no source has hourly coverage for that day's `prev 8pm–8am` window → formats as `—`; `0f` when hourly-covered and dry → formats as `0`).
    - `isWettest: Boolean` (wettest overall by `All` median within `MEASURABLE_MM`, or max if all medians are 0 — puts `★ ` on the Date cell).
    - `isWettestDay: Boolean` (wettest `Day` by median within `MEASURABLE_MM`, requires `dayMedianMm >= MEASURABLE_MM`).
    - `isWettestNight: Boolean` (wettest `Night` by median within `MEASURABLE_MM`, requires `nightMedianMm >= MEASURABLE_MM`).
  - Include a calendar day in `today .. today + HORIZON_DAYS` whenever any of `All`, `Day`, or `Night` has `maxMm >= MEASURABLE_MM` (`0.01 in`). Return `emptyList()` on dry weeks so the card hides cleanly.
- **`shared/src/main/kotlin/com/weatherwidget/shared/graph/UpcomingRainfallPlacement.kt`**
  - Simplify `decide(rows: List<UpcomingRainfall.DaySummary>, today: LocalDate)` to take the unified `List<DaySummary>` directly (same 7-day `All` median thresholds and 4 vertical slots, filtering `hasAllCoverage`).

### 2. Shared Table Formatting & Priority-Drop Layout (`:shared`)

- **`shared/src/main/kotlin/com/weatherwidget/shared/graph/UpcomingRainfallTable.kt`**
  - Remove selector constants (`SELECTOR_OPTIONS`, `SELECTOR_FONT_SP`, `SELECTOR_RADIUS_DP`).
  - Add shared `WETTEST_TEXT_ARGB: Int` matching `DataScreenStyle.ACCENT` (`0xFF4FC3F7`) so wettest `Day`, `Night`, and `All` cells highlight consistently in bold accent blue on both platforms without adding extra character width.
  - Update `Cells` to hold `date`, `dateLabel` (prefixed with `★ ` when `isWettest`), `day`, `night`, `all`, `range`, `sources`, `isWettest`, `isWettestDay`, `isWettestNight`, `isSelected`, and `All` bar fractions (`barFraction`, `minBarFraction`, `maxBarFraction`).
    - Format `day` / `night`: `"—"` when `null`, `"0"` when `< MEASURABLE_MM`, otherwise `DailyRainLabels.formatPrecipAmount(...)`.
    - Format `all`: `"—"` when `!hasAllCoverage`, otherwise `formatAmountOrZero(...)`.
    - Format `range`: `"—"` when `!hasAllCoverage || coveringSources <= 1`, otherwise existing `formatRange(...)`.
  - Update `Layout` to include `dateWidth`, `dayWidth`, `nightWidth`, `allWidth`, `rangeWidth`, `barWidth`, `sourcesWidth`, `gap`, **`showRange: Boolean`**, and **`showBar: Boolean`**, with a 3-tier priority fit ladder:
    1. **All 7 columns** (`Date | Day | Night | All | Range | [Bar] | Src`) when `availForBar >= minBarWidth`.
    2. **Drop `[Bar]` first** (`Date | Day | Night | All | Range | Src`) when text + Range fit with `minGap`.
    3. **Drop `Range` too** (`Date | Day | Night | All | Src`) when narrow, with proportional scaling safety net only if even the 5 core columns exceed `tableWidth`.
  - Add shared `Log.v` trace of the chosen tier (`width`, `showRange`, `showBar`, `barWidth`, `gap`).

### 3. Remove Selector & Persisted Preference on Both Platforms

- **Desktop (`:desktop`)**
  - `UpcomingRainfallCard.kt`:
    - Accept `rows: List<UpcomingRainfall.DaySummary>` (remove `period` and `onPeriodChange` parameters).
    - Remove `UpcomingRainfallPeriodSelector` and `upcomingRainfallEmptyText`.
    - Render header title `"Upcoming rainfall"` alone, then the unified columns (`Date`, `Day`, `Night`, `All`, optional `Range`, optional `[Bar]`, `Src`).
    - Bold + `ObsStyle.accent` on each column's peak cell (`isWettestDay` in `Day`, `isWettestNight` in `Night`, `isWettest` in `All`), and `★ ` + bold on `Date` for `isWettest`.
    - Legend dynamically adapts to `layout.showBar`:
      - With bar: `"★ wettest All (blue = column peak) · Day 8am–8pm, Night prev 8pm–8am, All 24h · bar: All median & min–max · click a day to inspect"`
      - Without bar: `"★ wettest All (blue = column peak) · Day 8am–8pm, Night prev 8pm–8am, All 24h · click a day to inspect"`
  - `ForecastComparisonWindow.kt`: remove `upcomingRainfallPeriod` state, `onUpcomingPeriodChange` callback, and `upcomingRainfallPeriod` config writes.
  - `DesktopConfig.kt`: remove `upcomingRainfallPeriod` (`DesktopConfigStore` has `ignoreUnknownKeys = true`, so existing saved `config.json` files continue to load cleanly).
- **Android (`:app`)**
  - `activity_forecast_comparison.xml`: remove `upcoming_rainfall_period_selector` (and its extra horizontal header wrapper) and `upcoming_rainfall_empty`.
  - `ForecastComparisonActivity.kt`:
    - Store `upcomingRainfallRows: List<UpcomingRainfall.DaySummary>`.
    - Remove `renderUpcomingRainfallSelector`, `upcomingRainfallPeriodTag`, and empty-period branching.
    - Render the unified columns matching `UpcomingRainfallTable.layout` (`showRange` and `showBar`), highlighting `isWettestDay`, `isWettestNight`, and `isWettest` with bold + `DataScreenStyle.ACCENT`.
    - Choose `upcoming_rainfall_legend` (with bar) vs `upcoming_rainfall_legend_no_bar` (without bar) based on `layout.showBar`.
  - `WeatherDisplayPreferences.kt` & `WidgetStateManager.kt`: remove `KEY_UPCOMING_RAINFALL_PERIOD`, `upcomingRainfallPeriod()`, and `setUpcomingRainfallPeriod(...)`.
  - `app/src/main/res/values*/strings.xml` (all 20 locales): add `upcoming_rainfall_col_date` (`Date`), keep/rename `Day` / `Night` / `All` column header strings, update `upcoming_rainfall_legend` and add `upcoming_rainfall_legend_no_bar`, and remove obsolete selector/empty-period/median strings.

### 4. Living Documentation

- Update `arch/ARCHITECTURE.md` (`UpcomingRainfall`, `UpcomingRainfallTable`, `UpcomingRainfallPlacement` bullet) to describe the unified `Date | Day | Night | All | [Range] | [Bar] | Src` table, independent column-peak highlights, responsive drop order (`[Bar]` then `Range`), and removal of the selector/persisted period preference.

## Verification & Testing Plan

### New Integration Tests
1. **`UpcomingRainfallHostContract` (`:shared` testFixtures, exercised on real Room via `RoomUpcomingRainfallHostContractTest` and real desktop SQLite via `DesktopUpcomingRainfallHostContractTest`):**
   - Verify unified `UpcomingRainfall.load` on a multi-day storm with distinct daytime vs nighttime peaks plus a far-out daily-only day: each `DaySummary` exposes `dayMedianMm`, `nightMedianMm`, and `medianMm` simultaneously; hourly-covered dry night reports `0f` (not `null`); daily-only far-out day reports `dayMedianMm = null`, `nightMedianMm = null`, and daily fallback in `medianMm`; `isWettestDay`, `isWettestNight`, and `isWettest` independently highlight the right rows identically on Room and desktop SQLite.
2. **`ForecastComparisonUpcomingRainfallRoboTest` (`:app`, Robolectric + real Room):**
   - Verify the selector is gone, all three `Day`, `Night`, and `All` columns render together on one row, hourly-covered dry half shows `0` while daily-only far-out day shows `—`, `isWettestDay` / `isWettestNight` / `isWettest` highlight independently, and tapping a row still navigates Forecast Comparison to that day.

### New Unit / UI Tests
1. **`UpcomingRainfallTest` (`:shared`):**
   - Verify unified `summarize` values (`dayMedianMm`, `nightMedianMm`, `medianMm`, `0f` vs `null`, independent `isWettestDay` / `isWettestNight` / `isWettest`).
   - Verify `UpcomingRainfallTable.cells` formatting (`0` vs `—` vs formatted amounts) and all 3 responsive tiers of `UpcomingRainfallTable.layout`: wide (`showRange = true, showBar = true`), medium (`showRange = true, showBar = false`), narrow (`showRange = false, showBar = false`), and extreme narrow scaling fallback.
2. **`DesktopUpcomingRainfallCardTest` (`:desktop`, Compose UI test):**
   - Verify the period selector no longer exists, `Date`/`Day`/`Night`/`All`/`Src` headers and values render together, wide container shows `Range` + bar legend while narrow container drops bar and `Range` and updates legend cleanly, and row click still invokes `onDayClick`.

### Existing Tests Updated
- Update `UpcomingRainfallPlacementTest`, `DesktopForecastComparisonPlacementTest`, `DesktopConfigSavePolicyTest`, `UpcomingRainfallTest`, `UpcomingRainfallHostContract`, `DesktopUpcomingRainfallCardTest`, and `ForecastComparisonUpcomingRainfallRoboTest` for the simplified `List<DaySummary>` API and removal of `upcomingRainfallPeriod`.

### Runtime & End-of-Task Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify visually in both the desktop Forecast Comparison window (at default width and narrowed) and on the Android emulator/device (portrait + landscape if available) that Day, Night, and All display together cleanly with no selector button and clean progressive drop of `[Bar]` and `Range`.
