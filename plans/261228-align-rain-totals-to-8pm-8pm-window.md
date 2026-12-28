# Align Forecast Comparison Rainfall Totals to the 8pm–8am + 8am–8pm Window

## User Prompts

1. `Desktop: "Forecast comparison" : Tuesday Dec 29: Fainfall total amounts don't seem to match between "upcoming rainfall" and "All sources" table.`
2. `Align all to 8pm to 8am window and 8am to 8pm window.`

## Verified Evidence & Root Cause

Live desktop database (`~/.local/share/weather-widget/weather.db`, Mountain View `37.417, -122.089`, `2026-12-28 04:10 PST`):

- **"All sources for `<day>`"** (`DaySourceComparison`) and the daily widget (`DailyColumnBuilder`, `ObservedPrecip.daily`, `RadarRain`) already follow the app's unified 24-hour day/night convention (`plans/261222-night-rain-preceding-evening-window.md`):
  - **Night:** `(date − 1) 8pm → date 8am` (`DailyRainLabels.nightWindowMs`)
  - **Day:** `date 8am → date 8pm` (`DailyRainLabels.dayWindowMs`)
- **Two Forecast Comparison rainfall totals still summed local calendar days (`00:00–24:00`) instead:**
  1. **Upcoming rainfall** (`UpcomingRainfall`): summed `[date 00:00, (date + 1) 00:00)`. On **Tue Dec 29**, `0.45–0.94 in` of rain falls between `Tue 8pm` and midnight, so Upcoming rainfall showed **1.4in median (1.1–1.4in)** while `"All sources for Tue Dec 29"` showed Night `0.00–0.21 in` (`Mon 8pm–Tue 8am`) + Day `0.36–0.64 in` (`Tue 8am–8pm`) = **`0.42–0.73 in`**, and **Wed Dec 30** showed the inverse (`Upcoming rainfall` `.89 in` vs `All sources` Night alone `.98–1.30 in` + Day `.07–.56 in` = **`1.27–1.56 in`**).
  2. **Rain amount 30-day accuracy** (`RainAccuracyRunner`): summed `[date 00:00, (date + 1) 00:00)` (and bucketed `DailyRainAccuracy.predNightMm`/`actualNightMm` as `00:00–08:00 + 20:00–24:00` of the same calendar day), so its viewed-day actual/forecast line (`Dec 27: actual …`) also misaligned with `"All sources for <past day>"`.
- **Minor stitching split on `today`:** `HourlyForecastStitcher.stitch` switched `rainLeadMs` from `0L` to `historicalLeadMs` (`5 h`) at `today 00:00`, splitting today's preceding night (`(today − 1) 8pm → today 8am`) across midnight (while `DailyHistoryRun` and `UpcomingRainfall` already passed `historicalLeadMs = 0L`).
- **Frozen `daily_history.forecastPrecipAmountMm` (`DailyRainLabels.dayTotalForecastAmountMm`):** still summed `[date 00:00, (date + 1) 00:00)` instead of `[(date − 1) 20:00, date 20:00)`.

Under the aligned `(date − 1) 8pm → date 8pm` (`8pm–8am` + `8am–8pm`) window on the live DB:
- **Mon Dec 28:** median `.48in` (`.37–.70in`) — matches `All sources` Night + Day
- **Tue Dec 29:** median `.64in` (`.42–.72in`) — matches `All sources` Night + Day
- **★ Wed Dec 30:** median `1.4in` (`1.3–1.6in`) — matches `All sources` Night + Day

## Proposed Changes

All logic changes live in `:shared`; `:desktop` and `:app` only update legend copy (plus Android localized strings).

### 1. Align `UpcomingRainfall` to `(date − 1) 8pm → date 8pm` (`:shared`, `:desktop`, `:app`)

