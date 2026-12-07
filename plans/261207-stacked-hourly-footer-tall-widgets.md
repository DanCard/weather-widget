# Stacked Hourly Footer on Tall Widgets and Windows

## User Prompts

1. "Take a screenshot of fold-4.  On very tall widgets would it be better if we vertically stack the icon and time label on bottom row instead of making them side by side?"
2. "fold-4 should now be visible"
3. "Was on wrong screen, now is on hourly temperature widget"
4. "proceed, should be shared code and affect desktop too"
5. "Take a screenshot of fold-4.  I prefer the graph be taller versus the vertically stacked icon and time label."
6. "Raise the threshold"
7. "Look at Emulator, I think they should be stacked, but as previously stated for widget on fold-4 no."
8. "Emulator looks good.  I prefer less space between icon and label, especially on desktop"
9. "A tiny bit of overlap is o.k. if difficult to get them closer together"

## Evidence

- Captured live Fold 4 screenshots on 2026-12-07:
  - Fullscreen hourly temperature (`1812×2176`, graph `heightPx=1912`, `density=2.625`, `bitmapScale=1.0`, ~`728 dp` logical height): inline footer labels (`6a🌅`, `10a☀️`, `2p☀️`) touch their weather icons because `FOOTER_ICON_GAP_WIDE_DP = 0f`, and the rightmost tick (`10p`) drops its icon so it won't overflow the right edge.
  - Home-screen tall temperature widget #392 (`662×465 dp`, bitmap downscaled `566×398 px` at `bitmapScale=0.3258`, logical height `465 dp`): same touching pairs (`7a☀️`, `11a☀️`, `3p☀️`), missing rightmost icon (`7p`), and off-center tick alignment where the icon hangs to the right of the time label.
- Desktop uses the same side-by-side strip (`DesktopGraphUtils.drawHourlyFooterStrip`) on all three hourly graphs (`TemperatureGraph`, `PrecipitationGraph`, `CloudCoverGraph`), dropping the last icon on the right edge and reserving `textWidth + gap + iconPx` per slot even on tall windows (e.g. `952×987 dp`).
- `DailyDateSubLabel` (`plans/261207-daily-tall-date-row.md`) already establishes `300 dp` logical canvas height (`heightPx / (labelScale * density)` on Android, `canvasHeight / density` on desktop) as the cross-platform "tall canvas" threshold — keeping compact 1–2 row Android widgets and desktop's default `320 dp` window compact while upgrading tall widgets, fullscreen, and tall desktop windows.

## Design

### 1. `:shared` (`HourlyGraphDefaults`, `HourlyFooterLayoutPlanner`)

