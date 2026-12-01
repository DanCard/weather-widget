# Daily rain labels: size by amount of rain, not probability

Status: **implemented 2026-11-30** (not committed). Follow-up the same day: user "Reduce max size to 0.75" →
`AMOUNT_FONT_SCALE_MAX` 1.00 → 0.75 (today's radar 24.2 → 19.3 px on desktop); the table below is the
original 1.00 proposal.

## User requests (2026-11-30)

1. "Why is 'rain radar' on daily desktop view so big? Needs to be like 1/4 the size."
   A ¼ font scale (0.25) was tried, then undone: "Went from super huge to super tiny".
2. "What are the before and after font sizes? What is the calculation for font size for 'rain radar'?"
3. "Should not be based on precipitation probability, but on amount of rain."

## Evidence (desktop, 2026-11-30, window scale 3.0, 1 px/dp)

Font px = `DESKTOP_RAIN_LABEL_BASE_SP` (11.7) × scale (3.0) × the label's font scale.

| Label (Today) | Font scale | Desktop font |
|---|---|---|
| "rain radar" (stacked above the peak hour) | `radarFontScale(33)` = 1.00 (cap) | 35.1 px |
| "22%" | `rainLabelFontScale` = 0.80 × 0.90 = 0.72 | 25.3 px |
| "8am" | 0.72 × 0.75 | 18.9 px |

- Today's `radar_frames` have 24 wet 10-min frames: 19 blue, 3 green, 2 heavy. Weighted score
  `RadarRain.Summary.weightedScore()` = 19 + 6 + 8 = 33, which is past the cap of 16, so the label is
  drawn at full size. Most of the 19 blue frames were probably virga (KNUQ dry;
  `plans/261130-rain-now-radar-trace-drop.md`).
- The radar label's scale (0.50–1.00) is not tied to the label it stacks on, so the radar word is
  drawn bigger than the forecast numbers next to it.
- Measured amounts (".13in") are sized by **forecast probability**:
  `rainLabelFontScale(isPast, probability, daysFromToday) × DAY_AMOUNT_FONT_SCALE`
  (`DailyRainLabelLayout.layoutDay`). For a past day, `precipProbabilityScaleFactor(probability)`
  alone (0.3 at ≤1 % … 1.0), so a soaking day that was forecast at 10 % gets a small label.

## Root cause

Neither label size follows the amount of rain. The radar score counts frames: one heavy frame
(≈ 12 mm/h) weighs 4 blue frames (≈ 0.2 mm/h each), about 15× too little, and long faint echo
reaches the cap. Measured amounts follow the forecast %, not the measurement.

## Proposed change

### A. Radar: estimated amount from the frames (`:shared` `RadarRain`)

1. `RadarRain.Summary.estimatedMm()`: sum over wet frames of rate × `STEP_MINUTES`/60, with the rate
   from the colour level already stored. These are approximate Marshall–Palmer rates at each colour
   band's middle (NOAA serves colours, not dBZ; Claude proposal, tunable):
   - blue (`SPRINKLING`, ~5–20 dBZ) → **0.2 mm/h**
   - green (`RAINING`, ~20–35 dBZ) → **2 mm/h**
   - yellow/red (`HEAVY`, ≥ 35 dBZ) → **12 mm/h**

   Today: 19 × 0.2/6 + 3 × 2/6 + 2 × 12/6 ≈ 0.63 + 1.0 + 4.0 = **5.6 mm (0.22 in)**.
   Synthetic summaries without frames fall back to `wetMinutes` at the kind's rate.
2. `weightedScore()`, `FRAME_WEIGHT_*` and `radarFontScale(score)` are removed (replaced, not kept
   beside the new rule). `DailyColumn.dailyRainRadarScore`/`nightRainRadarScore` become
   `dailyRainRadarMm`/`nightRainRadarMm` (Float) through `DailyColumnBuilder`, Android
   (`DailyForecastGraphRenderer`, `DailyViewLogic`, `DailyForecastRainLabelRenderer`) and desktop
   (`DailyForecastGraph`).
3. The radar label still reads "rain radar" / "light echo" / "sprinkles". It does not print an
   amount: radar never gives an amount (`arch/ARCHITECTURE.md` radar section).

### B. One amount → font-scale curve for radar and measured amounts (`DailyRainLabels`)

`amountFontScale(mm)`: log curve from **0.45 at ≤ 0.25 mm (0.01 in)** to **1.00 at ≥ 25 mm (1 in)**
(Claude proposal, tunable):
`0.45 + 0.55 × clamp(log10(mm / 0.25) / 2, 0, 1)`.

| Amount | Scale | × `DAY_AMOUNT_FONT_SCALE` 0.85 | Desktop font (scale 3) |
|---|---|---|---|
| 0.25 mm (0.01 in) | 0.45 | 0.38 | 13.4 px |
| 0.63 mm (today's blue only) | 0.56 | 0.48 | 16.7 px |
| 2.5 mm (0.1 in) | 0.73 | 0.62 | 21.6 px |
| 5.6 mm (today, all frames) | 0.82 | 0.70 | 24.5 px |
| 25 mm (1 in) | 1.00 | 0.85 | 29.8 px |

- **Day radar label** (main slot or stacked above the chance/peak):
  `amountFontScale(radarMm) × DAY_AMOUNT_FONT_SCALE`. Today: 35.1 → ~24.5 px, about the "22%"
  beside it. A blue-only (virga) day: ~16.7 px, about the "8am" size.
- **Night radar label**: the same × `NIGHT_SCALE`; the stacked night word keeps
  `× NIGHT_RADAR_STACK_SCALE` and its width cap under the %.
- **Measured amounts** (day ".13in", night ".043in"): `amountFontScale(measuredMm)` replaces
  `rainLabelFontScale(…probability…)`, still × `DAY_AMOUNT_FONT_SCALE` (day) or `NIGHT_SCALE`
  (night). "trace" keeps `TRACE_FONT_SCALE`.
- **Forecast % and forecast amounts are unchanged**: they are forecasts, so probability and days
  ahead still set their size, as today.

The layout inputs get the amount (`DayInput.amountMm`, `NightInput.amountMm`) instead of reading
probability for those labels. The layout stays in `DailyRainLabelLayout` (`:shared`), so both
platforms change together.

## Not in scope

- Showing an estimated radar amount as text ("~0.2in radar").
- Finer colour → dBZ bins: only the three colour families are stored in `radar_frames`.
- Sizes of the forecast % labels and peak hours.

## Tests

- `RadarRainTest`: `estimatedMm()` for blue/green/heavy frames and today's mix (5.6 mm); fails on the
  old code (no such function).
- `DailyRainLabelsTest`: `amountFontScale` endpoints, the 2.5 mm midpoint, monotonic, clamped.
- `DailyRainLabelLayoutTest`: a measured ".13in" label and a radar label are the same size at 0 % and
  100 % forecast probability, and grow with amount; a 5.6 mm radar label is no larger than a 1 in
  measured one.
- **Integration (shared):** `DailyColumnRadarTest`: stored `radar_frames` (19 blue, 3 green, 2 heavy)
  → `DailyColumnBuilder` → `DailyRainLabelLayout` gives scale 0.70 for the stacked radar word.
- **Integration (Android):** `RadarRainGraphRoboTest`: the same frames through the Android renderer.
- **Desktop render:** `DesktopNightRadarStackRenderTest` still places the night word under its %.

## Verification

1. `./scripts/unit-tests.sh` (per-module summary).
2. Desktop screenshot of the daily view: Today's "rain radar" about the size of "22%", past
   measured amounts sized by amount (Sun ".13in").
3. `installDebug` on all devices; Fold widget screenshot (it shows the same oversized label today).
4. Living docs: `arch/ARCHITECTURE.md` radar label paragraph (replace the 0.50–1.00 score text) and
   the daily rain label sizing text.
5. End-of-task gate: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
