# Sync Android Fullscreen display mode back to the home-screen widget

## User Prompts

1. `Android: Full screen display.  When I change the display in full screen display and go back to the widget, I want the widget to reflect the mode that the full screen widget was in.  For example if while I'm in the full screen display and change to hourly display, then when I go back to widget I want to see the same hourly display.`
2. Confirmed Back button choice: Back closes Fullscreen directly from Hourly/Daily (after dismissing any floating popup) and syncs the current Hourly mode to the widget; header Home button / temp tap still switches Hourly → Daily inside Fullscreen.

## Evidence & Current Behavior

- Opening [FullscreenWidgetActivity.kt](../app/src/main/java/com/weatherwidget/ui/FullscreenWidgetActivity.kt) from a home-screen widget passes `AppWidgetManager.EXTRA_APPWIDGET_ID` along with the widget's `viewMode`, `source`, `dateOffset`, `hourlyOffset`, and `zoomStage` (via `TemperatureTouchTargets.setupFullscreenShortcut`). When opened from `MainActivity`, `resolveDefaultWidgetId()` resolves the first placed `WeatherWidgetProvider` widget (if any).
- Switching the **weather source** inside Fullscreen already syncs back to the widget immediately via `DataScreenSourceSwitch.launch(...)`.
- However, changing the **display mode, pan offset, or zoom** (`applyState(...)` updating `state: InteractiveWeatherState`) stays purely in memory inside `FullscreenWidgetActivity`:
  - `onPause()` only unregisters the source listener and cancels tick jobs — it never writes `state` back to `WidgetStateManager` or repaints the widget.
  - Because `WidgetSourceSwitchHost` reads `WidgetStateManager.getViewMode(appWidgetId)`, even a source switch inside Fullscreen repaints the widget in the widget's *old* view mode rather than Fullscreen's current mode.
- **Note on Android Back button (`handleBack()`):** Currently `FullscreenWidgetActivity.handleBack()` calls `InteractiveWeatherController.backAction(state)`, which maps `Hourly → Daily` and `Months → Daily` inside Fullscreen before a second Back closes the Activity. That means:
  - Leaving Fullscreen via the **Close (`X`)** button or **Home / Recents** gesture keeps the current mode (e.g., Hourly).
  - Pressing **Android Back** while in Hourly reverts Fullscreen to Daily first, so a second Back would return to the widget in Daily unless Back closes Fullscreen directly (leaving the header Home button / temp tap to return to Daily inside Fullscreen).

## Proposed Fix

1. **Atomic presentation persistence (`:app`)**
   - [WidgetPresentationStateStore.kt](../app/src/main/java/com/weatherwidget/widget/WidgetPresentationStateStore.kt) & [WidgetStateManager.kt](../app/src/main/java/com/weatherwidget/widget/WidgetStateManager.kt):
     - Add `syncPresentation(widgetId, viewMode, dateOffset, hourlyOffset, zoom): Boolean` that compares the incoming state against the widget's persisted `WidgetPresentationState` (comparing `viewMode`, plus `dateOffset` in `DAILY` or `hourlyOffset` + `zoom` in hourly modes).
     - When changed, atomically writes the updated fields in a single `SharedPreferences.Editor` transaction (updating `graphAnchorMs` alongside `hourlyOffset` + `zoom` when `viewMode.isHourly`, and updating `viewMode` + `dateOffset` when `DAILY`) and returns `true`; when already identical, returns `false` without touching prefs.

2. **Widget repaint entry point (`:app`)**
   - [WidgetIntentActionHandler.kt](../app/src/main/java/com/weatherwidget/widget/handlers/WidgetIntentActionHandler.kt):
     - Add `syncPresentationFromFullscreen(context, appWidgetId, repository)` that acquires `WidgetInteractionCoordinator.withWidgetLock(appWidgetId)` and repaints the single widget from cache using `partialPush = false` (full `updateAppWidget` so Daily ↔ Hourly layout visibility and touch targets switch cleanly) and `Origin.USER_INTERACTION` (which automatically honors `TestModeWidgetGuard`), logging `WIDGET_RENDER_OK` with `path=fullscreen_sync`.

