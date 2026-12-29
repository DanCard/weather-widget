# Remove CombinedRainChance and Replace Daily/Night Rain Amount Rule with Tiered Thresholds

Status: **approved 2026-12-29**

## User Prompts

1. > Desktop: I see peak for tomorrow.io hourly rain chance at 90%.  On "Forecast comparison" , "All sources" it says peak 100%.
2. > I'm thinking of removing the combined rain chance for any source or redoing it somehow.  What do you think?
3. > Remove it, change the rule for displaying rain amount to something like:
   > If rain chance >= 85% and rain amount > 0.25 inches then display rain amount.
   > If rain chance >= 95% and rain amount > 0.2 inches then display rain amount.
   > If rain chance >= 97% and rain amount > 0.15 inches then display rain amount.
   > If rain chance 100% and rain amount exists then display rain amount.
4. > Also change secondary sort column on "all sources":
   > 1. when I click on day rain chance, secondary sort column should be rain amount.
   > 2. Same when I click on on night rain chance, secondary sort column is night rain amount.

## Evidence & Root Cause

Verified on desktop SQLite (`~/.local/share/weather-widget/weather.db`, 2026-12-29 06:55):

- Tomorrow.io's 8am–8pm hourly probabilities for Tue Dec 29 are `0, 40, 0, 0, 55, 65, 70, 50, 65, 70, 85, 90%` (`hourlyDayPrecipMax = 90`, `hourlyDayPrecipPeakAt = 19:00`).
- `CombinedRainChance.shown` (`GOOGLE_WEATHER ≥ 85%`, `WEATHER_API ≥ 89%`, `TOMORROW_IO ≥ 85%`) replaced `90%` with `hourlyDayPrecipCombined = 100%` (`1 − ∏(1 − pₕ)`), causing `"All sources"` (and the daily bar, rain evolution, and frozen `daily_history`) to display `100%` while the hourly graph peaked at `90%` and the `"All sources"` legend stated `"highest hourly chance, 8am–8pm"`.
- Across the live DB, 100% of rows crossing the threshold were boosted (49/49 Google, 41/41 Tomorrow.io, 41/41 WeatherAPI), creating a sharp cliff from `84%` to `100%` for 3 of 7 sources.
- Removing `CombinedRainChance` makes every displayed `%` across all sources and screens the honest 8am–8pm / 8pm–8am hourly maximum. Replacing the old `95% / 99% / > 1 in` amount-display split with a single source-agnostic tiered rule lets heavy soaking days (including Google, WeatherAPI, and Tomorrow.io) still show their rain amount on the daily widget without fabricating `100%`.

## Design

All logic lives in `:shared` so Android and desktop stay identical.

### 1. Remove `CombinedRainChance`

- Delete `shared/src/main/kotlin/com/weatherwidget/shared/util/CombinedRainChance.kt`.
- **`DailyRainLabels.kt`**:
  - Remove `dayCombined` and `nightCombined` from `DailyRainLabels.DayNightPrecip` and stop computing them in `periodMaxima`.
  - In `resolveLiveDayNightChance`, resolve directly from `dayNight.dayMax ?: daytimePrecipProbability ?: precipProbability` and `dayNight.nightMax ?: nighttimePrecipProbability` (removing `CombinedRainChance.shown` and the `COMBINED_RAIN_CHANCE` log).
- **`DailyHourlySummaries.kt`**:
  - Remove `dayPrecipCombined` and `nightPrecipCombined` from `DailyHourlySummaries.Summary`, `forDate`, `carryForward`, `liveDayNight`, and `liveDayNightFromRow`.
- **`ForecastTypes.kt`**, **`ForecastEvolutionGeometry.kt`**, **`ForecastEvolutionCutoff.kt`**:
  - Remove `hourlyDayPrecipCombined` and `hourlyNightPrecipCombined` from `DailyForecast` and `ForecastEvolutionCutoff.Row`.
  - Simplify `ForecastEvolutionGeometry.resolveRainChances` to use `hourlyDayPrecipMax` / `hourlyNightPrecipMax` with the existing `daytimePrecipProbability` / `precipProbability` and `nighttimePrecipProbability` fallbacks (no source-specific combined override).
