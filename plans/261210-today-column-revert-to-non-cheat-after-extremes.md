# Today Column: Revert Forecast Bar to Non-Cheat After Extremes

## User Prompts

1. ```
   Today column: After the typical extreme low, can we have it revert back to the non cheat forecast?  Similar with the high temp forecast for today.  After the typical high temp is reached, 5 pm? , can we revert to the non cheat high temp forecast?
   ```

## Evidence & Current Behavior

1. **Today's forecast (right/yellow) bar (`DailyColumnBuilder.kt:387-420`):**
   - For past days (`date < today`), the right (yellow) bar uses the 6-hour-prior non-cheating forecast (`≤ 09:00` high / `≤ 00:00` low, with 8-hour staleness fallback via `ForecastOverlaySettle.pickSide`, implemented in `plans/261210-6h-prior-historical-forecasts.md`).
   - For **today** (`date == today`), `DailyColumnBuilder.build` currently keeps the live `forecast.highTemp` / `forecast.lowTemp` all day until midnight, even after today's low has settled in the morning and after today's high has settled at 5 PM (`DailyDayValueResolver.ACTUAL_HIGH_CUTOFF_HOUR = 17`).
2. **Existing today extreme-settled triggers (already shared in `:shared`):**
   - **Low settled:** `TodayLowSettle.decide` (`sunrise + 30 min` when the next 3 h hourly forecast is not falling below `actualLow`, or `09:00` unconditionally when `actualLow != null`). For forecast-only sources (`actualLow == null`), `now.hour >= TodayLowSettle.ABSOLUTE_CUTOFF_HOUR` (`09:00`) marks the morning low passed without reverting prematurely before sunrise.
   - **High settled:** `DailyDayValueResolver.isHighSettled(now.hour)` (`now.hour >= 17`, i.e., **5:00 PM** local) — the exact rule already governing today's headline high label and Forecast Comparison's today high trim.
3. **Today snapshot availability (verified in Android + desktop loaders):**
   - Android (`WidgetDataBundleLoader.fetchForecastSnapshots`, `DailyInteractionRenderer`, `WidgetStartupCoordinator`) calls `getAllForecastsInRange` for `yesterday..future`, passing every stored fetch for today into `DailyColumnBuilder.build`.
   - Desktop (`DesktopWeatherRepository` → `DesktopDailyForecastModel`) and Forecast Comparison's "All sources" table (`DaySourceComparison`) likewise pass all stored fetches for today (`snapshots` + `shownAsSnapshot`).
4. **Live desktop DB check (`~/.local/share/weather-widget/weather.db`, `2026-12-10` at 12:48 PM):**
   - Today's live vs. 6h-prior non-cheat values differ across sources (e.g., Google `55.1°/39.9°` live vs. `56.0°@08:42 / 40.4°` non-cheat; OWM `58.2°/43.4°` live vs. `56.2°@08:41 / 40.4°`; Tomorrow.io `54.1°/43.1°` live vs. `55.4°@08:42 / 41.9°`).

## Proposed Design

Keep the entire rule in `:shared` (`DailyColumnBuilder` + `ForecastOverlaySettle.pickSide`), so Android widgets, the desktop app, and the Forecast Comparison "All sources" table stay 100% consistent with zero platform glue or schema changes.

### 1. Per-Side Revert Rule in `DailyColumnBuilder.build` (`isToday` branch)

