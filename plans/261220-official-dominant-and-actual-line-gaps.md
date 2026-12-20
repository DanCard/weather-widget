# Prevent discounted PWS solo dips and fake actual-line segments across observation gaps

## User Prompts

1. emulator actual temp graph looks wrong.
2. commit and fix bug

## Evidence (`emulator-5554` screenshot + DB + code)

On `2026-12-20 03:56` on `Generic_Foldable_API36` (`emulator-5554`, booted after 17 h off with NWS observations from `02:25..03:35`):

1. **Sharp `42.01°F` V-dip at `02:25 AM`:**
   `HOURLY_DAY_EXTREMA` logged `perDay=[2026-12-20 hi=44.35@02:53 lo=42.01@02:25 n=9]`. At `02:25`, `AW020` (`PERSONAL`, 95%-discounted) had 5 rows on `2026-12-20` vs `KNUQ` (`OFFICIAL`, 20-min cadence) with 4 rows. `ActualTemperatureSeriesBuilder.dominantStationByDay` ranked purely by raw row count, so `AW020` beat `KNUQ` as `dominantByDay` and bypassed `loneStationSkipped`, standing alone at 100% weight (`42.01°F`) right before `KNUQ` entered at `02:35` (`44.4°F`).
2. **Fabricated solid pink actual curve over missing-observation hours (`7p–2:25a`):**
   `emulator-5554` had zero observations between `2026-12-19 20:47` and `2026-12-20 02:25`, so `hours[0..7]` had `isActual = false, actualTemperature = null`. Android's `TemperatureGraphSeriesResolver.resolvePoints` substituted `it.temperature + effectiveDelta` (`-3.4°`) into `originalPoints`, and `buildAnchoredActualPoints` included every `originalPoints` entry before `transitionX` without filtering to `isActual && actualTemperature != null` — drawing a solid pink "actual" curve across 7 hours with no observations. Neither Android nor desktop broke the pink line across > 3 h interior gaps either.

## Proposed Fix

1. **Prefer official stations in `dominantStationByDay` (`:shared` `ActualTemperatureSeriesBuilder.kt`):**
   When `personalStationWeight < 1.0`, rank non-discounted (`!stationType.isDiscounted`) stations ahead of discounted personal/RAWS stations in `dominantStationByDay` before breaking ties by `(rowCount, -minDistanceKm, stationId)`. Personal-only sites and `personalStationWeight == 1.0` keep existing behavior unchanged.
2. **Share actual-line gap segmentation in `:shared` (`ActualTemperatureLineSegments.kt`) and stop fabricating missing actuals on Android:**
   - Add `ActualTemperatureLineSegments.split(points, timeMsOf, maxBridgeMs = 3h)` matching `ActualTemperatureSeriesBuilder`'s 3 h carry/interpolation/extrapolation horizon.
   - Update Android `TemperatureGraphSeriesResolver` to build actual curve points strictly from `hours[i].isActual && hours[i].actualTemperature != null` (plus the anchored fetch-dot terminal when present), split via `ActualTemperatureLineSegments.split`, and build multi-contour `actualPath` via `AndroidCurvePathBuilder.buildSegmentedSmoothCurvePath`. Guard `TemperatureGraphAnnotationRenderer` curve sampling against `x < actualVisiblePoints.first().first`.
   - Update desktop `TemperatureGraph.kt` to draw each segment from `ActualTemperatureLineSegments.split(actualLinePoints, { it.timeMs })`.

## Verification Plan

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/actuals/ActualsLoneStationGuardTest.kt`: add tests verifying a discounted PWS with more rows than an official station (`AW020` 5 rows vs `KNUQ` 4 rows) cannot stand alone when `personalStationWeight < 1.0`, while a personal-only site or `personalStationWeight == 1.0` still allows the dominant PWS to stand alone.
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/ActualTemperatureLineSegmentsTest.kt`: tests splitting across > 3 h gaps while keeping contiguous ≤ 3 h runs joined.
- `app/src/test/java/com/weatherwidget/widget/TemperatureGraphRendererActualsTest.kt`: add tests verifying leading missing-actual hours (`isActual=false, actualTemperature=null`) are excluded from `actualVisiblePoints` (not fabricated from `forecast + effectiveDelta`), and interior > 3 h gaps split into separate path contours.

### Existing Tests Updated
- Existing `TemperatureGraphRendererActualsTest`, `TemperatureGraphRendererContinuityTest`, `ActualsLoneStationGuardTest`, and `ActualsRowOrderDeterminismTest` remain green.

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh` and re-capture `emulator-5554` screenshot to verify the actual temp graph looks clean.
