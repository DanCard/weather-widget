# Radar-observed rain: keep it, show it on the rain graph and in daily history (both platforms)

> **As built (2026-11-29), differs from §4 below:** no `daily_history` columns. The radar summary is
> derived at read time from `radar_frames`, which keeps the same 18 months as `daily_history`, and the
> station confirmation is stored per frame (`radar_frames.stationRain`, only ever set). This gives the
> same past-day labels without carrying six new columns through every `daily_history` writer. Readers
> load wet frames only (alpha ≥ 128). Current behavior: `arch/ARCHITECTURE.md` (Rendering and
> interaction) and `arch/forecast-and-observation-cadence.md`.

User, 2026-11-29: "It sprinkled earlier today. I'm disappointed NWS doesn't indicate that." After the
evidence below: "yes, write the plan for option 1. Should we write in daily history that a trace of
rain or something similar? And show it in history?"

Items marked *(Claude proposal)* are my choices, not decisions the user has made. See the open
questions at the end.

## Evidence (desktop DB, 2026-11-29, site 37.4166, -122.0889)

1. **Radar saw it.** `app_logs` `RADAR_NOW`: 09:59 `rgba=86,149,193,255 level=SPRINKLING was=none`,
   12:49 `level=none`, 16:02 `SPRINKLING` again.
2. **No nearby gauge did.** KNUQ (3.8 km, AUTO AO2, every 20 min) and KPAO (6.1 km) report no
   precipitation and no `RA`/`DZ` all day. With the AO2 rule, KNUQ reads **measured 0 every hour**.
3. **A far gauge did.** KSJC (15.9 km): `RAB15E27 … P0000` (≈06:15–06:27) and `RAB32E46 … P0000`
   (≈09:32–09:46), both traces. `ObservedPrecip` takes the nearest station that has a known amount,
   so KNUQ's 0 wins. That is the intended rule (`plans/261021-observed-rain-combine-stations-not-sum.md`).
4. **Radar is not kept.** `RadarNowSampler` keeps only the latest sample (desktop
   `~/.cache/weather-widget/radar-now.txt`, Android prefs `radar_now`), which drives only the header's
   rain-now dots. A `RADAR_NOW` line is written only when the level changes, so nothing can draw
   9:59–12:49 afterwards.
5. **Radar history is short but enough.** NOAA's `conus_bref_qcd` WMS time dimension listed
   **60 frames over ~2 h** (21:14Z–23:12Z, about every 2 min) when checked at 23:12Z. One
   `GetFeatureInfo` with `time=` can read any of those frames.

## Limits to know first

- **NWS radar coverage only** (CONUS, Alaska, Hawaii, Puerto Rico). RainViewer serves only tiles, so
  other places get nothing. This matches the rain-now dots.
- **Gaps longer than ~2 h are lost.** Frames are read during the runs that already happen
  (current-conditions runs, cadence in `arch/forecast-and-observation-cadence.md`).
  - Desktop on a charger runs at least every 60 min, so it has no gaps.
  - On Android, battery with the screen off has no runs, so overnight rain on battery is missed.
- **Radar is not a gauge.** A weak (blue) echo can be rain that evaporates before reaching the
  ground (virga): `RadarNowSample` notes 2026-11-15 17:04–17:55, blue while KNUQ measured dry.
  Radar can therefore only say "radar saw rain over you", never an amount and never "dry". Hours
  without frames stay unknown, not dry.

## Design

### 1. Store radar frames (`:shared` rule, platform storage)

- New table `radar_frames` on both platforms: `locationLat`, `locationLon` (quantized with
  `LocationMatch`), `frameTimeMs`, `red`, `green`, `blue`, `alpha`, `level` (null/1/2/3 =
  none/sprinkling/raining/heavy), `fetchedAt`. Primary key (site, `frameTimeMs`).
  - Android: Room entity, DAO and migration, with the exported schema updated.
  - Desktop: `DesktopWeatherDatabase` schema and migration.
  - Both migrations are tested on real SQLite.
