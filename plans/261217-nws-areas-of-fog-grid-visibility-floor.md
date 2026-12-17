# Plan: prevent NWS 6 SM grid visibility placeholder from downgrading Areas Of Fog / Dense Fog [REJECTED]

## Status: REJECTED

Not implemented. Rather than overriding NWS's 6 SM grid visibility in `ForecastMorningFog`, light-fog visibility in the daily view was addressed visually across all sources by raising `FogOpacity` mist opacity (`28%–36%` for `> 1 SM`, `38%` at `1 SM`), softening `FogPatch` outer falloff (`MIST_ALPHA_WEIGHT_POWER = 1.45`), and omitting Today's frosted-glass highlight panel whenever Today draws visible fog (`TodayColumnHighlight.shouldDrawPanel`).

## User Prompts

1. > It is foggy, I'm surprised the fog indicator isn't on.
2. > I changed meteo and tomorrow.io actuals to their respective sources.  Meteo still doesn't report fog
3. > Can I see the full dump from NWS api, where it says weather conditions are clear?  Hard to believe report is so disjoint from actual.
4. > Yes proceed with meteo fix
5. > > NWS's forecast does call for fog this morning
   > Why isn't there a fog indicator then?
6. > What should we do to fix NWS?
7. > lets do 1
8. > lets do 1, hopefully the fog indicator is very faint

## Evidence

Live Mountain View SQLite database (`~/.local/share/weather-widget/weather.db`, Nov–Dec 2026) and live `api.weather.gov/gridpoints/MTR/93,87`:

1. **NWS gridpoint visibility defaults to `6.00 mi` (`9656 m`) on every `"Areas Of Fog"` hour:**
   - Across the entire database, **38 of 38** NWS `"Areas Of Fog"` hours that carry a grid visibility value have `visibilityMi = 6.00` — including **2026-12-15** (when KNUQ actually observed `M1/4SM` dense fog until 10:15 AM), **2026-12-17** (today, `08:00 Areas Of Fog` at `6.00 mi` and `09:00 Patchy Fog` at `5.88 mi`), and **2026-11-26**.
   - Beyond NWS's ~48 h visibility grid horizon (e.g., `2026-12-18` earlier), `"Areas Of Fog"` has `visibilityMi = null`, which maps via `FogLevel.fromCondition` to `FogLevel.FOG` (`0.5 mi` stand-in → 38% center alpha). As soon as the day enters NWS's visibility grid, `6.00 mi` arrives and `ForecastMorningFog.hourFog` downgrades it to `FogLevel.LIGHT` (`6.00 mi` → **4.0% alpha**, invisible).
2. **Other providers must remain untouched:**
   - Open-Meteo (`0.0–0.5 mi`) and Tomorrow.io (`0.0–3.1 mi`) report real physical visibilities; Tomorrow.io uses the single condition word `"Fog"` even at `1.7–3.1 mi` clearing/mist hours (`DesktopFogStorageTest` verifies `1.7 mi` is `LIGHT` mist, not `FOG`).

## Design

Keep all logic in `:shared` (`ForecastMorningFog.kt`) so Android and desktop stay identical with zero platform renderer or schema changes.

### 1. NWS fog-word floor in `ForecastMorningFog.hourFog`

