# Sim Loop Phase 2: High-Res HRRR 3 km Simulated Radar + Source Switcher

Date: 2026-12-04
Follows: `plans/261204-sim-loop-open-meteo-always.md` (Phase 1, committed `d5939aec3`)

## User Prompts

1. `Brainstorm on ideas on how to fix the sim loop button.  I'm thinking just use open meteo all the time.  Any other ideas?`
2. `Lets start with 1 then after 1 finished move to 2`
3. `Can you document somewhere or in the plan the different brainstorm ideas you had?`
4. `Is there an option to increase shared code between android and desktop?  Why have different code for pill availability and routing?`
5. `yes`
6. `Can you write to agents.md and or elsewhere to always try to maximize shared code?`
7. `commit`
8. `proceed`
9. `I'm not sure I understand the plan, can you add more overview or context to the early part of te plan?`
10. `proceed`
11. `Describe at a very high level how phase 2 improved things`
12. `Is that info in the plan?  If not add it to the plan`

## Overview & Context (Plain-Language Walkthrough)

### High-Level Summary of Improvements

Phase 2 upgrades the **Sim loop** button in the US from a slow, coarse rain-blob map into a fast, high-definition **future radar** viewer—while keeping Open-Meteo one tap away:

- **Much sharper storms (3 km vs. ~120 km):** Instead of smoothing rain across a coarse 15×15 grid of points, US locations now default to NOAA's **HRRR 3 km** simulated radar, showing actual shower bands, coastal cells, and terrain detail out to 18 hours.
- **~5–10× faster to open:** Loading HRRR takes **~1.7–1.9 seconds** (measured live on emulator; instant from cache on reopen), compared to **10–20 seconds** for a cold Open-Meteo grid query—and it avoids consuming Open-Meteo's per-minute IP rate limit.
- **Rain vs. snow vs. ice view:** A new **Type** button distinguishes upcoming **rain, snow, wintry mix, and ice** (not just rain intensity).
- **Best of both worlds in one screen:** Users can toggle between **HRRR 3 km** (sharp 0–18 h future radar) and **Open-Meteo** (48-hour outlook, rain chance `%`, and 48 h storm total) with identical map framing, plus a one-tap **Use Open-Meteo** fallback if HRRR fails. Outside the US, it stays seamlessly on Open-Meteo with no extra clutter.
- **One shared implementation:** Both Android and desktop run on the same `:shared` engine (`RainMapSession` + `HrrrForecastRepository`), keeping behavior and visuals identical across platforms.

### Why Phase 2?

Phase 1 fixed the broken **Sim loop** button by routing it to the **Open-Meteo** rain map everywhere. Open-Meteo is great for a 48-hour global outlook (rain rate, rain chance `%`, and 48 h storm total), **but it has two inherent limits**:

1. **Blobby resolution:** Open-Meteo's API returns numbers at a `15×15` grid of points (~120 km apart in Wide view, ~30 km apart in Detail view), so small rain bands and mountain snow/rain lines get smoothed into soft blobs.
2. **Slow cold load:** Fetching 225 locations in one request takes **10–20 seconds** on a cold load and uses a big chunk of Open-Meteo's per-minute IP quota.

In Phase 2, we evaluated free public government forecast map servers that publish **pre-rendered high-resolution model maps** (no API key, Play-Store safe). Live probing showed that **NOAA's HRRR model** (served by Iowa State University's public IEM service) is a huge upgrade for US locations: it draws **3 km simulated future radar** out to **18 hours**, loads in **~2 seconds total**, and shows exact rain vs. snow vs. ice bands. Meanwhile, the Canadian (ECCC GeoMet) server rate-limited us after 5 requests and the German (DWD ICON-EU) server took 2.5–10 seconds *per frame* with poor dark-mode colors—so Phase 2 focuses cleanly on adding **HRRR 3 km** alongside **Open-Meteo**.

### What Changes for the User

There is still **one Sim Loop button** and **one Rain Map viewer** on both Android and desktop:

