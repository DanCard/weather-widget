# Session Summary: Tomorrow.io Forecast Comparison (`43.1`) vs. Hourly Graph (`42.4`) — Hourly Hindcast Guard `+2 h` Margin

## How to Resume This Session

Run from the repository root:

```bash
cd /home/dcar/projects/weather-widget
agy --resume be7672e4-61c2-484b-b62d-654777dbdc36
```

- **Short form:** `agy -r be7672e4-61c2-484b-b62d-654777dbdc36` (or `agy --continue` if no newer conversation was started).
- **Conversation ID:** `be7672e4-61c2-484b-b62d-654777dbdc36`
- **Transcript:** `~/.gemini/antigravity-cli/brain/be7672e4-61c2-484b-b62d-654777dbdc36/.system_generated/logs/transcript.jsonl`
- **Current workspace state:** Changes are tested and deployed to desktop + emulator + Pixel 7 Pro, **not yet committed** (`git status` shows 6 modified files plus this summary). Fold-4 was not connected over ADB during `installDebug`, so reconnect Fold-4 and run `./gradlew installDebug` (or `./scripts/staggered-tests.sh --install`) when ready to deploy there, and run `commit` when ready to commit.

## User Prompts

1. `Desktop: tomorrow.io api : low on "Forecast comparison" says 43.1, but low on hourly temperature graph says 42.4.`
2. `Would adding the hindcast guard to hourly temperature graph resolve the issue?`
3. `I don't understand: There are different temperatures reported on "Forecast Comparison" and temperature graph.  Which one has to change to match the other?`
4. `How about not allowing stuff to slip in?`
5. `Can we disallow slip in if reading is within 8 hours of extreme?`
6. `8 h.  Would that fix the issue on Fold-4 also?`
7. `summarize at very high level what the changes are`
8. `I don't want that change.  I just didn't want allowed slip in if prior forecast was within 8 hours.`
9. `I only want the slip in code changed.  What value does it allow for slip in?  I want that increased to 8 hours.`
10. `No, add a separate constant`
11. `What do you think of instead of HindcastGuard.HOURLY_MAX_PRIOR_AGE_HOURS = 8 use`
    `HindcastGuard.HOURLY_MAX_PRIOR_AGE_HOURS = DEFAULT_MAX_PRIOR_AGE_HOURS + 2 ?`
12. `2`
13. `Write a session summary, and focus on your analysis to summaries/ dir`
14. `The goal is to allow less slip in.  Does this change do that or does it do something else?`
15. `Why 6 hours: I want to evaluate forecasts, not very near forecasts.  In other words changing the forecast`
    `  at 4 am for a low a couple of hours later seems like cheeting.`
    `  Why 8 hours: There was a problem if there wasn't a recent forecast, the cheeting forecast wasn't used.  So`
    `  instead of using a very stale forecast might be better to use the cheet forecast instead.`
    `Does this change do that?`
16. `What do you recommend?`
17. `write a session summary to summaries/ dir.  Include instructions how to resume this session.  Append the summary with "-neon".  You can delete prior summary if you want.`

## Analysis

### 1. Live Runtime & Database Evidence (2026-12-10, Mountain View, CA)

Querying `~/.local/share/weather-widget/weather.db`, `~/.config/weather-widget/config.json`, and `~/.local/state/weather-widget/autostart-20261210-110243.log` revealed exact values to two decimal places:

- **Fetches on 2026-12-10:** Tomorrow.io fetched at **`00:03:17`**, stayed quiet overnight on the normal `10 h` background cadence (`FETCH_PLAN every=10h`), then fetched again at **`08:42:20`** and **`11:03:03`**.
- **Stored daily `forecasts` rows for `2026-12-10`:**
  - `00:03:17`: `highTemp = 56.34`, `lowTemp = 43.11`, `hindcastLowTemp = NULL`
  - `08:42:20`: `highTemp = 55.40`, `lowTemp = 43.11`, `hindcastLowTemp = 42.35`
  - `11:03:03`: `highTemp = 54.46`, `lowTemp = 43.11`, `hindcastLowTemp = 42.35`
- **Stored `hourly_forecasts` rows for `2026-12-10` (morning hours):**

| Local hour | `00:03:17` fetch | Age at hour start | `08:42:20` hindcast | `11:03:03` hindcast | Picked under `6 h` guard |
|---|---:|---:|---:|---:|---|
| `05:00` | `43.90` | `4.95 h` | `42.08` | `42.08` | `43.90` (pre-hour, ≤ 6 h) |
| `06:00` | `43.45` | `5.95 h` | `42.67` | `42.67` | `43.45` (pre-hour, ≤ 6 h) |
| **`07:00`** | **`43.11`** | **`6.95 h`** | **`42.35`** | **`42.35`** | **`42.35` (hindcast, > 6 h)** |
| `08:00` | `43.29` | `7.95 h` | `42.73` | `42.73` | `42.73` (hindcast, > 6 h) |

