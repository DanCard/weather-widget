# Upcoming Rainfall Day / Night / All Selector (Persisted)

## User Prompts

1. `For table : "Upcoming rainfall" have a selector for day, night and all.  Remember setting.  That way if I care about day and not night, I can see which day is going to have the most rain.`

## Motivation & Live Data Preview

On the live desktop database (`~/.local/share/weather-widget/weather.db`, Mountain View `37.417, -122.089`, `2026-12-28 04:26 PST`), splitting Upcoming rainfall into the app's unified windows shows why a **Day / Night / All** toggle is immediately useful:

- **Day (`8am–8pm`):** `★ Tue Dec 29` (`.50in`, `.36–.64in`) & `Mon Dec 28` (`.48in`, `.37–.70in`) are the wettest days; `Wed Dec 30` daytime is only `.29in`.
- **Night (`prev 8pm–8am`):** `★ Wed Dec 30` (`1.1in`, `.98–1.3in`) is the wettest night by far.
- **All (`prev 8pm–8pm`):** `★ Wed Dec 30` (`1.4in`, `1.3–1.6in`) is the wettest 24-hour period.

## Proposed Design (Maximizing `:shared`)

### 1. Shared Period Enum, Single-Load Multi-Period Summary & Persistence Codec (`:shared`)

- **`shared/src/main/kotlin/com/weatherwidget/shared/graph/UpcomingRainfall.kt`**
  - Add `enum class Period(val storedValue: String)` with entries **`DAY`**, **`NIGHT`**, **`ALL`** (in display order matching the selector):
    - `Period.DEFAULT = ALL`
    - `encode(): String = storedValue`, `decode(text: String?): Period` (case-insensitive, unknown/null -> `ALL`)
    - `logPeriodChange(period: Period)` — sparse `Log.d` (`UPCOMING_RAINFALL_PERIOD period=...`), mirroring `DaySourceComparison.logSortTap`.
  - Add `data class SummaryByPeriod(val all: List<DaySummary>, val day: List<DaySummary>, val night: List<DaySummary>)`:
    - `fun forPeriod(period: Period): List<DaySummary>`
    - `val isEmpty: Boolean get() = all.isEmpty() && day.isEmpty() && night.isEmpty()`
    - `companion object { val EMPTY = SummaryByPeriod(emptyList(), emptyList(), emptyList()) }`
  - Add `loadAll(...) : SummaryByPeriod` and `summarizeAll(...) : SummaryByPeriod` (and keep `load(...)` / `summarize(..., period: Period = Period.ALL)` delegating cleanly so existing callers/tests stay clean):
    - **Single SQLite read** loads all three periods at once so clicking `Day` / `Night` / `All` is instant with zero DB queries.
    - Per-period resolution for `(source, date)`:
      - `ALL`: stitched hourly over `[(date − 1) 8pm, date 8pm)` when covered, falling back to newest non-climate daily `forecasts.precipAmountMm` beyond hourly reach.
      - `DAY`: stitched hourly over `[date 8am, date 8pm)` (`DailyRainLabels.dayWindowMs`) when covered — **no fallback to 24-hour daily `precipAmountMm`** (a 24h daily row would mix night rain into a daytime-only view; the `Src` column naturally shows hourly-covering sources like `5/7`).
      - `NIGHT`: stitched hourly over `[(date − 1) 8pm, date 8am)` (`DailyRainLabels.nightWindowMs`) when covered — **no fallback to 24-hour daily `precipAmountMm`**.
    - Each period independently ranks its own wettest day(s) (`★` by median, ties within `MEASURABLE_MM` = 0.01 in) and scales its horizontal bars to its own peak.
- **`shared/src/main/kotlin/com/weatherwidget/shared/graph/UpcomingRainfallTable.kt`**
  - Add shared `SELECTOR_OPTIONS: List<UpcomingRainfall.Period> = listOf(Period.DAY, Period.NIGHT, Period.ALL)` and shared visual/styling constants (`SELECTOR_SELECTED_BG_ARGB`, `SELECTOR_UNSELECTED_BG_ARGB`, etc.) so Android and desktop stay visually consistent.

### 2. Persistence (Mirrors `sourceCompareSort` on Both Platforms)

- **Android (`:app`):**
  - `DisplayPreferences`: add `KEY_UPCOMING_RAINFALL_PERIOD = "upcoming_rainfall_period"`, `upcomingRainfallPeriod(): String?`, `setUpcomingRainfallPeriod(value: String)`.
  - `WidgetStateManager`: expose `upcomingRainfallPeriod()` / `setUpcomingRainfallPeriod(value)` delegating to `displayPreferences`.
