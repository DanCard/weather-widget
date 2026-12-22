# Session Summary: Forecast Comparison Night Rain Window Parity & Codebase Night-Window Audit

## User Prompts

1. `Desktop: wapi : I see a night time rain forecast of 74% from the night of Thu 24 - Fri 25, on daily forecast view.  On "Forecast Comparison" , "All sources" , I don't see that rain chance listed for Friday night.`
2. `yes.  Should we audit other areas with wrong night time window?`
3. `write a session summary to summaries/ dir , include a high level description of changes`

## Verified Evidence & Root Cause

Live desktop database (`~/.local/share/weather-widget/weather.db`, Mountain View `37.4166, -122.0889`, `WEATHER_API`, latest fetch `2026-12-22 08:38:24`):

- WeatherAPI's 3-day daily horizon ends on **Thu Dec 24** (`forecasts` has rows for Dec 22, Dec 23, and Dec 24 — **no row for Fri Dec 25**).
- Its final 4 hourly rows fall on **Thu Dec 24 evening**:
  - `2026-12-24 20:00` → `64%` (`0.58 mm`)
  - `2026-12-24 21:00` → `69%` (`0.66 mm`)
  - `2026-12-24 22:00` → `72%` (`0.93 mm`)
  - `2026-12-24 23:00` → **`74%`** (`1.23 mm`)
