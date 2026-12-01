# Forecast Comparison: today's high line from 2pm, rising with the temperature

User, 2026-11-30: "Change it so red bar draws after 2 pm and changes if the temperature rises."

## Evidence

1. The red "Location actual" line on **High forecast evolution** is gated by
   `ForecastComparisonViewLogic.locationActuals` →
   `DailyDayValueResolver.isHighSettled(now.hour)`, i.e. `ACTUAL_HIGH_CUTOFF_HOUR = 17` (5pm).
2. Desktop log, 2026-11-30: the window was loaded at 16:59:47 (`HISTORY_TODAY_ACTUALS … high=null`) and
   still had no line at 17:02. It only appeared after a day step forced a reload
   (17:01:47 `high=62.59`). **The cutoff hour is only checked when the screen loads. Nothing reloads
   the screen when the hour passes.**
3. `ACTUAL_HIGH_CUTOFF_HOUR` also decides when the widget's today column switches its printed high
   from forecast to actual (`DailyDayValueResolver.solidHigh/…`). That is a different rule and
   **stays at 5pm**: the request is scoped to this screen.
4. Rising high: `daily_history.computedHighTemp` for today is rewritten by `DailyBlendRecomputeRun`
   as observations arrive (today 62.59° @ 11:05, row updated 13:42). That write does **not** bump
   `StoredDataVersion` (only forecast persist, current conditions, radar and climate normals do), so
   Android's `StoredDataSeen.reloads()` doesn't fire on it. The screen picks up a new high only
   when something unrelated reloads it. Desktop's UI reloads on the daemon's `notifyDataUpdated()`.
   Whether that fires after the blend write is unverified. Step 4 confirms it with logging first.

## Fix

1. **Shared rule (`ForecastComparisonViewLogic`).** Add `TODAY_HIGH_LINE_HOUR = 14`. Today's high
   row is shown when `now.hour >= 14` (instead of `isHighSettled`). Its value is the row's current
   `computedHighTemp`, so it rises as the stored high rises.
2. **Hindcast trimming stays at 5pm (Claude proposal).** Between 2pm and 5pm the high can still
   rise, so a forecast made after the high-so-far isn't yet a hindcast. Pass `highReachedAt`
   to `ForecastEvolutionCutoff` only once `isHighSettled` (5pm), as today. From 2pm to 5pm the line is
   drawn but no points are trimmed. Alternative: trim from 2pm as well (points would come back if
   the high moves later). Say which you prefer.
3. **Reload at the boundary.** A shared `ForecastComparisonViewLogic.nextTodayBoundary(now)` returns
   the next of today's 14:00 / 17:00 (null otherwise). Each screen waits until then and reloads:
   desktop with a `LaunchedEffect` on the viewed day, and Android inside its existing
   `repeatOnLifecycle(RESUMED)` block, so a paused screen does nothing and its resume reload
   catches up. Only while viewing today.
4. **Reload when the high changes.** `DailyBlendRecomputeRun` bumps `StoredDataVersion` when it writes
   any row (shared, so both platforms), and this screen's existing reload paths pick that up. On
   desktop, first log whether the daemon's `notifyDataUpdated()` follows the blend write; add a
   notify after the blend write if it doesn't.
5. **Logging.** `HISTORY_TODAY_ACTUALS` gains `trim=` (true after 5pm) and the boundary reload logs
   `HISTORY_TODAY_BOUNDARY_RELOAD at=14:00|17:00`.

## Tests

- Shared unit tests: 13:59 no line; 14:00 line, no trimming; 16:59 → 17:00 trimming on; row high
  62 → 63 at 15:00 shows 63; `nextTodayBoundary` at 13:00 / 15:00 / 18:00 / past day.
- Integration, shared: `DailyBlendRecomputeRun` writing a higher today row through the real desktop
  SQLite DAO bumps `StoredDataVersion` (and an unchanged reduction doesn't).
- Integration, desktop: comparison window on a real SQLite DB with an injected clock at 14:00, a
  `daily_history` high update followed by a data-updated signal redraws the new value.
- Android Robolectric: the activity on real Room, today's row updated after a version bump, and the
  legend/line shows the new high.

## Docs

`arch/daily-history-extremes.md` §Forecast Comparison: high line from 2pm, rising with the stored high;
trimming from 5pm; screen reloads at the boundary and on blend writes.
