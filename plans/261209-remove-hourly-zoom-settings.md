# Remove Hourly Zoom settings (always include 2-day view and 4-hour narrow zoom)

## User Prompts

1. `Settings: Remove Hourly zoom settings.  Default to always include 2 day view and 4 hour hourly zoom.`

## Evidence & Current Behavior

- Both Android ([activity_settings.xml](../app/src/main/res/layout/activity_settings.xml), [SettingsActivity.kt](../app/src/main/java/com/weatherwidget/ui/SettingsActivity.kt)) and Desktop ([SettingsWindow.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/SettingsWindow.kt)) currently render an **Hourly Zoom** card (`SettingsSection.HOURLY_ZOOM`) with two settings backed by shared `DisplaySettings`:
  1. `narrowZoomSpanHours` (`4..8h`, default `4h`) — slider controlling the span of `ZoomStage.NARROW`.
  2. `multiDayZoomEnabled` (default `false`) — toggle gating whether `ZoomStage.TWO_DAY` (`48h`: 36 h back / 12 h forward) is included in the tap/click zoom cycle.
- Because `multiDayZoomEnabled` defaulted to `false`, tapping/clicking hourly graphs only cycled `WIDE ↔ NARROW`, and persisted Android `WidgetStateManager` / Desktop `config.json` files could carry custom narrow spans (`5..8h`) or keep `TWO_DAY` disabled.

## Proposed Fix

Remove the **Hourly Zoom** settings section and its backing preference fields across `:shared`, `:app`, and `:desktop`, making the hourly zoom cycle unconditionally `WIDE (18 h) → NARROW (4 h: 2 h back / 2 h forward) → TWO_DAY (48 h: 36 h back / 12 h forward) → WIDE`:

1. **`:shared`**
   - `SettingsSection.kt`: Remove `HOURLY_ZOOM`.
   - `DisplaySettings.kt`: Remove `narrowZoomSpanHours`, `multiDayZoomEnabled`, `NARROW_ZOOM_SPAN`, and `DEFAULT_MULTI_DAY_ZOOM_ENABLED` (along with their entries in `sanitized()` and `diffFrom()`).
   - `ZoomStage.kt`:
     - Simplify `next()` to always cycle `WIDE → NARROW → TWO_DAY → WIDE` (drop `multiDayEnabled`).
     - Simplify `window()` so `NARROW` is always 4 h (`backHours = 2, forwardHours = 2, navJump = 1, labelInterval = 1, smoothIterations = 1`) with no `narrowSpanHours` parameter.
     - Simplify `nearestByTotalSpan(totalSpanHours: Int)` (no `narrowSpanHours` parameter) and remove `ZoomStage.resolve(...)` since `TWO_DAY` is always reachable.
     - Preserve enum declaration order (`WIDE=0, NARROW=1, TWO_DAY=2`) for legacy ordinal persistence compatibility.
   - `ZoomWindow.kt` (`HourlyZoomRules`): Replace `MIN_NARROW_SPAN_HOURS` / `MAX_NARROW_SPAN_HOURS` / `DEFAULT_NARROW_SPAN_HOURS` / `clampNarrowSpan` with `const val NARROW_SPAN_HOURS = 4`; keep `navJumpHours`, `labelIntervalForSpan`, `smoothIterationsForSpan`, `isDateMode`, and `footerLabelInterval` working identically for continuous desktop/fullscreen zoom and narrow widgets.
   - `HourlyZoomCurve.kt`: Keep continuous wheel/pinch curve shape unchanged (preserving the `backHours = 4` forward inflection anchor); simplify `zoomFactorForStage(stage)`, `nearestStage(zoomFactor)`, and `windowFor(zoomFactor)` to drop `narrowSpanHours` and `narrowZoomFactors` (`NARROW` maps directly to `0f` = 2 h back / 2 h forward).
   - `InteractiveWeatherState.kt` (`InteractiveWeatherController`): Simplify `toggleHourlyZoomStage(state, tappedOffsetHours)` to drop `narrowSpanHours` and `multiDayZoomEnabled`.