- **`shared/src/main/kotlin/com/weatherwidget/shared/graph/UpcomingRainfall.kt`**
  - Define the 24-hour window for `date` from the shared helpers:
    `startMs = DailyRainLabels.nightWindowMs(date, zone).first` (`(date − 1) 20:00`) and
    `endMs = DailyRainLabels.dayWindowMs(date, zone).second` (`date 20:00`).
  - Expand `load()`'s hourly query start from `today 00:00` to `DailyRainLabels.nightWindowMs(today, zone).first` (`(today − 1) 20:00`) and end to `DailyRainLabels.dayWindowMs(endDate, zone).second` (`endDate 20:00`).
  - In `resolveDayTotalMm`, when `hourlyWithPrecip` covers `[startMs, endMs)` (`DailyHourlySummaries.windowCovered`), sum `precipAmountMm` over `startMs until endMs` — guaranteeing exact equality with `DaySourceComparison`'s `nightAmountMm + amountMm`.
  - Keep the existing fallback to the newest non-climate daily `forecasts.precipAmountMm` beyond hourly reach (or when the full 24-hour window is uncovered).
- **Legend wording (both platforms):**
  - `desktop/src/main/kotlin/com/weatherwidget/desktop/UpcomingRainfallCard.kt`: update legend to name `(prev 8pm–8pm)` (`"★ wettest day by median (prev 8pm–8pm) · bar shows median and min–max across sources · click a day to inspect"`).
  - `app/src/main/res/values/strings.xml` and all `values-*/strings.xml`: update `upcoming_rainfall_legend` to include `(prev 8pm–8pm)` (localized per language).

### 2. Align `RainAccuracyRunner` to `(date − 1) 8pm → date 8pm` (`:shared`, `:desktop`, `:app`)

- **`shared/src/main/kotlin/com/weatherwidget/shared/stats/RainAccuracyRunner.kt`**
  - Score each past `date` (`firstDate .. lastDate`, `lastDate = today - 1`) over `[(date − 1) 20:00, date 20:00)` (`nightWindowMs(date).first .. dayWindowMs(date).second`):
    - Expand observation and archived-actuals read window start to `firstDate.minusDays(1) 20:00` and end to `lastDate 20:00`.
    - Slice measured hours for `date` to `!hour.isBefore(nightStart) && hour.isBefore(dayEnd)`.
    - Fetch 1-day-ahead forecast snapshots in two calendar-day-bucketed segments matching `HistorySnapshotRetention` rule 4 (so **no retention or DB migration changes are needed** and all existing 30-day history works immediately):
      1. Evening `[(date − 1) 20:00, date 00:00)` with bucket `[(date − 2) 00:00, (date − 1) 00:00)`.
      2. Morning + day `[date 00:00, date 20:00)` with bucket `[(date − 1) 00:00, date 00:00)`.
    - Merge both hourly maps per source and run `RainScore.compareDay` / `RainScore.pair` as before.
    - In `dailyRow()`, compute `predNightMm`/`actualNightMm` over `[(date − 1) 20:00, date 08:00)` and `predDayMm`/`actualDayMm` over `[date 08:00, date 20:00)` (replacing the old `DayNightHours.isDayHour == false` split).
- **Legend wording (both platforms):**
  - `desktop/src/main/kotlin/com/weatherwidget/desktop/RainAccuracyTableView.kt` and `app/src/main/res/values/strings.xml` (+ localized strings): note `(prev 8pm–8pm)` on the `1d prior` legend line.

### 3. Align `HourlyForecastStitcher` rain lead boundary & `dayTotalForecastAmountMm` (`:shared`)

- **`shared/src/main/kotlin/com/weatherwidget/data/model/HourlyForecastStitcher.kt`**
  - Compute `todayNightStartMs = today.minusDays(1).atTime(DayNightHours.DAY_END_HOUR, 0)` and set `rainLeadMs = if (time < todayNightStartMs) historicalLeadMs else 0L` (keeping `tempLeadMs` unchanged at `todayStartMs`). This eliminates the midnight split inside today's preceding night so `DaySourceComparison`, `UpcomingRainfall`, `DailyColumnBuilder`, and `DailyHistoryRun` pick identical stitched rain rows for `(today − 1) 8pm → today 8am`.
- **`shared/src/main/kotlin/com/weatherwidget/shared/util/DailyRainLabels.kt`**
  - Update `dayTotalForecastAmountMm` (used when freezing `daily_history.forecastPrecipAmountMm`) from `[date 00:00, (date + 1) 00:00)` to `[(date − 1) 20:00, date 20:00)` (`nightWindowMs(date).first .. dayWindowMs(date).second`). (`DailyHistoryRun.snapshotDisplayedRainChance` already queries hourly back to `(yesterday − 1) 20:00`.)