- **Platform shells (`:app` and `:desktop`)**:
  - Stop passing/reading `hourlyDayPrecipCombined` / `hourlyNightPrecipCombined` in `ForecastComparisonActivity.kt`, `ForecastComparisonWindow.kt`, `ForecastEntity.kt` mapping helpers (`hourlySummary`, `withHourlySummary`, `toDailyForecast`), and `DesktopWeatherDao.kt`.
  - **Schema handling (no DB migration):** Leave the two nullable `INTEGER` columns (`hourlyDayPrecipCombined`, `hourlyNightPrecipCombined`) dormant on `forecasts` (defaulting to `null` on `ForecastEntity` and written as `NULL` / omitted on new desktop inserts), following the existing `hindcastLowTemp` precedent in `ForecastEntity.kt` / `DesktopWeatherDatabase.kt`. This avoids a table-recreation migration across the multi-MB `forecasts` table while keeping Room schema validation (v96) and historical migration tests (`MIGRATION_90_91`) intact. *(If you'd prefer a recreate-table migration to physically drop both columns, say so and we will add Room v97 + desktop v49.)*

### 2. Tiered Forecast Rain-Amount Display Rule (`DailyRainLabels`)

Add one shared helper and constants in `shared/src/main/kotlin/com/weatherwidget/shared/util/DailyRainLabels.kt`:

```kotlin
const val AMOUNT_TIER_100_PERCENT = 100
const val AMOUNT_TIER_97_PERCENT = 97
const val AMOUNT_TIER_95_PERCENT = 95
const val AMOUNT_TIER_85_PERCENT = 85

const val AMOUNT_TIER_97_MIN_EXCLUSIVE_MM = 0.15f * 25.4f // 3.81 mm
const val AMOUNT_TIER_95_MIN_EXCLUSIVE_MM = 0.20f * 25.4f // 5.08 mm
const val AMOUNT_TIER_85_MIN_EXCLUSIVE_MM = 0.25f * 25.4f // 6.35 mm

fun shouldShowForecastAmount(probability: Int?, amountMm: Float?): Boolean {
    if (probability == null || amountMm == null || amountMm <= 0f) return false
    return when {
        probability >= AMOUNT_TIER_100_PERCENT -> true
        probability >= AMOUNT_TIER_97_PERCENT -> amountMm > AMOUNT_TIER_97_MIN_EXCLUSIVE_MM
        probability >= AMOUNT_TIER_95_PERCENT -> amountMm > AMOUNT_TIER_95_MIN_EXCLUSIVE_MM
        probability >= AMOUNT_TIER_85_PERCENT -> amountMm > AMOUNT_TIER_85_MIN_EXCLUSIVE_MM
        else -> false
    }
}
```

Details & edge cases:
- **Positive amount guard (`amountMm > 0f`):** At `100%`, `"rain amount exists"` requires `amountMm != null && amountMm > 0f` so a zero-mm drizzle row stays `"100%"` rather than printing `"0in"` (matching existing night behavior).
- **Applies uniformly to day and night:**
  - `buildDailyRainLabel`: used for both **today** and **future days** (still after the future distance-scaled minimum probability check `getMinimumPrecipProbabilityDay`, which is always `< 85%`). Past days remain unchanged (observed gauge amount → radar → frozen forecast `%`).
  - `buildNightRainLabel`: used for **tonight**, **night in progress**, **later nights**, and **finished nights with `observedNightPrecipMm == null` and no radar**.
- **Remove superseded constants:** `HEAVY_RAIN_MIN_EXCLUSIVE_MM`, `FUTURE_HEAVY_AMOUNT_MIN_EXCLUSIVE_PERCENT`, `NIGHT_AMOUNT_MIN_PERCENT_NEAR`, and `NIGHT_AMOUNT_MIN_PERCENT_LATER` (replaced by the unified tier constants above).

### 3. Secondary Sort Column on "All sources" (`DaySourceComparison`)

Update `:shared` `DaySourceComparison.sort` (automatically applies to both Android and desktop):

- Add `secondarySortColumn(column: SortColumn): SortColumn?`:
  - `SortColumn.DAY_RAIN -> SortColumn.AMOUNT`
  - `SortColumn.NIGHT_RAIN -> SortColumn.NIGHT_AMOUNT`
  - all other columns → `null`
- When comparing rows with equal primary values and a non-null secondary column:
  - Rows with a non-blank secondary value (`amountMm > 0` / `nightAmountMm > 0`) sort ahead of blank/zero rows in either direction (matching the table's "blanks last" convention).
  - Non-blank secondary values sort in the same direction as the primary column (`DAY_RAIN:desc` → highest day amount first; `DAY_RAIN:asc` → lowest positive day amount first; same for `NIGHT_RAIN` / `NIGHT_AMOUNT`).
  - Final tie-breaker remains `row.sourceOrder`.

### 4. Living Documentation

- Update `arch/ARCHITECTURE.md`:
  - Remove the `CombinedRainChance` exception from the daily-view rain section and the Rain chance evolution summary; document that every source displays its 8am–8pm / 8pm–8am hourly maximum everywhere.
  - Document the unified tiered forecast amount rule (`100%` any positive amount; `≥ 97%` & `> 0.15 in`; `≥ 95%` & `> 0.20 in`; `≥ 85%` & `> 0.25 in`) for daily and night labels.
  - Note the `Day` → Day `Total` and `Night` → Night `Total` secondary sort tie-breakers for `"All sources"` if sorting is described there.

## Verification & Testing

### New Integration Tests

- **Android Room + shared pipeline** (`app/src/test/java/com/weatherwidget/data/repository/DailyRainAmountTiersStorageIntegrationTest.kt`, replacing `GoogleCombinedRainStorageIntegrationTest.kt`): real Room DAO → `ForecastPersistRun` → `DailyColumnBuilder` + `RoomDaySourceComparisonHost`, verifying that Google/Tomorrow.io/WeatherAPI rows at 85–90% keep their raw hourly max (`85%`/`90%`) in `DaySourceComparison` and `DailyColumn.dayPrecipProbability`, while `DailyColumn.dailyRainLabelText` swaps to the formatted amount iff the tiered amount threshold is met.
- **Desktop SQLite + shared pipeline** (`desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopDailyRainAmountTiersStorageTest.kt`, replacing `DesktopGoogleCombinedRainStorageTest.kt`): real `DesktopWeatherDatabase` / `DesktopWeatherDao` → `DailyColumnBuilder` + `DesktopDaySourceComparisonHost` verifying the same end-to-end parity on desktop.

### New Unit / UI Tests

- **`DailyRainLabelsTest.kt`**: boundary tests for `shouldShowForecastAmount` across all four tiers (`84%` vs `85%` at `0.25 in` / `0.26 in`, `94%` vs `95%` at `0.20 in` / `0.21 in`, `96%` vs `97%` at `0.15 in` / `0.16 in`, `99%` vs `100%` at `0.01 in` / `0 in` / `null`) for today, future days, tonight, later nights, and finished unmeasured nights.
- **`DailyColumnRainDisplayTest.kt`** (replacing `DailyColumnGoogleCombinedRainTest.kt`): verifies Google, WeatherAPI, and Tomorrow.io never boost `%` to combined, keep raw max in `dayPrecipProbability` / `nightPrecipProbability`, and show forecast amount vs `%` strictly per the tiered rule.
- **`DaySourceComparisonTest.kt`**: unit tests verifying `DAY_RAIN` ties break by `AMOUNT` (both `desc` and `asc`, blanks/zeros last within ties, equal amounts falling back to `sourceOrder`) and `NIGHT_RAIN` ties break by `NIGHT_AMOUNT` (both `desc` and `asc`, blanks/zeros last within ties, equal amounts falling back to `sourceOrder`).

### Existing Tests Updated

- `shared/src/test/kotlin/com/weatherwidget/shared/graph/DaySourceComparisonTest.kt`: update the `DAY_RAIN:asc` tie assertion in `each column sorts both ways...` (`GOOGLE_WEATHER` 1.0 mm now precedes `OPEN_METEO` 2.5 mm when both tie at 60% ascending).

- `shared/src/test/kotlin/com/weatherwidget/shared/util/DailyRainLabelsTest.kt`: update the old `95%`/`99%`/`> 1 in` day and night threshold tests to match the new unified tiered rule.
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/ForecastEvolutionRainTest.kt`: update `resolveRainChances` tests to assert raw `hourlyDayPrecipMax` / `hourlyNightPrecipMax` for Google/WeatherAPI/Tomorrow.io (no combined boost).
- `shared/src/test/kotlin/com/weatherwidget/data/local/desktop/DesktopForecastEvolutionRainIntegrationTest.kt`: update the Google 85% assertion to expect raw `85%` instead of combined `98%`.
- Keep `WeatherDatabaseMigrationTest` (`MIGRATION_90_91`) untouched since the historical migration still runs on older DBs.

### Runtime Verification & End-of-Task Gate

- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live on the restarted desktop app (and Android emulator if running) that Tomorrow.io on Tue Dec 29 shows **90%** in Forecast Comparison → `"All sources"` (matching its 90% hourly peak at 7pm) and displays its forecast rain amount on the daily bar (`90% ≥ 85%` and `> 0.25 in`).
