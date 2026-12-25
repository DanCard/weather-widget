# Calendar-day hourly extremes for Tomorrow.io and Google Weather

Status: **implemented** (2026-12-25)

## User Prompts

1. `tomorrow.io: fold-7: forecast for Sat looks wrong.  High temp of 56.4 and low temp of 56.1?`
2. `yes`
3. `approve`

## Evidence

Observed on Fold 7 (`RFCY61FPNZA`, `SM-F966U1`, `26122301`, `America/Los_Angeles`, site `37.417, -122.089`) in `ForecastComparisonActivity` and verified directly against Fold 7's `weather_database`:

- **Stored Tomorrow.io daily row for Sat `2026-12-26`** (fetched `2026-12-25 00:06:27 PST`): `highTemp = 56.44`, `lowTemp = 56.12` (a 0.3 °F daily spread).
- **Same fetch's Tomorrow.io `1h` hourly series for Sat `2026-12-26`:**
  - `00:00–05:00`: `56.34`, `56.50`, `56.75`, `56.61`, **`56.77` (04:00, calendar-day max)**, `56.37`
  - `06:00–09:00`: `56.28`, **`56.12` (07:00, 00:00–09:00 min)**, `56.35`, **`56.44` (09:00, 06:00–23:00 max)**
  - `10:00–23:00`: daytime rain + cold front drops temperature steadily from `55.71` down to **`46.63` (23:00, calendar-day min)**
- **All sources on Sat `2026-12-26` (Fold 7 DB):**

| Source | Stored Daily | Hourly `00:00–09:00` min | Hourly `00:00–23:00` min / max | Window used |
|---|---|---|---|---|
| **Tomorrow.io** | **56.4 / 56.1** | 56.1 (07:00) | **46.6** (23:00) / **56.8** (04:00) | Low: `00–09` (`morningLow`); High: `06–06` (`1d`) |
| **Google Weather** | **58.6 / 53.9** | 53.9 (00:00) | **46.2** (22:00) / **58.6** (09:00) | Low: `00–09` (`morningLow`); High: `07–07` |
| Open-Meteo | 57.2 / 49.6 | 54.0 (00:00) | 50.1 (23:00) / 57.2 (10:00) | Calendar day `00:00–23:59` |
| Silurian | 57.5 / 50.4 | 52.1 (00:00) | 50.4 (22:00) / 57.5 (13:00) | Calendar day `00:00–23:59` |
| WeatherAPI | 57.4 / 45.6 | 52.1 (00:00) | 45.6 (23:00) / 57.4 (15:00) | Calendar day `00:00–23:59` |
| OWM | 60.9 / 52.3 | 54.8 (00:00) | 51.3 (23:00) / 60.9 (10:00) | Calendar day `00:00–23:59` |
| NWS | 59.0 / 49.0 | 50.0 (02:00) | 45.0 (23:00) / 59.0 (11:00) | `MinT` (overnight Fri→Sat) / hourly max |

Observed actuals in `ActualsAggregator` / `daily_history` (`computedHighTemp` / `computedLowTemp`) are also **local calendar day `00:00–23:59`** (e.g. Fold 7 Dec 21 actual low `42.8°` at `23:10`, Dec 11 actual low `44.4°` at `22:50`).

## Root Cause

