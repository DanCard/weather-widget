# Desktop: Show next fetch time (with seconds) in age and header source popups

## User Prompts

1. `I'd like to indicate the next fetch time in one of the existing popups , new pop ups, or all current pop ups.  What do you think?`
2. `proceed, make sure it has seconds`
3. `To clarify, I want seconds included in time to next fetch`

## Evidence

- Verified live `app_logs` in `~/.local/share/weather-widget/weather.db` (`2026-12-06`):
  - `OBS_LOOP_PLAN` at `12:35:56` logged `intervalMin=10 waitSec=599` (exact second-level wait for next observation fetch).
  - `FORECAST_LOOP_SLEEP` at `12:31:57` logged `sleepMin=408 reason=DUE next=GOOGLE_WEATHER`.
- Verified `DaemonRuntime.kt` and `DesktopForecastPlanner.kt`:
  - The observation loop computes exact `waitMs` on every plan (`DesktopFetchStrategy.observationLoopWaitMs`).
  - The forecast loop runs `DesktopForecastPlanner.plan(source, sleepNow)` which has exact `nextDue.atMs` per source plus armed `SourceRetry` deadlines (`earliestSourceRetry`).
  - Desktop already shares small daemon→UI snapshots via atomic write-then-rename files under `~/.cache/weather-widget/` (`DesktopRadarNow` → `radar-now.txt`), avoiding SQLite lock contention.

## Design

### 1. Shared schedule snapshot & second-accurate formatting (`:shared`)

Create `shared/src/main/kotlin/com/weatherwidget/shared/util/FetchScheduleSnapshot.kt`:
- `data class FetchScheduleSnapshot`:
  - `observationNextAtMs: Long?`
  - `observationPaused: Boolean = false`
  - `forecastNextAtMs: Long?`
  - `forecastNextSourceId: String?`
  - `forecastNextBySourceMs: Map<String, Long> = emptyMap()`
  - `updatedAtMs: Long = 0L`
  - Pure `encode()` / `decode(text: String): FetchScheduleSnapshot?` (key=value lines, tolerant of unknown/missing keys).
  - Helper `forecastNextAtFor(sourceId: String): Long?` returning `forecastNextBySourceMs[sourceId] ?: forecastNextAtMs`.
- `object FetchScheduleFormatter`:
  - `formatClockWithSeconds(epochMs: Long, zoneId: ZoneId, locale: Locale): String` → `"12:45:55 pm"`.
  - `formatCountdownWithSeconds(remainingMs: Long): String`:
    - `<= 0L` → `"0s"` (callers render `"due now"` when `remainingMs <= 0L`)
    - `< 60s` → `"42s"`
    - `< 1h` → `"9m 42s"`
    - `>= 1h` → `"6h 34m 26s"`
  - Keeps English prose at the desktop boundary (zero hardcoded prose in `:shared`, honoring `HardcodedUserFacingStringTest`).

### 2. Daemon → UI schedule publication (`:desktop`)

