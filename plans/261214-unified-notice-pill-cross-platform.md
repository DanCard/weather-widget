# Unified Notice Pill Across Desktop and Android

## User Prompts

1. `desktop: When API is updating notice is much different on hourly graph vs daily forecast view.  Can we make them look more the same?`
2. `Option 2. make sure android is the same.  Maximize shared code.`

## Evidence & Root Cause

From `app_logs` (`2026-12-14 12:10:40`–`12:11:27`, `REFRESH_TOAST` from `source_switch`) and code inspection:

1. **Desktop double-rendering & view mismatch**:
   - `DesktopUiApplication.kt` still passes `refreshNotice.textFor(RefreshNoticeSurface.POPUP, ...)` into `transientMessage` (left over from commit `4f9b87d78` before `RefreshNoticePill` was added to `PopupWindowHost` in commit `3b530e8b4`).
   - `DesktopWindowHosts.kt` renders `RefreshNoticePill(RefreshNoticeSurface.POPUP, Modifier.align(Alignment.BottomCenter), ...)` over both views (compact bottom-center dark rounded pill, fixed `14.sp`).
   - `DesktopWidgetPopup.kt` renders `(noHourlyMessage ?: transientMessage)` **only** inside the hourly branch as a 94%-wide top bar with `(12f * uiScale).sp` (~36 sp on a 1203×956 window), while the daily branch ignores `transientMessage` completely (hiding location-change and history-fetch notices on daily) and draws `noHourlyMessage` as plain backgroundless centered text.
   - Consequently, an API update on the hourly graph shows **both** a giant 94%-wide top bar and the small `14.sp` bottom-center pill, while daily shows only the bottom-center pill.
2. **Android style & placement drift**:
   - Home-screen widget (`widget_weather.xml` + `widget_message_bg.xml`): `center` gravity, `18sp` bold text, `12dp` corner radius, `#E6222226` fill with 1dp border, `16dp × 10dp` padding.
   - Full-screen interactive viewer (`activity_fullscreen_widget.xml` + `FullscreenWidgetActivity.kt`): `top|center_horizontal` gravity, `13sp` text, `bg_floating_card` (`8dp` radius, `#F01C1C1E` with border), `14dp × 6dp` padding, and did not surface active widget refresh notices (`RefreshToast` / `FetchBanner`).

## Design

### 1. `:shared` (`shared/src/main/kotlin/com/weatherwidget/shared/ui/NoticePill.kt`)
- **`NoticePillStyle`**: canonical visual tokens for all platforms (matching Option 2 — the compact desktop bottom-center pill):
  - `BACKGROUND_ARGB = 0xE6202124L` (`#E6202124`)
  - `TEXT_ARGB = 0xFFFFFFFFL` (`#FFFFFFFF`)
  - `CORNER_RADIUS_DP = 20`
  - `MARGIN_HORIZONTAL_DP = 16`
  - `MARGIN_BOTTOM_DP = 16`
  - `PADDING_HORIZONTAL_DP = 16`
  - `PADDING_VERTICAL_DP = 8`
  - `TEXT_SIZE_SP = 14`
  - `MAX_LINES = 3`
- **`PopupNoticeSlot`**: pure JVM priority & selection rule for the single bottom-center notice pill slot across hourly and daily views:
  - Priority: `noHourlyMessage` > `transientMessage` (location/history) > `refreshNoticeText`.
  - Guarantees at most one pill renders at a time and the same selection logic drives both desktop and Android fullscreen.

