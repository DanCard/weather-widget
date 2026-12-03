# Rain-now: light rain at the light level, every rain level drawn as teardrops

Status: **approved 2026-12-03 — implemented**

## User Prompts

1. "desktop: Says it is raining but it is not."
2. "Should light rain show fewer dots?"
3. "What do you think about 3 dots?"
4. "4 dots?"
5. "O.k. option A.  Should we try to make the 4 drops in very small tear drop shape?"
6. "all tear drops, o.k. to make the teardrops skinnier or something, if that helps.  I'm o.k. with the
   single tear drop looking too strong or big."
7. "go"
8. "We have two levels named sprinkling?  Isn't that confusing?  Shouldn't we change that to light rain
   or something?"

## Evidence (desktop, 2026-12-03 05:11 PST)

- Console log `RAIN_NOW where=desktop level=RAINING station=KNUQ@3.8km age=16m wx=-RA→RAINING
  radar=81,134,183,255 age=0m→SPRINKLING tomorrow=off`.
- `METAR KNUQ 031255Z AUTO 00000KT 8SM -RA BKN024 OVC031 12/10 A2995 RMK AO2`: **light** rain, which
  the rule treats like moderate rain.
- The header drew `ic_weather_rain_now` (10 dots), the same icon as `RA`. KNUQ codes almost all local
  rain as `-RA`, so in practice the 10-dot icon covers nearly all rain, and the 5-dot icon shows only
  for drizzle and the "measured amount, no rain reported" case.

## Root cause

`RainNow.metarLevel` ignores the METAR intensity sign for rain: `-RA`, `RA` and `-SHRA` all map to
`RAINING`. `conditionLevel` does the same for NWS words ("Light Rain" → `RAINING`). This decision
comes from `plans/261115-header-rain-now-dots.md` (Classify table) and was never revisited.

## Change

### 1. Rule (`:shared`, `RainNow.kt`)

METAR intensity decides the rain level:

| Group | Level now | Level after |
|---|---|---|
| `+RA`, `+SHRA`, TS with rain, `+DZ` | HEAVY | HEAVY (unchanged) |
| `RA`, `SHRA`, `FZRA`, `UP` | RAINING | RAINING (unchanged) |
| **`-RA`, `-SHRA`, `-FZRA`** | RAINING | **LIGHT** |
| `DZ`, `-DZ`, `FZDZ` | SPRINKLING | LIGHT (renamed) |

- Mixed groups take the strongest, as now: `-RA DZ` → LIGHT, `RA -DZ` → RAINING.
- `conditionLevel` (rows without a raw METAR): "Light Rain…" / "Light Showers…" / "Light Rain Showers…"
  → LIGHT. "Rain", "Showers", "Heavy …" and "Drizzle" are unchanged.
- Radar (green → RAINING, red → HEAVY, blue → RADAR_TRACE), Tomorrow.io codes and the measured
  hourly amount → LIGHT are all unchanged.
- `RainNow.Level.SPRINKLING` is renamed **`LIGHT`** (user prompt 8): the one name served both the
  radar's blue colour level and the light-rain station level. Nothing persists the name; Android's
  in-memory `rainNowKey` repaints once after the upgrade. `RAIN_NOW` logs now read `→LIGHT`.

### 2. Icons: teardrops at every rain level (user: "all tear drops")