- **Frames are stored every 10 min** *(Claude proposal)*. That is 144 rows per site per day, about
  80 k rows over 18 months, which is small. It is enough to see a 12-minute shower like KSJC's
  `RAB32E46`.
- **Retention: 18 months**, the same as `hourly_actuals`, so the hourly rain graph keeps its radar
  marks in history (`arch/data-pruning.md`).

### 2. A shared runner fills in frames: `RadarHistoryRun` (`:shared`)

It replaces the single now-sample inside `CurrentConditionsRun`, and owns the whole rule.

1. Skip when outside NWS coverage.
2. One `GetCapabilities` call gets the frame times.
3. Take the frames from `max(lastStoredFrame, now − 2 h)` to now, one per 10-min slot.
4. Run one `GetFeatureInfo` per frame (`time=`), 3 at a time, using the existing request and pixel
   parsing (`RadarNowSampler.parse`, `bbox`). Normally that is 1–2 frames per run, at most 12.
5. Write the frames, and update the rain-now store from the newest one so the header dots don't
   change.
6. Logging:
   - Each run logs `RADAR_HISTORY site=… frames=n wet=k span=…` at VERBOSE.
   - A run that finds any echo logs at DEBUG, so wet runs can be queried in `app_logs`.
   - Failures log `RADAR_HISTORY_FAIL`.

The `Host` supplies the last stored frame time for the site and an insert. That is Room on Android
and the desktop DAO on desktop. The runner takes no new trigger and adds no extra cadence.

### 3. Hourly summary (`:shared`)

`RadarRain.hourly(frames)` gives each hour the strongest level seen and the number of wet frames,
with null for an hour that has no frames. `RadarRain.window(frames, start, end)` does the same for
the daily windows: day 8am–8pm and night 8pm–8am, the same windows as `precipDayMm` and
`precipNightMm`.

### 4. Daily history

- New `daily_history` columns *(Claude proposal)*:
  - `radarDayLevel`, `radarNightLevel`: the strongest level seen in each window, null when nothing
    was seen or there were no frames.
  - `radarDayWetMinutes`, `radarNightWetMinutes`: the number of wet frames × 10.
  - `radarDayCorroborated`, `radarNightCorroborated`: whether a station within 25 km reported
    rain in a wet hour (see §5). This flag also only ever moves up.
- They are written for **every source's row at the site**. Radar observes the site, not a provider
  *(Claude proposal)*.
- They are written by the same daily-actuals path as `observedFog*`
  (`DailyActualsAssembler` → `DailyBlendWrite`). The merge only ever moves up: the level never goes
  down and minutes never shrink, because frames older than ~2 h can't be fetched again and a later
  recompute with fewer frames must not erase what was seen. Each change logs
  `DAILY_RADAR date=… src=… day=… night=…`.
- The measured columns (`precipAmountMm`, `precipDayMm`, `precipNightMm`) stay **gauge-only and are
  never touched**.
- Every writer that replaces `daily_history` rows must carry the new columns over, as
  `daily-history-frozen-display-columns` requires for the archived columns. This is checked by the
  existing merge tests.

### 5. What it looks like *(Claude proposal: wording and style are open)*

- **Daily graph, past days and today** (shared `DailyRainLabels`; past days read `daily_history`, so
  panning back shows them for the whole 18 months): the rain label on top of a day's bar, and the
  night label, follow the order measured
  amount ("trace", ".02in") → **radar** → forecast chance %.
  - The wording follows how strong the evidence is, because blue can be virga (Limits):

    | Radar in the window | Station within 25 km reports `RA`/`DZ`/`P0000` within ±1 h | Label |
    |---|---|---|
    | Blue only | no | **"light echo"** (says what radar saw, not that rain fell) |
    | Blue only | yes | **"sprinkles"** |
    | Green or stronger | either | **"rain (radar)"** |

  - The station check runs in the shared summary, so daily history stores both the radar level and
    a `radarCorroborated` flag per window. On 2026-11-29, KSJC's `RAB32E46` would upgrade the 9–10 am
    echo to "sprinkles", and the later hours would read "light echo".
  - Labels are drawn in a separate muted blue so they never look like a gauge "Act" amount.
  - Today it shows once a window has radar rain and no measured rain.
