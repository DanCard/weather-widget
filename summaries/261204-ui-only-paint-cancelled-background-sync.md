# Session Summary: Overlapping `uiOnly` Repaint Cancelled Fresh-Data Daily Paint

## User Prompts

1. `Fold-4 : On daily forecast view says chance of rain is 13%.  On "history of forecasts" says chance of rain is 19% for meteo api.`
2. `Add logging if this isn't easy to figure out`
3. `It seems to have fixed itself.`
4. `yes`
5. `write above summary of changes to summaries/ dir`

## Root Cause

Evidence from Fold-4 (`RFCT70G352Y`) database (`weather_database`), widget dump (`widget-392.png`), and logcat on 2026-12-04:

1. **07:06:46–07:06:47**: User toggled widget 392 (`DAILY`) to `OPEN_METEO`. The interaction immediately painted the cached forecast from `2026-12-03 22:00:20` (**13%** daytime rain) and started an inline refresh (`stale_on_toggle_api`).
2. **07:06:48–07:06:49**: The fresh `OPEN_METEO` fetch completed and persisted **19%** (`hourlyDayPrecipMax=19`, `daytimePrecipProbability=19`) to SQLite — which "History of Forecasts" read directly.
3. **07:06:51–07:06:53**: The fresh-data paint (`uiOnly=false`, `JobType.BACKGROUND_SYNC`) started rendering widget 392 and computed `day=19` (`DailyViewLogic: resolveDailyLabelPrecip ... date=2026-12-04 source=OPEN_METEO day=19`), but was cancelled mid-render at `07:06:52.934` by an overlapping `uiOnly=true` repaint (`clear_refresh_notice`, followed 180 ms later by `prior_day_cloud`, both using `JobType.UI_PAINT`).
4. In `WidgetUpdateTracker.trackJob`, `BACKGROUND_SYNC` was prevented from cancelling `UI_PAINT`, **but `UI_PAINT` was allowed to cancel an active `BACKGROUND_SYNC`**. Because `WidgetViewModeDispatcher` skips `uiOnly=true` repaints for `DAILY` widgets (`state=skipped_ui_only`), cancelling the `BACKGROUND_SYNC` paint left widget 392 stranded on the pre-fetch **13%** until a later non-`uiOnly` repaint ran.

## Summary of Changes

1. **[WidgetUpdateTracker.kt](../app/src/main/java/com/weatherwidget/widget/WidgetUpdateTracker.kt)**:
   - Updated `trackJob` so `JobType.UI_PAINT` does not cancel an active `JobType.BACKGROUND_SYNC` paint on the same widget (`INTERACTION` and a newer `BACKGROUND_SYNC` still supersede it).
   - Added a `Log.d` diagnostic log (`Cancelling <old> paint for widget=<id> (superseded by <new>)`) when an active paint is cancelled.
2. **[WidgetUpdateTrackerTest.kt](../app/src/test/java/com/weatherwidget/widget/WidgetUpdateTrackerTest.kt)**:
   - Added unit tests verifying `UI_PAINT` does not cancel `BACKGROUND_SYNC`, while `INTERACTION` and newer `BACKGROUND_SYNC` jobs still do.
3. **[WidgetPaintCoordinatorConcurrentUiOnlyTest.kt](../app/src/test/java/com/weatherwidget/widget/WidgetPaintCoordinatorConcurrentUiOnlyTest.kt)**:
   - Added a Robolectric integration test reproducing an overlapping `uiOnly=true` repaint (`JobType.UI_PAINT`) arriving mid-render of a `BACKGROUND_SYNC` paint and verifying the fresh-data paint completes without cancellation.
4. **[forecast-and-observation-cadence.md](../arch/forecast-and-observation-cadence.md)**:
   - Documented the same-widget `WidgetUpdateTracker.trackJob` replacement rule under *Multi-widget render prioritization and interaction preemption*.

## Verification

- Focused tests (`./gradlew :app:testDebugUnitTest --tests com.weatherwidget.widget.WidgetUpdateTrackerTest --tests com.weatherwidget.widget.WidgetPaintCoordinatorConcurrentUiOnlyTest`): passed.
- End-of-task gate (`./scripts/staggered-tests.sh --install`): passed (7,650 JVM unit tests, 132/132 emulator tests on `Generic_Foldable_API36`, dex budget 0 over limit, `installDebug` on 3 connected devices including Fold-4).
