# Plan: Reassign Night Rain Window (8pm–8am) to the Ending Day

## User Prompts

1. `Desktop: Night Rain chance for owm looks wrong.  I'm looking at rain chance at 1am for next Friday and it says 100% chance of rain, on hourly graph.  On "Forecast Comparison" windoww for night rain chance evolution it says less than 100% chance of rain for latest forecast.`
2. `> the app's day/night window definition—1am Friday  belongs to Thursday Night, not Friday Night.`
3. `> the app's day/night window definition—1am Friday  belongs to Thursday Night, not Friday Night. That seems wrong to me.  8pm to 8am should below to following night.  What do you think?`
4. `If you look at how daily forecast draws night time rain chance labels it is inbetween 2 days label.  So night naturally falls the evening of one day and beginning of the next.`
5. `Yes, so contrary to standard meteorogcal reporting: For this app: A night spans 8pm to 8am is counted on the night of midnight to 8 am.  The app doesn't use tonight, so that shouldn't be a problem, correct?`
6. `Yes, write the plan.  What do you think of living with the issue of not migrating the historical data?`
7. `looks good`

## Verified Evidence

Live desktop database (`~/.local/share/weather-widget/weather.db`, Mountain View `37.417, -122.089`, `OPEN_WEATHER_MAP`, latest fetch `2026-12-22 00:28:28`):

- **OWM hourly forecasts:**
  - `Thu 2026-12-24 20:00` – `Fri 2026-12-25 04:00`: **100%** (including `Fri 01:00 = 100%`), tapering to `43%` at `Fri 07:00` (window max = **100%**).
  - `Fri 2026-12-25 08:00` – `19:00`: **36%** at `08:00`, tapering to `0%` by `16:00` (window max = **36%**).
  - `Fri 2026-12-25 20:00` – `Sat 2026-12-26 07:00`: `0%` through `Sat 01:00`, rising to **77%** at `Sat 07:00` (window max = **77%**).
