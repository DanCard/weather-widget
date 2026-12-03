# Configurable Daily Cloud Cover Measurement Hour + "Current Hour" Button

Status: **Approved 2026-12-03 — implemented**

## User Prompts

1. "Current cloud cover is set at noon time.  Create a setting to adjust when cloud cover is measured.  Create a button to set it to approximate current hour."
2. "No:
    •  DailyHourlySummaries  and  DailyHistoryMaintenance  keep storing canonical 12:00 noon values in the           
    noonCloudPercent  schema columns so moving the display slider never corrupts stored rows and returning to noon   
    restores full archival/far-day coverage instantly."
3. (Answer to storage question) "Store only the active setting's hour in the existing noonCloudPercent column (no DB migration; far future >8d updates on next fetch, archived past >32d keeps whichever hour was active when frozen)"
4. "Limit the slider to 8am to 8pm"
5. "Update the plan to separate or highlight which tests are new.  I'm wondering if there are any new integration tests."
6. "It is o.k. if the set current hour sets the hour to something other than slider values."
7. "Add another button to set to default (noon)"

## Current State (Verified)

- `DailyNoonCloudCover.resolveMeasuredNoonCloudCoverPercent` (`shared/src/main/kotlin/com/weatherwidget/shared/util/DailyNoonCloudCover.kt:108`) hardcodes `val noon = date.atTime(12, 0)` — the only hardcoded 12:00 cloud-cover read in the codebase.
- `DailyColumnBuilder.build` (`shared/src/main/kotlin/com/weatherwidget/shared/daily/DailyColumnBuilder.kt:511-526`) reads cloud cover through `DailyNoonCloudCover.forColumn(...)` and uses it to drive:
  1. The daily bar's clear / cloud / rain split (`cloudCoverRatio` → `AdaptiveBarStrokes`).
  2. The daily icon's cloud cover and partly-cloudy floor (`DailyIconName.resolve`).
  3. The Forecast Comparison "All sources for <day>" table's `Cloud` column (`DaySourceComparison.Row.noonCloudPercent`) and its legend (`"cloud cover at noon"`).
- Both platforms already load full 24-hour stitched hourly forecasts across the active daily window:
  - Android `HourlyForecastLoader`: `now - 72h` through `now + HourlyOnDemand.REACH_HOURS` (16 days); `DaySourceComparison`: full target day `00:00` through next day `09:00`.
  - Desktop `DesktopWeatherRepository`: `now - 6 days` through `now + HourlyOnDemand.REACH_HOURS`; `DaySourceComparison`: full target day `00:00` through next day `09:00`.
  - 3-hourly providers (OpenWeatherMap) already interpolate hourly rows for every hour `0..23` on persist (`OpenWeatherMapApi.buildHourlyForecasts`).
- Archival columns (`forecasts.noonCloudPercent` from `DailyHourlySummaries` for days past the 8-day hourly store, and `daily_history.noonCloudPercent` from `DailyHistoryMaintenance` for past days) store canonical 12:00 noon readings.

## Design Decisions

