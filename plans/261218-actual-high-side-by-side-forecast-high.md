# Hourly Temperature Graph: Side-by-Side Coincident Highs & Header-Band Ceiling

## User Prompts

1. `Pixel 7 pro: temperature graph: label 60.9 goes far into header.  Better if would be side by side with 61 forecast high.`
2. `go`
3. `It would be if the two high labels where more centered around the peaks.  Currently it looks like one is centered and the other is to the right.`
4. `It would be better if the two high labels where more centered around the peaks.  Currently it looks like one is centered and the other is to the right.`

## Evidence & Root Cause

Captured live widget dumps on Pixel 7 Pro (`2A191FDH300PPW`, `1080×2340`, `density = 2.625`) via `DUMP_WIDGETS`:
- **Widget `88`** (`373×310 dp`, rendered `979×813 px`, `TEMPERATURE`, `WIDE -9/+9`, `offset = -12`, Thu 12p–Fri 4a, `NWS`):
  - Header bar spans `y ≈ 0..27 dp` (`headerBandBottomPx` = `(15 + 24/2) = 27 dp` scaled by `unitScalePx`).
  - Forecast `HIGH` (`61°`, white) sits cleanly below the header at `x = 119..205 px` (`45.3..78.1 dp`), `y = 97..142 px` (`37.0..54.1 dp`).
  - Observed `ACTUAL_HIGH` (`60.9°`, pink) sits at `x = 102..241 px` (`38.9..91.8 dp`), **`y = 16..62 px` (`6.1..23.6 dp`)** — directly over `46.2° -0.6` in the header bar, with a vertical pink leader line cutting straight through `61°`.
  - To the right of `61°` (`x = 218..357 px`), the curves drop immediately to `y = 180..351 px` (`68.6..133.7 dp`), leaving completely open sky beside `61°` while keeping `Thu` (`x = 2..100 px`) clear on the left.
- **Widget `78`** (`373×203 dp`, `979×532 px`, `TEMPERATURE`, `WIDE`):
  - Single uncontested forecast `HIGH` (`64°`) ink sits at `y = 26.3..43.4 dp` (its font-box top sits ~1 dp above `headerBandBottomPx = 27 dp` because `TemperatureAxisScale.MAX_HEADROOM_FRACTION = 0.22` caps axis headroom on 2-row widgets). This confirms that unstepped lone peaks must not be dropped for grazing `headerBandBottomPx`, whereas *displaced/stacked* labels must never climb above `minTopPx`.

### Root Cause (Shared `:shared` Label Engine)

1. **`ActualExtremePlacers.place` only side-slides sliver overlaps (`<= 25%` width) and otherwise stacks straight UP:**
   - `LabelGeometryResolver.sortCandidates` places the warmer forecast `HIGH` (`61°`) before the slightly cooler `ACTUAL_HIGH` (`60.9°`).
   - `61°` claims the natural peak slot right below `headerBandBottomPx` (reserved by `TemperatureAxisScale.topHeadroomPx` for a single peak label).
   - `ACTUAL_HIGH` (`60.9°`) lands at nearly the same `(x, y)`, overlapping `61°` head-on (`overlapX > 0.25 * textWidth`).
   - `ActualExtremePlacers.place(placeAbove = true)` skips the 25% sliver side-slide and steps vertically UP above `61°` (`top -= bounds.bottom - blocker.top + stackGapPx`), which both inverts temperature order (`60.9°` above `61°`) and shoots a pink leader line through `61°`.
2. **`TemperatureLabelEngine`, `ActualExtremePlacers`, and `CurveFitPlacer` ignore Android's overlaying header band (`minTopPx = headerBandBottomPx`):**
   - `ActualExtremePlacers.place` checks `top < GraphLabelArea.TOP` (`0f`), so on Android home-screen widgets stepping up above `61°` into `[0, headerBandBottomPx]` is treated as "on screen" and stamped over the header.
   - On Desktop and Android Fullscreen (`minTopPx = 0f`), that same vertical step lands at `top < 0f` and silently **drops** `ACTUAL_HIGH` (`PlaceDrop: reason=noRoomAboveActualCurve`) instead of placing it side-by-side with `61°`.
3. **Symmetric gap in `TemperatureLabelEngine`'s main step loop for displaced `FORECAST_HIGH` labels:**
   - At `step >= 1, placeAbove = true`, `bounds.top >= 0f || (mayRunOffTop && bounds.bottom > 0f)` allows a forecast high displaced by a blocker (e.g. a slightly warmer `ACTUAL_HIGH` on a sharp peak whose shoulders block `step = 0, below`) to step upward into the header band (or even above `y = 0`).