2. **`:app` (Android)**
   - `activity_settings.xml` & `SettingsActivity.kt`: Remove the Hourly Zoom section (`hourly_zoom_seekbar`, `hourly_zoom_value`, `hourly_zoom_two_day_switch`, `setupHourlyZoomSpan`, `setupTwoDayZoomToggle`).
   - `res/values*/strings.xml` (all 21 locales): Remove unused `hourly_zoom_title`, `hourly_zoom_description`, `hourly_zoom_two_day_label`, `hourly_zoom_two_day_description`, `hourly_zoom_value`, `hourly_zoom_min`, and `hourly_zoom_max` strings.
   - `WeatherDisplayPreferences.kt` & `WidgetStateManager.kt`: Remove `hourlyNarrowSpanHours` / `setHourlyNarrowSpanHours`, `multiDayZoomEnabled` / `setMultiDayZoomEnabled`, and their `SharedPreferences` keys (`hourly_narrow_span_hours`, `hourly_multi_day_zoom_enabled`); leftover keys from upgraded installs are ignored cleanly.
   - `WidgetPresentationStateStore.kt`: Remove `narrowSpanHours` and `multiDayZoomEnabled` constructor lambdas; decode persisted `WIDE` / `NARROW` / `TWO_DAY` directly without coercing `TWO_DAY` away, and advance via `zoom(widgetId).next()`.
   - `FullscreenWidgetActivity.kt`: Remove `getNarrowZoomSpanHours()` / `isMultiDayZoomEnabled()` plumbing when reading `HourlyZoomCurve` or calling `InteractiveWeatherController.toggleHourlyZoomStage`.

3. **`:desktop`**
   - `SettingsWindow.kt`: Remove the `SettingsSection.HOURLY_ZOOM` card and `HourlyZoomSpan` composable.
   - `DesktopConfig.kt` & `DesktopUiApplication.kt`: Remove `narrowZoomSpanHours` and `multiDayZoomEnabled` from `DesktopSettings`, and remove the now-dead `resnapNarrowZoomAfterSpanChange`, `repairStaleNarrowZoomFactor`, and `zoomFactorBeforeResnap` plumbing. Existing `config.json` files containing those old keys continue to load cleanly via `Json { ignoreUnknownKeys = true }` and drop them on next save.
   - `DesktopWidgetPopup.kt` & `DesktopGraphUtils.kt`: Drop `narrowSpanHours` / `multiDayZoomEnabled` arguments from `toggleHourlyZoomStage` and `zoomFactorForStage`.

4. **Living docs (`arch/ARCHITECTURE.md`)**
   - Note that the hourly tap/click zoom cycle always includes `WIDE (18 h) → NARROW (4 h) → TWO_DAY (48 h) → WIDE` with no Settings controls.

## Verification

### New Integration Tests
- Android Robolectric (`ZoomCycleRoboTest.kt`): Verify a widget on a fresh or upgraded `SharedPreferences` store (even with legacy `hourly_multi_day_zoom_enabled = false` and `hourly_narrow_span_hours = 8` written to prefs) always resolves `NARROW` to 4 h (2 back / 2 forward) and cycles `WIDE → NARROW → TWO_DAY → WIDE`.
- Desktop (`DesktopConfigSavePolicyTest.kt` / `NarrowZoomSpanDisplayedHoursTest.kt`): Verify loading a legacy `config.json` containing `"narrowZoomSpanHours": 8, "multiDayZoomEnabled": false` succeeds cleanly, drops the removed keys on save, and tap-cycling always traverses `WIDE (18 h) → NARROW (4 h) → TWO_DAY (48 h) → WIDE`.

### New Unit / UI Tests
- Android Robolectric (`SettingsSectionOrderRoboTest.kt`): Confirms `SettingsActivity` matches `SettingsSection.forPlatform(Platform.ANDROID)` with `Hourly Zoom` absent.
- Desktop Compose UI (`SettingsWindowSectionsTest.kt`): Confirms `SettingsWindow` matches `SettingsSection.forPlatform(Platform.DESKTOP)` with `Hourly Zoom` absent.

### Existing Tests Updated
- Remove obsolete tests exclusively guarding the deleted settings/resnap helpers: `HourlyZoomSpanSettingRoboTest.kt`, `NarrowSpanResnapTest.kt`, `RepairStaleNarrowZoomFactorTest.kt`.
- Update shared tests (`SettingsSectionTest.kt`, `DisplaySettingsTest.kt`, `ZoomStageTest.kt`, `ZoomWindowTest.kt`, `HourlyZoomCurveTest.kt`, `TapOffsetHoursTest.kt`, `InteractiveWeatherControllerTest.kt`, `SharedNarrowSpanDisplayedHoursTest.kt`), Android tests (`WidgetStateManagerTest.kt`, `ZoomCycleRoboTest.kt`, `TemperatureTouchRoutingRoboTest.kt`, `PrecipTouchRoutingInstrumentedTest.kt`, `HardcodedUserFacingStringTest.kt`), and Desktop tests (`SettingsDraftRebaseTest.kt`, `DesktopConfigSavePolicyTest.kt`, `NarrowZoomSpanDisplayedHoursTest.kt`) for the fixed 4 h `NARROW` span and always-on `TWO_DAY` stage.

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Open Settings on Desktop (and inspect Android Settings / emulator) to confirm the Hourly Zoom card is gone and tapping/clicking an hourly graph cycles `WIDE (18 h) → NARROW (4 h) → TWO_DAY (48 h) → WIDE`.