- **Inside the contiguous US (e.g., Mountain View, Seattle, NYC):**
  - Tapping **Sim loop** opens the viewer directly on **HRRR 3 km** (fast ~2 s load, crisp 3 km simulated radar, 0 → +18 h):
    - A small toggle lets you flip between **`HRRR 3km`** and **`Open-Meteo`** at any time. Both use the **exact same map box (`±8°` Wide / `±2°` Zoom in)**, so coastlines don't jump when you compare them.
    - On **HRRR 3 km**, the layer buttons are:
      - **`Radar`** — standard simulated radar reflectivity (light green → yellow → red heavy rain/storms).
      - **`Type`** — precipitation type (rain in green, snow in blue, wintry mix/ice in pink/orange).
    - The header shows the model run (`Map: HRRR 3 km · run 9:00 AM`) and the frame lead time (`Valid: Fri, Dec 4, 2:00 PM` / `Simulated radar · +5 h`).
    - If HRRR ever fails to load, the error banner offers both **Tap to retry** and a quick **Use Open-Meteo** switch.
  - Tap **`Open-Meteo`** anytime you want the **48-hour forecast**, **Chance `%`**, or **48-hour Total accumulation** (`Amount` | `Chance` | `Total`), working identically to Phase 1.
- **Outside the contiguous US (e.g., Kyiv, Europe, Alaska, Hawaii):**
  - HRRR only covers the contiguous US, so the viewer opens **Open-Meteo** directly with **no source toggle shown**—zero extra clutter and identical to Phase 1.

### High-Level Architecture (How It Stays Shared)

Instead of building a second viewer, both Android (`OpenMeteoRainLoopActivity` + `RainMapView`) and desktop (`OpenMeteoRainLoopWindow`) stay thin shells over the same `:shared` brain:

```text
Sim Loop tap (Android / Desktop)
        │
        ▼
RainMapSession (:shared)  ── owns active source, playback loop, zoom, errors, caching
   ├── source = HRRR (CONUS default)  ──► HrrrForecastRepository (:shared)
   │                                      fetches 19 hourly 400×400 EPSG:4326 PNGs
   │                                      (REFD radar or REFP rain/snow/ice) + disk cache
   └── source = OPEN_METEO (48h/global) ─► RainGridRepository (:shared)
                                          fetches 15×15 48h JSON grid (Amount/Chance/Total)
        │
        ▼
BaseMap + RainMapStyle + RainMapFormatting (:shared)
   └── Android RainMapView / Desktop RainMapCanvas simply draw the active frame + coastlines + pin
```

## Live Probe Evidence (2026-12-04)

All three Phase 2 candidate public meteorological map services were probed live from this machine before choosing an architecture:

| Service | Product & Resolution | Coverage & Lead Time | Measured Live Result | Decision |
|---|---|---|---|---|
| **IEM HRRR** (`mesonet.agron.iastate.edu`) | **3 km** simulated radar reflectivity (`REFD`) & **rain/snow/ice precip type** (`REFP`); transparent `EPSG:4326` WMS PNGs | CONUS (`24°..50°N`, `-126°..-66°W`); 18 h from hourly run (15-min steps 0–18 h) + up to 36 h from 00/06/12/18Z runs | `refd_0000.json` (113 B): **212–223 ms** (`model_init_utc`, `model_forecast_utc`); 400×400 `GetMap` PNG (10–25 KB): **315–382 ms**; razor-sharp 3 km echoes verified visually (`probe-hrrr-refd.png`, `probe-hrrr-refp.png`); zero API key, no 429s | **Adopt for Phase 2** (CONUS default, with instant toggle to Open-Meteo 48 h) |
| **DWD GeoServer** (`maps.dwd.de`) | 7 km ICON-EU (`TOTPREC01H`) & 25 km ICON Global (`TOTPREC03H`) | Europe incl. Ukraine (`29.5°..70.5°N`, `-23.5°..62.5°E`) & Global; 1 h / 3 h steps | **~10 s** default (IPv6 fallback) and **2.5–3.3 s per single frame** even forced to IPv4; default WMS style uses opaque grey/pale yellow that reads poorly on dark base maps | **Defer** — too slow per-frame for a snappy loop and poor dark-mode styling |
| **ECCC MSC GeoMet** (`geo.weather.gc.ca`) | 2.5 km HRDPS / 10 km RDPS / 15 km GDPS | Canada / North America / Global | `GetCapabilities` took **2–20 s**, `GDPS` timed out at 20 s, and server returned **HTTP 429 Too Many Requests** after 5 sequential requests | **Eliminated** — rate-limited and too slow |

### Key Takeaways from Probes