3. **Fullscreen lifecycle & source-switch sync (`:app`)**
   - [FullscreenWidgetActivity.kt](../app/src/main/java/com/weatherwidget/ui/FullscreenWidgetActivity.kt):
     - Track `presentationSyncDirty: Boolean` (saved/restored across configuration changes in `onSaveInstanceState`). Set it to `true` whenever `applyState(next)` transitions `state` (so opening Fullscreen from the launcher icon and immediately closing without changing anything does not overwrite an existing widget's mode).
     - Map `state: InteractiveWeatherState` to widget presentation fields:
       - `viewMode = state.viewMode` (`DAILY`, `TEMPERATURE`, `CLOUD_COVER`, `PRECIPITATION`; Months view has `viewMode == ViewMode.DAILY`, mapping cleanly to Daily since home-screen widgets have no inline Months view).
       - `dateOffset = state.dateOffset`
       - `hourlyOffset = state.hourlyOffset`
       - `zoom = HourlyZoomCurve.nearestStage(state.zoomFactor)`
     - In `onPause()`: when `!isChangingConfigurations && presentationSyncDirty && appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID`, call `widgetStateManager.syncPresentation(...)` synchronously and, if it returned `true`, launch `WidgetIntentActionHandler.syncPresentationFromFullscreen(...)` on `applicationIoScope` (so `finish()` does not cancel the paint). Clear `presentationSyncDirty = false`.
     - In `switchSource(...)`: if `presentationSyncDirty && appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID`, persist `widgetStateManager.syncPresentation(...)` synchronously before `DataScreenSourceSwitch.launch(...)` and clear `presentationSyncDirty = false`, so the source switch repaints the widget in Fullscreen's current mode in a single pass.
   - **Android Back button in Fullscreen (`InteractiveWeatherController.backAction`):**
     - Dismiss any floating overlay first; otherwise, from `monthsView` return to `DAILY`, and from any Hourly or Daily mode return `null` so Android Back closes `FullscreenWidgetActivity` directly and syncs the current Hourly/Daily mode to the widget (the header Home button and left temp tap still switch Hourly → Daily inside Fullscreen).

4. **Living Docs (`arch/`)**
   - Update [arch/ARCHITECTURE.md](../arch/ARCHITECTURE.md) in the Fullscreen section to document presentation sync back to the home-screen widget (and Back behavior if changed).

## Verification

### New Integration Tests
- Android Robolectric (`FullscreenWidgetRoboTest.kt`):
  - Launch `FullscreenWidgetActivity` with a real `appWidgetId` starting in `DAILY`, switch to `TEMPERATURE` (and pan/zoom), pause/close the activity, and verify `WidgetStateManager` persisted `ViewMode.TEMPERATURE`, the updated `hourlyOffset`, and `ZoomStage` for that `appWidgetId`.
  - Verify switching to `CLOUD_COVER` and `PRECIPITATION`, as well as panning in `DAILY` and returning from `TEMPERATURE → DAILY`, syncs each mode back to `WidgetStateManager`.
  - Verify opening Fullscreen with no user changes (`presentationSyncDirty == false`) or rotating the screen (`isChangingConfigurations`) does not overwrite the widget's persisted state.
  - Verify switching source after changing mode in Fullscreen persists the new mode before `DataScreenSourceSwitch` paints.

### New Unit / UI Tests
- Android JVM/Robolectric (`WidgetPresentationStateStoreTest` / `WidgetStateManagerTest`): Verify `syncPresentation(...)` returns `false` on no-op, writes `viewMode`/`dateOffset`/`hourlyOffset`/`zoom`/`graphAnchorMs` atomically when changed, and clamps offsets cleanly.
- If Option A is approved: update `InteractiveWeatherControllerTest.kt` and add a Back-press Robolectric test verifying pressing Back in Hourly closes Fullscreen while syncing `TEMPERATURE` to the widget.

### Existing Tests Updated
- Update `InteractiveWeatherControllerTest.kt` only if Option A changes `backAction`.

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install`.
- Verify on emulator/device: open Fullscreen from a Daily home-screen widget, switch to Hourly (Temperature / Cloud / Precip), return to the home screen, and confirm the home-screen widget now displays the same Hourly mode (and vice versa back to Daily).
