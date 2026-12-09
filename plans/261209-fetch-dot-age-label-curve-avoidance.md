# Curve-aware placement for fetch-dot staleness age label

## User Prompts

1. `Desktop and fold-4 : take a screenshot.  minute label on now dot overlaps actual line.  Is drawn on top, would look better if drawn below.`

## Evidence

- Captured the running Desktop hourly temperature window (`desktop.png`, 1234×1060) and Galaxy Z Fold 4 (`RFCT70G352Y`) home-screen temperature widget (`fold4-widget-392.png`, widget 392, 662×465 dp via `DUMP_WIDGETS`).
- In both captures, the pink observed (actual) temperature line drops steeply from `~47°` into the `43.2°` fetch dot, and the staleness minute label (`27m` on desktop, `26m` on Fold 4) is drawn **above** the dot directly across the falling pink line even though there is open dark space directly **below** the dot (above the `42°` dashed forecast curve).
- Compare with yesterday's capture (`plans/261208-fetch-dot-age-label-above-dot.md`), where the pink actual line was **rising** steeply into the fetch dot and placing the label below drew it across the rising pink line while above was open.

## Root Cause

- `FetchDotLabel.placeAgeLabel` (`shared/src/main/kotlin/com/weatherwidget/shared/graph/FetchDotLabel.kt`) chooses between **above** and **below** solely from `[topLimit, bottomLimit]` clipping and `existingBounds` label-box obstacles, with a fixed **above-first** default (`plans/261208-fetch-dot-age-label-above-dot.md`).
- It has no awareness of the plotted temperature curves (`actualVisiblePoints`, `forecastPoints`, or visible future `expectedPoints`), so whenever the actual temperature line falls steeply into the fetch dot, `aboveBounds` is treated as unobstructed and the pink age label is painted directly over the pink line.

## Proposed Fix

Make shared `FetchDotLabel.placeAgeLabel` curve-aware using the existing `curveIntrusionInLabel` helper in `:shared` (`CurveIntrusion.kt`) so the staleness age label automatically picks the clear side of the fetch dot (below when the actual line approaches from above, above when it approaches from below, above on an unobstructed tie):

1. **`:shared` (`shared/src/main/kotlin/com/weatherwidget/shared/graph/FetchDotLabel.kt`)**
   - Add `const val CURVE_PAD_DP = 2f` (matching `HourlyDayLabelPlacer.CURVE_PAD_DP`).
   - Extend `placeAgeLabel(...)` with optional parameters (defaulting to empty/0f for backward compatibility):
     - `actualCurve: List<Pair<Float, Float>> = emptyList()` — the solid pink observed line up to the fetch dot.
     - `otherCurves: List<List<Pair<Float, Float>>> = emptyList()` — the dashed forecast curve and visible future ghost/expected curve.
     - `curvePadPx: Float = 0f` — vertical padding around the candidate box when testing `curveIntrusionInLabel`.
   - Score each candidate side (`above`, `below`) by a 4-level priority ladder (lower is better; exact ties go to `above` to preserve the unobstructed default):
     1. Clipped outside `[topLimit, bottomLimit]`
     2. Collides with an existing text/dot obstacle (`existingBounds`)
     3. Intersects `actualCurve` (solid same-color pink line — worst line overlap)
     4. Intersects any curve in `otherCurves` (white dashed forecast or faint dotted ghost line)
   - Keep existing outward `bumpStepPx` stepping gated on obstacle collisions so curve avoidance flips sides cleanly without shooting off with a leader line when the opposite side is blocked by a label or edge.

2. **`:app` (`app/src/main/java/com/weatherwidget/widget/TemperatureGraphRenderer.kt`, `TemperatureFetchDotRenderer.kt`)**
   - Pass the rendered graph's `actualCurve` (`series.actualVisiblePoints`) and `otherCurves` (`series.forecastPoints` plus future `series.expectedPoints` when the ghost line is visible, matching `TemperatureGraphAnnotationRenderer.placeDayLabels`) into `TemperatureFetchDotRenderer.Input` (defaulting to `emptyList()`).
   - Forward `actualCurve`, `otherCurves`, and `curvePadPx = dpToPx(context, FetchDotLabel.CURVE_PAD_DP * input.labelScale)` to `FetchDotLabel.placeAgeLabel` in `drawStaleness`, and remove the dead unused `provisional` placement in `resolveStalenessPlan`.

3. **`:desktop` (`desktop/src/main/kotlin/com/weatherwidget/desktop/TemperatureGraph.kt`)**
   - Hoist the visible curve lists (`actualVisiblePointsList`, `forecastPointsList`, and future `expectedCoords` when `ghostLineDrawn`) so both `drawDayLabels` and `FetchDotLabel.placeAgeLabel` share them.
   - Pass `actualCurve = actualVisiblePointsList`, `otherCurves = otherCurves`, and `curvePadPx = FetchDotLabel.CURVE_PAD_DP.dp.toPx() * scale` into `FetchDotLabel.placeAgeLabel`.

4. **Living docs (`arch/ARCHITECTURE.md`)**
   - Update the fetch-dot staleness age placement note to reflect curve-aware selection (avoids clipping, obstacles, the observed actual curve, and forecast/ghost curves; defaults above on ties).

## Verification

### New Integration Tests
- Android Robolectric (`app/src/test/java/com/weatherwidget/widget/TemperatureGraphLabelPlacementRobolectricTest.kt`): full `TemperatureGraphRenderer.renderGraph` integration test modeling today's Fold-4/Desktop steeply falling observed curve (`47° -> 44.6° -> 43.2°`) above a `42°` forecast low in a 4 h window with 26 m age — asserts `stalenessBounds` lands **below** `fetchY`, stays above the footer/bottom limit, does not intersect the actual curve, and stays disjoint from the `42°` forecast low and `43.2°` fetch-dot value labels.

### New Unit / UI Tests
- Shared (`shared/src/test/kotlin/com/weatherwidget/shared/graph/FetchDotLabelTest.kt`):
  - Falling `actualCurve` entering from above flips `placeAgeLabel` **below** the dot (`placeAbove == false`).
  - Rising `actualCurve` entering from below keeps `placeAgeLabel` **above** the dot (`placeAbove == true`).
  - Flat `actualCurve` at `dotY` does not trigger false intrusion (remains above when otherwise clear).
  - Falling `actualCurve` above + `otherCurves` (forecast) below still flips **below** (prioritizing avoiding the solid same-color actual line over the dashed forecast line).
  - Flat `actualCurve` + `otherCurves` directly above flips **below**.
  - Falling `actualCurve` above + text obstacle (`existingBounds`) directly below stays **above** (text-on-text collision avoidance outranks curve avoidance).
- Desktop Compose UI (`desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopUiTest.kt`): zoomed-in hourly graph with a steeply falling observed curve into the fetch dot asserts the staleness age label (`27m`) is placed strictly **below** `dotCenter` (`rect.top > dot.y`).

### Existing Tests Updated
- Verify all existing tests in `FetchDotLabelTest`, `TemperatureGraphLabelPlacementRobolectricTest` (including the steeply rising observed curve test from `261208`), `TemperatureGraphRendererRegressionTest`, and `DesktopUiTest` continue to pass unchanged.

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Capture fresh screenshots of both Desktop (`Weather Widget` window) and Fold 4 (`RFCT70G352Y`, widget 392 via `DUMP_WIDGETS`) to confirm the minute label sits cleanly on the open side away from the actual line.
