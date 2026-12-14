# Sunset-Based High Temperature Cutoff (`sunset − 2 h − 5 h`)

## User Prompts

1. ```
   Desktop: For meteo api: "Forecast Comparison" window says high today of 62.6.  Daily forecast view says high today of 61.7.
   ```
2. ```
   High temp cutoff should be based on sunset not sunrise.  Typical high at 2pm not good.  Better would be 4 pm.
   ```
3. Clarifying reply:
   ```
   Why capped at 4 pm.  I think summer times high sometimes extend to 5 pm hour.
   ```
4. ```
   Maybe 3 pm would be better than 4pm?
   ```
5. ```
   Why do we care about:
   still stops late summer sunsets (8:30–9:10 PM) from pushing the cutoff into 1:30–2:30 PM
   ?
   It is o.k. with me extended the cutoff late. Do sometimes summer highs extend into 6 pm hour?
   ```
6. ```
   yes
   ```

## Evidence & Root Cause

1. **Live desktop DB (`/home/dcar/.local/share/weather-widget/weather.db`, Mountain View `37.4166, -122.0889`, `2026-12-14`):**
   - `OPEN_METEO` had two `forecasts` rows for today:
     - `08:11:09` local → `highTemp = 62.6°F`
     - `09:23:38` local → `highTemp = 61.7°F`
   - Under the prior daylight-fraction formula (`sunrise + 0.70 × (sunset − sunrise) − 5 h`, `plans/261213-solar-5h-prior-cutoffs-and-audit.md`), Mountain View's winter sunrise (`07:14:46`) and sunset (`16:51:17`) placed the typical high at **`13:58:20`** (~2:00 PM) and the 5-hour-prior cutoff at **`08:58:20`** (`8:58am`).
   - Because `09:23:38` fell after `08:58:20`, Forecast Comparison (`DaySourceComparison` and `ForecastEvolutionCutoff`) rejected the `61.7°F` update and showed `62.6°F`, while Daily forecast view (`DailyColumnBuilder`) still showed the live `61.7°F` before 5:00 PM settle.
2. **Why anchoring typical high to sunset (`sunset − 2 h`) is cleaner and matches observed seasonal highs:**
   - Coupling the high cutoff to sunrise pulled winter typical highs down to ~2:00 PM even though sunset is nearly 5:00 PM (`16:51`) and observed afternoon highs in `daily_history` extend to `15:30` in Nov/Dec and `16:47` in Oct (and into the 5–6 PM hour in summer/inland heat).
   - Defining **`typicalHighInstant = sunset − 2 h`** (uncapped) with the existing 5-hour lead time (**`highCutoffMs = sunset − 7 h`**) depends solely on sunset (symmetrical in simplicity with `lowCutoffMs = sunrise − 5 h`) and tracks seasonal afternoon peaks naturally without any arbitrary wall-clock cap:

   | Location | Dec 14 (winter) | Oct 15 (fall) | Jun 21 (summer) |
   |---|---|---|---|
   | **Mountain View** (`37.4°N`) | `2:51pm` → **`9:51am`** | `4:31pm` → **`11:31am`** | `6:32pm` → **`1:32pm`** |
   | **Scottsdale** (`33.6°N`) | `3:20pm` → **`10:20am`** | `3:54pm` → **`10:54am`** | `5:41pm` → **`12:41pm`** |
   | **Seattle** (`47.6°N`) | `2:17pm` → **`9:17am`** | `4:21pm` → **`11:21am`** | `7:10pm` → **`2:10pm`** |

   - On `2026-12-14` in Mountain View, `09:23:38` (`61.7°F`) is before `09:51:17`, so Forecast Comparison and Daily forecast view agree on `61.7°F` until `9:51am`.

## Proposed Design

All cutoff math, formatting, and UI labels already flow through one shared source of truth (`AccuracyBreakdown` + `TemperatureAccuracyTable` in `:shared`), so Android and desktop stay 100% identical with zero schema/migration changes, zero locale string changes, and no historical DB backfill.

### 1. Shared Cutoff Rule (`shared/src/main/kotlin/com/weatherwidget/shared/stats/AccuracyBreakdown.kt`)

- Replace `HIGH_DAYLIGHT_FRACTION = 0.70` with **`HIGH_BEFORE_SUNSET_HOURS = 2L`**.
- Update `typicalHighInstant(targetDate: LocalDate, lat: Double?, lon: Double?): Instant?`:
  - Return `SunPositionUtils.sunsetInstant(targetDate, lat!!, lon!!)?.minusSeconds(HIGH_BEFORE_SUNSET_HOURS * 3_600L)` when coordinates are valid (null if invalid/polar).
  - No longer calls `sunriseInstant` or clamps to a wall-clock cap.
