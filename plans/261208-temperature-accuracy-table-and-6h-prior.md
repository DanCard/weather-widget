# Temperature Accuracy Table and 6-Hour-Prior Cutoff

## User Prompts

1. `"Forecast Comparison" : Accuracy temperature : Format that into a table.  
For forecast temperature accuracy use data from 6 hours prior.  Add a legend to indicate that.
I think currently it is 24 hours prior.
So if the high temp typically happens at 3 pm, than 6 hours prior would be 9 am or earlier.`

## Evidence & Current Behavior

1. **Snapshot selection (`shared/.../shared/stats/AccuracyBreakdown.kt:90-96`):**
   - Currently selects a single forecast row per target day where `dateOfPrediction == targetDate.minusDays(1)` (newest `fetchedAt` on calendar day D−1, roughly 24h prior) and reads both `highTemp` and `lowTemp` from that single row.
   - Both Android (`AccuracyCalculator` -> `ForecastComparisonActivity`, `StatisticsActivity`, `RoomDaySourceComparisonHost.accuracyBias`) and desktop (`DesktopAccuracyCalculator` -> `ForecastComparisonWindow`, `StatisticsWindow`, `DesktopDaySourceComparisonHost`) call `AccuracyBreakdown.compute`.
2. **Real desktop DB check (`~/.local/share/weather-widget/weather.db`, 2026-11-08..2026-12-07):**
   - Over the last 30 days, all 7 configured sources have 28–29 scored days under both the current D−1 rule and a 6-hour-prior cutoff rule (high by 09:00 local on day D, low by 00:00 local on day D).
   - For high forecasts, 27–29 of those days pick a same-day morning fetch (`≤ 09:00`) rather than yesterday's fetch, with max age before cutoff of 9.9–13.1h (well within 48h).
   - Using fixed typical extreme times (3:00 PM high -> 9:00 AM cutoff; 6:00 AM low -> 12:00 AM cutoff) also avoids cold-front anomalies observed in the DB (e.g., `2026-12-04`, `2026-12-01`, `2026-11-25`, `2026-11-22` had `computedLowAt` at `23:10`–`23:50`, where `computedLowAt - 6h` would pick a late-afternoon same-day hindcast).
3. **Current Forecast Comparison Temperature Accuracy UI:**
   - Android (`ForecastComparisonActivity.kt:806-839`, `activity_forecast_comparison.xml:539-597`) and desktop (`ForecastComparisonWindow.kt:514-522, 974-992`) both render a plain-text, 3-line-per-source paragraph block (`Source\nHigh ±X° (bias)  Low ±Y° (bias)\n% within 3.0°: Z%  ·  N days`) with no table alignment and no lead-time legend.

## Proposed Design

### 1. Shared 6-Hour-Prior Selection Rule (`AccuracyBreakdown.kt` in `:shared`)

- Define explicit local-wall-clock cutoff constants in `AccuracyBreakdown`:
  - `LEAD_TIME_HOURS = 6L`
  - `TYPICAL_HIGH_TIME = LocalTime.of(15, 0)` (3:00 PM) -> `HIGH_CUTOFF = LocalTime.of(9, 0)` (9:00 AM on target day D)
  - `TYPICAL_LOW_TIME = SameDayExtremeCutoff.LOW_CUTOFF` (6:00 AM) -> `LOW_CUTOFF = LocalTime.of(0, 0)` (12:00 AM / midnight at start of target day D)
  - `MAX_PICK_AGE_HOURS = PriorDayForecast.MAX_PICK_AGE_HOURS` (48h) so multi-day-stale forecasts from an offline period do not masquerade as 6-hour-prior forecasts.
