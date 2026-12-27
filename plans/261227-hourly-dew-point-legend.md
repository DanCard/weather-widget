# Plan: Tall / Fullscreen Hourly Temperature Graph Dew-Point Legend

## User Prompts
1. Should we have a legend or something in the hour temp graph that says what the dew point line is?  Tiny text is o.k.
2. Why does hover say: 1p Dew 55, what does 1p mean?
3. Oh , ok, I don't think it cost much to say 1pm.  Probably should come after Dew 55°
4. For dew point legend maybe only show it when the widget is full screen / tall?
5. Fold - 7 is missing dew point line, yes implement plan

## Motivation & Evidence
- **Fold 7 missing dew-point line bug (verified via Fold 7 `RFCY61FPNZA` screenshot + logcat):**
  - Fold 7's home-screen widget 392 rendered the dew-point curve cleanly (`TemperatureStateResolver.kt` passed `dewPointSeries`), while `FullscreenWidgetActivity.kt` (which was open on Fold 7) called `TemperatureGraphRenderer.renderGraph(...)` without building or passing `dewPointSeries`, silently defaulting to `DewPointSeries.Series.EMPTY`.
  - Fix: build `dewPointSeries` alongside `tempFogSpans` from a single `HourlyFogBandRenderer.loadObservations` call in `FullscreenWidgetActivity.kt` and pass `dewPointSeries = tempDewPointSeries` to `TemperatureGraphRenderer.renderGraph(...)`.
- The Hourly Temperature graph now draws an always-on muted-teal (`#4DD0E1`) dew-point curve (solid for past observations, dashed for future forecast) clipped to the temperature Y-axis.
- On desktop, hovering the curve shows a pill (`Dew 55° · 1pm`), but nothing identifies the teal line at rest; on Android (including `FullscreenWidgetActivity` and tall 3+/4-row home-screen widgets), there is no hover at all, so the teal line is unexplained unless the user already knows what it represents.
- Compact 1–2 row home-screen widgets (~40–130 dp plot height) have tight vertical space where another annotation would crowd temperature/NOW/station labels, whereas tall widgets (3+ rows, ≥ 180 dp plot height), `FullscreenWidgetActivity`, and normal/tall desktop windows have plenty of open space.

## Proposed Design (Shared `:shared` Logic, Thin Platform Shells)

