# Rain Chance Evolution Graph in Forecast Comparison

Status: **Approved 2026-12-03 — implemented**

## User Prompts

1. "Is there something in the widget that would graph the chance of rain over time?  For example for silurain I want to know how the chance of rain has changed over time for tomorrow friday."
2. "implement"
3. "What do you think about limiting the rain chance evolution to 7 days ?"
4. "implement"

## Current State (Verified)

- Forecast Comparison (`ForecastComparisonActivity` on Android, `ForecastComparisonWindow` on desktop) uses shared `ForecastEvolutionGeometry`, `ForecastEvolutionCutoff`, `ForecastEvolutionStyle`, and `ForecastComparisonViewLogic` to plot **High** and **Low temperature** forecast evolution (and Error mode on past days) for one `(targetDate, source)` at a time.
- Every changed daily fetch is already persisted in `forecasts` (`DailyForecastWrite` writes a new row whenever `precipProbability`, `daytimePrecipProbability`, `nighttimePrecipProbability`, `hourlyDayPrecipMax`, `hourlyNightPrecipMax`, `hourlyDayPrecipCombined`, or `hourlyNightPrecipCombined` changes; unchanged fetches re-stamp `lastConfirmedAt`).
- Verified in `~/.local/share/weather-widget/weather.db` for tomorrow (Fri 2026-12-04) across all 7 active sources (`SILURIAN` 49 rows, `OPEN_METEO` 63, `GOOGLE_WEATHER` 33, `OPEN_WEATHER_MAP` 22, `NWS` 21, `TOMORROW_IO` 20, `WEATHER_API` 7): historical rain probabilities are already present with no DB migration required.
- `ForecastDao.getForecastEvolution` (Android) already returns full `ForecastEntity` rows with all rain columns; `DesktopWeatherDao.getForecastEvolution` currently selects only temperature/timestamp columns and needs the rain columns added to its SELECT and `DesktopForecastRow`.

## Design Decisions

1. **Single shared Rain Chance Evolution card (Day + Night on one 0%–100% chart):**
   - Placed directly below **Low forecast evolution** on both Android (`ForecastComparisonActivity`) and desktop (`ForecastComparisonWindow`).
   - Plots **Day (8am–8pm)** as a solid blue curve + dots (`ForecastEvolutionStyle.RAIN_DAY_COLOR = "#4DA3FF"`) and **Night (8pm–8am)** as a dashed violet curve + dots (`ForecastEvolutionStyle.RAIN_NIGHT_COLOR = "#A78BFA"`) over one shared `TimeAxis`. Night is drawn beneath Day so Day stays readable when both sit at 0%.
   - Inline mini-legend in the card header (`Day` / `Night`), showing each item only when its series has points.
   - Fixed Y-axis `0%–100%` (`0%, 25%, 50%, 75%, 100%`) matching `PrecipitationGraph` so low-chance changes (e.g., 0% → 10%) stay proportional and all-0% days render cleanly.
   - Single-snapshot edge case (`timeAxis.isSingleTime`): draws centered dot(s) on the `0%–100%` grid with inline percentage label(s) (e.g. `80%`) identically on both platforms.
2. **Rain chance value resolution (1:1 parity with daily widget & "All sources" table):**
   - Shared `ForecastEvolutionGeometry.resolveRainChances(...)` applies the same rule as `DailyRainLabels.resolveLiveDayNightChance`:
     - `dayShown = CombinedRainChance.shown(sourceId, hourlyDayPrecipMax, hourlyDayPrecipCombined)`
     - `nightShown = CombinedRainChance.shown(sourceId, hourlyNightPrecipMax, hourlyNightPrecipCombined)`
     - `day = (dayShown ?: daytimePrecipProbability ?: precipProbability)?.coerceIn(0, 100)`
     - `night = (nightShown ?: nighttimePrecipProbability)?.coerceIn(0, 100)`
   - Far-future rows beyond hourly reach fall back smoothly to provider period / whole-day `precipProbability`, transitioning to `hourlyDayPrecipMax` (or `CombinedRainChance` for Google/WeatherAPI/Tomorrow.io) once hourly coverage arrives.
