# Tapping/clicking dominant station label opens NWS station page

## User Prompts

1. `full screen Zoomed in hourly temperature graph: when I touch the dominant station info such as : "knuq 42.8 @ 7:55 am" and nws is the source of actuals, then I would like to be taken to the knuq temperature readings web page.`
2. `Actually it doesn't have to be zoomed in.`
3. `ready`

## Context & Evidence

- On both Android fullscreen (`FullscreenWidgetActivity` via `TemperatureGraphRenderer` / `TemperatureGraphAnnotationRenderer`) and Desktop (`TemperatureGraph`), the hourly temperature graph draws the dominant station annotation (`knuq 42.8° @ 7:55 am`) whenever `DominantStationLabel` places it (any span `<= DominantStationLabel.MAX_HOURS_SPAN` = 25 h — covering both zoomed-in and wide hourly views — while NOW is in window and the blend is driven by a real non-synthetic station).
- The app already has a single shared URL builder in `:shared`:
  - `StationHistoryUrl.forStation(providerId, stationId)` (`shared/src/main/kotlin/com/weatherwidget/util/StationHistoryUrl.kt`) returns `https://www.weather.gov/wrh/timeseries?site=<STATION_ID>` when `providerId == WeatherSource.NWS.id` and `stationId` is a real non-blank station (not `NWS_BLEND`), and `null` for all other actuals providers (Synoptic, METAR, Open-Meteo, Tomorrow.io, WeatherAPI, etc.).
  - Both Android (`CurrentObservationsActivity.openStationHistory`) and Desktop (`CurrentObservationsWindow` / `BlendTableView` via `openInBrowser`) already use `StationHistoryUrl` to open station readings pages.
- `ActualTemperatureSeriesBuilder` populates `BlendContribution.api` with the observation row's actual provider (`ObservationReading.api`), which `ObservationSourceMatcher.matchesActualSource` ensures matches `ActualsProviderResolver.providerIdFor(displaySource)`. Thus `contribution.api == WeatherSource.NWS.id` is true both when NWS is the displayed source (with NWS actuals) and when another forecast source (e.g. Open-Meteo, Tomorrow.io, Silurian) uses NWS as its source of actuals, and false when Synoptic/METAR/synthetic actuals are used.
- Today, `FullscreenWidgetActivity.renderTemperatureView` does not capture `onDominantStationPlaced`, and neither `FullscreenWidgetActivity.onTap` nor Desktop's `TemperatureGraph` hit-tests the placed dominant station label, so tapping/clicking it falls through to cycling hourly zoom.

## Design

Keep all URL gating, hit-testing, and target arbitration in `:shared`, and wire thin platform shells in `:app` (Android fullscreen) and `:desktop` so behavior is identical on both platforms across every zoom level where the dominant station label is shown (not restricted to zoomed-in views).

### 1. Shared (`:shared`)

1. **`StationHistoryUrl.kt` (`shared/src/main/kotlin/com/weatherwidget/util/StationHistoryUrl.kt`):**
   - Add `fun forContribution(contribution: BlendContribution?): String?` that returns `null` when `contribution == null || contribution.isSynthetic` and otherwise delegates to `forStation(contribution.api, contribution.stationId)`.
2. **`TemperatureOverlayLogic.kt` (`shared/src/main/kotlin/com/weatherwidget/shared/graph/TemperatureOverlayLogic.kt`):**
   - Add `DOMINANT_STATION` to `TemperatureOverlayLogic.Target`.
   - Add `MOUSE_DOMINANT_STATION_SLOP_PX = 4f` and `TOUCH_DOMINANT_STATION_SLOP_DP = 16f` (enough for a comfortable ~48–60 dp finger target around the 14–24 dp label without accidentally hijacking distant graph-body zoom taps into an external browser).
   - Add `data class DominantStationLabelGeometry(val bounds: GraphRect, val historyUrl: String)` and `hitDominantStationLabel(dominantStation, x, y, slopPx)`.
   - Extend `resolveTarget(...)` with optional `dominantStation: DominantStationLabelGeometry? = null` and `dominantStationSlopPx: Float = MOUSE_DOMINANT_STATION_SLOP_PX`:
     - Exact painted-bounds hits (`slopPx = 0f`) win before any slop hit (`FETCH_DOT_AGE`, `FORECAST_DELTA`, `DOMINANT_STATION` — mutually non-overlapping by construction).
     - When `preferNearestOnOverlap` is true (touch mode), compare distance to each hit target's boundary (`max(0, centerDist - radius)` for the dot, clamped point-to-rect distance for label boxes) instead of box center so taps near either end of a wide label like `knuq 42.8° @ 7:55 am` aren't stolen by an adjacent target.
     - Non-NWS actuals pass `dominantStation = null`, so tapping the label never intercepts or suppresses normal graph zoom when NWS is not the actuals source.

