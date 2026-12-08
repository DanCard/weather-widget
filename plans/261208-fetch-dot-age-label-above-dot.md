# Place fetch-dot staleness age label above the dot by default

## User Prompts

1. `fold-4: take a screen capture.  The 30m label would look better if it was above the now dot, instead of below it.`

## Evidence

- Captured Galaxy Z Fold 4 (`RFCT70G352Y`) inner display (`fold4-d0.png`, 1812×2176, `FullscreenWidgetActivity` hourly temperature view) and home-screen temperature widget (`fold4-widget-392.png`, widget 392, 662×465 dp via `DUMP_WIDGETS`).
- In both captures, the pink actual temperature curve rises steeply into the fetch dot (`62.6°` fullscreen, `64°` widget), and the staleness age label (`31m` / `11m`) is drawn **below** the dot directly across the pink line even though there is open dark space directly **above** the dot.

## Root Cause

- Android (`TemperatureFetchDotRenderer.resolveStalenessInitialLayout`) placed the staleness age label **below** the fetch dot first (`placeAbove = false`) and only flipped above on obstacle collision or bottom overflow (`bounds.bottom > heightPx`).
- Desktop (`TemperatureGraph.kt`) already intended to place the staleness age label **above** the dot first (its comment explicitly noted *"placed above the dot like Android — flipping below only on collision / if it would clip off the top"*), but had its own inline placement copy without Android's `ageValueSeparation` horizontal clearance against the adjacent value label.

## Proposed Fix

Consolidate fetch-dot staleness age label placement and value-label horizontal separation into `:shared` (`FetchDotLabel`) so Android and Desktop follow one canonical **above-first** rule:

1. **`:shared` (`shared/src/main/kotlin/com/weatherwidget/shared/graph/FetchDotLabel.kt`)**
   - Add `valueSideGapPx(baseSideGapPx, dotRadiusPx, ageLabelWidthPx, clearancePx)` so the adjacent temperature value label (`62.6°`) clears the centered age label horizontally on both platforms.
   - Add `AgePlacement` and `placeAgeLabel(...)` (following `NowIndicatorGeometry`'s dual Android-baseline / Compose-topLeft `ascent`/`descent` convention):
     - Try **above** the dot first (`dotY - dotRadius - padding - descent`), checking `bounds.top < topLimit` (`GraphLabelArea.TOP`) and obstacle collisions against `existingBounds`.
     - Flip **below** (`dotY + dotRadius + padding - ascent`) when above clips `topLimit` or collides with an obstacle, provided below fits cleanly within `bottomLimit` (or when above clips the top while below remains within `bottomLimit`).
     - Support vertical displacement stepping (`bumpStepPx`, `maxDisplacementSteps = 15`, `leaderLineMinSteps = 2`) when an obstacle remains on the chosen side, stopping before stepping outside `[topLimit, bottomLimit]`.
2. **`:app` (`app/src/main/java/com/weatherwidget/widget/TemperatureFetchDotRenderer.kt`, `TemperatureGraphModels.kt`)**
   - Delegate `ageValueSeparation`, provisional planning, and final staleness placement/displacement to `FetchDotLabel.valueSideGapPx` and `FetchDotLabel.placeAgeLabel`, passing `topLimit = GraphLabelArea.TOP` and `bottomLimit = input.graphTop + input.graphHeight` (`graphBottom`, matching desktop so a flipped-below label stays above the footer).
   - Remove the now-unused `StalenessInitialLayout` data class and update the `resolveValueLabelLayout` comment.
3. **`:desktop` (`desktop/src/main/kotlin/com/weatherwidget/desktop/TemperatureGraph.kt`)**
   - Measure `ageTextLayout` before positioning `valueTextLayout` and compute `sideGap` via `FetchDotLabel.valueSideGapPx` so wide age labels (`1h 30m`) never clip the corner of the adjacent temperature label.
   - Replace the inline `aboveRect`/`belowRect` logic with `FetchDotLabel.placeAgeLabel` (`ascent = -ageHeight`, `descent = 0f`, `topLimit = GraphLabelArea.TOP`, `bottomLimit = footer.graphBottom(h, scale)`, `collisionMarginPx = 2.dp.toPx() * scale`).
4. **Living docs (`arch/ARCHITECTURE.md`)**
   - Document that fetch-dot staleness age placement is shared in `FetchDotLabel.placeAgeLabel` (above-first, flipping below on top clip or obstacle collision).

## Verification

### New Integration Tests
- Full `TemperatureGraphRenderer.renderGraph` Robolectric integration test modeling the Fold-4 steeply rising observed curve in a narrow 4 h window with a 30 m age: asserts `stalenessBounds` lands above `fetchY`, inside `GraphLabelArea.TOP`, and disjoint from the adjacent value label and temperature/day labels.

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/FetchDotLabelTest.kt`: tests for `valueSideGapPx` and `placeAgeLabel` covering unobstructed above-first placement, top-edge clip flipping below, obstacle-above flipping below, obstacle-above with bottom clip staying above and bumping upward with leader line while obeying `topLimit`, and Compose top-left (`ascent = -h, descent = 0`) parity.
- `app/src/test/java/com/weatherwidget/widget/TemperatureGraphLabelPlacementRobolectricTest.kt`: tests verifying top-edge dot flips staleness label below and an obstacle above the dot flips staleness label below.
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopUiTest.kt`: assert in the zoomed-in fetch-dot age test that `ageBounds` is placed strictly above `dotCenter` (`rect.bottom < dot.y`).

### Existing Tests Updated
- `app/src/test/java/com/weatherwidget/widget/TemperatureGraphLabelPlacementRobolectricTest.kt`: update `staleness time label stays below an unobstructed middle dot` to expect placement **above** the unobstructed dot (`labelY < fetchY`).
- `app/src/androidTest/java/com/weatherwidget/widget/TemperatureGraphRendererRegressionTest.kt`: update `unobstructedFetchAgeStaysBelowDotAndBaseFillPaintRemainsImmutable` to expect placement **above** the unobstructed dot (`ageY < fetchY`).

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Capture Fold 4 (`RFCT70G352Y`) fullscreen and widget 392 (`DUMP_WIDGETS`) after install to confirm the age label sits cleanly above the pink fetch dot on both surfaces, and visually verify the desktop hourly popup.
