# Android Fullscreen: Show Home button on primary API in Daily view to exit fullscreen

## User Prompts

1. `Android: In full screen mode add home screen button for primary api in daily forecast view.  Home button exits full screen mode.`
2. `yes`

## Context & Evidence

- In Android's `FullscreenWidgetActivity` (`app/src/main/java/com/weatherwidget/ui/FullscreenWidgetActivity.kt`), the header Home button (`fullscreen_btn_home` / `ic_home`) is currently shown when:
  - viewing an hourly graph (`s.isHourly`) → returns to Daily view,
  - viewing the Months view (`s.isMonths`) → returns to today's Daily view,
  - viewing Daily on a non-primary API (`PreferredSourceHome.HomeAction.RESET_SOURCE`) → switches to the primary API, or
  - viewing Daily on the primary API with today panned off-screen (`PreferredSourceHome.HomeAction.RECENTER_TODAY`) → recenters on today.
- When already in the **Daily forecast view on the primary API with today in view** (`PreferredSourceHome.homeAction(...) == null`), `FullscreenWidgetActivity.updateHeader` currently sets `btnHome.visibility = View.GONE`, and `InteractiveWeatherController.homeAction` returns a no-op `HomeOutcome(state)`.
- The user explicitly scoped this change to **Android full-screen mode** (`FullscreenWidgetActivity`); Desktop and home-screen widgets remain unchanged.

## Design

### 1. Shared (`:shared`)

- **`InteractiveWeatherState.kt` (`shared/src/main/kotlin/com/weatherwidget/shared/ui/InteractiveWeatherState.kt`):**
  - Extend `InteractiveWeatherController.HomeOutcome` with `val exitFullscreen: Boolean = false`.
  - In `InteractiveWeatherController.homeAction(...)`, when `!state.isHourly && !state.monthsView && preferredSourceAction == null` (Daily view on the primary API with today in view — or no switch/recenter action available), return `HomeOutcome(state = state, exitFullscreen = true)` instead of a no-op.
  - All existing Home transitions remain intact:
    - Hourly → Daily
    - Months → today's Daily
    - Daily (non-primary API) → switch to primary API
    - Daily (primary API, today panned off-screen) → recenter on today
    - Daily (primary API, today in view) → `exitFullscreen = true`

### 2. Android Fullscreen (`:app`)

- **`FullscreenWidgetActivity.kt` (`app/src/main/java/com/weatherwidget/ui/FullscreenWidgetActivity.kt`):**
  - Keep `btnHome.visibility = View.VISIBLE` in `updateHeader` across all full-screen views, including Daily forecast view on the primary API with today in view (this also prevents right-side header icons from shifting horizontally when cycling sources in Daily view; `FullscreenHeaderSpacing` already supports all 6 right-side buttons across narrow and wide widths).
  - In `btnHome.setOnClickListener`:
    - If `outcome.exitFullscreen` is true, call `finish()` (which triggers `onPause()` → `syncPresentationToWidget(repaint = true)` and exits full-screen mode back to the home screen/caller) and return.
    - Otherwise keep the existing `outcome.switchToSourceId?.let { switchSource(...) }` + `applyState(outcome.state)` behavior.
  - Keep the existing `fullscreen_btn_close` (`X`) button unchanged so users can still close full-screen mode directly from any view.

### 3. Living Documentation

- Update `arch/ARCHITECTURE.md` under the Android full-screen viewer `InteractiveWeatherController` bullet to note that Android Fullscreen always shows the Home button and exits full-screen mode when Home is tapped in Daily view on the primary API with today in view.

## Verification

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/ui/InteractiveWeatherControllerTest.kt`:
  - `homeAction` returns `exitFullscreen = true` when in Daily view with `preferredSourceAction = null`, and `exitFullscreen = false` for Hourly, Months, `RESET_SOURCE`, and `RECENTER_TODAY`.

### New Integration Tests
- `app/src/test/java/com/weatherwidget/ui/FullscreenWidgetRoboTest.kt`:
  - In Android Fullscreen Daily view on the primary API with today in view, `fullscreen_btn_home` is `View.VISIBLE` and clicking it finishes `FullscreenWidgetActivity` (`activity.isFinishing == true`).
  - In Daily view on a non-primary API, clicking `fullscreen_btn_home` still switches to the primary API without finishing the activity; clicking it again once on the primary API with today in view finishes the activity.
  - In Hourly view on the primary API, clicking `fullscreen_btn_home` still returns to Daily view without finishing; clicking it a second time in Daily view finishes the activity.

### Existing Tests Updated
- Verify existing `FullscreenWidgetRoboTest` and `InteractiveWeatherControllerTest` assertions remain green.

### Runtime Verification & End-of-Task Gate
- Run `./scripts/staggered-tests.sh --install` (Android-only change; verify unit + emulator tests + install).
- Verify live on `emulator-5554`: open Fullscreen in Daily view on the primary API, confirm the Home icon is visible in the header, tap it, and verify Fullscreen closes cleanly.
