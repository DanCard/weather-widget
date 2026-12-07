# Hourly Temperature Graph Vertical Stretch (Pixel-Based Headroom)

## User Prompts

1. `Desktop: Hourly graph and fold-4, on temperature graph what do you think of stretching the graph vertically?  There is empty space at top and bottom that could be used.`
2. `implement`

## Evidence & Root Cause

Both Android (`app/src/main/java/com/weatherwidget/widget/GraphLayout.kt`) and Desktop (`desktop/src/main/kotlin/com/weatherwidget/desktop/TemperatureGraph.kt`) independently padded the hourly temperature Y-axis in **degrees** rather than pixels:

```kotlin
topBuffer = (rawRange * 0.10f).coerceAtLeast(3.0f)
bottomBuffer = (rawRange * 0.03f).coerceAtLeast(2.5f)
```
(plus `GRAPH_TOP_PADDING_DP = 16dp` on Android even when no RemoteViews header overlays the canvas, e.g., `FullscreenWidgetActivity`).

- On a 24 h view (`39°..62°`, `rawRange = 23°` on Fold-4 fullscreen `~750dp` tall), `3.0° + 2.5°` consumed ~19% (~`150dp`) of vertical plot height as empty space.
- On a zoomed-in 4 h view (`54°..60.1°`, `rawRange = 6.1°` on Fold-4), `3.0° + 2.5° = 5.5°` consumed **~47%** of the entire canvas height (~`360dp` blank above and below the curve).
- Additionally, Desktop included `expectedTemps` (`forecast + appliedDelta`) in `rawMin..rawMax` while Android's `GraphLayout.computeScaling` did not.

## Design

### 1. Shared `:shared` scaling helper (`TemperatureAxisScale.kt`)

Add `shared/src/main/kotlin/com/weatherwidget/shared/graph/TemperatureAxisScale.kt`:

- **Pixel-based label headroom**:
  - `topHeadroomPx(labelHeightPx, unitScalePx) = labelHeightPx + (TEMP_PREFERRED_ABOVE_GAP_DP + TOP_EXTRA_BREATHING_DP) * unitScalePx` (`labelHeight + 5 dp`).
  - `bottomHeadroomPx(labelHeightPx, unitScalePx) = labelHeightPx + (PREFERRED_BELOW_GAP_DP + BOTTOM_EXTRA_BREATHING_DP) * unitScalePx` (`labelHeight + 5 dp`).
  - Clamped to `<= MAX_HEADROOM_FRACTION` (`0.22f`) of `graphHeightPx` on ultra-short canvases so the curve keeps ≥ 56% of plot height even on 1-row widgets.
- **Modest flat-curve floor (`MIN_SPAN_DEGREES = 4f`)**:
  - When `rawRange < 4°`, expand symmetrically around the midpoint to `4°` so tiny `0.2–1°` ripples don't look like dramatic cliffs; for any `rawRange >= 4°`, use exact `rawMin..rawMax`.
- **Exact headroom mapping**:
  - `innerHeight = (graphHeightPx - clampedTop - clampedBottom).coerceAtLeast(1f)`
  - `degreesPerPx = span / innerHeight`
  - `minTemp = spanMin - clampedBottom * degreesPerPx`, `maxTemp = spanMax + clampedTop * degreesPerPx`, `tempRange = maxTemp - minTemp`
  - Under standard `yAt(t) = graphTop + graphHeight * (1f - (t - minTemp) / tempRange)`, `spanMax` lands at `graphTop + clampedTop` and `spanMin` lands at `graphBottom - clampedBottom`.
- **Shared top padding constants**:
  - `HEADER_ABOVE_TOP_PADDING_DP = 2f` when the header sits above the graph canvas (Android `FullscreenWidgetActivity` where `headerBandBottomPx == 0f`, and Desktop `TemperatureGraph`).
  - `WIDGET_OVERLAY_TOP_PADDING_DP = 16f` when Android's RemoteViews header overlays the bitmap top (`headerBandBottomPx > 0f`).

### 2. Wire into Android (`GraphLayout.kt`, `TemperatureGraphRenderer.kt`)

- Replace duplicated degree-buffer math in `GraphLayout.computeScaling` with delegation to `TemperatureAxisScale.compute`.
- Compute `layout` before scaling in `TemperatureGraphRenderer.renderGraph`, passing `hasHeaderOverlay = headerBandBottomPx > 0f` so Fullscreen uses `2dp` top padding (matching Desktop) while home-screen widgets keep `16dp`.
- Include visible ghost-line temperatures (`forecast + appliedDelta` at/after `fetchTime` when `TemperatureGraphSeriesRenderer.shouldRenderGhostLine` is true) and in-window `lastObservedTemp` in the scaling temperature set.

### 3. Wire into Desktop (`TemperatureGraph.kt`)

- Hoist `footer`, `top`, `graphHeight`, `tempLabelHeight`, and `ghostLineDrawn` ahead of Y-scaling in `desktop/src/main/kotlin/com/weatherwidget/desktop/TemperatureGraph.kt`.
- Replace duplicated degree-buffer math with `TemperatureAxisScale.compute`, passing visible future `expectedTemps` only when `ghostLineDrawn` is true (plus `forecastTemps` and `actualLinePoints`).

### 4. Living Documentation

- Update `arch/ARCHITECTURE.md` to document `TemperatureAxisScale` as the shared pixel-headroom Y-scaling rule across Android widgets, Android fullscreen, and Desktop.

## Verification Plan

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/TemperatureAxisScaleTest.kt` (`ShortDuration`):
  - Exact pixel placement: `yAt(rawMax) == graphTop + topHeadroomPx` and `yAt(rawMin) == graphBottom - bottomHeadroomPx` across 24 h (`39°..62°`) and narrow 4 h (`54°..60.1°`) windows on tall (`750dp`) and desktop (`500dp`) canvases.
  - Nearly-flat curve (`rawRange = 1.5°`) expands symmetrically to `MIN_SPAN_DEGREES` (`4°`).
  - Ultra-short canvas (`100px`) clamps headroom to `MAX_HEADROOM_FRACTION` (`22%`) per edge so the curve keeps ≥ 56% of plot height.
  - Fallback behavior on empty / NaN-only temperature input.

### New Integration Tests
- `app/src/test/java/com/weatherwidget/widget/TemperatureGraphLabelPlacementRobolectricTest.kt` (`LongDuration`):
  - Add a tall-canvas vertical-utilization test verifying that a Fold-4 fullscreen hourly render (`headerBandBottomPx = 0f`, `rawRange = 6.1°` and `23°`) stretches plotted points to within label headroom of top and bottom (using >80% of plot height) while keeping peak/trough labels inside `[0, footerTop]` with no clipping and keeping ghost-line points in bounds when `appliedDelta` is active.
- `desktop/src/test/kotlin/com/weatherwidget/desktop/TemperatureGraphVerticalStretchTest.kt` (`MediumDuration` / Compose headless):
  - Verify `TemperatureAxisScale` integration on Desktop `TemperatureGraph` across tall/narrow-range windows.

### Existing Tests Updated
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh` and inspect any existing label-placement or layout tests if expected Y coordinates shift due to the tighter vertical fill.

### Runtime Verification
- Visually inspect updated screenshots on Fold-4 (`FullscreenWidgetActivity` hourly 4 h zoomed and 24 h views) and live Desktop hourly temperature view (`./scripts/buildStart-desktop.sh`) to verify clean top/bottom label clearance and vertical stretch.
