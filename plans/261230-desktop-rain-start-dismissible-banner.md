# Dismissible rain-starting banner on the desktop widget

Date: 2026-12-30  
Platforms: Desktop (`:desktop`), shared detail formatting in `:shared`

## User Prompts

1. The desktop notification for rain started fired, but I didn't see it.
2. How about display a banner on desktop widget display, that needs to be dismissed?  Banner should have details of the precipitation detection.
3. go

## Evidence & Root Cause

- On 2026-12-30 at `13:01:23`, desktop sent `Rain starting — Light rain at KNUQ` via `notify-send -u normal` + `pw-play`. `xfce4-notifyd` received and logged it (`~/.cache/xfce4/notifyd/log.sqlite`), but `/expire-timeout = 8` auto-dismissed the system popup after 8 seconds, so looking away briefly meant missing it completely.
- Desktop's widget popup (`DesktopWidgetPopup.kt`) is the primary always-available surface where the user checks weather, and it runs in a separate UI process from the background daemon (`DaemonRuntime.kt`).

## Goal

When the one-shot rain-starting alert fires on desktop, persist a **dismissible banner** displayed at the top of the desktop widget popup (below the header, above the graph) with details of what triggered the precipitation detection. The banner stays visible across views and popup opens/closes until the user explicitly clicks **Dismiss** (in addition to playing `rain_starting.ogg` and sending the `notify-send` notification).

## Design

### 1. Shared detection details (`:shared`)

Extend `RainStartWatchDecision.Fire` in `shared/src/main/kotlin/com/weatherwidget/shared/notify/RainStartWatch.kt` with a `details: String` field built by `RainStartWatch.formatDetails(verdict)`:

- **Station part** (when `verdict.stationReading != null`):
  - If actively falling (`RainNow.stationFallingLevel != null`): e.g. `KNUQ (3.8 km): -RA` (raw METAR present-weather tokens when available, else condition text).
  - If dry while radar/Tomorrow.io triggered: `KNUQ (3.8 km): dry`.
- **Radar part** (when `verdict.radarSample != null`):
  - Echo present: e.g. `Radar: raining (6 drops)` / `Radar: heavy (14 drops)` / `Radar: trace (1 drop)` (using `verdict.radar` + `verdict.radarDrops`).
  - Clear radar: `Radar: clear`.
- **Tomorrow.io part** (when `verdict.tomorrowReading != null` and `verdict.tomorrow != null`):
  - e.g. `Tomorrow.io: Rain`.
- Joined cleanly with ` · `, e.g.:
  - `KNUQ (3.8 km): -RA · Radar: clear`
  - `Radar: raining (6 drops) · KNUQ (3.8 km): dry`
  - `KNUQ (3.8 km): RA · Radar: raining (10 drops)`

Update `RainStartWatchRunner.Host.notifyUser` (or pass `decision` / `details` alongside `title`, `body`, `level`, `nowMs`) so desktop's host receives the structured detection details and timestamp cleanly without re-implementing `RainNow` inspection.

### 2. Cross-process banner persistence (`:desktop`)

Add `RainStartBanner` and `RainStartBannerStore` in `desktop/src/main/kotlin/com/weatherwidget/desktop/RainStartWatchStore.kt`:

- File: `~/.local/share/weather-widget/rain-start-banner.json` (atomic write-then-rename; corrupt/missing reads as `null`).
- Fields:
  - `title: String` (e.g. `"Rain starting"`)
  - `body: String` (e.g. `"Light rain at KNUQ"`)
  - `details: String` (e.g. `"KNUQ (3.8 km): -RA · Radar: clear"`)
  - `detectedAtMs: Long` (epoch ms when the alert fired, formatted in local time on the banner, e.g. `1:05 PM`)
- **Daemon (`DaemonRuntime.kt`):**
  - When `RainStartWatchRunner` fires, `DesktopRainStartWatchHost` writes `rain-start-banner.json` via `RainStartBannerStore.save(...)`, sends `notify-send` + `rain_starting.ogg`, and triggers `notifyDataUpdated()` so an already-open desktop widget UI immediately shows the banner.
- **UI (`DesktopUiApplication.kt` + `DesktopWidgetPopup.kt`):**
  - Loads `rainStartBanner` from `RainStartBannerStore.load()` on startup, whenever `dataUpdateCount` increments, and whenever the popup becomes visible.
  - Passes `rainStartBanner` and `onDismissRainStartBanner` into `DesktopWidgetPopup` (which clears `rain-start-banner.json`, sets local state to `null`, and logs `RAIN_START_WATCH banner_dismissed`).

### 3. Banner UI (`DesktopWidgetPopup.kt`)

Rendered inside `DesktopWidgetPopup`'s main `Column` directly below `WidgetHeader` (above the graph `Box`), so it is visible on every view (Daily, Hourly, Months) without covering graph labels:

- Compact dark-blue surface card with subtle rain-blue border and a small raindrop accent icon.
- Line 1: **`Rain starting · Light rain at KNUQ`** + muted local time (`1:05 PM`).
- Line 2: Detection details (`KNUQ (3.8 km): -RA · Radar: clear`).
- Right-aligned **Dismiss** button (`testTag = "rain_start_banner_dismiss"`, banner container `testTag = "rain_start_banner"`).

## Living Documentation Updates

- `arch/ARCHITECTURE.md`: note that on desktop, a fired `RainStartWatch` alert also persists a dismissible banner (`rain-start-banner.json`) shown at the top of the desktop widget popup with precipitation detection details until dismissed.

## Verification Plan

### New Integration Tests
- **`DesktopRainStartWatchHostContractTest` / `RainStartWatchStoreTest`**: verify that firing `RainStartWatchRunner` through `DesktopRainStartWatchHost` writes `rain-start-banner.json` with the expected title, body, details, and timestamp, and that `clear()` removes it.

### New Unit / UI Tests
- **`:shared` (`RainStartWatchTest`)**: verify `RainStartWatch.formatDetails` for station-only falling rain, radar-only with dry station, station + radar both wet, and Tomorrow.io 5-minute rain.
- **`:desktop` (`RainStartWatchStoreTest`)**: `RainStartBannerStore` round-trip, missing/corrupt file returns `null`, and `clear()` deletes the file.
- **`:desktop` (`DesktopRainStartBannerTest`, Compose UI test)**: render `DesktopWidgetPopup` (or the banner composable) with a `RainStartBanner`, verify title, body, detection details, and time are displayed, click `rain_start_banner_dismiss`, and verify the dismiss callback fires and the banner disappears.

### Existing Tests Updated
- Update `RainStartWatchRunner.Host.notifyUser` callers/mocks in `RainStartWatchTest`, `AndroidRainStartWatchHostContractTest`, `DesktopRainStartWatchHostContractTest`, `RainStartNotifier`, and `RainStartWatchStoreTest`.

### End-of-Task Gate & Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh` (or `:shared:test :desktop:test` + full gate).
- Runtime check on desktop: seed a test `rain-start-banner.json`, verify the banner renders cleanly in the live desktop widget window, click Dismiss, and confirm `rain-start-banner.json` is removed.