- **OWM `forecasts` rows (current convention: `date`'s night = `date 20:00 → (date + 1) 08:00`):**
  - `2026-12-24` (Thu): `day = 100`, `night = 100` (all snapshots from Dec 20 07:14 through Dec 22 00:28).
  - `2026-12-25` (Fri): `day = 36`, `night = 77` (dropped from `100` on Dec 21 19:07 to `77` on Dec 22 00:28).
- Viewing `Fri 1am` on the hourly graph and opening Forecast Comparison seeds `targetDate = 2026-12-25` (`targetHour.toLocalDate()`), which currently plots `Fri 8pm–Sat 8am` (`77%`) instead of `Thu 8pm–Fri 8am` (`100%`).

## Goal & New Convention

Redefine a calendar date `D`'s **night** window consistently across `:shared`, `:app`, and `:desktop` as the **preceding evening through `D`'s morning**:

- **Day of `D`:** `[D 08:00, D 20:00)` (unchanged)
- **Night of `D`:** **`[(D − 1) 20:00, D 08:00)`** (the 8pm–8am window whose `00:00–08:00` hours fall on `D`, matching how daily **low temperatures** are already filed under the morning they end)

Consequences:
- Every day `D` is self-contained: its night ends at `D 08:00`, its low is `D` morning, its high is `D` afternoon, and its day ends at `D 20:00`.
- On the daily graph, night labels remain **between** the two day columns (`D − 1` and `D`), now owned by column `D` (to `D`'s left) instead of column `D − 1` (to `D − 1`'s right).
- In Forecast Comparison, viewing `Fri, Dec 25` shows `Night (Thu 8p–Fri 8a)` = `100%`, matching `Fri 1am` on the hourly graph; viewing `Today` after 8am shows last night (frozen at 8am), and viewing `Tomorrow` shows the upcoming night.

## Historical Data / No-Migration Trade-Off

**Decision proposed: Skip a DB schema/data migration, and bump `DailyBlendRecomputeRun.WRITE_RULES_VERSION` (13 → 14).**

What happens without migrating existing rows:
1. **Last 9 days of observed `daily_history.precipNightMm`:** Heals automatically on the next blend recompute because bumping `WRITE_RULES_VERSION` re-reduces the trailing 9 days directly from `observations`.
2. **Rain accuracy (`RainAccuracyRunner`):** Completely unaffected — it reads `hourly_actuals`/`observations` and `hourly_forecasts` directly by hour, not `daily_history.precipNightMm`.
3. **In-flight `forecasts` snapshots (next ~5–7 days):** Existing snapshots stored before the upgrade hold `D 8pm → (D+1) 8am` while post-upgrade fetches store `(D-1) 8pm → D 8am`.
   - Daily view heals for each source on its very next fetch (within hours, or immediately on Refresh).
   - Forecast Comparison's **Night rain chance evolution** graph shows a one-time step at the upgrade timestamp for currently upcoming days, then is 100% clean once those days pass (~5–7 days, matching `RAIN_EVOLUTION_WINDOW_DAYS`).
4. **Older `daily_history` (> 9 days ago):** Past `precipNightMm` and `forecastNightPrecipChance` rows keep their old date key while the renderer draws column `D`'s night label on the left gap (`D − 1` ↔ `D`), so historical night labels older than 9 days will appear shifted one gap earlier if scrolled back.

This avoids risky multi-key row shifting across `forecasts` (where `(targetDate, dateOfPrediction, fetchedAt)` rows don't align 1:1 on horizon edges) and `daily_history` on both Room and desktop SQLite, with minimal user-visible impact.

## Design Decisions to Confirm

1. **Daily column icon (`DailyIconName.resolve`):**
   - Previously `DailyIconName` used `max(day, night)` explicitly so `00:00–07:00` pre-dawn rain would *not* inflate the next day's icon (Silurian 2026-12-01: 85% at midnight beside 5% daytime / 0% evening showed 3-drop rain; `DailyColumnOvernightRainIconTest`).
   - Under the new window, `00:00–07:00` *is* `D`'s night.
   - **Recommended:** Size the daily column icon from **daytime (`8am–8pm`)** rain chance when known (`dayPrecipProbability ?: precipProbability`), and suppress rain icons when `dayPrecipProbability` is below the day threshold — keeping pre-dawn rain from turning a sunny/dry daytime column into a 3-drop rain icon while the night label between columns still displays the overnight rain clearly.
   - *(Alternative: keep `max(day, night)` so overnight 1–4am rain also drives Friday's column icon.)*
2. **Leftmost column (`index == 0`) night label on the daily graph:**
   - Previously the rightmost column (`lastIndex`) placed its night label on the right edge (`NIGHT_AT_EDGE`), and column `0` had no label on its left edge.
   - **Recommended:** Mirror this symmetrically — column `0` places its night label (`(col0 − 1) 8pm → col0 8am`) at the **left** edge (`NIGHT_AT_EDGE`, clamped inside the left edge margin), and `lastIndex` sits cleanly in the gap between `lastIndex − 1` and `lastIndex` (no dangling right-edge label).

## Implementation Plan

### 1. Shared Day/Night Window & Rain Logic (`:shared`)

- **`shared/src/main/kotlin/com/weatherwidget/shared/util/DailyRainLabels.kt`**
  - Add a shared window helper (`nightWindowMs(date, zoneId)` = `date.minusDays(1) 20:00` to `date 08:00`, `dayWindowMs(date, zoneId)` = `date 08:00` to `date 20:00`) using `DayNightHours`.
  - Update `periodMaxima`, `nightForecastAmountMm`, and `isNightInProgress(date, now)` (`!now.isBefore(date.minusDays(1).atTime(20, 0)) && now.isBefore(date.atTime(8, 0))`).
  - Update `buildNightRainLabel`:
    - A night is **finished/past** when `isPastDate || (date == today && !nightInProgress)` (i.e. `date == today` at/after 8am — last night is already over and should display measured rain / radar / frozen forecast chance just like any finished night!).
    - A night is **upcoming/near** (gets `NIGHT_AMOUNT_MIN_PERCENT_NEAR` = 95% threshold and live radar-in-progress display) when `nightInProgress` (`date == today` before 8am, or `date == today.plusDays(1)` from 8pm) OR `date == today.plusDays(1)` (the upcoming night, ≤24h away).
    - Distance threshold for future nights: `daysFromToday = ChronoUnit.DAYS.between(today, date).toInt()`; note `date == today.plusDays(1)` is 0 nights ahead (`(daysFromToday - 1).coerceAtLeast(0)` or `daysFromToday` — use `(daysFromToday - 1).coerceAtLeast(0)` so tonight keeps today's minimum threshold `4*0 + 1 = 1%` instead of jumping to `5%`!).
- **`shared/src/main/kotlin/com/weatherwidget/shared/util/DailyHourlySummaries.kt`**
  - Update `forDate` and `liveDayNight` to use `nightStart = date.minusDays(1) 20:00` and `nightEnd = date 08:00`.
  - In `liveDayNight`: read stitched hourly for `today` (day + night) **and** for `today.plusDays(1)`'s **night** (since tonight's 20:00–23:00 hours start on `today` and are stitched pre-hour while in progress).
- **`shared/src/main/kotlin/com/weatherwidget/shared/util/DailyPrecipPeriods.kt`**
  - Update `readStartMs(firstDate)` to `firstDate.minusDays(1).atTime(20, 0)` and `readEndMs(lastDate)` to `lastDate.atTime(20, 0)`.
- **`shared/src/main/kotlin/com/weatherwidget/shared/util/DailyForecastWrite.kt`**
  - Carry forward `prior?.nighttimePrecipProbability` on `today` when the incoming provider payload omits `today`'s already-ended night (mirroring `lowToStore` preservation for NWS/Google daytime fetches).
- **`shared/src/main/kotlin/com/weatherwidget/shared/util/DailyHistoryFreeze.kt`**
  - Update `nightWindowOpen(nowMs, date, zoneId)` to `nowMs < date.atTime(8, 0)` (closes at `date 08:00`, no longer `date + 1 08:00`).
- **`shared/src/main/kotlin/com/weatherwidget/shared/actuals/DailyHistoryMaintenance.kt` & `DailyHistoryRun.kt`**
  - Fix the early-exit in `planSnapshotDisplayedRainChance` to check `!dayWindowOpen && !nightWindowOpen && !overlayOpen && !noonCloudOpen` (since `nightWindowOpen` now closes first at `date 08:00`, before `dayWindowOpen` at `20:00` and `noonCloudOpen` at `date + 1 08:00`).
  - Update `DailyHistoryRun.snapshotDisplayedRainChance` hourly read window to start at `yesterday.minusDays(1).atTime(20, 0)` (or `yesterday.minusDays(1)` start of day) through `today.plusDays(1)` start of day, covering both `yesterday` and `today`'s night and day windows.
- **`shared/src/main/kotlin/com/weatherwidget/shared/actuals/ObservedPrecip.kt` & `DailyBlendRecomputeRun.kt`**
  - Update `ObservedPrecip.totalsForDate`: `nightStart = date.minusDays(1).atTime(20, 0)`, `nightEnd = date.atTime(8, 0)`.
  - Update `DailyBlendRecomputeRun.currentSignature` observation range to `[date.minusDays(1) 20:00, date.plusDays(1) 00:00)`.
  - Bump `DailyBlendRecomputeRun.WRITE_RULES_VERSION` from `13` to `14` so the trailing 9 days of `daily_history.precipNightMm` automatically recompute under the new window.
- **`shared/src/main/kotlin/com/weatherwidget/shared/radar/RadarRain.kt`**
  - Update `dayNight` to `[date - 1 20:00, date 08:00)` for `night` and `[date 08:00, date 20:00)` for `day`.
  - Update `DayNight.yieldingToGauges` to use the **8am** split (`dayStartMs`) between `date`'s night and `date`'s day (dropping `night` radar near 8am when `day` gauge measured rain, and dropping `day` radar near 8am when `night` gauge measured rain; also optionally accept `prevDayMeasuredMm` / `nextNightMeasuredMm` or keep adjacent-day 8pm yielding if needed).
- **`shared/src/main/kotlin/com/weatherwidget/shared/util/DailyIconName.kt`**
  - Update rain-icon sizing and `shouldSuppressRainIcon` per Design Decision #1 (recommended: size daytime column icon from `dayPrecipProbability ?: precipProbability` when daytime chance is known, so pre-dawn `00:00–07:00` rain doesn't turn a dry daytime column into a rain icon).
- **`shared/src/main/kotlin/com/weatherwidget/shared/daily/DailyColumnBuilder.kt`**
  - Update `buildNightRainLabel` / `nightInProgress` / `resolveDailyLabelPrecipAtSite` / `DailyIconName.resolve` call sites to pass `now` / updated parameters cleanly.
  - Ensure `today` after 8am resolves `observedNightPrecipMm` (`actual?.precipNightMm`) and frozen `forecastNightPrecipChance` if live hourly has scrolled past `yesterday 20:00`.

### 2. Provider Nighttime Mapping (`:shared`)

- **`shared/src/main/kotlin/com/weatherwidget/data/remote/NwsDailyMapper.kt`**
  - File `period.precipProbability` for nighttime periods (`!period.isDaytime`) under `lowDateString = extractNwsForecastDate(period.endTime) ?: dateString` (the morning the 6pm–6am night ends), matching `temperatureMap`'s low temp mapping right next to it.
- **`shared/src/main/kotlin/com/weatherwidget/data/remote/GoogleWeatherApi.kt`**
  - In `lowsFiledUnderTheirMorning` (rename or extend cleanly to `overnightFiledUnderTheirMorning`), shift `nighttimePrecipProbability` from `date − 1` onto `date` right alongside `lowTemp`, and recompute `precipProbability = listOfNotNull(dayPop, shiftedNightPop).maxOrNull()`.

### 3. Daily Graph Night Label Placement & Click Targets (`:shared`, `:desktop`, `:app`)

- **`shared/src/main/kotlin/com/weatherwidget/shared/graph/DailyRainLabelLayout.kt`**
  - Generalize `NightInput` (`leftLowInk: Box?`, `rightLowInk: Box?` — at least one non-null) so `NIGHT_AT_EDGE` works cleanly on the **left** edge (`index == 0`, where `leftLowInk == null` and `rightLowInk` is column 0's low ink) just as it previously did on the right edge.
  - Update `anchorInkBottom = minOf(input.leftLowInk?.bottom ?: Float.MAX_VALUE, input.rightLowInk?.bottom ?: Float.MAX_VALUE)` (when `NIGHT_AT_EDGE`, anchor to the single present neighbour's low ink).
- **`desktop/src/main/kotlin/com/weatherwidget/desktop/DailyForecastGraph.kt`** & **`app/src/main/java/com/weatherwidget/widget/DailyForecastRainLabelRenderer.kt`**
  - Attach column `i`'s `nightRainLabelText` to the gap to its **left** (`i − 1` ↔ `i`):
    - `i > 0`: `gapCenterX = (center(i - 1) + center(i)) / 2f`, `leftLowInk = lowInk(i - 1)`, `rightLowInk = lowInk(i)`, `obstacles = obstacles(i - 1) + obstacles(i)`, `floorInkTop = min(floor(i - 1), floor(i))`.
    - `i == 0`: `gapCenterX = center(0) - columnWidth / 2f`, `leftLowInk = null`, `rightLowInk = lowInk(0)`, `obstacles = obstacles(0)`, `floorInkTop = floor(0)`.
- **`app/src/main/java/com/weatherwidget/widget/handlers/DayClickHelper.kt`** & **`NightRainGridMapper.kt`**
  - Update `calculateNightCenterOffset(now, targetDay, lat, lon)` to compute the midpoint between `targetDay.minusDays(1)` sunset and `targetDay` sunrise.
  - Update `NightRainGridMapper` skip check: skip finished nights (`day.date.isBefore(today) || (day.date == today && now.hour >= DayNightHours.DAY_START_HOUR)`), keeping `today` before 8am and `tomorrow+` clickable.

### 4. Forecast Comparison Explicit Day/Night Span Labels (`:shared`, `:desktop`, `:app`)

- **`shared/src/main/kotlin/com/weatherwidget/shared/graph/ForecastEvolutionGeometry.kt`** (or `ForecastComparisonHeader.kt`)
  - Add shared label formatters so Android and desktop stay identical:
    - `rainDayLegendLabel(targetDate, use24HourClock)` → e.g. `"Day (Fri 8a–8p)"` / `"Day (Fri 08:00–20:00)"`
    - `rainNightLegendLabel(targetDate, use24HourClock)` → e.g. `"Night (Thu 8p–Fri 8a)"` / `"Night (Thu 20:00–Fri 08:00)"`
    - `nightWindowRangeText(targetDate, use24HourClock)` → e.g. `"Thu 8pm–Fri 8am"` for the "All sources" Night legend.
- **`desktop/src/main/kotlin/com/weatherwidget/desktop/ForecastComparisonWindow.kt`** & **`DaySourceComparisonTable.kt`**
  - Use the shared span labels in `RainEvolutionGraphCard` and the Night row of `DaySourceComparisonTable`'s legend.
- **`app/src/main/java/com/weatherwidget/ui/ForecastComparisonActivity.kt`** & **`app/src/main/res/values/strings.xml`**
  - Mirror the exact same span labels on Android's Rain chance evolution legend (`rain_legend_day_label`, `rain_legend_night_label`) and `source_compare_legend_night` string template.

### 5. Living Documentation Updates

Check and deduplicate `arch/` for affected rules (`rg "8pm–8am|8pm to 8am|nightWindowOpen|NIGHT_AT_EDGE" arch/`):
- `arch/ARCHITECTURE.md` (Rain chance evolution window, `DailyRainLabels.periodMaxima`, `DailyIconName`, `NightRainLabelPlacer` left-edge `NIGHT_AT_EDGE`, `RadarRain`)
- `arch/daily-history-extremes.md` (if it references `precipNightMm` / `nightWindowOpen` / `DailyBlendRecomputeRun` window)
- `arch/forecast-and-observation-cadence.md` (if it references night freeze timing)

## Verification

### New Integration Tests
- `shared/src/test/kotlin/com/weatherwidget/data/local/desktop/DesktopForecastEvolutionRainIntegrationTest.kt`: add end-to-end SQLite test persisting OWM hourly + daily forecasts across Thu Dec 24–Sat Dec 26 (matching the real Mountain View fixture: Fri 1am = 100%, Fri evening–Sat 7am = 77%) and verifying `ForecastEvolutionCutoff.points` + `ForecastEvolutionGeometry.rainSeries` report `Night = 100%` for `Fri Dec 25` and `Night = 77%` for `Sat Dec 26`.
- `app/src/test/java/com/weatherwidget/data/repository/DailySummaryStorageIntegrationTest.kt` & `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopDailySummaryStorageTest.kt`: verify `ForecastPersistRun` writes `(D − 1) 20:00 → D 08:00` into `forecasts.hourlyNightPrecipMax` / `nighttimePrecipProbability` and carries forward `today`'s night chance on daytime fetches when provider drops the ended night.
- `DailyHistoryRun` + `DailyBlendRecomputeRun` host contract / integration test: verify `precipNightMm` and `forecastNightPrecipChance` freeze at `D 08:00` using `(D − 1) 20:00 → D 08:00` observations and hourly rows while `dayWindowOpen` (`D 20:00`) and `noonCloudWindowOpen` (`D+1 08:00`) remain open.

### New Unit / UI Tests
- `DailyRainLabelsTest`: verify `periodMaxima`, `nightForecastAmountMm`, `isNightInProgress`, and `buildNightRainLabel` for `(D − 1) 20:00 → D 08:00` (including `today` before 8am in-progress, `today` at/after 8am finished/measured, and `tomorrow` as the upcoming night with the 95% near-night amount threshold and 1% floor).
- `DailyRainLabelLayoutTest`: verify column `0` left-edge `NIGHT_AT_EDGE` placement and interior `(i − 1 ↔ i)` gap placement.
- `ForecastEvolutionRainTest` / `ForecastComparisonHeaderTest`: verify shared `Day (Fri 8a–8p)` / `Night (Thu 8p–Fri 8a)` legend formatting (12h & 24h clocks).
- `DesktopForecastComparisonRainGraphTest` & `ForecastComparisonRainEvolutionRoboTest`: verify rendered legend text on both desktop and Android.

### Existing Tests Updated
- `shared/src/test/kotlin/com/weatherwidget/shared/util/DailyRainLabelsTest.kt`
- `shared/src/test/kotlin/com/weatherwidget/shared/util/DailyHourlySummariesTest.kt`
- `shared/src/test/kotlin/com/weatherwidget/shared/util/DailyPrecipPeriodsTest.kt`
- `shared/src/test/kotlin/com/weatherwidget/shared/daily/DailyColumnOvernightRainIconTest.kt`
- `shared/src/test/kotlin/com/weatherwidget/shared/daily/DailyColumnGoogleCombinedRainTest.kt`
- `shared/src/test/kotlin/com/weatherwidget/shared/daily/DailyColumnTodayRainTest.kt`
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/ForecastEvolutionCutoffTest.kt`
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/ForecastEvolutionRainTest.kt`
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/DailyRainLabelLayoutTest.kt`
- `shared/src/test/kotlin/com/weatherwidget/shared/radar/RadarRainTest.kt`
- `shared/src/test/kotlin/com/weatherwidget/shared/actuals/ObservedPrecipTest.kt` (and `DailyBlendRecomputeRun` / `DailyHistoryMaintenance` tests)
- `shared/src/test/kotlin/com/weatherwidget/data/remote/NwsDailyMapperTest.kt` & `GoogleWeatherApiTest.kt`
- `app/src/test/java/com/weatherwidget/widget/handlers/DayClickHelperTest.kt` & `NightRainGridMapper` / `DailyViewGraphClickAlignmentTest.kt`

### Runtime Verification & End-of-Task Gate
1. Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
2. Visually verify on the live desktop app (after refreshing OWM):
   - Daily graph night labels sit between the expected columns (`Thu–Fri` shows `100%`, `Fri–Sat` shows `77%`).
   - Forecast Comparison for `Fri, Dec 25` shows `Night (Thu 8p–Fri 8a)` at `100%` (latest forecast) and `Day (Fri 8a–8p)` at `36%`.
   - Forecast Comparison for `Sat, Dec 26` shows `Night (Fri 8p–Sat 8a)` at `77%`.
3. Verify on an Android emulator (`ForecastComparisonActivity` + daily home-screen widget screenshot + `NightRainGridMapper` tap).