- Build `todayCandidates` from `snapshots + listOfNotNull(shownAsSnapshot)` filtered to non-collapsed rows (`!(highTemp != null && lowTemp != null && highTemp == lowTemp)`), matching `ForecastOverlaySettle`.
- **Low revert trigger:** `lowSettled || now.hour >= TodayLowSettle.ABSOLUTE_CUTOFF_HOUR` (sunrise + 30 min once rising, or 09:00 at latest — guarantees the low never reverts while the morning low is still actively falling and `effectiveLowForLabel` is still using `forecastLow`).
  - When triggered, pick the non-cheat low via `ForecastOverlaySettle.pickSide`:
    - `cutoffMs = AccuracyBreakdown.lowCutoffMs(date, zone)` (`00:00` local, 6h before typical 06:00 low)
    - `extremeLimitMs = actual?.computedLowAt ?: SameDayExtremeCutoff.cutoffMs(date, SameDayExtremeCutoff.LOW_CUTOFF, zone)`
    - `maxPriorAgeMs = ForecastOverlaySettle.MAX_PRIOR_AGE_MS` (8 h staleness rule, using `lastConfirmedAt`)
  - Fall back to the live `todayForecastLow` if `pickSide` finds no snapshot (never blanks out today's bar).
- **High revert trigger:** `DailyDayValueResolver.isHighSettled(now.hour)` (**5:00 PM / 17:00** local — matches the existing 5 PM high-settled transition where `effectiveHighForLabel` switches to observed actuals).
  - When triggered, pick the non-cheat high via `ForecastOverlaySettle.pickSide`:
    - `cutoffMs = actual?.computedHighAt?.let { minOf(it, AccuracyBreakdown.highCutoffMs(date, zone)) } ?: AccuracyBreakdown.highCutoffMs(date, zone)` (`09:00` local, capped at `computedHighAt` for early highs)
    - `extremeLimitMs = actual?.computedHighAt ?: SameDayExtremeCutoff.cutoffMs(date, SameDayExtremeCutoff.HIGH_CUTOFF, zone)`
    - `maxPriorAgeMs = ForecastOverlaySettle.MAX_PRIOR_AGE_MS` (8 h staleness rule, using `lastConfirmedAt`)
  - Fall back to the live `todayForecastHigh` if `pickSide` finds no snapshot.
- **Before each trigger:** That side keeps the live up-to-the-minute `todayForecastHigh` / `todayForecastLow`, so today stays actionable while each extreme is still ahead.

### 2. Forecast Comparison Today Warning Banner

- Keep `ForecastComparisonViewLogic.shouldShowTodayCutoffWarning(date)` showing on today (before 5 PM today's high is still live, and after 5 PM a stale >8h prior can still fall back to an earliest post-cutoff fetch on the Today bar while the evolution graph cuts off strictly at 09:00 / 00:00).

### 3. Living Documentation

- Update `arch/daily-history-extremes.md`: document that today's yellow bar reverts per side to the non-cheating 6h-prior forecast (same `ForecastOverlaySettle.pickSide` rule with 8 h staleness fallback) once today's low settles (`TodayLowSettle` / 09:00) and once today's high settles at 17:00 (`DailyDayValueResolver.isHighSettled`).

## Verification Plan

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/daily/DailyColumnTodayNonCheatRevertTest.kt`:
  - Before low settles (e.g. 05:00): today's yellow bar keeps live up-to-the-minute high and low.
  - After low settles (e.g. 10:00, `lowSettled = true`) and before 17:00: today's yellow bar reverts low to 6h-prior (`≤ 00:00`) while keeping live high.
  - At/after 17:00 (`isHighSettled = true`): today's yellow bar reverts both low (`≤ 00:00`) and high (`≤ 09:00`) to non-cheat values.
  - 8h staleness fallback on today: if the pre-cutoff prior is confirmed > 8 h before cutoff, falls back to earliest pre-extreme post-cutoff fetch.
  - Forecast-only source (`actual == null`): reverts low from 09:00 and high from 17:00.
  - No snapshots available: keeps live forecast values rather than blanking the bar.

### New Integration Tests
- `shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/DaySourceComparisonHostContract.kt` (or Room + desktop SQLite integration test via `DesktopDailyForecastModel` / `DailyViewLogic`):
  - End-to-end through real Room SQLite (Android) and real JDBC SQLite (desktop) confirming that today's column keeps live forecast before extreme settlement and reverts low after `TodayLowSettle` / high at 17:00 using persisted `forecasts` snapshots.

### Existing Tests Updated
- Check and update any existing `DailyColumnBuilder` / `DaySourceComparison` / `DesktopDailyForecastModel` / `TodayLowSettleColumnTest` assertions that construct a today column after 09:00 or 17:00 with pre-cutoff snapshots carrying different values from the live row.

### Runtime & Gate Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live desktop app right after restart (currently ~12:50 PM, after low settled and before 5 PM: today's low matches 6h-prior while today's high stays live).