1. **IEM HRRR is ~10× faster and ~10× sharper than Open-Meteo's cold grid in CONUS:** 19 hourly frames (`0..18 h`, `refd_0000`..`refd_1080`) fetched at `PARALLEL = 4` complete in ~1.5–2 s (~200–400 KB total), with exact `EPSG:4326` alignment to our existing offline Natural Earth `BaseMap` (zero Web Mercator reprojection needed).
2. **Exact framing match with Open-Meteo:** Using the same Wide (`±8°`) and Detail (`±2°`) equirectangular boxes (`RainGridSpec.WIDE` / `DETAIL`) lets users flip between **HRRR 3 km (0–18 h)** and **Open-Meteo (0–48 h)** without the map jumping or shifting coastlines.
3. **Outside CONUS:** Locations outside HRRR's bounding box (`24.5°..49.5°N`, `-125.5°..-66.5°W`) continue using **Open-Meteo** seamlessly with no extra UI chrome.

## Goals (Phase 2)

1. **Add IEM HRRR 3 km simulated radar (`REFD` + `REFP`) inside the unified Sim Loop viewer** on both Android and desktop, maximizing `:shared` code.
2. **Default to HRRR 3 km inside CONUS** (fast ~2 s load, crisp 3 km future radar out to 18 h) with a one-tap source toggle to **Open-Meteo 48 h** (`Amount` / `Chance` / `Total`)—plus a one-tap `"Use Open-Meteo"` fallback if HRRR fails.
3. **Support both `Radar` (`REFD`, intensity) and `Type` (`REFP`, rain/snow/ice) layers** and **Wide (`±8°`) / Detail (`±2°`) zoom** on HRRR, cached on disk per `(product, model_init_utc, zoom, leadMin)`.
4. **Keep Android and desktop as thin shells over `:shared`**, reusing `RadarImageDecoder` / `ArgbImage` / `BaseMap` / `RainMapSession` / `RainMapFormatting` / `RainMapStyle`.

## Design

### 1. Shared `:shared` (`com.weatherwidget.shared.rainmap`)

- **`HrrrForecastRepository.kt` (new):**
  - `enum class HrrrProduct(val id: String, val cgi: String)` with `RADAR("refd", "refd.cgi")` and `PRECIP_TYPE("refp", "refp.cgi")`.
  - `object HrrrCoverage`: `contains(lat: Double, lon: Double): Boolean` (`lat in 24.5..49.5 && lon in -125.5..-66.5`).
  - `data class HrrrFrame(val leadMinutes: Int, val validEpochMs: Long, val image: ArgbImage)`.
  - `class HrrrLoop(val product: HrrrProduct, val box: RadarBox, val runInitMs: Long, val frames: List<HrrrFrame>, val fetchedAtMs: Long)`.
  - `load(lat: Double, lon: Double, product: HrrrProduct, detail: Boolean)`:
    1. Fetch tiny 113-byte JSON manifest `https://mesonet.agron.iastate.edu/data/gis/images/4326/hrrr/${product.id}_0000.json` (cached for 10 min) to parse `model_init_utc`.
    2. Build hourly lead schedule `0, 60, 120, …, 1080` minutes (19 frames, 0–18 h), skipping frames already more than 30 min in the past so the loop starts right at the current hour.
    3. Compute `box = RadarBox.around(lat, lon, halfLatDeg = if (detail) RainGridSpec.DETAIL.halfSpanLatDeg else RainGridSpec.WIDE.halfSpanLatDeg)`.
    4. Fetch `400×400` `EPSG:4326` WMS `GetMap` PNGs (`https://mesonet.agron.iastate.edu/cgi-bin/wms/hrrr/${product.cgi}?SERVICE=WMS&VERSION=1.1.1&REQUEST=GetMap&LAYERS=${product.id}_<MMMM>&STYLES=&SRS=EPSG:4326&BBOX=<minLon>,<minLat>,<maxLon>,<maxLat>&WIDTH=400&HEIGHT=400&FORMAT=image/png&TRANSPARENT=TRUE`) with `Semaphore(4)`, `REQUEST_TIMEOUT_MS = 20_000L`, `noRetry()`, decoding via existing shared `RadarImageDecoder`.
    5. Cache valid decoded PNGs on disk under `hrrr_<sha1(product|runInitMs|bbox|leadMin)>.png` (only after successful decode so corrupt responses never poison cache), pruning files older than 3 hours.
    6. Partial frame failures are skipped so the loop still plays; 0 frames loaded throws `NoHrrrFramesException` → `RainLoopLoadError.noFrames(HOST, asked)`.
    7. Log `HRRR_FETCH product=… run=… zoom=wide|detail frames=… downloaded=… cached=… failed=… ms=…`.
