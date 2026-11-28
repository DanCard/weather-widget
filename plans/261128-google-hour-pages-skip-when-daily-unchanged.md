# Google forecast/hours: skip all hour pages when the daily forecast is unchanged

Status: implemented (2026-11-28; user: "implement plan"), Room v92 / desktop v44. Google only (`tightSharedQuota`); NWS and Silurian were
added and then removed (user, 2026-11-28: "Remove nws and silurian from the plan"). Replaces the rejected
[page-1-only check](261128-google-hour-pages-page1-check-for-long-fetches.md).

## In plain terms

- Every Google fetch costs 10 calls: 8 hourly pages (one per day of the 8-day hourly forecast), 1 daily
  forecast (all 10 days in one call), and 1 current conditions.
- The daily call already tells us whether any day moved. If no day moved, today included, all 8 hour
  pages are skipped: **2 calls instead of 10**.
- If anything moved, or the stored hours are more than 24 hours old, all 8 pages are fetched as today.
- Unlike the rejected page-1 check, a change in a later day always triggers the full download. The user
  saw that often, and the data confirmed it: 30% of fetches had day 1 unchanged but later days changed.

## Review answers (2026-11-28)

1. **Google only or all APIs?** Google only. Calls per fetch on desktop over the last 7 days
   (`api_usage_stats`): Google 10, NWS 3, Silurian 2, OpenWeatherMap 2, Tomorrow.io 1, WeatherAPI 1,
   Open-Meteo 1. Quota refusals since `api_usage_stats` began: Google 25 of 3,044; every other source 0.
   User: "only google is metered heavily. The other APIs never complain about too much usage on free
   tier." NWS and Silurian were added to the plan and then removed (user, 2026-11-28).
2. **Does Google still fetch page 1 every time?** No (user: "Remove required fetch for page 1"). Page 1
   was the hour-by-hour check of the next 24 h. Without it, the daily comparison starts at today, and the
   skipped hours are confirmed (`confirmedAt`) rather than rewritten.
3. **Does a condition change count?** Yes (user): "If the condition changes that suggests the rain
   chance changed or cloud cover changed, so I would fetch if just the condition changed." See issue 2.
4. **Limit Open-Meteo and others to 8 days?** No: every other source returns all its days in one
   request, so fewer days saves nothing. Google's hourly (charged per 24 h) is already 192 h.
5. **Ceiling 12 h → 24 h** (user). A skip happens only when the daily forecast says no day moved, so the
   stored hours agree with fresh daily numbers. On the 10 h cadence, 24 h lets two unchanged fetches in
   a row skip instead of one.

## Evidence

- Billing off → `ForecastHoursQueriesPerDay` capped at 100. 2026-11-27 used 101: desktop 49, Pixel 20,
  tablet emulator 32. Every fetch was `pages=8 reason=no_stored_hours_given hours=192`.
- Desktop `forecasts`, last 30 days, 202 pairs of consecutive Google fetches ≤ 24 h apart at the same
  site, today through day 7 compared with design step 2's rule: **16 (8%) unchanged**. Each saves
  8 calls, about 8 × 8% ≈ **6% of Google calls**. Ignoring condition changes, 31 (15%) were unchanged
  (about 12%). Measured with a one-off Python query over `forecasts` (not kept in the repo); the
  "first row = today" day split is approximate.

## Design (Claude's proposal)

1. **Rule** (`GoogleHourPaging.decide`, `:shared`, gated on `WeatherSource.tightSharedQuota`). Fetch all
   8 hour pages when:
   - any day from today through the end of the hourly horizon changed against the stored daily row
     (step 2), **or**
   - the stored hours are short of the horizon or older than 24 h (`tail_short` / `tail_old`;
     `MAX_TAIL_AGE_MS` and `HORIZON_SLACK_MS` 12 h → 24 h).

   Otherwise skip them all.
2. **Day comparison** (`GoogleHourPaging.dailyChanged`): per day, high or low ≥ 1 °F, day or night rain
   chance ≥ 10 points, or a different condition. A day missing on either side counts as changed. Reason
   in the log: `daily_changed days=0,5`.
3. **Order** (`GoogleWeatherApi.getForecast`): request `forecast/days` and `currentConditions` first.
   Request `forecast/hours` (page 1, then the page token through page 8) only when the rule says fetch.