### 2. Android Fullscreen (`:app`)

1. **`FullscreenWidgetActivity.kt` (`app/src/main/java/com/weatherwidget/ui/FullscreenWidgetActivity.kt`):**
   - Store `private var dominantStationTarget: TemperatureOverlayLogic.DominantStationLabelGeometry? = null`.
   - In `renderTemperatureView`:
     - Pass `onDominantStationPlaced = { domDebug = it }` to `TemperatureGraphRenderer.renderGraph(...)`.
     - After render, resolve `val url = StationHistoryUrl.forContribution(out.dominant?.contribution)` and populate `dominantStationTarget` only when `domDebug?.reason == "drawn" && domDebug.box != null && url != null` (otherwise `null`).
     - Expose `@VisibleForTesting internal fun dominantStationTarget(): TemperatureOverlayLogic.DominantStationLabelGeometry?` for Robolectric tests.
   - In `onTap(x, y)` (when `state.viewMode == ViewMode.TEMPERATURE`):
     - Pass `dominantStation = dominantStationTarget` and `dominantStationSlopPx = TemperatureOverlayLogic.TOUCH_DOMINANT_STATION_SLOP_DP * density` into `TemperatureOverlayLogic.resolveTarget(...)`.
     - On `Target.DOMINANT_STATION`: dismiss any active floating overlay (`dismissOverlay()`), launch `Intent(Intent.ACTION_VIEW, Uri.parse(url))` (logging `Log.d` and catching `ActivityNotFoundException` cleanly as in `CurrentObservationsActivity.openStationHistory`), and `return` without cycling zoom.

### 3. Desktop (`:desktop`)

1. **`NowDotStationsPopup.kt` (`desktop/src/main/kotlin/com/weatherwidget/desktop/NowDotStationsPopup.kt`):**
   - Add plain non-Compose-state holder `DominantStationTarget` (`bounds: Rect?`, `historyUrl: String?`, `set`, `clear`), `DOMINANT_STATION_HOVER_SLOP_PX = TemperatureOverlayLogic.MOUSE_DOMINANT_STATION_SLOP_PX`, and `dominantStationHitTest(...)`.
   - Add `DOMINANT_STATION` to `enum class TemperatureGraphHover` and extend `resolveTemperatureGraphHover` and `Modifier.temperatureGraphHoverInput` to take optional `dominantStationTarget: DominantStationTarget? = null`.
2. **`HourlyGraphInput.kt` (`desktop/src/main/kotlin/com/weatherwidget/desktop/HourlyGraphInput.kt`):**
   - Add optional `onTapIntercept: ((Offset) -> Boolean)? = null` parameter (kept fresh via `rememberUpdatedState`) to `Modifier.hourlyGraphTapInput`, checked at the start of `detectTapGestures` so dragging across the label still pans normally and intercepted clicks do not trigger `onToggleZoom`.