1. **Morning-only low window (`00:00–09:00`):** Both `TomorrowIoApi.alignDailyLowsToMorning` (commit `316b8621b`) and `GoogleWeatherApi.lowsFiledUnderTheirMorning` (`plans/261021-google-daily-low-from-hourly-morning.md`) override the provider's shifted multi-day `min` (`06:00→06:00` / `07:00→07:00`) using `DailyHourlySummaries.morningLow`, which scans only `00:00..09:00` local. On a pre-frontal warm morning followed by a daytime/evening cold front, `00:00..09:00` stays flat and warm (`56.12°–56.77°` for Tomorrow.io; `53.9°–58.6°` for Google), discarding the entire `09:00..23:59` drop (`46.63°` / `46.2°`).
2. **Shifted Tomorrow.io `1d` high window (`06:00→06:00`):** `TomorrowIoApi` kept the provider's `1d` `temperatureMax` unchanged. Because Tomorrow.io's `1d` interval begins at `06:00` local, it ignores `00:00..05:59` of day D (missing `04:00 = 56.77°` on Sat Dec 26) and includes `00:00..05:59` of day D+1 (risking next-morning warm-front leakage into day D's high).

## Proposed Design (`:shared`, both Android and desktop)

All parsing and alignment logic lives in `:shared`, so Android (`:app`) and desktop (`:desktop`) get identical behavior with zero platform glue.

### 1. Shared calendar-day hourly range helper (`DailyHourlySummaries.kt`)

Add a pure helper beside `morningLow`:

- `data class DayTempRange(val high: Float, val low: Float)`
- `fun calendarDayRange(date: LocalDate, hourly: List<HourlyForecast>, zoneId: ZoneId = ZoneId.systemDefault()): DayTempRange?`
  - Computes `startMs = date.atStartOfDay(zoneId).toInstant().toEpochMilli()` and `endMs = date.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()` (DST-safe: 23 h / 24 h / 25 h).
  - Returns `null` unless `windowCovered(hourly, startMs, endMs)` is true.
  - Otherwise returns `DayTempRange(high = max, low = min)` over finite hourly temperatures in `startMs until endMs`.
- Keep `morningLow(date, hourly, zoneId)` as the partial-day fallback when a day's morning (`00:00..09:00`) is inside the hourly horizon but `09:00..24:00` extends past it.

### 2. Tomorrow.io (`TomorrowIoApi.kt`)

Replace `alignDailyLowsToMorning` with `alignDailyToCalendarDay(days, hourly, zoneId)`:

1. **Full calendar day covered (`calendarDayRange != null`):** set both `highTemp = range.high` and `lowTemp = range.low`.
   - On Sat Dec 26: `56.44 / 56.12` becomes **`56.77 / 46.63`**.
   - On normal diurnal days (pre-dawn low, afternoon high): identical to the morning low and afternoon high.
   - On today (`nowMinus23h` covers `00:00..23:00`): `SameDayExtremeCutoff` (`LOW_CUTOFF = 07:00`, `HIGH_CUTOFF = 17:00`) continues to hold pre-cutoff priors and divert later updates to hindcast columns, matching Open-Meteo / Silurian / WeatherAPI / OWM.
2. **Morning-only covered (`calendarDayRange == null`, `morningLow != null`):** keep `highTemp` from Tomorrow.io's `1d` `temperatureMax` (afternoon is uncovered in `1h`) and set `lowTemp = morningLow` (prevents `06:00→06:00` next-morning spill on the horizon's last partial day).
3. **Uncovered (e.g. days beyond `+120 h` or daily-only fetches):** keep provider `temperatureMax` and `temperatureMin`.
4. Log once per fetch: `TOMORROW_IO_DAILY_ALIGN from_day=$fromDay from_morning=$fromMorning fallback=$fallback`.

### 3. Google Weather (`GoogleWeatherApi.kt`)

Update `lowsFiledUnderTheirMorning` (keeping the method name or delegating cleanly if referenced by tests):

1. **Low priority:** `calendarDayRange(date, hourly, zoneId)?.low ?: morningLow(date, hourly, zoneId) ?: previousLow`.
   - On Sat Dec 26: `58.6 / 53.9` becomes **`58.6 / 46.2`**.
   - On today after `00:59`: `forecastHours` starts at the current hour, so neither `00:00..24:00` nor `00:00..09:00` is covered and `previousDay` is null — today still yields `null` and `SameDayExtremeCutoff.keptTodayLow` preserves yesterday's forecast, unchanged.
   - On `GoogleHourPaging.decide`: passes `storedHours` to the same function as `parse(..., lowHours = storedHours)`, so unchanged days compare equal against `storedDays` and still skip `forecast/hours` pages.
2. **High:** intentionally kept from Google's `maxTemperature` (not overridden from `storedHours`), because `GoogleHourPaging.decide` relies on `daysReply`'s `maxTemperature` moving by `≥ 1 °F` to detect when `forecast/hours` must be re-downloaded. Overriding `highTemp` from `storedHours` would mask daily high changes and break hour-page invalidation; overriding only on full fetches would disagree with `daysReply` on subsequent `decide` checks.
3. Log once per fetch: `GOOGLE_DAILY_LOW from_day=$fromDay from_morning=$fromMorning shifted=$shifted`.

### 4. Consistency Checker & Stored Data

