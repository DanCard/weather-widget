# Fold-4 OWM missing "yesterday's forecast" bars on daily forecast view

Date: 2026-12-04
Device: Galaxy Z Fold 4 (`RFCT70G352Y`, `SM_F936U1`), `versionCode=26120301`, widget `392` (`OPEN_WEATHER_MAP`, `show_future_prior_forecast=true`, Mountain View `37.417, -122.089`)

## User Prompts

1. `fold-4 : I'm surprised OWM is missing yesterday forecast bars on daily forecast view.  I thought we fetched yesterday's forecast several times yesterday.  Am I mistaken?`
2. `write session summary to notes/ dir`

## Summary

The user was **not** mistaken: `fold-4` fetched `OPEN_WEATHER_MAP` 5 times on Thu 2026-12-03 (`13:57`, `16:36`, `18:59`, `21:02`, and `22:04` PST, all `ok=true`). The missing and dashed prior-forecast bars at Fri 2026-12-04 `05:45` PST were expected behavior caused by a **33-hour gap** when OWM was disabled, combined with the **24-hour lookback cutoff** for future days.

## Evidence from `fold-4`

### 1. OWM fetch timeline (`app_logs` `FORECAST_FETCH` & `SOURCE_FETCH_GATE`)

1. `2026-12-02 00:00:11` — `FORECAST_FETCH source=OPEN_WEATHER_MAP ok=true`
2. `2026-12-02 04:42:37` — `FORECAST_FETCH source=OPEN_WEATHER_MAP ok=true`
3. `2026-12-02 04:48:04` — `SOURCE_FETCH_GATE` dropped `OPEN_WEATHER_MAP` (`on=NWS,WEATHER_API,OPEN_METEO,SILURIAN`)
4. **33-hour gap** with no OWM fetches (`2026-12-02 04:42:37` → `2026-12-03 13:57:04`)
5. `2026-12-03 13:57:04` — `SOURCE_FETCH_GATE` re-enabled `OPEN_WEATHER_MAP`, followed by 5 successful fetches (`13:57:04`, `16:36:07`, `18:59:13`, `21:02:17`, `22:04:25`)
6. `2026-12-04 05:42:54` — `FORECAST_FETCH source=OPEN_WEATHER_MAP ok=true`

### 2. Why yesterday's 5 fetches did not qualify at `05:45`

- Future columns draw the opt-in "forecast from 24 h ago" bar via `PriorDayForecast.selectAsOf` (`shared/src/main/kotlin/com/weatherwidget/shared/util/PriorDayForecast.kt`), which picks the newest row with `fetchedAt < now - 24h` and has **no fallback** to newer fetches.
- At `2026-12-04 05:45` PST, `now - 24h` was **`2026-12-03 05:45` PST** — 8 hours before yesterday's first OWM fetch (`13:57`).
- Because OWM is a 5-day forecast, `2026-12-07` and `2026-12-08` were first seen at `2026-12-03 13:57` and had zero rows before `2026-12-03 05:45`.
- Logcat (`DailyViewLogic: prepareGraphDays`) confirmed all DB rows for OWM (`older=11, 15, 14, 12, 7, 3, 5, 0, 0, 0` for Dec 2–11) were passed into `DailyColumnBuilder.build`; there was no missing-snapshot query bug.

### 3. Column-by-column state on widget `392` (`OPEN_WEATHER_MAP`) at `2026-12-04 05:45`

| Column | Prior bar | Source fetch / reason |
|---|---|---|
| Wed Dec 2 (past) | Solid (`60.2 / 55.3`) | Frozen in `daily_history` |
| Thu Dec 3 (past) | Solid (`57.5 / 53.6`) | Frozen in `daily_history` |
| Fri Dec 4 (today) | Dashed (`58.0 / 52.0`) | High from `Dec 3 13:57` (< 16:00 cutoff); low from `Dec 2 04:42` (> 24h before `Dec 3 06:00` low cutoff → stale/dashed) |
| Sat Dec 5 (future) | Dashed (`58.1 / 49.0`) | Newest row before `Dec 3 05:45` is `Dec 2 04:42` (> 24h stale) |
| Sun Dec 6 (future) | Dashed (`55.3 / 46.4`) | Newest row before `Dec 3 05:45` is `Dec 2 04:42` (> 24h stale) |
| Mon Dec 7 (future) | Missing | First seen `Dec 3 13:57` (after `Dec 3 05:45` cutoff) |
| Tue Dec 8 (future) | Missing | First seen `Dec 3 13:57` (after `Dec 3 05:45` cutoff) |
| Wed Dec 9–Fri Dec 11 | None | Beyond OWM's 5-day horizon (`Generic` climate-normal filler) |

In contrast, `SILURIAN` (fetched `Dec 2 16:59`) and `NWS` (fetched `Dec 3 01:36`) stayed enabled through Dec 2–3, so both had rows within 24h of `Dec 3 05:45` and rendered solid prior bars across their forecast horizons.

## Resolution / Conclusion

No bug and no code changes needed. At `2026-12-04 13:57` PST, `now - 24h` crosses yesterday's `13:57` OWM fetch, automatically restoring solid prior bars on Sat Dec 5–Tue Dec 8.