- **`RainMapSession.kt` (extended):**
  - Add `enum class RainMapSource { HRRR, OPEN_METEO }`.
  - Accept optional `hrrrRepo: HrrrForecastRepository? = null`.
  - Extend `RainMapState`:
    - `source: RainMapSource` (defaults to `HRRR` when `hrrrRepo != null && HrrrCoverage.contains(lat, lon)`, else `OPEN_METEO`).
    - `hrrrAvailable: Boolean` (true when `hrrrRepo != null && HrrrCoverage.contains(lat, lon)`).
    - `hrrrLoop: HrrrLoop? = null`
    - `hrrrProduct: HrrrProduct = HrrrProduct.RADAR`
    - Keep `grid: RainGrid?`, `layer: RainLayer`, `detail`, `pos`, `nowPos`, `playing`, `secondsPerHour`, `loading`, `error`.
  - Unified operations in `RainMapSession`:
    - `load(lat, lon)` loads the active `source` (HRRR or Open-Meteo).
    - `selectSource(lat, lon, targetSource)` switches between `HRRR` and `OPEN_METEO`, keeping previously loaded data cached on disk and preserving/resetting `pos` cleanly.
    - `selectHrrrProduct(lat, lon, product)` switches between `RADAR` (`REFD`) and `PRECIP_TYPE` (`REFP`), preserving lead time where possible.
    - `toggleZoom(lat, lon)` works identically for BOTH HRRR and Open-Meteo—including reverting `detail` on failed zoom switch!
    - `advanceTick()`: on Open-Meteo wraps to `nowPos`; on HRRR advances through `0..frames.lastIndex` at the user's `secondsPerHour` speed and wraps back to `0` (start of forecast).
    - `maxPos` and `currentEpochMs` work uniformly for both sources.
