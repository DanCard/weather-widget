# Standardize Header Date Placement Across Daily and Hourly Views

## User Prompts

1. Fold-4 hourly temperature widget: header row" Wednesday appears to the right of the buttons, but on daily forecast view, day of week appears to the left.  Should standardize, and use shared software
2. where does day of week end up after plan implemented relative to buttons?
3. yes
4. Fold-4 : Daily forecast view: The date jumps around when I click on the nws api.  The date jumps around when not on the home api.  Can you come up with a scheme to try to keep it constant?
5. Should we add an integration test?  This issue has come up more than once.
6. yes

## Evidence & Root Cause

Verified on Fold-4 (`SM_F936U1`, `RFCT70G352Y`, widget `392`, `widthDp=662`, `scale=1.35`) via `adb logcat -s HEADER_CONTENT HEADER_FIT`:

- **Daily view (`widget=392`)**:
  - `HEADER_CONTENT`: `view=DAILY ... label=NWS`
  - `HEADER_FIT`: `showDate=true`, `rightCluster=278.25`, `date=172.8`, `buttons=3` (`buttonZone=136.5`)
  - The date (`"Tue 8"`, `EEE d`) is placed to the **left of the action buttons** by `HeaderFit.dateLeft`, and the right cluster holds only the bare source name (`NWS`) + settings gear.
- **Hourly temperature view (`widget=392`, panned to Wednesday)**:
  - `HEADER_CONTENT`: `view=TEMPERATURE ... label=Wednesday • NWS`
  - `HEADER_FIT`: `showDate=false`, `rightCluster=546.9`, `date=0.0`, `buttons=4` (`buttonZone=136.5`)
  - `HeaderContent.sourceLabel(...)` delegates to `HeaderFormatter.formatSourceIndicator(...)`, which prepends the weekday onto `sourceLabel` (`"Wednesday • NWS"` at `>= 380dp`, `"Wed • NWS"` at `300..379dp`) whenever `centerTime.toLocalDate() != now.toLocalDate()`.
  - Because `sourceLabel` sits in `top_right_header_container` (Android) / the right cluster (Desktop), `"Wednesday"` renders **to the right of the action buttons** on both Android widgets and Desktop — and inflates `rightCluster` from `278.25 px` to `546.9 px`, shifting the action buttons leftward whenever panned off today.
  - Meanwhile, all hourly views pass `dateText = null` / `date = 0f` to `HeaderFit` (`TemperatureHeaderFit`, `HourlyHeaderBinder`, `DesktopWidgetHeader`).
- **Second constraint uncovered by Fold-4 / Desktop math**:
  - `HeaderFit.dateLeft` currently hard-pins the date to widget horizontal center `(m.width - m.date) / 2f`.
  - On Fold-4 (`width=1737.75 px`, center `868.9 px`), 4 hourly buttons (`buttonsLeft = 897.8 px`) or 5 hourly buttons (`buttonsLeft = 761.3 px`) reach across or right up to horizontal center, even though `394 px` (`150 dp`) / `257 px` (`98 dp`) of open corridor exists between the left cluster (`472.5 px`) and `buttonsLeft`. The same happens on Desktop's scaled `812×701` window (`scale ≈ 2.19`) in hourly views. Hard-pinning to `width / 2` would drop the date completely on hourly views instead of placing it in the free corridor left of the buttons.

## Proposed Standardized Design (Shared in `:shared`)

### 1. `:shared` — Single source of truth for header date & source label + corridor-aware `HeaderFit`

