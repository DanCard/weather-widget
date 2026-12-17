# Gaussian time decay for temperature blending

## User Prompts

1. `How does temperature blending work with respect to time decay.  Currently on desktop some readings are close to two hours old.  I would think time based weight decay would produce a stronger decay.`
2. `Any thoughts or recommendations?  Seems strange to me that a station that hasn't reported in two hours still hold 54% of the weight.`
3. `implement`

## Evidence

- Verified live desktop database (`~/.local/share/weather-widget/weather.db`) and config (`~/.config/weather-widget/config.json`) at `2026-12-16 16:10` (Mountain View, NWS, default `personalStationDiscount = 95%` → `personalStationWeight = 0.05`):
  - `AW020` (P, 2.21 km): `59.0°` @ `15:40` (age 0m at `targetTs = 15:40`, 30m at `now`)
  - `KNUQ` (O, 3.80 km): `57.2°` @ `13:55` (age 105m at `15:40`, 135m at `now`)
  - `KPAO` (O, 6.08 km): `57.2°` @ `13:47` (age 113m at `15:40`, 143m at `now`)
  - `LOAC1` (F, 8.31 km): `62.0°` @ `15:10` (age 30m at `15:40`, 60m at `now`)
  - `KSJC` (O, 15.89 km): `60.8°` @ `15:15` (age 25m at `15:40`, 55m at `now`)
- Under the existing linear 3-hour decay (`1 - age / 180m`):
  - `KNUQ` at 105 min still retains `0.417` decay → **54.3%** weight share at `15:40`.
  - `KPAO` at 113 min retains `0.372` decay → **18.9%** weight share at `15:40`.
  - Combined, two ~2-hour-stale stations held **73.2%** of the blend, and `ActualsAggregator.resolveCurrentObservation` anchored `observedAt` back to `KNUQ`'s `13:55` reading (`135m` old).
- Root cause: linear decay over 180 min is far too shallow to overcome inverse-square distance (`1/d²`, 17.5× for `KNUQ` vs `KSJC`) or the 95% personal-station discount (20× for `KNUQ` vs `AW020`) even after 2 hours without a report.

## Design

### 1. Shared Gaussian time-decay helper (`:shared`)

- Add a single shared `ObservationOrigin.timeDecayFactor(ageMs: Long): Double` alongside `ObservationOrigin.BLEND_MAX_AGE_MS` (`3h = 180 min`) and `ObservationOrigin.TIME_DECAY_SIGMA_MS` (`45 min`):
  - `ageMs <= 0L` → `1.0`
  - `ageMs >= BLEND_MAX_AGE_MS` → `0.0` (hard staleness cutoff unchanged, keeping the `"Stale"` badge, `ObservationFallbackPolicy`, and 3h carry gap aligned)
  - Otherwise: `exp(-0.5 * (ageMs / TIME_DECAY_SIGMA_MS)^2)`
- Properties:
  - Flat near 0 (`15m → 95%`, `30m → 80%`), so routine METAR reporting intervals (~15–30 min) do not hand weight to backyard PWS or distant airports.
  - Steep past 1 hour (`60m → 41%`, `90m → 13.5%`, `105m → 6.6%`, `120m → 2.8%`), so stalled stations cleanly yield to fresh nearby/regional stations (~65m against a fresh nearby airport like `KPAO`; ~85–90m against a 95%-discounted local PWS; ~105–120m against a 16 km airport when PWS are excluded).
  - Keeps `age = targetTs - anchorTs` inside `ActualTemperatureSeriesBuilder.blendObservationSeries`, preserving determinism and `BlendSeriesCache` hit rate across minute ticks.
- Wire **both** shared blend estimators to call `ObservationOrigin.timeDecayFactor(ageMs)` instead of duplicating private copies:
  - `ActualTemperatureSeriesBuilder.computeWeightedBlend`
  - `SpatialInterpolator.interpolateIDW`

### 2. Living documentation (`arch/`)

- Update `arch/ARCHITECTURE.md` (where `ActualsAggregator` / temperature blending decay is described) and `ObservationOrigin.kt` KDoc to document the Gaussian `σ = 45 min` decay with 3-hour `BLEND_MAX_AGE_MS` cutoff.

## Verification

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/observations/ObservationOriginTimeDecayTest.kt`:
  - Pin boundary values (`<= 0` → `1.0`, `>= BLEND_MAX_AGE_MS` → `0.0`), monotonicity, and key checkpoints (`15m`, `30m`, `45m`, `60m`, `90m`, `120m`).
- `shared/src/test/kotlin/com/weatherwidget/shared/actuals/ActualTemperatureSeriesBuilderTest.kt` (or `BlendBreakdownCaptureTest.kt`):
  - Pin normal cadence (`KNUQ` 15m still dominates over fresh PWS/far airport) vs 2-hour stall (`KNUQ` 105m / `KPAO` 113m lose dominance and drop well below 30% weight, matching the 2026-12-16 desktop scene) and official-only 2-hour stall (`KSJC` overtakes `KNUQ`).

### New Integration Tests
- Verify cross-component behavior through `CurrentTempRun` + `ActualsAggregator.resolveCurrentObservation` (real series builder + dominant-station anchoring): when `KNUQ` stalls past ~2h while fresh stations report, the blend and dominant-station anchor both transition away from the stale 13:55 reading, and `NwsBlend.current` (`SpatialInterpolator`) uses the same Gaussian decay.

### Existing Tests Updated
- Update any existing blend-value assertions whose pinned numbers assumed the old linear 3h decay (`BlendBreakdownCaptureTest`, `BlendWindowIndependenceTest`, `ActualsAggregatorDominantAnchorTest`, `SpatialInterpolatorTest`, etc.) and verify all JVM + instrumented tests pass.

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Query live desktop `current_status` / `app_logs` and verify the live desktop process runs cleanly with the new decay.
