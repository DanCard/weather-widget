# Plan: low-overcast fog corroboration (`ObservedMorningFog`) and lift-time header tag (`ActiveFogLift`)

## User Prompts

1. > When is the fog expected to lift?
2. > Should we surface this information somewhere in the widget?
3. > The fog indicator just disappeared on daily forecast view, desktop, but I still see plenty of fog.
4. > I'm wondering if we should combine low overcast with single station blind spot to surface something.
5. > Lets do both.  For surfacing the combined signal, lets indicate only light fog at most if local station doesn't indicate fog.
6. > go

## Evidence

Live Mountain View database (`~/.local/share/weather-widget/weather.db`, plus summer/fall history in `weather.db.bak-pre-prune-20261101`) and `app_logs` on **2026-12-17 ~10:00 PST**:

1. **Why Today's fog ellipse disappeared at 10:00 AM on NWS:**
   - NWS hourly forecast had `09:00 = Patchy Fog` (`vis 5.88 SM`, `topTemp 51°F`, `clearedAt 10:00`) and `10:00 = Sunny`.
   - `daily_history` for NWS had `observedFogLevel = 1` (`HINT`, draws at `0%` opacity), because `ObservedMorningFog.nearestPerHour` picked only `KNUQ` (`3.8 km`, `AUTO`), which reported `7–9SM OVC004–OVC007` with one saturated reading (`08:15 07/07`).
   - At `09:59`, `09:00` was inside `aheadOfNow`, drawing NWS's ellipse. At `10:00`, `aheadOfNow` advanced to `10:00–12:00` (`Sunny`), vetoing NWS's elapsed `09:00` fog and leaving only invisible `HINT`.
2. **Real conditions outside at 09:47–09:55 AM:**
   - `KNUQ` (`3.8 km`, `AUTO`): `07:55 7SM BKN007` → `08:15 7SM OVC007` → `08:35 8SM OVC006` → `08:55–09:35 8–9SM OVC005` → **`09:55 7SM OVC004`** (ceiling lowered to **400 ft** right before 10:00).
   - `KPAO` (`6.1 km`, manned tower): confirmed **`5SM BR`** (Mist) for three consecutive hours (`07:47`, `08:47`, `09:47`).
3. **Why combining low overcast + nearby corroboration beats either alone (2,563 historical METAR rows across summer/fall/winter):**
   - **2026-12-16 (bayshore-only fog at KPAO):** `KPAO` reported `1SM FG` / `1/8SM FG` / `1½SM BR`, while `KNUQ` was `8–9SM CLR / FEW004` (no `BKN`/`OVC` ceiling). Requiring a local low ceiling at `KNUQ` prevents false fog on clear days.
   - **2026-12-08 (clear morning) & entire summer/fall backup (`1,421` METAR rows):** zero false hits for `BKN`/`OVC` ≤ 500 ft + `< 10 SM` visibility without precip; in December (`1,142` rows) it matched only **2026-12-15** (dense-fog morning) and **2026-12-17** (today).
4. **Clearing time gap:**
   - `ActiveFogLift` currently fires only for dense ground fog (`≤ ¼ SM`). Today at `10:00`, Open-Meteo (`cloudCoverLow`: `60% → 77% → 60% → 16%` at `13:00`), Tomorrow.io (`cloudCover`: `67% → 85% → 61% → 15%` at `13:00`), and OpenWeatherMap (`97% → 83% → 70% → 56% → 47%` at `14:00`) all show the stratus lifting at **1p–2p**, while the header stayed blank.

## Design

All logic lives in `:shared` (`ObservedMorningFog` and `ActiveFogLift`). Both platforms (`:app` and `:desktop`) already feed all nearby station observations and hourly forecasts into these functions, so no DB schema migrations, no new API endpoints, and no new localized strings are required.

### 1. Combined low-overcast + nearby-station observed fog (`ObservedMorningFog.kt`)

Add shared METAR ceiling/corroboration helpers in `ObservedMorningFog` (strictly capped at `FogLevel.LIGHT` whenever the local station itself does not report fog/mist):

