# Hourly Graph Header-Band, Bitmap-Scale, Day-Label, and Top-Headroom Consistency

## User Prompts

1. `Fold-4: What is the issue that high temp actual label is all the way to top over flowing with header?  What are options for a fix?`
2. `You mentioned inconsistencies in the code.  Do you want to fix those first?`
3. `Fix all the inconsistencies and discrepancies first.`
4. `Fix all the inconsistencies and discrepancies first.  Maximize shared code.`
5. `proceed`

## Evidence & Root Cause

Captured live widget `392` (`662×465 dp`, bitmap `566×398 px`, `density = 2.625`, `bitmapScale = labelScale = 0.326`, `unitScalePx = 0.855 px/dp`, `headerScale = 1.35`, `1p–5p` narrow zoom) on Fold-4 (`RFCT70G352Y`):

1. **Stale `HEADER_ROW_CENTER_DP = 5f` in `TemperatureHeaderFit.headerBandBottomPx`:**
   - `widget_weather.xml` now has `padding="0dp"` on `widget_root`, `graph_view` is `match_parent × match_parent` (bitmap top `y = 0` = widget top), and `current_weather_container` has `marginTop="0dp"` with `50 dp` touch zones and `-10 dp` child margins (`(50 - h)/2 - 10` → center at **`15 dp`**; top-right `13 dp`; center buttons `12 dp`).
   - Live measurement on `widget-392.png`: sun icon ink spans **`1.5–30.9 dp`** (center `16.2 dp`), `62.8°` text ink spans **`5.7–23.2 dp`** (center `14.5 dp`).
   - `TemperatureHeaderFit.headerBandBottomPx` still uses `HEADER_ROW_CENTER_DP = 5f` (from when `widget_root` had `8 dp` padding), returning `21.2 dp` (`18.1 px`) instead of `31.2 dp` (`26.7 px`) — **`~10 dp` too shallow**.
   - Stale comment in `TemperatureViewBinder.kt:49-50` still references header-item bitmap obstacles removed in `da576280`.

2. **Unscaled `density` in Android temperature annotations & label engine on downscaled bitmaps:**
   - `TemperatureGraphStyle.ensurePaints`, `GraphLayout`, and `TemperatureAxisScale` scale dp values by `unitScalePx = density * labelScale` (`0.855 px/dp` on Fold-4 `widget-392`).
   - `TemperatureGraphAnnotationRenderer` and `TemperatureGraphRenderer` pass unscaled `density` (`2.625 px/dp`, **3.07× too large**) to `TemperatureLabelEngine.computePlacements`, `placeDayLabels` (`DAY_LABEL_BOTTOM_PADDING_DP = 14f` became `36.75 px` = `43 dp` from bottom), `placeForecastDeltaLabel`, `placeDominantStationLabel`, `placeActualsSourceLabel`, `placeGhostLineLabel`, and `HourlyIndicatorRenderer.drawNowIndicator`.
   - Desktop already passes `scale` consistently everywhere.

3. **Three duplicated edge day-label placement implementations with header & footer collisions:**
   - Android Temperature (`TemperatureGraphAnnotationRenderer.placeDayLabels`): places `TOP` at `graphTop + h` (`16 dp`, ignoring `headerBandBottomPx`, so right `Tue` sat under the settings gear on `widget-392`), and `BOTTOM` at `heightPx - 14dp` unscaled (ignoring `graphBottom`, so left `Tue` landed directly over the `1p` sun icon on `widget-392`). Also does not use `HourlyTimelineGeometry.dayLabelEndpoints`.
   - Android Precip/Cloud (`HourlyIndicatorRenderer.computeDayLabelPlacements`): scans `yFrac = 0.05..0.92` inside `[graphTop, graphBottom]`, but its fallback `heightPx - 14dp` still drops below `graphBottom`.
   - Desktop Temp/Precip/Cloud (`DesktopGraphUtils.drawDayLabels`): hardcoded 3 slots (`8*scale`, `h*0.48`, `h - 48*scale`), ignoring `graphTop`/`graphBottom` and duplicating `HourlyTimelineGeometry.dayLabelEndpoints`.

4. **`TemperatureAxisScale.topHeadroomPx` ignores overlaying widget header (`hasHeaderOverlay = true`):**
   - `TemperatureAxisScale.topHeadroomPx` computes `labelHeight + 5 dp` from canvas `y = 0` and subtracts `graphTopPx`, aiming the peak label's top at `4 dp` from `y = 0`.
   - That is ideal for **Desktop** and **Android Fullscreen** (`hasHeaderOverlay = false`), where the header sits above the canvas.
   - On **Android home-screen widgets** (`hasHeaderOverlay = true`), `63.9°` landed at **`7.2–24.0 dp`**, directly over `☀ 62.8°` (`1.5–30.9 dp`). By contrast, Daily (`50 dp` / measured ink), Precip (`44 dp`), and Cloud (`38 dp`) all clear the header band.

