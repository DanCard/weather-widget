# Solar-Based 5-Hour-Prior Cutoffs & Cutoff Audit Cleanup

## User Prompts

1. ```
   Can you audit where cutoff times are mentioned and make sure correct?
   Example: 9am cutoff is not correct.
   ```
2. ```
   what do you think of basing cutoff times on sunrise / sunset?  I also what to change the cutoff time from 6 hours to 5 hours.
   ```
3. ```
   1: lets go with your recommendaton
   2: 5 hours not based on sunset / sunrise.
   3: Apply 5 hours everywhere, no more 6 hour, but we don't need to change history.
   ```
4. Clarifying selection:
   ```
   (Recommended) Solar-based 5h-prior cutoffs ONLY (low = sunrise − 5h, high = 70% daylight − 5h); keep live same-day freeze/settle fixed at 07:00/17:00 (TodayLowSettle stays sunrise+30m/09:00)
   ```

## Evidence & Root Cause

1. **Seasonal & DST drift of actual extremes (live desktop DB `~/.local/share/weather-widget/weather.db`, Mountain View `37.417, -122.089`):**
   - **Morning lows track sunrise:** in Dec (`sunrise ≈ 07:15`), NWS actual morning lows cluster around **06:47** (`sunrise − 25 min`). Across the year at 37°N sunrise shifts ~1.5 h (`05:48` Jun → `07:20` Oct/Dec) and at 47°N over 3 h (`05:11` → `07:55`).
   - **Afternoon highs track daylight fraction:** `hourly_actuals` / `daily_history` NWS median high shifted ~2.5 h from **16:00 in Oct** (`sunset ≈ 18:30`) to **14:00 in Nov** (`sunset ≈ 17:00`) to **13:35 in Dec** (`sunset ≈ 16:50`).
   - Using `sunrise + 0.70 × (sunset − sunrise)` (70% of daylight) tracks afternoon highs across seasons and latitudes without blowing up in summer when sunset reaches 20:30–21:15:
     - Mountain View Dec (`07:19–16:54`): typical high **14:02** → 5h-prior **09:02**; low **07:19** → 5h-prior **02:19**
     - Mountain View Oct (`07:20–18:30`): typical high **15:09** → 5h-prior **10:09**; low **07:20** → 5h-prior **02:20**
     - Mountain View Jun (`05:48–20:32`): typical high **16:07** → 5h-prior **11:07**; low **05:48** → 5h-prior **00:48**
     - Seattle Dec (`07:55–16:18`) / Jun (`05:11–21:11`): typical high **13:47** (`08:47`) / **16:23** (`11:23`)
2. **6-hour-prior lead time everywhere:**
   - Currently daily cutoffs use `AccuracyBreakdown.LEAD_TIME_HOURS = 6L` (`09:00` high / `01:00` low) and hourly historical forecasts use `SettledForecastPick.HISTORICAL_LEAD_HOURS = 6L` (also read by `HistorySnapshotRetention`).
   - Changing both to **5 hours** (`5L`) requires no historical backfill or migration: existing pruned hourly rows that kept `hour − 6 h` remain valid fresh priors (`≤ hour − 5 h`, within `HindcastGuard.hourlyMaxPriorAgeMs = 8 h`), and already-frozen `daily_history` rows are left untouched per prompt #3.
3. **Cutoff audit findings (stale/incorrect references left behind by earlier shifts):**
   - `scripts/inspect-prior-bars.py` lines 368–369 & 408–409 still hardcode `06:00` / `16:00` instead of `07:00` / `17:00`.
   - Production KDocs/comments with stale times or outdated rules: `DailyForecastWrite.kt:15`, `PriorDayForecast.kt:104`, `ForecastRepository.kt:88`, `SameDayExtremeCutoff.kt:23`, `DailyHistoryFreeze.kt:22-23`, `SettledForecastPick.kt:15-18`, `HourlyForecastStitcher.kt:15-18`, `ForecastEntity.kt:34-35`, `ForecastComparisonWindow.kt:964-966`.
   - Stale test comments/assertion strings: `DaySourceComparisonHostContract.kt`, `DailyHistoryHostContract.kt`, `PriorForecastFreezeTest.kt`, `PastDayForecastOverlayTest.kt`, `DesktopNwsNativeHighArchiveIntegrationTest.kt`, `DesktopSnapshotDisplayedRainChanceTest.kt`.

