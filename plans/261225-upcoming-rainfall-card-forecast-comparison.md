# Upcoming Rainfall Multi-Day Card in Forecast Comparison

Status: **implemented** (2026-12-25)

## User Prompts

1. `I'd like to know which day the most amount of rainfall is going to occur in the forecast.  Do you think forecast comparison is the correct place to surface that info?`
2. `Yes`
3. `I was thinking to put it at the bottom`

## Motivation & Data Verification

Forecast Comparison's top half is scoped to one selected day (`← Fri Dec 25 →`), making it tedious to answer *"which upcoming day gets the heaviest rain?"* across a multi-day storm week. Live desktop database state (`37.417, -122.089`, `2026-12-25 08:04 PST`) illustrates why both a **multi-day** and **multi-source** view is needed:

- **Sat Dec 26:** `0.61–1.35 in` across 7 sources (calendar-day median `0.85 in`)
- **Sun Dec 27:** `0.00 in` across all 7 sources (dry — omitted)
- **Mon Dec 28:** `0.32–1.32 in` across 6 sources (median `0.93 in`)
- **Tue Dec 29:** `0.25–1.53 in` across 6 sources (hourly-aligned median `0.96 in`)
- **Wed Dec 30:** **`1.03–2.14 in`** across 5 sources (median **`1.21 in`** — wettest day by consensus)
- **Thu Dec 31:** `0.06–1.53 in` across 4 sources (median `0.58 in`)
- **Sun Jan 3:** `0.00, 0.00, 1.19 in` across 3 sources (median `0.00 in`, range `0–1.19 in` — shows single-source disagreement rather than false consensus)

Checking `forecasts.precipAmountMm` vs. calendar-day `hourly_forecasts.precipAmountMm` sums also revealed two important data behaviors that the shared runner must handle:
1. **Today & shifted-window providers (`06:00→06:00` Tomorrow.io, `07:00→07:00` Google Weather):** On today (`2026-12-25`), OWM/Tomorrow.io/Google daily `precipAmountMm` drop elapsed morning rain (`0.00–0.03 in` vs. `0.25–0.36 in` in stitched hourly). On future days (`Dec 29–31`), Google's `07:00→07:00` `dayMm + nightMm` shifts overnight `00:00–06:59` rain onto the preceding day (`1.95 / 1.25 / 0.99 in` daily vs. `1.03 / 1.51 / 1.53 in` calendar-day hourly).
2. **Dry forecasts (`0.00 in`) must stay in each day's denominator:** Dropping `0.00 in` sources would make Sun Jan 3 (`Google 1.19"`, `Open-Meteo 0"`, `Silurian 0"`) look like a 1-source `1.19"` consensus instead of a 3-source `0"` median with `0–1.19"` range.

## Proposed Design (Maximizing `:shared`)

All data resolution, aggregation, ranking, formatting, bar ratios, and content-sized column layout live in `:shared`. Android (`:app`) and desktop (`:desktop`) stay thin host + view shells.

### 1. Shared Data Runner & Host (`shared/.../shared/graph/UpcomingRainfall.kt`)

- **Scope:** `today` through `today + HORIZON_DAYS` (`HORIZON_DAYS = 10`, covering up to 11 calendar days) for the user's enabled/effective display sources (`WeatherSource` list excluding `GENERIC_GAP` and climate-normal rows).
- **`Host` interface** (small, uniform across platforms):
  - `suspend fun dailyForecasts(lat: Double, lon: Double, sources: List<WeatherSource>, fromDate: LocalDate, toDate: LocalDate): List<StoredDaily>` (latest non-climate daily row per `(source, date)` at the matching `LocationMatch` site, returning `source`, `date`, `precipAmountMm`, `lastConfirmedAt`, `lat`, `lon`).
  - `suspend fun stitchedHourly(lat: Double, lon: Double, sources: List<WeatherSource>, startMs: Long, endMs: Long): List<HourlyForecast>` (stitched hourly rows across the horizon using the existing site-matched stitched read, `historicalLeadMs = 0L` for today so elapsed morning forecast hours are included).