- **`DailyHourlyConsistency`:** already accepts lows within `3 °F` of *either* `00:00..09:00` or `00:00..24:00` (so NWS overnight `MinT` and calendar-day sources all pass with zero warnings). No change needed.
- **No DB migration / no retroactive rewrite of stored rows:** future days (including Sat Dec 26) self-heal on the next fetch.

### 5. Living Documentation (`arch/`)

- Update [arch/forecast-and-observation-cadence.md](file:///home/dcar/projects/weather-widget/arch/forecast-and-observation-cadence.md) (the single canonical doc for fetch/parse rules) to document Tomorrow.io's calendar-day hourly alignment (`00:00–24:00` high/low with `00:00–09:00` low fallback) and Google Weather's `00:00–24:00` low alignment (with `00:00–09:00` and shifted D−1 fallbacks) alongside the `GoogleHourPaging` note.

## Verification & Testing Plan

### New Integration Tests
1. **`TomorrowIoMorningLowAndCancelIntegrationTest` (`:desktop`, real SQLite + Ktor `MockEngine`):** add an end-to-end test reproducing Fold 7's Sat Dec 26 cold-front shape (warm pre-frontal `00:00–09:00` plateau with `04:00` peak `56.77°`, `07:00` morning min `56.12°`, `09:00` `06–23` peak `56.44°`, and `23:00` evening cold-front min `46.63°`), verifying `DesktopWeatherRepository.refresh()` persists `highTemp = 56.77`, `lowTemp = 46.63` and emits zero `DAILY_HOURLY_MISMATCH` rows in `app_logs`.
2. **`GoogleWeatherFetchIntegrationTest` (`:app`, Robolectric + Room + Ktor `MockEngine`):** add an integration test where a fully covered future day drops below its morning low in the evening (cold-front shape) and verify the stored Room `forecasts` row persists the full calendar-day `00:00–24:00` hourly minimum (not the higher `00:00–09:00` morning minimum), while a subsequent unchanged fetch still skips `forecast/hours` pages (`GoogleHourPaging`).

### New Unit / UI Tests
1. **`DailyHourlySummariesTest` (`:shared`):** unit tests for `calendarDayRange` covering full 24 h day, incomplete day (missing start or missing evening), non-finite values, and DST spring-forward (23 h) / fall-back (25 h) days.
2. **`TomorrowIoApiTest` (`:shared`):**
   - Cold-front day (Sat Dec 26 shape): full calendar-day coverage aligns both `highTemp` (`04:00 = 56.77°`, overriding `06:00→06:00` `56.44°`) and `lowTemp` (`23:00 = 46.63°`, overriding both `00:00–09:00` `56.12°` and provider `40.4°`).
   - Warming trend next morning (`D+1 04:00` warmer than `D` afternoon): `D`'s high stays `D`'s own calendar-day max rather than leaking `D+1`'s pre-dawn temp.
   - Partial last horizon day (`00:00..12:00` covered): `lowTemp` falls back to `morningLow` while `highTemp` keeps provider `temperatureMax`.
3. **`GoogleWeatherApiTest` (`:shared`):**
   - Cold-front day (Sat Dec 26 shape): full calendar-day coverage sets `lowTemp` to the evening `22:00` minimum (`46.2°`) instead of `00:00–09:00` (`53.9°`), while keeping `highTemp` from Google's `maxTemperature`.
   - Partial horizon day (`00:00..15:00` covered): falls back to `morningLow` (`00:00–09:00`).

### Existing Tests Updated
1. **`TomorrowIoApiTest` (`:shared`):** update existing `alignDailyLowsToMorning` unit tests to call `alignDailyToCalendarDay` (existing cooling-trend and incomplete-morning assertions stay valid).
2. **`GoogleWeatherFetchIntegrationTest` (`:app`):** update `stored daily lows of covered mornings equal the stored hourly morning minimum` to expect full-day `00:00–24:00` min on fully covered days, `00:00–09:00` min on morning-only covered days, and shifted `40°` past the hourly horizon.

### Runtime & End-of-Task Verification
1. Run the full cross-platform gate and deploy: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
2. Verify live on emulator/device (refresh Tomorrow.io and Google Weather; inspect `TOMORROW_IO_DAILY_ALIGN` / `GOOGLE_DAILY_LOW` logs and stored `forecasts` rows vs `hourly_forecasts` for Sat `2026-12-26`) and on desktop (`weather-widget-desktop refresh` + SQLite check).
