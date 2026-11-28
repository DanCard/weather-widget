# Google forecast/hours: page-1 check for 192 h fetches

Status: proposed, awaiting approval (2026-11-28).

## In plain terms

- **Today:** the widget asks Google for 8 days of hourly forecast. Google sends only one day per
  request, so each fetch costs 8 hourly calls, plus 1 for the daily forecast and 1 for current
  conditions: **10 calls**. At 100 a day, that is about 10 fetches across all devices.
- **The shortcut that already exists (2026-10-07):** download the first day, compare it with what is
  stored, and stop there if it barely changed (within 1 °F, rain chance within 10 points, at most 2
  condition changes). The stored days 2–8 are kept.
- **Why it stopped working:** the shortcut was written for 3-day (72 h) fetches and is switched off
  for anything longer. Since 2026-10-25 every fetch is 8 days (user's request), so it never runs and
  every fetch pays all 8 hourly calls.
- **The fix:** turn the shortcut back on for 8-day fetches. An unchanged forecast costs **3 calls
  instead of 10**. A changed one still downloads all 8 days.
- **Safety net (already there):** if the stored days 2–8 are more than 12 hours old, everything is
  downloaded anyway, so the far days are never more than 12 hours stale.
- **What the user sees:** no difference on the widget.
- **Does not help:** an emulator boot after days off, or a move to a new location. Neither has a
  usable stored forecast, so both still pay the full 10.

## User objection, checked against data (2026-11-28)

User: "I've seen plenty of times when current day doesn't change, but later days do change."

Desktop `forecasts`, Google, 200 fetches since 2026-10-29. Each fetch was compared with the previous
row for the same day, counting a day as changed at ≥ 1 °F high/low or ≥ 10 pts rain:

| today/tomorrow changed | days 2–7 changed | fetches |
|---|---|---|
| no | no | 47 (24%) |
| **no** | **yes** | **60 (30%)** |
| yes | no | 20 (10%) |
| yes | yes | 73 (36%) |

The objection holds. Of the fetches where day 1 looked unchanged, 60 of 107 had later days that did
change. The page-1 check would have kept those days stale for up to 12 h. **The fix as written below
is not acceptable.**

Google's hour pages are a `pageToken` chain, so pages cannot be skipped to reach the changed day only.
Alternatives:
- Use `forecast/days` (already fetched, 1 call, 10 days) as the change detector instead, and skip the
  hour pages only when no day changed. That is never stale beyond the tolerance, but it would only
  have saved on the 24% of fetches where nothing changed (about 17% of Google calls).
- Ask Google for fewer hourly days and draw the far days from the daily rows. This is a design
  decision for the user (it undoes part of the 2026-10-25 "every fetch LONG" request).
- Drop fix 2.

## Evidence

- 2026-11-27 Pacific day: the project hit `ForecastHoursQueriesPerDay` (`quota_limit_value: 100`, 429 at
  23:06 PT). It is capped at 100 because billing on `fun-weather-widget` was disabled at 18:15Z (separate
  issue, user action). Usage: desktop 49 + Pixel 20 + Pixel_Tablet emulator 32 = 101.
- Every Google fetch costs 8 `forecast/hours` pages plus `forecast/days` and `currentConditions`, so 10
  calls. Desktop's last 3 days: 18 of 18 `GOOGLE_HOURS_PAGES` lines are
  `pages=8 reason=no_stored_hours_given hours=192`. The tablet showed the same on all 4 fetches.

## Root cause

- `GoogleWeatherApi.getForecast` passes `storedHours.takeIf { hoursAhead <= FORECAST_HOURS }`
  (from 404d4e4ed, 2026-10-10). At that time only the once-a-day 8-day FULL fetch went past 72 h, and it
  was meant to take every page.
- Since 2026-10-25, every fetch is LONG (192 h) (performance/261025-every-forecast-fetch-long.md).
  So the 2026-10-07 page-1 check ([GoogleHourPaging], plans/261007-google-hours-one-page-and-slower-charger-cadence.md)
  never runs.
- `SourceFetchTable.google` reads stored hours only up to now + 74 h. With the cap removed, a 192 h
  horizon would therefore always end in `tail_short`.

## Fix (proposed by Claude)

1. `GoogleWeatherApi.getForecast`: pass `storedHours` whatever the horizon (drop the `takeIf`).
2. `SourceFetchTable.google`: read stored Google hours over the requested horizon,
   now − 1 h .. now + (hoursAhead + 2) h, instead of the fixed 72 h.
3. Keep `GoogleHourPaging` as it is: 1 °F / 10 pts / >2 conditions; tail ≤ 12 h old; tail end within 12 h
   of the horizon. On the 10 h cadence, a routine fetch whose page 1 is unchanged costs 1 page (3 calls
   in all, down from 10). Forced fetches minutes apart cost the same 1 page. Hours 25–192 are refreshed at
   least every 12 h (`tail_old`).
4. No change to an on-demand day past the stored hours, or to a new site. Those have no stored tail, so
   they get `tail_short` / `no_cache` and fetch every page as they do now.

Expected effect: with mostly unchanged page 1s, a device uses about a third of today's Google calls.

## Tests

- `GoogleHourPaging` unit tests at a 192 h horizon: unchanged with a fresh full tail → 1 page; tail 13 h
  old → all; tail ending at +100 h → all.
- Integration: `SourceFetchTable` + `GoogleWeatherApi` (Ktor MockEngine counting requests) + the host
  contract (Room and desktop SQLite hosts) with stored 192 h Google rows. Assert 1 `forecast/hours`
  request when unchanged and 8 when page 1 changed. Must fail on the current code (it makes 8 either way).

## Docs

- `arch/forecast-and-observation-cadence.md` (or the Google section it links to): Google calls per fetch.
- AGENTS/CLAUDE quota note if it quotes "4–6 requests per fetch".

## Verification

- Desktop + Pixel after install: `GOOGLE_HOURS_PAGES pages=1 reason=unchanged …` on routine fetches, and
  `scripts/google_usage_today.py` totals for a day compared with 2026-11-27.
