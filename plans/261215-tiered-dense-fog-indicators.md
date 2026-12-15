# Plan: tiered dense fog indicators (200 m, 100 m, and 30 m pea-soup)

## User Prompts

1. > what fog level is currently?
2. > do any of the metrics suggest there is ever a denser fog level? I've seen more intense fog.
3. > I'd like to tone done the fog indicator for this level of fog and reserve this fog indicator for more intense fog
4. > *(Design choice A1)* (Recommended) Visibility curve + VV sky obscuration on M1/4SM: today's M1/4SM OVC002 stays at 1/8 SM (toned down), while M1/4SM + VV001 steps up (~1/16 SM) and M1/4SM + VV000 hits full 90% (~1/32 SM); staffed towers (1/16SM, 0SM) and models (<=50 m) hit 90% directly via visibility
5. > *(Design choice A2)* Can we have a plan for different fog indicators for 200 m fog, 100 m fog, and 30 m pea-soup fog ?
6. > Reserve the current dense fog visual for pea-soup fog.  The rest of fog indicator levels should show less of a visual for fog.
7. > approve
8. > desktop: The fog level display for today went from dense to nothing, is that expected?
9. > yes

## Evidence

Live Mountain View desktop database (`~/.local/share/weather-widget/weather.db`, 2026-12-15 ~08:08 PST):

1. **Today's observed METARs:**
   - **KNUQ (3.8 km, nearest):** `06:35` `1/2SM BR OVC003` → `07:35` `1/4SM FG OVC003` → `07:55` `M1/4SM FG OVC002 09/09`
   - **KPAO (6.1 km, tower):** `06:47` `1/2SM VV001` → `07:30` `1/8SM OVC001` → `07:47` `1/4SM OVC001`
   - **KSJC (15.9 km, tower):** `07:53` `1/4SM R30L/1800V3000FT FG OVC001` (RVR 550–900 m)
2. **Today's forecast visibilities (`forecasts` / `hourly_forecasts`):**
   - **Open-Meteo:** `0.124 mi` (200 m) at 07 & 09:00, dropping to `0.062 mi` (100 m) at 10–12:00
   - **Tomorrow.io:** `0.10 mi` (161 m) at 07 & 09–12:00
   - **OWM:** `0.13 mi` (210 m) at 09–11:00
   - **NWS:** `6.0 mi` (`Areas Of Fog`)
