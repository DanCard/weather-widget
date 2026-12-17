# Plan: Aviation TAF fog/stratus lift-time fallback for NWS (`aviationweather.gov/api/data/taf`)

## User Prompts

1. > When is the fog expected to lift?
2. > Should we surface this information somewhere in the widget?
3. > The fog indicator just disappeared on daily forecast view, desktop, but I still see plenty of fog.
4. > I'm wondering if we should combine low overcast with single station blind spot to surface something.
5. > Lets do both.  For surfacing the combined signal, lets indicate only light fog at most if local station doesn't indicate fog.
6. > go
7. > On desktop there is no indication when the fog will lift or when the sun will shine.
8. > > aviationweather.gov/api/data/taf, where KSJC  explicitly forecasts BKN006 → SCT020 at 12p
   > Yes, sounds interesting
9. > commit when you think appropriate
10. > I approve the plan

## Evidence

Live observations and API responses for Mountain View (`37.417, -122.089`) on **2026-12-17 ~10:20 PST**:

1. **Observed outside:** `KNUQ` (`3.8 km`, `AUTO`) is `7SM OVC004` (400 ft ceiling) and `KPAO` (`6.1 km`) is `5SM BR BKN008`. With `plans/261217-low-overcast-fog-corroboration-and-lift.md` deployed, NWS's daily bar keeps Today's light-fog ellipse (`level=2, vis=5.0, top=50°F`), and Open-Meteo/Tomorrow.io headers show `Fog lift 1p`.
2. **NWS header gap:** NWS's automated gridded hourly forecast says `10:00 Sunny (15% cloud)` — completely missing the shallow South Bay stratus deck — so NWS's header stays blank (`fog=null`) even though NWS is the user's primary source.
3. **NWS's own Bay Area Aviation TAF (`https://aviationweather.gov/api/data/taf?bbox=37.067,-122.529,37.767,-121.649&format=json`, no API key, already pre-parsed JSON):**
   - **`KSJC` (15.9 km):** `TAF KSJC 171750Z 1718/1818 VRB03KT P6SM BKN006 BKN030 FM172000 33003KT P6SM SCT020 FM180600 15005KT P6SM FEW010`
     - `fcsts[0]` (`10:00–12:00 PST`): `clouds=[{cover: BKN, base: 600}, {cover: BKN, base: 3000}]`, `visib="6+"`
     - `fcsts[1]` (`FM`, `12:00–22:00 PST`): `clouds=[{cover: SCT, base: 2000}]`, `visib="6+"` → **explicitly clears at 12:00 PM PST (`Fog lift 12p`)**.
   - **`KSFO` (32.8 km):** `OVC009` → `FM171900 BKN015` → `FM172030 FEW010` (`12:30 PM PST`).
   - **`KLVK` (39 km, inland):** `FEW250` (clear; does not corroborate coastal stratus).

## Design

Mirror the proven `RadarNowSample` / `RadarNowSampler` / `Store` architecture (`plans/261115-header-rain-now-dots.md`): all API parsing, caching rules, and lift resolution live in `:shared`, with tiny platform `Store` adapters (SharedPreferences on Android, atomic cache file on Desktop) — **zero DB schema migrations** and **zero new localized strings**.

### 1. Shared TAF API & Model (`AviationWeatherApi.kt` + `TafForecast.kt` in `:shared`)

