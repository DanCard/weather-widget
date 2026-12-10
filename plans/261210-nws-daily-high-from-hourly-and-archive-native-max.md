# NWS Daily High from Hourly Max & Archive Native `MaxT`

## User Prompts

1. Desktop: NWS api: daily high says 62, but hourly high says 60.  Thoughts?
2. The hourly high is usually a better predictor.  What do you think should we change it?
3. yes, we can store nws daily high and houly high somewhere so that we can gather more data?  Have more data to base decision on?  Should we store both in Daily forecast history table?
4. 1: Yes switch NWS daily to hourly max
   2: Don't understand.  Explain more and or provide recommendation.
5. lgtm

## Evidence & Motivation

Live inspection of `api.weather.gov/gridpoints/MTR/93,87` (Mountain View) and `~/.local/share/weather-widget/weather.db` on 2026-12-10 (`updateTime = 2026-12-10T18:26:46Z`) showed:

- In the same NWS issuance, `/gridpoints` `maxTemperature` and `/forecast` ("Today") report **62°F**, while `/gridpoints` hourly `temperature` and `/forecast/hourly` peak at **60°F** (14:00–15:00 PST). Tomorrow (`Dec 11`) has the same `+2°F` gap (`58°F` vs `56°F`), and 6 of 7 forecast days have `MaxT` 1–2°F above the hourly max.
- All 6 other providers in the DB (`Google`, `Open-Meteo`, `OWM`, `Silurian`, `Tomorrow.io`, `WeatherAPI`) have `daily_hi == hourly_max`.
- Benchmarking NWS `MaxT` vs. NWS hourly max against settled actuals in `daily_history`:

| Dataset | Paired day-leads (differing) | Daily `MaxT` MAE / bias | Hourly max MAE / bias | Head-to-head |
|---|---:|---:|---:|---:|
| Current `weather.db` (Nov–Dec, MTV + Scottsdale) vs. `computedHighTemp` | 75 (36) | 1.74°F / +0.69°F | **1.53°F** / **+0.14°F** | **24–12** hourly |
| Current `weather.db` (Nov–Dec) vs. `apiHighTemp` (station 24h max) | 71 (34) | 1.71°F / +0.55°F | **1.58°F** / **0.00°F** | **22–12** hourly |
| Pre-prune backup (Oct–Nov) vs. `computedHighTemp` | 30 (11) | 2.60°F / +0.89°F | **2.50°F** / **+0.53°F** | **7–4** hourly |

- Combined: hourly max beats `MaxT` **31–16 (66%)** whenever they disagree, improves MAE by ~0.2°F, and eliminates NWS's ~0.6°F warm bias.
- **Lows stay on `MinT`**: in Nov–Dec, `MinT` has lower bias (`+0.31°F`) than hourly morning min (`+0.75°F`) because discrete hourly snapshots miss brief pre-dawn troughs.
- Because `forecasts` and `hourly_forecasts` prune after 30–32 days while `daily_history` is retained for **18 months**, archiving NWS's native `MaxT` on `daily_history` alongside the new hourly-max `forecastHighTemp` (same-day) and `priorForecastHighTemp` (yesterday's forecast) enables multi-season, apples-to-apples accuracy evaluation.

## Design

### 1. Shared NWS daily high derivation (`:shared`)

In `NwsDailyMapper.assemble(...)` (`shared/src/main/kotlin/com/weatherwidget/data/remote/NwsDailyMapper.kt`):

