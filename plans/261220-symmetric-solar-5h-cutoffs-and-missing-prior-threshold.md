# Symmetric Solar 5-Hour Cutoffs (`sunset − 5 h` / `sunrise − 5 h`) & Missing-Prior Threshold

## User Prompts

1. ```
   Fold-7: how does low temperature cutoff time work?
   ```
2. ```
   The sunset high cutoff is wrong.  It should be minus 5 hours
   Sunset and sunrise should work similarly.  -5 hours, unless data is missing before than.  A threshold.  Feel free to propose what the threshold should be.
   ```
3. ```
   Should the threshold be written is 8-5 = +3 hours?
   ```
4. ```
   Oh I see, your plan is better. so it 8+5 = 13 hours.  Sounds good.  What do you think of putting sliders for both the 5 hours and the 8 hours in settings?  Good or bad idea?
   ```
5. ```
   proceed
   ```

## Evidence & Root Cause

1. **Asymmetric high vs. low solar cutoffs (`AccuracyBreakdown.kt`):**
   - Low cutoff is **`sunrise − 5 h`** (fallback `02:00` local = `07:00 − 5 h`).
   - High cutoff was set to **`sunset − 2 h − 5 h` (`sunset − 7 h`)** in `plans/261214-sunset-based-high-cutoff.md` (fallback `10:00` local = `15:00 − 5 h`).
   - On Fold-7 today (`2026-12-20`, Mountain View `37.417, -122.089`): sunrise is `07:18:30` → low cutoff `2:19 AM`; sunset is `16:53:29` → high cutoff is `9:53 AM` instead of `11:53 AM` (`sunset − 5 h`).
   - Removing the extra `2 h` offset makes high and low fully symmetric: **`sunset − 5 h`** for high (fallback `12:00` = `17:00 − 5 h`) and **`sunrise − 5 h`** for low (fallback `02:00` = `07:00 − 5 h`).

   | Location | Dec 20 (winter) | Oct 15 (fall) | Jun 21 (summer) |
   |---|---|---|---|
   | **Mountain View** (`37.4°N`) | `11:53am` / `2:19am` | `1:31pm` / `2:16am` | `3:32pm` / `12:48am` |
   | **Scottsdale** (`33.6°N`) | `12:23pm` / `2:27am` | `12:54pm` / `1:31am` | `2:41pm` / `12:19am` |
   | **Seattle** (`47.6°N`) | `11:20am` / `2:55am` | `1:21pm` / `2:27am` | `4:10pm` / `12:11am` |

