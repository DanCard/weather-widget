# Anchor current observation, fetch dot, and age label to the dominant station

## User Prompts

1. `Has the wrong text: Why does it say ksjc?  Shouldn't that by knuq?`
2. `Has the wrong text: Why does it say ksjc?  Shouldn't that be knuq?`
3. `2` *(chosen in reply to: keep `5m` anchored to newest blended reading `KSJC` vs change the dot / age calculation to anchor to the dominant station `KNUQ`)*

## Evidence

- Verified live desktop screenshot and `~/.local/share/weather-widget/weather.db` at `10:58 am` (`2026-12-06`):
  - `KSJC` (15.89 km, ~4% IDW weight): `55.0°` @ `10:53 am` (`5m` old)
  - `KPAO` (6.08 km, ~22% IDW weight): `51.8°` @ `10:47 am` (`11m` old)
  - `KNUQ` (3.80 km, ~65% IDW weight — dominant station): `53.6°` @ `10:35 am` (`23m` old)
  - `AW020` (2.21 km, PWS, ~9% IDW weight): `55.0°` @ `10:30 am` (`28m` old)
- Verified root cause across both platforms:
  1. `ActualsAggregator.resolveCurrentObservationInternal` (`:shared`) picks `pastBlended.filter { it.condition == "observed" }.maxByOrNull { it.timestamp }`. Because distant `KSJC` reported at `10:53 am`, the series emitted a point at `10:53 am` marked `"observed"` even though `KNUQ` (dominant, ~65% weight), `KPAO`, and `AW020` (~96% of the blend) were forecast-extrapolated forward from earlier readings. Android's header, forecast delta, daily overlay, and hourly graph (`TemperatureGraphSeriesResolver` / `TemperatureFetchDotRenderer`) all consume this timestamp.
  2. `DesktopWeatherRepository` (`loadCached` line 316, `rawFetchToSnapshot` line 210, refresh line 1110) bypassed `CurrentTempRun`'s `resolved.observedAt` and instead wrote `newestObs?.timestamp` (`NwsBlend.current(...).timestamp = usable.maxOf { it.timestamp }`), landing on `KSJC @ 10:53 am` (`5m`) while `DominantStationLabel` showed `knuq 53.6° @ 10:35 am` (`23m`).
  3. In `desktop/TemperatureGraph.kt` line 339, `lastActualPoint` was read from `actualSeries.points` rather than `actualLinePoints` (clipped at `transitionMs`). Once `currentObservedAt` anchors earlier than a distant station's newer reading, clipping `lastActualPoint` to `actualLinePoints` is also required so the ghost dotted line and grey fill begin right at the fetch dot with no gap.

## Design

### 1. Shared current-observation anchor (`:shared`)

