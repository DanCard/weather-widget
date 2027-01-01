# Hourly Precipitation Hover Zones & Future Rain-Chance Labels

## User Prompts

1. `Desktop: Pop up distracting when I'm trying to see rain probability.  Rain chance labels missing.  Should we lower the zone for current popups and incease the zone for popup that tells us rain probability?`
2. `yes`
3. `I also think we need past rain chance labels.`
4. `Fold 7: I can't see the rain chance label in the past.  Is peak for rain chance labeled?`
5. `oh, ok I see the peak label now.  Didn't know where to look since I can't see the rain chance line`
6. `I preferred when the 100% label was on top of the graph line`
7. `Pinning sounds like a kludge.  Is there a more fluid way of doing this.  Label on top preference does not depend on density.`
8. `Make the change if you recommend it, otherwise just commit and push`

## Verified Evidence & Root Cause

Live verification on **2027-01-01 12:14p** (`OPEN_WEATHER_MAP`, `zoomFactor = 0.256`, `4a–8p` window, Mountain View `37.417,-122.089`) via screenshot of the running Desktop `Weather Widget` window (`1230×1095`) and `~/.local/share/weather-widget/weather.db` confirmed two concrete bugs and one missing hover behavior:

1. **Missing future rain-chance (`%`) labels on the curve (Desktop & Android):**
   - Live OWM hourly curve: past `4a–12p` = `32, 55, 77, 100, 100, 100, 100, 91, 82%`; future `1p–8p` = `73, 49, 24, 0, 0, 0, 0, 0%`.
   - On screen, the **only** `%` label drawn on the entire graph is `0%` at `8p`. The entire falling future curve (`73% → 49% → 24% → 0%`) has **zero** labels.
   - **Root cause:** Both Desktop ([PrecipitationGraph.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/PrecipitationGraph.kt)) and Android ([PrecipitationGraphRenderer.kt](../app/src/main/java/com/weatherwidget/widget/PrecipitationGraphRenderer.kt)) run `ValueLabelEngine.computePlacements(...)` over the **full** `past + future` `labelSignal`, then discard past entries via `.filter { dateTime >= now }`. When the global max (`100%`) and `firstPositive` (`32%`) sit in the past and the future segment tapers down monotonically (`73 → 49 → 24 → 0`), `ValueLabelEngine` selects no future start/peak/taper candidates, leaving only the right-edge `0%`.