2. **Inconsistent missing-prior handling across the four solar-cutoff consumers:**
   - `ForecastOverlaySettle.pickSide` (used by the Daily widget's past-day and today post-settle yellow bar in `DailyColumnBuilder`) already applies an **8-hour** missing/stale-prior threshold (`ForecastOverlaySettle.MAX_PRIOR_AGE_MS = HindcastGuard.hourlyMaxPriorAgeMs = 8 h`), falling back to the earliest pre-extreme post-cutoff fetch when no pre-cutoff fetch was confirmed within 8 h of the cutoff.
   - `SettledForecastPick` (hourly graph started hours) uses the same **8-hour** threshold (`HindcastGuard.hourlyMaxPriorAgeMs`).
   - Meanwhile, all three Forecast Comparison consumers have **no** post-cutoff missing-prior fallback:
     - `ForecastEvolutionCutoff` (High/Low evolution graphs) strictly drops every point after the cutoff even if pre-cutoff data is missing or stale.
     - `DaySourceComparison` ("All sources" table) strictly picks `fetchedAt <= cutoff` with no staleness threshold and no fallback (showing `—` or a multi-day-old forecast).
     - `AccuracyBreakdown.compute` (30-day Temperature Accuracy table) requires `fetchedAt <= cutoff` within 48 h with no post-cutoff fallback.

3. **Empirical threshold analysis from 30 days of live DB data (`2026-11-20` – `2026-12-20`, Fold-7 + Desktop):**
   Age of the newest pre-cutoff fetch before `sunrise − 5 h` (low) and `sunset − 5 h` (high):

   | Device & Side | `n` | Median (`p50`) | `p75` | `p90` | Triggered @ 4 h | Triggered @ 6 h | Triggered @ **8 h** | Triggered @ 12 h |
   |---|---:|---:|---:|---:|---:|---:|---:|---:|
   | **Fold-7 Low** | 208 | `4.0 h` | `6.9 h` | `21.4 h` | 51.9% (54 w/ fb) | 33.7% (39 w/ fb) | **18.8%** (13 w/ fb) | 14.4% (8 w/ fb) |
   | **Fold-7 High** | 208 | `3.1 h` | `6.1 h` | `21.8 h` | 42.3% (48 w/ fb) | 26.9% (23 w/ fb) | **21.6%** (16 w/ fb) | 18.3% (13 w/ fb) |
   | **Desktop Low** | 210 | `2.7 h` | `4.1 h` | `5.6 h` | 25.7% (37 w/ fb) | 8.6% (15 w/ fb) | **7.6%** (14 w/ fb) | 2.9% (4 w/ fb) |
   | **Desktop High** | 210 | `1.7 h` | `3.2 h` | `4.8 h` | 14.3% (21 w/ fb) | 6.2% (5 w/ fb) | **6.2%** (5 w/ fb) | 2.4% (5 w/ fb) |

   - **Proposed threshold: 8 hours** (`HindcastGuard.hourlyMaxPriorAgeMs`).
   - Normal Android overnight Doze routinely creates 4–7 h gaps (e.g., 10 PM fetch before a 2:19 AM cutoff = 3.8 h; 8 PM fetch = 6.3 h). A 3–4 h threshold would trigger on >50% of Fold-7 mornings and a 6 h threshold on 34%.
   - **8 hours** sits cleanly above normal overnight gaps (`p75 = 6.9 h` on Fold-7, `p90 = 5.6 h` on Desktop), triggers only on genuine missed fetches/offline gaps, and **matches the existing 8-hour threshold already used by `ForecastOverlaySettle` and `SettledForecastPick`**, yielding one consistent rule across the entire app.

## Proposed Design

Keep all cutoff math, missing-prior selection, and formatting in `:shared` so Android and desktop stay 100% identical with zero schema/migration changes, zero locale string changes, and no historical DB backfill.

### 1. Symmetric Solar Cutoffs & Solar Extreme Limits (`AccuracyBreakdown.kt` in `:shared`)

- Remove `HIGH_BEFORE_SUNSET_HOURS = 2L`.
- Update `typicalHighInstant(targetDate, lat, lon)` to return `SunPositionUtils.sunsetInstant(targetDate, lat!!, lon!!)` (exact mirror of `typicalLowInstant` = `SunPositionUtils.sunriseInstant`).
- Keep `LEAD_TIME_HOURS = 5L`, so:
  - `highCutoffMs` = **`sunset − 5 h`** (fallback `HIGH_CUTOFF = 12:00` = `17:00 − 5 h`).
  - `lowCutoffMs` = **`sunrise − 5 h`** (fallback `LOW_CUTOFF = 02:00` = `07:00 − 5 h`).
- Update fallback constants symmetrically:
  - `TYPICAL_HIGH_TIME = LocalTime.of(17, 0)` → `HIGH_CUTOFF = LocalTime.of(12, 0)` (matching `SameDayExtremeCutoff.HIGH_CUTOFF = 17:00`).
  - `TYPICAL_LOW_TIME = LocalTime.of(7, 0)` → `LOW_CUTOFF = LocalTime.of(2, 0)` (matching `SameDayExtremeCutoff.LOW_CUTOFF = 07:00`).
- Add symmetric solar extreme-limit helpers on `AccuracyBreakdown`:
  - `highExtremeLimitMs(targetDate, zone, lat, lon, actualHighAt)`: `min(sunset (fallback 17:00), actualHighAt)` (or `sunset` when `actualHighAt` is null/unsettled).
  - `lowExtremeLimitMs(targetDate, zone, lat, lon, actualLowAt)`: `min(sunrise (fallback 07:00), actualLowAt)` (or `sunrise` when `actualLowAt` is null/unsettled).
- Add a single shared `MAX_PRIOR_AGE_MS = HindcastGuard.hourlyMaxPriorAgeMs` (8 h) and shared `pickSide` helper (reusing / consolidating `ForecastOverlaySettle.pickSide` so there is one canonical implementation):
  1. Newest usable row with `fetchedAt <= cutoffMs` if confirmed within **8 h** of `cutoffMs` (`cutoffMs - min(max(lastConfirmedAt, fetchedAt), cutoffMs) <= 8 h`).
  2. Otherwise (missing or stale > 8 h before `cutoffMs`), the **earliest** usable row with `fetchedAt` in `(cutoffMs, extremeLimitMs]`.
  3. Otherwise, the older pre-cutoff row (still capped at `MAX_PICK_AGE_HOURS = 48 h` in `AccuracyBreakdown.compute`, never a post-extreme hindcast).
- Keep `TodayLowSettle` (`sunrise + 30 min` / `09:00`), `DailyDayValueResolver.isHighSettled` (`17:00`), `SameDayExtremeCutoff` (`07:00` / `17:00` write-time guard), and `SettledForecastPick` (`5 h` lead, `8 h` prior age) unchanged.

### 2. Unify All 4 Solar-Cutoff Consumers on the Shared Rule (`:shared`)

1. **`ForecastOverlaySettle` & `PastDayForecastOverlay` & `DailyColumnBuilder`**:
   - Delegate directly to the shared `AccuracyBreakdown` cutoff + extreme-limit + `pickSide(8 h)` helpers.
   - High cutoff moves from `sunset − 7 h` to **`sunset − 5 h`**; high/low extreme limits use `sunset` / `sunrise` (capped at `computedHighAt` / `computedLowAt`, with `17:00` / `07:00` fallbacks).
   - Cap `lowCutoff` at `computedLowAt` when earlier (symmetric with `highCutoff` capped at `computedHighAt`).
2. **`ForecastEvolutionCutoff`** (Forecast Comparison High/Low evolution graphs):
   - In `points(...)` (and `apply(...)` for direct callers), evaluate each side independently using the shared 8-hour missing-prior rule:
     - Compute `highCutoff = min(sunset − 5 h, highReachedAt)` and `highExtremeLimit = highExtremeLimitMs(..., highReachedAt)` (and symmetrically `lowCutoff` / `lowExtremeLimit` using `lowReachedAt`).
     - If a pre-cutoff row exists with `lastConfirmedAt` within **8 h** of `cutoff`: keep points `<= cutoff` (strict, identical to before).
     - Otherwise (missing or stale > 8 h before `cutoff`): if an earliest usable post-cutoff row exists in `(cutoff, extremeLimit]`, extend that side's effective cutoff to that earliest row's `fetchedAt` (so the curve includes the single earliest pre-extreme stand-in and still drops all later fetches).
   - Result: the last plotted point on the evolution graph matches the exact forecast picked by "All sources", Temperature Accuracy, and the widget's settled yellow bar.
3. **`DaySourceComparison`** (Forecast Comparison "All sources" table):
   - Replace `pickStrictPreCutoff` with the shared `pickSide(8 h)` rule using `highCutoff` / `highExtremeLimit` (capping at `computedHighAt` only on past days or after 5 PM `isHighSettled`, as today) and `lowCutoff` / `lowExtremeLimit` (capping at `computedLowAt` only on past days or once `TodayLowSettle` settles today's low).
4. **`AccuracyBreakdown.compute`** (Forecast Comparison 30-day Temperature Accuracy table):
   - Replace `pickBeforeCutoff` with the shared `pickSide(8 h)` rule (passing `baselineRow.computedHighAt` / `computedLowAt` for the extreme cap), keeping the `48 h` ceiling (`MAX_PICK_AGE_HOURS`) on the step-3 stale pre-cutoff fallback so week-old forecasts are never scored.

### 3. UI Labels, KDocs & Living Documentation

- `TemperatureAccuracyTable.cutoffTimeLabels(...)` and `afterHighCutoffLabel(...)` automatically pick up `sunset − 5 h` (e.g., `11:53am` high / `2:19am` low on Dec 20 in Mountain View) for both Android and desktop — no locale string edits needed.
- Update KDocs/comments in `AccuracyBreakdown.kt`, `ForecastOverlaySettle.kt`, `ForecastEvolutionCutoff.kt`, `DaySourceComparison.kt`, `DailyColumnBuilder.kt`, `TemperatureAccuracyTable.kt`, `ForecastComparisonActivity.kt`, and `ForecastComparisonWindow.kt`.
- Update living docs (canonical, deduplicated):
  - `arch/daily-history-extremes.md`: document symmetric `sunset − 5 h` (fallback `12:00`) and `sunrise − 5 h` (fallback `02:00`) cutoffs and the unified **8 h** missing-prior threshold + earliest pre-extreme fallback across all four consumers.
  - `arch/ARCHITECTURE.md`: update Forecast Comparison evolution graph summary from `sunset − 7 h` (`10:00`) to `sunset − 5 h` (`12:00`) with link to `daily-history-extremes.md`.

## Verification Plan

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/stats/AccuracyBreakdownTest.kt`:
  - Verify `typicalHighInstant == sunsetInstant` and `highCutoffMs == sunset − 5 h` across winter/fall/summer and multiple latitudes (Mountain View, Scottsdale, Seattle), plus `12:00` / `02:00` fallbacks for polar Tromsø / null coords.
  - Verify symmetric missing-prior threshold (8 h) on both high and low: fresh prior (`<= 8 h` before cutoff) rejects post-cutoff fetch; missing or stale (`> 8 h` before cutoff) selects earliest pre-extreme (`<= sunset` / `<= sunrise`, capped at settled actual time) post-cutoff fetch and ignores later ones; post-extreme hindcasts are never chosen.
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/ForecastEvolutionCutoffTest.kt`:
  - Verify fresh pre-cutoff row (`<= 8 h` before cutoff, including via `lastConfirmedAt`) drops all post-cutoff points.
  - Verify missing or stale (`> 8 h` before cutoff) row includes the single earliest pre-extreme post-cutoff point and still drops later points and post-extreme hindcasts, symmetrically for both high and low.
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/DaySourceComparisonTest.kt`:
  - Verify fresh prior (`<= 8 h`) blocks post-cutoff updates, while missing/stale (`> 8 h`) falls back to the earliest pre-extreme post-cutoff fetch (and never a post-extreme hindcast) on both high and low.

### New Integration Tests
- `shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/DaySourceComparisonHostContract.kt` (real Android Room SQLite + real Desktop JDBC SQLite):
  - Verify both fresh-prior (`<= 8 h` before `sunset − 5 h` / `sunrise − 5 h`) and missing/stale-prior (`> 8 h` gap with pre-extreme post-cutoff fetch) scenarios end-to-end across both real SQLite hosts.
- `app/src/test/java/com/weatherwidget/stats/AccuracyCalculatorIntegrationTest.kt` & `shared/src/test/kotlin/com/weatherwidget/data/local/desktop/DesktopAccuracyTest.kt`:
  - Verify real SQLite accuracy scoring with `sunset − 5 h` high cutoff and 8-hour missing-prior post-cutoff fallback.

### Existing Tests Updated
- Update expected high cutoff times (`sunset − 5 h`, fallback `12:00`) and stale-prior (> 8 h) expectations in:
  - `AccuracyBreakdownTest.kt`
  - `TemperatureAccuracyTableTest.kt`
  - `DesktopTemperatureAccuracyTableTest.kt`
  - `ForecastOverlaySettleTest.kt`
  - `PastDayForecastOverlayTest.kt`
  - `ForecastEvolutionCutoffTest.kt`
  - `DaySourceComparisonTest.kt`
  - `DaySourceComparisonHostContract.kt`
  - `DailyColumnTodayNonCheatRevertTest.kt`
  - `DailyHistoryHostContract.kt`
  - `AccuracyCalculatorIntegrationTest.kt`

### Runtime Verification & End-of-Task Gate
1. Run full cross-platform gate + deploy:
   ```bash
   ./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh
   ```
2. Verify on the running desktop app (`Forecast Comparison` for Today) and Fold-7 / emulator (`ForecastComparisonActivity`):
   - Today warning banner and Temperature Accuracy legend display `11:53am` high / `2:19am` low (for Dec 20 Mountain View).
   - High/Low evolution graphs, "All sources" table, and Daily forecast view behave consistently across both platforms.
