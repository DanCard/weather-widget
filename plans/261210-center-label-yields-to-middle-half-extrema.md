# Center temperature label yields to extrema in the middle half of the graph

## User Prompts

1. Desktop: Too many labels on actuals temperature line.  43.2 near 45.6 .  Makes it hard to notice the low for the night the 43.2 , which is much more important than the unimportant 45.6 .
2. looks good

## Evidence

Live desktop window captured on 2026-12-10 00:38 (`~/.config/weather-widget/config.json`: `viewMode=TEMPERATURE`, `dateOffset=-1`, `hourlyOffset=-17`, `zoomFactor=0.2555302`, `windowWidth=1282`, plot `widthPx=1248`, `heightPx=935`, span Tue 23:00 → Wed 17:00 = 18 h, `69.3 px/h`, `labelHeight=61 px`, rendered `"45.6°"` / `"43.2°"` width = `109 px`):

- Screenshot shows pink `43.2°` (`ACTUAL_LOW`, above the 7a trough with leader line) and pink `45.6°` (below the 8a rising curve) right beside each other, overlapping horizontally by ~34 px (`43.2°` centered at `548.9 px`, `45.6°` centered at `624.0 px`).
- Desktop console log (`~/.local/state/weather-widget/autostart-20261209-141357.log`, `00:38:00.014`):

```text
LabelAccepted: displayed="43.2" t=06:55 role=ACTUAL_LOW reason=EXTREMA provenance=OBSERVED val=43.22271 idx=78
LabelAccepted: displayed="42"   t=07:00 role=LOW        reason=EXTREMA provenance=SMOOTHED_FORECAST val=42.0 idx=79
LabelAccepted: displayed="45.6" t=08:00 role=CENTER     reason=GRAPH_CENTER provenance=OBSERVED val=45.603672 idx=90
EngineInput: heightPx=935 widthPx=1248 fetchDotX=null transitionX=1750.7 labelHeight=61.0 hardBounds=[]
PlaceAccept: role=CENTER idx=90 step=0 above=false leader=false
```

`45.6°` is not an extremum or turning point — it is `TemperatureRole.CENTER` (`reason=GRAPH_CENTER`), injected by `LabelCandidateCollector.addCenterLabel` solely because `08:00` is the temporal midpoint of `23:00..17:00`.

## Root Cause

In `shared/src/main/kotlin/com/weatherwidget/shared/graph/LabelCandidateCollector.kt` (`addCenterLabel`), two proximity gates decide whether the middle of the graph is already labeled and `CENTER` should be omitted:

1. **NOW dot (`NEAR_NOW_LABEL`)**: uses a width-proportional zone — `widthPx * NOW_NEAR_CENTER_WIDTH_FRACTION` (`0.25f`, i.e. the middle half `[25%..75%]` of the graph, introduced in `plans/261003-center-label-yields-to-now-dot-label.md` after raw `64 px` failed on desktop).
2. **Extrema (`NEAR_EXTREMUM`)**: still uses the unscaled raw pixel constant `LabelGeometryResolver.REDUNDANT_PAIR_PX` (`64f`, introduced on a 517 px phone widget in `plans/261001-center-label-yields-to-nearby-extremum.md`).

On the 1248 px desktop canvas (where a single temperature label is `109 px` wide), `64 px` is only **5.1%** of the graph width and **0.59× a single label's width**. The night's actual low `43.2°` (`75.1 px` / `6.0%` from midpoint) and forecast low `42°` (`69.3 px` / `5.6%` from midpoint) both miss `< 64f` by 5–11 px, so the unimportant `45.6°` midpoint label survives and gets placed first right beside `43.2°`.

Separately, `EXTREMUM_ROLES` excludes `TemperatureRole.LOCAL`, so on multi-day graphs where a middle day's peak/valley is classified as `LOCAL` (or where `addForecastMidpointLabel` already placed a midpoint), `CENTER` is not suppressed by it.