In [ForecastMorningFog.kt](file:///home/dcar/projects/weather-widget/shared/src/main/kotlin/com/weatherwidget/shared/fog/ForecastMorningFog.kt):

- When `hour.source == WeatherSource.NWS.id` and `wordLevel >= FogLevel.FOG` (`"Areas Of Fog"`, `"Fog"`, `"Dense Fog"`) while `visibility != null`:
  - Never let NWS's grid visibility downgrade `level` below `wordLevel` (`level = maxOf(wordLevel, FogLevel.fromVisibility(visibility))`), mirroring how `ObservedMorningFog.metarFog` already handles `FG`.
  - Cap the effective visibility so the visual stays **very faint** for `"Areas Of Fog"` when NWS's grid didn't actually lower visibility below 1 SM:
    - For `wordLevel == FogLevel.FOG` (`"Areas Of Fog"` / `"Fog"`) with `visibility > FogOpacity.FOG_BOUNDARY_MI` (`1.0f`): use **`1.0f` mi** (`FogOpacity.FOG_BOUNDARY_MI`).
      - Undamped (e.g., tomorrow Dec 18 `"Areas Of Fog"`): **24% center alpha** (~6.6% mid-ellipse) — genuinely very faint, clearly softer than `0.5 mi` (38%) and `200 m` (65%).
      - Live-damped on Today while KNUQ reads `7SM` (`LiveFogContradiction` `0.65×`): **15.6% center alpha** (~4.1% mid-ellipse) — a subtle whisper that lifts to full strength if KNUQ drops into fog.
      - Hourly ground-fog band (`HourlyFogBand`): lowest tier (**10% height / 24% alpha**), still suppressing a contradicted current hour under the `now` dot.
    - For `wordLevel == FogLevel.DENSE` (`"Dense Fog"`) with `visibility > FogLevel.standInVisibility(FogLevel.DENSE)` (`0.125f`): cap at `0.125f` (200 m).
  - When NWS's grid visibility is already denser (e.g., `0.24 mi`, `0.48 mi`, `0.72 mi`), keep the real visibility as-is.
- `"Patchy Fog"` (`wordLevel == FogLevel.LIGHT`), visibility-only fog (`wordLevel == NONE` and `vis <= 0.62 mi`), and all non-NWS sources (`OPEN_METEO`, `TOMORROW_IO`, etc.) keep their exact current behavior.

### 2. Living documentation

- Update [arch/ARCHITECTURE.md](file:///home/dcar/projects/weather-widget/arch/ARCHITECTURE.md) in the morning-fog section to note the NWS `Areas Of Fog` / `Dense Fog` grid-visibility floor (`1.0 mi` / `0.125 mi`).

## Verification & Testing

### New Unit / UI Tests
- `ForecastMorningFogTest` (`:shared`):
  - NWS `"Areas Of Fog"` with `6.0 mi` grid visibility resolves to `FogLevel.FOG` at `1.0 mi` (`24%` alpha, very faint), while `"Patchy Fog"` at `5.88–6.0 mi` stays `FogLevel.LIGHT`.
  - NWS `"Dense Fog"` with `6.0 mi` grid visibility resolves to `FogLevel.DENSE` at `0.125 mi` (200 m).
  - NWS `"Areas Of Fog"` with real dense visibility (`0.24 mi`) keeps `FogLevel.DENSE` and `0.24 mi`.
  - Non-NWS (`TOMORROW_IO` `"Fog"` at `1.7 mi`) is NOT floored and stays `FogLevel.LIGHT` (`1.7 mi`).
- `DailyColumnFogTest` (`:shared`):
  - Live Dec 17 NWS (`08:00 Areas Of Fog 6.0 mi`, `09:00 Patchy Fog 5.88 mi`, KNUQ `08:15 7SM OVC007`) resolves on Today to `FogLevel.FOG`, `1.0 mi`, `alphaScale = 0.65f` (`15.6%` center alpha), and on Tomorrow (uncontradicted) to `1.0 mi`, `alphaScale = 1.0f` (`24%` center alpha).

### New Integration Tests
- `DesktopFogStorageTest` (`:desktop`, real SQLite):
  - Persist NWS `Areas Of Fog (6.0 mi)` + `Patchy Fog (5.88 mi)` hourly/daily rows and KNUQ `7SM OVC007` METAR in SQLite, verify `DailyHourlySummaries` stores `FogLevel.FOG` / `1.0 mi`, `DailyColumnBuilder` draws damped `15.6%` alpha on Today and `24%` on Tomorrow, and `HourlyFogBand` suppresses the contradicted current hour while keeping future uncontradicted `"Areas Of Fog"` hours at the faint `1.0 mi` (`10%` height / `24%` alpha) tier.

### Existing Tests Updated
- Verify `ActiveFogLiftTest` and `HourlyFogBandTest` (which include `hour("NWS", 8, "Areas Of Fog", 6f)` at `now = 09:04` / `09:17`) pass without regression; update if any assertion depends on `Areas Of Fog 6f` being `LIGHT`.

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live desktop logs for NWS Today/Tomorrow `DAILY_FOG` values.