### 4. Living Documentation

- Update `arch/ARCHITECTURE.md` (`UpcomingRainfall` section) and `arch/daily-history-extremes.md` (Rain-amount accuracy section) to document the aligned `(date − 1) 8pm → date 8pm` (`8pm–8am` night + `8am–8pm` day) window.

## Verification & Testing Plan

### New Integration Tests
1. **`UpcomingRainfallHostContract` (`:shared` testFixtures, exercised by `RoomUpcomingRainfallHostContractTest` on `:app` + `DesktopUpcomingRainfallHostContractTest` on `:desktop`):**
   - Add an evening-storm cross-midnight case (`Tue 20:00–23:00` heavy rain + `Tue 08:00–19:00` moderate rain) proving `Tue` excludes `Tue 20:00–23:00`, `Wed` includes `Tue 20:00–23:00` in its `prev 8pm–8pm` total, and `UpcomingRainfall` matches `DaySourceComparison.nightAmountMm + amountMm` identically on both Room and desktop SQLite.
2. **`RainAccuracyHostContract` (`:shared` testFixtures, exercised by `RoomRainAccuracyHostContractTest` on `:app` + `DesktopRainAccuracyHostContractTest` on `:desktop`):**
   - Add a cross-midnight rain case (`(date − 1) 20:00–23:00` with `(date − 2)` 1-day-ahead snapshot + `date 00:00–19:00` with `(date − 1)` snapshot) verifying both platforms score the `(date − 1) 8pm → date 8pm` window identically and exclude `date 20:00–23:00`.

### New Unit / UI Tests
1. **`UpcomingRainfallTest` (`:shared`):**
   - Test that rain in `date 20:00–23:00` rolls into `date + 1` (never `date`), that `(today − 1) 20:00–23:00` is counted in `today`, and that `UpcomingRainfall`'s per-source total equals `DailyRainLabels.nightForecastAmountMm + DailyRainLabels.dayForecastAmountMm`.
2. **`RainAccuracyRunnerTest` (`:shared`):**
   - Test that `RainAccuracyRunner` pairs `[(date − 1) 20:00, date 20:00)` across both calendar-day snapshot buckets, populates `predNightMm`/`actualNightMm` from `(date − 1) 8pm → date 8am` and `predDayMm`/`actualDayMm` from `date 8am → date 8pm`, and excludes `date 20:00–23:00`.
3. **`HourlyForecastStitcherTest` (`:shared`):**
   - Test that on `today`, `(today − 1) 21:00` keeps pre-hour (`0L` lead) rain while still using `5 h` lead for temperature/condition.
4. **`DesktopUpcomingRainfallCardTest` (`:desktop`) & `ForecastComparisonUpcomingRainfallRoboTest` (`:app`):**
   - Assert the updated legend text mentioning `prev 8pm–8pm`.

### Existing Tests Updated
- `UpcomingRainfallTest.kt`, `UpcomingRainfallHostContract.kt`, `ForecastComparisonUpcomingRainfallRoboTest.kt`: seed `(today − 1) 20:00–23:00` / align fixture windows to `prev 8pm–8pm` where tests previously seeded `00:00–23:00`.
- `RainAccuracyRunnerTest.kt`, `RainAccuracyHostContract.kt`, `HistorySnapshotPrunerTest.kt`: align hourly fixture spans to `(date − 1) 20:00 .. date 20:00` and verify `HistorySnapshotRetention` rule 4 still retains every row `RainAccuracyRunner` reads.
- `DailyHistoryRunTest.kt` (if `dayTotalForecastAmountMm` test seeds `00:00–23:00` without `(today − 1) 20:00–23:00`).

### Runtime & End-of-Task Gate
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live on desktop (`ForecastComparisonWindow`) and Android emulator (`ForecastComparisonActivity`) that `Upcoming rainfall` for Tue Dec 29 (`.64in`, `.42–.72in`) and ★ Wed Dec 30 (`1.4in`, `1.3–1.6in`) reconcile directly with `All sources`'s Night Total + Day Total.