## Proposed Design

Keep every rule, formula, and formatting helper in `:shared` so Android and desktop behave identically with zero schema/migration changes and no historical DB backfill.

### 1. Solar `sunsetInstant` in `SunPositionUtils` (`:shared`)

- Add `SunPositionUtils.sunsetInstant(date: LocalDate, lat: Double, lon: Double): Instant?` mirroring `sunriseInstant` (`sunEventUtcHours(date.dayOfYear, lat, lon, SUNRISE_ZENITH, isSunrise = false)`).
- Guard high-latitude midnight wraparound: if `sunrise != null && sunset != null && !sunset.isAfter(sunrise)`, advance `sunset` by 24 h so daylight duration is always positive (or return `null` if invalid/polar).

### 2. Solar-Based 5-Hour-Prior Daily Cutoffs (`AccuracyBreakdown.kt` in `:shared`)

- Change `LEAD_TIME_HOURS` from `6L` to **`5L`**.
- Keep fixed local-wall-clock fallbacks (used only when `lat`/`lon` are `null`, invalid, or polar day/night where sunrise/sunset does not occur):
  - `FALLBACK_TYPICAL_HIGH_TIME = LocalTime.of(15, 0)` → `FALLBACK_HIGH_CUTOFF = 10:00` (5 h before 15:00)
  - `FALLBACK_TYPICAL_LOW_TIME = LocalTime.of(7, 0)` → `FALLBACK_LOW_CUTOFF = 02:00` (5 h before 07:00)
  - Keep `HIGH_CUTOFF` / `LOW_CUTOFF` pointing to the fallback `LocalTime`s for any callers without coordinates.
- Add `HIGH_DAYLIGHT_FRACTION = 0.70`:
  - `typicalLowInstant(date, lat, lon)`: `SunPositionUtils.sunriseInstant(date, lat, lon)` (when `lat`/`lon` valid).
  - `typicalHighInstant(date, lat, lon)`: `sunrise + (0.70 * (sunset - sunrise))` (when both `sunrise` and `sunset` exist and `sunset > sunrise`).
  - `lowCutoffMs(targetDate, zone = ZoneId.systemDefault(), lat: Double? = null, lon: Double? = null): Long`:
    - `typicalLowInstant?.minusSeconds(LEAD_TIME_HOURS * 3600)?.toEpochMilli() ?: targetDate.atTime(FALLBACK_LOW_CUTOFF).atZone(zone).toInstant().toEpochMilli()`
  - `highCutoffMs(targetDate, zone = ZoneId.systemDefault(), lat: Double? = null, lon: Double? = null): Long`:
    - `typicalHighInstant?.minusSeconds(LEAD_TIME_HOURS * 3600)?.toEpochMilli() ?: targetDate.atTime(FALLBACK_HIGH_CUTOFF).atZone(zone).toInstant().toEpochMilli()`
- Wire `(lat, lon)` through every daily 5h-prior caller in `:shared`, `:app`, and `:desktop`:
  - `AccuracyBreakdown.compute(...)`: passes `lat, lon` into `highCutoffMs` / `lowCutoffMs`.
  - `ForecastOverlaySettle.settle(...)`: passes `history.locationLat, history.locationLon`.
  - `DailyColumnBuilder.build(...)`: passes `centerLat, centerLon` for both past-day `PastDayForecastOverlay.resolve` and today's post-settle yellow bar revert.
  - `DaySourceComparison.rowFor(...)`: passes `lat, lon` for strict pre-cutoff today/past selection.
  - `ForecastEvolutionCutoff.points(...)` & `apply(...)`: add optional `lat: Double? = null, lon: Double? = null`; pass `(targetLat, targetLon)` from `ForecastComparisonActivity` and `(config.lat, config.lon)` from `ForecastComparisonWindow`.
- Live same-day freeze/settle & D−1 prior anchors remain unchanged:
  - `SameDayExtremeCutoff` stays fixed at `07:00` (low) / `17:00` (high) (used by `DailyForecastWrite` and `PriorDayForecast`).
  - `TodayLowSettle` stays `sunrise + 30 min` (rising 3 h) with `09:00` fallback.
  - `DailyDayValueResolver.ACTUAL_HIGH_CUTOFF_HOUR` stays `17` (`17:00`).