The trace icon (`ic_weather_rain_now_trace`, one teardrop) is unchanged (user: "I'm o.k. with the
single tear drop looking too strong or big").

| Icon | Now | After |
|---|---|---|
| `ic_weather_rain_now_light` | 5 dots, r 1.55 | **4 teardrops**, 2.6 wide × 5.0 tall, staggered pairs |
| `ic_weather_rain_now` | 10 dots, r 1.9 | **10 teardrops**, 2.9 × 5.0, rows 3/2/3/2 |
| `ic_weather_rain_now_heavy` | 14 dots, r 2.2 | **14 teardrops**, 3.2 × 5.4, rows 4/3/4/3 |

- The drops are skinnier than the trace drop (4.5 × 4.75), with the tip up and straight sides
  tangent to a round bottom. Colour stays `#2E9BF0`, and the viewport stays 24×24.
- Drop width still grows by level (2.6 → 2.9 → 3.2), so the level shows even when the icon is too
  small to count drops.
- The rows are spaced evenly so every drop stays inside the 24×24 frame. *Fixes an existing flaw:*
  the current 14-dot heavy icon clips its right column at x = 24 (seen in the mockup).
- The paths are generated (script in the appendix) and written into both copies:
  `app/src/main/res/drawable/` and `desktop/src/main/resources/drawable/`. The copies are identical
  today, but no test checks that.
- Mockup (current dots above, proposed teardrops below; 24 px, 32 px, 96 px on `#26262a`):
  `/tmp/claude-1000/-home-dcar-projects-weather-widget/9b628466-e0d8-4a71-b003-60edcdecbc33/scratchpad/drops-cmp-big.png`.
- Each XML comment is updated to say teardrops and to point to this plan.

### 3. Labels

The icon gallery label becomes "Light Rain Now" (user prompt 8): `gallery_icon_rain_now_light` in all
20 `values*/strings.xml` (the translations said "drizzle now") and the `SettingsWindow.IconGallery`
entry. The daily radar labels' "sprinkles" wording is a different feature and is unchanged.

## Tests

1. `RainNowTest` (`:shared`, pure JVM):
   - `METAR groups classify by the strongest rain`: `-RA`, `-RA BR`, `-SHRA` and `-FZRA` → LIGHT;
     `RA`, `SHRA` → RAINING; `-RA DZ` → LIGHT; `RA -DZ` → RAINING. These must fail on the old code.
   - `condition words …`: "Light Rain and Fog/Mist" → LIGHT, "Rain" → RAINING.
   - The 2026-11-15 replay test (`-RA BR` from 18:15 to 20:55): the expected level becomes LIGHT
     while radar is dry or blue, and RAINING when the 21:12 green radar sample is present (radar
     outranks the light station report).
   - A new case for today: KNUQ `031255Z … -RA …` with blue radar `81,134,183` → LIGHT.
2. `DailyHeaderRainNowRoboTest` (Robolectric, real Room DAO → header builder → `iconRes`, the
   integration path): a stored KNUQ `-RA` report now paints `ic_weather_rain_now_light`. A new stored
   `RA` report paints `ic_weather_rain_now`, and `+RA` paints `ic_weather_rain_now_heavy`.
3. `DesktopRainNowTest` and `HeaderContentTest`: an `-RA` reading now expects `IC_RAIN_NOW_LIGHT`; add an
   `RA` reading that expects `IC_RAIN_NOW`.
4. New `RainNowIconParityTest` (desktop JVM test, reads both files): each `ic_weather_rain_now*.xml` is
   byte-identical in `app/` and `desktop/`, and every path's points lie within the 24×24 viewport.
5. Instrumented rendering test only if one already covers these drawables. Device screenshots below
   are the real check.

## Verification

1. `./scripts/unit-tests.sh`, then `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
2. Screenshot the header in each level. Use the debug hooks in `arch/operations.md` to force a stored
   `-RA`, `RA` and `+RA` report (or radar sample). Capture the desktop window, the emulator (widget on
   page +1, no HOME press) and the Pixel/Fold, at the widget's real header size.
3. `RAIN_NOW` console/logcat line shows `wx=-RA→LIGHT`.

## Docs

- `arch/ARCHITECTURE.md`, header section: "blue teardrops … sized by intensity". Add the intensity
  rule (`-RA` light → light icon) to the station bullet.
- `arch/forecast-and-observation-cadence.md`: wording "rain-now dots" → "rain-now teardrops" where it
  names the icon; no cadence changes.

## Appendix: drop generator

```python
import math
def drop(cx, cy, w, h):
    """Tip up, round bottom; (cx,cy) = mid-height. Straight sides tangent to the bottom circle."""
    r = w / 2; tip = cy - h / 2; cc = cy + h / 2 - r; d = cc - tip
    ty = cc - r * r / d; tx = r * math.sqrt(1 - (r / d) ** 2)
    return f"M{cx},{tip}L{cx+tx:.2f},{ty:.2f}A{r},{r} 0 1,1 {cx-tx:.2f},{ty:.2f}Z"
def grid(rows, xs_wide, xs_narrow, w, h, top=0.5, bottom=23.5):
    ys = [top + h / 2 + i * (bottom - top - h) / (rows - 1) for i in range(rows)]
    return [(x, y) for i, y in enumerate(ys) for x in (xs_wide if i % 2 == 0 else xs_narrow)]
LIGHT = ([(6.5, 5), (16, 8.5), (8.5, 15.5), (18, 19)], 2.6, 5.0)
RAIN  = (grid(4, [5, 12, 19], [8.5, 15.5], 2.9, 5.0), 2.9, 5.0)
HEAVY = (grid(4, [3.5, 9.17, 14.83, 20.5], [6.33, 12, 17.67], 3.2, 5.4), 3.2, 5.4)
```