3. **Historical minimums already seen in this DB / codebase:**
   - Staffed METAR: KPAO `1/16SM VV001` (100 m, 2026-11-11)
   - Automated METAR: KNUQ `M1/4SM ... VV000` (0 ft obscured sky, 2026-11-16 — filtered as a spike because isolated, confirming KNUQ's ceilometer emits `VV000`/`VV001`)
   - Forecast models in DB: Open-Meteo `0.0 mi` (0 m), Tomorrow.io `0.0 mi` (0 m), OWM `0.02 mi` (32 m)
4. **Why today maxed out the fog indicator at 90% on every source:**
   - `FogOpacity` clamps at `DENSE_MI = 0.125f` (⅛ SM ≈ 200 m → `MAX_ALPHA = 0.90f`), so 200 m, 100 m, and 30 m fog all render identically at 90% opacity.
   - KNUQ is an automated (`AUTO`) ASOS station whose visibility sensor floors at `M1/4SM` (`< 0.25 mi`), decoded by `MetarDecoder` as `0.125 mi` (200 m). Without inspecting `VV` sky obscuration, KNUQ can never distinguish 200 m `OVC002` fog from 100 m `VV001` or 30 m `VV000` ground pea-soup fog.

## Design

All logic lives in `:shared` (`MetarDecoder`, `ObservedMorningFog`, `MorningFog`, `FogPatch`). Both Android (`DailyBarRenderer`) and desktop (`DailyForecastGraph`) only iterate `FogPatch.plan(...)` ovals, so **zero platform rendering changes and zero DB schema migrations are required** (`observedFogVisibilityMi` and `fogVisibilityMi` already persist full `Float` visibility down to `0.0`).

### 1. Detecting 200 m vs 100 m vs 30 m fog (`MetarDecoder` + `ObservedMorningFog`)

- **`MetarDecoder.MetarReport`**: add `val visibilityBelowFloor: Boolean = false`, set `true` when the prevailing visibility token carries the `M` ("less than") prefix (e.g., `M1/4SM`).
- **`ObservedMorningFog.metarFog`**: when a foggy METAR hits the automated sensor floor (`report.visibilityBelowFloor && visibility != null && visibility <= 0.125f`, i.e. `M1/4SM`), inspect `report.skyLayers` (already parsed by `MetarRawSkyParser`) for an indefinite ceiling (`amount == "VV"`):
  - `VV000` (`baseMeters != null && baseMeters < 15.0`, 0 ft vertical visibility) → effective visibility **`0.0186f` mi (30 m, pea-soup)**.
  - `VV001` (`baseMeters != null && baseMeters <= 35.0`, 100 ft vertical visibility) → effective visibility **`0.0621f` mi (100 m)**.
  - Anything else (`OVC002`, `OVC001`, `VV002+`, or no `VV` — e.g. today's `KNUQ M1/4SM FG OVC002`) → keeps **`0.125f` mi (200 m)**.
- **Staffed stations & forecast models**: `1/16SM` (`0.0625 mi` ≈ 100 m), `0SM` (`0 mi`), Open-Meteo `100 m` / `0–30 m`, Tomorrow.io `0.0–0.1 mi`, and OWM `32 m` already flow directly through `visibilityMi` into the same visual curve without any parser changes.
- **Spike safety preserved**: `ObservedMorningFog.spikes` still suppresses any unconfirmed single-report `M1/4SM VV000` glitch once a clear report follows or after 45 min.
- **Recompute version**: bump `DailyBlendRecomputeRun.WRITE_RULES_VERSION` from `8` to `9` so tracked days inside the retention window recompute `observedFogVisibilityMi` with the `VV` refinement.

### 2. Distinct visual fog indicators for 200 m, 100 m, and 30 m (`MorningFog.kt` + `FogPatch.kt`)

**Core rule:** the **current dense fog visual** (`90%` center alpha, `1.30×` column width, `ALPHA_WEIGHT_POWER = 2.0`, `TOP_SHRINK = 0.75`, `INSET_FRACTION = 0.35 / 15`, `#E6EBEF`) becomes the **ceiling, reserved strictly for 30 m pea-soup fog**. Every less intense level scales **downward** in three coordinated traits smoothly along a log-visibility curve (still drawn with the same 16 nested translucent ovals that work reliably on Samsung launchers):

1. **Center opacity (`FogOpacity.alpha`)** — `30 m` pea-soup stays at **`90%`**; `100 m` steps down to **`64%`**; `200 m` (today) tones down to **`40%`**; standard fog (`400 m – 1 SM`) drops to **`31% – 14%`**; mist (`> 1 SM`) remains **`4% – 10%`**.
2. **Bank width (`widthFraction`)** — `30 m` pea-soup keeps the full **`1.30×`** column spill; `100 m` narrows to **`1.18×`**; `200 m` and lighter fog narrow to **`1.05×`** (hugging the bar rather than billowing into neighbors). Because `minSize = baseWidth * MIN_PATCH_SCALE`, short patches scale down proportionally too.
3. **Edge softness (`alphaWeightPower`)** — `30 m` pea-soup keeps **`2.0`**; `100 m` softens slightly to **`2.2`**; `200 m` and lighter fog soften to **`2.4`** so their outer rim fades more gently. `TOP_SHRINK` (`0.75`), `BOTTOM_SHRINK` (`0.10`), `INSET_FRACTION` (`0.35 / 15`), and `FOG_RGB` (`#E6EBEF`) remain unchanged.

#### Anchor table (piecewise log-visibility interpolation — continuous, no abrupt jumps)

| Regime / Landmark | Visibility | Typical triggers | Center alpha | Width (`× col`) | `alphaWeightPower` | Visual read |
|---|---|---|---:|---:|---:|---|
| Saturation hint | any (`HINT`) | Saturated calm air, no `FG`/`BR` | `0%` | — | — | Nothing drawn (unchanged) |
| Mist | `> 1 SM` (`1.6–10 km`) | `BR`, `MIFG`, `Patchy Fog` | `4–10%` | `1.05×` | `2.4` | Barely-there wisp |
| Standard fog | `1 SM` → `¼ SM` (`400–1600 m`) | `FG`, `1/2SM`, `1/4SM` | `14%` → `31%` | `1.05×` | `2.4` | Subtle translucent veil |
| **200 m fog** *(today)* | **`0.125 mi` (`⅛ SM`)** | `KNUQ M1/4SM OVC002`, `KPAO 1/8SM`, Open-Meteo `200 m` | **`40%`** *(was 90%)* | **`1.05×`** *(was 1.30×)* | `2.4` | Clearly toned-down veil; bar & rain show cleanly through |
| **100 m fog** | **`0.062 mi` (`1/16 SM`)** | `KNUQ M1/4SM VV001`, `KPAO 1/16SM`, Open-Meteo `100 m` | **`64%`** *(was 90%)* | **`1.18×`** *(was 1.30×)* | `2.2` | Medium-heavy fog bank; distinctly stronger than 200 m, lighter than pea-soup |
| **30 m pea-soup** | **`≤ 0.0186 mi` (`≤ 30 m`)** | `KNUQ M1/4SM VV000`, `0SM`, OWM `32 m`, Open-Meteo `0–30 m` | **`90%`** *(exact current visual)* | **`1.30×`** *(exact current visual)* | `2.0` | **Exact current dense fog visual**, reserved for true pea-soup whiteout |

- **Piecewise log-visibility math:**
  - `> 1 SM`: mist band `4%–10%` (unchanged); width `1.05×`, `power = 2.4`.
  - `1 SM` down to `200 m` (`0.1243 mi`): opacity log-interpolates `14% → 40%`; width `1.05×`, `power = 2.4`.
  - `200 m` (`0.1243 mi`) down to `100 m` (`0.0621 mi`): opacity `40% → 64%`; width `1.05× → 1.18×`; `power 2.4 → 2.2`.
  - `100 m` (`0.0621 mi`) down to `30 m` (`0.0186 mi`, floor clamp): opacity `64% → 90%`; width `1.18× → 1.30×`; `power 2.2 → 2.0`.
- **Pre-dawn scaling**: `MorningFog.predawn` continues to scale the planned height by `1/3` and width by `1/2`, keeping pre-dawn fog petite while reflecting its intensity.
- **Word-only stand-ins (`FogLevel.standInVisibility`)**: unchanged (`DENSE → 0.125 mi` / 200 m, `FOG → 0.5 mi`, `LIGHT → 3 mi`) so a provider that only says `"Dense Fog"` without a visibility number draws as 200 m fog rather than falsely claiming 30 m pea-soup.
- **`DAILY_FOG` diagnostic log (`DailyColumnBuilder`)**: stays compatible and automatically logs the new `vis=` and `alpha=`.

### 3. Today's live Mountain View preview once implemented

- **NWS / Google / OWM / Silurian / WeatherAPI** (observed KNUQ `M1/4SM OVC002` = 200 m): drops from **90% / 1.30×** to **40% / 1.05×**.
- **Tomorrow.io** (`0.10 mi` / 161 m forecast): ~**48% / 1.09×** (between 200 m and 100 m).
- **Open-Meteo** (`0.062 mi` / 100 m forecast): **64% / 1.18×** (100 m bank).
- **30 m pea-soup** (**90% / 1.30×**, exact current dense fog visual): reserved for `VV000`, `0SM`, or `≤ 30 m` model visibility — none of today's sources trigger it.

### 4. Living documentation updates

- [arch/ARCHITECTURE.md](file:///home/dcar/projects/weather-widget/arch/ARCHITECTURE.md): update the `FogPatch` / `FogOpacity` summary to describe the 200 m / 100 m / 30 m tiered density, width, and edge-softness scale.
- [arch/daily-history-extremes.md](file:///home/dcar/projects/weather-widget/arch/daily-history-extremes.md): document the `M1/4SM` + `VV001`/`VV000` vertical-visibility refinement in `ObservedMorningFog`.

## Verification & Testing

### New Unit / UI Tests
- `MetarDecoderTest`: verify `visibilityBelowFloor` is `true` for `M1/4SM` and `false` for `1/4SM`, `1/8SM`, `1/16SM`, `0SM`, `P6SM`, `10SM`.
- `ObservedMorningFogTest`:
  - `M1/4SM FG OVC002` (today's real KNUQ report) → `0.125 mi` (~200 m).
  - `M1/4SM FG VV001` → `0.0621 mi` (100 m).
  - `M1/4SM FG VV000` (confirmed by neighbor) → `0.0186 mi` (30 m pea-soup).
  - Isolated `M1/4SM HZ VV000` spike still dropped by `spikes`.
  - Non-floor `1/4SM FG VV001` does not override a real measured `1/4SM` visibility; `1/16SM` and `0SM` pass through directly.
- `FogPatchTest`:
  - Verify exact opacity, width, and edge softness at `1 SM`, `400 m`, `200 m`, `100 m`, and `30 m` (and clamp below `30 m`).
  - Verify `30 m` pea-soup matches the current dense fog visual (`90%` alpha, `1.30×` width, `power = 2.0`, `#E6EBEF`), and that `100 m` and `200 m` are monotonically lighter and narrower.

### New Integration Tests
- `DesktopFogStorageTest` (real SQLite + `DailyBlendRecomputeRun` + `DailyColumnBuilder`): persist real KNUQ METAR sequences (`M1/4SM OVC002`, `M1/4SM VV001`, `M1/4SM VV000`), run `DailyBlendRecomputeRun`, read back from SQLite into `DailyColumnBuilder`, and assert the resulting `FogPatch.plan` ovals match the 200 m, 100 m, and 30 m indicators end-to-end.

### Existing Tests Updated
- `FogPatchTest`: update existing opacity expectations for `≤ 1 SM` (`1 SM = 14%`, `0.5 SM = 22%`, `0.25 SM = 31%`, `0.125 SM = 40%`, `0.062 SM = 64%`, `≤ 0.0186 SM = 90%`) and update the dense test cases (`top-fade`, `short patch`, `pre-dawn`) to use `0.0186f` (30 m pea-soup) where they check full `1.30×` width / `90%` alpha.

### Visual-density follow-up (2026-12-15)
Live desktop inspection showed that dropping center alpha to 40 % while raising `alphaWeightPower` (2.0 → 2.4) and narrowing width (1.30× → 1.05×) cut mid-ellipse opacity nearly 5× (44 % → 9 %) because nested ovals compound multiplicatively (`1 - (1 - α)^(r^p)`), making today's 200 m fog nearly invisible over Today's lighter highlight card. Tuned to space by optical density (`-ln(1 - α)`) with `alphaWeightPower = 2.0` constant:
- **30 m pea-soup (`≤ 0.0186 mi`):** `90 %` center (`44 %` mid), `1.30×` width *(exact prior visual)*
- **100 m (`0.0621 mi`):** `78 %` center (`31 %` mid), `1.24×` width
- **200 m (`0.125 mi`, today):** `65 %` center (`23 %` mid), `1.18×` width
- **1 SM → ¼ SM:** `24 % → 51 %` center, `1.10× → 1.15×` width; mist (`> 1 SM`) unchanged at `4–10 %` (`1.10×`).

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Visually inspect today's live Mountain View daily bars on both the desktop app and Android emulator (comparing NWS/Google at 200 m vs Open-Meteo at 100 m), and confirm the visual step-down cleanly matches expectations.
