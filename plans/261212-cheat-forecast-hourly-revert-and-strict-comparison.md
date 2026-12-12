# Strict Forecast Comparison & Today Hourly Revert After Typical Extreme Times

## User Prompts

1. ```
   Desktop: tomorrow.io api : Doesn't match high temp for forecast comparison and daily forecast
   Cheat, forecast after 9 am, should not appear on daily forecast comparison
   Cheat should appear on daily and hourly forecast during cheat time, should not appear after typical extreme time.
   ```

## Evidence & Root Cause

Verified against the live desktop SQLite database (`~/.local/share/weather-widget/weather.db`), console log (`autostart-20261211-160810.log`), and live desktop hourly screenshot on `2026-12-12` at `11:18–11:22 AM` local (Mountain View, `37.417, -122.089`):

1. **Why Tomorrow.io's high differed between Forecast Comparison and Daily Forecast at 11:18 AM (expected during cheat time):**
   - Stored `forecasts` rows for `TOMORROW_IO` on today (`2026-12-12`):
     - `2026-12-12 07:00:58` (before 9 AM cutoff): high **`56.41°`**, low `40.80°`
     - `2026-12-12 11:08:58` (after 9 AM — cheat time, fetched when switching to Tomorrow.io at `11:08:57`): high **`55.51°`**, low `40.80°`
   - At `11:18 AM` (between 9 AM and 5 PM):
     - **Daily Forecast** Today bar (`DailyColumnBuilder`) showed **`55.5°`** (live cheat forecast; reverts to `56.4°` at 5 PM via `DailyDayValueResolver.isHighSettled`).
     - **Forecast Comparison** (`Sat Dec 12`): **"All sources"** (`DaySourceComparison`) and **High forecast evolution** (`ForecastEvolutionCutoff`) both showed **`56.4°`** (`07:00:58`, ignoring the `11:08:58` cheat).
   - That difference between 9 AM and 5 PM matches the two rules (cheat appears on Daily & Hourly during cheat time, and not on Forecast Comparison).

2. **Real Bug 1 — Hourly Forecast (`HourlyForecastStitcher`) never reverts Today's cheat hours after typical extreme times:**
   - `HourlyForecastStitcher.stitch` currently computes `val leadMs = if (time < todayStartMs) historicalLeadMs else 0L`, keeping `leadMs = 0L` for **all of today until midnight**.
   - **Live screenshot evidence (`2026-12-12 11:22 AM`, well after the 9 AM typical low extreme time):** Tomorrow.io's hourly graph STILL plotted **`40.1°` at 8:00 AM** from the `07:00:58` fetch (1h lead — cheat) instead of reverting to the 6h-prior non-cheat (`41.45°` at 8 AM / `40.80°` at 7 AM from `00:01:46`).
   - **After 5:00 PM (`17:00`) today:** Today's 3 PM peak will stay on the **`55.5°`** cheat (`11:08:58`, 4h lead) all evening until midnight, even though Daily Forecast reverts to **`56.4°`** (`07:00:58`, non-cheat) at 5 PM.
   - `HistorySnapshotRetention` already keeps the `hour - 6h` snapshots for every hour (including today), so the non-cheat rows are already stored.

