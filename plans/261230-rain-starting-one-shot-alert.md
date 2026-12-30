# One-shot notification when rain starts

Date: 2026-12-30  
Platforms: Android (`:app`) + Desktop (`:desktop`), shared state machine & runner in `:shared`

## User Prompts

1. What do you think about adding an option to get an alert if there is precipitation?
2. Just rain starting.  one shot.
3. proceed

## Goal

Add a second one-shot watch under **Settings → Notifications** on both Android and desktop:
**"Notify once when rain starts"**. When armed, it watches the app's live rain-now inputs (nearest
official station report / last-hour measured rain, NOAA radar mosaic at the site, and Tomorrow.io
5-minute history when Tomorrow.io is the displayed source), sends one notification the next time
rain starts, and automatically clears itself.

## Evidence & Existing Architecture

- **Existing notification plumbing:** `DominantTempWatch` (`:shared`), `DominantTempChangeNotifier`
  / `DominantTempWatchPreferences` (`:app`), and `DominantTempWatchStore` / `notifyDesktop`
  (`:desktop`) already provide:
  - Settings → Notifications UI on both platforms (`activity_settings.xml` + `SettingsActivity.kt`
    with `POST_NOTIFICATIONS` permission handling and live `SharedPreferences` un-check listener;
    `SettingsWindow.kt` with a separate JSON file store so Settings auto-save cannot resurrect a
    fired watch).
  - Android notification channels with custom Ogg audio (`app/src/main/res/raw/temperature_change.ogg`)
    and desktop `notify-send` + `pw-play`/`paplay` audio playback
    (`desktop/src/main/resources/sounds/temperature_change.ogg`), generated via
    `~/projects/phone-sounds/makevoice.sh`.
- **Existing live rain detection:** `RainNow.resolve(...)` (`:shared`) already combines:
  1. Nearest official station's newest report (`NWS` / `METAR`, ≤ 25 km, ≤ 75 min): falling rain
     (`-RA`/`DZ`/`RA`/`+RA`/`TSRA`) or measured last-hour amount > trace.
  2. NOAA radar mosaic (`RadarNowSample`, strongest echo within ±2 km, ≤ 25 min old): blue
     (`RADAR_TRACE`), teal/green/yellow (`RAINING`), orange/red/magenta (`HEAVY`).
  3. Tomorrow.io 5-minute history (≤ 30 min), only when Tomorrow.io is the displayed source.
- **Radar refresh timing:**
  - Regular observation fetches run radar sampling asynchronously in `deferredEnrichments` /
    `launchPostPublishEnrichments` *after* actual-temp publish (`plans/261218-desktop-fast-actual-temp-after-resume.md`).
  - `RadarWatch` polls NOAA radar every 5 minutes while the screen is on and an echo is within
    10 km (`UiTickWorker` on Android, 60-second presence loop in `DaemonRuntime` on desktop).
  - `UserRadarRefresh` refreshes radar on manual Refresh taps.
- **Screen-off observation cadence:** `CurrentTempCadence` already takes `watchArmed: Boolean`
  (30 min charging screen-off instead of 60 min; 45 min battery ≥ 70% screen-off instead of paused)
  so a one-shot notification can fire while the screen is off without adding a new polling loop.
- **Localization parity:** `LocaleResourceParityTest` enforces all 20 Android resource folders
  (`values/` + 19 translations).

## Design

### 1. Qualifying "rain" threshold (`RainNow.Level >= LIGHT`)

Reuse `RainNow.resolve(...)` directly, requiring **`verdict.level >= RainNow.Level.LIGHT`**:

- **Triggers on:**
  - Nearest official station reporting drizzle, light rain (`-RA`), rain (`RA`), heavy rain /
    thunderstorm (`+RA`/`TSRA`), or a measurable last-hour gauge reading above trace (`LIGHT` /
    `RAINING` / `HEAVY`).
  - NOAA radar echo at the site that is **teal/green or stronger** (`RAINING` / `HEAVY`).
  - Tomorrow.io 5-minute drizzle, rain, or heavy rain (`LIGHT` / `RAINING` / `HEAVY`) when
    Tomorrow.io is the displayed source.
- **Does NOT trigger on:**
  - **`RainNow.Level.RADAR_TRACE` alone** (weak blue radar pixel with no station or Tomorrow.io
    agreement), which is frequently virga or ground clutter (e.g., 2026-11-30 blue echo while KNUQ
    reported dry). If a station or Tomorrow.io also sees rain, `RainNow.resolve` elevates the level
    to `LIGHT`+ and it triggers.

