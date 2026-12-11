# Remove Detailed Statistics and Months view buttons from Forecast Comparison (and dead Statistics screen)

## User Prompts

1. `I noticed on emulator that at bottom there is:`
   `1) Detailed Statistics`
   `2) Month view`
   `Don't see these on desktop.`
   `For the sake of parity, suggest deleting those on android.`

## Evidence & Current Behavior

- Verified on `emulator-5554`: the currently focused screen is `com.weatherwidget.ui.ForecastComparisonActivity`.
- At the bottom of the Accuracy card in [activity_forecast_comparison.xml](../app/src/main/res/layout/activity_forecast_comparison.xml) (lines 663–691), Android renders two buttons wired in [ForecastComparisonActivity.kt](../app/src/main/java/com/weatherwidget/ui/ForecastComparisonActivity.kt):
  1. `detailed_stats_button` ("Detailed Statistics") — launches `StatisticsActivity`. This is the **only** entry point to `StatisticsActivity` in the app.
  2. `months_view_button` ("Months view") — launches `MonthsViewActivity`. This is a duplicate shortcut; `MonthsViewActivity` remains accessible from the widget header (`months_view_icon` / `months_view_touch_zone`), fullscreen widget (`fullscreen_btn_months`), and `MainActivity` (`open_months_view_button`).
- Desktop's [ForecastComparisonWindow.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/ForecastComparisonWindow.kt) ends immediately after the Temperature and Rain amount accuracy tables with neither button (Months view is opened from the desktop widget popup header via `HeaderButton.MONTHS`).
- Desktop still carries unreachable dead code for [StatisticsWindow.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/StatisticsWindow.kt): `statsVisible` in [DesktopUiApplication.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopUiApplication.kt) is initialized to `false` and never set to `true`.
- `StatisticsActivity` was also the only UI calling `AccuracyPreferences.setBaselineField(...)`. Desktop's `DesktopAccuracyCalculator` always uses `AccuracyBaselineField.DEFAULT` (`NATIVE_ACTUAL`). If `AccuracyPreferences` remained wired into Android's `AccuracyCalculator` after deleting `StatisticsActivity`, an upgraded Android user who previously selected `BLENDED_LOCATION` would be stuck on it permanently with no UI to switch back and would diverge from desktop.

## Proposed Fix

Remove the two buttons from Android's Forecast Comparison screen and clean up the now-unreachable Statistics screen on both platforms so Android and desktop match:

1. **`:app` (Android)**
   - [activity_forecast_comparison.xml](../app/src/main/res/layout/activity_forecast_comparison.xml) & [ForecastComparisonActivity.kt](../app/src/main/java/com/weatherwidget/ui/ForecastComparisonActivity.kt): Remove `detailed_stats_button` and `months_view_button`, their click listeners, and their `DataScreenStyler.pillButton(...)` entries.
   - Delete the now-unreachable Statistics screen and its adapters/layouts:
     - `app/src/main/java/com/weatherwidget/ui/StatisticsActivity.kt`
     - `app/src/main/java/com/weatherwidget/ui/DailyAccuracyAdapter.kt`
     - `app/src/main/java/com/weatherwidget/ui/DailyRainAccuracyAdapter.kt`
     - `app/src/main/res/layout/activity_statistics.xml`
     - `app/src/main/res/layout/item_daily_accuracy.xml`
     - `app/src/main/res/layout/item_daily_rain_accuracy.xml`
   - [AndroidManifest.xml](../app/src/main/AndroidManifest.xml): Remove the `<activity android:name=".ui.StatisticsActivity" ... />` declaration.
   - Delete `app/src/main/java/com/weatherwidget/stats/AccuracyPreferences.kt` and update [AccuracyCalculator.kt](../app/src/main/java/com/weatherwidget/stats/AccuracyCalculator.kt) to use `AccuracyBaselineField.DEFAULT` (matching `DesktopAccuracyCalculator`; any legacy `accuracy_baseline_field` preference key on upgraded installs is ignored cleanly).
   - Remove the now-unused Statistics-only string resources from all 20 `app/src/main/res/values*/strings.xml` files: `statistics`, `view_detailed_statistics`, `stats_summary_title`, `stats_loading`, `stats_daily_breakdown`, `stats_rain_accuracy`, `stats_baseline_heading`, `stats_baseline_native_actual`, `stats_baseline_blended_location`, `stats_baseline_explainer_native`, `stats_baseline_explainer_blended`, `stats_baseline_vs_source`, `stats_baseline_blend_fallback`, `stats_no_weather_data`, `stats_no_history_yet`, `stats_source_line`, `stats_source_no_data`, `stats_error_loading`, `label_location_actual`, `label_forecast`, `label_error`, `label_rain_day`, `label_rain_night`, `label_rain_total`, `rain_pred_act_format`, and `rain_paired_hours`. Keep `months_view_open` (still used by `widget_weather.xml`, `activity_fullscreen_widget.xml`, and `activity_main.xml`).
   - Keep `MonthsViewActivity` and its primary entry points unchanged.

2. **`:desktop`**
   - Delete dead `desktop/src/main/kotlin/com/weatherwidget/desktop/StatisticsWindow.kt`.
   - [DesktopUiApplication.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopUiApplication.kt): Remove the dead `statsVisible`, `statsShowRequestId`, and `StatisticsWindow(...)` block (and any resulting unused icon import).

3. **`:shared`**
   - Keep `AccuracyBaselineField`, `AccuracyBreakdown`, `AccuracyPure`, and `RainAccuracyRunner` intact (used by Forecast Comparison accuracy tables and shared tests); update the stale KDoc mention of the statistics screen in [AccuracyBaselineField.kt](../shared/src/main/kotlin/com/weatherwidget/shared/stats/AccuracyBaselineField.kt).

4. **Living Docs (`arch/`)**
   - [arch/daily-history-extremes.md](../arch/daily-history-extremes.md): Remove the stale reference to "and the Statistics day/night list" in the Rain amount accuracy section.

## Verification

### New Integration Tests
- Android Robolectric (`AccuracyCalculatorIntegrationTest.kt`): Add a regression test verifying `AccuracyCalculator` always scores against `AccuracyBaselineField.DEFAULT` (`NATIVE_ACTUAL`) even when a legacy `accuracy_baseline_field = blended_location` key is present in `weather_prefs`.

### New Unit / UI Tests
- Android Robolectric (`ForecastComparisonActualsVisibilityTest.kt` or focused Robolectric test): Verify `ForecastComparisonActivity`'s inflated layout has no `detailed_stats_button` or `months_view_button` and renders the accuracy tables cleanly.

### Existing Tests Updated
- [AccuracyCalculatorIntegrationTest.kt](../app/src/test/java/com/weatherwidget/stats/AccuracyCalculatorIntegrationTest.kt): Drop the removed `AccuracyPreferences` constructor argument when instantiating `AccuracyCalculator`.
- [DesktopWindowBringToFrontIntegrationTest.kt](../desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopWindowBringToFrontIntegrationTest.kt): Remove the `StatisticsWindow.kt` check.
- `LocaleResourceParityTest` (existing): Automatically verifies all 20 `strings.xml` locales stay in sync after removing the unused keys.

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Open Forecast Comparison on `emulator-5554` (and Desktop) and visually verify both buttons are gone from the bottom of the Accuracy card while Temperature and Rain accuracy tables remain intact, and Months view still opens from the widget header.