- **Live log confirmation:**
  - `app_logs`: `08:42:20 SNAPSHOT_SKIP_HINDCAST date=2026-12-10 source=TOMORROW_IO froze=low kept=43.11 sent=42.35 reason=FRESH_PRIOR prior_age_h=5.9`
  - Desktop console log: `11:24:00.023 V/TempLabelResolver: LabelAccepted: displayed="42.4" t=07:00 role=LOW reason=EXTREMA provenance=SMOOTHED_FORECAST val=42.35 idx=44`

### 2. Root Cause: Same `6 h` Threshold Evaluated Against Two Different Clocks

Both Forecast Comparison and the hourly temperature graph already used `HindcastGuard` (`DEFAULT_MAX_PRIOR_AGE_HOURS = 6`, not overridden in `config.json`):

1. **Forecast Comparison (`43.1`)** reads `forecasts.lowTemp` through `DaySourceComparison` → `DailyColumnBuilder`. On write, `SameDayExtremeCutoff.settle()` checks prior age against the fixed daily low cutoff **`06:00`**:
   - `06:00:00 − 00:03:17 = 5.95 h ≤ 6.0 h` → `FRESH_PRIOR`.
   - `DailyForecastWrite` held **`43.11`** (`43.1`) and stored the `08:42` revision (`42.35`) in `hindcastLowTemp`.
2. **Hourly temperature graph (`42.4`)** reads stitched hourly rows from `HourlyForecastStitcher` → `SettledForecastPick.backfillOrder()`, which checks prior age against **each hour's own start time**:
   - The guard *was* already active on the hourly graph — it blocked `08:42`'s `42.08` (`42.1`) at `05:00` (`4.95 h`) and `42.67` at `06:00` (`5.95 h`).
   - Winter sunrise in December California is ~07:15 AM, so Tomorrow.io's diurnal low occurred at **`07:00`** (its `00:03` forecast predicted `43.11` at `07:00`, matching its `1d` daily low identically).
   - At `07:00`, `07:00:00 − 00:03:17 = 6.95 h > 6.0 h` → treated as stale, so `SettledForecastPick` replaced `43.11` with the earliest post-hour hindcast from `08:42:20`: **`42.35`** (`42.4`).

Thus **`43.1`** was the real pre-sunrise forecast and **`42.4`** was a post-sunrise hindcast that slipped through the `6 h` boundary at `07:00`.

### 3. Cross-Source and 14-Day Historical Scope

Checking all 7 visible sources on `2026-12-10` in `weather.db` showed the exact same split hit **three** providers that morning:

| Source | Daily `lowTemp` (Forecast Comparison) | Hourly stitched min (Temperature Graph) | Age at `06:00` / `07:00` |
|---|---:|---:|---|
| `TOMORROW_IO` | `43.11` (`43.1`) | `42.35` (`42.4`) @ `07:00` | `5.95 h` / `6.95 h` |
| `OPEN_METEO` | `42.50` (`42.5`) | `39.80` (`39.8`) @ `07:00` | `5.94 h` / `6.94 h` |
| `WEATHER_API` | `44.10` (`44.1`) | `43.80` (`43.8`) @ `07:00` | `5.95 h` / `6.95 h` |

Inspecting the trailing 14 days of `TOMORROW_IO` pre-`07:00` fetches in `weather.db` (all other days had fetches ≤ `5.3 h` before `07:00`):

| Date | Last pre-`07:00` fetch | Age at `06:00` | Age at `07:00` | At `6 h` | At `8 h` | At `12 h` |
|---|---|---:|---:|---|---|---|
| `2026-12-10` | `00:03` | `5.95 h` | `6.95 h` | **split** | blocked | blocked |
| `2026-12-09` | `23:58` | `6.02 h` | `7.02 h` | hindcast | blocked | blocked |
| `2026-11-30` | `23:09` | `6.85 h` | `7.85 h` | hindcast | blocked | blocked |
| `2026-11-29` | `20:28` | `9.52 h` | `10.52 h` | hindcast | hindcast (both) | blocked |
| `2026-11-28` | `00:02` | `5.95 h` | `6.95 h` | **split** | blocked | blocked |

Afternoon highs (`15:00` / `16:00`) over the same 14 days never exceeded `4.95 h` prior age.

### 4. Clarifying the Two Different `6 h` Rules & Recommendation

Late in the discussion, we clarified two distinct `6 h` rules that serve separate purposes:

1. **Minimum lead-time cutoff (`AccuracyBreakdown.kt`, `LEAD_TIME_HOURS = 6`) — "no 4 AM cheating":**
   - Lives in the **30-day Temperature Accuracy Table** (`00:00` for lows, `09:00` for highs).
   - Prevents near-term fetches (e.g., 4 AM for a 6 AM low, or 1 PM for a 3 PM high) from gaming accuracy scores.
   - Does **not** freeze live views.