- **Per-(day, source) total resolution (pure `:shared` rule):**
  1. If stitched hourly rows for `(source, date)` with non-null `precipAmountMm` cover the full local calendar day `00:00–24:00` (`DailyHourlySummaries.windowCovered`), sum `precipAmountMm` over `[00:00, 24:00)`. (Handles today's elapsed morning rain and aligns Tomorrow.io/Google shifted daily intervals to local midnight-to-midnight.)
  2. Otherwise (days beyond hourly reach, e.g. Tomorrow.io day 4+ or Google day 8+), use the latest non-climate daily row's `precipAmountMm` (when non-null and finite).
  3. If a source has neither full-day hourly coverage nor a daily row for `date` (beyond its forecast horizon), it does **not** count toward `date`'s denominator.
- **Per-day aggregation (`DaySummary`):**
  - `date: LocalDate`
  - `medianMm: Float` — median across all covering sources (including `0f` dry forecasts)
  - `minMm: Float`, `maxMm: Float` — min and max across covering sources
  - `coveringSources: Int`, `totalEnabledSources: Int`
  - `wetSources: Int` — count of covering sources forecasting `>= MEASURABLE_MM` (`0.254f`, i.e. `0.01 in`)
  - `isWettest: Boolean` — true for day(s) with the highest `medianMm` (falling back to highest `maxMm` if every day's median is `< MEASURABLE_MM`); ties within `MEASURABLE_MM` (`0.01 in`) share `★`.
  - `barFraction: Float` — `(medianMm / peakBarMm).coerceIn(0f, 1f)` (or `maxMm / peakBarMm` for the range track), where `peakBarMm = maxOf(rows.maxOf { it.maxMm }, MEASURABLE_MM)` so bars share one consistent horizontal scale across the card.
- **Visibility / filtering:**
  - Include only days with `maxMm >= MEASURABLE_MM` (`0.254 mm` / `0.01 in`).
  - When no upcoming day has measurable rain, return an empty list and **hide the card completely** (zero scroll overhead on dry weeks).

### 2. Shared Table & Formatting Model (`shared/.../shared/graph/UpcomingRainfallTable.kt`)

Mirrors `RainAccuracyTable` and `TemperatureAccuracyTable`:
- **Columns:** `DAY`, `MEDIAN`, `RANGE`, `BAR`, `SOURCES` (compact 5-column layout; `BAR` renders a clean horizontal median fill inside a subtle `min..max` track using shared color constants in `UpcomingRainfallStyle`).
  - `DAY`: `"★ Wed 30"` (wettest day) / `"Today"` / `"Sat 26"` — formatted with shared `LocalDate` formatting.
  - `MEDIAN`: formatted via `DailyRainLabels.formatPrecipAmount(medianMm)` (respects US/GB inches vs. metric mm, e.g. `1.2in`, `.85in`, `0`).
  - `RANGE`: `min–max` when `coveringSources > 1` and `min != max` (e.g. `1.0–2.1in`, `0–1.2in`), or `—` / single value when only 1 source covers or all agree.
  - `SOURCES`: `"5/7"` (or `"5"` when `coveringSources == totalEnabledSources`).
- **Selected-day highlight:** highlights the row matching Forecast Comparison's currently viewed `targetDate` (same accent/bold treatment as viewed source in `DaySourceComparisonTable` / `RainAccuracyTableView`).
- **Interaction:** tapping/clicking any row calls the existing day-navigation handler (`navigateToDay(row.date)` on Android; `targetDate = row.date` on desktop), immediately updating `"All sources"` and the evolution graphs to that date.
- **Legend:** short 1-line note explaining `★` = wettest day by median, bar = median + min–max range across covering sources, and tap-to-inspect.

### 3. Placement & Platform Thin Shells

- **Placement:** at the **bottom** of Forecast Comparison (right after `"Accuracy (last 30 days)"`, above Android's tiny freshness footer / at the bottom of desktop's scroll column). Tapping/clicking a day row jumps Forecast Comparison to that date **and scrolls back to the top** so `"All sources for <day>"` is immediately in view. Hides completely on dry weeks.
- **Android (`:app`):**
  - Add `RoomUpcomingRainfallHost` implementing `UpcomingRainfall.Host` (reusing `ForecastDao` + `HourlyForecastDao` site-matched queries).
  - Add `upcoming_rainfall_card` container in `activity_forecast_comparison.xml` and a thin renderer in `ForecastComparisonActivity.kt` (loaded once per site/data-version/visible-sources change — does **not** need to requery SQLite when stepping days, only re-highlights the selected row!).
  - Add localized strings in `values/strings.xml` and all `values-*/strings.xml`.
- **Desktop (`:desktop`):**
  - Add `DesktopUpcomingRainfallHost` implementing `UpcomingRainfall.Host` (reusing `DesktopWeatherDao`).
  - Add `UpcomingRainfallCard.kt` composable using `UpcomingRainfallTable` and wire it into `ForecastComparisonWindow.kt` (cached across day switches, re-highlighting `targetDate` and calling `targetDate = row.date` on click).

### 4. Living Documentation

- Update `arch/ARCHITECTURE.md` (Forecast Comparison section) to document the shared `UpcomingRainfall` / `UpcomingRainfallTable` card, its calendar-day hourly-first total rule, dry-week auto-hide, and tap-to-jump navigation.

## Verification & Testing Plan

### New Integration Tests
1. **`UpcomingRainfallHostContract` (`:shared` testFixtures) + `RoomUpcomingRainfallHostIntegrationTest` (`:app`, Robolectric + real Room) + `DesktopUpcomingRainfallHostIntegrationTest` (`:desktop`, real SQLite):**
   - Seeds multi-day forecasts + stitched hourly across multiple sources (including shifted Google `07:00→07:00` daily vs. calendar-day hourly, today elapsed morning rain, a dry day `0.00 in`, a far-out 1-wet/2-dry day, a climate-normal row, and a stale/other-site row).
   - Verifies both Android and desktop return identical `DaySummary` rows: dry day omitted, Google/today use full-day hourly sum, far-out day keeps dry sources in the median (`0 in`, `0–1.19 in`, `3` sources), climate normals excluded, and the consensus wettest day gets `isWettest = true`.
2. **`ForecastComparisonUpcomingRainfallRoboTest` (`:app`, Robolectric):**
   - Launches `ForecastComparisonActivity` with seeded Room data, verifies the Upcoming Rainfall card is visible when rainy (with `★` on the wettest day), tapping a day row navigates `ForecastComparisonActivity` to that day and updates `"All sources"`, and the card is `View.GONE` when all upcoming days are dry.

### New Unit / UI Tests
1. **`UpcomingRainfallTest` (`:shared`):**
   - Pure unit tests for median (even/odd source counts), tie-breaking within `0.01 in`, all-dry empty result, all-zero-median fallback to max, partial-horizon days falling back from hourly to daily `precipAmountMm`, and horizon cutoff.
2. **`UpcomingRainfallTableTest` (`:shared`):**
   - Formatting (`in` vs. `mm` locales), `★` prefix, range collapse when min == max or single source, `barFraction` scaling, and content-sized column width layout.
3. **`DesktopUpcomingRainfallCardTest` (`:desktop`, Compose UI test):**
   - Verifies rendering of wettest-day `★`, selected-day highlight, hidden state when empty, and row click invoking `onDayClick(date)`.

### Existing Tests Updated
- Update any existing `ForecastComparisonActivity` / `ForecastComparisonWindow` localization or view-tree tests if they enumerate cards or string keys across locales.

### Runtime & End-of-Task Verification
- Run full cross-platform gate + deploy: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live on both desktop (`ForecastComparisonWindow`) and Android emulator (`ForecastComparisonActivity`) with real multi-source forecast data: confirm the Upcoming Rainfall card renders cleanly at phone, foldable, and desktop widths, highlights `Wed 30` (or current wettest day), and tapping a row switches the viewed day cleanly.
