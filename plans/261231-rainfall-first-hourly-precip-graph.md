# Rainfall-First Hourly Precipitation Graph (Radar Intensity, Station Spans & Deprioritized Rain Chance)

## User Prompts

1. `Desktop: wapi missing data for saturday`
2. `When was last fetch of forecast?  Has it tried to refresh lately?  It should have tried.`
3. `yes`
4. `go`
5. `commit and push`
6. `I'm interested in knowing the different time spans that it rained today`
7. `How can we graph this as actuals on hourly rain chance graph?`
8. `Would be nice if we could convey below info: Radar echo 12:12–1:08 PM (moderate green 12:21, light-moderate (peak ~12:20 – 12:35 PM) | 12:31, tapering trace 12:43–1:08 PM); KNUQ -RA 12:35–12:55 PM (dry by 1:15 PM, 0.01" in the hour ending 1:55 PM).`
9. `How about if we deprioritized rain chance in favor of rich info about rain fall, amounts, and what radar said?`
10. `Lets go with your recommendations`
11. `go`
12. `can you make sure desktop builds?`
13. `Desktop: hourly rain chance graph: what does the bar at bottom after the now line indicate?`
14. `Should there be hover text that explains this?`
15. `yes`
16. `Popup text seems to get cutoff by end of window.  Implement line wrap?`
17. `Should popup text work on android when in full screen?`
18. `android: horizontal scroll on hourly rain chance graph, jitery, not smooth`

## Problem & Verified Data

Today (**Thu 2026-12-31**, Mountain View `37.417,-122.089`), `~/.local/share/weather-widget/weather.db` already stores rich observed and forecast rainfall data across every component:
- **Hourly forecast amounts (`hourly_forecasts.precipAmountMm`):** 100% populated across all 7 real providers (`NWS`, `OPEN_METEO`, `WEATHER_API`, `GOOGLE_WEATHER`, `OPEN_WEATHER_MAP`, `TOMORROW_IO`, `SILURIAN`).
- **10-min NOAA radar history (`radar_frames`):** 65 frames today capturing exact shower ramp-ups, peaks, and tapers (e.g. `12:12` trace → `12:21` mod green → `12:31` lt-mod → `12:43–1:08` tapering trace → dry `1:26p`; `9:05a` heavy yellow peak).
- **Official station ground truth (`observations`):** `KNUQ` (3.8 km), `KPAO` (6.1 km), `KSJC` (15.9 km) with METAR present-weather spans (`-RA`, `+RA`, `+TSRA`), first dry report times (`dry 1:15p`), and hourly gauge tips (`0.01"` hr ending `1:55p`), plus `TOMORROW_IO_5M_HISTORY` filling radar sleep gaps (`05:48–07:25a`).

Currently, the hourly precipitation graph gives ~80% of the canvas to the forecast rain-chance (`%`) curve and `%` labels — even in the **past**, where probability is stale history — while squishing radar into 6–11 dp bottom-edge drops, collapsing the NOAA intensity gradient into 3 coarse levels, omitting hourly forecast/actual amount bars, and hiding station rain spans + dry times completely.

## Design (Maximizing `:shared` Across Android & Desktop)

Flip the visual hierarchy so **observed rainfall, radar intensity, station ground truth, and forecast amounts** are the hero on a shared perceptual intensity Y-axis, and **rain chance (`%`)** becomes a quiet secondary overlay.

### 1. Shared Perceptual Intensity Scale (`shared/src/main/kotlin/com/weatherwidget/shared/graph/RainIntensityScale.kt`)
- Maps both radar intensity (`RainNowDrops.ofRadar` `1..14`) and rainfall rate (`mm/hr`, for forecast hourly amounts, 15-min Nowcast slots, and hourly gauge amounts) onto one shared `0f..1f` perceptual vertical axis (occupying the lower ~`0.78` of `graphHeight`, leaving ~`0.22` headroom for shower callouts and window totals):
  - **Trace / Echo** (`drops 1` or `0.05–0.25 mm/hr`): `~0.14–0.20`
  - **Light** (`drops 2–3` or `0.25–1.0 mm/hr`): `~0.24–0.38`
  - **Light-Moderate** (`drops 4–5` or `1.0–2.5 mm/hr`): `~0.42–0.58`
  - **Moderate** (`drops 6–8` or `2.5–6.0 mm/hr`): `~0.62–0.80`
  - **Heavy** (`drops 9–14` or `≥ 6.0 mm/hr`): `~0.84–1.00`
