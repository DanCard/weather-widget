# 6-Hour-Prior Non-Cheating Historical Forecasts

## User Prompts

1. ```
   How to handle cheating forecasts?
   Want to analyze how good forecasts are , but don't like when forecasts change a few minutes before the forecast.  Also seems like cheating sometimes when a few hours before the forecast, like forecast the low that occurs at 7 am at 4 am.
   Issue: Analyzer can ignore this.
   Sometimes it is helpful to see up to the minute forecast.
   If analyzer ignores cheating forecast, then analyzer forecast won't match up to the minute forecast.
   ```
2. ```
   When looking at historical days, cheating forecast isn't helpful.  Only cheating forecast helpful for today.
   ```
3. ```
   I don't understand the plan.
   1: Keep 6 hours
   2: Do not apply to all.  There should be a separate 24 hour perspective.
   ```
4. ```
   1: Your info is wrong.  The middle bar is the thermostat simulator and is actual temperature.  Lets change the right bar, yellow bar, to not include cheating forecast, something later than 6 hours, unless there is only something very stale, greater than 8 hours old.
   2: Don't want separate 24 hour perspective for now on "Forecast Comparison"
   3: Yes cut off the cheating hours even for today.
   4: Use 6h prior.
   ```
5. ```
   When viewing "Forecast Comparison" window for today, warn that forecast temps may not reflect the today bar because forecasts near typical extreme hour are ignored.
   ```

## Evidence & Current Behavior

1. **Daily widget past-day right (yellow) bar (`ForecastOverlaySettle.kt`, `DailyHistoryRun.kt`, `PastDayForecastOverlay.kt`):**
   - A past day's triple bar renders: **left bar** = 24h-prior forecast (`PriorDayForecast`), **middle bar** = actual temperature (thermostat bar), **right (yellow) bar** = settled forecast overlay (`daily_history.forecastHighTemp` / `forecastLowTemp`).
   - Currently `ForecastOverlaySettle.settle` picks the newest valid forecast fetched `<= computedHighAt` / `<= computedLowAt`. In the live desktop DB (`~/.local/share/weather-widget/weather.db`), on `2026-12-09` (actual `62.6° @ 13:30 / 43.2° @ 06:55`):
     - Google Weather's settled yellow bar holds `62.8° / 40.0°` (from the `11:13 AM` and `00:22 AM` fetches — only ~2h before the high), whereas the 6h-prior (`≤ 09:00 / ≤ 00:00`) values are `62.2° (07:11) / 40.1° (12-08 20:19)`.
     - Open-Meteo's settled yellow bar holds `61.5° / 41.1°` (high from `12:34 PM`, 56 min before the high), whereas 6h-prior is `62.6° (07:11) / 41.1° (12-08 23:58)`.
     - On `2026-12-05`, NWS's yellow bar holds `58.0°` from a `10:25 AM` revision rather than the `08:04 AM` `61.0°` forecast.
   - Over the last 14 days in the desktop DB (`n = 98` day-source pairs):
     - At the `00:00` low cutoff, median age before cutoff is `2.15h` and only `6.1%` (`6/98`) are older than `8h`.
     - At the `09:00` high cutoff, median age before cutoff is `1.80h` and only `11.2%` (`11/98`) are older than `8h`.
   - `DailyHistoryRun.settlePastForecastOverlays` also currently skips rows where `computedHighAt == null && computedLowAt == null` (forecast-only rows) and only runs during the 24h charging upkeep pass (`upkeepIfDue`), leaving yesterday on its pre-midnight live freeze until a charging upkeep pass runs.
2. **Forecast Comparison temperature accuracy (`AccuracyBreakdown.kt`):**
   - Already uses 6h-prior cutoffs: high `≤ 09:00` local (6h before typical 15:00 high), low `≤ 00:00` local (6h before typical 06:00 low). No change requested (no separate 24h perspective on Forecast Comparison).