- Pass `gridTemperatureByHour: Map<Long, Float> = emptyMap()` (from `gridpoints.temperatureByHour`) and `zone: ZoneId = ZoneId.systemDefault()` into `assemble(...)` (called by `NwsForecastReply.fetch(...)`).
- Continue computing NWS's native daily high (`gridpoints` `maxTemperature` -> `/forecast` daytime period, plausibility-gated & divergence-checked against hourly) and preserve it in `acc.nativeDailyHighMap[date]` -> `DailyForecast.nativeDailyHighTemp`.
- Build per-date combined plausible hourly temperatures from `hourlyPeriods` + `gridTemperatureByHour` (live `hourlyPeriods` wins any overlapping hour). Because `NwsForecastFetch` always fetches `gridpoints` even on `ForecastParts.DAILY` syncs — and `gridpoints.temperatureByHour` retains today's already-elapsed hours — this works both after noon today and on daily-only syncs.
- For each date in `acc.temperatureMap`, if the combined hourly series covers the afternoon peak window (**all local hours `12..16` present**):
  - Set `highTemp` to the calendar day's max hourly temperature and record `highTempSourceMap[date]` as `"HOURLY:max"` (or `"GRID_HOURLY:max"` when sourced from `gridTemperatureByHour` without `hourlyPeriods`).
  - Keep `nativeDailyHighTemp` as NWS's native `MaxT` (if present and plausible).
- If the hourly series does **not** cover hours `12..16` (e.g., `gridpoints` failed on a `DAILY`-only fetch, or the terminal forecast tail day stops before 16:00), keep NWS's native `MaxT` as `highTemp` (and still record `nativeDailyHighTemp`).
- **Lows are unchanged**: `gridpoints` `minTemperature` -> `/forecast` night period -> hourly repair on sentinel.
- Log both `high` and `nativeHigh` in `NWS_TODAY_SOURCE` (`NwsForecastReply.kt`) for easy runtime verification.

### 2. Persistence & archival schema (`:shared`, `:app`, `:desktop`)

Add nullable `REAL` columns on both platforms via standard additive SQLite/Room migrations:

1. **`forecasts` table (+1 column):**
   - `nativeDailyHighTemp REAL` — provider's native daily high before hourly-max override (populated for NWS; `NULL` for other sources and older rows).
   - Threaded through `DailyForecast`, `DailyForecastWrite.Incoming`, `DailyForecastWrite.Values`, `ForecastPersistRun`, `ForecastEntity`, `RoomForecastPersistHost`, and `DesktopWeatherDao`.
   - On today's same-day high cutoff (`SameDayExtremeCutoff.HIGH_CUTOFF`, 16:00): settle `nativeDailyHighTemp` with the same `HIGH_CUTOFF` rule as `highTemp` so a post-16:00 fetch never mixes a pre-cutoff `highTemp` with a post-cutoff `nativeDailyHighTemp`.
   - Include `nativeDailyHighTemp` in `DailyForecastWrite` equality/dedup so `MaxT`-only NWS revisions are recorded accurately.