Create `desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopFetchSchedule.kt`:
- `FileFetchScheduleStore(file: File)` mirroring `FileRadarNowStore` (atomic write to `.tmp` + rename, read-merge-write synchronized on the store so observation and forecast loops update their own fields without clobbering each other).
- `DesktopFetchSchedule.store` backed by `~/.cache/weather-widget/fetch-schedule.txt`.
- Wire `DaemonRuntime.kt`:
  - Observation loop writes `observationNextAtMs = planNow + waitMs` (or `observationPaused = true`, `observationNextAtMs = null` when `waitMs == null`) right beside `OBS_LOOP_PLAN`.
  - Forecast loop writes `forecastNextAtMs = sleepNow + sleepMs`, `forecastNextSourceId`, and `forecastNextBySourceMs` (taking the earlier of each source's cadence `nextDue.atMs` and any armed `SourceRetry` time) right beside `FORECAST_LOOP_SLEEP`.

### 3. Desktop hover popups with live 1-second countdown (`:desktop`)

1. **Existing zoomed-in Temperature age hover (`FetchDotAgePopup` in `NowDotStationsPopup.kt`)**:
   - Accept `fetchSchedule: FetchScheduleSnapshot?` (defaulting to reading `DesktopFetchSchedule.store.read()` when opened).
   - While hovered (`hovered.value == TemperatureGraphHover.FETCH_DOT_AGE`), run a 1-second `LaunchedEffect` ticker **inside `FetchDotAgePopup` only** (zero idle CPU when not hovered).
   - Show `Next observation fetch: 12:45:55 pm (in 4m 12s)` right below `Last fetched: … (does not affect this calculation)` (or `due now` when `remainingMs <= 0L`, or `paused` when suspended).
2. **New header source-label hover (`HeaderSourceSchedulePopup` in `NowDotStationsPopup.kt` + `DesktopWidgetHeader.kt` + `DesktopWidgetPopup.kt`)**:
   - Track hover on `header_source_label` via a `MutableState<Boolean>` (`sourceLabelHovered`) passed from `DesktopWidgetPopup` to `WidgetHeader` so moving the pointer over `NWS`/`WAPI` ONLY recomposes the sibling overlay — never `WidgetPopup`, `WidgetHeader`, or the graph.
   - Render `HeaderSourceSchedulePopup` as a non-clickable sibling overlay inside `DesktopWidgetPopup`'s root `Box` (below the header, right-aligned near the source label — never covering the source label so clicking to switch sources keeps working, and never a Compose `Popup` so no pointer-Exit flicker).
   - Runs a 1-second live ticker while hovered and shows both schedules for the displayed source:
     - Source title (`NWS`, `WeatherAPI`, etc.)
     - **Observations**: last fetched time + next fetch time with second-accurate countdown (`12:45:55 pm (in 4m 12s)`).
     - **Forecast**: last fetched time + next fetch time with second-accurate countdown (`7:20:03 pm (in 6h 34m 26s)`).
     - Subtle hint (`Click to switch source`) when multiple sources are enabled.

### 4. Living documentation

- Update `arch/ARCHITECTURE.md` to document `fetch-schedule.txt` (`DesktopFetchSchedule`), the next-fetch line in `FetchDotAgePopup`, and the header source-label hover overlay (`HeaderSourceSchedulePopup`).

## Verification

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/util/FetchScheduleSnapshotTest.kt`:
  - Round-trip `encode()` / `decode()` with observation, per-source forecast map, paused state, and missing/malformed inputs.
  - `FetchScheduleFormatter.formatClockWithSeconds` and `formatCountdownWithSeconds` across seconds-only, minutes+seconds, hours+minutes+seconds, and `<= 0` boundaries.
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopFetchScheduleTest.kt`:
  - `FileFetchScheduleStore` independent `updateObservation` and `updateForecast` merges without clobbering each other across reads/writes.
- `desktop/src/test/kotlin/com/weatherwidget/desktop/NowDotStationsPopupTest.kt`:
  - Formatting of `nextFetchNote` (future countdown with seconds, due now, paused, null) and `HeaderSourceSchedulePopup` content lines.

### New Integration Tests
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopUiTest.kt`:
  - Extend `testHoveringFetchDotAgeShowsExplanationAndYieldsToDot` to supply a `FetchScheduleSnapshot` and assert `Next observation fetch:` displays clock time and second-level countdown.
  - Add `testHoveringHeaderSourceLabelShowsNextFetchSchedule`: hover over `header_source_label` in `WidgetPopup`, assert `header_source_schedule_popup` appears with both observation and forecast next-fetch times including seconds, and disappears on pointer exit.

### Existing Tests Updated
- Existing `DesktopUiTest` and `NowDotStationsPopupTest` cases stay green with optional default parameters.

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Capture live desktop screenshots hovering over both (1) the zoomed-in Temperature age label and (2) the header source label (`WAPI`/`NWS`), verifying accurate live daemon times with seconds, clean positioning, and no clipping or overlap.