### 2. `:desktop`
- **`RefreshNoticeState.kt`**: extract `NoticePill(text, modifier, testTag)` backed by `NoticePillStyle`; have `RefreshNoticePill` delegate to `NoticePill`.
- **`DesktopUiApplication.kt`**: remove `refreshNotice.textFor(RefreshNoticeSurface.POPUP, ...)` from `transientMessage` so `transientMessage = locationBanner?.text ?: historyFetchToast`.
- **`DesktopWidgetPopup.kt`**:
  - Remove the hourly-only 94%-wide top banner and the daily-only unboxed centered `noHourlyMessage` text.
  - Hoist `noHourlyMessage` / `noHourlyFetching` state to `WidgetPopup`'s root `BoxWithConstraints`.
  - Render one unified bottom-center pill via `PopupNoticeSlot.resolve(...)` over both hourly and daily views (using `RefreshNoticePill(RefreshNoticeSurface.POPUP, ...)` when the resolved source is `REFRESH`, and `NoticePill(...)` for `NO_HOURLY` / `LOCATION_OR_HISTORY`).
- **`DesktopWindowHosts.kt`**: remove the redundant outer `RefreshNoticePill(RefreshNoticeSurface.POPUP, ...)` (now rendered once inside `WidgetPopup`).

### 3. `:app` (Android)
- **`widget_message_bg.xml`**: solid `#E6202124`, `20dp` corner radius, borderless (matching `NoticePillStyle`).
- **`widget_weather.xml`** (`widget_message_banner`): `bottom|center_horizontal`, `layout_marginHorizontal="16dp"`, `layout_marginBottom="16dp"`, `paddingHorizontal="16dp"`, `paddingVertical="8dp"`, `textSize="14sp"`, regular weight, `textColor="#FFFFFFFF"`, `maxLines="3"`, `gravity="center"`.
- **`activity_fullscreen_widget.xml`** (`fullscreen_banner`): same attributes + `@drawable/widget_message_bg`.
- **`WidgetPresentationStateStore.kt` & `WidgetStateManager.kt`**: expose `isTransientMessageKey(key, widgetId)` and `getTransientMessageRemainingMs(widgetId, nowMs)` so `FullscreenWidgetActivity` observes live widget refresh/location notices.
- **`FullscreenWidgetActivity.kt`**:
  - Use `PopupNoticeSlot.resolve(localBannerMessage, null, widgetTransientMessage)` to render both local no-hourly banners and live widget refresh/location notices in the single bottom-center `fullscreen_banner`, respecting `SourceBanner` source ownership and exact expiry timing.

## Verification & Testing

### New Integration Tests
- Desktop Compose popup integration test (`DesktopPopupNoticeParityTest`): verifies hourly (`TEMPERATURE`, `CLOUD_COVER`, `PRECIPITATION`) and daily (`DAILY`, `MONTHS`) views render the exact same single bottom-center `RefreshNoticePill` when `RefreshNoticeSurface.POPUP` fires (never duplicating as a top bar), render `transientMessage` (location/history) identically on both hourly and daily, and enforce `PopupNoticeSlot` precedence when multiple notices are active.
- Android Robolectric integration test in `FullscreenWidgetRoboTest`: verifies `FullscreenWidgetActivity` surfaces a widget refresh notice (`setTransientMessage`) in `fullscreen_banner` across both daily and hourly views, hides it when switching to another source (`SourceBanner`), and gives local no-hourly banner precedence via `PopupNoticeSlot`.

### New Unit / UI Tests
- `:shared` `NoticePillTest`: tests `NoticePillStyle` token invariants and all `PopupNoticeSlot.resolve` precedence / blank-string / null combinations.
- `:app` `NoticePillTokenParityTest`: XML parity guard pinning `widget_message_bg.xml`, `widget_weather.xml` (`widget_message_banner`), and `activity_fullscreen_widget.xml` (`fullscreen_banner`) to `:shared` `NoticePillStyle` constants so Android and desktop cannot drift.

### Existing Tests Updated
- Verify existing `RefreshNoticeStateTest`, `DesktopNoHourlyDayClickTest`, `WeatherWidgetProviderNoHourlyRoboTest`, and `DailyFutureDayNoHourlyClickIntegrationTest` pass cleanly (adjust only if any test asserted the removed top/center placement).

### Runtime & Visual Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Visually verify the bottom-center notice pill on both desktop (hourly + daily) and Android emulator (widget + fullscreen).