- **Desktop (`:desktop`):**
  - `DesktopConfig`: add `val upcomingRainfallPeriod: String? = null` right next to `sourceCompareSort` (window-owned, saved via `DataWindowSaves.window` / `ConfigSaveSource.COMPARISON_WINDOW` and preserved across `withSettingsFrom` / `mergeNonSettingsSave`).

### 3. UI & Empty-Filter Handling (Both Platforms)

- **Card visibility & empty-period state:**
  - Hide the entire `"Upcoming rainfall"` card only when **`summary.isEmpty`** (dry week across all three periods).
  - When the week has rain overall (`!summary.isEmpty`) but the currently selected period (e.g. `Day`) has no measurable rain, **keep the card and selector visible** and show a concise 1-line note inside the card (`"No measurable daytime rain forecast (8am–8pm)"` / `"No measurable nighttime rain forecast (prev 8pm–8am)"`) so the user is never trapped on a hidden filter.
- **Header row with segmented selector:**
  - Left: `"Upcoming rainfall"` title.
  - Right: compact 3-button segmented toggle **`Day` | `Night` | `All`** (matching the existing `Set API order` / `ObsStyle.sourceButtonFill` + `ObsStyle.accent` styling on desktop and `ForecastComparisonActivity`'s pill/button styling on Android).
  - Selecting a period immediately switches the displayed table rows, updates the legend, logs `UPCOMING_RAINFALL_PERIOD`, and persists the preference.
- **Period-specific legend wording (both platforms + all 20 Android locales):**
  - `ALL`: `★ wettest day by median (prev 8pm–8pm) · bar shows median and min–max across sources · click/tap a day to inspect`
  - `DAY`: `★ wettest day by median (8am–8pm) · bar shows median and min–max across sources · click/tap a day to inspect`
  - `NIGHT`: `★ wettest night by median (prev 8pm–8am) · bar shows median and min–max across sources · click/tap a day to inspect`

### 4. Living Documentation

- Update `arch/ARCHITECTURE.md` (`UpcomingRainfall` section) to document the `Day` / `Night` / `All` selector, no-24h-daily-fallback rule for `Day`/`Night`, empty-period note behavior, and persisted preference keys (`upcoming_rainfall_period` / `DesktopConfig.upcomingRainfallPeriod`).

## Verification & Testing Plan

### New Integration Tests
1. **`UpcomingRainfallHostContract` (`:shared` testFixtures, exercised by `RoomUpcomingRainfallHostContractTest` + `DesktopUpcomingRainfallHostContractTest`):**
   - Test `UpcomingRainfall.loadAll` on a storm week with distinct daytime vs nighttime peaks (plus a day-5 source with only daily `precipAmountMm` and no hourly): verify `DAY` picks the daytime-wettest day (excluding the daily-only source), `NIGHT` picks the nighttime-wettest night (excluding the daily-only source), and `ALL` combines both (including the daily-only fallback) identically on Room and desktop SQLite.
2. **`ForecastComparisonUpcomingRainfallRoboTest` (`:app`, Robolectric + real Room):**
   - Seed distinct daytime vs nighttime storms, verify tapping `Day` / `Night` / `All` updates the starred wettest row, legend, and persisted `WidgetStateManager.upcomingRainfallPeriod()`, re-opening `ForecastComparisonActivity` restores the remembered period, and selecting a dry period on an otherwise rainy week keeps the selector visible with the empty-period message.

### New Unit / UI Tests
1. **`UpcomingRainfallTest` (`:shared`):**
   - Test `Period.encode`/`decode` (valid, case-insensitive, null/unknown -> `ALL`), `summarizeAll` independent wettest-star & bar scaling across `DAY` / `NIGHT` / `ALL`, no daily fallback for `DAY`/`NIGHT`, and `SummaryByPeriod.isEmpty` when only one period is wet.
2. **`DesktopUpcomingRainfallCardTest` (`:desktop`, Compose UI test):**
   - Verify `Day` / `Night` / `All` selector renders, clicking a period invokes `onPeriodChange(period)`, legend updates per period, and empty-period message renders without hiding the selector when the week has rain in another period.
3. **`DesktopForecastComparisonSourcesTest` / `DesktopConfigSavePolicyTest` (`:desktop`):**
   - Verify `ForecastComparisonContent` restores `config.upcomingRainfallPeriod`, saves changes via `DataWindowSaves.window`, and `resolveDesktopConfigSave` preserves `upcomingRainfallPeriod` across Settings/window merges.

### Existing Tests Updated
- Update `UpcomingRainfallCard` and `ForecastComparisonUpcomingRainfallRoboTest` call sites/assertions for the new `SummaryByPeriod` / `period` parameter.

### Runtime & End-of-Task Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live on desktop and Android emulator: switching `Day` / `Night` / `All` shifts the wettest star between `Tue 29` (`Day`) and `Wed 30` (`Night` / `All`), updates the legend, and remembers the selected period across reopen.