3. **Forecast Comparison evolution graph (`ForecastEvolutionCutoff.kt`):**
   - Currently trims temperature points at `SameDayExtremeCutoff.HIGH_CUTOFF` (`16:00`) and `SameDayExtremeCutoff.LOW_CUTOFF` (`06:00`) (plus `computedHighAt` / `computedLowAt`), so the right tail of the evolution curve still plots late "cheating" updates (00:00–06:00 for low, 09:00–16:00 for high) on both past days and today.
4. **Past-day hourly graph (`SettledForecastPick.kt`, `HourlyForecastStitcher.kt`, `HistorySnapshotRetention.kt`):**
   - Currently `SettledForecastPick` freezes every started hour (`hourMs < nowMs`) at the newest snapshot with `madeAt <= hourMs` (allowing updates minutes before the hour) with `HindcastGuard.hourlyMaxPriorAgeMs` (`8h`) staleness limit.
   - `HistorySnapshotRetention.keepSettledCandidates` currently retains only `madeAt <= hour` and earliest `madeAt > hour` (plus newest <5d, D−1 rain, and 24h cloud band), so `madeAt <= hour - 6h` snapshots are pruned once housekeeping runs (verified in desktop DB: `2026-12-07` retained only `61/192` hour-source pairs within 8h of `hour - 6h` vs `129/192` on `2026-12-09`).

## Proposed Design

Keep all selection and retention rules in `:shared` so Android and desktop stay identical. Today's **live widget** (today's yellow bar and today's hourly graph) remains up-to-the-minute; **historical days** and the **Forecast Comparison evolution graph** use the shared 6-hour-prior rule.

### 1. Daily Widget Past-Day Right (Yellow) Bar (`ForecastOverlaySettle.kt`, `DailyHistoryMaintenance.kt`, `DailyHistoryRun.kt`, `PastDayForecastOverlay.kt`)

- **Today (`date == today`):** Unchanged — live up-to-the-minute updates via `SameDayExtremeCutoff` (`06:00` / `16:00`).
- **Past days (`date < today`):**
  - Update `ForecastOverlaySettle.settle` to accept `zone: ZoneId = ZoneId.systemDefault()` and settle each side independently against the 6h-prior cutoff (sharing `AccuracyBreakdown.HIGH_CUTOFF` = `09:00` and `AccuracyBreakdown.LOW_CUTOFF` = `00:00`):
    - **Cutoff `cutoffMs`:**
      - High: `minOf(AccuracyBreakdown.highCutoffMs(date, zone), history.computedHighAt)` when `computedHighAt != null`, else `AccuracyBreakdown.highCutoffMs(date, zone)`. (Equals `09:00` on normal days; also prevents a post-high hindcast on rare midnight-high cold-front days.)
      - Low: `AccuracyBreakdown.lowCutoffMs(date, zone)` (`00:00` local).
    - **8-hour staleness rule (`MAX_PRIOR_AGE_MS = HindcastGuard.hourlyMaxPriorAgeMs`, 8h):**
      1. Find `bestPre` = newest usable same-site row with `fetchedAt <= cutoffMs`. Compute its age at `cutoffMs` using `lastConfirmedAt` clamped to `cutoffMs` (`cutoffMs - minOf(maxOf(lastConfirmedAt, fetchedAt), cutoffMs)`), matching `AccuracyBreakdown` and `SameDayExtremeCutoff`.
      2. If `bestPre != null && priorAgeMs <= 8h` → **pick `bestPre`**.
      3. Otherwise (no pre-cutoff row, or `bestPre` is stale `> 8h` older than `cutoffMs`) → pick the **earliest** usable row fetched after `cutoffMs` that is still pre-extreme (`fetchedAt <= extremeLimit`, where `extremeLimit = computedHighAt ?: 16:00` for high, `computedLowAt ?: 06:00` for low).
      4. If no post-cutoff pre-extreme row exists, fall back to `bestPre` (even if stale) rather than a post-extreme hindcast; if neither exists, keep the row's existing frozen value.
  - **`DailyHistoryRun`:**
    - Remove the `computedHighAt != null || computedLowAt != null` filter in `settlePastForecastOverlays` so forecast-only rows (sources without own actuals) settle to the same 6h-prior rule.
    - Pass `zoneId()` into `DailyHistoryMaintenance.planSettledForecastOverlays`.
    - Also settle **yesterday** (`lookbackDays = 1`) during `afterFetch` (idempotent; writes 0 rows once settled) so yesterday's yellow bar flips cleanly to 6h-prior right after midnight without waiting up to 24h for charging upkeep. Older past days (up to 31 days) automatically re-settle on the next `upkeepIfDue` pass.
  - **`PastDayForecastOverlay` + `DailyColumnBuilder`:**
    - Add optional `highCutoffMs`, `lowCutoffMs`, `maxPriorAgeMs`, and `lastConfirmedAt` parameters to `PastDayForecastOverlay.resolve` so even when a past day has no frozen `daily_history` overlay yet, its live fallback applies the exact same 6h-prior / 8h-stale rule.