- Defines 5-tier intensity classification (`enum class Tier { TRACE, LIGHT, LIGHT_MOD, MODERATE, HEAVY }`) with short human labels (`"trace"`, `"light"`, `"lt-mod"`, `"mod"`, `"heavy"`) and NOAA-aligned ARGB colors (muted blue-grey `0xCC7B92BA`, cyan-blue `0xDD4BB5D8`, light-green `0xEE46D668`, bright-green `0xFF14C81E`, yellow/amber `0xFFE6C619` / orange-red for `drops >= 12`), keeping light rain readable beside heavy bursts.

### 2. Shared Observed-Rain Timeline & Shower Formatter (`shared/src/main/kotlin/com/weatherwidget/shared/radar/ObservedRainTimeline.kt`)
Builds the unified past (`< nowMs`) observed-rain model from `radarFrames: List<RadarFrameRow>` and `observations: List<ObservationReading>` (official NWS/METAR stations within `RadarRain.CORROBORATION_RADIUS_KM` + `TOMORROW_IO_5M_HISTORY`):
- **Intensity bars (`List<RainBar>`):**
  - Primary: one 10-min bar per wet `radar_frames` row, height via `RainIntensityScale.fromRadar(frame)`, color via `RainIntensityScale.radarArgb(frame)` (full-height intensity profile replacing the tiny flat drops; `RadarTicks` kept for backward compatibility or delegated cleanly).
  - Gap-fill (when no radar frame — wet or dry — exists within ±15 min, e.g. sleep gap or outside NWS coverage): station falling-rain spans or Tomorrow.io 5-min wet slots drawn in muted/translucent actuals orange (`0x88FF9F0A`) at their `RainNowDrops` height so gaps never look artificially dry.
- **Station ground-truth rail (`List<StationRail>`):**
  - Along the bottom edge (`3 dp` for `-RA`/drizzle, `4.5 dp` for `RA`/`+RA`/`+TSRA`, `#FF9F0A` actuals orange) spanning contiguous active falling-rain reports from the nearest speaking official station (e.g. `KNUQ -RA 12:35–12:55p`), terminating cleanly before its first dry report (`1:15p`).
  - **Gauge tip markers (`List<GaugeMarker>`):** small bright-orange tick/dot at elapsed hours where `ObservedPrecip` measured `> 0 mm` (`0.01"` at `1:55p`).
- **Grouped shower spans (`List<ShowerSpan>`):**
  - Merges contiguous wet radar/station slots (bridging gaps `≤ 30 min`, matching `RadarRain.stretches`) into discrete showers.
  - Each `ShowerSpan` carries:
    - `startMs`, `endMs`, `peakTimeMs`, `peakTier`,
    - Radar ramp segments (consecutive same-tier frames merged: e.g. `12:12 trace · 12:21 mod · 12:31 lt-mod · 12:43–1:08 trace`),
    - Nearest official station summary within `[startMs - 30m .. endMs + 75m]`: `stationId`, dominant METAR code (`-RA` / `RA` / `+RA` / `+TSRA`), active rain span (`12:35–12:55p`), first subsequent dry observation time (`dry 1:15p`, if reported), and measured gauge amount + hour-ending time (`0.01" hr → 1:55p`),
    - Optional stronger nearby station highlight (e.g. `KPAO +TSRA 8:58–9:15a` when a nearby station within 10 km reported a strictly higher tier than the nearest station).
- **2-line detail formatter (`ShowerDetail(val radarLine: String, val stationLine: String?)`):**
  - `radarLine`: `Radar 12:12–1:08p (peak 12:21 mod) · 12:12 trace · 12:21 mod · 12:31 lt-mod · 12:43–1:08 trace`
  - `stationLine`: `KNUQ -RA 12:35–12:55p (dry 1:15p) · 0.01" (hr → 1:55p)` (or `KNUQ dry · 0"` if the station reported dry throughout — making virga/light-echo unmistakable!).
  - Single-string `combinedText` (`"$radarLine\n$stationLine"`) for Android widget toast (`RadarStripTouchTarget`).