- Keep `LEAD_TIME_HOURS = 5L`, `lowCutoffMs = sunrise − 5 h`, and the coordinate-absent/polar fallbacks unchanged (`TYPICAL_HIGH_TIME = 15:00` → `HIGH_CUTOFF = 10:00`; `TYPICAL_LOW_TIME = 07:00` → `LOW_CUTOFF = 02:00`).
- Every downstream caller automatically picks up the new high cutoff without per-platform logic:
  - `AccuracyBreakdown.compute(...)` (30-day accuracy table on both platforms)
  - `DaySourceComparison.rowFor(...)` ("All sources" table on both platforms)
  - `ForecastEvolutionCutoff.points(...)` / `apply(...)` (evolution graphs on both platforms)
  - `ForecastOverlaySettle.settle(...)` & `DailyColumnBuilder.build(...)` (past-day settled yellow bar and today's post-5 PM revert)
  - `TemperatureAccuracyTable.cutoffTimeLabels(...)` & `afterHighCutoffLabel(...)` (Today cutoff warning banner and Temperature accuracy legend on both Android and desktop)

### 2. KDocs, Comments, and Living Documentation

- Update KDocs/comments describing the old `70% daylight − 5 h` formula to **`sunset − 2 h − 5 h` (`sunset − 7 h`)** across:
  - `shared/src/main/kotlin/com/weatherwidget/shared/stats/AccuracyBreakdown.kt`
  - `shared/src/main/kotlin/com/weatherwidget/shared/stats/TemperatureAccuracyTable.kt`
  - `shared/src/main/kotlin/com/weatherwidget/shared/graph/ForecastEvolutionCutoff.kt`
  - `shared/src/main/kotlin/com/weatherwidget/shared/graph/DaySourceComparison.kt`
  - `desktop/src/main/kotlin/com/weatherwidget/desktop/ForecastComparisonWindow.kt`
  - `app/src/main/java/com/weatherwidget/ui/ForecastComparisonActivity.kt`
- Update living documentation (canonical descriptions, deduplicated):
  - `arch/daily-history-extremes.md`: update the solar high cutoff formula from `70% of daylight − 5 h` to **`sunset − 2 h − 5 h` (`sunset − 7 h`, i.e. 5 h before `sunset − 2 h`)**, keeping fallback `10:00` local and low `sunrise − 5 h` (fallback `02:00`).
  - `arch/ARCHITECTURE.md`: update the Forecast Comparison evolution graph summary from `70% daylight − 5 h` to `sunset − 7 h` (linking to `daily-history-extremes.md`).

## Verification Plan

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/stats/AccuracyBreakdownTest.kt`:
  - Verify `typicalHighInstant` equals `sunsetInstant − 2 h` directly (independent of sunrise) across winter/fall/summer and multiple latitudes (Mountain View, Scottsdale, Seattle), and returns `null` (falling back to `10:00` local) for polar Tromsø / missing coords.
  - Verify `highCutoffMs` equals `sunsetInstant − 7 h` and accepts a fetch at `09:23` on Dec 14 in Mountain View while rejecting a fetch after `09:51`.

### New Integration Tests
- `shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/DaySourceComparisonHostContract.kt` (runs on both real Android Room SQLite and real desktop JDBC SQLite):
  - Add/verify a Mountain View Dec 14 case mirroring the live scenario (`08:11` = `62.6°F`, `09:23` = `61.7°F`, post-cutoff `10:15` = `64.0°F`): confirm "All sources" picks `61.7°F` (accepts pre-`9:51am` update, rejects post-`9:51am` update).

### Existing Tests Updated
- `shared/src/test/kotlin/com/weatherwidget/shared/stats/AccuracyBreakdownTest.kt`: update expected Mountain View Dec (`~09:51`) and Jun (`~13:32`) high cutoff hours and seasonal shift assertion.
- `shared/src/test/kotlin/com/weatherwidget/shared/stats/TemperatureAccuracyTableTest.kt`: update expected Dec (`9:5x am` / `09:5x`) and Jun (`1:3x pm`) Mountain View cutoff label assertions.
- `shared/src/test/kotlin/com/weatherwidget/shared/daily/DailyColumnTodayNonCheatRevertTest.kt`: update comment referencing Dec solar high cutoff (`~09:51`).
- `shared/src/test/kotlin/com/weatherwidget/shared/actuals/ForecastOverlaySettleTest.kt`, `shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/DailyHistoryHostContract.kt`, `shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/DaySourceComparisonHostContract.kt`, `app/src/test/java/com/weatherwidget/stats/AccuracyCalculatorIntegrationTest.kt`: update comments referencing `70% daylight − 5 h` to `sunset − 7 h` (`sunset − 2 h − 5 h`).

### Runtime Verification & End-of-Task Gate
1. Run full cross-platform gate + deploy:
   ```bash
   ./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh
   ```
2. Verify on the running desktop app (`Forecast Comparison` window for Today + Open-Meteo): confirm the warning banner and Temperature accuracy legend show `9:51am` high / `2:15am` low (for Mountain View on Dec 14), and Open-Meteo's High in "All sources" shows `61.7°` matching the Daily forecast view.
3. Verify Android emulator / installed app build & tests pass cleanly.
