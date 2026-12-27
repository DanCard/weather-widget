# Plan: Desktop-Parity Hardware Keyboard Shortcuts on Android

## User Prompts
1. In android full screen widget should the keys that control desktop  work the same on android?
2. yes, implement keys on android

## Motivation & Evidence
- Desktop's main popup window ([DesktopWindowHosts.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopWindowHosts.kt)) and data windows (`ForecastComparisonWindow`, `CurrentObservationsWindow`) support hardware keyboard shortcuts:
  - Main window: `Esc` (close), `←` / `→` (pan), `↑` / `↓` (cycle source backward/forward), `Space` (cycle view `DAILY → TEMPERATURE → CLOUD_COVER → PRECIPITATION → DAILY`), `t` / `c` / `r` (jump to temperature/cloud/rain), `Home` (header Home button action).
  - Forecast Comparison: `Esc` (close), `↑` / `↓` (cycle source), `←` / `→` (previous / next day).
  - Current Observations: `Esc` (close), `↑` / `↓` (cycle source).
- Android's `FullscreenWidgetActivity`, `ForecastComparisonActivity`, and `CurrentObservationsActivity` currently handle none of these keys, even though they are frequently used with physical keyboards on emulators, foldables/tablets (DeX / Bluetooth keyboards), and Chromebooks.

## Proposed Design (Shared `:shared` Router + Thin Platform Adapters)

### 1. Shared Key Router (`shared/src/main/kotlin/com/weatherwidget/shared/util/WidgetKeyShortcuts.kt`)
- Platform-agnostic `WidgetKeyShortcuts`:
  - `enum class Key { ESCAPE, SPACE, T, C, R, HOME, LEFT, RIGHT, UP, DOWN }`
  - `sealed class MainAction`: `Close`, `Pan(val left: Boolean)`, `CycleSource(val forward: Boolean)`, `SetView(val mode: ViewMode, val keyName: String)`, `Home`
  - `sealed class SourceWindowAction`: `Close`, `CycleSource(val forward: Boolean)`, `StepHorizontal(val left: Boolean)`
  - `resolveMain(key, currentView, hasModifier)`: returns `null` when `Ctrl`/`Alt`/`Meta` modifier is pressed; otherwise resolves `Space` via `GraphSelector.nextWithDaily(currentView)`, `T`/`C`/`R` via `GraphSelector.forKey(...)`, `Esc` → `Close`, `Home` → `Home`, `Left`/`Right` → `Pan`, `Down`/`Up` → `CycleSource(forward = true/false)`.
  - `resolveSourceWindow(key, hasModifier)`: returns `null` when modifier is pressed; resolves `Esc`, `Up`/`Down`, `Left`/`Right`.
  - `nextSourceIndex(currentIndex, size, forward)`: shared wrap-around index calculation for forward/backward cycling across all Android activities and desktop.
- Refactor desktop's `handlePopupPreviewKeyEvent`, `handlePopupKeyEvent`, and `handleSourceWindowKeyEvent` in `DesktopWindowHosts.kt` to delegate to `WidgetKeyShortcuts` so both platforms share one single source of truth.

### 2. Android Thin Adapters (`:app`)
- Add tiny helper `AndroidKeyShortcuts` (`app/src/main/java/com/weatherwidget/ui/AndroidKeyShortcuts.kt`) that maps Android `KeyEvent` (`KEYCODE_ESCAPE`, `KEYCODE_SPACE`, `KEYCODE_T`, `KEYCODE_C`, `KEYCODE_R`, `KEYCODE_MOVE_HOME`, `KEYCODE_DPAD_LEFT/RIGHT/UP/DOWN`) → `WidgetKeyShortcuts.Key?`, ignores events when `event.isCtrlPressed || event.isAltPressed || event.isMetaPressed`, and skips interception if a text input (`EditText`) currently has focus.
- **`FullscreenWidgetActivity.dispatchKeyEvent`:**
  - Resolves via `WidgetKeyShortcuts.resolveMain(key, state.viewMode, hasModifier)`.
  - Consumes both `ACTION_DOWN` (executes action) and `ACTION_UP` (prevents a focused header button from treating `Space` as a click or D-pad keys from shifting focus away).
  - `Close` dismisses active overlay or closes (`finish()`), `Pan` calls `stepNav(left)`, `CycleSource` calls `cycleSource(forward)`, `SetView` switches view (clearing `monthsView`), `Home` calls the exact same `performHomeAction()` helper as `btnHome` (only consuming `Home` when a home action exists or exiting fullscreen just like `btnHome`).