3. **Real Bug 2 — Forecast Comparison's "All sources" table (`DaySourceComparison`) can still leak post-9 AM (high) / post-12 AM (low) cheat forecasts and prematurely trims today's high cutoff before 5 PM:**
   - In `DaySourceComparison.kt:377-402`:
     - On **Today**, it calls `ForecastOverlaySettle.pickSide` (which falls back to a post-cutoff `earliestAfter` fetch whenever the newest pre-cutoff fetch was confirmed > 8 h before cutoff) AND falls back to `?: column.forecastHigh` / `?: column.forecastLow` (the live post-9am cheat forecast) when no pre-cutoff row exists.
     - On **Past days**, it reads `column.forecastHigh` / `column.forecastLow` from `daily_history` (which also uses `ForecastOverlaySettle`'s 8h post-cutoff fallback designed for the Daily widget yellow bar), even when raw `forecasts` rows are still present.
     - On **Today**, line 383 caps `highCutoff` at `actual?.computedHighAt` immediately (`minOf(actual.computedHighAt, 09:00)`), even before 5 PM when `computedHighAt` is only the running high so far (e.g. `00:05` or `08:00` at 8:30 AM), which prematurely drops valid pre-9 AM forecasts — unlike `ForecastComparisonViewLogic.locationActuals`, which gates `highReachedAt` on `DailyDayValueResolver.isHighSettled(now.hour)` (5 PM).
   - Meanwhile `ForecastEvolutionCutoff` (evolution graphs) and `AccuracyBreakdown` (30-day table) on the exact same Forecast Comparison screen strictly exclude all forecasts fetched after `09:00` (high) / `00:00` (low).

## Proposed Design

Keep all rules in `:shared` so Android and desktop stay 100% consistent with zero platform glue or schema changes.

### 1. Hourly Forecast Today Revert After Typical Extreme Times (`HourlyForecastStitcher.kt`)

Update `HourlyForecastStitcher.stitch` (shared by Android `HourlyForecastLoader` / `GraphDataLoader` / `FullscreenWidgetActivity` and desktop `DesktopWeatherDao.getHourlyWithHistory` / `getHourlySettledAllSources`) so Today's completed hours revert from `leadMs = 0L` to `leadMs = historicalLeadMs` (6 h) once their typical extreme time passes, mirroring `DailyColumnBuilder`:

- **Past days (`time < todayStartMs`):** unchanged (`leadMs = historicalLeadMs` for both temperature/cloud and rain).
- **Future hours (`time >= nowMs`) & current clock hour (`nowHourStartMs <= time < nowMs`):** `leadMs = 0L` — upcoming hours stay live during cheat time, and the current hour stays pre-hour so the `NOW` marker and `CurrentTemperatureResolver` never jump back 6 h at `NOW`.
- **Completed earlier hours of today (`todayStartMs <= time < nowHourStartMs`), with local hour `hourLocal`:**
  - **Morning / low window (`hourLocal < TodayLowSettle.ABSOLUTE_CUTOFF_HOUR`, i.e., `00:00–08:00`):**
    - Before `09:00` (`nowHour < 9`): `leadMs = 0L` (cheat appears during morning cheat time).
    - At/after `09:00` (`nowHour >= 9`): `leadMs = historicalLeadMs` (6 h — morning cheat disappears after typical low time).
  - **Daytime / high window and later (`hourLocal >= TodayLowSettle.ABSOLUTE_CUTOFF_HOUR`, i.e., `09:00–23:00`):**
    - Before `17:00` (`!DailyDayValueResolver.isHighSettled(nowHour)`): `leadMs = 0L` (cheat appears during afternoon cheat time).
    - At/after `17:00` (`DailyDayValueResolver.isHighSettled(nowHour)`): `leadMs = historicalLeadMs` (6 h — afternoon cheat disappears after typical high time, aligning 3 PM peak with Daily Forecast and Forecast Comparison).
- **Rain on today (`time >= todayStartMs`):** keep `rainLeadMs = 0L` on today (past days keep `rainLeadMs = historicalLeadMs`) so Today's live 8am–8pm daily rain %, `DailyRainLabels`, and `HeaderContent` do not jump mid-day at 9 AM or 5 PM. `DailyHistoryRun` already passes `historicalLeadMs = 0L`, so rain freezing across midnight is unaffected.

### 2. Strict Non-Cheat Forecast Comparison "All Sources" (`DaySourceComparison.kt`)

Ensure a cheat forecast fetched after `09:00` (high) or `00:00` (low) **never** appears on Forecast Comparison's "All sources" table, matching `ForecastEvolutionCutoff` and `AccuracyBreakdown` on the same screen:

- **Today (`date == today`):**
  - High cutoff = `AccuracyBreakdown.highCutoffMs(date, zone)` (`09:00` local), capped at `actual?.computedHighAt` **only** once `DailyDayValueResolver.isHighSettled(now.hour)` (5 PM), matching `ForecastComparisonViewLogic.locationActuals`.
  - Low cutoff = `AccuracyBreakdown.lowCutoffMs(date, zone)` (`00:00` local).
  - Pick the newest usable same-site row with `fetchedAt <= cutoffMs` (no 8h post-cutoff cheat fallback, and no `?: column.forecastHigh` / `?: column.forecastLow` live fallback). If a source has only post-cutoff fetches for today, High/Low shows `—` (matching the evolution graphs, which also drop those points).
- **Past days (`date < today`):**
  - When `sited` still holds raw `forecasts` rows for the day, apply the same strict `fetchedAt <= highCutoff` (capped at `actual?.computedHighAt`) / `fetchedAt <= lowCutoff` selection so a stale-prior post-9 AM cheat cannot leak into Forecast Comparison.
  - When `sited` is empty (older past days beyond 30-day `forecasts` retention where only `daily_history` remains), keep `column.forecastHigh` / `column.forecastLow` from `daily_history`.
- **Future days (`date > today`):** unchanged (`column.solidHigh` / `column.solidLow`).
- **Daily widget yellow bar (`DailyColumnBuilder` / `ForecastOverlaySettle`):** unchanged — continues to show live cheat during cheat time, revert to 6h-prior (with 8h staleness fallback) after low settles (`TodayLowSettle` / 09:00) and high settles (`17:00`), and stay non-cheat on past days.

### 3. Living Documentation

- Update `arch/daily-history-extremes.md`: document that `DaySourceComparison` strictly excludes post-09:00 high / post-00:00 low forecasts (no post-cutoff fallback, gating `computedHighAt` on today to `isHighSettled`), matching `ForecastEvolutionCutoff` and `AccuracyBreakdown`.
- Update `arch/data-pruning.md`: document `HourlyForecastStitcher`'s today per-extreme revert (`00:00–08:00` at 09:00, remaining completed hours at 17:00, keeping the current clock hour and today's rain pre-hour).

