# Opacity-weighted max cloud cover and near-ceiling ceilometer blind-spot filter

Date: 2026-12-28.

## User Prompts

1. `Desktop: nws api: clould cover has been 100% for past couple of hours, yet actual cloud cover % says something different.  Thoughts?`
2. `Implement suggested changes`

## Evidence & Root Cause

Measured on 2026-12-28 (`06:53–09:15 PST`, Mountain View) from `~/.local/share/weather-widget/weather.db`:

- **Real sky:** 100% overcast confirmed by Open-Meteo (`100%` Overcast, `M=100%, H=100%`) and **KSJC** (`15.9 km`, manned METAR: `06:53 FEW048 BKN100`, `07:53 FEW028 SCT050 OVC110`, `08:53 FEW028 BKN060 OVC110`).
- **KNUQ** (`3.8 km`, `AUTO`): reported `CLR` (`L=0, M=null`) from `07:15–08:15`, `FEW` at `08:35`, and `BKN060`/`BKN065` (`L=75, M=null`) at `08:55–09:15`. KPAO had not reported since `2026-12-27 14:47`.
- **What `MetarCloudBlender` drew:** `26%` (`06:53–07:15`), `35%` (`07:35–08:15`), `48%` (`08:35`), and `83%` (`08:53–09:15`).

Two compounding causes:

1. **`VisibleCloudCover` used a 50/25/25 weighted average (`4a251ac24`):**
   - With `High = null`, weights normalized to `67% Low / 33% Mid`. A solid 100% mid-level overcast (`OVC110`) could never reach `100%` unless low cloud was also `100%`: `L=75, M=100` computed to `83%`, and `L=2, M=100` collapsed to `35%`.
   - Across 30 days of Open-Meteo observations (1,382 rows), the 50/25/25 average also crushed 297 low-stratus hours (`L≥80, M≤20, H≤20`) to a mean of `49.5%` and 106 mid-overcast hours (`M≥80, L≤50`) to `44.7%`.
2. **`CeilometerBlindSpot` missed near-ceiling `OVC110`/`BKN100` decks:**
   - `ASOS_CEILING_M = 3,658 m` (12,000 ft) left KNUQ's `AUTO CLR` unfiltered against KSJC's `OVC110` (`3,350 m`) and `BKN100` (`3,050 m`), letting KNUQ's `~95%` `1/d²` IDW weight pull the blended low band down to `1–2%`. Across 30 days of DB rows, 75 KNUQ `AUTO CLR` reports coincided with a sibling's mid-band `BKN`/`OVC` (`≥ 75%`) at `3,000–3,658 m`.

## Changes

1. **`VisibleCloudCover` (`:shared`):**
   - Switch `VisibleCloudCover.of(total, low, mid, high)` from weighted average to **opacity-weighted maximum**:
     `max(low * 1.0, mid * 1.0, high * 0.40)` across present bands (clamped `0..100`), falling back to `total` when no band is present, and `null` when all inputs are null.
   - Solid low or mid overcast (`L=100` or `M=100` / `OVC110`) reads `100%`, METAR cumulative `L=19, M=75` reads `75%`, and pure thin high cirrus (`L=0, M=0, H=100`) still dampens to `40%`.
2. **`CeilometerBlindSpot` (`:shared`):**
   - Keep `ASOS_CEILING_M = 3,658 m` for any cover strictly above ceiling (and `MetarCloudBlender` sticky-deck persistence).
   - Also drop `AUTO CLR` when a sibling reports a mid/high-band `BKN`/`OVC` deck (`cover ≥ 75%`) at or above `NEAR_CEILING_MID_BASE_M = 3,000 m` (~10,000 ft, matching `MetarSkyCover.LOW_LAYER_CEILING_M`), checking the mid/high band's own cover so a low `BKN020` + mid `FEW100` does not falsely trigger.
3. **Living docs & comments:**
   - Update `MetarCloudBlender.kt` comments and `arch/ARCHITECTURE.md` to document the opacity-weighted max and near-ceiling blind-spot rule.

## Verification

### New Integration Tests
- `CeilometerBlindSpotBlendIntegrationTest`: add end-to-end 2026-12-28 Mountain View scenario (`KNUQ AUTO CLR` at 3.8 km + `KSJC FEW028 SCT050 OVC110` at 15.9 km → `ceilometerBlind=1`, blended `L=44, M=100`, curve = `100%`, and `BKN060 OVC110` → curve = `100%`).

### New Unit / UI Tests
- `VisibleCloudCoverTest`: test opacity-weighted max across low-only overcast (`100%`), mid-only overcast (`100%`), low `BKN` + mid `OVC` (`100%`), pure high cirrus (`40%`), single high band (`40%`), and mixed bands.
- `CeilometerBlindSpotTest`: test near-ceiling `BKN100`/`OVC110` (`≥ 3,000 m`, `≥ 75%`) filtering `AUTO CLR`, while `SCT110` (`44%`) and `BKN020 FEW100` (low `BKN` + mid `FEW`) do not trigger below `3,658 m`.

### Existing Tests Updated
- `VisibleCloudCoverTest`, `CeilometerBlindSpotTest`, `CeilometerBlindSpotBlendIntegrationTest`, `AboveCeilingDeckPersistenceTest`, `ObservedCloudBandsReadTest`, `MetarCloudBlenderTest`, `CloudSeriesBuilderTest`, `ObservedCloudBandPipelineIntegrationTest`, `DailyHourlySummariesTest`, `DailyNoonCloudCoverTest`, `CloudCoverViewHandlerTest`, `OpenMeteoTotalCloudViewParityIntegrationTest`.

### End-of-Task Gate
- `./scripts/unit-tests.sh`
- `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`