- Under the preceding-evening night convention (`[(date − 1) 20:00, date 08:00)`, commit `5c8f080e6` / [plans/261222-night-rain-preceding-evening-window.md](../plans/261222-night-rain-preceding-evening-window.md)), those 4 hours belong to **Fri Dec 25's night (`Thu 8pm–Fri 8am`)**.
- The daily forecast view loads multi-day cached hourly data, so `DailyColumnBuilder` → `DailyRainLabels.periodMaxima` found `74%` for Fri Dec 25's night and painted `74%` between Thu 24 and Fri 25.
- However, `DaySourceComparison.load` was missed in `5c8f080e6` and still queried hourly rows from `date 00:00` to `(date + 1) 09:00`. Starting at `Fri Dec 25 00:00` excluded `Thu Dec 24 20:00–23:00`, so WeatherAPI had no rows in range and rendered `—` in the `Night` column (and on today/tomorrow, `DailyHourlySummaries.liveDayNight`'s stitched-night coverage check also silently missed `(date − 1) 20:00–23:59`).

### Additional Stale Night-Window Spots Found in Audit

A codebase-wide audit across `:shared`, `:app`, and `:desktop` turned up 3 more stale spots left behind from the old `date 20:00 → (date + 1) 08:00` convention:

1. **`DailyRainLabels.resolveDailyLabelPrecipAtSite`** bypassed `resolveDailyLabelPrecip` for non-past days, dropping the `today` ended-night fallback to `storedNightPrecipChance` (`daily_history.forecastNightPrecipChance`) that `5c8f080e6` had added only to `resolveDailyLabelPrecip`.
2. **`FrozenRainChanceRepair.nightWindowCloseMs` & `DailyHistorySnapshotter.repairFrozenRainChanceIfNeeded`** still closed the night window at `(date + 1) 08:00` and queried hourly history starting at `date 00:00` instead of `[(date − 1) 20:00, date 08:00)`.
3. **`DailyGraphRenderer`** on Android still queried wet radar frames starting at `radarDates.first() 00:00` through `radarDates.last() + 2 days` instead of `DailyRainLabels.nightWindowMs(radarDates.first()).first` through `radarDates.last() + 1 day`.

### Flaky Emulator Test Found & Fixed During Gate

During `./scripts/staggered-tests.sh`, `DailyHeaderRainLabelTapIntegrationTest.tappingRainLabel_onPhoneWidgetWithoutCurrentTemp_opensRainGraph` failed with `Widget 20 never showed a daily graph with the rain label`. Emulator logcat showed a live NWS fetch (`USER_REFRESH_DETACHED origin=history_open`, `ms=3401`) landing in the isolated test DB 900 ms after the test began—overwriting its seeded `25%` rain / no-temperature fixture with real Mountain View `46.1°F` / `0%` rain data. That fetch had been launched 3.4 seconds earlier by `WidgetScreenReopenSourceIntegrationTest`, which opened `ForecastComparisonActivity` without disabling screen-open refreshes and whose detached `UserRefreshRunner` coroutine outlived the test.

## High-Level Description of Changes

- **Complete the preceding-evening night-window alignment across `:shared` and `:app`**: Every remaining caller that still bounded a day's night from `date 00:00` to `(date + 1) 08:00/09:00` now uses the single shared `DailyRainLabels.nightWindowMs(date, zone)` boundary (`[(date − 1) 20:00, date 08:00)`). Forecast Comparison's "All sources" table, today's site-aware frozen-night fallback, the frozen rain-chance repair path, and Android's daily radar frame fetch now agree with the daily view across both Android and desktop—even when a provider (like WeatherAPI on day 4) has preceding-evening hourly rows without a daily row for the ending date.
- **Close the detached screen-open refresh leak in Android tests**: `ViewingForecastRefresher` and `ViewingActualsRefresher` now honor `RefreshScheduler.isRefreshDisabledForTesting()` just like widget refresh schedulers do, and `WidgetScreenReopenSourceIntegrationTest` enables test-mode refresh suppression so opening Forecast Comparison or Observations during instrumentation tests cannot spawn detached live network fetches that corrupt subsequent isolated tests.

## Summary of Changes

1. **[DaySourceComparison.kt](../shared/src/main/kotlin/com/weatherwidget/shared/graph/DaySourceComparison.kt)**:
   - Changed `DaySourceComparison.load` hourly read range from `date.atStartOfDay(zone) .. date.plusDays(1).atTime(9, 0)` to `DailyRainLabels.nightWindowMs(date, zone).first .. date.plusDays(1).atStartOfDay(zone)`.
2. **[DailyRainLabels.kt](../shared/src/main/kotlin/com/weatherwidget/shared/util/DailyRainLabels.kt)**:
   - Simplified `resolveDailyLabelPrecipAtSite` to delegate directly to `resolveDailyLabelPrecip` after `selectSiteHourly`, so today's `storedNightPrecipChance` fallback runs on the site-aware path used by `DailyColumnBuilder`.
3. **[FrozenRainChanceRepair.kt](../shared/src/main/kotlin/com/weatherwidget/shared/util/FrozenRainChanceRepair.kt)** & **[DailyHistorySnapshotter.kt](../app/src/main/java/com/weatherwidget/data/repository/DailyHistorySnapshotter.kt)**:
   - Updated `nightWindowCloseMs` to `date.atTime(8, 0)` and aligned `repairFrozenRainChanceIfNeeded`'s hourly query to `[DailyRainLabels.nightWindowMs(date, zoneId).first, date.plusDays(1).atStartOfDay(zoneId))`.
4. **[DailyGraphRenderer.kt](../app/src/main/java/com/weatherwidget/widget/handlers/DailyGraphRenderer.kt)**:
   - Updated Android daily wet radar frame query bounds to `DailyRainLabels.nightWindowMs(radarDates.first(), zone).first .. radarDates.last().plusDays(1).atStartOfDay(zone)`.
5. **[RefreshScheduler.kt](../app/src/main/java/com/weatherwidget/widget/handlers/RefreshScheduler.kt)**, **[ViewingForecastRefresher.kt](../app/src/main/java/com/weatherwidget/widget/ViewingForecastRefresher.kt)**, **[ViewingActualsRefresher.kt](../app/src/main/java/com/weatherwidget/widget/ViewingActualsRefresher.kt)**, **[WidgetScreenReopenSourceIntegrationTest.kt](../app/src/androidTest/java/com/weatherwidget/widget/WidgetScreenReopenSourceIntegrationTest.kt)**:
   - Exposed `RefreshScheduler.isRefreshDisabledForTesting()`, checked it at the top of `ViewingForecastRefresher.check` and `ViewingActualsRefresher.check`, and enabled test-mode refresh suppression in `WidgetScreenReopenSourceIntegrationTest`.
6. **Tests**:
   - [DaySourceComparisonHostContract.kt](../shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/DaySourceComparisonHostContract.kt): Added cross-platform Room + desktop SQLite integration tests for preceding-evening hourly rows without a daily row (`Night = 74%`) and full stitched preceding-night coverage on `today`.
   - [DaySourceComparisonTest.kt](../shared/src/test/kotlin/com/weatherwidget/shared/graph/DaySourceComparisonTest.kt): Updated `load` range assertion to `(date − 1) 20:00 .. (date + 1) 00:00`.
   - [DailyRainChanceSiteSelectionTest.kt](../shared/src/test/kotlin/com/weatherwidget/shared/util/DailyRainChanceSiteSelectionTest.kt): Added unit tests for `FrozenRainChanceRepair`'s `date 08:00` night close and `resolveDailyLabelPrecipAtSite`'s `today` frozen-night fallback.
   - [ViewingForecastScreenOpenRoboTest.kt](../app/src/test/java/com/weatherwidget/widget/ViewingForecastScreenOpenRoboTest.kt): Added Robolectric regression test verifying test-mode refresh suppression blocks screen-open fetches.

## Verification

- **Full cross-platform gate & deploy** (`./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`):
  - **8,101 JVM unit tests passed** (4,085 shared, 1,161 desktop, 2,855 Android).
  - **134 / 134 Android emulator tests passed** on `Generic_Foldable_API36` (39 s, clean isolation); installed debug APK on 4 connected devices; dex budget clean (`0/32950`).
  - Desktop distributable rebuilt and restarted cleanly (`Window shown.`).
- **Live desktop database verification** (newly built distributable JARs queried against `~/.local/share/weather-widget/weather.db` for `Fri, Dec 25`):
  - `WAPI`: `high=null`, `low=null`, `day=null`, **`night=74%`** (matching the daily forecast view's `74%` between Thu 24 and Fri 25, alongside `Tmrw 60%`, `OWM 100%`, `NWS 92%`, `Google 75%`, `Silur 100%`, `Meteo 94%`).
