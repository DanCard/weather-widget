# Google forecast/hours: skip pages 2–8 when the daily forecast is unchanged

Status: proposed, awaiting approval (2026-11-28). Replaces the rejected
[page-1-only check](261128-google-hour-pages-page1-check-for-long-fetches.md).

## In plain terms

- Every Google fetch costs 10 calls: 8 hourly pages (one per day of the 8-day hourly forecast), 1 daily
  forecast (all 10 days in one call), and 1 current conditions.
- The daily call already tells us whether days 2–8 moved. If none of them moved, and the next 24 hours
  (page 1) did not move either, the stored hourly forecast for days 2–8 is still right, so pages 2–8
  are skipped. Cost: **3 calls instead of 10**.
- If anything moved, or the stored days 2–8 are more than 12 hours old, all 8 pages are fetched as today.
- Unlike the rejected page-1 check, a change in a later day always triggers the full download. The user
  saw that often, and the data confirmed it: 30% of fetches had day 1 unchanged but later days changed.

## Evidence

- Billing off → `ForecastHoursQueriesPerDay` capped at 100. 2026-11-27 used 101: desktop 49, Pixel 20,
  tablet emulator 32. Every fetch was `pages=8 reason=no_stored_hours_given hours=192`.
- Desktop `forecasts` (Google, 200 fetches since 2026-10-29): nothing in days 0–7 changed (≥ 1 °F high/low
  or ≥ 10 pts rain) on **24%** of fetches. Those are the fetches this saves on: about 7 × 24% ≈ **17% of
  Google calls**. That is an upper bound: page 1 must also be unchanged.

## Design (Claude's proposal)

1. `GoogleWeatherApi.getForecast`: request `forecast/days` and hours page 1 in parallel, as today.
   After both return, decide whether to follow the page token (pages 2–8):
   - fetch the rest when page 1 changed (existing `GoogleHourPaging` tolerances), **or** any day from
     tomorrow through the end of the hourly horizon changed against the stored daily row, **or** the
     stored hourly tail is short or older than 12 h (existing `tail_short` / `tail_old`);
   - otherwise stop after page 1.
2. Day comparison (`GoogleHourPaging.dailyChanged`, `:shared`): per day, high or low ≥ 1 °F, day or night
   rain chance ≥ 10 points, or a different condition. A day missing on either side counts as changed.
   Reason in the log: `daily_changed days=2,5`.
3. Inputs: `SourceFetchTable.Host` gains `storedGoogleDays(lat, lon)`, the newest daily row per day at
   the site (the same rows the widget draws). `storedGoogleHours` widens to the requested horizon
   (now − 1 h .. now + hoursAhead + 2 h) so `tail_short` measures the 192 h tail. Room and desktop SQLite
   hosts implement both.
4. Drop `storedHours.takeIf { hoursAhead <= FORECAST_HOURS }`. An on-demand day past the stored hours and
   a new site have no stored tail, so they still fetch every page (`tail_short` / `no_cache`).
5. `GOOGLE_HOURS_PAGES` keeps one line per fetch: `pages=1 reason=unchanged …` or
   `pages=8 reason=daily_changed days=3,4`.

## Open questions for the user

- Should the condition text count as a change, or only temperatures and rain chance? Counting it
  fetches more often but catches "sunny → showers" when the numbers barely move.
- Is 12 h the right ceiling for keeping days 2–8 hourly? It matches the existing safety net.

## Tests

- `GoogleHourPagingTest`: unchanged days + unchanged page 1 → stop; one later day moved 1 °F → fetch;
  rain chance +10 → fetch; a day missing from storage → fetch; tail 13 h old → fetch.
- Integration (must fail on today's code, which always takes 8 pages): `SourceFetchTable` + real
  `GoogleWeatherApi` on a Ktor MockEngine that counts requests, with the Room host (Robolectric) and the
  desktop SQLite host holding stored 192 h hours and 10 daily rows. Unchanged reply → 1 `forecast/hours`
  request; reply with day 5's high +2 °F → 8.
- Host contract tests for `storedGoogleDays` on both hosts (newest row per day, site-matched).

## Docs

- `arch/forecast-and-observation-cadence.md`: Google calls per fetch and when pages 2–8 are skipped.

## Verification

- Desktop and Pixel after install: `GOOGLE_HOURS_PAGES` lines over a day, the share of `pages=1`, and
  `scripts/google_usage_today.py` totals compared with 2026-11-27.