## Verification Plan

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/data/model/HourlyForecastStitcherTest.kt`:
  - Today morning hour (e.g., `08:00` with `00:01` 6h-prior vs `07:00` 1h-cheat): keeps `07:00` cheat at `08:30` (before 9 AM), reverts to `00:01` non-cheat at `09:05` (after 9 AM).
  - Today afternoon peak hour (e.g., `15:00` with `07:00` 6h-prior vs `11:08` 4h-cheat): keeps `11:08` cheat at `11:20` (future) and `15:30` (elapsed before 5 PM), reverts to `07:00` non-cheat at `17:05` (after 5 PM).
  - Current clock hour (`nowHourStartMs <= time < nowMs`) stays pre-hour (`leadMs = 0L`) at `09:15` and `17:15` so `NOW` / `CurrentTemperatureResolver` is unaffected.
  - Today's rain probability/amount stays pre-hour (`leadMs = 0L`) across 9 AM and 5 PM while temperature reverts; past days still use `historicalLeadMs` for both.
  - `historicalLeadMs = 0L` (used by `DailyHistoryRun`) keeps all hours pre-hour.
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/DaySourceComparisonTest.kt`:
  - On today (and past days with stored rows), if the only fetch is after 09:00 (high) or after 00:00 (low), or if the pre-cutoff fetch is > 8 h older than the cutoff, "All sources" NEVER falls back to a post-cutoff cheat fetch (picks the pre-cutoff row when present, or `null` / `—` when none exists).
  - On today before 5 PM (e.g. `08:30` with running `actual.computedHighAt = 06:00`), `actual.computedHighAt` does NOT prematurely drop a valid `07:00` pre-9 AM forecast.

### New Integration Tests
- `shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/StitchedHourlyReadContract.kt` (exercised against real Room SQLite on Android and real JDBC SQLite on desktop):
  - Persists multi-fetch hourly snapshots across today's morning (`08:00`) and afternoon (`15:00`), reads through the real platform DAO + `HourlyForecastStitcher` at `08:30`, `11:20`, and `17:05`, verifying cheat appears during cheat time and reverts to 6h-prior after 9 AM (morning) and 5 PM (afternoon).
- `shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/DaySourceComparisonHostContract.kt` (exercised against real Room SQLite on Android and real JDBC SQLite on desktop):
  - Verifies a source whose pre-9 AM fetch is > 8 h stale (or absent) with a post-9 AM cheat fetch never surfaces the cheat high in "All sources" on either today or a past day.

### Existing Tests Updated
- Update any existing `HourlyForecastStitcherTest` / `DaySourceComparisonTest` / `DaySourceComparisonHostContract` / `PreHourForecastSurvivesTest` assertions that relied on today's completed hours staying `leadMs = 0L` past 9 AM / 5 PM or on `DaySourceComparison` falling back to a post-cutoff cheat fetch.

### Runtime & Gate Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live desktop app (capture Tomorrow.io hourly graph after restart): `08:00` `40.1°` 1h-cheat reverts to non-cheat (`40.8°` morning low), `15:00` keeps live `55.5°` during cheat time (before 5 PM), and Forecast Comparison stays strictly on non-cheat `56.4°`.