- Extend `AccuracyBreakdown.ForecastRow` with default-valued `lastConfirmedAt: Long = fetchedAt` and `isClimateNormal: Boolean = false`. Pass `lastConfirmedAt` and `isClimateNormal` from both `AccuracyCalculator` (Room) and `DesktopAccuracyCalculator` (adding `lastConfirmedAt` to `DesktopWeatherDao.getForecastsInRangeBySource`).
- Add `zone: ZoneId = ZoneId.systemDefault()` parameter to `AccuracyBreakdown.compute` (for deterministic DST-safe tests).
- Pick high and low **independently** per target day D:
  - Filter out `isClimateNormal == true` and degenerate rows (`highTemp != null && lowTemp != null && highTemp == lowTemp`).
  - **High:** newest row (`maxByOrNull { it.fetchedAt }`) with `highTemp != null`, `fetchedAt <= highCutoffMs`, and `highCutoffMs - minOf(lastConfirmedAt, highCutoffMs) <= 48h`.
  - **Low:** newest row (`maxByOrNull { it.fetchedAt }`) with `lowTemp != null`, `fetchedAt <= lowCutoffMs`, and `lowCutoffMs - minOf(lastConfirmedAt, lowCutoffMs) <= 48h`.
  - If either high or low has no qualifying row for day D, skip day D (same as before).
- Because both `AccuracyCalculator` and `DesktopAccuracyCalculator` delegate to `AccuracyBreakdown.compute`, the Forecast Comparison temperature table, the "All sources" `Bias` column, and Detailed Statistics (`StatisticsActivity` / `StatisticsWindow`) all stay consistent on the same 6-hour-prior rule. Update `StatisticsWindow.kt` empty-state wording accordingly.

### 2. Shared Temperature Accuracy Table Model & Layout (`TemperatureAccuracyTable.kt` in `:shared`)

Follow the same `:shared`-first pattern as `DaySourceComparison`:

- **Columns (7 columns, with `"High"` and `"Low"` group headers over their `±Err` + `Bias` pairs):**
  ```
            High            Low
  Source   ±Err   Bias     ±Err   Bias    ≤3°   Days
  Google   1.2°  −0.8°     1.6°  +0.9°    79%     29
  NWS      1.8°  +0.4°     1.7°  −0.3°    75%     28
  ...
  ```
  - `Source`: `source.shortDisplayName`, left-aligned; viewed source row bolded (matching "All sources").
  - `High ±Err` / `Low ±Err`: average absolute error in display units (`TempUtils.displayDelta`, `"%.1f°"`).
  - `High Bias` / `Low Bias`: signed average `forecast − actual` (`DaySourceComparison.formatBias(-biasF, useCelsius)` -> `"+0.4°"`, `"−0.8°"`, `"0.0°"`), matching the `"All sources"` `Bias` column on the same screen (`+` = ran warm, `−` = ran cool).
  - `≤3°` (or `≤1.7°` in °C): `percentWithin3Degrees` (`"%.0f%%"`).
  - `Days`: `totalForecasts`.
  - Rows with no data yet display `—` in the numeric columns; if *no* enabled source has any data, both platforms show the existing empty-history message.
  - Row order: user's visible sources order (consistent with desktop and the rest of the app).
- **Content-sized column layout (`TemperatureAccuracyTable.layout`):**
  - Pure JVM layout function taking `tableWidth`, `minGap`, headers, cells, and a platform `measure(text, bold)` callback (identical pattern to `DaySourceComparison.layout`), plus `highGroupBounds()` and `lowGroupBounds()` for the `"High"` and `"Low"` group labels with hairlines.
- **Legend (both platforms, right below the table):**
  - **6h prior** forecasts from at least 6 h before typical extremes (high by 9am, low by 12am) — times formatted via `DailyRainLabels.formatPeakHour` to respect 12h/24h clock settings.
  - **±Err** average absolute error, last 30 days
  - **Bias** average forecast minus actual (`+` = ran warm, `−` = ran cool)
  - **≤3°** (or **≤1.7°** in °C) % of days with both high and low within ±3° (±1.7° in °C)

### 3. Platform UI Integration (Thin Shells)

