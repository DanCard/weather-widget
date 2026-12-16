# Plan: upcoming dense-fog start tag (`Fog 8a`) in the widget header

## User Prompts

1. > What fog level is there currently?  I don't notice any fog.
2. > I wonder if we should indicate somewhere the fog will start at 8 am
3. > I log Fog 8a.  The header info should stop at 8 am
4. > I like Fog 8a.  The header info should stop at 8 am
5. > go
6. > Can you look at desktop header.  Would prefer more space between temperature delta and "Fog 8a"

## Evidence

Live Mountain View database (`~/.local/share/weather-widget/weather.db`) and logs (`autostart-20261215-174419.log`, Pixel 7 Pro `2A191FDH300PPW`), 2026-12-16 ~06:15 PST:

1. **Observed right now (`KNUQ`, 3.8 km):** `05:55` `8SM CLR 03/03` (`FogLevel.HINT` only; clear since `03:35`, after overnight `2.5–6 SM BR` pre-dawn mist). No observed dense fog is active, so `ActiveFogLift.resolve` returns `null` and the header shows nothing.
2. **NWS forecast for today (fetched `06:10:41`):**
   - `03:00–07:00`: `0.29–0.72 mi` (`FogLevel.FOG`)
   - **`08:00`**: **`0.24 mi`** (`< 0.25 mi` → **`FogLevel.DENSE`**)
   - `09:00`: `0.50 mi` (`FogLevel.FOG`)
   - `10:00`: `2.01 mi` (clears)
3. **Resulting UX gap:** On the Daily view, Today's bar draws a 52% alpha dense-fog ellipse (`level=4, vis=0.24, top=48.5°F`), while the sky outside is clear and the header is blank — there is no cue on the Daily view that dense fog isn't forecast to begin until **8 AM** (unlike the hourly graphs, where `HourlyFogBand` places the band over `8a–9a`).

## Design

Keep all decision logic and formatting in `:shared` (`ActiveFogLift` + `HeaderContent`), reusing the existing header slot, cool fog-white styling (`ActiveFogLift.HEADER_COLOR_ARGB`), `HeaderFit` priority, and localized `"Fog"` string (`R.string.source_compare_col_fog`, already translated across all 19 locales).

### 1. Shared upcoming dense-fog resolution (`ActiveFogLift.kt`)

- Add `enum class Kind { LIFT, START }` to `ActiveFogLift` and replace `Lift.clearedAtMs` with `timeMs: Long` + `kind: Kind = Kind.LIFT` (so `Lift` cleanly represents both active lift times and upcoming start times).
- Add `const val UPCOMING_LOOKAHEAD_HOURS: Long = 6L` (matches `OBS_LOOKBACK_MS = 6h`, stays well inside `HeaderContent.nowRowsWindowMs` `+9 h` so panned hourly views stay consistent, and avoids announcing next-morning fog from the prior evening).
- Update `ActiveFogLift.resolve(observations, hourly, displaySourceId, nowMs, zone)`:
  1. **Active observed dense fog (Priority 1, unchanged):** Check `activeObservedDense(observations, displaySourceId, nowMs)`. If non-null, return `forecastLiftTimeMs(...)?.let { Lift(timeMs = it, visibilityMi = active.second, stationId = active.first, kind = Kind.LIFT) }` — never fall through to `START` while dense fog is already observed.
  2. **Upcoming forecast dense fog (Priority 2, new):** When observed dense fog is **not** active, call `upcomingDenseStart(hourly, displaySourceId, nowMs, zone)`:
     - Filter `hourly` strictly to `displaySourceId` (no cross-source leakage), deduplicate by `dateTime`, sort chronologically.
     - **Stop-at-start guard:** If the current hour (`currentHourMs`) itself is already `>= FogLevel.DENSE`, **or** walking backward from `currentHourMs` across an uninterrupted `>= FogLevel.FOG` run hits an earlier `>= FogLevel.DENSE` hour, return `null`. This guarantees:
       - `Fog 8a` **stops at 8:00 AM** even when the forecast has a multi-hour dense block (`08:00` + `09:00`) — it never jumps to `Fog 9a`.
       - A morning whose observed dense fog just cleared during a momentary dip (`07:00 DENSE → 08:00 0.31 mi FOG → 09:00 DENSE`) does not falsely announce `Fog 9a`.
     - Otherwise, find the earliest hour strictly ahead of `currentHourMs` within `UPCOMING_LOOKAHEAD_HOURS` (`(currentHourMs + HOUR_MS)..(currentHourMs + UPCOMING_LOOKAHEAD_HOURS * HOUR_MS)`) whose `ForecastMorningFog.hourFog` is **`>= FogLevel.DENSE`**.
     - Return `Lift(timeMs = hour.dateTime, visibilityMi = fog.second, stationId = null, kind = Kind.START)`.
- Update `ActiveFogLift.formatHeaderLabel`:
  - Accept `fogLiftWord: String` and `fogStartWord: String` (or keep `fogWord: String` + `fogStartWord: String = fogWord` for ergonomic callers):
    - `Kind.LIFT` → `"$fogWord ${formatCompactTime(lift.timeMs, ...)}"` → `"Fog lift 11a"` / `"Fog lift 11:00"`
    - `Kind.START` → `"$fogStartWord ${formatCompactTime(lift.timeMs, ...)}"` → `"Fog 8a"` / `"Fog 08:00"`