- **`HeaderFormatter.kt`**:
  - Replace `formatSourceIndicator` (which mashed weekday into `sourceLabel`) with shared date formatting:
    - `formatHeaderDate(date: LocalDate, locale: Locale = Locale.getDefault()): String` using `DateTimeFormatter.ofPattern("EEE d", locale)` (e.g. `"Tue 8"`, `"Wed 9"`).
    - `headerDate(view: HeaderContent.View, now: LocalDateTime, centerTime: LocalDateTime, locale: Locale = Locale.getDefault()): String`:
      - `View.DAILY` → `formatHeaderDate(now.toLocalDate(), locale)` (always today, unaffected by hourly pan).
      - `View.TEMPERATURE` / `View.PRECIPITATION` / `View.CLOUD_COVER` → `formatHeaderDate(centerTime.toLocalDate(), locale)` (shows `"Tue 8"` on today and `"Wed 9"` when panned to Wednesday, matching Daily's format and placement identically across Daily ↔ Hourly switches and pans).
- **`HeaderContent.kt`**:
  - Add `val dateText: String` to `HeaderContent.Content`, populated via `HeaderFormatter.headerDate(view, now, centerTime)`.
  - Simplify `HeaderContent.sourceLabel(sourceId: String)` to always return `WeatherSource.fromId(sourceId).shortDisplayName` (never `"Wednesday • NWS"`). Right-cluster width and action-button positions now stay pinned across Daily, Hourly, and all pan offsets.
  - Include `date=${content.dateText}` in `HeaderContent.logLine(...)`.
- **`HeaderFit.kt`**:
  - Apply date placement uniformly to both Daily and Hourly headers (still lower priority than temp, rain %, delta, action buttons, and weather icon; still `narrowButtons = false` so the date never narrows buttons).
  - Update `fitted(...)` and `dateLeft(m, plan)`:
    - Free corridor to the left of buttons is `[freeLeft, freeRight]` where `freeLeft = if (left > 0f) left + m.gap else 0f` and `freeRight = buttonsLeft - m.gap` (or `corridorRight` when no buttons are shown).
    - Date fits whenever `freeRight - freeLeft >= m.date` (without narrowing buttons).
    - `dateLeft(m, plan)` prefers widget horizontal center `(m.width - m.date) / 2f` whenever `[center, center + m.date]` fits inside `[freeLeft, freeRight]` (preserving exact center stability on roomy Daily headers), and otherwise centers cleanly inside `[freeLeft, freeRight]` at `(freeLeft + freeRight - m.date) / 2f`.
    - Narrow headers (e.g. Pixel 7 Pro `373 dp`) still have `freeRight - freeLeft < m.date`, so `showDate = false` and buttons are untouched.

### 2. `:app` (Android Widgets & Fullscreen)

- **`widget_weather.xml`**:
  - Update `R.id.header_date_center` to `layout_gravity="top|start"`, `layout_height="34dp"`, `layout_marginTop="-4dp"`, `gravity="center_vertical"`, `includeFontPadding="false"`, `maxLines="1"`, `textSize="20dp"`, `textColor="#AAFFFFFF"`, `visibility="gone"` so its vertical center (`13 dp`) aligns with `current_temp`, `api_source`, and the action buttons, and its horizontal start margin positions it at `HeaderFit.dateLeft`.
- **`HeaderRemoteViewsBinder.kt`**:
  - Add `bindHeaderDate(context, views, dateText, dateLeftPx, scale)` which sets text, scaled size (`HeaderConstants.DATE_TEXT_SIZE_DP * scale`), `MARGIN_START = dateLeftPx / density` (API 31+), and visibility (`VISIBLE` when `dateText != null && dateLeftPx != null` on API 31+, else `GONE`), and keeps `R.id.header_date_right` `GONE`.
- **Hourly views (`TemperatureWidgetState.kt`, `TemperatureHeaderStateBuilder.kt`, `TemperatureHeaderFit.kt`, `TemperatureViewBinder.kt`, `TemperatureStateResolver.kt`, `HourlyHeaderBinder.kt`, `CloudCoverViewHandler.kt`, `PrecipViewHandler.kt`)**:
  - Thread `content.dateText` through `HeaderWidthChecker.measureHeader(...)` (when `SDK_INT >= S`) so `HeaderFit` places it left of the buttons.
  - Call `HeaderRemoteViewsBinder.bindHeaderDate(...)` in `TemperatureViewBinder` and `HourlyHeaderBinder`.
  - Include `if (resolved.fit.showDate) HeaderConstants.DATE_TEXT_SIZE_DP * textScale else 0f` in `TemperatureHeaderFit.headerBandBottomPx(...)` so graph annotations clear the header date too.
  - Simplify `allApiSourceLabels` across Temperature, Cloud Cover, and Precipitation to `visibleSources.map { it.shortDisplayName }`.
- **Daily & Months & Fullscreen (`DailyHeaderResolver.kt`, `DailyGraphRenderer.kt`, `DailyViewHandler.kt`, `MonthsViewActivity.kt`, `FullscreenWidgetActivity.kt`)**:
  - Replace local `DailyViewHandler.headerDateFormatter()` / `DateTimeFormatter.ofPattern("EEE d", ...)` copies with `content.dateText` / `HeaderFormatter.formatHeaderDate(...)`.
  - In `FullscreenWidgetActivity`, use `content.dateText` for both Daily and Hourly views (retaining the date-range label for Months view).

### 3. `:desktop` (`DesktopWidgetHeader.kt`)

- Use `content.dateText` from `:shared` `HeaderContent.build(...)` for both Daily and Hourly views (removing the local `dateFormatter` and `if (isHourly) 0f` guard).
- Pass `date = nominalDateWidthDp` to `HeaderFit.Measured` in both Daily and Hourly views and render the date at `HeaderFit.dateLeft(measured, fit)` with unified test tag `"header_date"`.
- Simplify `sourceWidthDp` to bare `WeatherSource.fromDisplaySource(it).shortDisplayName` across all views.

### 4. Living Docs (`arch/ARCHITECTURE.md`)

- Document the shared header date and right-cluster rule (`HeaderFormatter` + `HeaderContent.dateText` + `HeaderFit.dateLeft` center-preferred / free-corridor fallback across Daily and Hourly on both platforms).

## Verification & Testing Plan

### New Integration Tests
- **Android Robolectric (`TemperatureViewBinder` / `CloudCoverViewHandler` / `PrecipViewHandler` layout integration)**:
  - Render wide (Fold-4 `662 dp`) hourly Temperature, Cloud Cover, and Precipitation widgets panned to tomorrow (`centerTime = now + 24h`) and on today: verify `api_source` displays bare `"NWS"` (no `"Wednesday •"`), `header_date_center` is `VISIBLE` with `"EEE d"` text, its laid-out bounds sit strictly between `current_weather_container` and `hourly_center_header_container` (left of the buttons, zero overlap), and `hourly_center_header_container` stays at the exact same horizontal position as Daily view and today-centered Hourly view.
  - Verify `TemperatureHeaderBandLayoutRoboTest` covers laid-out `header_date_center` bottom as well.
- **Desktop Compose integration (`DesktopHeaderDateIntegrationTest`)**:
  - Render `WidgetPopup` in Hourly views (Temperature, Cloud Cover, Precipitation) both on today and panned +24h/+48h on both `800 dp` (`scale=1`) and scaled `812×701` (`scale≈2.19`) windows: verify `header_date` shows `"EEE d"` of the viewed day strictly left of buttons, `header_source_label` stays bare `"NWS"` at the exact same x as Daily, and the rightmost button stays pinned across Daily ↔ Hourly ↔ panned Hourly.

### New Unit / UI Tests
- **`:shared` (`HeaderFormatterTest.kt`, `HeaderContentTest.kt`, `HeaderFitTest.kt`)**:
  - `HeaderFormatter`: `formatHeaderDate` and `headerDate` for Daily (always today regardless of `centerTime`) vs Hourly (follows `centerTime.toLocalDate()`, including past/future days).
  - `HeaderContentTest`: `sourceLabel` is always bare source name across all views and pans; `dateText` matches `HeaderFormatter.headerDate` and appears in `logLine`.
  - `HeaderFitTest`: center-preferred date placement when center fits; free-corridor centering left of buttons when 4–5 buttons cross horizontal center (Fold-4 `662 dp` and Desktop `812×701` scenarios); date dropped without narrowing buttons when corridor is too tight.

### Existing Tests Updated
- `shared/src/test/kotlin/com/weatherwidget/shared/util/HeaderContentTest.kt` (update `logLine` expectation for `date=...` and `copy(...)` assertion)
- `app/src/test/java/com/weatherwidget/widget/handlers/CurrentTempTouchRoutingRoboTest.kt` (keep narrow-width date hidden check; verify wide hourly shows `header_date_center` and Daily graph still hides `header_date_center` since Daily paints it on canvas)
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopHeaderDateTest.kt`, `DesktopHeaderDateIntegrationTest.kt`, `DesktopHeaderFitTest.kt` (update `"daily_header_date"` tag to `"header_date"` and delegate/align `DesktopHeaderDate` check)

### Runtime & End-of-Task Gate
1. Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
2. Visually inspect Fold-4 (`RFCT70G352Y`) and Pixel 7 Pro (`2A191FDH300PPW`) via logcat (`HEADER_CONTENT`, `HEADER_FIT`) and screenshots (if unlocked) confirming the standardized header date sits left of the buttons in both Daily and Hourly views, and confirm the rebuilt desktop app launches cleanly.