- **`ForecastComparisonActivity.dispatchKeyEvent`:**
  - Resolves via `WidgetKeyShortcuts.resolveSourceWindow`: `Esc` → `finish()`, `↑`/`↓` → `cycleApiSource(forward)`, `←`/`→` → `navigateToDay(targetLocalDate.minusDays/plusDays(1))`.
- **`CurrentObservationsActivity.dispatchKeyEvent`:**
  - Resolves via `WidgetKeyShortcuts.resolveSourceWindow`: `Esc` → `finish()`, `↑`/`↓` → `cycleSource(forward)` (leaving `←`/`→` unconsumed).

### 3. Living Docs
- Update the "Desktop main-window keys" paragraph in `arch/ARCHITECTURE.md` to document shared `WidgetKeyShortcuts` covering both desktop windows and Android `FullscreenWidgetActivity`, `ForecastComparisonActivity`, and `CurrentObservationsActivity`.

## Verification & Testing Plan

### New Unit / UI Tests
1. **`WidgetKeyShortcutsTest` (`:shared`, ShortDuration):**
   - Verifies every main-window key (`Esc`, `Space` 4-step cycle, `T`/`C`/`R`, `Home`, `←`/`→`, `↑`/`↓`), source-window keys, modifier suppression (`Ctrl`/`Alt`/`Meta`), and `nextSourceIndex` wrap-around forward and backward.
2. **`AndroidKeyShortcutsTest` (`:app` Robolectric):**
   - Verifies Android `KeyEvent` → `WidgetKeyShortcuts.Key` mapping, modifier pass-through, `EditText` focus pass-through, and `ACTION_UP` consumption for handled keys.
   - Verifies `FullscreenWidgetActivity` key dispatch behavior (cycling views with `Space`, jumping with `T`/`C`/`R`, panning with `←`/`→`, cycling sources backward/forward with `↑`/`↓`, `Home`, and `Esc` closing without triggering focused button clicks).

### New Integration Tests
- Real `ActivityScenario` / Robolectric dispatch test driving `dispatchKeyEvent` on `FullscreenWidgetActivity` / `ForecastComparisonActivity` / `CurrentObservationsActivity` (or existing Robolectric UI harness) + existing desktop Compose integration tests (`DesktopPopupViewKeysTest`, `DesktopHomeKeyTest`, `DesktopForecastComparisonArrowKeysTest`) verifying desktop parity after refactoring `DesktopWindowHosts` onto `WidgetKeyShortcuts`.

### Existing Tests Updated
- `DesktopPopupViewKeysTest`, `DesktopHomeKeyTest`, `DesktopForecastComparisonArrowKeysTest` continue passing unchanged against the shared `WidgetKeyShortcuts` router.

### Runtime Verification
- Full cross-platform gate + deploy: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live on `emulator-5554` by sending hardware key events (`adb shell input keyevent KEYCODE_SPACE`, `KEYCODE_T`, `KEYCODE_C`, `KEYCODE_R`, `KEYCODE_DPAD_DOWN`, `KEYCODE_DPAD_UP`, `KEYCODE_ESCAPE`) into `FullscreenWidgetActivity` and confirming `VIEW_KEY` logcat + state transitions.
