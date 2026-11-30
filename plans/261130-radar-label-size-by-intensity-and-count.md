# Rain radar label size driven by echo intensity and detection count

## Problem

All four daily-graph rain radar label paths currently multiply by `DailyRainLabels.rainLabelFontScale(isPast, probability, daysFromToday)` (the forecast `%` rain chance scale, `0.3` at ≤1% up to `1.0` above 64%, plus distance shrink for today):

- **Day main radar label** (`DailyRainLabelLayout.layoutDay`): `rainLabelFontScale(...) * RADAR_FONT_SCALE (0.525)`. When forecast `%` is 0 or null, this collapses to `0.3 × 0.525 = 0.1575` (~2.8 dp on Android, ~1.8 sp on desktop).
- **Day stacked radar label** (`DailyRainLabelLayout.layoutDay`): `rainLabelFontScale(...) * RADAR_FONT_SCALE (0.525)`.
- **Night main radar label** (`DailyRainLabelLayout.layoutNight`): `rainLabelFontScale(...) * NIGHT_SCALE (0.72) * RADAR_FONT_SCALE (0.525)`.
- **Night stacked radar word** (`DailyRainLabelLayout.nightRadarWordBelow`): `chance.fontScale * NIGHT_RADAR_STACK_SCALE (0.6)`, shrunk further if wider than the `%`.

Radar text size should not depend on the forecast `%` rain chance; it should depend on what radar actually observed (echo intensity and number of wet detections in the window).

## Design

### 1. Weighted intensity + count score (`:shared` `RadarRain.Summary`)
Add `RadarRain.Summary.weightedScore(): Int`:
- Each stored 10-minute wet frame in `frames` contributes a weight by its `RainNow.Level`:
  - `SPRINKLING` (blue — light echo or corroborated sprinkles): **1**
  - `RAINING` (green): **2**
  - `HEAVY` (red/yellow): **4**
- If `frames` is empty (synthetic `Summary` carrying only `kind` and `wetMinutes`), fall back to `(wetMinutes / STEP_MINUTES).coerceAtLeast(1) * kindWeight` (`LIGHT_ECHO`/`SPRINKLING` = 1, `RAIN` = 2).

### 2. Radar font scale curve (`:shared` `DailyRainLabels`)
Replace `RADAR_FONT_SCALE` with a log-curve helper `DailyRainLabels.radarFontScale(score: Int): Float` spanning **`0.50` to `1.00`** of the day base size, independent of `probability` and `daysFromToday`:
- `RADAR_FONT_SCALE_MIN = 0.50f` (`score = 1`)
- `RADAR_FONT_SCALE_MAX = 1.00f` (`score >= 16`)
- `RADAR_SCORE_MAX = 16f`
- Formula: `0.50f + 0.50f * (log2(score.coerceAtLeast(1).toFloat()) / log2(16f)).coerceIn(0f, 1f)`

| Example window | Score | `fontScale` | Android (base 18 dp) | Desktop (base 11.7 sp) |
| --- | ---: | ---: | ---: | ---: |
| 1 blue frame (10 min light echo) | `1` | `0.500` | `9.0 dp` | `5.9 sp` |
| 1 green or 2 blue frames | `2` | `0.625` | `11.3 dp` | `7.3 sp` |
| 2 green or 1 heavy frame | `4` | `0.750` | `13.5 dp` | `8.8 sp` |
| 4 green (40 min) or 2 heavy frames | `8` | `0.875` | `15.8 dp` | `10.2 sp` |
| 8+ green (80+ min) or 4+ heavy frames | `16+` | `1.000` | `18.0 dp` | `11.7 sp` |

Remove radar's `isDailyLabel` branch from `dayLabelKindFontScale` and `traceFontScale` (radar sizing is owned directly by `DailyRainLabelLayout` via `radarFontScale`).

### 3. Plumbing through `DailyColumn` and both platform hosts
- `DailyColumn`: add `dailyRainRadarScore: Int = 0` and `nightRainRadarScore: Int = 0` populated in `DailyColumnBuilder` from `radar?.day?.weightedScore()` and `radar?.night?.weightedScore()` whenever radar is shown (main slot or stacked).
- `DailyRainLabelLayout.DayInput` / `NightInput`: add `radarScore: Int = 1`.
  - **Day main radar label** (`input.radar == true`): `fontScale = DailyRainLabels.radarFontScale(input.radarScore)`.
  - **Day stacked radar label** (`input.radarText != null`): `radarScale = DailyRainLabels.radarFontScale(input.radarScore)`.
  - **Night main radar label** (`input.radar == true`): `baseScale = DailyRainLabels.radarFontScale(input.radarScore) * DailyRainLabels.NIGHT_SCALE`.
  - **Night stacked radar word** (`input.radarText != null`): `scale = DailyRainLabels.radarFontScale(input.radarScore) * DailyRainLabels.NIGHT_SCALE * DailyRainLabels.NIGHT_RADAR_STACK_SCALE`, still capped to fit within `chance.width` so it never overflows the `%` above it.
- Android (`DailyForecastGraphRenderer.RainLabelData`, `DailyViewLogic`, `DailyForecastRainLabelRenderer`): pass `dailyRainRadarScore` and `nightRainRadarScore` into `DayInput` / `NightInput`.
- Desktop (`DailyForecastGraph`): pass `day.dailyRainRadarScore` and `day.nightRainRadarScore` into `DayInput` / `NightInput`.

### 4. Documentation & tests
- Update `arch/ARCHITECTURE.md` (radar rain section) to document `DailyRainLabels.radarFontScale` (0.50–1.00 by weighted intensity + count) instead of the removed `RADAR_FONT_SCALE`.
- Add/update tests:
  - `:shared` `DailyRainLabelsTest`: verify `radarFontScale` monotonicity, endpoints (`1 -> 0.50`, `16+ -> 1.00`), and `RadarRain.Summary.weightedScore()`.
  - `:shared` `DailyRainLabelLayoutTest` & `DailyColumnRadarTest`: verify day main, day stacked, night main, and night stacked radar label sizes are invariant to `probability` and `daysFromToday`, and grow with `radarScore` (including `DailyColumnBuilder` → `DailyRainLabelLayout` integration).
  - `:app` `RadarRainGraphRoboTest` / `:desktop` `DesktopNightRadarStackRenderTest`: verify end-to-end Android and desktop wiring and inspect rendered output.
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh` and verify on device/emulator and desktop.
