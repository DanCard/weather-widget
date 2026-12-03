# Rain-now: drop count follows the NOAA radar gradient (1–14 teardrops)

Status: **approved 2026-12-03 — implemented** (one change from the proposal: see §3)

Follows `plans/261203-light-rain-teardrops.md` (4 / 10 / 14 teardrops, `RainNow.Level.LIGHT`).

## User Prompts

1. "Fold-4, emulator, and desktop: All have different current rain levels"
2. "Should we differentiate between green and yellow?"
3. "Should we have a smoother gradient of dots to match noaa smooth gradient?"
4. "I was thinking we could change the number of dots based on noaa gradient"
5. "looks good , thanks.  proceed"
6. "Should green radar show up as light rain?"

## Evidence (2026-12-03 05:29–05:34 PST)

| Device | Radar read | Colour rule | Header |
|---|---|---|---|
| Fold 4 | 05:29:31 `83,210,167` | green → RAINING | 10 teardrops |
| Pixel 7 Pro | 05:30 `83,210,167` | green → RAINING | 10 teardrops |
| Desktop | 05:31:53 `92,181,198` | blue ≥ green → trace | 1 teardrop |
| Emulator | none (booted and reinstalled 05:28; next run ~05:38) | — | off |

KNUQ 05:15 was dry, so radar alone decided on every device. The desktop's `radar_frames` at the
site run continuously: `82,214,162` (04:38), `75,214,148` (04:48), `90,185,193` (04:58),
`81,134,183` (05:08), `90,185,193` (05:18), `92,181,198` (05:30). Across all stored frames the colours
form a smooth ramp, not fixed palette entries: blue `73,99,161` → cyan `94,173,207` → teal
`83,210,167` → green `34,214,63`.

## Root cause

`RadarNowSample.levelOf` cuts that smooth ramp with channel comparisons:

- `blue ≥ green` → light (header: trace, 1 teardrop), otherwise green → RAINING (10). An 8-point
  change (`90,185,193` ↔ `83,210,167`) jumps the header from 1 teardrop to 10.
- `red ≥ 150` → HEAVY covers yellow, orange, red and magenta, **and greyish pixels**. The site stored
  `154,160,181` (pale grey-lavender, weakest echo) on 2026-11-30, which reads HEAVY, 14 teardrops.

Devices also sample at different times (desktop every 2–5 min on charge; phones every 5 min only
while the screen is on with nearby echo, else on their regular run; a sample counts for 25 min).
That timing can't be removed without a shared server. A gradient keeps the resulting disagreement
small (a few drops) instead of 1 versus 10.

## Change

### 1. Shared rule: radar colour → drop count (`:shared`)

A new `RadarNowSample.drops()` (`RainNowDrops`) maps the pixel's **hue** to a count, linear between
anchors (*Claude proposal; the anchors are the colour families, since NOAA serves no legend*):

| Hue | Colour | Drops |
|---|---|---|
| ≥ 215° | blue | 1 |
| 185° | cyan | 2 |
| 160° | teal | 4 |
| 130° | green | 6 |
| 90° | yellow-green | 8 |
| 55° | yellow | 10 |
| 30° | orange | 12 |
| ≤ 10° or ≥ 300° | red, magenta | 14 |

- **Saturation floor:** saturation below 0.25 (greyish) → 1 drop, whatever the hue. This fixes
  `154,160,181` (saturation 0.15).
- Alpha below `ECHO_MIN_ALPHA` → no echo, as now.
- Rounded to the nearest whole drop.

This morning's readings under this rule: `92,181,198` (hue ≈ 190°) → 2, `90,185,193` (≈ 185°) → 2,
`83,210,167` (≈ 160°) → 4, `81,134,183` (≈ 209°) → 1, `34,214,63` (≈ 130°) → 6. The Fold and Pixel
would have shown 4, the desktop 2.

### 2. Other inputs map to fixed counts

| Input | Drops |
|---|---|
| Station `-DZ`/`DZ`, or measured hourly amount only | 3 (*Claude proposal: drizzle is lighter than light rain*) |
| Station `-RA`, `-SHRA`, "Light Rain" | 4 |
| Station `RA`, `SHRA`, `FZRA`, `UP` | 10 |
| Station `+RA`, TS with rain, `+DZ` | 14 |
| Tomorrow.io drizzle 4000 / rain 4001, 6001, 8000 / heavy rain 4201 | 3 / 10 / 14 |

The strongest input wins (most drops), as now. `RainNow.Verdict` gains `drops`; `describe` logs it
(`RAIN_NOW … drops=4`).

### 3. Levels stay for everything else

