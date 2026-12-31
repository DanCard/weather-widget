# Clogged Rain Gauge Detection & Active-Rain Precip QC

## User Prompts

1. `The amount of rainfull is not accurate.  It rained very hard yesterday around 9 pm.  Actual rainfall amounts are tiny.`
2. `proceed`

## Verified Evidence & Root Cause

Inspected `~/.local/share/weather-widget/weather.db`, desktop console logs (`~/.local/state/weather-widget/autostart-*.log`), and live 72-hour `aviationweather.gov` METARs for 28 US airports (including all Bay Area stations).

### 1. Nearest station `KNUQ` (Moffett Field, 3.8 km) has a clogged rain gauge since Dec 26 ~16:00

- **Healthy baseline (Dec 20–26 morning):** `KNUQ` matched `KSJC` (15.9 km):
  - Dec 21: `KNUQ` 7.5 mm vs `KSJC` 7.6 mm
  - Dec 25: `KNUQ` 3.8 mm vs `KSJC` 3.2 mm
  - Dec 26 (10:00–15:00 rain): `KNUQ` 8.3 mm vs `KSJC` 10.6 mm
- **Clogged funnel (Dec 26 ~16:00 → Dec 30 19:00, ongoing):**
  - `KNUQ` emits **no `PNO`** (sensor-off remark) and **no `$`** (maintenance flag).
  - **During active rain:** `KNUQ` repeatedly omits the `P` group completely or caps at `P0001` (0.01 in / 0.25–0.3 mm).
    - **Yesterday (Dec 29):** `KNUQ` reported continuous `-RA BR` (visibility down to `3/4SM`) across **9 straight hours (14:15–23:15, 28 reports)**, yet emitted **no `P` group at all in 6 of those 9 hours** — including **20:00, 21:00, and 22:00** (e.g. `KNUQ 300550Z AUTO ... 3/4SM -RA BR OVC004 ... RMK AO2`) — and only `P0001` in the remaining 3 hours (`14:55`, `19:55`, `23:55`).
    - Meanwhile `KSJC` (15.9 km, working FAA ASOS) measured **1.64 in (41.8 mm)** on Dec 29 — including **0.35 in (8.9 mm) at 8 PM, 0.25 in (6.3 mm) at 9 PM, and 0.37 in (9.4 mm) at 10 PM** (`+RA`, `60104`, `70169`) — plus **0.68 in (17.3 mm)** on Dec 30 (`+RA`, 0.19 in at 9 AM, 0.38 in at 10 AM). Open-Meteo recorded **1.07 in (27.1 mm)** on Dec 29 and **0.57 in (14.5 mm)** on the Dec 29–30 night window.
  - **During dry weather:** `KNUQ`'s flooded/clogged funnel slowly drips `P0001`–`P0003` hour after hour under dry skies (`10SM CLR/FEW/SCT/OVC`, zero present-weather rain):
    - Dec 26 16:55–23:55: **8 consecutive** dry hours dripping `P0001`–`P0003`
    - Dec 27 (completely dry day, `KSJC` = 0.00"): **6 dry hours** dripping `P0001`–`P0002` (0.08" phantom rain)
    - Dec 30 00:55–06:55 & 11:55–17:55: **11 dry hours** dripping `P0001` (including 7 straight dry afternoon hours), which also triggered false 3-teardrop `RAIN_NOW` header icons at `13:01`, `14:01`, `15:01`, `16:06` (`wx=none hourMm=0.25→LIGHT/3`).

### 2. Two defects in `:shared` `ObservedPrecip` (and `RainNow`) let `KNUQ` poison all gauge-backed rain actuals

1. **Active precipitation with no `P` group treated as "measured dry (`0.0 mm`)":**
   `ObservedPrecip.measuredDry()` returns `0f` for any `AO2` report without a `P` group or `PNO` — even when the station's own METAR body reports active precipitation (`-RA`, `RA`, `+RA`, `-DZ`, etc.) in that reporting period. Because `KNUQ` (3.8 km) is closer than `KSJC` (15.9 km), `KNUQ`'s bogus `0.0 mm` readings for Dec 29 15:00–18:00 and **20:00–22:00** completely blocked `KSJC`'s real measurements (`8.9`, `6.3`, `9.4 mm`).
2. **No station-level detection / quarantine of a clogged rain gauge:**
   Even with active-rain-no-`P` fixed, `KNUQ`'s capped `P0001` hours during heavy rain (`14:55`, `19:55`, `09:55`, and 7 hours on Dec 28) still outrank `KSJC`'s `1.78 / 3.60 / 4.80 mm`, its dry-hour drips still add phantom rain on dry days (Dec 27, Dec 30 afternoon), and its dry-hour `P0001` drips still falsely trigger `RainNow` header teardrops.

## Proposed Fix (All Shared in `:shared`, Thin Platform Context Reads)

### 1. Per-period active-precipitation semantics (`ObservedPrecip`)

