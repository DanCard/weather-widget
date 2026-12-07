# OpenWeatherMap Today Bar: Classify Head-Cut Partial Days and Gate Hourly Fallback

## User Prompts

1. `Fold-4 : daily forecast view: OWM api: today bar looks wrong.  Very high up, not close to the low.`
2. `implement, not sure it is worth fixing up the bad data, as prior days also look bad.`

## Evidence (Fold-4 `RFCT70G352Y`, 2026-12-07 14:40 PST)

- **Widget dump** (`widget-392.png`, 662×465 dp, `OPEN_WEATHER_MAP`, daily graph view):
  - Today (`2026-12-07`): red observed thermostat spans `59.3°` down to `38.8°`; the yellow/grey `today_forecast` bar on the right stops high up near the middle of the column (`topY=79.97`, `bottomY=149.96` vs `today_snapshot` `topY=94.11`, `bottomY=220.69`), nowhere near the `38.8°` low.
- **Database** (`weather_database` pulled from Fold-4, site `37.417, -122.089`):
  - `forecasts` for `targetDate = 2026-12-07` (`OPEN_WEATHER_MAP`):
    - `2026-12-06 15:25:41`: `high=57.6, low=40.7`
    - `2026-12-06 20:52:16`: `high=57.4, low=41.2`
    - `2026-12-07 12:46:01`: `high=59.0, low=52.3` ← **bogus evening-only low**
  - `hourly_forecasts` from the `2026-12-07 12:46:01` fetch start at `13:00` (`59.0°`) and end at `23:00` (`50.2°`), from raw OWM 3-hour slots `13:00 (59.0°), 16:00 (58.4°), 19:00 (55.5°), 22:00 (52.3°)` — **no morning slots**.
  - Every other source fetched at the same time (`12:46`) reported today's full-day low: NWS `39.0°`, Google `38.9°`, Open-Meteo `39.2°`, Tomorrow.io `39.3°`, WeatherAPI `40.6°`, Silurian `41.0°`.
  - **Desktop comparison** (`~/.local/share/weather-widget/weather.db`): Desktop happened to fetch OWM at `01:45:54` (`59.6° / 42.1°`, 4.2 h before `06:00` ≤ 6 h), so `SameDayExtremeCutoff` (`FRESH_PRIOR`) masked the same OWM parser bug on Desktop (`09:10`, `12:06`, `14:49` all held `42.1°`).
- **`app_logs` on Fold-4**:
  - OWM was disabled overnight and re-enabled at `2026-12-07 12:45:52`, fetching at `12:46:01`.
  - `2026-12-07 12:46:01 DEBUG SNAPSHOT_HINDCAST_ACCEPTED date=2026-12-07 source=OPEN_WEATHER_MAP low=52.3 prior_age_h=9.1 max_age_h=6 neighbour_rows=0`
  - The same bug also hit yesterday (`2026-12-06 15:25:41`: `SNAPSHOT_HINDCAST_ACCEPTED ... low=49.17 prior_age_h=28.9 max_age_h=6`, from `16:00/19:00/22:00` slots), and at `2026-12-06 20:52:16` OWM emitted `high=47.62, low=47.62` from a single `22:00` slot (only saved from corrupting the high because `15:25` was 0.6 h before `16:00`).

## Root Cause