2. **Maximum prior-staleness cutoff (`HindcastGuard`, `SameDayExtremeCutoff`, `SettledForecastPick`) — "fall back to hindcast only when prior is too stale":**
   - Lives on the **live hourly graph**, **daily view**, and **Forecast Comparison "All sources" table**.
   - Before an hour/cutoff starts, fresher forecasts (including 4 AM) update normally so the live widget stays accurate.
   - After an hour/cutoff starts, hindcasts are blocked as long as a pre-period prior exists within the staleness cap (`6 h` daily, now `slider + 2 h = 8 h` hourly); only if the prior is older than that cap (or missing) does the first post-period hindcast stand in.

**Recommendation:** Keep these two responsibilities separate as deployed — live views update until the period starts and use the `6 h` daily / `+2 h` (`8 h`) hourly hindcast guard, while the 30-day Temperature Accuracy Table keeps its strict 6 h lead-time rule (`00:00` / `09:00`). Because normal overnight cadence is `10 h`, if `22:00`–`23:00` fetches occasionally trigger morning fallbacks, raising the Settings slider from `6 h` to `8 h` or `10 h` will automatically keep hourly `2 h` ahead (`10 h` or `12 h`) without splitting from Forecast Comparison.

### 5. Design Decision: Separate `+2 h` Hourly Margin (`HOURLY_EXTRA_PRIOR_AGE_HOURS`)

Because daily's fixed `LOW_CUTOFF` is **`06:00`** while winter morning lows occur around **`07:00`–`08:00`** (up to 2 hours later), any fetch within `T` hours of `06:00` is up to `T + 2 h` old by `08:00`.

Rather than raising `DEFAULT_MAX_PRIOR_AGE_HOURS` (`6 h`), we added `HOURLY_EXTRA_PRIOR_AGE_HOURS = 2` and computed:

```kotlin
val hourlyMaxPriorAgeMs: Long
    get() = if (enabled) maxPriorAgeMs + HOURLY_EXTRA_PRIOR_AGE_HOURS * HOUR_MS else 0L
```

- At default `6 h` slider: daily keeps `6 h` (`00:00` → `06:00`), hourly gets `6 + 2 = 8 h` (`00:00` → `08:00`).
- At any other non-zero slider setting (e.g. `10 h`): the `+2 h` margin tracks automatically (`12 h`).
- At `0 h` (Off): both daily and hourly disable the guard (`0L`).
- Shared in `:shared`, so desktop and Android (including Fold-4, even if its Settings slider is persisted at `6 h`) behave identically.

## Summary of Changes

1. **[HindcastGuard.kt](../shared/src/main/kotlin/com/weatherwidget/data/model/HindcastGuard.kt)**:
   - Kept `DEFAULT_MAX_PRIOR_AGE_HOURS = 6` unchanged; added `HOURLY_EXTRA_PRIOR_AGE_HOURS = 2` and `hourlyMaxPriorAgeMs` (`maxPriorAgeMs + 2 h` while enabled, `0L` when off).
2. **[SettledForecastPick.kt](../shared/src/main/kotlin/com/weatherwidget/data/model/SettledForecastPick.kt)**:
   - Switched default `maxPriorAgeMs` on `pick` and `backfillOrder` from `HindcastGuard.maxPriorAgeMs` to `HindcastGuard.hourlyMaxPriorAgeMs`.
3. **Tests**:
   - **[HourlyForecastStitcherTest.kt](../shared/src/test/kotlin/com/weatherwidget/data/model/HourlyForecastStitcherTest.kt)**: Added regression test replaying `2026-12-10` Tomorrow.io (`00:03` `43.11` vs `08:42` `42.35` at `07:00`), verifying daily stays `6 h`, hourly uses `8 h` (`43.11` kept), non-default slider (`10 h`) yields `12 h`, and `0 h` yields `0`.
   - **[ElapsedHourRecoveryTest.kt](../shared/src/test/kotlin/com/weatherwidget/shared/history/ElapsedHourRecoveryTest.kt)** & **[StitchedHourlyReadContract.kt](../shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/StitchedHourlyReadContract.kt)**: Updated stale-boundary fixtures from the old `6 h` hourly cutoff to the new `8 h` hourly cutoff (verified on both desktop SQLite and Android Room).
4. **[forecast-and-observation-cadence.md](../arch/forecast-and-observation-cadence.md)**:
   - Documented `HindcastGuard.hourlyMaxPriorAgeMs` (`slider + HOURLY_EXTRA_PRIOR_AGE_HOURS = 2 h`, 8 h by default) under *Started hours and stale forecasts*.

## Verification

- Full cross-platform gate + deploy (`./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`):
  - **7,819 JVM unit tests passed** (3,922 shared, 1,091 desktop, 896 short, 301 medium, 1,583 long, 26 localization; 1 unrelated skipped) in 71 s.
  - **133/133 emulator tests passed** on `Generic_Foldable_API36` in 43 s.
  - **Dex budget:** 0 of 31,724 `com.weatherwidget` methods over limit.
  - **Android install:** `installDebug` installed on 2 connected targets (emulator + Pixel 7 Pro; Fold-4 was not attached over ADB).
  - **Desktop deploy:** `:desktop:createDistributable` built and restarted cleanly (`Window shown.`).