Replace the per-row `measuredDry` fallback in `ObservedPrecip.reportHours()` with per-period aggregation:
- Decode `MetarDecoder.MetarReport` once per unique raw string (`MutableMap<String, MetarDecoder.MetarReport?>`, updating `ActualsAggregator`'s shared cache to match).
- For each `(station, period)`:
  - `measuredMm`: largest `row.precipAmountMm` (falling back to `remarks.hourlyPrecipMm`) in the period.
  - `hasAo2Working`: any row has `remarks.hasPrecipDiscriminator && !remarks.precipSensorOff`.
  - `hasPno`: any row has `remarks.precipSensorOff`.
  - `hasActivePrecipWx`: any row has non-`VC` precipitation in decoded `presentWeather` (`RA`, `DZ`, `SN`, `SG`, `IC`, `PL`, `GR`, `GS`, `UP`) or remarks precip begin/end (`RAB`/`RAE`/`DZB`/`DZE`/`SNB`/`SNE`, etc.).
  - `hasActiveNonDrizzlePrecipWx`: same excluding drizzle-only (`DZ`), so very light drizzle on a healthy AWOS-3PT that never emits `P0000` does not falsely trigger gauge-fault detection.
- Period value before gauge QC:
  - `measuredMm != null` → `measuredMm`
  - `hasActivePrecipWx` (no `P` group) → **unknown (`null`)**, never `0f` (allows a nearby working gauge to supply the hour)
  - `hasAo2Working && !hasPno` → `0f` (measured dry)
  - else → `null`

### 2. Rolling-window clogged/faulty rain gauge detection (`ObservedPrecip`)

Evaluate each report station's gauge health over a rolling window `[period − 24 h, period + 24 h]` (`GAUGE_QC_WINDOW_HOURS = 24L`) so healthy days before a clog (Dec 20–25) and recovered days after maintenance stay trusted automatically:

A station's gauge is marked **suspect** for `period` if either self-contradiction holds within its `±24 h` window:
- **Silent/capped gauge during active rain (`silent_during_rain`):**
  - `>= 2` periods with `hasActiveNonDrizzlePrecipWx && measuredMm == null`
  - **AND** the station's maximum `measuredMm` across all `hasActiveNonDrizzlePrecipWx` periods in the window is `<= 0.60 mm` (`<= ~0.02 in`).
- **Clogged-funnel slow trickle during dry weather (`dry_trickle`):**
  - Across periods with `!hasActivePrecipWx && measuredMm != null && measuredMm > PrecipTrace.MAX_MM`:
    - Every such dry-weather amount is a tiny trickle (`max <= 0.85 mm`, i.e. `<= ~0.03 in`, which excludes stations like `KSNS` whose present-weather sensor is out while its gauge measures real `2–8 mm` rain)
    - **AND** either **`>= 3` consecutive** hours or **`>= 4` total** dry-weather trickle hours occur in the window.

When a station's gauge is suspect for `period`, its precip reading for `period` is omitted from `byHour()` so the next nearest healthy gauge within `MAX_STATION_KM` (25 km) takes over (or the hour stays unknown if none exists).

Benchmarked against all 14 days of local DB data + live 72 h METARs from 28 US airports (`KATL`, `KBOS`, `KDEN`, `KHWD`, `KJFK`, `KLAX`, `KLVK`, `KMIA`, `KOAK`, `KORD`, `KPDX`, `KSEA`, `KSFO`, `KSJC`, `KAPC`, `KCCR`, `KHAF`, `KMOD`, `KMRY`, `KSAC`, `KSCK`, `KSMF`, `KSNS`, `KSTS`): **0 false positives** across all 24 healthy AO2 airports (including snow at `KBOS`/`KJFK`, healthy 20-min AWOS-3PT at `KHAF`, and broken present-weather sensor at `KSNS`), while cleanly quarantining `KNUQ` on Dec 26 evening – Dec 30.

### Verified Before / After on Local DB (Mountain View, Dec 20–30)

| Date | OLD Total | OLD Day | OLD Night | NEW Total | NEW Day | NEW Night | KNUQ Gauge Status |
|---|---:|---:|---:|---:|---:|---:|---|
| 2026-12-20 | 0.07" | 0.04" | 0.00" | 0.09" | 0.06" | 0.00" | healthy |
| 2026-12-21 | 0.30" | 0.03" | 0.30" | 0.30" | 0.03" | 0.30" | healthy |
| 2026-12-25 | 0.15" | 0.00" | 0.15" | 0.15" | 0.00" | 0.15" | healthy during rain |
| 2026-12-26 | 0.51" | 0.44" | 0.00" | 0.42" | 0.42" | 0.00" | `dry_trickle` (drops evening phantom drips) |
| 2026-12-27 | 0.08" | 0.01" | 0.13" | **0.00"** | **0.00"** | **0.00"** | `dry_trickle` (dry day) |
| 2026-12-28 | 0.12" | 0.09" | 0.00" | **0.56"** | **0.55"** | **0.00"** | `silent_during_rain` |
| 2026-12-29 | 0.08" | 0.03" | 0.06" | **1.64"** | **0.66"** | **0.01"** | `silent_during_rain` |
| 2026-12-30 | 0.16" | 0.09" | **0.08"** | **0.68"** | **0.64"** | **1.03"** | `silent_during_rain` (Dec 29 8pm–Dec 30 8am) |

### 3. `RainNow` guard against clogged-funnel phantom drips

- Expose `ObservedPrecip.isGaugeSuspectAt(rows, stationId, api, timestampMs, zone)` (using the same shared detector).
- In `RainNow.resolve(...)`: when the nearest station has no active falling present weather (`stationFallingDrops == null`) and `measuredHourMm != null`, check `ObservedPrecip.isGaugeSuspectAt(...)` over the passed `readings` (if the station's gauge is suspect, suppress the gauge-only `Pxxxx` fallback while keeping active present-weather `-RA`/`RA` detection untouched).
- Widen `AndroidRainNow`'s observation query from `75 min` to `ObservedPrecip.GAUGE_QC_CONTEXT_MS` (24 h) so Android matches desktop (`DesktopWeatherRepository` already passes multi-day `rawObservations` into `desktopRainNow`).

### 4. Platform observation-window parity & automatic `daily_history` rebuild

- **Android `PrecipViewHandler.loadActualPrecipByHourForGraph`:** pad `observationDao.getObservationsInRange` backward by `ObservedPrecip.GAUGE_QC_CONTEXT_MS` (24 h) and forward by `ObservedPrecip.GAUGE_QC_CONTEXT_MS` (clamped at `now + 1 h`) so zoomed-in hourly precip views have the same gauge-QC context as `ActualsAggregator` and desktop `PrecipitationGraph`.
- **`DailyBlendRecomputeRun.WRITE_RULES_VERSION`:** bump `14 → 15` so both Android and desktop automatically rebuild the last 9 days of `daily_history` on the next sync/launch without manual DB edits.
- **Diagnostics:** log `OBSERVED_PRECIP_GAUGE_QC` on state transitions (or at VERBOSE per evaluation) so future clogged-gauge quarantines are immediately visible in logs.
- **Living documentation:** update `arch/daily-history-extremes.md` and `arch/ARCHITECTURE.md` to document active-precip-without-`P` handling and rolling-window clogged-gauge QC.

## Verification & Testing Plan

### New Unit / UI Tests
- `ObservedPrecipTest` (`:shared`):
  - Active `-RA` / `RA` on an `AO2` station with no `P` group is unknown (not `0 mm`), letting a farther working gauge supply the hour.
  - Verbatim 2026-12-29 `KNUQ` + `KSJC` replay (active `-RA` with missing `P` + capped `P0001` at `KNUQ` vs `KSJC` `P0035`/`P0025`/`P0037`): `KNUQ` quarantined by `silent_during_rain`, `KSJC` supplies Dec 29 total & Dec 30 night (~1.03").
  - Clogged-funnel slow drip (`P0001` across 3+ consecutive dry hours with no `RA`/`DZ`): station quarantined (`dry_trickle`), dry day reads `0.00"` from `KSJC` (or `null` if no peer).
  - Non-regression: broken present-weather sensor with working gauge (`KSNS` style `P0008`/`P0032` without `RA`) is **not** flagged (`max > 0.85 mm`).
  - Non-regression: healthy AWOS-3PT (`KHAF` / Dec 20–25 `KNUQ` with 1 isolated onset `-RA` without `P`, or 2 non-consecutive dry `P0001` hours) is **not** flagged; rolling window keeps healthy Dec 21 readings intact even when Dec 29 is clogged in the same batch.
  - Non-regression: drizzle-only (`-DZ`) without `P` does not trigger `silent_during_rain`.
- `RainNowTest` (`:shared`):
  - Clogged-funnel dry-hour `P0001` drip (preceded by dry-trickle / silent-rain context) does **not** turn on header teardrops, while active `-RA` from the same station **does** still turn on teardrops.

### New Integration Tests
- `ActualsAggregatorObservedRainTest` (`:shared`): end-to-end `ActualsAggregator.aggregate` over a multi-day `KNUQ` (healthy day + clogged storm day) + `KSJC` fixture verifying `daily_history.precipAmountMm / precipDayMm / precipNightMm` uses `KNUQ` on the healthy day and switches to `KSJC` on the clogged storm day.
- `DailyBlendRecomputeRunTest` / SQLite host integration check: verify bumping `WRITE_RULES_VERSION` invalidates cached day signatures and rewrites stored `daily_history` precip totals on real SQLite (`DesktopWeatherDao` / Room contract).

### Existing Tests Updated
- Verify all existing tests in `ObservedPrecipTest`, `ActualsAggregatorObservedRainTest`, `RainNowTest`, `PrecipViewHandlerTest`, `RainAccuracyRunnerTest`, `HourlyActualsArchiveRunTest`, and `DailyBlendRecomputeRunTest` pass (no weakening of assertions).

### Runtime Verification & End-of-Task Gate
1. Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
2. Verify on live desktop DB (`~/.local/share/weather-widget/weather.db`) after daemon startup/recompute that `daily_history` for Dec 28–30 updates from `0.08"`/`0.08"` to `~0.56"` / `~1.64"` / `~1.03"` night and `~0.64"` today, and check desktop & emulator screenshots / `RAIN_NOW` logs.