### 3. 5-Hour-Prior Hourly Forecasts & Retention (`SettledForecastPick.kt`, `HistorySnapshotRetention.kt`, `HourlyForecastStitcher.kt`)

- Change `SettledForecastPick.HISTORICAL_LEAD_HOURS` from `6L` to **`5L`** (`HISTORICAL_LEAD_MS = 5 * 3_600_000L`).
- `HourlyForecastStitcher` and `HistorySnapshotRetention.keepSettledCandidates` already read `SettledForecastPick.HISTORICAL_LEAD_MS`, so past-day hourly graphs, today's post-settle hourly revert (`00:00–08:00` at 09:00, remaining completed hours at 17:00), and future hourly pruning automatically switch to `hour − 5 h`.
- No history rewrite or migration: old already-pruned hourly rows that retained `hour − 6 h` still satisfy `madeAt <= hour − 5 h` and fall within `HindcastGuard.hourlyMaxPriorAgeMs` (8 h), and existing `daily_history` rows are left untouched.

### 4. Shared UI Formatting & Localized Strings (`TemperatureAccuracyTable.kt`, Android + Desktop)

- Add shared `DailyRainLabels.formatClockTime(time: LocalTime, use24HourClock: Boolean, locale: Locale)` (or helper on `TemperatureAccuracyTable`):
  - Exact hour (`minute == 0`): matches `formatPeakHour` (`"10am"` on 12h, locale short time `"10:00"` on 24h).
  - Non-zero minute (e.g. `09:02`, `02:19`): `"9:02am"` / `"2:19am"` on 12h, locale short time (`"09:02"` / `"02:19"`) on 24h.
- Update `TemperatureAccuracyTable.cutoffTimeLabels(...)` and `afterHighCutoffLabel(...)` to accept optional `date: LocalDate = LocalDate.now()`, `lat: Double? = null`, `lon: Double? = null`, `zone: ZoneId = ZoneId.systemDefault()`, computing the actual local `LocalTime` from `AccuracyBreakdown.highCutoffMs` / `lowCutoffMs` for that location and date (falling back cleanly when `lat`/`lon` are absent or polar).
- Pass `(targetDate, lat, lon)` from:
  - Android `ForecastComparisonActivity` (`today_cutoff_warning_text` and `temperatureAccuracyLegend`).
  - Desktop `ForecastComparisonWindow` (`TodayCutoffWarningBanner` and `TemperatureAccuracyTableView`).
- Update `accuracy_legend_lead_note` across `app/src/main/res/values/strings.xml` and all 19 `values-*/strings.xml` locales (plus desktop `TemperatureAccuracyTableView.kt`) from **6 h** to **5 h** (keeping the existing `%1$s`, `%2$s`, `%3$s` placeholders and `LocaleResourceParityTest` green).

### 5. Audit Cleanup & Living Documentation

- Fix `scripts/inspect-prior-bars.py` (`6, 0` / `16, 0` → `7, 0` / `17, 0`).
- Fix all stale KDocs/comments found in the audit:
  - `DailyForecastWrite.kt`, `PriorDayForecast.kt`, `ForecastRepository.kt`, `SameDayExtremeCutoff.kt`, `DailyHistoryFreeze.kt`, `SettledForecastPick.kt`, `HourlyForecastStitcher.kt`, `ForecastEntity.kt`, `ForecastComparisonWindow.kt`, `ForecastComparisonActivity.kt`, `DailyHistoryRun.kt`, `DailyHistoryMaintenance.kt`, `ForecastOverlaySettle.kt`, `PastDayForecastOverlay.kt`, `DaySourceComparison.kt`, `ForecastEvolutionCutoff.kt`, `DailyColumnBuilder.kt`.
- Fix stale test comments/assertion strings across `DaySourceComparisonHostContract.kt`, `DailyHistoryHostContract.kt`, `PriorForecastFreezeTest.kt`, `PastDayForecastOverlayTest.kt`, `DesktopNwsNativeHighArchiveIntegrationTest.kt`, `DesktopSnapshotDisplayedRainChanceTest.kt`.
- Update living docs (canonical descriptions, deduplicated):
  - `arch/daily-history-extremes.md`: document solar-based 5-hour-prior cutoffs (`sunrise − 5 h` low, `70% daylight − 5 h` high, fixed `02:00`/`10:00` fallback), and note live settle/freeze stays `07:00`/`17:00`.
  - `arch/forecast-and-observation-cadence.md`: update `SettledForecastPick` / `HourlyForecastStitcher` historical and post-settle today lead from `6 h` to `5 h`.
  - `arch/data-pruning.md`: update `HistorySnapshotRetention` rule 2 from `hour − 6 h` to `hour − 5 h`.
  - `arch/ARCHITECTURE.md`: update Forecast Comparison evolution graph cutoff summary to solar 5h-prior.