1. **`OpenWeatherMapApi.buildDailyForecasts` skips `OwmDailyCoverage` for the batch's first date (today).**
   - OpenWeatherMap is the only forecast source with no daily endpoint; it synthesizes `DailyForecast` by taking `max`/`min` over the forward-only 3-hour slots returned by `/data/2.5/forecast`.
   - `OwmDailyCoverage` (`plans/261124-partial-high-days-shared-row-choice-claude.md`) previously classified only *tail-cut* later days (`maxHour`) and explicitly forced `date == firstDate` to `Coverage.FULL`, assuming `SameDayExtremeCutoff` would protect today.
   - That assumption breaks in four situations:
     1. **Stale pre-cutoff prior** (`prior_age_h > HindcastGuard.maxPriorAgeHours`, e.g., Fold-4's 9.1 h gap): `SameDayExtremeCutoff.settle` treats OWM's afternoon/evening minimum (`52.3°`) as a valid hindcast and overwrites the true prior low (`41.2°`).
     2. **MST/PDT 05:01–05:59 fetch** (UTC-7 alignment `02/05/08/11/14/17/20/23`): the `05:00` morning low slot has already elapsed *before* `LOW_CUTOFF = 06:00`, so OWM emits `min(08:00..23:00)` and freezes it as today's pre-cutoff low for the entire day.
     3. **First-time enable / new site after morning** (or `HindcastGuard` set to `0 h`): OWM emits an afternoon/evening minimum as today's low (and after `17:00`, an evening temp as both high and low).
2. **Secondary fallback on a brand-new afternoon fetch (`PartialForecastDays.todayForecastRange` + `DailyBarRenderer`).**
   - When `dailyLow == null` and no prior complete daily row exists, `PartialForecastDays.todayForecastRange` blindly falls back to `todayHourlyTemps.minOrNull()`, which for an afternoon-only `13:00..23:00` hourly series still fabricates `50.2°`.
   - Additionally, Android's `DailyBarRenderer.drawTodayTripleBar` currently falls back `day.dashedLineLow ?: day.solidLineLow` (borrowing the observed low when `dashedLineLow == null`), whereas Desktop's `DailyForecastGraph` skips drawing an incomplete today forecast bar.

## Proposed Fix

Maximize `:shared` so both platforms stay identical:

### 1. Extend `OwmDailyCoverage` to classify both head-cut and tail-cut days (`:shared`)
- File: `shared/src/main/kotlin/com/weatherwidget/data/remote/OwmDailyCoverage.kt`
- Add upper bounds matching the three 3-hour UTC alignments (`00/03/06/...`, `01/04/07/...`, `02/05/08/...`):
  - Morning low slot (`05/06/07`): `LOW_COVERED_FROM_HOUR = 5`, `LOW_COVERED_UNTIL_HOUR = 7` → `hasLow = minHour <= 7 && maxHour >= 5`.
  - Afternoon high slot (`15/16/17`): `HIGH_COVERED_FROM_HOUR = 15`, `HIGH_COVERED_UNTIL_HOUR = 17` → `hasHigh = minHour <= 17 && maxHour >= 15`.
- Add `Coverage.HIGH_ONLY` alongside `OMIT`, `LOW_ONLY`, `FULL`:
  - `hasLow && hasHigh` → `FULL`
  - `hasLow && !hasHigh` → `LOW_ONLY` (tail-cut future day)
  - `!hasLow && hasHigh` → `HIGH_ONLY` (head-cut today starting `08..17`)
  - `!hasLow && !hasHigh` → `OMIT` (tail-cut `< 5` or head-cut `>= 18`)
- Provide `classify(minHour: Int, maxHour: Int): Coverage` and keep `classify(maxHour: Int) = classify(0, maxHour)`.
- File: `shared/src/main/kotlin/com/weatherwidget/data/remote/OpenWeatherMapApi.kt`
  - Remove the `if (date == firstDate) Coverage.FULL` bypass in `buildDailyForecasts`.
  - Classify every date via `OwmDailyCoverage.classify(minHour, maxHour)`.
  - Emit `highTemp = null` for `LOW_ONLY`, `lowTemp = null` for `HIGH_ONLY`, and omit `OMIT` rows.
  - Update diagnostic log: `OWM_PARTIAL_DAY date=$date minHour=$minHour maxHour=$maxHour action=$coverage`.
- **Effect with `DailyForecastWrite` + `SameDayExtremeCutoff`:**
  - When a prior OWM row exists (like Fold-4's `2026-12-06 20:52:16` `41.2°`), OWM sends `high=59.0, low=null`; `SameDayExtremeCutoff.settle()` sees `sent = null` and returns `pre.value` (`41.2°`) even when `prior_age_h > 6 h` (and `keptTodayLow` also preserves `41.2°` when `HindcastGuard` is `0 h` or before `06:00` in MST/PDT). The stored row becomes `59.0 / 41.2`.
  - On an evening fetch (`minHour >= 18`, e.g., `20:52` single `22:00` slot), today is `OMIT`ted so the earlier stored row stands untouched (and `DaySourceComparison` honestly shows the `*` `noLongerSent` indicator, like Silurian).

### 2. Avoid misleading hindcast logs when `sent == null` (`:shared`)
- File: `shared/src/main/kotlin/com/weatherwidget/shared/util/DailyForecastWrite.kt`
- Only emit `SNAPSHOT_SKIP_HINDCAST` / `SNAPSHOT_HINDCAST_ACCEPTED` when `sent != null`, since keeping a prior when the provider intentionally sent `null` is not skipping or accepting a hindcast.

### 3. Gate `PartialForecastDays.todayForecastRange` hourly fallback on diurnal coverage + Android bar parity (`:shared`, `:app`)
- File: `shared/src/main/kotlin/com/weatherwidget/shared/util/PartialForecastDays.kt`
  - Add a coverage-aware overload `todayForecastRange(dailyHigh, dailyLow, todayHourly, hourOf, temperature)` using `OwmDailyCoverage.classify(minHour, maxHour)`:
    - Only fall back to `todayHourly.maxOf(temperature)` when `dailyHigh == null` and `todayHourly` covers the afternoon high (`minHour <= 17 && maxHour >= 15`).
    - Only fall back to `todayHourly.minOf(temperature)` when `dailyLow == null` and `todayHourly` covers the morning low (`minHour <= 7 && maxHour >= 5`).
  - Wire both callers — `DailyColumnBuilder.kt` (`:shared`) and `DailyActualsEstimator.kt` (`:app`) — to pass `todayHourly` with local hours.
- File: `app/src/main/java/com/weatherwidget/widget/DailyBarRenderer.kt`
  - In `drawTodayTripleBar`, require both `day.dashedLineHigh` and `day.dashedLineLow` to draw the `TODAY_FORECAST` bar (`val fHigh = day.dashedLineHigh ?: return`, `val fLow = day.dashedLineLow ?: return`), matching Desktop's `DailyForecastGraph` instead of borrowing the observed `solidLineLow` when a brand-new afternoon fetch has no forecast low yet.

### 4. Living Documentation
- Update `arch/forecast-and-observation-cadence.md` (`OpenWeatherMap's last day` → `OpenWeatherMap's partial days`) to document both head-cut (today `HIGH_ONLY`/`OMIT`) and tail-cut (`LOW_ONLY`/`OMIT`) coverage via `OwmDailyCoverage`.

### 5. Existing Bad Rows
- Per user decision (Prompt #2), existing bad rows on Fold-4 are left untouched (prior days were also affected by the same pre-fix writer); the fix prevents any new bad rows from being written going forward.

## Verification & Testing Plan

### New Integration Tests
- **`PartialHighDayContract`** (`:shared` testFixtures, exercised by both `DesktopPartialHighDayContractTest` against real SQLite and `RoomPartialHighDayContractTest` against real Room/SQLite):
  - **Stale pre-cutoff prior + afternoon OWM fetch** (Fold-4 2026-12-07 replay): persist an OWM fetch from yesterday evening (`20:52`, full coverage of today), then persist an afternoon OWM fetch (`12:46`, slots starting at `13:00`). Verify the raw stored row keeps yesterday evening's real morning low (`~41°`) with today's new afternoon high, and both Android and Desktop daily reads draw the full-range today forecast bar (not the `22:00` evening minimum).
  - **Evening-only OWM fetch (`20:52`, only `22:00` slot)**: verify today is omitted by the parser and the earlier stored today row stands unchanged on both platforms.
  - **First-time afternoon OWM fetch with no prior row**: verify `lowTemp` is stored as `null`, `todayForecastRange` does not fabricate an evening-only low from `13:00..23:00` hourly rows, and both platforms leave today's forecast low `null`.

### New Unit / UI Tests
- **`OpenWeatherMapApiTest`** (`:shared`):
  - `OwmDailyCoverage.classify(minHour, maxHour)` matrix covering all 4 tiers (`FULL`, `LOW_ONLY`, `HIGH_ONLY`, `OMIT`) across all three 3-hour UTC alignments (`-6`, `-7`, `-8`).
  - Sweep of fetch hours (`00:30` .. `23:30`) across all three UTC alignments asserting `firstDate` (today) emits `FULL` iff the morning low (`05/06/07`) and afternoon high (`15/16/17`) are covered, `HIGH_ONLY` (`lowTemp == null`) when started after the morning low slot (including `05:30 MST` before `06:00`!), and `OMIT` when started after the afternoon high slot.
- **`DailyForecastWriteTest`** (`:shared`):
  - `HIGH_ONLY` (`low = null`) after `06:00` with a stale pre-cutoff prior (`9.1 h > 6 h`) keeps the prior low and does not emit `SNAPSHOT_HINDCAST_ACCEPTED` or `SNAPSHOT_SKIP_HINDCAST`.
  - `HIGH_ONLY` (`low = null`) before `06:00` (`05:30 MST`) keeps the earlier pre-05:00 low via `keptTodayLow`.
- **`PartialForecastDaysTest`** (`:shared`):
  - `todayForecastRange` uses hourly fallback when morning/afternoon hours are covered, and returns `null` for the missing side when hourly starts at `13:00` (afternoon-only) or `19:00` (evening-only).
- **`DailyForecastGraphRendererRoboTest`** (`:app`):
  - Today with `dashedLineHigh != null` and `dashedLineLow == null` does not draw a `TODAY_FORECAST` bar borrowing `solidLineLow` (parity with Desktop).

### Existing Tests Updated
- **`OpenWeatherMapApiTest`** (`:shared`): update synthetic 1–2 period JSON parsing fixtures (`getForecast parses 2_5 weather and forecast responses`, `getForecast handles missing optional fields`, `daily rows group periods...`, `a period with no temperature is dropped...`) whose arbitrary timestamps previously relied on the `firstDate -> FULL` bypass so they either cover the diurnal slots or assert the expected partial-day coverage.
- **`NwsHistoryIntegrationTest`** (`:app`): update `today_triple_line_uses_source_specific_actuals_only` to include a morning hourly row (`06:00`) so it exercises genuine full-day hourly low fallback rather than noon-only hourly rows.

### Runtime & Device Verification
1. Run full end-of-task gate: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
2. Verify on Fold-4 (`RFCT70G352Y`): after installing the updated debug APK (and backing up databases with `python3 scripts/backup_databases.py`), scrub the single pre-fix `2026-12-07 12:46:01` OWM row on Fold-4, trigger an OWM refresh, dump `widget-392.png` via `DUMP_WIDGETS`, and verify from the image + `DailyGraphRenderer` logcat that Today's OWM forecast bar now spans down to `~41.2°` alongside the `38.8°` observed low.
3. Verify Desktop daily view with OWM selected via screenshot / live check.