- Add `fetchTafs(bbox: String): FetchOutcome<List<TafReport>>` + pure `parseTafs(json, body)` to [AviationWeatherApi.kt](file:///home/dcar/projects/weather-widget/shared/src/main/kotlin/com/weatherwidget/data/remote/AviationWeatherApi.kt), reusing `AviationWeatherBbox.forLocation(lat, lon, step = 0)` (~39 km box) and defensive `doubleOrNull`/`longOrNull` JSON parsing:
  - `TafReport(icaoId, lat, lon, issuedAtMs, validFromMs, validToMs, periods: List<TafPeriod>, rawTaf: String?)`
  - `TafPeriod(timeFromMs, timeToMs, changeType: String?, visibilityMi: Float?, wxString: String?, ceilingFeet: Int?)`
    - `visib`: `"6+"` → `10f`, numeric floats/ints and fractions (`"1/2"`, `"1 1/2"`) parsed defensively.
    - `ceilingFeet`: minimum of `vertVis` (feet) and any `clouds` layer with `cover in {"BKN", "OVC", "VV"}` (`base` in feet); `null` when sky is `SKC`/`CLR`/`FEW`/`SCT`.
- Add `TafSnapshot(lat, lon, fetchedAtMs, reports: List<TafReport>)` with compact JSON `encode()`/`decode()` and `atSite(snapshot, lat, lon)` using `LocationMatch` (same contract as `RadarNowSample`).

### 2. Shared TAF Refresh Runner & Platform Stores (`TafRefreshRunner.kt` in `:shared`)

- `interface TafStore { fun read(): TafSnapshot?; fun write(snapshot: TafSnapshot) }`
  - **Android (`AndroidTafStore.kt`):** SharedPreferences `"aviation_taf"`, key `"last_snapshot"`.
  - **Desktop (`DesktopTaf.kt` / `FileTafStore`):** `$XDG_CACHE_HOME/weather-widget/taf-cache.json` with atomic temp-file write + rename (daemon writes, UI reads).
- `TafRefreshRunner(api: AviationWeatherApi, store: TafStore, clock: () -> Long)` in `:shared`:
  - **Smart low-traffic cadence (zero wasted calls on clear days):**
    - Fetches `AviationWeatherApi.fetchTafs(AviationWeatherBbox.forLocation(lat, lon))` when **active fog or low ceiling is observed** (`ActiveFogLift.hasActiveFogOrLowStratus(observations, nowMs)`) AND cached snapshot at this site is missing or older than **45 min** (`ACTIVE_REFRESH_MS`), **OR** when cached snapshot is missing or older than **3 h** (`IDLE_REFRESH_MS`, since TAFs update every 6 h with occasional amendments).
    - **Failure backoff (`FAILURE_BACKOFF_MS = 15 min`)** in memory so transient `aviationweather.gov` 502s never spam retries.
    - Logs `TAF_FETCH` (`INFO` on store update, `DEBUG`/`WARN` on failure).
  - **Platform hookup (right alongside existing `RadarNowSampler`):**
    - **Android:** `CurrentTempRepository` invokes `tafRefreshRunner.refreshIfDue(lat, lon, observations)` during observation refreshes.
    - **Desktop:** `DesktopWeatherService` invokes `tafRefreshRunner.refreshIfDue(lat, lon, observations)` during daemon/startup observation refreshes.

### 3. Shared TAF Lift Resolution (`TafLiftResolver.kt` + `ActiveFogLift.kt` in `:shared`)

- Pure `:shared` `TafLiftResolver.resolveLiftTimeMs(snapshot, lat, lon, nowMs, zone, maxLookaheadMs, windowEndMs)`:
  - Validates `snapshot` matches `(lat, lon)` (`TafSnapshot.atSite`) and is fresh (`nowMs - snapshot.fetchedAtMs <= MAX_SNAPSHOT_AGE_MS = 6h`).
  - Ranks valid (`validToMs > nowMs`) TAF reports within **`MAX_TAF_DISTANCE_KM = 35.0`** of `(lat, lon)` by distance ascending (`KSJC 15.9 km` before `KSFO 32.8 km`).
  - For each candidate TAF (nearest corroborating airport wins):
    - Considers only **prevailing** periods (`changeType == null || changeType == "FM" || changeType == "BECMG"`), ignoring transient `TEMPO`/`PROB` overlays.
    - Finds the prevailing period covering `nowMs` (or starting within `1 h` ahead of `nowMs`, handling newly issued `17:50Z` TAFs whose `validFrom` is `18:00Z`).
    - Requires that period to **corroborate** fog or low stratus: `wxString` contains `FG`/`BR`, OR `visibilityMi <= 3 SM`, OR `ceilingFeet <= 1,500 ft` (`KSJC BKN006` = 600 ft matches; inland `KLVK FEW250` does not).
    - Scans subsequent prevailing periods before `minOf(nowMs + maxLookaheadMs, windowEndMs)` for the first **cleared** period: no `FG`/`BR`, `visibilityMi == null || visibilityMi > 3 SM`, and `ceilingFeet == null || ceilingFeet > 1,500 ft` (e.g., `SCT020`, `FEW010`, `CLR`).
    - Returns `period.timeFromMs` for `FM` (or `period.timeToMs` for `BECMG`, when the transition completes), paired with `icaoId` (`"KSJC"`).
- **Wire into `ActiveFogLift.resolve(..., tafSnapshot: TafSnapshot? = null)`:**
  - **Strict NWS scope (`displaySourceId == WeatherSource.NWS.id`):** in the US, TAFs are written by the local NWS Weather Forecast Office (e.g. `KMTR` for `KSJC`/`KSFO`), so falling back to the nearest NWS TAF when NWS's gridded hourly forecast missed active fog/stratus keeps **100% pure NWS data** and never leaks into Open-Meteo, Tomorrow.io, Google Weather, WeatherAPI, OWM, or Silurian.
  - **Priority 1 (active dense fog):** NWS hourly fog clearing first; if `null`, fall back to `TafLiftResolver` (within `LOOKAHEAD_HOURS`).
  - **Priority 3 (active low stratus / corroborated light fog):** NWS hourly fog clearing → NWS hourly low-cloud clearing → `TafLiftResolver` (within daytime `STRATUS_LOOKAHEAD_HOURS` before sunset).
  - **Header callers (both platforms, 2-line glue each):**
    - Android `AndroidActiveFogLift.resolve`: passes `AndroidTafStore(context).read()`.
    - Desktop `DesktopWidgetHeader`: passes `DesktopTaf.store.read()`.
  - **Result on Mountain View today (10:20 AM):**
    - **NWS** → **`Fog lift 12p`** (from `KSJC FM172000 SCT020`)!
    - **Open-Meteo** & **Tomorrow.io** → **`Fog lift 1p`** (their own hourly cloud cover).
    - **OWM** → **`Fog lift 2p`** (its own hourly cloud cover).
    - **Google Weather / Silurian / WeatherAPI** → blank.

### 4. Living Documentation

- Update [arch/ARCHITECTURE.md](file:///home/dcar/projects/weather-widget/arch/ARCHITECTURE.md) (`ActiveFogLift` section) and [arch/forecast-and-observation-cadence.md](file:///home/dcar/projects/weather-widget/arch/forecast-and-observation-cadence.md) (TAF fetch cadence & cache file/prefs) to document the NWS Aviation TAF fallback.

## Verification & Testing

### New Unit / UI Tests
- `AviationWeatherTafParseTest` (`:shared`):
  - Parse captured 2026-12-17 live JSON (`KLVK`, `KSJC`, `KSFO`), verifying `BKN006` (`600 ft`), `SCT020` (`ceilingFeet = null`), `"6+"` visibility, fractional visibility (`"1/2"`, `"1 1/2"`), `vertVis`, and `TEMPO`/`FM`/`BECMG` change types.
  - `TafSnapshot` JSON `encode()`/`decode()` round-trip and `LocationMatch` `atSite` filtering.
- `TafLiftResolverTest` (`:shared`):
  - Dec 17 live Mountain View (`KSJC 15.9 km BKN006 → FM 12:00 SCT020`, `KSFO 32.8 km OVC009 → FM 12:30 FEW010`, `KLVK 39 km FEW250`): picks nearest corroborating `KSJC` → `12:00 PM` (`Fog lift 12p`).
  - Nearest TAF clear (`FEW250`) falls through to second corroborating TAF within `35 km`; beyond `35 km` returns `null`.
  - `TEMPO` fluctuations do not prematurely claim clearing or mask prevailing clearing; `BECMG` uses `timeToMs`.
  - Stale snapshot (`> 6 h`), expired `validToMs`, nighttime/post-sunset clearing, and all-day low ceiling return `null`.
- `ActiveFogLiftTest` (`:shared`):
  - NWS with `KNUQ OVC004` + `KPAO 5SM BR` + NWS hourly `15% Sunny` + `KSJC` TAF snapshot → returns `Kind.LIFT` at `12:00 PM` (`"Fog lift 12p"`).
  - Strict source isolation: Google Weather / WeatherAPI / Silurian with the exact same `KSJC` TAF snapshot return `null`; Open-Meteo keeps its own `1p` hourly lift time.
  - NWS hourly forecast takes precedence over TAF when NWS hourly itself has fog/overcast clearing.

### New Integration Tests
- `TafStoreContract` (`:shared` `testFixtures`) implemented by:
  - `AndroidTafStoreRoboTest` (`:app`, SharedPreferences persistence across instances)
  - `FileTafStoreTest` (`:desktop`, atomic file write/read across instances)
- `TafRefreshRunnerTest` (`:shared`, Ktor `MockEngine` + real `AviationWeatherApi.fetchTafs` + `TafRefreshRunner` + `ActiveFogLift.resolve`): end-to-end fetch → cache → active refresh cadence (`45 min`) vs idle cadence (`3 h`) vs failure backoff (`15 min`) → `"Fog lift 12p"`.
- `DailyHeaderFogRoboTest` (`:app`, Robolectric): verify NWS `DailyHeaderResolver` displays `"Fog lift 12p"` when backed by the cached `KSJC` TAF snapshot and `"Fog lift 1p"` on Open-Meteo.

### Existing Tests Updated
- None expected (`tafSnapshot: TafSnapshot? = null` defaults to `null` in `ActiveFogLift.resolve`, preserving all existing callers and tests).

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live on Desktop (`autostart-*.log` `HEADER_CONTENT` + `~/.cache/weather-widget/taf-cache.json`) and Android devices (`logcat` `TAF_FETCH` / `HEADER_CONTENT`) that **NWS** fetches the `KSJC` TAF and surfaces **`Fog lift 12p`** while active low overcast persists (or verify via live `taf-cache.json` + logs if the fog has already burned off by completion time).