1. **Shared setting (`DisplaySettings.cloudCoverHour` + `CLOUD_COVER_HOUR_SLIDER`):**
   - **Stored/valid hour range**: `0..23` (clamped by `DisplaySettings.clampCloudCoverHour(hour)`), default `12` (noon).
   - **Slider range**: `8..20` (8am–8pm, matching the app's daytime window), backed by `DisplaySettings.CLOUD_COVER_HOUR_SLIDER = IntSliderSpec(min = 8, max = 20, default = 12)`.
   - When the stored hour is outside `8..20` (set via the current-hour button at night or early morning), the bold value label shows the actual `0..23` hour (e.g., `"10pm"` / `"12am (midnight)"`), while the slider thumb rests at the nearest end (`8am` or `8pm`) without overwriting the stored value unless the user drags the slider.
   - Zero DB migration: existing installs without the stored key default to `12`, preserving current behavior identically.
2. **"Approximate current hour" button rule:**
   - Shared helper `DisplaySettings.approximateCurrentHour(now: LocalDateTime): Int = WeatherTimeUtils.alignToNearestHourHalfUp(now).hour` (rounds half-up at `:30` across all 24 hours `0..23`, e.g., `22:15 → 22`, `23:45 → 0`, `06:20 → 6`, `13:01 → 13` — intentionally NOT clamped to the slider's `8..20` range).
   - Placed directly beneath the cloud-cover hour slider in Settings on both platforms as a one-tap button (e.g., `"Set to current hour (1pm)"` / `"Set to current hour (10pm)"`), recomputing the rounded hour at click time, saving immediately, updating the bold value label + thumb position, and repainting the widget / popup, paired with a **"Set to default (noon)"** button that resets the setting back to `12`.
3. **Settings placement (both platforms):**
   - Placed inside the existing **Daily View — Today Column** card (`SettingsSection.TODAY_COLUMN`) below a horizontal divider after `"Show forecast from 24 h ago on future days"` (which already groups general Daily View controls below the Today-column toggles). Keeps all Daily View settings together with no section-order drift.
4. **Storage & resolution rule (`DailyHourlySummaries`, `DailyHistoryMaintenance`, `DailyNoonCloudCover.forColumn`):**
   - **Writers store the active configured `cloudCoverHour`** into the existing `forecasts.noonCloudPercent` (`DailyHourlySummaries.forDate` via `ForecastPersistRun`) and `daily_history.noonCloudPercent` (`DailyHistoryMaintenance.planSnapshotDisplayedRainChance` via `DailyHistoryRun`) columns — no DB schema migration required.
   - **Readers (`DailyNoonCloudCover.forColumn`) always prefer `hourly` at `date.atTime(cloudCoverHour, 0)` first** (for past, today, and future alike), then fall back to `frozenPercent` (`daily_history.noonCloudPercent`) on past days or `rowPercent` (`forecasts.noonCloudPercent`, display source, non-climate-normal) on today/future days:
     - Moving the slider or clicking "Set to current hour" immediately updates all days covered by loaded `hourly_forecasts` (recent past days, today, and up to 8 days ahead).
     - Far future days (>8d, beyond the hourly store) show `forecasts.noonCloudPercent` and update to the new hour on the next fetch (`DailyForecastWrite` detects the changed summary value and writes a new row).
     - Archived past days (past loaded hourly / >32d retention) fall back to `daily_history.noonCloudPercent` (whichever hour was active when frozen).
     - `DailyHistoryFreeze.noonCloudWindowOpen` stays open until `08:00` the next morning, which already covers all `0..23` hours including `23:00`.

## Proposed Changes

### 1. `:shared`
- **`shared/src/main/kotlin/com/weatherwidget/shared/settings/DisplaySettings.kt`**:
  - Add `CLOUD_COVER_HOUR_MIN = 0`, `CLOUD_COVER_HOUR_MAX = 23`, `DEFAULT_CLOUD_COVER_HOUR = 12`, `clampCloudCoverHour(hour: Int): Int = hour.coerceIn(0, 23)`, and `CLOUD_COVER_HOUR_SLIDER = IntSliderSpec(min = 8, max = 20, default = 12)`.
  - Add `cloudCoverHour: Int = DEFAULT_CLOUD_COVER_HOUR`, clamping via `clampCloudCoverHour` in `sanitized()`, and diff entry in `diffFrom(other)`.
  - Add `approximateCurrentHour(now: LocalDateTime): Int = WeatherTimeUtils.alignToNearestHourHalfUp(now).hour` (full `0..23` range).
- **`shared/src/main/kotlin/com/weatherwidget/shared/util/DailyNoonCloudCover.kt`**:
  - Parameterize `resolveMeasuredNoonCloudCoverPercent`, `resolveMeasuredNoonCloudCoverPercentAtSite`, `resolveNoonCloudCoverPercent`, and `resolveNoonCloudCoverRatio` with `hour: Int = DisplaySettings.DEFAULT_CLOUD_COVER_HOUR` (clamped via `DisplaySettings.clampCloudCoverHour` to `0..23`).
  - Use `date.atTime(clampedHour, 0)` for hourly lookup.
  - Update `forColumn` to prefer `hourlyNoon()` first on past, today, and future days alike, falling back to `frozenPercent` on past days and `rowPercent` (display source, non-climate-normal) on today/future days.
- **`shared/src/main/kotlin/com/weatherwidget/shared/util/DailyHourlySummaries.kt` & `ForecastPersistRun.kt`**:
  - Add `cloudCoverHour: Int = DisplaySettings.CLOUD_COVER_HOUR.default` to `DailyHourlySummaries.forDate(...)`.
  - Add `val cloudCoverHour: Int get() = DisplaySettings.CLOUD_COVER_HOUR.default` to `ForecastPersistRun.Host` and pass it into `DailyHourlySummaries.forDate(...)` in `ForecastPersistRun.persistDaily(...)`.
- **`shared/src/main/kotlin/com/weatherwidget/shared/actuals/DailyHistoryMaintenance.kt` & `DailyHistoryRun.kt`**:
  - Add `cloudCoverHour: Int = DisplaySettings.CLOUD_COVER_HOUR.default` to `DailyHistoryMaintenance.planSnapshotDisplayedRainChance(...)` and forward to `DailyNoonCloudCover.resolveMeasuredNoonCloudCoverPercentAtSite(..., hour = cloudCoverHour)`.
  - Add `val cloudCoverHour: Int get() = DisplaySettings.CLOUD_COVER_HOUR.default` to `DailyHistoryRun.Host` and pass it in `DailyHistoryRun.snapshotDisplayedRainChance(...)`.
- **`shared/src/main/kotlin/com/weatherwidget/shared/daily/DailyColumnBuilder.kt`**:
  - Add `cloudCoverHour: Int = DisplaySettings.CLOUD_COVER_HOUR.default` to `DailyColumnBuilder.build(...)` and pass it into `DailyNoonCloudCover.resolveMeasuredNoonCloudCoverPercent(..., hour = cloudCoverHour)`.
- **`shared/src/main/kotlin/com/weatherwidget/shared/graph/DaySourceComparison.kt`**:
  - Add `cloudCoverHour: Int = DisplaySettings.CLOUD_COVER_HOUR.default` to `load(...)`, `build(...)`, and `rowFor(...)`, forwarding to `DailyColumnBuilder.build(...)` and logging `cloudHour=$clampedHour` in `DAY_SOURCE_COMPARE`.

### 2. `:app` (Android)
- **`WeatherDisplayPreferences.kt` & `WidgetStateManager.kt`**:
  - Add `KEY_CLOUD_COVER_HOUR = "cloud_cover_hour"`, `cloudCoverHour()`, `setCloudCoverHour(hour: Int)`, include in `snapshot(): DisplaySettings`, and expose `getCloudCoverHour()` / `setCloudCoverHour(hour: Int)` on `WidgetStateManager`.
- **Daily render, persistence & Forecast Comparison plumbing**:
  - `HourlyForecastStore.kt` & `ForecastFetchCoordinator.kt`: implement `ForecastPersistRun.Host.cloudCoverHour` reading the live `WidgetStateManager(context).getCloudCoverHour()`.
  - `RoomDailyHistoryHost.kt`: implement `DailyHistoryRun.Host.cloudCoverHour` reading the live `WeatherDisplayPreferences` `cloudCoverHour()`.
  - `GraphDayRequest.kt`: add `cloudCoverHour: Int = stateManager?.getCloudCoverHour() ?: DisplaySettings.CLOUD_COVER_HOUR.default`.
  - `DailyViewLogic.kt`: pass `cloudCoverHour` in `sharedColumn(...)`, `prepareTextDays(...)`, and `prepareGraphDayInputs(...)` (log `hour=` in `resolveNoonCloudCoverRatio`).
  - `ForecastComparisonActivity.kt`: pass `cloudCoverHour = widgetStateManager.getCloudCoverHour()` to `DaySourceComparison.load(...)` and `sourceComparisonLegend(...)`, rendering `"cloud cover at noon"` when 12 or `"cloud cover at %1$s"` otherwise (respecting `DateFormat.is24HourFormat(this)`).
- **Settings UI & localization**:
  - `app/src/main/res/layout/activity_settings.xml`: inside the **Daily View — Today Column** card below a divider, add description, bold value `TextView` (`cloud_cover_hour_value`), `SeekBar` (`cloud_cover_hour_seekbar`, `max="12"`), min/max hour labels (`cloud_cover_hour_min` / `cloud_cover_hour_max`: `8am`–`8pm` or `08:00`–`20:00`), and `"Set to current hour (…)"` `Button` (`cloud_cover_hour_current_button`).
  - `app/src/main/java/com/weatherwidget/ui/SettingsActivity.kt`: wire `setupCloudCoverHour()` (SeekBar bounded to `CLOUD_COVER_HOUR_SLIDER` 8..20 while `valueLabel` displays the true `0..23` stored hour, updating label on `onProgressChanged` only when `fromUser` so programmatic thumb clamping never clobbers an off-slider hour like 10pm), handle the current-hour button tap (recompute `DisplaySettings.approximateCurrentHour(LocalDateTime.now())`, persist `0..23`, update SeekBar thumb & true value label, log, and call `repaintWidgets()`), and refresh the button's hour hint in `onResume()`.
  - `app/src/main/res/values/strings.xml` + all 19 shipped `values-*/strings.xml` locales: add localized strings for the setting description, noon & midnight value labels, current-hour button label, and dynamic comparison legend (`source_compare_legend_cloud_at`).

### 3. `:desktop`
- **`DesktopConfig.kt` & `BugReportMailto.kt`**:
  - Add `cloudCoverHour: Int = DisplaySettings.CLOUD_COVER_HOUR.default` to `DesktopSettings`, wire into `toDisplaySettings()`, and include in `BugReportMailto.kt`.
- **Daily popup, persistence & Forecast Comparison plumbing**:
  - `DesktopWeatherRepository.kt`, `DesktopForecastPersistHost`, `DesktopDailyHistoryHost`, `DaemonRuntime.kt`, `DesktopUiApplication.kt`: pass a live `cloudCoverHour: () -> Int` provider (backed by `config.settings.cloudCoverHour`) so both `ForecastPersistRun` and `DailyHistoryRun` store cloud cover at the active setting's hour.
  - `DesktopDailyForecastModel.kt`: pass `cloudCoverHour = config.settings.cloudCoverHour` to `DailyColumnBuilder.build(...)`.
  - `DesktopWidgetPopup.kt`: add `config.settings.cloudCoverHour` to the `dailyState` `remember(...)` keys.
  - `ForecastComparisonWindow.kt` & `DaySourceComparisonTable.kt`: add `config.settings.cloudCoverHour` to `LaunchedEffect` keys, pass into `DaySourceComparison.load(...)` and `DaySourceComparisonTable(...)` → `legendText(...)` (showing `"cloud cover at noon"` at 12, or `"cloud cover at <hour>"` otherwise).
- **Settings UI (`SettingsWindow.kt`)**:
  - Inside `SettingsCard(title = SettingsSection.TODAY_COLUMN.title)` below a `HorizontalDivider`, add `CloudCoverHourSetting(...)` using `IntSliderSetting(spec = DisplaySettings.CLOUD_COVER_HOUR_SLIDER, value = hour, valueLabel = formatHour(hour), ...)` (showing the true `0..23` hour in the bold label while the slider spans `8am–8pm`) plus a `SecondaryActionButton` (`"Set to current hour (<hour>)"`, test tag `cloud_cover_hour_current_btn`) that sets `cloudCoverHour` to `DisplaySettings.approximateCurrentHour(...)` from `nowMsProvider()`.

### 4. Living Documentation
- Update `arch/ARCHITECTURE.md` to note the configurable daily cloud-cover measurement hour (`DisplaySettings.cloudCoverHour`, valid `0..23`, slider `8am–8pm`, default `12` / noon, with the one-tap "current hour" button that can set any hour `0..23`) in the `DaySourceComparison`, daily cloud cover, and `DisplaySettings` descriptions.

## Verification Plan

### 1. New Integration Tests (real SQLite + shared runners + platform hosts)
- **NEW — `:app` `CloudCoverHourPersistenceIntegrationTest`** (real in-memory Room DB + `HourlyForecastStore.forecastPersistHost` + `ForecastPersistRun` + `RoomDailyHistoryHost` + `DailyHistoryRun` + `RoomDaySourceComparisonHost` + `DaySourceComparison` + `DailyViewLogic`):
  - End-to-end test setting `WidgetStateManager.setCloudCoverHour(15)` (3pm), persisting a multi-day fetch (including a far day >8d past the hourly trim) via `ForecastPersistRun`, freezing today/yesterday via `DailyHistoryRun`, and verifying:
    1. `forecasts.noonCloudPercent` stores the 3pm cloud cover (not noon) for the far day beyond hourly retention.
    2. `daily_history.noonCloudPercent` freezes the 3pm cloud cover.
    3. `DailyViewLogic.prepareGraphDays` and `DaySourceComparison.load` resolve 3pm cloud cover for past, today, and future days; changing the setting to `9` (9am) immediately switches days with stored hourly rows to 9am without a new fetch.
- **NEW — `:desktop` `DesktopCloudCoverHourIntegrationTest`** (real temp SQLite `DesktopWeatherDatabase` / `DesktopWeatherDao` + `DesktopForecastPersistHost` + `ForecastPersistRun` + `DesktopDailyHistoryHost` + `DailyHistoryRun` + `DesktopDaySourceComparisonHost` + `DaySourceComparison` + `DesktopDailyForecastModel`):
  - Cross-platform mirror of the Android integration test against real desktop SQLite: verifies `ForecastPersistRun` writes the configured hour into `forecasts.noonCloudPercent` (including far days >8d), `DailyHistoryRun` freezes it into `daily_history.noonCloudPercent`, and `DesktopDailyForecastModel.build` + `DaySourceComparison.load` return identical cloud cover values at both 12pm and non-noon hours (`8..20`).

### 2. New Unit & UI Tests
- **NEW — `:app` `CloudCoverHourRoboTest`** (Robolectric):
  - `WidgetStateManager` / `WeatherDisplayPreferences` defaults (`12`), clamping (`<0 → 0`, `>23 → 23`, allowing off-slider values like `6` and `22`), `snapshot()`, and `SettingsActivity` `SeekBar` mapping (`8am..8pm`, `max=12`), preserving off-slider label (`"10pm"`) with clamped thumb, and tapping `"Set to current hour (...)"` updates SeekBar, label, and saved pref.
- **NEW — `:desktop` `DesktopCloudCoverHourTest` & `DesktopCloudCoverHourUiTest`** (pure JVM + Compose Desktop UI):
  - `DesktopSettings` default (`12`), JSON round-trip (including off-slider `22`), `toDisplaySettings()`, and `diffFrom()`.
  - `SettingsWindow` Compose UI test verifying the slider (`8..20`), min/max labels, off-slider label rendering (`"10pm"` when `22`), and clicking `cloud_cover_hour_current_btn` (at both daytime and nighttime `nowMsProvider`) sets the draft to `DisplaySettings.approximateCurrentHour(...)`.
  - `DaySourceComparisonTable` legend text showing `"cloud cover at noon"` at `12` and `"cloud cover at 3pm"` / `"cloud cover at 10pm"` otherwise.

### 3. Existing Tests Updated / Verified
- **UPDATED — `:shared` `DisplaySettingsTest`**: add tests for `CLOUD_COVER_HOUR_SLIDER` (`8..20`, default `12`), `clampCloudCoverHour` (`0..23`), `sanitized`, `diffFrom`, and `approximateCurrentHour` (`00:15 → 0`, `06:20 → 6`, `08:29 → 8`, `08:30 → 9`, `13:01 → 13`, `22:15 → 22`, `23:45 → 0`).
- **UPDATED — `:shared` `DailyNoonCloudCoverTest` & `DailyNoonCloudColumnTest`**: add tests for custom hours across `0..23` (both in-slider and off-slider), `SettledForecastPick` at custom hours, and `forColumn` preferring `hourly` first on past/today/future before falling back to `frozenPercent` / `rowPercent`.
- **UPDATED — `:shared` `DailyHourlySummariesTest` & `DaySourceComparisonTest`**: verify `cloudCoverHour` parameter controls `Summary.noonCloudPercent` and `DaySourceComparison.Row.noonCloudPercent`.
- **VERIFIED (existing guards)** — `:app` `LocaleResourceParityTest`, `HardcodedUserFacingStringTest`, `SettingsSectionOrderRoboTest`; `:desktop` `SettingsWindowSectionsTest`.

### 4. End-of-task Gate & Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify Settings UI on both Android emulator and Desktop app (slider `8am–8pm`, `"Set to current hour (...)"` button snapping to rounded current hour `0..23`, daily bars/icons and Forecast Comparison table + legend updating immediately).
