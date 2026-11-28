# Google forecast/hours: skip pages 2–8 when the daily forecast is unchanged

Status: proposed, awaiting approval (2026-11-28). Google only (`tightSharedQuota`). Replaces the rejected
[page-1-only check](261128-google-hour-pages-page1-check-for-long-fetches.md).

## In plain terms

- Every Google fetch costs 10 calls: 8 hourly pages (one per day of the 8-day hourly forecast), 1 daily
  forecast (all 10 days in one call), and 1 current conditions.
- The daily call already tells us whether days 2–8 moved. If none of them moved, and the next 24 hours
  (page 1) did not move either, the stored hourly forecast for days 2–8 is still right, so pages 2–8
  are skipped. Cost: **3 calls instead of 10**.
- If anything moved, or the stored days 2–8 are more than 24 hours old, all 8 pages are fetched as today.
- Unlike the rejected page-1 check, a change in a later day always triggers the full download. The user
  saw that often, and the data confirmed it: 30% of fetches had day 1 unchanged but later days changed.

## Review answers (2026-11-28)

1. **Google only or all APIs?** User: "I think it should be for all." Calls per fetch on desktop over
   the last 7 days (`api_usage_stats`): Google 10 (8 hour pages + days + current), NWS ≈ 3–4 (points,
   raw grid with the hourly data, daily periods), Silurian 2 (hourly + daily), OpenWeatherMap 2 (current
   + forecast, which carries both), Tomorrow.io 1, WeatherAPI 1, Open-Meteo 1. Skipping hourly saves
   only where hourly is its own request, and only matters where the quota binds. Quota refusals since
   `api_usage_stats` began: Google 25 of 3,044; every other source 0. User: "only google is metered
   heavily. The other APIs never complain about too much usage on free tier." **Decision: Google only.**
   It is gated on `WeatherSource.tightSharedQuota` (Google alone, added 2026-11-28 for the 4 h viewing
   limit), so a provider that starts refusing could join by flipping its flag. NWS and Silurian stay out:
   skipping their hourly request would only add staleness, for no quota saved.
2. **Days 2–8, why not 1–8?** The next 24 h are always fetched as page 1, which is also the check, so
   comparing day 1's daily row would only add fetches. Page 1 ends partway through tomorrow, so the
   daily comparison covers **every day not wholly inside page 1** (tomorrow through the end of the
   hourly horizon). Skipping page 1 as well (2 calls) would leave today's hourly curve unchecked.
3. **Limit Open-Meteo and others to 8 days?** No: every other source returns all its days in one
   request, so fewer days saves nothing. Google's hourly (charged per 24 h) is already 192 h.
4. **Ceiling 12 h → 24 h** (user). A skip happens only when the daily forecast says the later days did
   not move, so the stored hourly agrees with fresh daily numbers. On the 10 h cadence, 24 h lets two
   unchanged fetches in a row skip instead of one. Risk: a shift in timing within a later day
   (afternoon → evening rain) that the daily numbers do not show.

## Evidence

- Billing off → `ForecastHoursQueriesPerDay` capped at 100. 2026-11-27 used 101: desktop 49, Pixel 20,
  tablet emulator 32. Every fetch was `pages=8 reason=no_stored_hours_given hours=192`.
- Desktop `forecasts` (Google, 200 fetches since 2026-10-29): nothing in days 0–7 changed (≥ 1 °F high/low
  or ≥ 10 pts rain) on **24%** of fetches. Those are the fetches this saves on: about 7 × 24% ≈ **17% of
  Google calls**. That is an upper bound: page 1 must also be unchanged.

## Design (Claude's proposal)

1. `GoogleWeatherApi.getForecast`: request `forecast/days` and hours page 1 in parallel, as today.
   After both return, decide whether to follow the page token (pages 2–8):
   - fetch the rest when page 1 changed (existing `GoogleHourPaging` tolerances), **or** any day not
     wholly inside page 1, through the end of the hourly horizon, changed against the stored daily row,
     **or** the stored hourly tail is short or older than 24 h (`tail_short` / `tail_old`;
     `MAX_TAIL_AGE_MS` and `HORIZON_SLACK_MS` 12 h → 24 h);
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

## No new column (user asked, 2026-11-28)

"Do we need a column like an 'unchanged, didn't download' timestamp so it doesn't keep redownloading?"
No. A skip-fetch is a successful fetch:

- Due-ness reads the per-site fetch marker and last-success time, which a skip-fetch stamps as usual.
  The daily rows and page-1 hours are rewritten with `fetchedAt = now`. The viewing limit, switch limit
  and background cadence all see a fresh fetch, so nothing comes due early or retries.
- Days 2–8 keep their old `fetchedAt`. That is what the 24 h ceiling reads (newest stamp in the tail).
  The 2026-10-07 page-1 design used the same signal with no column.
- `StaleForecastSpans` dims only started hours whose row is > 3 h old. Every fetch rewrites the next
  24 h, so an hour is fresh before it starts.
- `CurrentTemperatureResolver` reads only the newest run's rows near now, which are page-1 hours.

A column would only be needed if a reader had to tell "downloaded, unchanged" from "not downloaded".
None does.

## Open questions for the user

- ~~Should the condition text count as a change?~~ Yes (user, 2026-11-28): "If the condition changes
  that suggests the rain chance changed or cloud cover changed, so I would fetch if just the condition
  changed." A different daily condition on any compared day fetches pages 2–8, as step 2 says.
- ~~Is 12 h the right ceiling?~~ 24 h (user, 2026-11-28).

## Tests

- `GoogleHourPagingTest`: unchanged days + unchanged page 1 → stop; one later day moved 1 °F → fetch;
  rain chance +10 → fetch; a day missing from storage → fetch; tail 20 h old → stop; tail 25 h old → fetch;
  a change to a day wholly inside page 1 alone → stop.
- Integration (must fail on today's code, which always takes 8 pages): `SourceFetchTable` + real
  `GoogleWeatherApi` on a Ktor MockEngine that counts requests, with the Room host (Robolectric) and the
  desktop SQLite host holding stored 192 h hours and 10 daily rows. Unchanged reply → 1 `forecast/hours`
  request; reply with day 5's high +2 °F → 8.
- Host contract tests for `storedGoogleDays` on both hosts (newest row per day, site-matched).
- No redownload loop: after a skip-fetch, the source is not due again until its cadence (fetch marker
  stamped), and a second fetch 1 h later with unchanged replies again takes 1 page. A third, 25 h after
  the last full download, takes 8 (`tail_old`).

## Docs

- `arch/forecast-and-observation-cadence.md`: Google calls per fetch and when pages 2–8 are skipped.

## Verification

- Desktop and Pixel after install: `GOOGLE_HOURS_PAGES` lines over a day, the share of `pages=1`, and
  `scripts/google_usage_today.py` totals compared with 2026-11-27.