3. **Hindcast cutoff & bucketing:**
   - Reuses `DailyHistoryFreeze.dayWindowOpen` (`fetchedAt < targetDate 20:00`) for `dayRainChance` and `DailyHistoryFreeze.nightWindowOpen` (`fetchedAt < targetDate+1 08:00`) for `nightRainChance` in `ForecastEvolutionCutoff.apply`, independently of temperature cutoffs (`16:00` high / `06:00` low).
   - Uses the same 4-hour `ForecastEvolutionGeometry.bucketize` rule as High/Low, preserving trailing `lastConfirmedAt` confirmation points.
   - Trimmed to a rolling **7-day trailing fetch window** (`RAIN_EVOLUTION_WINDOW_DAYS = 7L`, `fetchedAt >= latestFetchedAt - 7d`) in `ForecastEvolutionGeometry.rainSeries` so medium-range 8–15 d flat/noisy tails on Silurian/Open-Meteo don't compress the recent week, while still graphing recent shifts when inspecting a target day >7 days out. Card titles append `(7d)` (localized via `evolution_days_ahead_format` on Android).
   - Temp-only callers/tests with default `null` rain fields remain untouched.
4. **Mode behavior:**
   - Visible in `GraphMode.EVOLUTION` (future days, today, and past days) whenever `rainSeries.hasAny` is true (`ForecastComparisonViewLogic.shouldShowRainEvolution`).
   - Hidden in `GraphMode.ERROR` (past-day temperature-error mode) so Error mode shows only error charts; reappears when switching back to Evolution mode.

## Proposed Changes

### 1. `:shared`
- **`ForecastEvolutionGeometry.kt`**:
  - Add `dayRainChance: Int? = null` and `nightRainChance: Int? = null` to `EvolutionPoint`.
  - Add `RainSeries`, `RAIN_CHANCE_AXIS` (`0..100`, step `25`), `formatPercentLabel`, `resolveRainChances(...)`, and `rainSeries(points)`.
- **`ForecastEvolutionCutoff.kt`**:
  - Add optional rain columns to `Row`, resolve `dayRainChance` / `nightRainChance` in `points(...)`, and apply `DailyHistoryFreeze.dayWindowOpen` / `nightWindowOpen` cutoffs per side in `apply(...)`.
- **`ForecastEvolutionStyle.kt`**:
  - Add `RAIN_DAY_COLOR = "#4DA3FF"` and `RAIN_NIGHT_COLOR = "#A78BFA"`.
- **`ForecastComparisonViewLogic.kt`**:
  - Add `shouldShowRainEvolution(isErrorMode: Boolean, hasRainPoints: Boolean): Boolean`.
- **`DesktopEntities.kt` & `DesktopWeatherDao.kt`**:
  - Add `hourlyDayPrecipMax`, `hourlyNightPrecipMax`, `hourlyDayPrecipCombined`, `hourlyNightPrecipCombined` to `DesktopForecastRow` and include all 7 rain columns in `DesktopWeatherDao.getForecastEvolution(...)`.

### 2. `:app` (Android)
- **`EvolutionGraphStyle.kt`**: expose `RAIN_DAY_COLOR` / `RAIN_NIGHT_COLOR` and add day/night curve, point, and inline value label paints to `PaintSet`.
- **`ForecastEvolutionRenderer.kt`**: add `renderRainChanceGraph(context, points, widthPx, heightPx): Bitmap`.
- **`app/src/main/res/layout/activity_forecast_comparison.xml`**: add `rain_graph_card` (title + inline Day/Night legend + `rain_chance_graph` `ImageView`) below `low_graph_card`.
- **`ForecastComparisonActivity.kt`**: pass rain columns from `ForecastEntity` to `ForecastEvolutionCutoff.Row`, gate `highCard`/`lowCard` on temperature points and `rainCard` on `shouldShowRainEvolution`, toggle Day/Night legend swatches, and render `renderRainChanceGraph`.
- **`app/src/main/res/values*/strings.xml` (all 20 locales)**: add `forecast_evolution_rain_title`, `forecast_evolution_rain_day`, and `forecast_evolution_rain_night`.