### 1. Shared Legend Visibility, Geometry & Placement (`:shared`)
Add a small shared helper `DewPointLegend` in `shared/src/main/kotlin/com/weatherwidget/shared/graph/DewPointLegend.kt`:
- **Shared visual & gating constants:**
  - `MIN_PLOT_HEIGHT_DP = 180f` — gates the legend to tall / fullscreen graphs (excludes compact 1–2 row widgets and shrunken desktop windows; includes 3+/4-row widgets, `FullscreenWidgetActivity`, and standard/tall desktop windows).
  - `FONT_SIZE_SP = 9f` (tiny, quiet annotation matching `DominantStationLabel`'s small tier).
  - `SWATCH_WIDTH_DP = 10f`, `SWATCH_GAP_DP = 4f`, `SWATCH_STROKE_DP = 1.5f` — short horizontal muted-teal line segment immediately left of the text (`— Dew point`).
  - `TEXT_ALPHA = 0.80f`, color `DewPointSeries.LINE_ARGB` (`#4DD0E1`).
- **Visible-curve gate (`hasVisibleCurve`):**
  - Checks whether at least one point (or interpolated visible crossing) of `dewPointSeries` inside `[windowStartMs, windowEndMs]` falls inside `[minTemp, maxTemp]`.
  - When the dew-point curve is completely clipped below the temperature Y-axis on dry days (or `series.isEmpty`), returns `false` so no phantom legend is ever drawn for an invisible line.
- **Collision-free placement (`place`):**
  - Uses the existing `GraphEmptySpaceFinder` with `X_FRACTIONS = listOf(0.92f, 0.78f, 0.08f, 0.22f, 0.65f, 0.35f, 0.50f)` (right-hugging first — opposite `DominantStationLabel`'s left-hugging preference, so the pink `knuq …` station label stays top-left and the teal `— Dew point` key naturally lands in open space on the right or wherever clear room exists).
  - Placed **last** (lowest priority — after temperature values, day labels, forecast delta, dominant station, ghost line label, and actuals-source label).
  - Reserves the combined `[swatch + gap + text]` bounding box against every existing obstacle, `NOW` line veto, nav-arrow veto, header band (`contextLabelArea`), AND all visible curves (forecast, actual, ghost, **and** dew-point curve itself).
  - If no clean empty band exists, omits the legend cleanly without displacing any other label.
- **Label text:**
  - Localized `"Dew point"` (`R.string.dew_point_legend` on Android across all 20 locales; `"Dew point"` on desktop) with the matching cyan swatch (`— Dew point`). Keeps the legend short, stable in width, and clearly distinct from time-specific live temperature readings (and works identically whether viewing `NOW` or panned to another day).

### 2. Android Thin Shell (`:app`)
- Add `dew_point_legend` string resource to `app/src/main/res/values/strings.xml` and all 19 translated `values-*/strings.xml` files.
- Add `TemperatureGraphAnnotationRenderer.placeDewPointLegend(...)` invoked right after `placeActualsSourceLabel(...)` in `TemperatureGraphRenderer.kt` (passing `dewPointSeries`, `plotHeightDp`, `minTemp`, `maxTemp`, and `windowStartMs`/`windowEndMs`).
- Draw the short cyan line swatch + tiny cyan text (`— Dew point`) at the placed `DewPointLegend.Placement` coordinates; add optional debug callback `onDewPointLegendPlaced` for Robolectric/test inspection.

### 3. Desktop Thin Shell (`:desktop`)
- Call `DewPointLegend.place(...)` in `TemperatureGraph.kt` right after `actualsSourcePlaced`, passing the canvas plot height in dp, existing obstacles + `NOW` veto + visible curves (including dew-point Y sampler), and `dewPointSeries`.
- Draw the matching horizontal cyan swatch (`drawLine`) + `drawText("Dew point")` at the placed coordinates.

### 4. Living Docs
- Update the "Hourly dew-point curve & saturation/frost halo" bullet in `arch/ARCHITECTURE.md` to document the tall/fullscreen (`≥ 180 dp` plot height) `— Dew point` legend and its visible-curve / lowest-priority empty-space placement rules.

## Verification & Testing Plan

### New Unit / UI Tests
1. **`DewPointLegendTest` (`:shared`, ShortDuration):**
   - `hasVisibleCurve` returns `false` for empty series and dry days where all dew points are below `minTemp`, and `true` when observed or forecast dew points enter `[minTemp, maxTemp]` within the window.
   - `place` returns `null` when `plotHeightDp < MIN_PLOT_HEIGHT_DP` (compact 1–2 row widgets).
   - `place` returns a valid non-overlapping `Placement` on tall/fullscreen plots (`≥ 180 dp`), avoids obstacles, `NOW` line veto, nav arrows, header band, and visible curves (including the dew-point curve itself), and returns `null` when the plot is saturated with obstacles.
2. **`DewPointLegendRendererRoboTest` (or additions in `DewPointCurveRendererRoboTest`, `:app` Robolectric):**
   - Verifies `TemperatureGraphRenderer` omits the legend on a compact 2-row widget height (`plotHeightDp < 180`) and places & draws it cleanly on a tall / fullscreen canvas when the dew-point curve is in range (and omits it on dry days).
3. **`DesktopDewPointGraphRenderTest` (`:desktop` Compose):**
   - Verifies the desktop graph renders cleanly with the legend on a tall window (visible dew-point curve) and omits it on a short window or dry day without overlapping labels.

### New Integration Tests
- End-to-end render pipeline test through `TemperatureGraphRenderer` (Android) and `TemperatureGraph` (desktop) exercising real `DewPointSeries.build(...)` + `DewPointLegend.place(...)` together with `DominantStationLabel` and `ForecastDeltaLabel` so obstacle interaction between all annotations is verified against real curve geometry.

### Existing Tests Updated
- Localization completeness test (`Localization` bucket) automatically verifies `dew_point_legend` across all 20 Android locales.

### Runtime Verification
- Run full cross-platform gate + deploy: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Capture screenshots of both desktop (normal tall window + compact height if tested) and Android (compact home-screen widget vs `FullscreenWidgetActivity` / tall widget) to confirm the legend appears only on tall/fullscreen graphs, never overlaps curves or labels, and looks crisp.