(Note: the left-edge `47.6°`/`45.9°` pair on Tue's 23:00–23:55 sliver has a 1.67 °F spread, which is intentionally kept by existing test `TemperatureExtremaIncompleteDayTest.edge day with a spread above the noise floor keeps both high and low`; leaving partial-day extrema untouched in this change.)

## Proposed Fix (`:shared` — consistent across Android and desktop)

1. **Unify `addCenterLabel`'s exclusion zone to the middle half of the graph (`CENTER_EXCLUSION_WIDTH_FRACTION = 0.25f`)** in `shared/src/main/kotlin/com/weatherwidget/shared/graph/LabelCandidateCollector.kt`:
   - Replace `REDUNDANT_PAIR_PX` in `addCenterLabel`'s `NEAR_EXTREMUM` check with `widthPx * CENTER_EXCLUSION_WIDTH_FRACTION` (the exact same `0.25f` width fraction already used for `NEAR_NOW_LABEL`, so any extremum or NOW dot inside `[25%..75%]` of the graph suppresses `CENTER`).
   - When `widthPx <= 0` (geometry-less unit tests), `pixelGapByTime` returns `Float.MAX_VALUE` and `widthPx * 0.25f <= 0f`, preserving existing behavior without false suppression.
   - Include `TemperatureRole.LOCAL` alongside the 8 extremum roles in `CENTER_SUPPRESSING_ROLES` so significant interior local peaks/valleys (e.g. middle day of a multi-day view) and forecast midpoints in the middle half also suppress `CENTER`.
   - Log `gapPx` and `thresholdPx` in `LabelSuppressed: role=CENTER ... reason=NEAR_EXTREMUM` for diagnostics.
2. **Keep Android and desktop identical**: `LabelCandidateCollector` is pure `:shared` code used by both `TemperatureGraphRenderer` (`:app`) and `TemperatureGraph.kt` (`:desktop`). No platform-specific changes needed.
3. **Update living docs**: add a concise note in `arch/ARCHITECTURE.md` documenting that `LabelCandidateCollector`'s center label yields to any extremum, local extremum, or NOW dot in the middle half (`±25%` of graph width), linking to this plan.

## Verification & Testing

### New Integration Tests

- `shared/src/test/kotlin/com/weatherwidget/shared/graph/TemperatureCenterLabelTest.kt`: end-to-end `TemperatureLabelEngine.computePlacements` test reproducing the 2026-12-09 desktop 1248 px / 18 h window (5-minute actuals + hourly forecast, `ACTUAL_LOW` 43.2° at 06:55, `LOW` 42° at 07:00, midpoint 45.6° at 08:00, `HIGH` 64° / `ACTUAL_HIGH` 62.6° at 14:00–14:15) verifying `43.2°`, `42°`, `62.6°`, and `64°` are placed and `45.6°` (`CENTER`) is absent.

### New Unit / UI Tests

- `shared/src/test/kotlin/com/weatherwidget/shared/graph/TemperatureCenterLabelTest.kt`:
  - Desktop `widthPx = 1248` with `ACTUAL_LOW` 65 min (`75 px`, `6%` of width) from midpoint suppresses `CENTER`.
  - Boundary checks around `±25%` of `widthPx`: extremum just inside `±25%` suppresses `CENTER`, extremum just outside `±25%` keeps `CENTER`.
  - Interior `LOCAL` peak/valley inside `±25%` suppresses `CENTER`.

### Existing Tests Updated

- `shared/src/test/kotlin/com/weatherwidget/shared/graph/TemperatureCenterLabelTest.kt`: move `actualRisingToNow`'s synthetic forecast peak from `18:00` (`22.2%` from the `14:00` center) to `20:00` (`33.3%` from center) so the NOW-suppression tests remain isolated from `NEAR_EXTREMUM`.
- `app/src/test/java/com/weatherwidget/widget/TemperatureGraphLabelPlacementRobolectricTest.kt`: in `wide widget keeps center label when temperature graph already has interior labels`, place the interior low/peak outside the middle half (previously `LOW` sat at `idx 4`, `9.1%` / `72.7 px` from the `idx 5` center and only passed because `72.7 > 64`) so it continues verifying `CENTER` survives when interior extrema lie outside the middle half.

### End-of-Task Gate & Runtime Verification

- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Capture a fresh screenshot of the running desktop Weather Widget window (same Wed 9 view) and check desktop console logs to verify `LabelSuppressed: role=CENTER ... reason=NEAR_EXTREMUM` fires, `45.6°` is gone, and `43.2°` stands clearly alone.
