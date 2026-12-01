# Future-day "forecast from 24 h ago" bar: no 48 h age limit

User, 2026-11-30: emulator showed no left bar on any future day. "Should use Nov 27 data then?" → "implement".

## Evidence

- Emulator, 17:20: `futurePrior date=2026-12-01 drawn=false … candidates=5` for every future day.
- Cutoff = now − 24 h = Nov 29 17:20. Every source's newest pre-cutoff row was last confirmed Nov 27
  16:02, 49 h before it. `MAX_PICK_AGE_HOURS = 48` rejected them all. The device fetched nothing
  from Nov 27 16:02 to Nov 30 07:51 (zero `forecasts` rows from any source).

## Change

`PriorDayForecast.selectAsOf` (future days only) keeps the newest row first seen before the cutoff
whatever its age. `isFuturePickStale` already dashes it (confirmed > 24 h before the cutoff).
Past-day `select` / frozen history keep the 48 h limit: it exists so a stale forecast is never frozen,
and the future bar is drawn live and never frozen. Still no fallback to a row fetched after the cutoff.

## Tests / docs

- `PriorDayForecastTest`: a 73 h-old row now qualifies and is dashed; the emulator's Nov 27 → Nov 30
  gap picks 59.0/49.3 (the last pre-gap fetch), not the 75.7/56.3 outlier three minutes earlier.
- Emulator: after install, the future columns draw dashed bars (`futurePrior … drawn=true stale=true`).
- `arch/ARCHITECTURE.md` daily left-bar anchors.
