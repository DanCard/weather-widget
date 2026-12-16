# Session Summary: Desktop Hourly Temperature Actuals Frozen After Wake From Sleep

## User Prompts

1. `Desktop: when waking from sleep hourly graph slow to update`
2. `Desktop: when waking from sleep hourly temperate graph actuals slow to update`
3. `implement fix`
4. `Is there a way to get an interrupt or a message from the system on resume?  Would that help?`
5. `write session summary to summaries/ dir`
6. `just resumed.  Widget resumed faster.  Do you want to review the logs and tell me what you think?`
7. `sounds good`

## Root Cause

Evidence from `autostart-20261215-092927.log`, `weather.db` (`app_logs`), and `journalctl` (`systemd-suspend.service`) across resumes on 2026-12-15:

| Wake (`logind`) | Obs fetched & loaded in UI | `AnchorDiag` right after reload | Graph actuals caught up | Frozen time *after* data was in UI |
|---|---|---|---|---|
| `10:46:13` | `10:46:23` (`+10 s`, NWS `0.8 s`) | `transitionMs=10:35 lastActualMs=10:00 offsetMin=35 fetchDotX=null` | `10:47:37` (`+84 s`) | **73 s** |
| `11:21:09` | `11:21:19` (`+10 s`, NWS `0.9 s`) | `transitionMs=11:15 lastActualMs=10:44 offsetMin=31 fetchDotX=null` | `11:22:54` (`+105 s`) | **95 s** |
| `14:07:32` | `14:08:04` (`+32 s`, NWS `22.5 s`*) | `transitionMs=13:55 lastActualMs=13:35 offsetMin=20 fetchDotX=null` | Closed at `14:09:12` (`+100 s`); reopened `14:09:29` with same `obsCount=10965` → `offsetMin=0 fetchDotX=764` | **68 s+** (would have stayed frozen until ~`14:09:15`) |

\* At `14:07:41`, `api.weather.gov/points/37.4166014,-122.0888722` also hit a 15 s socket timeout before succeeding on retry (`DesktopWeatherService.fetchNwsObservationsOnly` requests `/points/` on each obs refresh even though stations are cached 24 h).

Two compounding mechanisms caused the freeze:

1. **Frozen monotonic `STATUS_TICK_MS` clock in the UI (`DesktopUiApplication.kt`)**: `nowMs` (passed as `clockMs` into `PopupWindowHost` → `WidgetPopup` → `TemperatureGraph`) was updated only by a `LaunchedEffect(Unit)` sleeping `delay(STATUS_TICK_MS - ...)` (`120_000L` ms). Because `kotlinx.coroutines.delay()` runs on `CLOCK_MONOTONIC` (which freezes during suspend), waking from sleep left up to 2 minutes remaining on the timer. Neither `reloadCachedForecast` / `publishIfCurrent` nor the 30 s `UI_FALLBACK_TICK_MS` resume detector updated `nowMs`. When fresh observations arrived, `TemperatureGraph` recomposed with the new `observations` (updating the header and dominant-station label) **and the pre-sleep `nowMs`**, causing `ActualTemperatureSeriesBuilder.build(..., now = preSleepNow)` to clip the actuals line at the pre-sleep time and hide the fetch dot (`fetchDotX = null`).
2. **Daemon resume interrupt not forwarded until network catch-up (`DaemonRuntime.kt`)**: The daemon already received `logind`'s `PrepareForSleep (false)` signal within milliseconds of thaw (`14:07:32.552`), but waited for the resume/network hold-off (8.5–25 s) before refreshing local `current_status`/panel markup or notifying the UI.
3. **Uncached NWS `/points/` lookup on every observation refresh (`DesktopWeatherService.kt`, `NwsObservationSource.kt`)**: Verified on two consecutive resumes (`14:07:41` timed out at `15.05 s`; `17:35:34` stalled `15.6 s` before all 5 stations answered in `1.85 s`). Even though `station_cache` already held a valid 24-hour station list, the cache key hashed `observationStationsUrl`, forcing a blocking `GET api.weather.gov/points/{lat},{lon}` on every observation refresh.

## Summary of Changes

1. **[DesktopProcess.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopProcess.kt)**:
   - Added `DesktopStatusClock` to track `STATUS_TICK_MS` wall-clock boundaries, advance `nowMs` on reload/wake/resume, and detect when a monotonic `delay()` missed its scheduled boundary (or stepped backward past one full period) so the ticker restarts and re-locks to the next even-minute boundary with zero extra idle wakeups.
   - Added `notifyWake()` helper forwarding `pushWake()` over `ui-notify.sock`.
2. **[UiNotifyChannel.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/UiNotifyChannel.kt)**:
   - Added `WAKE_BYTE` (`'W'`), `UiNotifyServer.pushWake()`, and `UiNotifyClient(..., onWake = ...)` so a wake signal updates the UI clock and status readout without triggering a redundant full observation-table reload.
