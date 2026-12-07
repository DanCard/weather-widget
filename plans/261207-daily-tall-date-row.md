# Tall Daily View Day-of-Month Sub-Row

## User Prompts

1. "Take a screenshot of fold-4.  The widget is very tall.  I'm wondering if we could have a mode when the widget is very tall we add an extra bottom row, indicate the day of the month.  What do you think?"
2. "proceed as you suggest"
3. "On desktop, can we get like 1 pixel padding on bottom. Bottom padding too much."
4. "looks good, should we do something similar for top margin?"
5. "Can we do two pixels then?"
6. "Seems like a lot more than two pixels for top margin"

## Evidence

- Captured live Fold 4 screen (`FullscreenWidgetActivity` in daily view, `1812x2176`, ~`690x829dp`) and widget snapshots (`widget=383` at `337x313dp` cover 3-row daily, `widget=352` at `662x93dp` inner 1-row daily, `widget=345`/`392` at `662x465dp` inner 4-row).
- Wide daily views (9–10 columns) repeat weekday names (e.g. `Sun` twice, `Today` + `Mon`), forcing users to count forward/back from the header date.
- Tall canvases (`>= 300dp` logical height) have ample vertical headroom, while short 1–2 row widgets (`93–230dp`) and desktop's default `320dp` window (`~276dp` canvas) should stay single-row to preserve bar height.

## Design

### 1. `:shared` (`DailyDateSubLabel`, `DailyBottomStack`)

- Add `DailyDateSubLabel` in `shared/src/main/kotlin/com/weatherwidget/shared/graph/DailyDateSubLabel.kt`:
  - `MIN_CANVAS_HEIGHT_DP = 300f` and `shouldShow(canvasHeightDp: Float)` — turns on for Fold 4's 3-row cover widget (`313dp`), 4-row inner widget (`465dp`), Android fullscreen (`~650–800dp`), and tall desktop windows (`>= 300dp` canvas), while keeping compact 1–2 row Android widgets and desktop's default window single-row.
  - `TEXT_SIZE_SCALE = 0.72f`, `ROW_GAP_DP = 2f`, `COLOR_REGULAR_ARGB = 0xFF888888`, `TODAY_ALPHA = 0.80f` (`TODAY_ALPHA_255 = 204`).
  - `format(date, showMonthOnFirst = true, locale)` and `formatFitting(date, maxWidthPx, measureWidth, locale)`: prints day-of-month (`"6"`, `"7"`, `"14"`), or `"Jan 1"` on the 1st of a month when it fits the column width (falling back to `"1"` on narrow columns).
- Extend `DailyBottomStack` with optional `dateSubLabelHeightPx: Float = 0f`:
  - `hasDateSubLabel`, `dateSubLabelGapPx` (`ROW_GAP_DP * pxPerDp` when shown, `0f` otherwise), `dateSubLabelTop`, and `dayLabelBandHeightPx`.
  - `dayLabelTop` shifts upward by `dateSubLabelGapPx + dateSubLabelHeightPx`, automatically raising `requestedGraphBottom`, `graphBottom`, `iconTop(...)` clamping, and `tapStripHeightPx`.
  - Zero behavior change when `dateSubLabelHeightPx == 0f`.

### 2. `:app` (Android widgets + `FullscreenWidgetActivity`)

- `DailyGraphLayoutResolver`: compute `logicalHeightDp = heightPx / (labelScale * density)`, gate `showDateSubLabel = DailyDateSubLabel.shouldShow(logicalHeightDp)`, resolve per-date sub-label text via `DailyDateSubLabel.formatFitting`, and pass `dateSubLabelHeightPx` to `DailyBottomStack.resolve`.
- `DailyGraphPaintCache`: add `dateSubLabelPaint` and `todayDateSubLabelPaint` (sized from `layout.dateSubLabelTextSizePx`).
- `DailyColumnRenderer`: when `layout.showDateSubLabel`, draw the date sub-row at the bottom of the canvas and shift the weekday row cleanly above it (using `layout.bottomStack.dayLabelTop`), recording both in `nightObstacles` and surfacing `dateSubLabel` / `dateSubLabelBaselineY` on `DayLabelDrawnDebug`. Preserve exact existing baseline formula when hidden.
- `DailyBarRenderer` & `TodayColumnOverlayRenderer`: use `layout.bottomStack.dayLabelTop` (`layout.heightPx - layout.bottomStack.dayLabelTop` for `dayLabelBandPx`) so the frosted Today panel and Today overlay stay cleanly above the weekday row.
- `activity_fullscreen_widget.xml`: add `android:paddingBottom="6dp"` on `fullscreen_graph_container` for clean breathing room above the Android gesture bar.

### 3. `:desktop` (`DailyForecastGraph`)

- `desktopBottomStack` & `DailyForecastGraph`: compute `logicalHeightDp = canvasHeight / density`, gate with `DailyDateSubLabel.shouldShow(logicalHeightDp)`, measure the sub-row height (tightened by `blankAboveInk()` so paired spacing matches Android), pass `dateSubLabelHeightPx` to `DailyBottomStack.resolve`, and render the weekday + date sub-row cleanly in the draw loop with matching `nightLabelObstacles` and `recordTodayObstacle`.

## Verification

### New Unit / UI Tests
- `DailyDateSubLabelTest` (`:shared`): threshold boundaries (`299.9dp` vs `300dp`), regular date formatting, 1st-of-month `"Jan 1"` formatting, and narrow-column fallback to `"1"`.
- `DailyBottomStackTest` (`:shared`): extra sub-row shifts `dayLabelTop`, `graphBottom`, `iconTop` clamp, and `tapStripHeightPx` by `dateSubLabelHeightPx + dateSubLabelGapPx`, while `0f` preserves exact existing geometry.

### New Integration Tests
- `DailyForecastGraphRendererSizingTest` (`:app`, Robolectric): tall canvas (`>= 300dp`) emits `dateSubLabel` below the weekday row (including `"Jan 1"` on month rollover and `"1"` fallback on tight columns), raises `graphBottom`, keeps weekday and date labels non-overlapping, and keeps downscaled tall widgets (`bitmapScale < 1f`) enabled while compact widgets (`< 300dp`) omit the sub-row.
- `DailyForecastGraphTapZoneTest` (`:desktop`): tall desktop canvas (`>= 300dp`) includes the date sub-row in `bottomStripHeightPx` and preserves tap-zone classification, while compact canvas (`< 300dp`) keeps single-row stack height.

### Existing Tests Updated
- `DailyForecastGraphTapZoneTest.bottomStrip_isTheMeasuredStackOnly`: keep verifying single-row stack at compact height (`< 300dp`) and add paired tall-height assertion.

### Runtime & Gate Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Capture updated screenshots on Fold 4 (fullscreen + cover/inner widgets) and desktop to visually confirm spacing, readability, and zero regressions.