### 2. State machine: dry-to-wet transition (`waitingForDry`)

Modelled directly on `DominantTempWatch`, pure and platform-free in `:shared`:

```kotlin
data class RainStartWatchState(
    val armed: Boolean = false,
    /**
     * True when the watch was armed while rain was already falling (or before arm-time priming
     * could confirm dry conditions). The watch waits for a dry evaluation to clear this flag
     * before firing on the next rain start.
     */
    val waitingForDry: Boolean = false,
)
```

Transitions:

1. **User arms the switch:** persist `armed = true, waitingForDry = false`, then immediately call
   `RainStartWatchRunner.primeOnArm(lat, lon)` against the current cached observations + radar
   (same pattern as `DominantTempWatch.primeBaseline`):
   - If currently **dry** (`level == null || level == RADAR_TRACE`): keep `waitingForDry = false`
     (ready to fire on the first qualifying rain reading). Log `baseline dry origin=arm`.
   - If currently **already raining** (`level >= LIGHT`): save `waitingForDry = true` so arming
     during a shower (or while a 40-minute-old `-RA` station report is still on screen) does not
     immediately fire on the next poll for the ongoing rain. Log `baseline already_raining ... origin=arm`.
2. **Subsequent evaluation (`RainStartWatch.evaluate(state, verdict, strings)`):**
   - `!state.armed` → `Idle` (zero DB/file work when checked via runner's fast `isArmed()` guard).
   - `state.waitingForDry`:
     - still raining (`level >= LIGHT`) → `Hold("already_raining")`.
     - now dry (`level == null || level == RADAR_TRACE`) → `DrySeen(state.copy(waitingForDry = false))`
       (persist cleared flag, keep waiting).
   - `!state.waitingForDry`:
     - dry (`level == null`) → `Hold("dry")`.
     - trace only (`level == RADAR_TRACE`) → `Hold("radar_trace")`.
     - raining (`level >= LIGHT`) → `Fire(title, body, RainStartWatchState.DISARMED)`.
3. **One-shot guarantee:** `RainStartWatchRunner` **persists `DISARMED` BEFORE calling `notifyUser`**
   so a failed or permission-blocked notification never leaves the watch armed to spam on later
   polls.

### 3. Notification copy & audio

- **Title:** `Rain starting`
- **Intensity labels:** `Light rain` (`LIGHT`), `Rain` (`RAINING`), `Heavy rain` (`HEAVY`)
- **Body** names the decisive input (station preferred on tie with radar, else radar, else
  Tomorrow.io — station callsign uppercased like `DominantTempWatch`):
  - Station: `"%1$s at %2$s"` → e.g. `"Light rain at KNUQ"`, `"Rain at KNUQ"`
  - Radar: `"%1$s on radar"` → e.g. `"Rain on radar"`, `"Heavy rain on radar"`
  - Tomorrow.io: `"%1$s (Tomorrow.io)"` → e.g. `"Rain (Tomorrow.io)"`
- **Custom sound:** generate `rain_starting.ogg` with
  `~/projects/phone-sounds/makevoice.sh "rain starting" --notif-only --make-only` and bundle in both
  `app/src/main/res/raw/rain_starting.ogg` and `desktop/src/main/resources/sounds/rain_starting.ogg`
  (matching `temperature_change.ogg` from `plans/261112-temperature-change-notification-sound.md`).
  - Android: dedicated `NotificationChannel("rain_start_v1", ...)` with `rain_starting.ogg`,
    small icon `R.drawable.ic_weather_rain_now_10`, tap opens `MainActivity`.
  - Desktop: `notifyDesktop(summary, body, soundResource = "/sounds/rain_starting.ogg")`.

### 4. Shared runner (`:shared`) & evaluation hook points

To maximize shared code in `:shared` (avoiding duplicated check/prime/log/disarm code across
`:app` and `:desktop`), introduce:

- `shared/src/main/kotlin/com/weatherwidget/shared/notify/RainStartWatch.kt` — pure state, strings,
  decision sealed interface, `evaluate`, `primeOnArm`, and body formatting.
- `shared/src/main/kotlin/com/weatherwidget/shared/notify/RainStartWatchRunner.kt` — shared runner
  owning `LOG_TAG = "RAIN_START_WATCH"`, fast `!host.loadState().armed` early exit, `primeOnArm`,
  `check`, disarm-before-notify ordering, and structured `app_logs` lines (`baseline`, `hold`,
  `dry_seen`, `fired`), with a minimal `RainStartWatchRunner.Host` interface.

**Hook points** (every path where fresh station observations, Tomorrow.io 5-min data, or fresh
radar samples arrive — all cost a single boolean read when disarmed):

| Platform | Hook point | Origin |
|---|---|---|
| Android | `WeatherWidgetWorker.handleCurrentTempOnlyWork` (after observations) | `current_temp_only` |
| Android | `WeatherWidgetWorker.handleCurrentTempOnlyWork` (after `deferredEnrichments` radar) | `current_temp_enrichment` |
| Android | `FullSyncPipeline` (after actuals stage) | `full_sync` |
| Android | `UiTick.run` (when `radarWatchTick` returns non-null) | `radar_watch` |
| Android | `AndroidUserRadarRefresh` (when manual radar refresh completes) | `user_radar` |
| Desktop | `DaemonRuntime` observation pulls (launch, catch-up, obs loop, fetch request) | `launch` / `catchup` / `obs_loop` / request reason |
| Desktop | `DaemonRuntime.launchPostPublishEnrichments` (after `runEnrichments()` finishes) | `<reason>_enrichment` |
| Desktop | `DaemonRuntime.tickRadarWatch` (when `watch.tick(...)` returns non-null) | `radar_watch` |
| Desktop | `DaemonRuntime` user radar refresh handler | `user_radar` |

### 5. Cadence integration (`watchArmed`)

Any armed one-shot watch keeps the existing screen-off observation cadence active:

- Android: add `WidgetStateManager.hasAnyNotificationWatchArmed()` returning
  `notifyOnDominantTempChange() || notifyOnRainStart()` and pass it to every `watchArmed` site
  (`WeatherWidgetWorker`, `CurrentTempUpdateScheduler`, `OpportunisticUpdateJobService`,
  `AndroidFetchScheduleReader`).
- Desktop: add `anyWatchArmed()` in `DaemonRuntime` returning
  `dominantTempWatchStore.isArmed() || rainStartWatchStore.isArmed()` and pass it to
  `DesktopFetchStrategy.getObservationRefreshDelayMs(..., watchArmed = anyWatchArmed())`.
- No new background schedules, jobs, or wakeups are added.

### 6. Settings UI & Persistence

- **Android:**
  - `RainStartWatchPreferences.kt` in `weather_prefs` (`notify_rain_start`,
    `notify_rain_start_waiting_for_dry`).
  - `WidgetStateManager`: `notifyOnRainStart()`, `setNotifyOnRainStart(Boolean)`,
    `hasAnyNotificationWatchArmed()`.
  - `activity_settings.xml`: add the second toggle row directly below the dominant-temp switch
    inside the existing **Notifications** card.
  - `SettingsActivity.kt`: wire the switch, request `POST_NOTIFICATIONS` on API 33+ when arming,
    call `RainStartNotifier.primeOnArm(...)` on `applicationIoScope`, and update the
    `SharedPreferences` listener + `onResume` sync so the switch clears live if it fires while
    Settings is open.
  - `app/src/main/res/values*/strings.xml`: add the new strings to English and all 19 shipped
    translations (keeping `LocaleResourceParityTest` green).
- **Desktop:**
  - `RainStartWatchStore.kt`: `~/.local/share/weather-widget/rain-start-watch.json` (separate from
    `config.json`, identical rationale to `DominantTempWatchStore`).
  - `SettingsWindow.kt`: add `RainStartNotifyToggle` directly below `DominantTempNotifyToggle`
    inside the **Notifications** card, calling `onRainStartWatchArmed` to prime against the current
    cached snapshot + `DesktopRadarNow.store` in `DesktopUiApplication.kt`.

## Living Documentation Updates

- `arch/ARCHITECTURE.md`: document `RainStartWatch` / `RainStartWatchRunner` in "Shared runners and
  Host contracts".
- `arch/forecast-and-observation-cadence.md`: update the `CurrentTempCadence` table header / prose
  from "dominant-station watch armed" to "one-shot notification watch armed (dominant-station
  temperature or rain starting)" and note arm-time dry/wet priming for `RainStartWatch`.