3. **`TemperatureGraph.kt` (`desktop/src/main/kotlin/com/weatherwidget/desktop/TemperatureGraph.kt`):**
   - Add optional `onOpenStationUrl: (String) -> Unit = ::openInBrowser` and `onDominantStationPlaced: ((GraphRect?, String?) -> Unit)? = null` (for deterministic tests without launching a real browser).
   - Maintain `val dominantStationTarget = remember { DominantStationTarget() }`. During `Canvas` draw, populate it when `dominantPlacedBox != null` and `StationHistoryUrl.forContribution(dominantContribution) != null`; clear it otherwise; invoke `onDominantStationPlaced?.invoke(dominantPlacedBox, dominantHistoryUrl)`.
   - Pass `dominantStationTarget` to `temperatureGraphHoverInput` and wrap the `Canvas` in a tiny cursor-modifier helper reading `derivedStateOf { hoverTarget.value == TemperatureGraphHover.DOMINANT_STATION }` to apply `PointerIcon.Hand` when hovering the clickable NWS station label (without recomposing `TemperatureGraph` or re-running the blend).
   - Pass `onTapIntercept` to `hourlyGraphTapInput`: if `resolveTemperatureGraphHover(nowDotTarget, fetchDotAgeTarget, offset, forecastDeltaTarget, dominantStationTarget) == TemperatureGraphHover.DOMINANT_STATION`, read `dominantStationTarget.historyUrl`, invoke `onOpenStationUrl(url)`, and return `true`.

### 4. Living Documentation

- Update `arch/ARCHITECTURE.md` under **Rendering and interaction** (and the shared UI helper bullet) to note that the hourly temperature graph's dominant station label opens the NWS station time-series page (`StationHistoryUrl.forContribution`) on tap/click (Android fullscreen and desktop, with hand-cursor hover feedback on desktop) across any view span where the label is shown whenever NWS is the actuals provider.

## Verification

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/util/StationHistoryUrlTest.kt`:
  - `forContribution` returns the NWS time-series URL for real NWS contributions (both official like `KNUQ` and personal like `AW020`), and returns `null` for `null`, synthetic (`isSynthetic = true`), `NWS_BLEND`, blank IDs, and non-NWS providers (`METAR`, `SYNOPTIC`, `OPEN_METEO`).
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/InteractiveOverlayLogicTest.kt`:
  - Four-way arbitration across `NOW_DOT`, `FETCH_DOT_AGE`, `FORECAST_DELTA`, and `DOMINANT_STATION` (exact bounds priority, mouse slop, touch slop near the edge of a wide dominant-station box beating an adjacent dot, and `null` dominant station falling through to `NONE`).
- `desktop/src/test/kotlin/com/weatherwidget/desktop/NowDotStationsPopupTest.kt`:
  - `dominantStationHitTest` (inside bounds, within slop, outside slop, cleared target) and `resolveTemperatureGraphHover` four-way mutual exclusion with `DOMINANT_STATION`.

### New Integration Tests
- `app/src/test/java/com/weatherwidget/ui/FullscreenWidgetRoboTest.kt`:
  - Fullscreen hourly temperature graph in both **WIDE** (not zoomed in) and **NARROW** (zoomed in) views with NWS actuals (including when a non-NWS forecast source borrows NWS actuals): tapping `knuq …` fires `Intent.ACTION_VIEW` for `https://www.weather.gov/wrh/timeseries?site=KNUQ` and does **not** change `zoomFactor`.
  - Fullscreen hourly temperature graph when actuals are non-NWS (e.g. `METAR` or `SYNOPTIC`): tapping the dominant station label does **not** fire `ACTION_VIEW` and falls through to normal hourly zoom toggle.
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopUiTest.kt`:
  - Real `TemperatureGraph` Compose UI test in wide (default) and zoomed-in views with NWS actuals: clicking the placed dominant station label invokes `onOpenStationUrl("https://www.weather.gov/wrh/timeseries?site=KNUQ")` and does **not** invoke `onToggleZoom`; with non-NWS (`SYNOPTIC`/`METAR`) actuals, clicking the label does **not** invoke `onOpenStationUrl` and falls through to `onToggleZoom`.

### Existing Tests Updated
- Any exhaustive `when (Target)` / `when (TemperatureGraphHover)` branches in existing tests (if any) updated for `DOMINANT_STATION`.

### Runtime Verification & End-of-Task Gate
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify visually and interactively on the connected Android emulator/device (opening fullscreen hourly temperature graph in wide & zoomed-in views and tapping the dominant station label) and in the running Desktop app (hovering for hand cursor and clicking the dominant station label).