- **`RainMapFormatting.kt` (extended):**
  - Add `HrrrReadout(val validTimeText: String, val leadHours: Int, val runTimeText: String)` and `hrrrReadout(loop, frameIndex, zoneId, locale, use24HourClock)`.
  - Add `hrrrLegend(product: HrrrProduct)`:
    - `RADAR`: standard reflectivity intensity swatches (`Light`, `Mod`, `Heavy`, `Severe` in IEM's dBZ green/yellow/orange/red/magenta tones — or `15 / 30 / 45 / 55+ dBZ`).
    - `PRECIP_TYPE`: categorical swatches (`Rain` green, `Snow` blue, `Mix` purple/pink, `Ice` orange/red) so users immediately know what the colors mean.
- **`ApiUsageClassifier.kt`:**
  - Add `mesonet.agron.iastate.edu` classification (`hrrr/meta`, `hrrr/map`) if appropriate so API usage stats cleanly account for HRRR calls.

### 2. Android `:app`

- **`RainMapView.kt`:**
  - Support drawing either `grid: RainGrid` (Open-Meteo raster under coastlines) OR `hrrrLoop: HrrrLoop` + `hrrrFrameIndex: Int` (pre-rendered `ArgbImage` frame drawn under `BaseMap` coastlines, matching `RadarMapView` so heavy echoes never obscure coastlines!).
  - Reuse a single `Bitmap` buffer for frame rendering to avoid GC churn on every tick.
- **`OpenMeteoRainLoopActivity.kt` & `activity_open_meteo_rain_loop.xml`:**
  - Pass `HrrrForecastRepository(httpClient, File(cacheDir, "hrrr"), ::decodeAndroidPng)` into `RainMapSession`.
  - When `state.hrrrAvailable` is true, show a compact source switcher row/chips (`HRRR 3km` | `Open-Meteo`) above or beside the controls; hide it outside CONUS.
  - Dynamically bind the layer buttons to `Radar` | `Type` when on `HRRR` and `Amount` | `Chance` | `Total` when on `OPEN_METEO`.
  - Show `"Map: HRRR 3 km · run 9:00 AM"` in `tvSource` and `"Simulated radar · +4 h"` in `tvHere` when on `HRRR`.
  - On HRRR load error, show the explicit error + `"Tap to retry"` AND offer a quick button/action to switch to `Open-Meteo`.
  - Add localized strings for the new HRRR labels (`HRRR 3km`, `Open-Meteo`, `Radar`, `Type`, `Rain`, `Snow`, `Mix`, `Ice`, `Map: HRRR 3 km · run %1$s`, `Simulated radar · +%1$d h`) across all 20 `values*/strings.xml` locales.

### 3. Desktop `:desktop`

- **`OpenMeteoRainLoopWindow.kt`:**
  - Pass `HrrrForecastRepository(httpClient, File(userHome, ".cache/weather-widget/hrrr"), ::decodeDesktopPng)` into `RainMapSession` (reusing `RadarWindow`'s `ImageIO` PNG decoder!).
  - Mirror Android's exact controls: `HRRR 3km` | `Open-Meteo` switcher when `state.hrrrAvailable`, `Radar` | `Type` buttons on HRRR, `Amount` | `Chance` | `Total` on Open-Meteo, `Zoom in/out`, unified legend, and `RainMapCanvas` rendering either `RainGrid` or `HrrrLoop` frames with `BaseMap` lines drawn over HRRR echoes.
  - Window title reflects active source (`"Rain Map · HRRR 3 km"` / `"Rain Map · Open-Meteo"`).

### 4. Living Documentation

- Update `arch/ARCHITECTURE.md` (Rendering and interaction — Sim Loop section) and `arch/forecast-and-observation-cadence.md` (HTTP timeout override table for `HrrrForecastRepository`, `20_000` ms `noRetry()`).

## Verification Plan

### New Integration Tests
- **`HrrrForecastRepositoryTest` (`:shared`):** End-to-end `HrrrForecastRepository` wired to Ktor `MockEngine` + real `TemporaryFolder` disk cache + real PNG bytes decoded via `ImageIO` decoder:
  - Verifies metadata JSON parsing, past-hour filtering, `EPSG:4326` `BBOX` ordering (`minLon,minLat,maxLon,maxLat` for WMS 1.1.1), `REFD` vs `REFP` URLs, disk-cache hit on reopen, corrupt PNG not cached, partial-frame tolerance, and `NoHrrrFramesException` when all frames fail.
- **`RainMapSessionHrrrIntegrationTest` (`:shared`):** Real `RainMapSession` wired to BOTH `HrrrForecastRepository` and `RainGridRepository` (Ktor `MockEngine` + disk cache):
  - CONUS location defaults to `HRRR`, switches to `PRECIP_TYPE`, zooms `WIDE ↔ DETAIL` (with zoom-revert on error), switches to `OPEN_METEO` and back to `HRRR`, and verifies non-CONUS location (Kyiv) defaults to `OPEN_METEO` with `hrrrAvailable = false`.
- **`OpenMeteoRainLoopActivityRobolectricTest` (`:app`):** Extend Robolectric integration tests to launch inside CONUS (HRRR default → switch `Radar`/`Type` → toggle `Open-Meteo` → switch `Amount`/`Chance`/`Total`) and outside CONUS (Kyiv → Open-Meteo only, source switcher hidden).
- **`OpenMeteoRainLoopWindowTest` (`:desktop`):** Extend Compose UI integration test to verify CONUS HRRR default, `Radar`/`Type` switch, `HRRR ↔ Open-Meteo` switch, and non-CONUS hiding the source switcher.

### New Unit / UI Tests
- **`HrrrCoverageTest` / `RainMapTest` (`:shared`):** `HrrrCoverage.contains` boundary checks (Mountain View, Seattle, NYC, Miami = true; Kyiv, London, Anchorage, Honolulu = false), `RainMapFormatting.hrrrReadout`, and `RainMapFormatting.hrrrLegend` for both `RADAR` and `PRECIP_TYPE`.

### Existing Tests Updated
- **`LocaleResourceParityTest` (`:app`):** Verify 100% key parity across all 20 locales after adding HRRR strings.
- **`ApiUsageClassifierTest` (`:shared`):** Verify `mesonet.agron.iastate.edu` classification if added.

### Runtime Verification & End-of-Task Gate
1. Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
2. **Android emulator verification (`emulator-5554`):** Tap **Sim loop** on the precipitation graph in Mountain View (CONUS), confirm **HRRR 3 km** loads rapidly (~2 s) with crisp simulated radar echoes over California coastlines, capture screenshots of `Radar` (`REFD`), `Type` (`REFP`), `Zoom in`, and switching to `Open-Meteo` (`Amount`/`Total`), verifying no button wrapping or clipping.
3. **Desktop verification:** Launch desktop app, open **Sim loop**, verify `HRRR 3 km` renders cleanly with `Radar`/`Type`, `Zoom in/out`, and `Open-Meteo` switching.