## Proposed Design (Maximizing `:shared`)

All placement rules live in `:shared` so Android widgets, Android Fullscreen, and Desktop stay identical; platform renderers only pass `minTopPx`.

### 1. Pass `minTopPx` into `TemperatureLabelEngine.computePlacements` (`:shared`)
- Add `minTopPx: Float = GraphLabelArea.TOP` to `TemperatureLabelEngine.computePlacements(...)`.
- **Android (`TemperatureGraphAnnotationRenderer.placeTemperatureLabels`):** pass `minTopPx = if (input.hasHeaderOverlay) maxOf(GraphLabelArea.TOP, input.headerBandBottomPx) else GraphLabelArea.TOP` (and add `hasHeaderOverlay: Boolean = true` to `TemperatureGraphAnnotationRenderer.Input`, wired from `TemperatureGraphRenderer` so Fullscreen's `hasHeaderOverlay = false` stays `0f` cleanly).
- **Desktop (`TemperatureGraph.kt`):** header sits above the canvas, so keeps default `minTopPx = GraphLabelArea.TOP` (`0f`).

### 2. High Side-by-Side Placement in `ActualExtremePlacers.place` (`:shared`)
- Pass `forecastPoints: List<Pair<Float, Float>> = emptyList()` and `minTopPx: Float = GraphLabelArea.TOP` into `ActualExtremePlacers.place`.
- Preserve existing `ACTUAL_LOW` (`placeAbove = false`) sliver side-slide (`SIDE_SLIDE_MAX_WIDTH_FRACTION = 0.25f`, `ACTUAL_EXTREME_STACK_GAP_DP = 1.5f`) untouched.
- For `placeAbove = true`, when `bounds` is blocked by an obstacle on step 1:
  - Attempt **side-by-side placement** before vertical stacking whenever:
    - the blocker is a forecast high (`blockerMeta?.role in TemperatureLabelResolver.FORECAST_HIGH_ROLES`), **or**
    - stepping vertically above `blocker` would push `top < effectiveMinTop` (`maxOf(GraphLabelArea.TOP, minTopPx)`).
  - Horizontal gap: `HIGH_SIDE_BY_SIDE_GAP_DP = 5f` (`5 dp * density`, roughly one clean space width between e.g. `61°` and `60.9°`).
  - Vertical alignment:
    - When paired with a `FORECAST_HIGH_ROLES` blocker, align `baseTop = blocker.top` so the pair sits cleanly on the same horizontal row (`61°  60.9°`).
    - Otherwise keep `baseTop = top`.
    - Re-check the actual curve across `[candLeft, candRight]` via `verticalFor(...)` and lift `candTop = minOf(baseTop, slidV.top)` only if the actual curve climbs higher under the slid span.
    - Effective vertical floor for the side slot: `sideMinTop = minOf(effectiveMinTop, blocker.top)` (clamped `>= GraphLabelArea.TOP`), so on short 2-row widgets where `MAX_HEADROOM_FRACTION` placed `blocker` slightly above `headerBandBottomPx`, the partner can still sit beside `blocker` at the same height without climbing higher into the header.
  - Side preference (trying preferred side first, then falling back to the opposite side):
    - If `abs(geometry.sx - blockerCenterX) > 2f * density`, try the side matching `geometry.sx`'s offset from `blockerCenterX` first (preserving chronological left-to-right order).
    - Otherwise (coincident peaks), try the **inward** side first (`if (blockerCenterX < widthPx / 2f) right else left`) so edge-adjacent peaks expand into open interior sky instead of competing with edge day labels (`Thu`/`Fri`).
  - Candidate validation:
    - Fully on screen: `candRect.left >= 0f && candRect.right <= widthPx && candRect.top >= sideMinTop && candRect.bottom <= heightPx`.
    - No obstacle collision: `!blocked(...)`.
    - No curve collision on either curve: `combinedCurveIntrusion(actualVisiblePoints, forecastPoints, candRect).isEmpty`.
  - Emit with `drawLeaderLine = false` and `reason = "sideBySideAbove"` (no vertical leader line floating over empty air or cutting through `61°`), and log `SideBySide: role=... dx=... dy=...`.
- Header-band guard on vertical stepping (`steps > 1`, i.e., after any vertical step above a blocker):
  - Reject vertical steps whose `top < effectiveMinTop` (`maxOf(GraphLabelArea.TOP, minTopPx)`), preventing a stacked `ACTUAL_HIGH` from ever entering the widget header. (An unstepped lone peak still checks `GraphLabelArea.TOP` so short 2-row widgets never drop their single peak label.)

### 3. Header-Band Guard & Side-by-Side Fallback for Displaced `FORECAST_HIGH` (`:shared`)
- In `TemperatureLabelEngine.computePlacements` main step loop:
  - Scope `mayRunOffTop` strictly to `step == 0` (natural peak slot on ultra-short canvases).
  - For `step >= 1 && placeAbove`, require `bounds.top >= maxOf(GraphLabelArea.TOP, minTopPx)` so displaced labels never climb into the header bar.
  - If a `FORECAST_HIGH_ROLES` candidate cannot place at `step == 0` (neither above—blocked by `ACTUAL_HIGH`—nor below—e.g. blocked by sharp peak shoulders), try the shared side-by-side helper beside the blocking `ACTUAL_HIGH` before stepping vertically (`step >= 1`), preserving existing `actualHigh.y < forecastHigh.y` behavior whenever `step == 0, below` fits cleanly.
- In `CurveFitPlacer.tryDirection`: pass `minTopPx` and require `newBounds.top >= maxOf(GraphLabelArea.TOP, minTopPx)` when `placeAbove = true` so upward curve-fit lifts also stay below the header band.

### 4. Living Documentation
- Update `arch/ARCHITECTURE.md` to document side-by-side coincident high placement and the `minTopPx` header-band ceiling on displaced/stacked temperature labels.

## Verification Plan

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/ActualExtremeSideSlideTest.kt` (or a new `TemperatureHighSideBySideTest.kt`, `ShortDuration`):
  - Reproduces Pixel 7 Pro widget 88 geometry (`61°` forecast `HIGH` + `60.9°` `ACTUAL_HIGH` at same peak, `minTopPx = headerBandBottomPx`): verifies `60.9°` is placed side-by-side to the right of `61°`, aligned vertically with `61°`, strictly below `headerBandBottomPx`, with `drawLeaderLine == false`, `reason == "sideBySideAbove"`, and zero overlap with `61°` or curves.
  - Verifies Desktop/Fullscreen (`minTopPx = 0f`) with coincident `61°` / `60.9°` peak near `y = 0` places `60.9°` side-by-side instead of dropping it (`noRoomAboveActualCurve`).
  - Verifies side selection picks the open-sky side when a rising curve blocks one side, picks left when the peak is near the right edge, and preserves left-to-right chronological order when peaks are slightly offset in `x`.
  - Verifies vertical stepping above a blocker is rejected when `top < minTopPx` (never enters header band) when both sides are blocked.
  - Verifies reverse case (`ACTUAL_HIGH` slightly warmer than `HIGH` on a sharp peak where `step = 0` below is curve-blocked) places `HIGH` side-by-side instead of stepping into the header.

### New Integration Tests
- `app/src/test/java/com/weatherwidget/widget/TemperatureGraphLabelPlacementRobolectricTest.kt` (`LongDuration`):
  - End-to-end `TemperatureGraphRenderer.renderGraph` reproduction of Pixel 7 Pro widget `88` (`373×310 dp`, `hasHeaderOverlay = true`, `headerBandBottomPx` from `GraphLabelArea.headerBandBottomPx`, Thu 12p–Fri 4a with `61°` forecast high and `60.9°` actual high at ~3p): verifies both `61°` and `60.9°` are placed, both sit below `headerBandBottomPx`, their horizontal boxes do not overlap, their baselines align side-by-side, `60.9°` draws no leader line, and left `Thu` day label still fits cleanly without overlapping either temp label or header.

### Existing Tests Updated
- Verify all existing tests pass without weakening invariants, specifically:
  - `ActualExtremeSideSlideTest` (existing `ACTUAL_LOW` sliver-slide and head-on vertical step)
  - `TemperatureLeftEdgeHighOrderTest` (left-edge `ACTUAL_HIGH` drops below warmer forecast high)
  - `TemperatureLabelCollisionOrderTest` (`actual=87 / forecast=85` keeps `87.baselineY < 85.baselineY`)
  - `TemperatureGraphLabelPlacementRobolectricTest` (Fold-4 `widget-392` overlay test and `actual=64 / forecast=62` peak collision test)
  - `CrossPlatformDuplicateNamesTest`

### Runtime Verification
- Run full end-of-task cross-platform gate: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Capture updated `widget-88.png` and `widget-78.png` on Pixel 7 Pro (`2A191FDH300PPW`) via `DUMP_WIDGETS` and visually confirm `60.9°` sits cleanly side-by-side with `61°` below the header, with `Thu` untouched and `widget-78` unaffected.
- Visually verify Desktop hourly temperature graph on a past/current day peak.