- Add shared stacked-footer constants to `HourlyGraphDefaults`:
  - `STACKED_FOOTER_MIN_HEIGHT_DP = 450f` (tuned after comparing Fold 4's home-screen 3-row widget #345 at `662×341 dp`, which stays inline for maximum graph height, against Pixel Tablet emulator's 6-row widget #11 at `672×482 dp`, Android fullscreen `~600–850 dp`, and tall desktop windows like `952×987 dp`, which stack).
  - `FOOTER_STACKED_ICON_GAP_DP = 0f` (vertical gap between icon bottom and label ink top when stacked, with `textBlankAboveInkPx` trimmed on both Android via `Paint.getTextBounds` and desktop via `TextLayoutResult.blankAboveInk`; the icons' built-in vector margin keeps crisp visual separation without dead air).
  - `FOOTER_STACKED_TOP_GAP_DP = 2f` (vertical clearance between plot bottom and the stacked icon top).
- Promote `HourlyFooterLayoutPlanner` from `:app` to `:shared` (`shared/src/main/kotlin/com/weatherwidget/shared/graph/HourlyFooterLayoutPlanner.kt`) — it already has zero Android dependencies:
  - `logicalHeightDp(heightPx: Float, density: Float, scale: Float = 1f): Float` and `shouldStack(logicalHeightDp: Float): Boolean`.
  - `bandHeightPx(stacked, drawsIcons, textHeightPx, iconSizePx, stackedIconGapPx)` and `verticalBand(...)` returning `VerticalBand` (`bandHeightPx`, `footerTopPx`, `textTopPx`, `textBottomPx`, `baselineY`, `iconTopPx`, `iconBottomPx`) so both plot-bottom reservation and icon/text drawing share one exact formula.
  - `slotWidthPx(textWidthPx, iconSizePx, inlineGapPx, stacked, drawIcon)`: returns `maxOf(textWidthPx, iconSizePx)` when stacked vs `textWidthPx + inlineGapPx + iconSizePx` when inline.
  - `placeSlot(...)`: shared single-slot horizontal/vertical placement used by desktop's `drawHourlyFooterStrip` (and consistent with `plan(...)`).
  - Extend `plan(...)` with `stacked: Boolean = false` and `stackedIconGapPx: Float = 0f` and expose `Plan.stacked`:
    - When `stacked` and `drawsIcons`: stack the weather icon centered above the time/date label, use symmetric `halfWidth = maxOf(textWidth, iconSizePx) / 2f` clamped inside `[0, widthPx]`, and keep the rightmost item's icon (no `itemIndex != lastSelectedIndex` exclusion).
    - When `!stacked` or fallback drops icons (`drawsIcons = false`): preserve exact existing inline/text-only geometry.

### 2. `:app` (Android widgets + `FullscreenWidgetActivity`)

- Remove duplicate `app/.../HourlyFooterLayoutPlanner.kt` and update `HourlyFooterRenderer` to delegate to `com.weatherwidget.shared.graph.HourlyFooterLayoutPlanner`, adding `textHeight(paint)`, `shouldStack(heightPx, density, labelScale)`, `stacked` parameter on `planHourLabels`, and `stacked=` in the verbose `HourlyFooterRenderer` log.
- `GraphLayout` & `TemperatureGraphRenderer`: compute `stacked = HourlyFooterRenderer.shouldStack(heightPx, density, labelScale)`, size `footerTop` via `HourlyFooterLayoutPlanner.bandHeightPx(...)` (with `FOOTER_STACKED_TOP_GAP_DP` clearance above the stacked icons instead of inline's `-1 dp`), and pass `stacked` into `HourlyFooterRenderer.planHourLabels`. Drawn icon bounds continue feeding `TemperatureGraphObstacleRegistry` automatically.
- `PrecipGraphGeometry` & `PrecipitationGraphRenderer`: compute `stacked = showHourlyIcons && HourlyFooterRenderer.shouldStack(heightPx, density, labelScale)`, pass `stacked` to `HourlyFooterRenderer.planHourLabels`, size `graphBottom` from `HourlyFooterLayoutPlanner.bandHeightPx(...)` (respecting `footerPlan.stacked && footerPlan.drawsIcons`), and align the unit-test fallback icon bounds in `calculateLayout` with `HourlyFooterLayoutPlanner.verticalBand(...)`.
- `CloudCoverGraphRenderer`: compute `stacked = showHourlyIcons && HourlyFooterRenderer.shouldStack(heightPx, density, labelScale)`, reserve stacked band height + top gap for `graphBottom`, and pass `stacked` into `HourlyFooterRenderer.planHourLabels`.
- `FullscreenWidgetActivity` reuses all three renderers directly, so fullscreen temperature, precipitation, and cloud cover graphs automatically stack.

### 3. `:desktop` (`DesktopGraphUtils`, `TemperatureGraph`, `PrecipitationGraph`, `CloudCoverGraph`)

- Update `hourlyFooter(textMeasurer, scale, canvasHeightPx)` in `DesktopGraphUtils.kt`:
  - Compute `logicalHeightDp = HourlyFooterLayoutPlanner.logicalHeightDp(canvasHeightPx, density)` and `stacked = HourlyFooterLayoutPlanner.shouldStack(logicalHeightDp)`.
  - Compute `bandHeight` via `HourlyFooterLayoutPlanner.bandHeightPx(...)` and `stackedIconGapPx = HourlyGraphDefaults.FOOTER_STACKED_ICON_GAP_DP.dp.toPx() * scale`.
  - Keep `footer.graphBottom(h, scale)` clearing the full band automatically for all three graphs and every overlay/label/clip.
- Update `footerMinLabelSpacingPx` and `footerLabelsWouldOverlap` to use `HourlyFooterLayoutPlanner.slotWidthPx(...)` so stacked mode benefits from the narrower horizontal footprint in both clock-hour cadence and date-mode slant detection.
- Update `drawHourlyFooterStrip` to place each icon and label via `HourlyFooterLayoutPlanner.verticalBand(...)` and `HourlyFooterLayoutPlanner.placeSlot(...)`, keeping the rightmost tick's icon when stacked while preserving exact inline behavior on compact windows (`< 300 dp`).

### 4. Living Documentation

- Update `arch/ARCHITECTURE.md` with a concise note on the shared `HourlyFooterLayoutPlanner` tall-canvas stacking rule (`>= 300 dp` logical height) alongside the hourly graph layout rules.

## Verification

### New Unit / UI Tests
- `HourlyFooterLayoutPlannerTest` (moved to `:shared` and expanded):
  - `shouldStack` threshold boundaries (`299.9 dp` vs `300 dp`) and `logicalHeightDp` with downscaled `bitmapScale < 1f`.
  - Stacked mode places every icon centered directly above its time label with exact `stackedIconGapPx` separation, keeps the rightmost item's icon inside `[0, widthPx]`, uses `max(textWidth, iconSize)` horizontal footprint (allowing icons to fit where side-by-side would overlap/drop them), and falls back to single-row text when `drawsIcons = false`.
  - `bandHeightPx`, `verticalBand`, `slotWidthPx`, and `placeSlot` match between inline and stacked modes (including edge clamping when icon is wider or narrower than text).
- Desktop footer tests in `DesktopGraphZoomTest`:
  - Verify stacked vs inline footprint (`slotWidthPx`) and cadence/slant behavior on compact (`< 300 dp`) vs tall (`>= 300 dp`) canvases.

### New Integration Tests
- `TemperatureGraphLabelPlacementRobolectricTest` (`:app`, Robolectric):
  - Tall temperature graph (`>= 300 dp`, including downscaled tall widget with `bitmapScale < 1f`) stacks icons above time labels, keeps the rightmost icon, lowers `footerTop`/`graphBottom` to clear the stacked band, and keeps the lowest plotted point and temperature labels clear of the stacked icons.
  - Compact temperature graph (`< 300 dp`) keeps inline single-row footer.
- `PrecipitationGraphRendererTest` (`:app`) & `CloudCoverGraphLabelPlacementRobolectricTest` (`:app`, Robolectric):
  - Tall precip/cloud graphs reserve stacked footer height and keep low right-edge percentage labels clear of the stacked rightmost icon.

### Existing Tests Updated
- Move `app/src/test/.../HourlyFooterLayoutPlannerTest.kt` to `shared/src/test/.../HourlyFooterLayoutPlannerTest.kt` and update imports to `com.weatherwidget.shared.graph.HourlyFooterLayoutPlanner`.
- Update `PrecipitationGraphRendererLogRoboTest.renderGraph_drawsHourIconsForEveryHourInZoomedInSpacing` to assert that tall canvases (`320dp`, stacked) keep all hourly icons including the rightmost tick while compact canvases (`220dp`, inline) still drop the last icon.

### Runtime & Gate Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Capture updated screenshots on Fold 4 (fullscreen hourly temperature + widget #392 `662×465 dp`) and verify Fold 4 logcat (`HourlyFooterRenderer: ... stacked=true`) plus desktop tall window rendering (`952×987 dp`).