- **Non-precipitating ceiling helper (`lowCeilingMeters(report)`):**
  - Lowest `baseMeters` among sky layers with `amount in setOf("BKN", "OVC", "VV")`, returning `null` if the report is precipitating (`RA`, `SN`, `DZ`, `PL`, `GR`, `GS`, `SG`, `IC`, `UP`).
- **Constants:**
  - `CORROBORATION_CEILING_MAX_M = 305.0` (1,000 ft — covers `BKN007`–`OVC010`).
  - `VERY_LOW_CEILING_MAX_M = SATURATION_CLOUD_BASE_M` (152.4 m / 500 ft — covers `OVC004`/`OVC005`).
  - `NEARBY_CORROBORATION_MAX_KM = 10.0` (includes `KPAO` at 6.1 km; excludes distant valley sites like `KSJC` at 15.9 km).
  - `CORROBORATION_WINDOW_MS = ACTIVE_MS` (45 min — bridges `KPAO`'s `:47` hourly reports across `KNUQ`'s `:15/:35/:55` cycle).
  - `CORROBORATED_MIN_VIS_MI = 1.5f` (strictly above `FogOpacity.FOG_BOUNDARY_MI = 1f`, ensuring light-fog/mist rendering `32–38%` alpha and never triggering `>= FogLevel.FOG` visuals).
- **Combined evaluation for each local (nearest-per-hour) reading (`effectiveLocalFog`):**
  1. If the local station's own non-spike `reportFog(reading)` is `> FogLevel.HINT` (`LIGHT`, `FOG`, or `DENSE`), keep it unchanged.
  2. **Path A — Local low ceiling + nearby station `FG`/`BR` corroboration:**
     - Local report has `lowCeilingMeters(report) <= 305.0 m` (non-precipitating), AND
     - Another station within `NEARBY_CORROBORATION_MAX_KM` (`stationId != reading.stationId`) has a non-spike `reportFog` with `level > FogLevel.HINT` within `±CORROBORATION_WINDOW_MS` of `reading.timestamp`.
     - Result: **`FogLevel.LIGHT`** (never `FOG` or `DENSE`), visibility `maxOf(bestNearbyVis ?: LIGHT_STAND_IN, CORROBORATED_MIN_VIS_MI)` (e.g., `KPAO 5SM BR` → `5.0 SM`; even `KPAO 1/4SM FG` is capped to `LIGHT` at `1.5 SM`).
  3. **Path B — Single-station very-low lifted-fog ceiling fallback (for sites without a second nearby station):**
     - Local report has `lowCeilingMeters(report) <= 152.4 m` (500 ft, non-precipitating) AND `visibilityStatuteMiles < 10f`, AND is confirmed by a neighboring low-ceiling/fog report on the same station or active within `ACTIVE_MS` (same spike-suppression rule as direct fog).
     - Result: **`FogLevel.LIGHT`**, visibility `(vis ?: 6f).coerceIn(3f, 6f)` (soft `32–35%` mist alpha).
  4. Otherwise keep any `HINT` or `null`.
- **Interactions preserved automatically:**
  - `DailyMorningFog` (`DailyColumnBuilder`): Today's bar keeps the soft light-fog ellipse through the low-stratus/mist morning (and updates `topTempF` / `clearedAtMs` when the ceiling lifts), while still vetoing elapsed false *dense* forecasts.
  - Earlier direct `FOG`/`DENSE` mornings: `MorningFog.heightLevel(strongest)` stays `FOG`, so trailing corroborated `LIGHT` never raises an earlier fog proper's burn-off height.
  - `HourlyFogBand`: gated to `>= FogLevel.FOG`, so corroborated `LIGHT` stays off the hourly ground-fog band.
  - `DaySourceComparison`: `Observed dense fog:` legend is gated to `>= FogLevel.DENSE`, so it stays off for `LIGHT`.

### 2. Active low-overcast / light-fog lift time in header (`ActiveFogLift.kt`)

