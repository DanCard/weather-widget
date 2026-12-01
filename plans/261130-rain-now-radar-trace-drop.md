# Rain-now: one teardrop for a radar-only weak echo

Status: **proposed — awaiting approval**

## User requests (2026-11-30)

1. "details of why the current rain indicator is on. It is currently dry"
2. "What do you think of having one blue dot for this type of rain radar echo instead of five?"
3. "Maybe make the single dot look a little bit like a tear drop."

## Evidence (desktop DB, 2026-11-30 18:44 PST)

- `RADAR_NOW` 18:43:58 `reason=obs_refresh rgba=73,99,161,255 level=SPRINKLING was=none`.
- `radar_frames` at the site: blue (`67–89,94–111,159–165`) at 18:12, 18:22, 18:31 and 18:41; dry
  from 16:40 to 18:01; `stationRain=0` on every frame.
- KNUQ (3.8 km) 18:35: `BKN060 BKN110 15/12`, no present weather, no `P` group, so the station
  check reads dry. Tomorrow.io is off (not the displayed source).
- A fresh 21×21 `GetMap` image: the site pixel itself is dry. A blue echo 1 px (~1 km) away is
  inside `RadarArea.SITE_RADIUS_KM` (2 km). On a 120 km view, only thin patches of the lowest blue
  surround the site, and the real green rain band is offshore. Most likely virga.

So the five-dot `SPRINKLING` icon (`ic_weather_rain_now_light`) is coming from the weakest evidence
the app has: the radar is blue and nothing else agrees.

## Root cause

`SPRINKLING` combines three kinds of evidence of different strength:

| Input | Reaches the ground? |
|---|---|
| Station `DZ` present weather | observed |
| Station measured last-hour amount with no present weather (`plans/261129-rain-now-station-hourly-amount.md`) | measured |
| Radar blue alone | unknown; often rain aloft |

The header shows all three with the same five dots.

## Proposed change

1. **New lowest level `RainNow.Level.RADAR_TRACE`** (declared before `SPRINKLING`, so
   `maxOrNull()` still prefers any other input).
2. **Only in `RainNow.resolve`:** the radar input's `SPRINKLING` becomes `RADAR_TRACE`
   (`radarInput = if (radarLevel == SPRINKLING) RADAR_TRACE else radarLevel`). The verdict's
   `radar` field keeps the colour-family level for the `RAIN_NOW` log, and the `level` field carries
   the trace.
   - `RadarNowSample.levelOf` is **unchanged**. `radar_frames`, `RadarRain` (frame weights,
     `Kind`, ticks, daily "rain radar" labels), `RadarTicks` and `RadarNowSampler.refresh`'s frame
     ranking keep reading blue as `SPRINKLING`, so the daily labels and the hourly drops do not
     change. `RadarRain`'s exhaustive `when` on the level gets a `RADAR_TRACE` branch equal to
     `SPRINKLING`'s; frames never produce it.
   - Station `DZ` or a measured amount, or Tomorrow.io drizzle, still give `SPRINKLING`
     (five dots). They win over the trace by `maxOrNull()`.
3. **Icon `ic_weather_rain_now_trace`:** a single teardrop, blue `#2E9BF0` like the other
   rain-now icons. It is centred in the 24×24 viewport, about 4.5 units wide and 7 tall, with a
   pointed top and a round bottom (a circle of radius ~2.2 at y≈14 with a tip at y≈7). It stays
   bigger than one of the five dots (r 1.55) so it does not read as a stray pixel at header size.
   This is Claude's proposal for the exact size; tune after the screenshot.
   - `WeatherConditionResolver.IC_RAIN_NOW_TRACE`, `HeaderContent.rainNowIcon` (shared),
     `WeatherIconMapper` (Android), and the desktop loads the same drawable XML.
   - Icon gallery: `SettingsWindow.kt` entry "Radar Echo Now" next to "Sprinkling Now", and the
     matching gallery entry on Android.
4. **Docs:** `arch/ARCHITECTURE.md` rain-now section (lines ~286–294): radar blue alone → one
   teardrop, station or Tomorrow.io sprinkling → five dots.

The radar's green and red still give `RAINING` and `HEAVY` on their own: unchanged.

## Not in scope

- A dry-station veto on radar-only echo (considered in chat and dropped: it hides a real signal
  and needs freshness rules).
- Changing `RadarArea.SITE_RADIUS_KM`.
- The missing `RAIN_NOW` transition rows in desktop `app_logs` (seen during the investigation).
  This is a separate logging check; it will be confirmed during verification because the new level
  should log a transition.

## Tests

- **Shared unit (`RainNowTest`):** radar blue alone → `RADAR_TRACE`; radar blue + station `DZ`
  → `SPRINKLING`; radar blue + station measured amount → `SPRINKLING`; radar green → `RAINING`;
  `RadarNowSample.levelOf` blue still `SPRINKLING`. Each test fails on the old code (the first
  returns `SPRINKLING` today).
- **`RadarRain` regression:** a blue frame's weight, `Kind` and tick are unchanged.
- **Integration (desktop):** `DesktopRainNowTest`/`DesktopHeaderIconTest`: a stored blue
  `RadarNowSample` + a dry KNUQ reading in the real desktop SQLite → header icon
  `ic_weather_rain_now_trace`; add a station `DZ` row → `ic_weather_rain_now_light`.
- **Integration (Android, Robolectric):** `DailyHeaderRainNowRoboTest`: the same two cases through
  `AndroidRainNow` + the header resolver → the trace drawable id, then the five-dot id.
  `WeatherIconMapperTest` covers the new mapping.
- **Header parity:** `HeaderRainParityRoboTest` / `DesktopHeaderRainParityTest` include the trace
  level.

## Verification

1. `./scripts/unit-tests.sh` (read the per-module summary).
2. Desktop: restart the app. If the radar is still blue at the site, screenshot the header and
   check that the `RAIN_NOW` log shows `level=RADAR_TRACE ... radar=73,99,161,255 ...→SPRINKLING`.
   If the echo has cleared, check through the icon gallery and the desktop integration test.
3. Android: `installDebug` on all connected devices and screenshot the widget header (the emulator
   widget is on page +1).
4. End-of-task gate: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
