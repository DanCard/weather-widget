# Observed rain lands in different hours on Android and desktop (routine-minute tie)

User, 2026-11-29 21:09 (MST clock): "Emulator: Two actuals on rain chance graph. Is that expected?"

## Evidence

1. **Gauge reports** (desktop DB, KNUQ 3.8 km, files every 20 min at :15/:35/:55):
   - 19:55 `KNUQ 300255Z … RA BR … RMK AO2 P0011` (0.11 in)
   - 20:55 `KNUQ 300355Z … RMK AO2 P0002` (0.02 in)
2. **Emulator** (logcat 21:08:42, `PrecipGraphRenderer`): `actualRainAmountPlaced "Act .11in"` and
   `"Act .02in"`. The 0.11 in is in the day run (7pm hour) and the 0.02 in in the night run (8pm hour).
3. **Desktop** (screenshot 21:09): a single `Act .13in` in the night run; both reports were filed
   after 8pm. `daily_history` 2026-11-29 NWS: `precipDayMm 0.0, precipNightMm 2.8`.
4. **Root cause:** `ObservedPrecip.reportHours` files a report into the hour of "the routine report
   that closes its period". `routineMinute` is the most common report minute. On desktop's last 6 days
   of KNUQ rows the counts are :15 = 137, :55 = 135, :35 = 128. Desktop picks :15, so 19:55 is
   "after the routine minute" and is filed into 20:00. The emulator's rows tip to :55, which files
   19:55 into 19:00. The answer depends on which rows each device happens to hold, and on
   `maxByOrNull`'s first-wins tie break.
5. **Which is right:** a `P` group totals the hour since the last hourly (routine) report. KNUQ's
   `P` groups only ever appear at :55 (`with_p`: :55 = 2, :15 = 0, :35 = 0), so :55 is the routine
   minute. 0.11 in fell 18:55–19:55, which is the day window, as Android shows.

## Fix *(Claude proposal)*

In `:shared` `ObservedPrecip.routineMinute`:

1. When any of the station's reports carries an hourly precip group (`MetarRemarks.hourlyPrecipMm`
   non-null), the routine minute is the most common minute among those reports.
2. Otherwise keep the most common minute, but break ties toward the latest minute in the hour. A
   routine hourly report closes near the top of the hour (:45–:59), and the choice no longer depends
   on row order.

One shared change; both platforms already call `ObservedPrecip`, which feeds the hourly "Act", the
daily `precipDayMm`/`precipNightMm` recompute, and the rain accuracy list.

## Effects

- Desktop's 2026-11-29 becomes day 0.11 in / night 0.02 in, the same as Android. The stored
  `daily_history` row changes on the next recompute (DailyBlendRecomputeRun, 9 days back).
- `RadarRain.DayNight.yieldingToGauges` stays: radar near 8 pm still yields to gauge rain within an
  hour on the other side. Its doc example is corrected (KNUQ's 19:55 report belongs to the day window).

## Tests

- `ObservedPrecipTest`: KNUQ's real 20-minute pattern with the :15 count higher than :55, and `P`
  groups only at :55. 19:55 `P0011` is filed into 19:00. This fails on the current code.
- A tie test: equal :15/:35/:55 counts and no `P` groups give :55.
- Integration: desktop daily recompute over real SQLite with these rows gives `precipDayMm` 2.8 mm.
  Android's Room recompute host gets the same through the existing contract.
- Live: the desktop rain graph shows "Act .11in" (day) and "Act .02in" (night), as on the emulator.
