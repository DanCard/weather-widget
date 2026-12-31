# Night Rain Label Avoids Today Column Overlay (Android + Desktop)

Date: 2026-12-30. Status: implemented (Fold 7 + desktop verified 2026-12-30 16:13 PST).

## User Prompts

1. `fold-7 : take a screen shot, overnight rain label between today and tonight is covered.  Would fit if moved lower.`
2. `go`

## Evidence (Galaxy Z Fold 7, `SM-F966U1`, `RFCY61FPNZA`, 2026-12-30 16:00 PST)

Captured live Fold 7 screenshot (`1968×2184`, display `4630946449689556883`), replayed widget PNGs (`DUMP_WIDGETS`), and verbose renderer logcat:

- On OWM daily widgets **`392`** (`592×475dp`, 10 columns, visible on the home screen) and **`345`** (`719×475dp`, 11 columns), the overnight rain label **`.49in`** (`date=2026-12-31`, between `Today 30` and `Thu 31`) is buried directly underneath the `fcst` text of Today's **`+1.2 fcst`** (`+1.3 fcst` on the 16:00:22 tick) overlay block.
- Logcat at `16:00:22.418–16:00:22.454` confirms why:
  - **Widget 392** (Today column `x = 155.1..219.8`, `floorInkTop = 391.4`):
    - `DailyRainLabelLayout` placed `.49in` at `ink = (198.8, 341.2, 234.8, 355.2)` and logged **`clear=true minGapDp=2.0`**.
    - Immediately afterward, `TodayColumnOverlay` drew:
      - `delta` (`+1.3 fcst`) at `bounds = (153.4, 329.0, 221.5, 355.2)` — overlapping `.49in` horizontally by **22.7 px** (63% of `.49in`'s width) and vertically by **100%**.
      - `dominant_temp_age` (`59°`) at `bounds = (171.4, 366.5, 203.4, 392.6)`.
  - **Widget 345** (Today column `x = 155.7..220.6`, `floorInkTop = 351.1`):
    - `DailyRainLabelLayout` placed `.49in` at `ink = (199.6, 306.3, 235.6, 320.3)` (`clear=true minGapDp=1.8`).
    - Immediately afterward, `TodayColumnOverlay` drew `delta` (`+1.3 fcst`) at `bounds = (154.1, 292.8, 222.2, 318.9)` and `dominant_temp_age` (`59°`) at `(172.2, 325.8, 204.2, 352.0)`.
- Below `+1.3 fcst` and Thu's `47°` (`y = 286.0..306.1` on widget 345; `317.3..339.4` on widget 392), to the right of Today's narrow `59°` (`right ≈ 203`), and above `Thu 31` (`floorInkTop = 351.1` / `391.4`), there is an empty ~60×23 px pocket where `.49in` (`36×14 px` ink) fits cleanly at full size without shrinking or touching any text.

## Root Cause

Both renderers draw passes in the wrong order:

1. **Android (`DailyForecastGraphRenderer.kt`)**:
   - Pass 1 draws columns (bars, icons, low labels, day names, daytime rain labels).
   - Pass 2 runs `DailyForecastRainLabelRenderer.drawNightRainLabels(...)` **before** `TodayColumnOverlayRenderer.draw(...)` — so `NightRainLabelPlacer` never sees `+1.3 fcst` or `59°` as obstacles.
   - Pass 3 runs `TodayColumnOverlayRenderer.draw(...)`, passing `rainPlacements.filter { it.date == todayDay.date }`. Tonight's rain label (between Today and Tomorrow) belongs to **Tomorrow's** column (`date == tomorrow`), so `TodayColumnOverlayRenderer` doesn't even see it — and paints `+1.3 fcst` straight on top of `.49in`.
   - Meanwhile, last night's label (`.081in`, `date == today`, between Tue and Today) *did* appear in `TodayColumnOverlayRenderer`'s obstacles, which forced `TodayColumnOverlayPlanner` to split `+1.3 fcst` and `59°` into two separate runs on widgets 392 and 345 (creating an unintended ~11 px gap between them) instead of letting the smaller night label route around the stacked Today overlay.
2. **Desktop (`DailyForecastGraph.kt`)**:
   - Has the same pass ordering: `DailyRainLabelLayout.layoutNights(...)` runs **before** `drawDesktopTodayOverlay(...)`. Because `drawRainLabel` calls `recordTodayObstacle`, a night rain label overlapping Today's horizontal bounds can push or split Today's overlay onto the bars rather than routing around it.

## Proposed Fix

Swap passes 2 and 3 on **both Android and Desktop** so the Today column overlay is laid out and drawn **before** night rain labels, and its measured ink row bands are added to Today column's `nightObstacles`:

1. **Android (`TodayColumnOverlayRenderer.kt`, `DailyForecastGraphRenderer.kt`)**:
   - Move `TodayColumnOverlayRenderer.draw(...)` ahead of `DailyForecastRainLabelRenderer.drawNightRainLabels(...)`.
   - At that point `rainLabelPlacements` contains only Pass-1 daytime/peak/radar rain labels, so Today's overlay still clears Today's daytime rain labels in `ABOVE` without ever being split or displaced by between-column night rain labels.
   - Have `TodayColumnOverlayRenderer.draw(...)` return both `placements` and `inkObstacles: List<DailyRainLabelPlanner.Box>`: for each drawn row (both single-run rows like `59°` and two-run value+caption rows like `+1.3` + `fcst`), rasterize row bands via `TextInk.textBands(paint, text, outlineWidth, InkScan.NIGHT_OBSTACLE_BAND_PX)` shifted to canvas coordinates (falling back to the row's font bounding box when `textBands` returns null under Robolectric).
   - Merge `inkObstacles` into `columnBoundsByColumn[todayIndex]`'s `nightObstacles` before running `DailyForecastRainLabelRenderer.drawNightRainLabels(...)`.
   - Because `DailyForecastRainLabelRenderer` passes `left?.nightObstacles.orEmpty() + right.nightObstacles` for every gap, **both** adjacent night rain labels — `(Yesterday → Today)` and `(Today → Tomorrow)` — automatically see Today's overlay ink as hard obstacles and route cleanly into open pockets (e.g. `.49in` drops cleanly below `+1.3 fcst`, between `59°` and `Thu 31`).
2. **Desktop (`DailyForecastGraph.kt`)**:
   - Move `drawDesktopTodayOverlay(...)` ahead of `DailyRainLabelLayout.layoutNights(...)` (still after `if (measureOnly) return ...` so the measuring pass and `overlayZoneMemo` behavior are unchanged).
   - Have `drawDesktopTodayOverlay(...)` return `List<DailyRainLabelPlanner.Box>`: for each drawn placement, extract `layout.inkBands(InkScan.NIGHT_OBSTACLE_BAND_PX)` grown by `layout.layoutInput.style.fontSize.toPx() * OUTLINE_STROKE_FRACTION / 2f` shifted by `(placement.bounds.left, placement.bounds.top)` (falling back to the placement box when empty).
   - Append those boxes to `nightLabelObstacles.getOrPut(todayColumnIndex, ::mutableListOf)` before running `DailyRainLabelLayout.layoutNights(...)`.
3. **Shared placement & living docs**:
   - `NightRainLabelPlacer` and `DailyRainLabelLayout` already handle arbitrary ink-band obstacles in `:shared` with no weight or algorithm changes needed.
   - Update `arch/ARCHITECTURE.md` (the daily night rain label paragraph) to document that Today's large overlay is placed before night rain labels and contributes its measured ink row bands to Today's night-label obstacles on both platforms.

## Verification & Testing

### New Integration Tests
- **Android instrumented test (`NightRainLabelSeparationInstrumentedTest.kt`)**: reproduce Fold 7 widget 392's OWM layout (Today `52.4°` low + `+1.3 fcst` / `59°` Today overlay + `.081in` left night label + `.49in` right night label + Thu `47°` low) with real Android font rasterization; assert:
  - `.49in` ink has **zero pixel overlap** with the `+1.3 fcst` and `59°` overlay boxes and sits below `+1.3 fcst`.
  - `.081in` ink has **zero pixel overlap** with `+1.3 fcst` and `59°`.
  - Today's `+1.3 fcst` and `59°` stay stacked contiguously in `BELOW` (not split by `.081in`).
- **Desktop Compose render test (`DesktopNightRainTodayOverlayRenderTest.kt` or added to `DesktopNightRadarStackRenderTest.kt`)**: render `DailyForecastGraph` with `largeTodayOverlayEnabled = true`, `+1.3 fcst` / `59°`, and overnight `.49in` between Today and Tomorrow; verify from the logged `nightRainLabel position` and `todayOverlay placement` bounds (and captured image) that `.49in` clears `+1.3 fcst` / `59°` and moves lower.

### New Unit / UI Tests
- **Android Robolectric test (`DailyLargeTodayLayoutRoboTest.kt`)**: verify that `DailyForecastGraphRenderer.renderGraph` with `useLargeTodayOverlay = true` and a night rain label on Tomorrow places Tomorrow's night rain label clear of the `delta` (`+1.3 fcst`) and `dominant_temp_age` (`59°`) overlay bounds (using the fallback bounding-box obstacles in Robolectric).

### Existing Tests Updated
- Run existing `DailyLargeTodayLayoutRoboTest`, `NightRainLabelSeparationInstrumentedTest`, `DailyRainLabelLayoutTest`, `NightRainLabelPlacerTest`, and desktop daily graph tests; update only if any test assumed night rain labels ran before Today's overlay.

### Runtime & Gate Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh` (cross-platform end-of-task gate + deploy).
- Install debug APK on Fold 7 (`RFCY61FPNZA`) via targeted `adb -s RFCY61FPNZA install -r`, trigger a repaint, and verify with a fresh Fold 7 screenshot (`screencap -d 4630946449689556883` + `DUMP_WIDGETS`) and `DailyRainLabelLayout` / `TodayColumnOverlay` logcat that `.49in` sits cleanly below `+1.3 fcst` between `59°` and `Thu 31`.
