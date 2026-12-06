# Desktop: Hover explanation for the zoomed-in temperature age label (`20m`)

## User Prompts

1. `Desktop: Temperature zoomed in.  Take a screenshot if that helps.  When I hover over the 20m I'd like text to pop up explaining`
2. `Can you make the explanation more wordy.  Show the system time and the time difference calculation.`
3. `show the fetched time and state that it doesn't affect this calculation.`
4. `show the last fetched time and state that it doesn't affect this calculation.`

## Evidence

- Captured the live desktop `Weather Widget` window (`zoomFactor = 0.0`, zoomed-in Temperature view, `1285×1035`) at 10:40 am local time:
  - Pink observed line ends at the white/pink observation dot (`52°`) at ~10:20 am, with a pink **`20m`** label centered above it and the dashed orange `NOW` line to its right at 10:40 am.
  - Meanwhile the dominant-station annotation on the left reads `knuq 51.8° @ 10:15 am` (25 minutes old).
- Verified live desktop SQLite (`~/.local/share/weather-widget/weather.db`):
  - `KSJC` (official, 15.89 km) reported `51.8°` at `10:20:00` — the newest usable station reading, which `NwsBlend.build` uses as `NWS_BLEND.timestamp` (`currentObservedAt`).
  - `KNUQ` (official, 3.8 km) reported `51.8°` at `10:15:00` — closer, so it holds the highest IDW weight and drives the `knuq 51.8° @ 10:15 am` label.
- Verified code paths:
  - `TemperatureGraph.kt` draws the age label whenever `FetchDotLabel.formatAgeLabel(ageMinutes, spanHours)` is non-null (`ageMinutes >= 0` and visible span `<= 12h`), where `tMs = transitionMs` (`currentObservedAt` fallback to newest actual point) and `ageMinutes = (now - tMs) / 60000L`.
  - `NowDotStationsPopup.kt` already implements an in-canvas sibling `Layout` hover overlay for the pink/white dot (`NowDotTarget`, `nowDotHoverInput`, `NowDotPopupPositioner`), avoiding Compose `Popup` (which fires a pointer `Exit` on the `Canvas` and causes flicker) and keeping hover state isolated so pointer moves do not recompose `TemperatureGraph` or re-run `ActualTemperatureSeriesBuilder.build`.
  - Geometry overlap to prevent: `NowDotTarget` uses `dotRadius + NOW_DOT_HOVER_SLOP_PX (7f)` while the `20m` label sits `4.dp * scale` above `dotRadius`, so the dot's slop reaches into the bottom edge of `20m`. A single unified hover state must arbitrate between the two targets so they never overlap or fight.

## Design

### 1. Shared explanation model in `:shared` (`FetchDotLabel.kt`)

Add a pure, platform-free explanation builder to `FetchDotLabel`:

- `data class AgeExplanation(val title: String, val calculation: String, val fetchedNote: String?, val body: String)`
- `fun explainAge(observedAtMs: Long, nowMs: Long, newestStations: List<String> = emptyList(), fetchedAtMs: Long? = null, zoneId: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): AgeExplanation?`
  - Returns `null` when `ageMinutes < 0` (matching `formatAgeLabel`).
  - **Title**: `"Observation age: 20m"` (or `"Observation age: 0m (just now)"` at `0m`, reusing `formatAgeLabel` so `"20m"` / `"1h 5m"` matches the hovered label verbatim).
  - **Calculation**: `"System time 10:40 am − Observed 10:20 am = 20m"` (includes seconds only when sub-minute truncation would otherwise make the minute subtraction look off by 1).
  - **Fetched note** (when `fetchedAtMs != null && fetchedAtMs > 0L`): `"Last fetched: 10:36 am (does not affect this calculation)"`.
  - **Body**:
    - With 1 real station at `observedAtMs` (e.g. `KSJC`): `"This shows how much time has passed since the newest temperature reading was recorded at station KSJC. The solid pink observed line ends at that reading (the white-and-pink dot), and the forecast line takes over from there to NOW and into the future."`
    - With 2 real stations (e.g. `KSJC`, `KNUQ`): `"This shows how much time has passed since the newest temperature readings were recorded at stations KSJC and KNUQ. The solid pink observed line ends at that reading (the white-and-pink dot), and the forecast line takes over from there to NOW and into the future."`
    - With 3+ real stations: `"This shows how much time has passed since the newest temperature readings were recorded at stations KSJC, KNUQ, and 1 more. The solid pink observed line ends at that reading (the white-and-pink dot), and the forecast line takes over from there to NOW and into the future."`
    - With no matching real station (non-station provider or synthetic backfill): `"This shows how much time has passed since the latest temperature observation was recorded. The solid pink observed line ends at that reading (the white-and-pink dot), and the forecast line takes over from there to NOW and into the future."`
  - Also provide a small pure helper `newestStationsAt(observedAtMs, readings)` (or collect distinct non-synthetic stations whose `timestamp == observedAtMs`, sorted nearest-first via existing `visibleStationRows`) so the station name list is deterministic and never surfaces synthetic IDs like `NWS_BLEND` or `WEATHER_API_MAIN`.