### 2. Forecast Comparison Temperature Accuracy Table

- **No change** — stays on its existing 6h-prior rule (`09:00` high / `00:00` low) with no separate 24h view.

### 3. Forecast Comparison Evolution Graph & Today Warning (`ForecastEvolutionCutoff.kt`, `ForecastComparisonViewLogic.kt`, Android + Desktop UI)

- In `ForecastEvolutionCutoff.apply`:
  - Switch the fixed temperature cutoffs from `SameDayExtremeCutoff.HIGH_CUTOFF` (`16:00`) / `LOW_CUTOFF` (`06:00`) to **`AccuracyBreakdown.HIGH_CUTOFF` (`09:00`)** and **`AccuracyBreakdown.LOW_CUTOFF` (`00:00`)**, inclusive (`fetchedAt <= fixedMs && (reachedAt == null || fetchedAt <= reachedAt)`).
  - Applies to **both past days and today** (per decision #3), so cheating hours after `00:00` (low) and `09:00` (high) are never plotted on the temperature evolution curve even when viewing today.
  - Day/night rain-chance evolution points keep their existing `DailyHistoryFreeze.dayWindowOpen` / `nightWindowOpen` windows unchanged.
- **Today warning banner (both platforms, per prompt #5):**
  - Shared visibility helper in `ForecastComparisonViewLogic.shouldShowTodayCutoffWarning(date: LocalDate, today: LocalDate = LocalDate.now()): Boolean = date == today`, using `TemperatureAccuracyTable.cutoffTimeLabels(use24HourClock)` for locale-aware `9am` / `12am` (`09:00` / `00:00`) labels.
  - When viewing today in Forecast Comparison, show a subtle warning banner right above the High Temperature Evolution card (between the legend row and the high-temp graph) on both Android (`activity_forecast_comparison.xml` + `ForecastComparisonActivity.kt`, with localized string resource across `values/strings.xml` and all `values-*/strings.xml` for `LocaleResourceParityTest`) and desktop (`ForecastComparisonWindow.kt`):
    > `"Forecast temperatures may not match the Today bar because updates near the typical extreme hours (after 9am high / 12am low) are ignored."`
  - Hidden on past days and future days.

### 4. Past-Day Hourly Graph & Snapshot Retention (`SettledForecastPick.kt`, `HourlyForecastStitcher.kt`, `HistorySnapshotRetention.kt`)

- **`SettledForecastPick`:**
  - Add `HISTORICAL_LEAD_HOURS = 6L` (`HISTORICAL_LEAD_MS = 6L * 3_600_000L`) and an optional `leadMs: Long = 0L` parameter to `pick` and `backfillOrder`.
  - When `hourMs >= nowMs` (future hour): unchanged (newest fetch first).
  - When `hourMs < nowMs` (started hour): compute `cutoffMs = hourMs - leadMs` and apply the existing `pre` (`<= cutoffMs`, newest-first) vs `post` (`> cutoffMs`, earliest-first) rule with `maxPriorAgeMs` (`8h` via `HindcastGuard.hourlyMaxPriorAgeMs`, or `Long.MAX_VALUE` for rain):
    - On **today** (`leadMs = 0L`): identical to today's behavior (up-to-the-minute until the hour starts, then last pre-hour forecast). `CurrentTemperatureResolver` (which calls `SettledForecastPick.pick` directly with default `leadMs = 0L`) is completely unaffected.
    - On **historical days** (`leadMs = 6h`): picks the newest forecast made `<= hourMs - 6h` if within `8h` of `hourMs - 6h` (i.e. made in `[hourMs - 14h, hourMs - 6h]`); if missing or stale (`> 8h`), falls back to the earliest fetch after `hourMs - 6h` (which naturally prefers late pre-hour forecasts `<= hourMs` before any post-hour hindcast, and gracefully handles already-pruned older history).
- **`HourlyForecastStitcher`:**
  - Add `zone: ZoneId = ZoneId.systemDefault()` to `stitch` and `stitchBySource`.
  - Compute `todayStartMs = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()`.
  - Pass `leadMs = if (time < todayStartMs) SettledForecastPick.HISTORICAL_LEAD_MS else 0L` to both the base and rain `SettledForecastPick.backfillOrder` calls.
  - Because Android (`GraphDataLoader`, `HourlyForecastLoader`, `FullscreenWidgetActivity`) and desktop (`DesktopWeatherDao.getHourlyWithHistory`, `getHourlySettledAllSources`) all read through `HourlyForecastStitcher`, both platforms get identical behavior automatically.
- **`HistorySnapshotRetention`:**
  - In `keepSettledCandidates(rows, hour, into)`, also retain the `6h`-prior settled candidates:
    - newest `madeAt <= hour - SettledForecastPick.HISTORICAL_LEAD_MS`
    - earliest `madeAt > hour - SettledForecastPick.HISTORICAL_LEAD_MS`
  - Runs for both whole rows and every coalesced field (`cloudCover*`, `precipProbability`, `precipAmountMm`), ensuring Android (`HistorySnapshotPruner`) and desktop (`DesktopWeatherDao.pruneHourlyHistorySnapshots`) keep the 6h-prior snapshots for the full 32-day hourly retention window.

### 5. Living Documentation

- Update `arch/daily-history-extremes.md`: document the 6h-prior (`00:00` / `09:00`) + 8h-stale fallback rule for `ForecastOverlaySettle` (and `DailyHistoryRun`'s immediate yesterday settle), and the `00:00` / `09:00` cutoff on `ForecastEvolutionCutoff` (including today).
- Update `arch/data-pruning.md`: document the 6h-prior historical-day `SettledForecastPick` rule and its corresponding retained snapshot keys in `HistorySnapshotRetention` rule 2.

## Verification Plan

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/actuals/ForecastOverlaySettleTest.kt`:
  - Picks `≤ 09:00` high and `≤ 00:00` low when confirmed within 8h of the cutoff, ignoring post-09:00 / post-00:00 cheating fetches.
  - Falls back to earliest post-cutoff (still pre-extreme) fetch when the newest pre-cutoff fetch is `> 8h` older than the cutoff (confirmed > 8h before cutoff).
  - Accepts a row first fetched `> 8h` earlier when `lastConfirmedAt` is within `8h` of the cutoff.
  - Falls back to stale pre-cutoff fetch rather than a post-extreme hindcast when no pre-extreme post-cutoff fetch exists.
  - Caps high cutoff at `computedHighAt` on an early-morning high (`< 09:00`) and settles forecast-only rows (`computedHighAt == null && computedLowAt == null`).
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/ForecastEvolutionCutoffTest.kt`:
  - Trims highs after `09:00` and lows after `00:00` for both past days and today (when `highReachedAt`/`lowReachedAt` are null).
  - Keeps points at exactly `09:00` / `00:00` and preserves day/night rain points past `09:00`.
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/ForecastComparisonTodayWarningTest.kt` & `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopTemperatureAccuracyTableTest.kt` (or a Compose UI test for `ForecastComparisonContent`):
  - Verifies `ForecastComparisonViewLogic.shouldShowTodayCutoffWarning` returns true only for today (false for past and future days) and verifies the warning banner renders on desktop when viewing today and hides on past/future days.
- `app/src/test/java/com/weatherwidget/util/LocaleResourceParityTest.kt` (verified passing with the new localized warning string).
- `shared/src/test/kotlin/com/weatherwidget/data/model/SettledForecastPickTest.kt` & `HourlyForecastStitcherTest.kt`:
  - `leadMs = 6h`: picks newest snapshot `<= hour - 6h` within 8h staleness, falls back to earliest `> hour - 6h` when stale (>8h) or missing.
  - `HourlyForecastStitcher`: uses 6h prior for past-day hours (`time < todayStartMs`), keeps 0h (`<= hour`) for today's elapsed hours, and keeps newest for future hours — across temperature, cloud, and rain.
- `shared/src/test/kotlin/com/weatherwidget/data/local/HistorySnapshotRetentionTest.kt`:
  - Verifies `keptKeys` preserves the newest `madeAt <= hour - 6h` and earliest `madeAt > hour - 6h` (both whole-row and per coalesced field) while still pruning intermediate snapshots.

### New Integration Tests
- `shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/DailyHistoryHostContract.kt` (exercised against real Room SQLite on Android and real JDBC SQLite on desktop):
  - Verifies `DailyHistoryRun.afterFetch` settles yesterday's overlay to 6h-prior immediately, and `settlePastForecastOverlays` settles both actuals-backed and forecast-only past rows with the 8h-stale fallback.
- `shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/StitchedHourlyReadContract.kt` + `HistorySnapshotPrunerTest.kt` (Room) + `DesktopHistoryPruneTest.kt` (desktop SQLite):
  - Persists multiple hourly snapshots across yesterday and today, runs real SQLite pruning, and verifies the past-day hourly read returns the 6h-prior snapshot while today's elapsed hour keeps its pre-hour snapshot.

### Existing Tests Updated
- Update assertions in existing tests pinned to the old extreme-time (`computedHighAt`/`computedLowAt`), `16:00`/`06:00` evolution, or `0h` past-day hourly rules:
  - `shared/src/test/kotlin/com/weatherwidget/shared/actuals/ForecastOverlaySettleTest.kt`
  - `shared/src/test/kotlin/com/weatherwidget/shared/util/PastDayForecastOverlayTest.kt`
  - `shared/src/test/kotlin/com/weatherwidget/shared/graph/ForecastEvolutionCutoffTest.kt`
  - `shared/src/test/kotlin/com/weatherwidget/data/model/HourlyForecastStitcherTest.kt`
  - `shared/src/test/kotlin/com/weatherwidget/shared/history/PreHourForecastSurvivesTest.kt` / `NwsIssuanceTimePriorTest.kt` / `ElapsedHourRecoveryTest.kt` (where test fixtures put hours on a past day)
  - `shared/src/test/kotlin/com/weatherwidget/data/local/HistorySnapshotRetentionTest.kt` / `HistorySnapshotPrunerTest.kt` / `DesktopHistoryPruneTest.kt`

### Runtime & Gate Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live desktop app and Android emulator:
  - Past-day yellow bar matches 6h-prior forecast while today's yellow bar remains live.
  - Forecast Comparison evolution graph cuts off at 9 AM (high) / 12 AM (low) on both past days and today.
  - Past-day hourly graph shows 6h-prior forecasts while today's hourly graph remains live.
