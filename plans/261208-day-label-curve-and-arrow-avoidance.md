# Hourly Day-Label Curve & Nav-Arrow Avoidance

## User Prompts

1. `Fold-4 : The "Tue" label on left side, overlaps with actual line label.`
2. `go`

## Evidence & Root Cause

Verified on Fold-4 (`RFCT70G352Y`, `widget-392`, `662×465 dp`, `1p–5p` narrow zoom) and live Desktop (`CloudCoverGraph`):

- On Fold-4 `widget-392`: the left-edge `Tue` stepped below `63.7°` (obstacle) and stopped at the first label-free slot (`y ≈ 56–78 px`), landing **directly across the rising pink actual temperature line**.
- On live Desktop (`CloudCoverGraph`): the left-edge `Tue` stepped below `85%` and landed **directly across the rising dashed cloud-cover curve**.
- **Root cause:** `:shared` `HourlyDayLabelPlacer` checks `obstacles` (placed text/icon boxes) but does not test plotted curves (`curveIntrusionInLabel`, already in `:shared`) or overlaid nav arrows (`NavArrowGeometry`).

## Design (Maximizing `:shared`)

1. **Curve avoidance in `:shared` `HourlyDayLabelPlacer.kt`:**
   - Add `curveSeries: List<List<Pair<Float, Float>>> = emptyList()` and `curvePadPx: Float = 0f` to `HourlyDayLabelPlacer.computePlacements(...)`.
   - Reuse existing `:shared` `curveIntrusionInLabel(series, paddedBox)` (exact segment-crossing test across `[box.left, box.right]`, expanded vertically by `curvePadPx`).
   - Two-tier vertical scan inside `[max(graphTop, headerBandBottomPx), graphBottom]`:
     1. Prefer the highest slot that clears **both** `obstacles` and all `curveSeries`.
     2. If every obstacle-free slot crosses a curve, fall back to the highest slot that clears `obstacles`, else `BOTTOM_FALLBACK` (`<= graphBottom`).
   - Expose shared `CURVE_PAD_DP = 2f` constant in `HourlyDayLabelPlacer`.

2. **Wire all 6 hourly graph renderers (Android + Desktop):**
   - **Android Temperature** (`TemperatureGraphAnnotationRenderer.placeDayLabels`): pass `curveSeries` (`actualVisiblePoints`, `forecastPoints`, and `expectedPoints` when ghost line is visible), `curvePadPx = input.scaledDpToPx(HourlyDayLabelPlacer.CURVE_PAD_DP)`, and include `input.navArrowVeto()` in `obstacles` so `Tue` also avoids `<` / `>`.
   - **Desktop Temperature** (`TemperatureGraph.kt`): pass `actualVisiblePointsList`, `forecastPointsList` (and `expectedCoords` when ghost line is drawn), `curvePadPx = HourlyDayLabelPlacer.CURVE_PAD_DP * scale`, and `labelVeto` (nav arrows) in `obstacles`.
   - **Android Precipitation & Cloud Cover** (`PrecipitationGraphRenderer.kt`, `CloudCoverGraphRenderer.kt`, `CloudCoverGraphLabels.kt`, `HourlyIndicatorRenderer.kt`): pass their plotted forecast + actual curve polylines and `curvePadPx`.
   - **Desktop Precipitation & Cloud Cover** (`DesktopGraphUtils.drawDayLabelsFooterAndNow`, `PrecipitationGraph.kt`, `CloudCoverGraph.kt`): pass their plotted forecast + actual curve polylines and `curvePadPx`.

3. **Living Documentation:**
   - Update `arch/ARCHITECTURE.md` to note `HourlyDayLabelPlacer` avoids plotted curves and nav arrows before falling back to obstacle-only slots.

## Verification Plan

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/HourlyDayLabelPlacerTest.kt` (`ShortDuration`):
  - Day label skips a curve segment crossing the top slot (even when no text obstacle is there) and lands in open space below the curve.
  - Falls back to obstacle-free slot when curves span every vertical position.

### New Integration Tests
- `app/src/test/java/com/weatherwidget/widget/TemperatureGraphLabelPlacementRobolectricTest.kt` (`LongDuration`):
  - Extend the Fold-4 `widget-392` narrow-window test to assert the left `Tue` label does **not** intersect the actual curve, forecast curve, `63.7°` label, or left nav arrow.

### Existing Tests Updated
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh` to verify all JVM, Desktop, and emulator tests pass cleanly.

### Runtime Verification
- Dump `widget-392` on Fold-4 (`RFCT70G352Y`) via `DUMP_WIDGETS` and verify visually that left `Tue` clears the pink actual line, `63.7°`, `61°`, and `<`.
- Capture live Desktop window and verify `Tue` clears the curve there as well.
