# Full-Screen Interactive Widget on Android (Desktop Parity & Shared State)

## User Prompts

1. `I was thinking of having ability to full screen the widget.  Advantage is more interactivity.  What do you think?  Would this be easy or hard?  Would it require a lot more code?  Would it increase the size of the widget substantially?`
2. `proceed: if you need a priority, I would say desktop parity would be the most interesting.  Please maximize shared code.`
3. `MainActivity should open full-screen directly.  proceed`
4. `fold-4: In the zommed in view, temperature graph I tried to hit the 16m label twice and it did a zoom action instead.  What do you think of enlarging the touch zone?`
5. `Oh wait scratch that.  The reason the touch didn't work, is because it doesn't work in widget mode.  Must be full screen mode.`

## Evidence & Parity Gap Audit

### Desktop interactive capabilities (`:desktop`) that Android's `RemoteViews` widget cannot do
- **Continuous zoom & pan across all views** (`DesktopWidgetPopup.kt`, `DesktopGraphUtils.kt`, `DesktopDailyForecastModel.kt`):
  - **Daily view**: drag to pan days; scroll-zoom prepends extra history columns (`dailyExtraHistory`, up to 14) and transitions seamlessly past max daily density into the **Months** line graph (`MonthsZoomController`) and back into Daily columns inside the same window.
  - **Hourly views (Temperature, Cloud Cover, Precipitation)**: drag to pan hours; continuous `zoomFactor in 0f..1f` (`MIN_BACK_HOURS = 2..720`, `MIN_FORWARD_HOURS = 2..168`) anchored at cursor when zooming in; body click cycles `ZoomStage` (`WIDE ↔ NARROW`, or `WIDE → NARROW → TWO_DAY → WIDE`); nav arrows step by `navJumpHours(zoomFactor)`; automatic deep-history pull and `HourlyOnDemand` pan-settle fetch with live `"Fetching…"` banner.
- **Interactive inspection overlays** (`NowDotStationsPopup.kt`, `CloudCoverGraph.kt`, `PrecipitationGraph.kt`, `DesktopWidgetHeader.kt`):
  1. **Temperature "now" dot → Nearest Official Station card** (`NowDotStationsPopup`): floating card positioned beside the dot without covering it (`NowDotPopupPositioner`).
  2. **Temperature staleness age (`20m`) → Live Observation Age card** (`FetchDotAgePopup`): system time − observed time calculation, last fetched time, live 1-second countdown to next observation fetch (`FetchScheduleSnapshot` / `FetchScheduleFormatter`), dominant station, and observed-to-forecast explanation.
  3. **Header source label (`NWS`, `WAPI`, …) → Live Fetch Schedule card** (`HeaderSourceSchedulePopup`): last & next observation fetch + last & next forecast fetch for that source with 1-second countdowns.
  4. **Cloud Cover curve → Scrub readout** (`CloudCoverGraph.kt` L625–663): vertical hairline, dot on curve, and `"3 PM · 64%"` pill.
  5. **Precipitation radar strip → Inline shower detail pill** (`PrecipitationGraph.kt` L413–486): dark rounded pill above the strip (`RadarRain.detailText`), plus direct hit-testing on the drawn `Radar` and `Sim loop` pills.
- **Direct hit-testing & sharp full-resolution rendering**: no `RemoteViews` IPC delay, no bitmap downscaling cap, full portrait & landscape resizing, and no 1,977-line XML touch-zone grid (`widget_weather.xml`).