## Design (Maximizing `:shared`)

### 1. Shared header-band & vertical area helpers (`:shared` `GraphLabelArea.kt`)
- Add `GraphLabelArea.headerBandBottomPx(rowCenterDp, tallestItemDp, unitScalePx)` and `GraphLabelArea.contextRect(width, bottom, headerBandBottomPx)` in `shared/src/main/kotlin/com/weatherwidget/shared/graph/GraphLabelArea.kt`.
- Update `TemperatureHeaderFit.kt` to delegate to `GraphLabelArea.headerBandBottomPx` with `HEADER_ROW_CENTER_DP = 15f` (matching `widget_weather.xml`'s `0 dp` root padding and `50 dp` zone / `-10 dp` child margin).
- Clean up stale obstacle comment in `TemperatureViewBinder.kt:49-50`.

### 2. Shared edge day-label planner (`:shared` `HourlyDayLabelPlacer.kt`)
- Add `shared/src/main/kotlin/com/weatherwidget/shared/graph/HourlyDayLabelPlacer.kt` as the single source of truth for left/right edge day-of-week labels across **all 6 hourly graph renderers** (Android Temp, Android Precip, Android Cloud, Desktop Temp, Desktop Precip, Desktop Cloud):
  - Calls `HourlyTimelineGeometry.dayLabelEndpoints(firstDateTime, lastDateTime, currentTime)` for dates, `isToday`, and short localized day names.
  - Computes `plotTop = maxOf(graphTop, headerBandBottomPx)` so day labels always clear Android's overlaying header band while sitting at `graphTop` on Fullscreen and Desktop.
  - Searches clear vertical baselines strictly within `[plotTop, graphBottom]` (top-first from `plotTop - ascent`, stepping down through middle and lower positions with `bounds.bottom <= graphBottom`, checking existing obstacles with optional `obstaclePadPx` inflation).
  - Fallback when every slot collides: bottom of the plot (`graphBottom - descent`, clamped ≥ `plotTop - ascent`) rather than dropping into the footer icon strip.
- Thin platform drawing shells:
  - Android Temperature (`TemperatureGraphAnnotationRenderer.placeDayLabels`) delegates to `HourlyDayLabelPlacer.computePlacements(...)` (passing `headerBandBottomPx` and `obstacles.bounds()`).
  - Android Precip & Cloud (`HourlyIndicatorRenderer.computeDayLabelPlacements` / `drawDayLabels`) delegates to `HourlyDayLabelPlacer.computePlacements(...)`.
  - Desktop Temp, Precip, Cloud (`DesktopGraphUtils.drawDayLabels`) delegates to `HourlyDayLabelPlacer.computePlacements(...)` (passing `graphTop`, `graphBottom`, `scale`, `occupied`), removing duplicated endpoint & 3-slot collision logic.

### 3. Uniform bitmap-space dp scaling (`unitScalePx = density * labelScale`) on Android
- On `TemperatureGraphAnnotationRenderer.Input`, expose `val unitScalePx: Float = density * labelScale` and `fun scaledDpToPx(dp: Float): Float = dp * unitScalePx`.
- Use `input.unitScalePx` / `input.scaledDpToPx(...)` consistently for:
  - `TemperatureLabelEngine.computePlacements(..., density = input.unitScalePx)`
  - `placeForecastDeltaLabel` (`FORECAST_DELTA_LABEL_PAD_DP`)
  - `placeDominantStationLabel` & `placeActualsSourceLabel` (`DOMINANT_STATION_LABEL_PAD_DP`)
  - `placeGhostLineLabel` (`GHOST_LINE_LABEL_PAD_DP`, `GHOST_LINE_LABEL_GAP_DP`)
  - `TemperatureGraphRenderer` → `HourlyIndicatorRenderer.drawNowIndicator(..., dpToPx = { it * unitScalePx })`
- Note: when `bitmapScale >= 1f`, `labelScale == 1f`, so `unitScalePx == density` (zero change on unscaled fullscreen/small canvases; fixes 3× gap inflation on downscaled large widgets like Fold-4).

### 4. Shared overlay-header headroom in `:shared` `TemperatureAxisScale.topHeadroomPx`
- Add `minLabelTopPx: Float = 0f` to `TemperatureAxisScale.topHeadroomPx`:
  ```kotlin
  fun topHeadroomPx(
      labelHeightPx: Float,
      unitScalePx: Float,
      graphTopPx: Float = 0f,
      minLabelTopPx: Float = 0f,
  ): Float {
      val fromCanvasTop =
          minLabelTopPx.coerceAtLeast(0f) +
              labelHeightPx +
              (GraphLabelPlacementUtils.TEMP_PREFERRED_ABOVE_GAP_DP + TOP_EXTRA_BREATHING_DP) * unitScalePx
      return (fromCanvasTop - graphTopPx.coerceAtLeast(0f)).coerceAtLeast(0f)
  }
  ```
- Android home-screen widgets (`hasHeaderOverlay = true`) pass `minLabelTopPx = headerBandBottomPx` into `TemperatureAxisScale.topHeadroomPx`.
- Android Fullscreen (`hasHeaderOverlay = false`, `headerBandBottomPx = 0f`) and Desktop (`minLabelTopPx = 0f`) remain unchanged, keeping full vertical stretch right up to `4 dp` from canvas top.
- `MAX_HEADROOM_FRACTION` (`0.22f`) continues to protect short 1-/2-row widgets from losing curve height.
- On Fold-4 `widget-392` (`398 px` tall, `graphHeight = 338 px`, `headerBandBottomPx = 26.7 px`): `topHeadroomPx = 42.4 px` (well under `22%` cap `74.4 px`), placing the `63.9°` peak at `56.1 px` (`65.6 dp`) and its label at `35–64 dp`, cleanly below the `1.5–30.9 dp` header.

### 5. Living Documentation
- Update `arch/ARCHITECTURE.md` to document `HourlyDayLabelPlacer`, `GraphLabelArea.headerBandBottomPx`, and `TemperatureAxisScale.topHeadroomPx`'s `minLabelTopPx` ceiling on overlay widgets.

## Verification Plan

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/HourlyDayLabelPlacerTest.kt` (`ShortDuration`):
  - Left/right endpoints, `isToday` marking, and locale formatting.
  - Respects `maxOf(graphTop, headerBandBottomPx)` top ceiling (clears header band).
  - Steps past top/middle obstacles and falls back strictly above `graphBottom` (never into footer icons).
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/GraphLabelAreaTest.kt` (`ShortDuration`):
  - `headerBandBottomPx` and `contextRect` math across scales.
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/TemperatureAxisScaleTest.kt` (`ShortDuration`):
  - `topHeadroomPx` with `minLabelTopPx > 0` places the peak label's top edge cleanly below `minLabelTopPx + TOP_EXTRA_BREATHING_DP`, while `minLabelTopPx = 0` preserves existing Desktop/Fullscreen stretch, and `MAX_HEADROOM_FRACTION` still caps short canvases.

### New Integration Tests
- `app/src/test/java/com/weatherwidget/widget/TemperatureHeaderBandLayoutRoboTest.kt` (`LongDuration`):
  - Inflates `R.layout.widget_weather`, binds scaled header items (including Fold-4 `1.35×`), lays out at widget dimensions, and verifies `TemperatureHeaderFit.headerBandBottomPx` covers the laid-out bottom of `weather_icon`, `current_temp`, and `settings_icon`.
- `app/src/test/java/com/weatherwidget/widget/TemperatureGraphLabelPlacementRobolectricTest.kt` (`LongDuration`):
  - Reproduces Fold-4 `widget-392` (`566×398 px`, `bitmapScale = 0.326`, `headerBandBottomPx = 26.7f`, `hasHeaderOverlay = true`, narrow `1p–5p` window with left-edge `63.9°` actual peak): verifies `ACTUAL_HIGH` label top `>= headerBandBottomPx`, right/left day labels stay within `[headerBandBottomPx, graphBottom]` (clearing both header and stacked footer icons), and gaps scale by `unitScalePx` rather than unscaled `density`.

### Existing Tests Updated
- Check and update any existing Robolectric/Desktop/instrumented tests if assertions depend on old `HEADER_ROW_CENTER_DP = 5f`, old day-label fallback coordinates, or unscaled gaps on downscaled bitmaps.
- Verify `CrossPlatformDuplicateNamesTest` passes cleanly.

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Capture dumped `widget-392.png` on Fold-4 (`RFCT70G352Y`) via `DUMP_WIDGETS` and verify visually that `63.9°` and `Tue` cleanly clear both the top header and bottom `1p` sun icon.
- Visually verify Desktop hourly temperature, precip, and cloud graphs still stretch cleanly and place day labels cleanly inside the plot.