3. **[DaemonRuntime.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/DaemonRuntime.kt)**:
   - Updated `kickResumeRefresh` to immediately refresh local `current_status`/panel markup (no network) and call `notifyWake()` upon receiving `logind` `PrepareForSleep (false)` or a heartbeat suspend jump.
4. **[DesktopUiApplication.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopUiApplication.kt)**:
   - Hoisted `nowMs` alongside `DesktopStatusClock` and `clockResyncEpoch`, calling `syncUiClock()` on `UiNotifyClient.onWake`, `publishIfCurrent`, `reloadCachedForecast`, synchronous source-switch cache swaps, initial cache load, and resume/missed-boundary ticks in the `UI_FALLBACK_TICK_MS` loop.
   - Keyed the `STATUS_TICK_MS` `LaunchedEffect` on `clockResyncEpoch` using `statusClock.scheduleNextDelayMs(...)`, logging `UI clock resynced (...)` only when a missed boundary occurs.
5. **[DesktopStatusClockTest.kt](../desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopStatusClockTest.kt)**:
   - Added unit tests covering boundary alignment, intra-period sync without ticker restart, post-suspend resync, short sleep across a boundary, backward NTP clock steps, and `ActualTemperatureSeriesBuilder` unclipping for the 13:36 → 14:07 wake scenario.
6. **[DesktopStatusClockUiTest.kt](../desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopStatusClockUiTest.kt)**:
   - Added a Compose UI test rendering `TemperatureGraph` to reproduce `fetchDotX == null` under a frozen pre-sleep clock and verify immediate restoration when `DesktopStatusClock.sync` advances `clockMs`.
7. **[UiNotifyChannelTest.kt](../desktop/src/test/kotlin/com/weatherwidget/desktop/UiNotifyChannelTest.kt)**:
   - Added a Unix domain socket integration test verifying `pushWake()` fires `onWake` without triggering a full `push` data reload, while subsequent `pushDataUpdated()` still fires `push`.
8. **[operations.md](../arch/operations.md)**:
   - Documented the daemon's `W` wake byte on `ui-notify.sock` and `DesktopStatusClock` post-resume resync under *Desktop operation*.
9. **[NwsStationDiscovery.kt](../shared/src/main/kotlin/com/weatherwidget/shared/observations/NwsStationDiscovery.kt)**, **[DesktopWeatherDao.kt](../shared/src/main/kotlin/com/weatherwidget/data/local/desktop/DesktopWeatherDao.kt)**, **[DesktopWeatherService.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopWeatherService.kt)**, **[NwsObservationSource.kt](../app/src/main/java/com/weatherwidget/data/repository/NwsObservationSource.kt)**:
   - Consolidated 24-hour NWS station discovery into `:shared` `NwsStationDiscovery`, keyed by `LocationMatch.quantize` (`nws_stations_site_<lat>_<lon>`). Fresh cache hits skip `/points/` and `/stations` completely; expired entries rescue both `/points/` and `/stations` failures (`NWS_STATION_CACHE_STALE`).
   - Added `DesktopWeatherDao.getCachedStationsEntry` (no schema change) and wired both desktop (`station_cache`) and Android (`weather_prefs`) as thin `StationCache` adapters.
10. **[NwsStationDiscoveryTest.kt](../shared/src/test/kotlin/com/weatherwidget/shared/observations/NwsStationDiscoveryTest.kt)**, **[DesktopNwsStationCacheIntegrationTest.kt](../desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopNwsStationCacheIntegrationTest.kt)**, **[NwsObservationSourceTest.kt](../app/src/test/java/com/weatherwidget/data/repository/NwsObservationSourceTest.kt)**:
    - Added pure JVM unit tests, a real SQLite desktop integration test simulating post-wake `restartWithFreshClients`, and Android Robolectric tests verifying `/points/` skip on cache hit and expired-cache rescue on `/points/` failure.
11. **[forecast-and-observation-cadence.md](../arch/forecast-and-observation-cadence.md)**:
    - Documented `NwsStationDiscovery`'s shared 24-hour site-keyed station cache and stale-cache fallback.

## Verification

- Live resume verification (`17:35:25`, `autostart-20261215-142031.log`): `UI clock resynced (socket:wake)` fired `+100 ms` after `resume:logind`, initial wake repaint completed at `+130 ms`, and post-fetch actuals updated `+157 ms` after daemon publish (`offsetMin=0 pixelOffset=0 fetchDotX=480`), eliminating the 73–95 s freeze.
- Full cross-platform gate (`./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`):
  - **7,926 JVM unit tests passed** (3,975 shared, 1,120 desktop, 2,831 Android).
  - **134/134 emulator tests passed** on `Generic_Foldable_API36`; `installDebug` installed on 3 connected devices; dex budget 0 of 32,035 methods over limit.
  - Desktop distributable rebuilt and restarted cleanly (`autostart-20261215-174419.log`): `nws_stations_site_37.417_-122.089` populated in `station_cache` (`2743` bytes), `NWS IDW blend` `totalMs=1712`, `AnchorDiag` `offsetMin=0 pixelOffset=0 fetchDotX=415`.