Extend `ActiveFogLift.resolve(observations, hourly, displaySourceId, nowMs, zone)` with a **Priority 3** branch (strictly below Priority 1 active dense-fog `Kind.LIFT` and Priority 2 upcoming dense-fog `Kind.START`), reusing `Kind.LIFT` and the existing 19-locale `"Fog lift"` header slot (`R.string.header_fog_word` / `"Fog lift"`):

- **Observed active gate (`activeObservedLowStratusOrFog`, sharing `ObservedMorningFog` helpers):**
  - Uses the nearest fresh METAR station (`≤ 75 min`, same `stationRows` selection as `activeObservedDenseRun`, spike-filtered).
  - Active when the latest report is non-precipitating and satisfies **any** of:
    1. Direct fog proper (`>= FogLevel.FOG`),
    2. Local low ceiling (`<= 305 m`) + local `BR`/mist (`>= FogLevel.LIGHT`),
    3. **Path A** (local low ceiling `<= 305 m` + nearby `<= 10 km` non-spike `FG`/`BR` within `±45 min`), or
    4. **Path B** (local very-low ceiling `<= 152.4 m` + visibility `< 10 SM`, confirmed/active).
- **Forecast clearing time (`forecastLowStratusLiftTimeMs`, strictly displayed source only):**
  - **Daylight guard:** compute local sunrise/sunset from the nearest observation's `(locationLat, locationLon)` via `SunPositionUtils` (fallback `06:00–18:00` if coordinates unavailable/polar). Only emit when `nowMs >= sunrise - 2h` and the clearing hour falls before sunset, within `STRATUS_LOOKAHEAD_HOURS = 10L` hours ahead of `currentHour`.
  - **Step 1 (fog words/visibility):** if `forecastLiftTimeMs` finds a clearing hour from the displayed source's fog forecast (within the daylight window), use it.
  - **Step 2 (low/total cloud cover drop):** otherwise read `effectiveCloud(hour) = hour.cloudCoverLow ?: hour.cloudCover`. Require the displayed source to corroborate overcast/mostly-cloudy conditions now (`>= 60%` at `currentHour` or `currentHour + 1h` — preserving strict source isolation so a source forecasting `15% Sunny` emits nothing), then return the first subsequent hour with `effectiveCloud < 50%` (before sunset, within 10 h).