### 3. `:desktop`
- **`ForecastComparisonWindow.kt`**:
  - Pass rain columns from `DesktopForecastRow` to `ForecastEvolutionCutoff.Row`.
  - Add `RainEvolutionGraph` card with inline Day/Night legend (`Modifier.testTag("rain_evolution_graph")`) below Low forecast evolution, drawing the shared `RainSeries` and `RAIN_CHANCE_AXIS` with Compose `DrawScope`.

### 4. Living Documentation
- Update `arch/ARCHITECTURE.md` to document the Forecast Comparison rain-chance evolution graph (Day/Night series, fixed 0%–100% scale, `CombinedRainChance` parity, `DailyHistoryFreeze` cutoffs).

## Verification & Testing Plan

### New Integration Tests
- **Desktop SQLite DAO → Cutoff → RainSeries integration test** (`shared/src/test/kotlin/com/weatherwidget/data/local/desktop/DesktopForecastEvolutionRainIntegrationTest.kt`): inserts real multi-fetch `forecasts` rows (including Silurian hourly day/night maxima, Google `CombinedRainChance` values, far-day `precipProbability` fallbacks, and post-cutoff same-day fetches) into a real SQLite `DesktopWeatherDatabase`, reads them through `DesktopWeatherDao.getForecastEvolution`, runs `ForecastEvolutionCutoff.points` + `ForecastEvolutionGeometry.rainSeries`, and asserts the full round-trip series and cutoffs.
- **Android Room DAO → Cutoff → Renderer integration test** (`app/src/test/java/com/weatherwidget/ui/ForecastComparisonRainEvolutionRoboTest.kt`): inserts real multi-fetch `ForecastEntity` rows into Room (`TestDatabase`), queries `ForecastDao.getForecastEvolution`, verifies `ForecastComparisonActivity` renders `rain_graph_card` visible in Evolution mode (with non-empty rendered bitmap and correct Day/Night legend visibility) and hides it in Error mode or when no rain values exist.

### New Unit / UI Tests
- **`shared/src/test/kotlin/com/weatherwidget/shared/graph/ForecastEvolutionRainTest.kt`**: unit tests for `resolveRainChances` (hourly max, `CombinedRainChance` for Google/WeatherAPI/Tomorrow.io, `daytimePrecipProbability`/`precipProbability` fallback, clamping), `rainSeries` bucketing & `allTimestamps`, `formatPercentLabel`, `RAIN_CHANCE_AXIS`, and `ForecastComparisonViewLogic.shouldShowRainEvolution`.
- **`desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopForecastComparisonRainGraphTest.kt`**: Compose Desktop UI test rendering `ForecastComparisonContent` backed by real SQLite data, verifying the `"Rain chance evolution"` card, `"Day"`/`"Night"` legend items, `rain_evolution_graph` tag visibility in Evolution mode, hiding in Error mode, and hiding when snapshots have no rain probabilities.

### Existing Tests Updated
- **`shared/src/test/kotlin/com/weatherwidget/shared/graph/ForecastEvolutionCutoffTest.kt`**: add cases covering `dayRainChance` cutoff at `20:00`, `nightRainChance` cutoff at next-day `08:00`, preservation of points with rain data after the `16:00` high temp cutoff, and `lastConfirmedAt` trailing points carrying rain chances.
- **`app/src/test/java/com/weatherwidget/widget/ForecastEvolutionRendererTest.kt`**: add tests for `renderRainChanceGraph` (multi-point Day+Night curve, Day-only curve, single-point centered marker, empty input).
- **`app/src/test/java/com/weatherwidget/widget/ForecastEvolutionLocalizationRoboTest.kt`**: assert German resource resolution for `forecast_evolution_rain_title`, `forecast_evolution_rain_day`, and `forecast_evolution_rain_night`.

### Runtime Verification
- Run full cross-platform gate + deploy: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify visually in both the desktop Forecast Comparison window (Silurian → tomorrow Fri 2026-12-04) and Android emulator `ForecastComparisonActivity` via screenshot.