## Verification Plan

### New Integration Tests
- **`RainStartWatchHostContract` + real-store / real-SQLite integration tests**:
  - `:desktop` (`DesktopRainStartWatchIntegrationTest`): real `DesktopWeatherDatabase` +
    `DesktopWeatherDao` + `FileRadarNowStore` + `RainStartWatchStore` wired into
    `RainStartWatchRunner` — verifies dry arm → wet station / green radar insertion → fires once,
    persists disarmed JSON, logs `RAIN_START_WATCH fired`, and does not re-fire on a second check;
    also verifies already-raining arm → holds while raining → dry reading clears `waitingForDry` →
    next rain fires.
  - `:app` (`RainStartNotifierRoboTest` / Room integration): real Robolectric `SharedPreferences` +
    in-memory Room `WeatherDatabase` + `AndroidRadarNowStore` wired into `RainStartNotifier` —
    verifies `primeOnArm`, dry → wet fire, channel `rain_start_v1` + `rain_starting` sound URI
    registration, and disarm-before-notify even when `POST_NOTIFICATIONS` is denied.

### New Unit / UI Tests
- **`:shared` (`RainStartWatchTest` + `RainStartWatchRunnerTest`)**:
  - Disarmed → `Idle`.
  - Armed & dry → `Hold("dry")`.
  - Armed & `RADAR_TRACE` (blue radar only) → `Hold("radar_trace")`.
  - Armed & station light rain / rain / heavy rain / hourly gauge amount → `Fire` with uppercased
    station callsign (`"Light rain at KNUQ"`, `"Rain at KNUQ"`, `"Heavy rain at KNUQ"`) and disarmed
    state.
  - Armed & green/yellow/red radar → `Fire` (`"Rain on radar"`, `"Heavy rain on radar"`).
  - Armed & Tomorrow.io drizzle/rain/heavy (when Tomorrow.io displayed) → `Fire`
    (`"Rain (Tomorrow.io)"`).
  - Both station + radar wet → station attribution wins on equal/stronger intensity; stronger radar
    wins if radar is heavier than station.
  - `primeOnArm` when dry → `waitingForDry = false`; `primeOnArm` when already raining →
    `waitingForDry = true`; `primeOnArm` when only `RADAR_TRACE` → `waitingForDry = false`.
  - `waitingForDry = true`: still raining → `Hold("already_raining")`; becomes dry or `RADAR_TRACE`
    → `DrySeen(waitingForDry = false)`; next rain → `Fire`.
  - Re-evaluating returned `Fire.state` on same wet verdict → `Idle` (one-shot).
  - `RainStartWatchRunner`: does not call `resolveRainVerdict` when disarmed; saves disarmed state
    before invoking `notifyUser` even if `notifyUser` throws.