### Existing Android foundation ready to reuse
- All four graph renderers (`DailyForecastGraphRenderer`, `TemperatureGraphRenderer`, `CloudCoverGraphRenderer`, `PrecipitationGraphRenderer`) plus `MonthsGraphRenderer` already render directly onto Android `Canvas`/`Bitmap` decoupled from `RemoteViews`.
- `MonthsViewActivity` + `MonthsScreenView` already prove the gesture-driven `AppCompatActivity` + custom `View` (`GestureDetector` + `ScaleGestureDetector`) pattern without adding Jetpack Compose or any new library dependencies.
- `SourceSwitchRunner.switchFromScreen` already syncs source changes made in an Activity back to the home-screen widget.
- Existing tests require widget-launched Activities to declare `taskAffinity=""` so One UI Home does not foreground `MainActivity` behind them (`WidgetScreenLaunchFlagsRoboTest`), forbid duplicated functions/log tags across `:app` and `:desktop` (`CrossPlatformDuplicateNamesTest`, `CrossPlatformDuplicateLogTagsTest`), forbid hardcoded user-facing prose in `:shared` (`HardcodedUserFacingStringTest`), and require full locale key parity (`LocaleResourceParityTest`).

### Desktop-only pure logic to consolidate into `:shared`
1. `DesktopGraphUtils` continuous zoom curve (`MIN_BACK_HOURS`, `MAX_BACK_HOURS`, `backHoursFor`, `forwardHoursFor`, `totalSpanHoursFor`, `navJumpHours`, `zoomFactorForStage`).
2. `DesktopWidgetPopup` viewport/navigation/zoom/day-tap/months transition state machine (currently ~450 lines inline in Compose lambdas, partially duplicated by Android's `MonthsScreenLogic`).
3. `NowDotStationsPopup.kt` pure logic: `NowDotPopupPositioner`, `NowDotStationCards` / `nowDotStationCards`, `newestStationsAt`, `lastObservationFetchedAtMs`, and `NowDot`/`FetchDotAge` hit-test arbitration.
4. `CloudCoverGraph.kt` scrub point selection + tooltip clamping math, and `PrecipitationGraph.kt` radar-strip shower lookup.

---

## Design

### 1. Maximize Shared Code in `:shared`

#### 1a. Continuous hourly zoom curve (`shared/.../shared/graph/HourlyZoomCurve.kt`)
- Move the geometric/piecewise continuous zoom curve from `DesktopGraphUtils.kt` into `:shared`:
  - `MIN_BACK_HOURS = 2`, `MAX_BACK_HOURS = 720`, `MIN_FORWARD_HOURS = 2`, `MAX_FORWARD_HOURS = 168`, `DEFAULT_ZOOM_FACTOR = 0.256f`.
  - `backHoursFor(zoomFactor)`, `forwardHoursFor(zoomFactor)`, `totalSpanHoursFor(zoomFactor)`, `navJumpHours(zoomFactor)`, `zoomFactorForStage(stage, narrowSpanHours)`, and `nearestStage(zoomFactor, narrowSpanHours)`.
- `DesktopGraphUtils` delegates directly to `HourlyZoomCurve` (zero behavior change on desktop).

#### 1b. Shared Interactive Viewport State Machine (`shared/.../shared/ui/InteractiveWeatherState.kt` & `InteractiveWeatherController.kt`)
Pure, immutable state and transitions shared by **both** `DesktopWidgetPopup` and Android `FullscreenWidgetActivity`:
- `InteractiveWeatherState`:
  - `viewMode: ViewMode` (`DAILY`, `TEMPERATURE`, `CLOUD_COVER`, `PRECIPITATION`)
  - `monthsView: Boolean`, `monthsSpan: MonthsSpan`, `monthsEnd: LocalDate?`
  - `dateOffset: Int`, `dailyExtraHistory: Int`
  - `hourlyOffset: Int`, `zoomFactor: Float`
- Pure operations in `InteractiveWeatherController`:
  - **Hourly**:
    - `panHourly(state, deltaHours)` (clamped to `NavigationUtils.MIN_HOURLY_OFFSET..MAX_HOURLY_OFFSET`)
    - `navHourly(state, direction)` (steps by `HourlyZoomCurve.navJumpHours(state.zoomFactor)`)
    - `zoomHourly(state, deltaZoom, anchorOffsetHours)` (clamps `zoomFactor` in `0f..1f`; zooming in re-centers toward `anchorOffsetHours`, zooming out preserves center — exact desktop rule)
    - `toggleHourlyZoomStage(state, tappedOffsetHours, narrowSpanHours, multiDayZoomEnabled)` (snaps to next `ZoomStage` via `HourlyZoomCurve.zoomFactorForStage`)
    - `earliestVisibleHoursBack(state)` (drives deep-history pull)
  - **Daily & Months**:
    - `panDaily(state, steps, canNavigateLeft, canNavigateRight, clampedDateOffset)`
    - `zoomDaily(state, delta, graphWidthDp, columns, canZoomOut, canZoomIn, clampedExtraHistory, rightEdge, today)` (prepends/removes `dailyExtraHistory` and emits `MonthsZoomAction.OpenMonths` past max density)
    - `applyMonthsAction(state, action, today, baseColumns, graphWidthDp)` (unified `DAILY ↔ MONTHS` transitions)
    - `panMonths(state, days, bounds, today)`
    - `resolveDayTap(...)` (delegates to `DayClickResolver`, `DayTap`, `HourlyOnDemand`, returning next state + `DayTap.Outcome`)
  - **Header & Mode Switching**:
    - `cycleGraphSelector(state)` (`GraphSelector.next`), `cycleViewWithDaily(state)` (`GraphSelector.nextWithDaily`)
    - `applyHeaderLeftTap(state, target, isRainingNow)` (`HeaderTapRouting`)
    - `homeAction(state, homeDateOffset, preferredSourceAction)` (exits hourly/months back to today's Daily view, or applies `PreferredSourceHome` on Daily)
    - `backAction(state)` (in full-screen: hourly → daily, or daily-from-months → months, or null to close Activity)

#### 1c. Shared Interactive Overlay, Hit-Test & Scrub Helpers (`shared/.../shared/graph/`)
All pure geometry and selection with **zero hardcoded user-facing prose**:
- `GraphPopupPositioner.kt` (promoted from `NowDotPopupPositioner`): `RectPx(left, top, right, bottom)`, `SizePx(width, height)`, `fitWidth(anchor, containerWidth, preferredWidth, gapPx, edgeMarginPx)`, `calculate(anchor, popupSize, containerSize, gapPx, edgeMarginPx)`.
- `TemperatureOverlayLogic.kt` (promoted from `NowDotStationsPopup.kt`):
  - `enum class TemperatureOverlayTarget { NONE, NOW_DOT, FETCH_DOT_AGE }`
  - `NowDotTargetPx(centerX, centerY, radius)` & `FetchDotAgeTargetPx(bounds, observedAtMs)`
  - `resolveTemperatureOverlayTarget(dotTarget, ageTarget, x, y, dotSlopPx, ageSlopPx)` — desktop passes mouse slops (`7f`, `4f`), Android passes density-scaled touch slops (`20dp`, `12dp`).
  - `NowDotStationSelection` (`officialOnly`, `shown`, `remaining`), `selectNowDotStations(breakdowns, observations, source, maxRows)`, `newestStationsAt(observedAtMs, observations, source)`, `lastObservationFetchedAtMs(observations, source)`.
- `CloudScrubLogic.kt` (promoted from `CloudCoverGraph.kt`):
  - `selectNearestPoint(xPx, pointXs)` and `placePill(pointX, pointY, pillW, pillH, containerW, graphTop, graphBottom, gapPx, edgeMarginPx)` returning exact `(left, top)` coordinates.
- `RadarStripHitTest.kt` (promoted from `PrecipitationGraph.kt`):
  - `resolveShowerAt(marks, xPx, yPx, stripTop, stripBottom, slopPx)` returning the matching shower's frames for `RadarRain.detailText(...)`.

#### 1d. Shared Fetch-Schedule Support on Android
- Add `AndroidFetchScheduleReader` (`:app`) that constructs a `:shared` `FetchScheduleSnapshot` from Android's persisted scheduling state:
  - Next observation fetch time: earliest pending due time from `CurrentTempUpdateScheduler` / `BatteryObservationAlarm` (stored as a lightweight `next_obs_fetch_at_ms` timestamp alongside existing `DUE_WAKE_PREFS` whenever charging or battery observation work is scheduled, plus `observationPaused` when suppressed).
  - Next forecast fetch time per source: computed from `ForecastSchedule` + stored `ForecastFetchMetadata` + armed `SourceRetry` deadlines + `DUE_WAKE_PREFS`.
- Both platforms feed `FetchScheduleSnapshot` into `:shared` `FetchScheduleFormatter.formatClockWithSeconds` & `formatCountdownWithSeconds`.

---

### 2. Android Full-Screen Interactive Viewer (`:app`)

#### 2a. Entry Points
1. **Home-screen widget expand button** (`HeaderButton.FULLSCREEN` on Android only):
   - Add `ic_fullscreen.xml` (crisp 18dp vector expand icon matching header icon weight/tint `#AAFFFFFF`).
   - Add `wantFullscreen: Boolean = false` to `HeaderButtons.Want` / `HeaderFit.Measured` (default `false`, so desktop never shows it). In `HeaderFit`, it is offered **after** core buttons (`baseButtons`, `home`, `months`) so narrow widgets never lose Home, Observations, Months, or Comparison to fit it.
   - Tapping it launches `FullscreenWidgetActivity` seeded with the tapped widget's current `appWidgetId`, `ViewMode`, `WeatherSource`, `dateOffset`/`hourlyOffset`, and `ZoomStage`.
2. **`MainActivity` opens full-screen directly**:
   - `MainActivity` remains the `LAUNCHER` Activity (keeping `MAIN_LAUNCH` diagnostic logging and its default task affinity) and immediately starts `FullscreenWidgetActivity` and finishes itself, so tapping the app icon lands directly in the full-screen interactive weather screen. When no location is configured yet, `FullscreenWidgetActivity` displays a centered prompt with direct access to Settings/location setup.
3. **Sync & Task Isolation**:
   - Declare `FullscreenWidgetActivity` in `AndroidManifest.xml` with `android:taskAffinity=""` (matching `CurrentObservationsActivity`, `SettingsActivity`, `ForecastComparisonActivity`, `MonthsViewActivity`) and full portrait/landscape support.
   - Source switches inside `FullscreenWidgetActivity` go through `SourceSwitchRunner.switchFromScreen`, immediately updating the home-screen widget as well.

#### 2b. Decouple Android Data Prep from `RemoteViews`
Extract pure/reusable render-input loaders from the four widget handlers so the home-screen widget and `FullscreenWidgetActivity` cannot drift:
- `DailyGraphInputBuilder` (from `DailyViewHandler` / `DailyViewLogic` — supports `dailyExtraHistory` prepended history columns matching `DesktopDailyForecastModel`!).
- `TemperatureGraphInputBuilder` (from `TemperatureViewHandler` / `TemperatureHourDataBuilder` — accepts arbitrary `(backHours, forwardHours)` from `HourlyZoomCurve` instead of only the 3 discrete widget stages).
- `CloudCoverGraphInputBuilder` (from `CloudCoverViewHandler` / `CloudSeriesLoader` — accepts arbitrary `(backHours, forwardHours)`).
- `PrecipGraphInputBuilder` (from `PrecipViewHandler` — accepts arbitrary `(backHours, forwardHours)` and builds `RainLabelMode.DAY_NIGHT` / `NowcastDisplay.bandSlots` / `RadarFrame` inputs).
- Small renderer additions (additive, non-breaking for existing widget callers):
  - `TemperatureFetchDotRenderer` / `TemperatureGraphRenderer`: expose drawn `NowDotTargetPx` (centerX, centerY, radius) and `FetchDotAgeTargetPx` (staleness label `RectF`, `observedAtMs`) via optional callback `onOverlayTargetsPlaced`.
  - `CloudCoverGraphRenderer`: expose plotted `(xPx, yPx, timestampMs, smoothedCloudPct)` point list and `(graphTop, graphBottom)` via optional callback `onCurveGeometryResolved` so `FullscreenWeatherView` can draw the live scrub hairline + dot + pill directly on `Canvas` at 60fps without re-rendering the bitmap!
  - `DailyForecastGraphRenderer`: expose drawn column bounds `(date, leftPx, rightPx, midYPx, bottomBandTopPx)` via optional callback `onColumnsPlaced` for exact day-tap hit-testing (upper half vs lower half vs bottom icon band).

#### 2c. `FullscreenWidgetActivity` & `FullscreenWeatherView`
- **Layout (`activity_fullscreen_widget.xml`)**:
  - Dark full-screen surface matching desktop/data screens (`#121212`, edge-to-edge `fitsSystemWindows` safe-area padding).
  - **Interactive Header Bar** (mirrors `DesktopWidgetHeader`, using `:shared` `HeaderContent`, `HeaderButtons`, `HeaderFit`, `HeaderTapRouting`):
    - Left cluster: weather/rain-now icon, current temperature, delta (+ `"from yest"`), rain `%` (taps route via `HeaderTapRouting`).
    - Center/right action icons: Home, Current Observations (`CurrentObservationsActivity`), Graph Selector (`🌡️`/`☁️`/`🌧️` when hourly) or Months (`ic_months_view` when daily — switches seamlessly in-place!), Forecast Comparison (`ForecastComparisonActivity`), Settings (`SettingsActivity`), and Close (`✕`).
    - Source pill (`NWS`, `WAPI`, …): **tap** cycles source via `SourceSwitchRunner`; **long-press** toggles the live-ticking **Source Fetch Schedule** floating overlay card!
  - **Graph Container (`FrameLayout`)**:
    - `FullscreenWeatherView` (custom `View` drawing the full-resolution bitmap + lightweight 60fps overlay layer for cloud scrub hairline/pill and radar strip detail pill).
    - Edge `‹` / `›` navigation `ImageButton`s (auto-disabled at bounds, matching desktop `NavArrow`).
    - Transient / `NoHourlyChecker` / `HourlyOnDemand` banner + empty-window centered message.
    - Floating inspection card container (sibling overlay inside the `FrameLayout`, positioned via `:shared` `GraphPopupPositioner` — zero dialog dim/flicker, dismissed on outside tap/drag/view change):
      - **Now-Dot Nearest Official Station Card** (reusing the same station card formatting as `CurrentObservationsActivity` / `ObservationAdapter`).
      - **Fetch-Dot Observation Age Card** (live 1-second ticker while visible, localized strings in `values/strings.xml` + all locales).
      - **Header Source Fetch Schedule Card** (live 1-second ticker while visible, localized strings in `values/strings.xml` + all locales).
- **Touch Gestures (`FullscreenWeatherView`)**:
  - **Daily**: horizontal drag pans days (stepped by column width); pinch out adds `dailyExtraHistory` columns and crosses into Months view, pinch in trims history; tap hits day column (`DayClickResolver` upper/lower/bottom zones) and opens hourly view.
  - **Months**: horizontal drag pans months; pinch in/out changes `MonthsSpan` or returns to Daily; tap jumps to Daily for that date; "more history" footer switches source.
  - **Hourly (Temperature / Cloud / Precip)**:
    - Horizontal drag pans `hourlyOffset` smoothly (shifts cached bitmap visually during drag and re-renders crisply on step/settle).
    - Pinch-to-zoom drives continuous `zoomFactor` via `HourlyZoomCurve` anchored at pinch focal X.
    - Tap:
      1. Failure watermark pill → opens `SourceErrorDetailsActivity`.
      2. Temperature: `resolveTemperatureOverlayTarget` → toggles Now-Dot Station card or `20m` Age card (if active card is open, tapping elsewhere dismisses it).
      3. Precipitation: `Radar` / `Sim loop` pills → opens `RadarActivity` / `OpenMeteoRainLoopActivity`; radar strip → shows inline `RadarRain.detailText` pill above the strip (tap again or pan to dismiss).
      4. Graph body → cycles `ZoomStage` centered on tapped hour (`InteractiveWeatherController.toggleHourlyZoomStage`).
    - Cloud Cover **long-press + drag** (or touch-scrub) → live hairline + dot + `"3 PM · 64%"` pill via `:shared` `CloudScrubLogic` (lifted finger keeps or clears cleanly on next tap/drag).
  - **Auto-refresh & Live Ticks**:
    - 1-minute tick updates clock, header temp/rain-now, and NOW line while resumed.
    - 1-second tick runs **only** while an age or source-schedule card is open.
    - Deep-history & `HourlyOnDemand` pan-settle fetch triggers (`ViewingForecastRefresh` / `ViewingActualsRefresh` / `RoomHourlyOnDemandHost`) reload from Room automatically when new rows land.

### 3. Desktop Refactoring (`:desktop`)
- Replace duplicated zoom curve in `DesktopGraphUtils.kt` with delegation to `:shared` `HourlyZoomCurve`.
- Refactor `DesktopWidgetPopup.kt` viewport/pan/zoom/day-tap/months state transitions to call `:shared` `InteractiveWeatherController`.
- Refactor `NowDotStationsPopup.kt` to delegate `NowDotPopupPositioner`, `nowDotStationCards`, `newestStationsAt`, `lastObservationFetchedAtMs`, and `resolveTemperatureGraphHover` to `:shared`.
- Refactor `CloudCoverGraph.kt` hover readout and `PrecipitationGraph.kt` radar-strip lookup to use `:shared` `CloudScrubLogic` and `RadarStripHitTest`.
- Zero desktop visual or behavioral regressions; desktop automatically gains clean parity with the shared controller.

### 4. Localization & Living Docs
- Add all new Android user-facing strings (expand button contentDescription, MainActivity button, age card / schedule card templates) to `app/src/main/res/values/strings.xml` and all 19 `values-*/strings.xml` locales so `LocaleResourceParityTest` and Android Lint stay green.
- Update `arch/ARCHITECTURE.md` under **Rendering and interaction** to document `HourlyZoomCurve`, `InteractiveWeatherController`, shared overlay helpers (`GraphPopupPositioner`, `TemperatureOverlayLogic`, `CloudScrubLogic`, `RadarStripHitTest`), `AndroidFetchScheduleReader`, and `FullscreenWidgetActivity`.

---

## Verification

### New Unit / UI Tests
- **`:shared`**:
  - `HourlyZoomCurveTest`: geometric back/forward curves, stage anchor exactness (`NARROW` 4–8h, `WIDE`, `TWO_DAY`), `navJumpHours`, `zoomFactorForStage`, monotonicity.
  - `InteractiveWeatherControllerTest`: hourly pan clamping, cursor-anchored zoom-in vs center-preserving zoom-out, body-tap `ZoomStage` cycling, daily pan bounds, daily history zoom-out → `OpenMonths` transition & reverse `BackToDaily`, day-tap routing & `HourlyOnDemand` outcomes, `HeaderTapRouting`, home & back state transitions.
  - `GraphPopupPositionerTest`: `fitWidth`, right-side placement, flip-left near right edge, vertical clamping, never covering anchor.
  - `TemperatureOverlayLogicTest`: `resolveTemperatureOverlayTarget` mouse vs touch slops, exact age-text priority over dot slop, `selectNowDotStations` official-only vs PWS-only fallback, `newestStationsAt` skipping synthetic rows.
  - `CloudScrubLogicTest` & `RadarStripHitTestTest`: nearest-hour selection, pill clamping at edges/top/bottom, shower stretch lookup and miss outside strip.
- **`:app` (Robolectric)**:
  - `FullscreenWidgetActivityRoboTest`:
    - Task affinity is distinct from `MainActivity` (`taskAffinity=""`).
    - Opens seeded to Daily / Temperature / Cloud / Precipitation / Months modes.
    - Header taps (`HeaderTapRouting`), source tap syncs via `SourceSwitchRunner`, source long-press opens `HeaderSourceSchedule` card with live countdown, back navigation closes cleanly.
    - Daily pinch-out adds history columns and enters Months mode; pinch-in returns to Daily; day tap opens hourly view.
    - Temperature tap on Now dot opens station card; tap on `20m` opens age explanation card; tap outside dismisses.
    - Precipitation tap on `Radar` / `Sim loop` pill launches target Activity; tap on radar strip displays inline shower detail pill.
    - Cloud Cover scrub gesture displays formatted `"<hour> · <pct>%"` overlay.
  - `AndroidFetchScheduleReaderTest`: produces accurate `FetchScheduleSnapshot` from stored observation/due-wake/retry timestamps.

### New Integration Tests
- **`:app` (real Room SQLite + `FullscreenWidgetActivity` / render pipeline)**:
  - `FullscreenWidgetIntegrationTest`: seeds real Room DB with forecasts, hourly forecasts, observations, daily history, and radar frames; verifies end-to-end rendering and state transitions across Daily → day tap → Temperature (Now dot + `20m` age overlay geometry) → Cloud Cover (scrub geometry) → Precipitation (Radar/Sim loop pills + radar strip hit-test) → Daily pinch-out → Months → source switch persistence back to widget prefs.
- **`:desktop`**:
  - Verify existing `DesktopUiTest` suites (hovering now dot, `20m` age popup, header source schedule popup, cloud hover, radar hover, daily↔months zoom, hourly zoom/pan) pass unchanged after refactoring onto `:shared`.

### Existing Tests Updated
- `shared/src/test/kotlin/com/weatherwidget/shared/util/HeaderButtonsTest.kt` & `HeaderFitTest.kt`: cover optional Android `FULLSCREEN` button priority (dropped before core buttons on narrow widths; omitted when `wantFullscreen = false`).
- `app/src/test/java/com/weatherwidget/widget/WidgetScreenLaunchFlagsRoboTest.kt`: cover launching `FullscreenWidgetActivity` from the widget expand button with expected extras and flags.
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopGraphUtilsTest.kt` & `NowDotStationsPopupTest.kt`: verify compatibility with promoted `:shared` implementations.
- `app/src/test/java/com/weatherwidget/util/LocaleResourceParityTest.kt` & `HardcodedUserFacingStringTest.kt` & `CrossPlatformDuplicateNamesTest.kt`: verify zero missing translations, zero hardcoded shared prose, and zero cross-platform duplicate functions/tags.

### Runtime Verification
- Run full cross-platform gate: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- **Android emulator runtime verification**:
  - Launch from both the widget header expand icon and `MainActivity`.
  - Capture screenshots and verify interactively in portrait and landscape:
    1. Daily view → drag pan + pinch-out into Months view + pinch back into Daily.
    2. Tap a day → Temperature hourly view → pinch continuous zoom + tap Now dot (station card) + tap `20m` (live-ticking age card).
    3. Long-press source pill (`NWS`/`WAPI`) → live-ticking next-fetch schedule card.
    4. Cloud Cover view → scrub gesture showing hairline + `"<hour> · <pct>%"` pill.
    5. Precipitation view → tap radar strip (inline pill) + tap `Sim loop` / `Radar` pills.
- **Desktop runtime verification**:
  - Verify live desktop popup after `./scripts/buildStart-desktop.sh` (pan/zoom, Daily↔Months, hover popups) shows zero regressions.