### 2. Shared header wiring (`HeaderContent.kt`)

- Add optional `fogStartWord: String? = null` to `HeaderContent.build(...)`.
- Resolve `fogLiftText` using `fogWord` when `activeFogLift.kind == Kind.LIFT` and `fogStartWord` when `Kind.START` (returning `null` if the matching prefix is null/blank).
- `HeaderFit`, `HEADER_CONTENT` logging (`fog=Fog 8a`), font size, color, and responsive width drop behavior work unchanged.

### 3. Platform shells (`:app` and `:desktop`)

- **Desktop (`DesktopWidgetHeader.kt`):** pass `fogStartWord = "Fog"` alongside `fogWord = "Fog lift"` to `HeaderContent.build(...)`. Give the fog tag its own scaled leading margin (`FOG_LIFT_MARGIN_DP = 10f * scale`, up from `DELTA_MARGIN_DP = 2f`) in both `HeaderFit.Measured` and layout padding so `Fog 8a` / `Fog lift 11a` has clean separation from the temperature delta.
- **Android (`DailyHeaderResolver.kt`, `TemperatureHeaderStateBuilder.kt`, `TemperatureStateResolver.kt`, `PrecipViewHandler.kt`, `CloudCoverViewHandler.kt`, `FullscreenWidgetActivity.kt`):**
  - Pass `fogStartWord = context.getString(R.string.source_compare_col_fog)` alongside `fogWord = context.getString(R.string.header_fog_word)`.
  - In `TemperatureStateResolver`, `PrecipViewHandler`, and `CloudCoverViewHandler`, pass `(currentTempHourlyForecasts + hourlyForecasts).map(HourlyForecastEntity::toHourlyForecast)` to `AndroidActiveFogLift.resolve` so panning an hourly graph away from `now` keeps the header's `Fog 8a` / `Fog lift 11a` tag consistent with the Daily view (matching the header rain % rule).
- No database migrations, no new string resources (all 19 locales already translate `source_compare_col_fog` as `"Fog"`).

### 4. Living documentation

- Update [arch/ARCHITECTURE.md](file:///home/dcar/projects/weather-widget/arch/ARCHITECTURE.md) in the `ActiveFogLift` bullet to document the upcoming `Fog 8a` onset tag (within 6 h ahead, stops at the onset hour, dense-only, displayed source only).

## Verification & Testing

### New Unit / UI Tests
- `ActiveFogLiftTest` (`:shared`):
  - Live Dec 16 NWS scenario (`03:00–07:00` FOG, `08:00` `0.24 mi` DENSE, `09:00` FOG, `10:00` clear, KNUQ `8SM CLR`): returns `Kind.START` at `08:00` (`"Fog 8a"` / `"Fog 08:00"`) at `06:16` and `07:59`, and returns `null` at `08:00` and `08:05`.
  - Multi-hour dense block (`08:00` + `09:00` DENSE, clear observed): shows `"Fog 8a"` at `07:30`, stops (`null`) at `08:00` and `08:30` (never flips to `"Fog 9a"`).
  - Non-dense forecast (`0.40 mi` FOG only, never `< 0.25 mi`): returns `null`.
  - Beyond `UPCOMING_LOOKAHEAD_HOURS` (dense fog at `08:00`, `now = 01:30`, > 6 h away): returns `null`; at `02:00` (6 h away): returns `"Fog 8a"`.
  - Observed dense fog active + displayed source missed current fog but forecasts dense fog later: returns `null` (never emits `Kind.START` while already in observed dense fog).
  - Strict displayed-source isolation for `Kind.START` (Google Weather does not pick up NWS's `08:00` dense hour).
  - Active observed dense fog takes precedence over upcoming dense hours (`Kind.LIFT` → `"Fog lift 11a"`).
- `HeaderContentTest` (`:shared`):
  - Verify `Kind.START` formats with `fogStartWord` (`"Fog 8a"`) and logs `fog=Fog 8a` in `HEADER_CONTENT`, while `Kind.LIFT` keeps `fogWord` (`"Fog lift 11a"`).

### New Integration Tests
- `DesktopWidgetHeader` / Compose header test (`:desktop`) or Android Robolectric `DailyHeaderResolverTest` (`:app`) exercising the real `ActiveFogLift.resolve` → `HeaderContent.build` → header render pipeline for an upcoming `08:00` dense-fog NWS snapshot before and at `08:00`, verifying `"Fog 8a"` appears before `08:00` and disappears at `08:00`.

### Existing Tests Updated
- `ActiveFogLiftTest` (`:shared`): update `.clearedAtMs` references to `.timeMs` (and assert `kind == ActiveFogLift.Kind.LIFT`).

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live on the desktop app and Android emulator/device (before 08:00 PST if still before 8 AM, or via simulated time/snapshot) that NWS shows **`Fog 8a`** in the Daily & Hourly headers while Google Weather / Open-Meteo / etc. stay blank.