`RainNow.Level` (`RADAR_TRACE`, `LIGHT`, `RAINING`, `HEAVY`) keeps driving `radar_frames`, the daily
radar labels, `RadarRain` rates and the `RAIN_NOW` log. The radar family is now read by hue
(`RadarNowSample.levelOf`): greyish or blue/cyan (hue ≥ 180°, the old `blue ≥ green` cut when red is
lowest) light; teal, green and yellow raining; orange, red and magenta (hue < 40° or ≥ 300°) heavy.

**Changed from the proposal during implementation:** the proposal moved teal/green to LIGHT. The
same family decides the daily radar labels' kind (`RadarRain.frameKind`: "echo" / "sprinkles" /
"rain") and the hourly graph's mark colour, so every past green frame would have turned into a pale
blue "echo", which means "may not have reached the ground". Green stays RAINING there (prompt 6:
answered "keep green as rain in the labels"); the header's drop count still follows the full
gradient (green 4–6). The stored-colour replay (`RainNowDropsTest`) shows only `154,160,181`
changing family (HEAVY → LIGHT).

- `RadarArea` ranks echoes within 2 km by drops, not level, so yellow still beats a nearer green.
- `RainNow.Now(level, drops)` replaces `RainNow.Level?` as the value the headers take. Android's
  repaint key is `LEVEL/drops`, so a new count repaints.

### 4. Icons: 14 drawables

- `ic_weather_rain_now_1` … `ic_weather_rain_now_14`, generated by one script (appendix) into
  `app/src/main/res/drawable/` and `desktop/src/main/resources/drawable/`. They are static XML
  vectors, so `setImageViewResource` keeps working in RemoteViews. No bitmaps.
- 1 = today's trace teardrop. 2–14 = teardrops whose width (2.4 → 3.2) and height (4.8 → 5.4) grow
  with the count, in zig-zag rows. 4, 10 and 14 keep today's layouts.
- Layouts are polished from the mockup: 2 drops sit side by side, not stacked, and 13 drops don't
  form a solid block.
- The four current drawables are removed; `IC_RAIN_NOW_*` become
  `WeatherConditionResolver.rainNowIconName(drops)` / `RAIN_NOW_ICONS`, and
  `HeaderContent.rainNowIcon` takes `RainNow.Now?`.
- Icon gallery (both platforms): shows 1, 4, 10 and 14 with today's four labels. No new strings.
- Mockup (counts 1–14 at 24 px and 40 px):
  `/tmp/claude-1000/-home-dcar-projects-weather-widget/9b628466-e0d8-4a71-b003-60edcdecbc33/scratchpad/ladder/ladder-big.png`.
  At 24 px neighbouring counts look alike; the overall density ramp is the point.

### 5. Not changed

- Sampling cadence, the 25-minute hold and radar watch. Hysteresis is not added: a borderline
  colour now moves the icon by about one drop.

## Tests

1. `RadarNowSampleTest` (`:shared`): every hue anchor; the five readings from this morning; the
   grey `154,160,181` → 1; low alpha → none; yellow `250,240,0` → 10, red `230,0,0` → 14.
2. `RainNowTest`: stations and Tomorrow.io give their fixed counts; strongest wins (station `-RA` 4
   with radar teal 4 → 4; with radar yellow → 10); the 2026-12-03 replay (frames above) gives
   4, 5, 2, 1, 2, 2 drops at 04:38, 04:48, 04:58, 05:08, 05:18, 05:30 (today's rule: 10, 10, 1, 1, 1, 1).
3. Replay over every stored `radar_frames` row (desktop DB copy as a test fixture, or the distinct
   colours listed above): prints old level and new drops per frame, and asserts no greyish pixel reads
   HEAVY.
4. `DailyHeaderRainNowRoboTest` (real Room DAO → `AndroidRainNow` → header): stored radar samples
   `92,181,198` and `83,210,167` paint `ic_weather_rain_now_2` and `_4`; KNUQ `-RA` paints `_4`.
5. `DesktopRainNowTest` (radar file + snapshot → `desktopHeaderContent`): the same two samples.
6. `RainNowIconParityTest`: covers `_1` … `_14`: identical copies, every drop inside 24×24, each
   icon has its own count.
7. Daily radar label tests: existing expectations hold, except where yellow changes from HEAVY to
   RAINING (listed in the change).

## Verification

1. `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
2. While radar shows echo at the site: compare `RAIN_NOW … drops=` on desktop, Fold, Pixel and the
   emulator, and screenshot each header.
3. The Settings icon gallery on the emulator and desktop.

## Docs

- `arch/ARCHITECTURE.md`, header section: drop count from radar hue and the fixed station counts.
- `arch/forecast-and-observation-cadence.md`: "rain level" wording where it means the drop count.

## Appendix: icon generator

`scripts/generate-rain-now-icons.py` writes both drawable folders (`--svg DIR` for previews). Rows per
count are hand-picked; rows beside an equal-count row zig-zag a quarter pitch so drops never form
columns.