## Verification Plan

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/util/SunPositionUtilsTest.kt`:
  - `sunsetInstant` accuracy across seasons (winter/summer solstice) and longitudes (Mountain View PST/PDT, Tokyo JST, London GMT/BST), polar day/night returns `null`, and high-latitude midnight wraparound keeps `sunset > sunrise`.
- `shared/src/test/kotlin/com/weatherwidget/shared/stats/AccuracyBreakdownTest.kt`:
  - Solar 5h-prior cutoffs vary by season & latitude (e.g. Mountain View Dec vs Jun: low = `sunrise − 5 h`, high = `sunrise + 0.70 × daylight − 5 h`) and fall back to fixed `02:00` / `10:00` when `lat`/`lon` are `null` or polar.
  - Boundary checks at exact cutoff vs cutoff + 1 min on both high and low.
- `shared/src/test/kotlin/com/weatherwidget/shared/stats/TemperatureAccuracyTableTest.kt`:
  - Solar cutoff label formatting with non-zero minutes (`9:02am` / `2:19am` on 12h, `09:02` / `02:19` on 24h) and exact-hour fallback (`10am` / `2am`).
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopTemperatureAccuracyTableTest.kt`:
  - Verifies legend displays `"5 h before typical extremes"` and today's solar-computed cutoff labels when `(lat, lon)` are provided.

### New Integration Tests
- `shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/StitchedHourlyReadContract.kt` (real Room SQLite on Android + real JDBC SQLite on desktop):
  - Verifies 5h-prior lead (`hour − 5 h`) on past-day hours and today's post-settle reverted hours (e.g., fetch at `hour − 5 h` accepted, fetch at `hour − 4 h` excluded after revert).
- `shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/DaySourceComparisonHostContract.kt` (real Room + real desktop SQLite):
  - Verifies strict solar 5h-prior high/low selection at a concrete date and coordinates (e.g., accepting a fetch just before `sunrise − 5 h` / `70% daylight − 5 h` and rejecting a fetch just after).
- `app/src/test/java/com/weatherwidget/stats/AccuracyCalculatorIntegrationTest.kt` & `shared/src/test/kotlin/com/weatherwidget/data/local/desktop/DesktopAccuracyTest.kt`:
  - Real SQLite round-trip verifying solar 5h-prior cutoffs for both winter and summer dates at real coordinates.

### Existing Tests Updated
- Update assertions pinned to `6 h` lead time or fixed `09:00` / `01:00` cutoffs across:
  - `AccuracyBreakdownTest.kt`, `TemperatureAccuracyTableTest.kt`, `DesktopTemperatureAccuracyTableTest.kt`
  - `ForecastOverlaySettleTest.kt`, `PastDayForecastOverlayTest.kt`, `DailyColumnBuilder*Test.kt`
  - `ForecastEvolutionCutoffTest.kt`, `DaySourceComparisonTest.kt`, `DaySourceComparisonHostContract.kt`, `DailyHistoryHostContract.kt`
  - `SettledForecastPickTest.kt`, `HourlyForecastStitcherTest.kt`, `HistorySnapshotRetentionTest.kt`, `HistorySnapshotPrunerTest.kt`, `DesktopHistoryPruneTest.kt`, `StitchedHourlyReadContract.kt`
  - `PreHourForecastSurvivesTest.kt`, `NwsIssuanceTimePriorTest.kt`, `ElapsedHourRecoveryTest.kt`
  - `LocaleResourceParityTest.kt` (verified passing across all 20 locales).

### Runtime & Gate Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live desktop app and Android emulator: Forecast Comparison Today warning banner and Temperature Accuracy legend display `"5 h"` and Mountain View's solar cutoff times (`~9:02am` high / `~2:19am` low in Dec), and hourly/daily views reflect the 5h-prior cutoffs cleanly.