- **`ActualTemperatureSeriesBuilder.kt`**:
  - Add `val anchorTs: Long = 0L` to private `DecayBlendInput` so every emitted `targetTs` knows the winning dominant contributor's `lastReadingMs` without allocating `ContributionMeta` or depending on `nowMs`.
  - Expose `dominantReadingMsByTimestamp: Map<Long, Long>` on `BlendObservationResult` (mapping each emitted `targetTs` to the dominant station's `lastReadingMs` whenever the dominant contributor is non-synthetic). Because this depends only on `[startMs..endMs]`, `BlendSeriesCache` keeps its full hit rate with zero extra misses.
  - Also expose `dominantByTimestamp: Map<Long, DominantBlend>` (populated only when `captureLatestDominantAtOrBeforeMs != null`, i.e., the uncached diagnostics path) so callers anchoring to an earlier emitted `targetTs` receive the exact `DominantBlend` for that point (`dominant.targetMs == anchored.timestamp`).
- **`ActualsAggregator.kt`**:
  - In `resolveCurrentObservationInternal`:
    1. Find `newestObserved` (`timestamp <= nowMs`, `"observed"` else `"interpolated"`, same as today).
    2. Look up `dominantAnchorMs = result.dominantReadingMsByTimestamp[newestObserved.timestamp]`.
    3. If `dominantAnchorMs != null && dominantAnchorMs < newestObserved.timestamp`, anchor `latestObs` to `pastBlended.firstOrNull { it.timestamp == dominantAnchorMs } ?: newestObserved`.
    4. When `includeDominantContribution` is true, return `result.dominantByTimestamp[latestObs.timestamp]` (falling back to `result.latestDominantContribution?.takeIf { it.targetMs == latestObs.timestamp }`).
  - **Properties**:
    - At `10:35 am` (`KNUQ`'s reading), `KNUQ` is observed (`ageMs = 0`) and `KPAO`/`KSJC` are interpolated between real readings (zero forecast extrapolation on official stations).
    - If `KNUQ` stalls and ages out (its decayed IDW weight drops below `KPAO` or passes the 3h `BLEND_MAX_AGE_MS` cutoff), `KPAO` naturally becomes the dominant contributor at `newestObserved` and becomes the new anchor.
    - Single-station and synthetic-backfill sources (`WEATHER_API_MAIN`, `TOMORROW_IO`, etc.) are unaffected (`dominantAnchorMs == newestObserved.timestamp` or absent).
    - `ActualTemperatureSeriesBuilder.blendObservationSeries` still emits every historical candidate timestamp unchanged (so daily highs/lows and the Blend tab keep full resolution).

### 2. Desktop parity & hover copy (`:desktop`)

- **`DesktopWeatherRepository.kt`**:
  - Unify `ForecastSnapshot.resolved.currentObservedAt` with Android by prioritizing `resolved.observedAt` (`CurrentTempRun.resolve` → `ActualsAggregator`) in `loadCached`, `rawFetchToSnapshot`, and the post-fetch snapshot builder, falling back to `newestObs?.timestamp` / `providerCurrentObservedAt` only when no blend resolved.
- **`TemperatureGraph.kt`**:
  - Use `lastActualPoint = actualLinePoints.lastOrNull()` so `transitionX` (where the ghost dotted line and gradient fill start) always aligns with the fetch dot (`transitionMs`).
  - Pass `captureLatestDominantAtOrBeforeMs = currentObservedAt ?: now` to `ActualTemperatureSeriesBuilder.build` so `DominantStationLabel` and `FetchDotAgePopup` both reflect the dominant station at the dot.
  - When `currentObservedAt` is null (fallback), prefer the non-synthetic dominant station's `lastReadingMs` before `lastOrNull { it.isObservedActual }?.timeMs`.
- **`NowDotStationsPopup.kt`**:
  - Pass the non-synthetic dominant station (when its reading matches `observedAtMs`) to `FetchDotAgePopup` (falling back to `newestStationsAt`), and update the desktop English prose to describe `"the latest temperature reading from the dominant station (KNUQ)"` (keeping the generic fallback for non-station/provider-only sources).

### 3. Android parity (`:app`)

- Android's `CurrentTempResolver` → `CurrentTempRun.observe` → `ActualsAggregator.resolveCurrentObservation` already feeds the header, forecast delta, daily today-column overlay (`TodayColumnOverlayContentResolver`), and hourly graph (`TemperatureGraphSeriesResolver` / `TemperatureFetchDotRenderer`). It automatically anchors the pink observed line, fetch dot, and staleness age label (`23m`) to `KNUQ @ 10:35 am`.
- Keep `TemperatureHourDataBuilder.kt` aligned if needed (passing `captureLatestDominantAtOrBeforeMs` / dominant station label consistency check).

### 4. Living documentation

- Update `arch/ARCHITECTURE.md` under **Rendering and interaction** / **Actuals and accuracy** to document that the current observation, fetch dot, and staleness age label anchor to the dominant station's latest reading (falling back automatically when that station's decayed IDW weight is overtaken).

## Verification

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/actuals/ActualsAggregatorDominantAnchorTest.kt`:
  - Distant station (`KSJC`, 15.9 km) reporting newer (`10:53`) than dominant station (`KNUQ`, 3.8 km, `10:35`) anchors `resolveCurrentObservation` and `resolveCurrentObservationDetails` to `10:35` with `dominantContribution.stationId == "KNUQ"` and `dominant.targetMs == observedAt`.
  - When `KNUQ` stalls and its decayed IDW weight falls behind `KPAO`, the anchor automatically moves to `KPAO`'s latest reading.
  - Single-station / synthetic backfill sources remain anchored to their newest timestamp.
  - `BlendSeriesCache` hit rate remains identical (hot path still caches across minute ticks).
- `desktop/src/test/kotlin/com/weatherwidget/desktop/NowDotStationsPopupTest.kt`:
  - Verify `formatFetchDotAgeExplanation` wording for dominant station (`KNUQ`), multiple stations, and non-station fallback.

### New Integration Tests
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopUiTest.kt`:
  - Update / add `TemperatureGraph` hover test with `KNUQ` (3.8 km @ `10:15`, dominant) and `KSJC` (15.9 km @ `10:20`, newer but minor weight): verify the fetch dot and age label anchor to `KNUQ` (`25m` @ `10:15 am`), hovering shows `KNUQ` and `System time 10:40 am − Observed 10:15 am = 25m`, and the ghost line starts cleanly at the dot.
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopCurrentTempUnificationIntegrationTest.kt` (or new case in existing test):
  - Verify `DesktopWeatherRepository.loadCached` sets `resolved.currentObservedAt` to `ActualsAggregator`'s dominant-anchored timestamp (`KNUQ @ 10:15`) rather than `NwsBlend.timestamp` (`KSJC @ 10:20`).

### Existing Tests Updated
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopWeatherRepositoryTest.kt`: updated `loadCached computes the NWS blend on read and ignores a stored leftover` to assert `currentObservedAt == kpaoTs` (the nearest/dominant 2.0 km station) rather than the farther 3.8 km station's newer timestamp, while still verifying the stale stored `NWS_BLEND` row is ignored.

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Capture a live desktop screenshot hovering over the age label and verify:
  - The age label matches `KNUQ`'s reading age (matching the `knuq … @ …` label on the left).
  - The hover popup shows `KNUQ` and the matching system-time calculation.
  - The pink observed line ends at the dot and the ghost fill starts right at the dot with no gap.