4. **Inputs:** `SourceFetchTable.Host` gains `storedGoogleDays(lat, lon)`, the newest daily row per day
   at the site (the same rows the widget draws). `storedGoogleHours` widens to the requested horizon
   (now − 1 h .. now + hoursAhead + 2 h) so `tail_short` measures the whole 192 h. Room and desktop
   SQLite hosts implement both.
5. Drop `storedHours.takeIf { hoursAhead <= FORECAST_HOURS }`. An on-demand day past the stored hours and
   a new site have no stored hours, so they still fetch every page (`tail_short` / `no_cache`).
6. **Log:** `GOOGLE_HOURS_PAGES` keeps one line per fetch: `pages=0 reason=unchanged days=9 tailAgeMin=…`
   or `pages=8 reason=daily_changed days=3,4 …`. The confirmation logs its own line from the shared save
   step, `HOURLY_CONFIRMED source=GOOGLE_WEATHER site=… rows=N` (the API does not know the row count).
7. **`confirmedAt` on the skipped hours** so they do not fade. See
   [the fix for fading hours](#fix-for-fading-hours).

## Fix for fading hours

### When an hour fades

The widget fades a started hour when the newest forecast made before it began is more than 3 h older
than the hour (`StaleForecastSpans.isStale`: `hourMs - madeAt > STALE_AGE_MS`; for Google, `madeAt` is
`fetchedAt`). Every fetch stores its rows as a run of its own (`timestampToGroupPredictions`), and
`SettledForecastPick` gives each started hour the newest run made before it began.

Fading already happens today: the background cadence is 10 h, so with no look in between, hours more
than 3 h after a fetch fade. What keeps the hours the user looks at fresh is the fetch a look starts
(the Google 4 h viewing limit). A skip that writes no hourly rows breaks exactly that case: the user
looks at 2 pm, the fetch skips, and 3 pm and 4 pm still rest on the 6 am run, so they fade.

### The fix: a `confirmedAt` column (user, 2026-11-28)

User: "I don't like fake data. Setting fetchedAt with fake info isn't good. I suggest a new column."
Rejected before it: restamping `fetchedAt`, and writing copies with `fetchedAt = now`. Both claim a
download that never happened.

1. **Schema:** `hourly_forecasts` gains `confirmedAt INTEGER` (nullable): the last time a fetch checked
   this row and judged it unchanged. `fetchedAt` keeps meaning "downloaded at". Room migration
   (`ALTER TABLE … ADD COLUMN`, allowed on `minSdk` SQLite) plus exported schema, and the matching
   desktop SQLite migration. `HourlyForecast` gains `confirmedAt: Long? = null`.
2. **Write:** on a skip, one `UPDATE` per host sets `confirmedAt = now` on the row the widget draws for
   each hour that has not started yet (the newest by `madeAt`, per hour, at the site, Google only).
   Nothing else in the row changes.
3. **Read (only the fade):** `HourlyForecast` gains `currentAt`, the same rule as `madeAt` with the
   latest check in place of the download time: `issuedAt?.coerceAtMost(checkedAt) ?: checkedAt`, where
   `checkedAt = max(fetchedAt, confirmedAt ?: 0)`. For Google (no `issuedAt`) that is the later of
   download and confirmation; every other source has no `confirmedAt`, so its rule is unchanged.
   `rainCurrentAt` is the same over `rainFetchedAt`. `StaleForecastSpans` and its callers (temperature,
   rain and cloud graphs on both platforms) use those in place of `madeAt` / `rainFetchedAt`. Only hours
   that have not started are confirmed, so `confirmedAt` is always from before the hour began.
4. **Readers that stay as they are:**
   - `SettledForecastPick` still picks runs by `madeAt`. The confirmed row is already the newest run, so
     the pick is unchanged.
   - `CurrentTemperatureResolver` keeps reading the newest run. When the forecast did not change, that
     run is the current forecast.
   - Forecast history and accuracy keep the true time: the 6 am forecast stays "made at 6 am", with
     "still current at 2 pm" beside it.
   - The 24 h ceiling (`tail_old`) keeps reading `fetchedAt`, the last real download, so a confirmation
     never postpones a full download.
5. **Other code that copies hourly rows** (`HourlyTableMerge`, `HistorySnapshotRetention`, the
   `HourlyForecastSql` read projections): carry `confirmedAt` where the row is copied, and add it to the
   desktop DAO's `SELECT`s. Check each with `rg confirmedAt`.

## Redownloading needs no column (user asked, 2026-11-28)

"Do we need a column like an 'unchanged, didn't download' timestamp so it doesn't keep redownloading?"
Not for redownloading. A skip-fetch is a successful fetch:

- Due-ness reads the per-site fetch marker and last-success time, which a skip-fetch stamps as usual.
  The daily rows are rewritten with `fetchedAt = now`. The viewing limit, switch limit and background
  cadence all see a fresh fetch, so nothing comes due early or retries.
- Skipped hours keep their old `fetchedAt`. That is what the 24 h ceiling reads. The 2026-10-07 page-1
  design used the same signal with no column.

The `confirmedAt` column above exists for the fade, not for redownloading.

## Issues with the plan (Claude, 2026-11-28)

### 1. Timing shifts within a day go unnoticed for up to 24 h

A skip trusts the daily numbers. If rain moves from 3 pm to 6 pm with the same daily chance, nothing in
the daily row changes, so the hourly graph keeps the old timing until the 24 h ceiling forces a full
download.

### 2. Condition text cuts the savings in half

A different daily condition forces the full download (user's decision). Condition text can flip for
small reasons. With the condition counted, 8% of fetches skip (about 6% of Google calls saved); without
it, 15% (about 12%).

Option: compare a coarse condition group (clear / cloudy / rain / snow / storm), so a small wording change
does not count but "Cloudy" → "Rain" still does.

### 3. Fetches that download get slower

Today `forecast/days` and hours page 1 are requested together. Now page 1 waits for the daily answer.
About 92% of fetches have a change, so they take one extra round trip before the 8 pages, which already
come one after another.

## Open questions for the user

- Issue 2: compare the exact condition text, or a coarse condition group?

## Tests

- `GoogleHourPagingTest`: unchanged days → skip; one day moved 1 °F → fetch; rain chance +10 → fetch;
  a different condition → fetch; a day missing from storage → fetch; a change to today alone → fetch;
  stored hours 20 h old → skip; 25 h old → fetch.
- Integration (must fail on today's code, which always takes 8 pages): `SourceFetchTable` + real
  `GoogleWeatherApi` on a Ktor MockEngine that counts requests, with the Room host (Robolectric) and the
  desktop SQLite host holding stored 192 h hours and 10 daily rows. Unchanged reply → 0 `forecast/hours`
  requests; reply with day 5's high +2 °F → 8. After a skip, the daily rows keep their hourly summaries
  (`DailyHourlySummaries.carryForward`), so the daily bars and rain labels do not change.
- Migration: Room `MigrationTestHelper` and desktop SQLite migration tests on real SQLite; existing rows
  get `confirmedAt = NULL`; `MigrationSqliteCompatGuardTest` passes.
- Confirm (host contract, Room via Robolectric and desktop SQLite): sets `confirmedAt` only on the
  drawn Google row (newest by `madeAt`) of hours not yet started at the site; older runs, started hours,
  other sources, `fetchedAt` and every value stay byte-identical.
- `StaleForecastSpansTest`: `currentAt` uses `confirmedAt` when later than `fetchedAt`; a row with
  `confirmedAt = NULL` fades exactly as today.
- Fading, end to end (must fail without the column): both hosts hold a Google run fetched 8 h ago. Run a
  skip-fetch now and read the stitched hours back: `staleHourStarts` 2 h later is empty for those hours,
  the run's `fetchedAt` is still 8 h ago, and Forecast history still shows it made 8 h ago.
- Host contract tests for `storedGoogleDays` on both hosts (newest row per day, site-matched).
- No redownload loop: after a skip-fetch, the source is not due again until its cadence (fetch marker
  stamped), and a second fetch 1 h later with unchanged replies skips again. A third, 25 h after the
  last full download, takes 8 pages (`tail_old`).

## Docs

- `arch/forecast-and-observation-cadence.md`: Google calls per fetch, when the hour pages are skipped,
  and `confirmedAt` (what sets it, and that only the fade reads it). The schema doc for
  `hourly_forecasts`, if `arch/` has one (`rg hourly_forecasts arch/`).

## Verification

- Desktop and Pixel after install: `GOOGLE_HOURS_PAGES` lines over a day, the share of `pages=0`, and
  `scripts/google_usage_today.py` totals compared with 2026-11-27.
- Widget screenshot after a Google skip, then again 2–3 h later: no dimmed near-term hours (renderer
  `StaleSpanDrawing` log), daily bars and rain labels unchanged.
- `hourly_forecasts` after a skip: no new Google run; the drawn rows of hours not yet started have
  `confirmedAt` ≈ the skip time and their old `fetchedAt`.