- **`:desktop` (`RainStartWatchStoreTest`)**:
  - Round-trip for armed + `waitingForDry`; missing or corrupt JSON reads as disarmed; `setArmed`
    resets `waitingForDry`.

### Existing Tests Updated
- **`app/src/test/java/com/weatherwidget/ui/SettingsActivityRobolectricTest.kt`**: add cases for
  `notify_rain_start_switch` (default off, arm/disarm, live un-check when disarmed externally).
- **`desktop/src/test/kotlin/com/weatherwidget/desktop/SettingsWindowTest.kt`** (if present) or
  desktop settings coverage for `notify_rain_start_switch`.
- **`app/src/test/java/com/weatherwidget/util/LocaleResourceParityTest.kt`** (existing guard): must
  pass with all 20 resource files updated.
- **`desktop/src/test/kotlin/com/weatherwidget/desktop/CrossPlatformDuplicateLogTagsTest.kt`** &
  **`CrossPlatformDuplicateNamesTest.kt`**: must pass without new exceptions (tag lives in
  `:shared` `RainStartWatchRunner.LOG_TAG`).

### End-of-Task Gate & Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Desktop runtime check: open Settings → Notifications, toggle "Notify once when rain starts",
  verify `~/.local/share/weather-widget/rain-start-watch.json` and `RAIN_START_WATCH` in `app_logs`,
  and verify `rain_starting.ogg` audio playback + `notify-send`.
- Android emulator/device check: open Settings → Notifications, confirm toggle renders cleanly and
  persists, verify `rain_start_v1` channel registration and `RAIN_START_WATCH` logs via `adb logcat`.