2. **`daily_history` table (+2 columns):**
   - `nativeDailyHighTemp REAL` — NWS native `MaxT` paired with `forecastHighTemp` (same-day forecast: frozen live while the overlay window is open, then settled by `ForecastOverlaySettle.settle` from the **exact same `highRow`** selected for `forecastHighTemp`).
   - `priorNativeDailyHighTemp REAL` — NWS native `MaxT` paired with `priorForecastHighTemp` (yesterday's forecast: frozen by `DailyHistoryMaintenance.planPriorForecastFreeze` from the **exact same `pick.highRow`** selected for `priorForecastHighTemp`, with the same cutoff guard).
   - Threaded through `DailyHistory`, `DailyHistoryMaintenance.ForecastHistoryRow`, `DailyHistoryFreeze`, `ForecastOverlaySettle`, `ForecastOnlyHistoryPlanner`, `DailyHistoryEntity`, `RoomDailyHistoryHost`, and `DesktopWeatherDao`.

3. **Migrations:**
   - **Android Room** (`WeatherDatabase.kt`): bump `93 -> 94`, add `MIGRATION_93_94` (`ALTER TABLE forecasts ADD COLUMN nativeDailyHighTemp REAL`, `ALTER TABLE daily_history ADD COLUMN nativeDailyHighTemp REAL`, `ALTER TABLE daily_history ADD COLUMN priorNativeDailyHighTemp REAL`), register it in `ALL_MIGRATIONS`, and export `app/schemas/com.weatherwidget.data.local.WeatherDatabase/94.json`.
   - **Desktop SQLite** (`DesktopWeatherDatabase.kt`): bump `SCHEMA_VERSION` `45 -> 46`, add the same 3 columns via `addColumnIfMissing(...)` in both fresh-init and `migrate(...)`.

### 3. Living Documentation

- Update `arch/daily-history-extremes.md` to document `nativeDailyHighTemp` and `priorNativeDailyHighTemp` on `daily_history`.
- Check `arch/forecast-and-observation-cadence.md` and `arch/ARCHITECTURE.md` for any NWS daily-high references and update if needed.

## Verification Plan

### New Integration Tests
- **Android Room migration test** (`WeatherDatabaseMigrationTest`): verify `93 -> 94` preserves existing `forecasts` and `daily_history` rows with `NULL` for the new columns and accepts writes/reads of non-null values.
- **Desktop SQLite migration & DAO integration test** (`DesktopWeatherDaoTest` / schema migration test): verify `45 -> 46` migration and full round-trip persistence of `forecasts.nativeDailyHighTemp` and `daily_history.{nativeDailyHighTemp, priorNativeDailyHighTemp}`.
- **End-to-end NWS fetch -> persist -> settle/prior-freeze integration test** (desktop SQLite + shared `NwsForecastReply` / `ForecastPersistRun` / `DailyHistoryRun` and Room host contract): verify an NWS fetch with `MaxT=62` and hourly peak `60` stores `highTemp=60`, `nativeDailyHighTemp=62` on `forecasts`, freezes both onto `daily_history` during live overlay, settles both from the same pre-extreme row in `ForecastOverlaySettle`, and freezes `priorForecastHighTemp=60` / `priorNativeDailyHighTemp=62` in `planPriorForecastFreeze`.

### New Unit / UI Tests
- `NwsDailyMapperBuildTest` (shared JVM):
  - Hourly max overrides `MaxT` when hours `12..16` are covered (`highTemp=60`, `nativeDailyHighTemp=62`, `highTempSource="HOURLY:max"`), while low stays on `GRID:min`.
  - Falls back to `gridTemperatureByHour` when `hourlyPeriods` is empty (`ForecastParts.DAILY`) or after noon today (elapsed peak hours).
  - Falls back to native `MaxT` when neither `hourlyPeriods` nor `gridTemperatureByHour` covers `12..16` (e.g., tail day or failed gridpoints).
  - Sentinel rejection / divergence check still rejects implausible `MaxT` before storing `nativeDailyHighTemp`.
- `DailyForecastWriteTest` (shared JVM): verifies `nativeDailyHighTemp` follows `SameDayExtremeCutoff.HIGH_CUTOFF` and dedup rules.
- `ForecastOverlaySettleTest` & `PriorForecastFreezeTest` (shared JVM): verify `nativeDailyHighTemp` and `priorNativeDailyHighTemp` are copied from the exact same selected `highRow` and never erase a frozen value with `null`.

### Existing Tests Updated
- Update any existing `NwsDailyMapperBuildTest` / `NwsForecastReply` / host contract fixtures whose assertions assumed NWS `highTemp` came from `MaxT` when complete hourly afternoon data is present.
- Run `MigrationSqliteCompatGuardTest` (verifies `minSdk` SQLite compatibility).

### Runtime & End-of-Task Gate
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Trigger a live NWS refresh on desktop (`weather-widget-desktop refresh` or UI refresh) and verify:
  - `forecasts` stores today's NWS `highTemp = hourly max` alongside `nativeDailyHighTemp = MaxT`.
  - `daily_history` freezes `forecastHighTemp` + `nativeDailyHighTemp` (and `priorForecastHighTemp` + `priorNativeDailyHighTemp` once prior-day runs).
  - `NWS_TODAY_SOURCE` log reflects both values, and desktop daily & hourly highs match.