### 3. Shared Inline Past Shower Callouts (`shared/src/main/kotlin/com/weatherwidget/shared/graph/RainShowerLabels.kt`)
- Places compact 2-line callouts in the open upper space directly above each past `ShowerSpan`:
  - Line 1 (muted light text): `12:12–1:08p` (or `9:05a` for single-frame)
  - Line 2 (colored by peak tier + orange gauge amount if measured): `mod · .01"` (or `HEAVY · .01"`, `trace`, etc.; if wide enough on desktop / wide widget and station reported rain, `mod · KNUQ -RA · .01"`).
- Uses collision detection (`GraphRect`, avoiding `NOW` label, day labels, `RainWindowLabels` blocks, and earlier shower callouts; gracefully omits or narrows on cramped small Android widgets rather than overlapping).

### 4. Future Rainfall Bars & Deprioritized Rain Chance (`%`)
- **Future (`> NOW`):**
  - **15-min Nowcast bars (`NOW → +2h`)** drawn on the **same perceptual intensity Y-axis** (`RainIntensityScale.fromMmPerHour`), colored vibrant translucent cyan-blue (`0xB84FC3F7`), flowing seamlessly out of the past radar bars across `NOW`.
  - **Hourly forecast rainfall bars** (`hourly.precipAmountMm`, for hours `> NOW` outside/after Nowcast) drawn on the same intensity Y-axis in soft translucent blue (`0x555AC8FA` fill + `0xAA5AC8FA` crisp top cap) so predicted amounts are directly comparable in height to past radar/gauge bars!
- **Deprioritized Rain Chance (`%`) overlay:**
  - **Past (`< NOW`):** thin (`1 dp`), faint ghost line (`~22%` alpha, **no gradient fill**, **zero `%` labels**) so forecast timing can still be eyeballed against actual rain bars without cluttering the past side or blocking shower callouts.
  - **Future (`> NOW`):** thin (`1.5 dp`), muted line (`~50%` alpha, **no heavy gradient fill**) with **sparse, muted `%` peak labels** (only future points `>= now`, smaller font ~`9.5 sp`, ~`65%` alpha) — preserving probability awareness especially when a future hour has high `%` with near-zero expected mm.
- **Window totals (`RainWindowLabels`):** kept for `Pred` / `Act` totals per day/night window, placed cleanly with collision avoidance against the new past shower callouts and `Radar` / `Sim loop` pills.