- **Hourly rain graph** (Android `PrecipViewHandler`, desktop rain graph, one shared builder): for
  past hours with radar rain, a short tick along the bottom edge, shaded light blue for sprinkles and
  green for rain. It is not a line and not a bar, so it never looks like a measured amount. The
  "Act" label stays gauge-only. When measured is 0 and radar saw rain, it reads "Act 0 · radar
  sprinkles".
- **Months view (zoom out):** not included. It draws no rain today, only temperatures; adding rain
  there would be a separate change.
- **Day tap / history screens:** wherever the measured day or night rain is listed, add a "Radar"
  line with the wet minutes ("Radar: sprinkles ~40 min").
- Both platforms use the same shared label and tick builders. `activity_settings.xml` and
  `SettingsWindow.kt` are not involved because there is no new setting.

### 6. Docs

- `arch/forecast-and-observation-cadence.md`: the radar sample becomes a frame fill.
- `arch/data-pruning.md`: `radar_frames` retention.
- `arch/daily-history-extremes.md`: the radar columns, and that they are not measured rain.
- `arch/ARCHITECTURE.md`: the shared runner and Host list.

## Tests

1. **Shared unit:**
   - Frame choice: the 2-h cap, 10-min slots, and resuming after the last stored frame.
   - Hourly and window summary, including null for no frames.
   - Label order: measured > radar > chance. A measured trace must still win over radar, so the
     test fails if radar takes precedence.
   - Wording: blue without a station report → "light echo"; blue with KSJC-style `RAB32E46` within
     ±1 h → "sprinkles"; green → "rain (radar)". Built from today's real rows.
   - The `daily_history` merge only moves up.
2. **Ktor pipeline:** `RadarHistoryRun` with a MockEngine serving GetCapabilities and one
   GetFeatureInfo per `time=`, using today's real reply (`86,149,193,255`) and an empty reply.
3. **Integration, real SQLite:**
   - Desktop: `RadarHistoryRun` wired to the desktop host DAO, then a daily recompute. Checks that
     `radar_frames` rows and `daily_history.radarDayLevel` are written and the measured columns are
     unchanged.
   - Android: the same through the Room host (Robolectric).
4. **Migrations:** Room migration test (instrumented) and a desktop migration test, both on real
   SQLite. `MigrationSqliteCompatGuardTest` must stay green.
5. **Render:**
   - Desktop Compose test: a past day with radar-only rain shows "sprinkles", and the hourly graph
     draws ticks.
   - Android RemoteViews/Canvas instrumented test: the same.
6. **Live:** the next sprinkle on desktop and an emulator. Compare `RADAR_HISTORY` / `DAILY_RADAR`
   log lines with screenshots of the daily view and the hourly rain graph.

## Open questions for the user

1. **Wording:** "sprinkles" / "rain (radar)", or another word (e.g. "radar trace")?
2. **Past days, radar versus forecast chance:** when radar saw rain but no gauge measured any,
   should the radar label replace the forecast chance %? Proposed: yes, because what happened beats
   what was predicted.
3. **Which sources:** show radar under every source, or only under NWS? Proposed: every source.
4. **Weak echoes:** blue alone reads "light echo", and becomes "sprinkles" only when a nearby station
   corroborates it (§5; suggested by a side-agent note on 2026-11-29). The alternative is to hide blue
   unless corroborated. That would have dropped most of today's sprinkle, which only KSJC reported,
   at 9:32–9:46.