2. **Distracting rainfall popup covering the whole upper plot height:**
   - In [PrecipitationGraph.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/PrecipitationGraph.kt) and [FullscreenWidgetActivity.kt](../app/src/main/java/com/weatherwidget/ui/FullscreenWidgetActivity.kt), `RadarStripHitTest.detailAtRain(...)` passes `hitTop = graphTop` into `showerDetailAt(...)`.
   - Because `showerDetailAt` accepts any `yPx in graphTop..graphBottom`, moving the mouse **anywhere** vertically over the left half of the graph (`5:24a–12:11p`) — even near the top edge over the rain-probability curve, far above the green radar bars — immediately pops up the full dark radar/station detail card.
   - Compounding the distraction on long multi-hour storms (today's `5:24a–12:11p` continuous 7-hour shower has 40+ frames flipping between `trace`/`light`/`lt-mod`/`mod`), `ObservedRainTimeline.buildRadarRampSegments` emits every 10-minute tier flip, wrapping the hover card into a tall multi-line wall of text.

3. **No dedicated rain-probability hover readout in the upper zone:**
   - Today, `PrecipitationGraph` has no curve-scrub hover pill (unlike `CloudCoverGraph`, which uses shared `CloudScrubLogic` for a compact `2p · 49%` readout). The only way to see rain probability on hover is inside `futureDetailAt`, which only hits the lower ~28% blue forecast bars (`12p–4p`) and shows nothing above the bars or on dry/zero-mm hours (`4p–8p`, or hours with positive `%` and `0.0 mm`).

## Proposed Design (Shared in `:shared`, Thin Adapters in `:desktop` & `:app`)

### 1. Restore Past + Future Rain-Chance (`%`) Labels (`:shared` `ValueLabelEngine`)
- Add shared `ValueLabelEngine.computePrecipPlacements(...)` (and helper `computeFuturePrecipPlacements(...)`), used by both Desktop `PrecipitationGraph` and Android `PrecipitationGraphRenderer`:
  - Runs standard `computePlacements` across the full `past + future` curve so past peaks (`100%`), valleys, and left edges (`32%`) are labeled again (rendered in dimmer `COLOR_PAST_CHANCE_LABEL_ARGB = 0x8CD8EEFA` to keep visual hierarchy behind shower callouts).
  - When the window straddles `NOW`, supplements with non-colliding future start/peak and mid-taper labels from the future slice (`73%` at `1p`, `49%` at `2p`, `0%` at `8p`, rendered in clearer `COLOR_FUTURE_CHANCE_LABEL_ARGB = 0xCCD8EEFA`), suppressing redundant `0%` at `NOW` on dry futures.

### 2. Two-Zone Hover & Tap Model (`:shared` `RadarStripHitTest` + `PrecipScrubLogic`)
Split vertical pointer handling cleanly into **two zones** (shared constants and hit-testing in `:shared`):

- **Lower zone — Rainfall / Radar / Gauge / Forecast-Amount detail card:**
  - Define a shared lower detail band ceiling: `RadarStripHitTest.DETAIL_ZONE_MAX_HEIGHT_FRACTION = 0.28f` (with a minimum floor of `36 dp`, clamped to `graphHeight`), so the 2-line detailed rainfall card ONLY triggers when the pointer is deliberately lowered into the **bottom ~28%** of the plot (`yPx >= maxOf(barTop, graphBottom - detailZoneHeight)` for past showers and future bars, plus gauge dots at `graphBottom`).
  - Anchor the detail card cleanly just above the lower zone (or pointer) so it stays out of the way of the upper curve.
  - **Condense overly long radar ramp summaries** in `ObservedRainTimeline.buildRadarRampSegments`: when a long continuous storm produces more than `MAX_RAMP_SEGMENTS` (e.g., 5) tier transitions, summarize cleanly (e.g. start, peak, and taper/end or coarsened phases) so the detail card always stays a compact 2–3 lines instead of a 6-line wall of text.

- **Upper zone (plus dry gaps in the lower zone) — Compact Rain-Probability hover readout:**
  - Add shared `:shared` scrub helper (reusing `CloudScrubLogic` geometry/placement or extracting a shared `HourlyCurveScrub` / `PrecipScrubLogic`) that resolves the nearest hour point (`index`, `x`, `y`, formatted compact label like `2p · 49%`, or `1p · 73% · .05in/hr` for future hours with measurable forecast rate) whenever the pointer is:
    - in the **upper ~72%** of the plot (`yPx in graphTop..detailZoneTop`), OR
    - in the lower ~28% over empty/dry space where no shower bar, gauge dot, or forecast bar was hit,
    - and **not** hovering over the clickable `Radar` / `Sim loop` pills (so clicking pills is never visually obstructed).
  - Desktop `PrecipitationGraph` draws a subtle vertical guide line, a small dot on the rain-chance curve, and a compact single-line pill anchored near the curve (matching `CloudCoverGraph`'s clean, non-distracting style).
  - Android `FullscreenWidgetActivity` / `FullscreenWeatherView` adopts the same shared lower detail zone (`DETAIL_ZONE_MAX_HEIGHT_FRACTION`) for rainfall-card taps (so tapping the upper ~72% of the precipitation graph reliably zooms instead of unexpectedly opening a past shower card far above the bars!) and supports long-press + drag rain-chance curve scrubbing on Fullscreen Precipitation view just like Cloud Cover.

### 3. Living Documentation
- Update [arch/ARCHITECTURE.md](../arch/ARCHITECTURE.md) to document future-slice `%` label placement, the lowered rainfall-detail hit zone, condensed long-storm radar ramps, and the upper-zone rain-probability hover/scrub readout.

## Verification

### New Integration Tests
1. `DesktopPrecipRainfallRenderTest` (`:desktop`, real SQLite + Compose):
   - Verify hovering in the **upper zone** above a past shower renders the compact rain-probability scrub readout instead of the tall radar detail card.
   - Verify hovering in the **lower ~28% zone** over a past shower bar, gauge dot, or future forecast bar renders the 2-line rainfall detail card.
   - Verify a past-peak / falling-future curve (`100%` past → `73% → 49% → 24% → 0%` future) draws visible future `%` labels instead of only `0%`.
2. `AndroidPrecipRainfallGraphRoboTest` (`:app`, Robolectric + Room):
   - Verify `PrecipitationGraphRenderer.calculateLayout` places future `%` labels when the global peak is in the past and the future curve tapers to `0%`.
3. `ObservedRainTimelineIntegrationTest` (`:shared`):
   - Verify a 7-hour oscillating storm (modeled on 2027-01-01 `5:24a–12:11p`) produces a concise, bounded `radarLine` rather than an unbounded list of 10-minute flips.

### New Unit / UI Tests
1. `ValueLabelEngineTest` (`:shared`):
   - Test `computeFuturePrecipPlacements` for: (a) past peak + monotonic future taper (`100 → 73 → 49 → 24 → 0 → 0`), (b) quiet past + future rise-and-peak (`0 → 20 → 75 → 30 → 0`), (c) all-past window (returns empty), and (d) all-zero future window (places `0%` edge only).
2. `InteractiveOverlayLogicTest` (`:shared`):
   - Test `RadarStripHitTest.detailAtRain` respects the lowered `DETAIL_ZONE_MAX_HEIGHT_FRACTION` ceiling (returns `null` in the upper ~72% above a tall past shower or future bar; returns `ShowerDetail` inside the lower ~28% zone).
   - Test `PrecipScrubLogic` resolves the compact rain-probability readout in the upper zone, falls back in dry lower-zone gaps, suppresses over `Radar`/`Sim loop` pill bounds, and formats future rate suffixes cleanly.

### Existing Tests Updated
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopPrecipRainfallRenderTest.kt`: ensure past-shower hover probe targets the lower detail zone (`y` in the bottom ~28% of the green bar rather than the bar's top pixel if taller).
- `app/src/test/java/com/weatherwidget/ui/FullscreenWidgetIntegrationTest.kt` (if any precip tap assertions expect upper-plot hits to open the radar card).

### Runtime Verification & End-of-Task Gate
1. Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
2. Capture live desktop screenshots of `Weather Widget` in Precipitation view:
   - Unhovered (verify future `%` labels appear along `1p–8p` without cluttering the past side).
   - Hovering the upper zone (verify clean compact `Xh · YY%` curve pill, no distracting radar wall-of-text).
   - Hovering the lower ~28% zone over the green radar bars and blue forecast bars (verify concise 2-line rainfall detail cards).
3. Verify Android emulator Fullscreen Precipitation view tap zones and future `%` labels via screenshot.