### 5. Thin Platform Adapters (Parity on Android & Desktop)
- **Desktop:**
  - [PrecipitationGraph.kt](file:///home/dcar/projects/weather-widget/desktop/src/main/kotlin/com/weatherwidget/desktop/PrecipitationGraph.kt): compute `ObservedRainTimeline`, draw past radar/gap-fill bars + orange station rail + gauge ticks + future Nowcast & hourly forecast `mm/hr` bars on the shared perceptual Y-axis; draw the quiet `%` line (ghosted past, muted future, future-only `%` labels); draw inline past shower callouts (`RainShowerLabels`); update `drawRadarDetail` to render the 2-line `ShowerDetail` card over the entire past-shower band (not only the bottom 11 dp!).
- **Android:**
  - [PrecipViewHandler.kt](file:///home/dcar/projects/weather-widget/app/src/main/java/com/weatherwidget/widget/handlers/PrecipViewHandler.kt): pass the window's loaded official-station + Tomorrow.io `ObservationReading`s and `RadarFrameRow`s into `PrecipitationGraphRenderer` (already queried from Room for `actualPrecipByHour` and `radarByHour`, zero extra DB queries!).
  - [PrecipitationGraphRenderer.kt](file:///home/dcar/projects/weather-widget/app/src/main/java/com/weatherwidget/widget/PrecipitationGraphRenderer.kt) & [PrecipitationGraphStyle.kt](file:///home/dcar/projects/weather-widget/app/src/main/java/com/weatherwidget/widget/PrecipitationGraphStyle.kt): render the exact same `:shared` bars, station rail, quiet `%` curve, future-only `%` labels, and inline shower callouts; keep drawing helpers decomposed to stay well below the dex method size budget.
  - [RadarStripHitTest.kt](file:///home/dcar/projects/weather-widget/shared/src/main/kotlin/com/weatherwidget/shared/graph/RadarStripHitTest.kt), [FullscreenWeatherView.kt](file:///home/dcar/projects/weather-widget/app/src/main/java/com/weatherwidget/ui/FullscreenWeatherView.kt), and [RadarStripTouchTarget.kt](file:///home/dcar/projects/weather-widget/app/src/main/java/com/weatherwidget/widget/handlers/RadarStripTouchTarget.kt): upgrade hit-testing to cover the shower bars and render/display the 2-line `ShowerDetail` (multi-line Canvas card in Fullscreen, 2-line toast on widget tap).
- **Living docs:**
  - Update [arch/ARCHITECTURE.md](file:///home/dcar/projects/weather-widget/arch/ARCHITECTURE.md) (and check `arch/forecast-and-observation-cadence.md`) to describe the rainfall-first hourly precipitation graph, perceptual intensity axis, station ground-truth rail, inline shower callouts, and 2-line shower detail card.

## Verification

### New Integration Tests
1. `ObservedRainTimelineIntegrationTest` (`:shared`, using real Dec 31–style radar frames + `KNUQ`/`KPAO` METARs + Tomorrow.io 5m rows):
   - Verifies the exact 5-shower timeline, `12:12–1:08p` 2-line detail (`Radar 12:12–1:08p (peak 12:21 mod) …` + `KNUQ -RA 12:35–12:55p (dry 1:15p) · .01in (hr → 1:55p)`), `KPAO +TSRA` highlight on the `8:40–9:20a` burst, virga/light-echo reporting `KNUQ dry`, and Tomorrow.io/station gap-fill during a radar gap.
2. `DesktopPrecipRainfallRenderTest` (`:desktop`, Compose UI + real SQLite `DesktopWeatherDatabase` / `DesktopRadarFrameStore`):
   - Renders `PrecipitationGraph` with past radar frames, `KNUQ` METARs, and future hourly `precipAmountMm` + `NowcastSlot`s; verifies zero crashes, hover hit-test returns 2-line `ShowerDetail`, and past `%` labels are suppressed while future `%` peaks remain.
3. `AndroidPrecipRainfallGraphRoboTest` (`:app`, Robolectric + real Room `WeatherDatabase` → `PrecipViewHandler` → `PrecipitationGraphRenderer.renderGraph`):
   - Verifies end-to-end bitmap rendering + layout with past radar bars, orange station rail, future forecast bars, inline shower callouts, and 2-line `RadarStripTouchTarget` detail text.

### New Unit / UI Tests
1. `RainIntensityScaleTest` (`:shared`): monotonic perceptual mapping for `RainNowDrops` `1..14`, `mm/hr` thresholds, 5-tier labels, and NOAA ARGB colors.
2. `RainShowerLabelsTest` (`:shared`): inline callout formatting, compact fallback on narrow widths, and collision avoidance against `NOW`, day labels, `RainWindowLabels`, and neighboring showers.
3. `RadarStripHitTestTest` additions (`:shared`): hitting any shower bar (radar or station gap-fill) resolves the 2-line `ShowerDetail` and clamps multi-line box placement inside the graph.

### Existing Tests Updated
- Update existing hourly precipitation graph tests that assert old past `%` label counts or old 1-line `RadarRain.detailText` / `RadarTicks` geometry:
  - `shared/src/test/kotlin/com/weatherwidget/shared/radar/RadarRainTest.kt`
  - `shared/src/test/kotlin/com/weatherwidget/shared/graph/RadarMarksTest.kt`
  - `app/src/test/java/com/weatherwidget/widget/PrecipitationGraphRendererTest.kt`
  - `app/src/test/java/com/weatherwidget/widget/PrecipitationGraphRendererRobolectricTest.kt`
  - `app/src/test/java/com/weatherwidget/widget/handlers/RadarRainGraphRoboTest.kt`
  - `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopRadarDropsRenderTest.kt`

### Runtime Verification & End-of-Task Gate
1. Run full cross-platform gate + deploy:
   `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`
2. Verify visually on **both** platforms with today's live Dec 31 rain data:
   - Desktop popup switched to Precipitation view (and hovered over the `12:12–1:08p` and `8:40–9:20a` showers) — inspect logs/screenshot to confirm crisp bar profiles, orange `KNUQ` rail, inline shower spans, and 2-line hover card with zero label collisions.
   - Android emulator widget in Precipitation view — capture screenshot via `adb exec-out screencap` and verify readability, touch zones, and dex method budget (`0` violations).