### 2. Desktop hover target & unified hit-testing (`NowDotStationsPopup.kt` + `TemperatureGraph.kt`)

- Add `FetchDotAgeTarget` (plain non-state holder written during `Canvas` draw, cleared whenever the age label is hidden or the fetch dot is off-window):
  - Stores `bounds: Rect?`, `observedAtMs: Long?`.
- Add `enum class TemperatureGraphHover { NONE, NOW_DOT, FETCH_DOT_AGE }` and pure `resolveTemperatureGraphHover(dotTarget, ageTarget, pointer)`:
  1. Pointer strictly inside `ageTarget.bounds` → `FETCH_DOT_AGE` (so hovering directly on `20m` always shows the age explanation, never hijacked by the dot's slop).
  2. Pointer hits `nowDotHitTest(dotTarget, pointer)` → `NOW_DOT`.
  3. Pointer inside `ageTarget.bounds.inflate(FETCH_DOT_AGE_HOVER_SLOP_PX)` (`4f` px) → `FETCH_DOT_AGE`.
  4. Otherwise → `NONE`.
- Replace `nowDotHovered: MutableState<Boolean>` in `TemperatureGraph.kt` with `hoverTarget: MutableState<TemperatureGraphHover>` passed to a single `Modifier.temperatureGraphHoverInput(nowDotTarget, ageTarget, hoverTarget)`. Neither `TemperatureGraph` nor its `Canvas` reads `hoverTarget.value` during composition/draw — only the sibling overlays read it.

### 3. Desktop hover explanation overlay (`FetchDotAgePopup` in `NowDotStationsPopup.kt`)

- Sibling of the `Canvas` inside `TemperatureGraph`'s `Box` (same pattern as `NowDotStationsPopup`, never a Compose `Popup`).
- Renders only when `hoverTarget.value == TemperatureGraphHover.FETCH_DOT_AGE` and `ageTarget.bounds` / `explanation` are present.
- Styled to match `NowDotStationsPopup`: dark translucent rounded card (`Color(0xF01C1C1E)`, `RoundedCornerShape(8.dp)`), non-clickable with no pointer-input modifier so the `Canvas` underneath keeps hover.
- Typography scaled by `scale`: title in crisp white `FontWeight.SemiBold` (`~9.5f * scale` sp), body in secondary light gray (`~8.5f * scale` sp), preferred max width `(210f * scale).dp`.
- Positioned beside the `20m` label's `IntRect` using `NowDotPopupPositioner.fitWidth` and `NowDotPopupPositioner.calculate` so it stays inside the graph bounds, flips left when near the right edge, and never covers the `20m` label under the pointer.
- Tagged with `testTag("fetch_dot_age_popup")` for UI tests.

### 4. Living documentation

- Briefly note the zoomed-in temperature graph hover overlays (now-dot nearest station card + fetch-dot age label explanation) in `arch/ARCHITECTURE.md` under **Rendering and interaction**.

## Verification

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/graph/FetchDotLabelTest.kt`:
  - `explainAge` for minutes (`20m`), hours+minutes (`1h 5m`), `0m` ("just now"), and negative age (`null`).
  - `explainAge` wording with 0, 1, 2, and 3+ newest stations.
- `desktop/src/test/kotlin/com/weatherwidget/desktop/NowDotStationsPopupTest.kt`:
  - `fetchDotAgeHitTest` inside bounds, within slop, outside slop, and cleared target.
  - `resolveTemperatureGraphHover` arbitration: exact `20m` text beats dot slop, dot center/slop beats age slop, mutually exclusive outcomes, and station extraction skips synthetic rows (`NWS_BLEND`, `*_MAIN`).

### New Integration Tests
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopUiTest.kt`:
  - Render `TemperatureGraph` zoomed in (span ≤ 12h) with real observations and `currentObservedAt = now - 20m`.
  - Move mouse pointer (`performMouseInput { moveTo(...) }`) over the `20m` label and assert `fetch_dot_age_popup` appears with the expected `"Observed 20m ago"` title and station explanation, while the dot card is hidden.
  - Move mouse pointer onto the dot and assert `fetch_dot_age_popup` disappears.
  - Move mouse pointer away and assert nothing is shown.

### Existing Tests Updated
- `desktop/src/test/kotlin/com/weatherwidget/desktop/NowDotStationsPopupTest.kt`: keep all existing `nowDotHitTest`, `nowDotStationCards`, and `NowDotPopupPositioner` tests green.

### Runtime Verification
- Run `./scripts/unit-tests.sh` (and `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh` if `:shared` changes require full cross-platform gate).
- Start the updated desktop app (`./scripts/buildStart-desktop.sh`), move the pointer over `20m` in the live zoomed-in Temperature window, capture a screenshot, and inspect it visually to confirm readability, placement, and no flicker or overlap.