- **Android (`ForecastComparisonActivity.kt`, `activity_forecast_comparison.xml`, `strings.xml` + locale parity):**
  - Inside `accuracy_card`, replace the temperature paragraph in `accuracy_summary_text` with:
    - `accuracy_temp_heading` ("Temperature")
    - `accuracy_temp_group_row` (`FrameLayout` for `"High"` and `"Low"` group labels)
    - `accuracy_temp_table` (`LinearLayout`, populated via `TemperatureAccuracyTable.layout` using `comparisonTextMeasurer()`)
    - `accuracy_temp_legend` (`TextView`, bold labels + localized explanations)
  - Keep loading / error / empty states clean, and render the Rain amount section below the temperature legend.
  - Add localized string resources to `values/strings.xml` and all locale `values-*/strings.xml` files so `LocaleResourceParityTest` passes.
- **Desktop (`ForecastComparisonWindow.kt`, new thin composable `TemperatureAccuracyTable.kt` or inside `ForecastComparisonWindow.kt`):**
  - Replace the plain `Text(d.accuracySummary)` under `"Accuracy (last 30 days)"` -> `"Temperature"` with a `DataCard` containing the Compose table laid out via shared `TemperatureAccuracyTable.layout` + `BoxWithConstraints` + `rememberTextMeasurer()`, with `"High"` / `"Low"` group labels and the legend below it.
  - Keep `"Rain amount"` immediately below.

### 4. Living Documentation

- Update `arch/daily-history-extremes.md` (Accuracy baselines / Temperature accuracy section) to document the 6-hour-prior cutoff rule (`09:00` high / `00:00` low, 48h max age, independent per-side selection) and the shared `TemperatureAccuracyTable`.

## Verification Plan

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/stats/AccuracyBreakdownTest.kt`:
  - Picks same-day morning high (`≤ 09:00` local) and ignores post-09:00 same-day high fetches.
  - Picks pre-midnight low (`≤ 00:00` local on day D) and ignores post-midnight same-day low fetches.
  - Picks high and low independently from different fetches (e.g. D−1 23:00 for low, D 08:30 for high).
  - Ignores climate-normal rows, degenerate `high == low` rows, and rows whose `lastConfirmedAt` is older than 48h before the cutoff; accepts a stable row first fetched >48h earlier if re-confirmed within 48h of the cutoff.
  - DST spring-forward / fall-back day still anchors at local 09:00 and 00:00.
- `shared/src/test/kotlin/com/weatherwidget/shared/stats/TemperatureAccuracyTableTest.kt`:
  - Cell formatting in °F and °C (including bias sign flip `forecast − actual`, `0.0°`, and `—` for no-data sources).
  - Column width layout (`layout`), `highGroupBounds()`, `lowGroupBounds()`, and narrow-width proportional shrinking.
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopTemperatureAccuracyTableTest.kt`:
  - Compose UI test verifying table rows, group headers, viewed-source bolding, and 6h-prior legend render in `ForecastComparisonContent`.

### New Integration Tests
- Real SQLite DAO integration tests in both `app/src/test/java/com/weatherwidget/stats/AccuracyCalculatorIntegrationTest.kt` (Room) and `shared/src/test/kotlin/com/weatherwidget/data/local/desktop/DesktopAccuracyTest.kt` (desktop SQLite):
  - Same-day 08:30 high + D−1 22:00 low vs post-09:00 hindcast high and post-00:00 same-day low, verifying end-to-end persistence of `lastConfirmedAt` and identical results across both platforms.

### Existing Tests Updated
- `app/src/test/java/com/weatherwidget/stats/AccuracyCalculatorIntegrationTest.kt` (existing helper defaults `fetchedAt = System.currentTimeMillis()`, which is *after* yesterday's cutoffs; update helper to stamp `fetchedAt` on `forecastDate` so existing cases test pre-cutoff snapshots cleanly).
- `shared/src/test/kotlin/com/weatherwidget/data/local/desktop/DesktopAccuracyTest.kt` (same: stamp `fetchedAt` on `forecastMade` and update the `ignores days missing a matching 1-day-ahead forecast` test to test post-cutoff same-day fetches).
- `app/src/test/java/com/weatherwidget/util/LocaleResourceParityTest.kt` (verified passing with all new strings).

### Runtime & Gate Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Visually verify Forecast Comparison on both the Android emulator (screenshot/inspection) and the live desktop app.