- **Expected output on today's 10:00 AM data:**
  - **Open-Meteo** (`cloudCoverLow`: `60% → 77% → 60% → 16%` at `13:00`) → **`Fog lift 1p`**
  - **Tomorrow.io** (`cloudCover`: `67% → 85% → 61% → 15%` at `13:00`) → **`Fog lift 1p`**
  - **OpenWeatherMap** (`cloudCover`: `97% → 83% → 70% → 56% → 47%` at `14:00`) → **`Fog lift 2p`**
  - **NWS** (`15% Sunny` at `10:00`) → `null` (strictly honors NWS's own hourly forecast; Aviation TAFs can be added in a follow-up if desired).

### 3. Living Documentation

- Update [arch/ARCHITECTURE.md](file:///home/dcar/projects/weather-widget/arch/ARCHITECTURE.md) in the `ObservedMorningFog` and `ActiveFogLift` sections to document the combined low-ceiling + nearby-station `LIGHT`-capped corroboration rule and the Priority 3 low-stratus/light-fog header lift tag.

## Verification & Testing

### New Unit / UI Tests
- `ObservedMorningFogTest` (`:shared`):
  - **Dec 17 live scenario:** `KNUQ` (`3.8 km`) `7–9SM BKN007/OVC006/OVC005/OVC004` + `KPAO` (`6.1 km`) `5SM BR` → returns `FogLevel.LIGHT`, `vis = 5.0f`, `predawn = false`, ongoing (`clearedAtMs = null`), and records burn-off temp/time once `KNUQ` clears to `SCT020`/`CLR`.
  - **Capped at `LIGHT`:** `KNUQ` `8SM OVC005` + `KPAO` `1/8SM FG OVC001` → strictly capped at `FogLevel.LIGHT` with `visibilityMi >= 1.5f` (never `FOG` or `DENSE`).
  - **Dec 16 anti-false-positive:** `KNUQ` `8–9SM CLR / FEW004 / SCT004` + `KPAO` `1/8SM FG BKN002` → returns `NONE`/`HINT` (no local ceiling → no corroboration).
  - **Distance & spike guards:** `KSJC` (`15.9 km > 10 km`) `1/2SM FG` does not corroborate `KNUQ` `OVC006`; an isolated expired `KPAO` `5SM BR` spike does not corroborate `KNUQ`.
  - **Precipitation guard:** `KNUQ` `5SM -RA OVC004` + `KPAO` `3SM -RA BR OVC004` → precipitating local ceiling does not trigger low-ceiling fog fallback.
  - **Single-station very-low ceiling fallback (Path B):** confirmed `KNUQ` `7SM OVC004` / `8SM OVC005` with no `KPAO` rows → `FogLevel.LIGHT` (`vis` in `3..6 SM`); lone unconfirmed 20-min blip between `CLR` reports is dropped; `10SM OVC005` (no `< 10 SM`) does not trigger Path B.
  - **Trailing mist does not raise earlier fog proper:** `KNUQ` `07:00 1/2SM FG` (42°F) → `08:00 8SM OVC005` (48°F) + `KPAO 5SM BR` keeps `topTempF` at the `07:00→08:00` burn-off (45°F).
- `ActiveFogLiftTest` (`:shared`):
  - **Dec 17 Open-Meteo / Tomorrow.io scenario:** `KNUQ 7SM OVC004` + `KPAO 5SM BR` at `10:00` + Open-Meteo `cloudCoverLow` (`60, 77, 60, 16`) → `Kind.LIFT` at `13:00` (`"Fog lift 1p"`).
  - **Source isolation:** same observations + NWS hourly (`15%` cloud, `Sunny`) → `null`.
  - **Priority order:** active dense fog (`Kind.LIFT` from fog clearing) and upcoming dense fog (`Kind.START`) still take precedence over Priority 3.
  - **Nighttime & all-day-overcast guards:** `23:00` marine stratus does not emit next-day lift; all-day `>= 60%` overcast through sunset returns `null`; rain (`-RA OVC004`) returns `null`.
  - **Dec 16 clear-local guard:** `KNUQ 8SM CLR` + `KPAO 1/8SM FG` returns `null`.

### New Integration Tests
- `DesktopFogStorageTest` (`:desktop`, real SQLite + `DailyBlendRecomputeRun` + `DailyColumnBuilder`): seed Dec 17 `KNUQ` (`OVC005`/`OVC004`) + `KPAO` (`5SM BR`) METARs and NWS hourly (`09:00 Patchy Fog`, `10:00 Sunny`), run `DailyBlendRecomputeRun` at `10:05`, and assert `daily_history.observedFogLevel == FogLevel.LIGHT`, `DailyColumnBuilder` still produces a visible light-fog ellipse on Today after 10:00 AM, and `HourlyFogBand.spans` stays empty.
- `DailyHeaderResolverTest` (`:app`, Robolectric with real Room DB): seed `KNUQ OVC004` + `KPAO 5SM BR` and Open-Meteo hourly low-cloud burn-off at `13:00`, verify `DailyHeaderResolver` outputs `fogLiftText = "Fog lift 1p"` while NWS (`15%` cloud) outputs `null`.

### Existing Tests Updated
- Check `ObservedMorningFogTest` and `ActiveFogLiftTest` for any fixture assuming `OVC004`/`OVC005` + `< 10 SM` is fog-free or that Priority 3 stays `null` on active low stratus, and update expectations only if directly affected.

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live on the desktop app (Daily view on NWS shows Today's soft light-fog ellipse; Open-Meteo/Tomorrow.io headers show `Fog lift 1p` if stratus is still active at verification time) and on Android emulator/device.
