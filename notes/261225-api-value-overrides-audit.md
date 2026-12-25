# Audit of API Value Overrides and Reinterpretations

Date: 2026-12-25

Audit of every place in `:shared` where the app modifies, discounts, overrides, or reinterprets what an upstream weather API returns rather than reporting the API's published values verbatim. Prompted by removing OpenWeatherMap's asymmetric `temp_kf > 0` Kalman-offset strip in `OpenWeatherMapApi.kt` so OWM reports its published `main.temp` directly.

## 1. Direct Value Overrides / Discounts

1. **Tomorrow.io cloud cover discounted by cloud-base altitude** — `shared/src/main/kotlin/com/weatherwidget/data/remote/TomorrowIoApi.kt` (`discountCloudCoverByHeight`, lines 49–63)
   - Multiplies Tomorrow.io's reported `cloudCover` by **`0.67`** when `cloudBase` is `3,000–8,000 m` (mid deck) and **`0.34`** when `cloudBase >= 8,000 m` (high cirrus), in **both** `getForecast` (hourly) and `getFiveMinuteHistory` (observations), overwriting the raw percentage before storing.
2. **Open-Meteo total cloud cover replaced by band-weighted average** — `shared/src/main/kotlin/com/weatherwidget/shared/util/VisibleCloudCover.kt` (`of`, lines 26–43)
   - Whenever `cloud_cover_low/mid/high` bands are present, ignores Open-Meteo's reported total `cloud_cover` and computes `50% low + 25% mid + 25% high` (e.g. 100% high cirrus with 0% low/mid displays as `25%` instead of `100%`). Raw `cloud_cover` remains stored in SQLite; the re-weighting happens on read/summary.
3. **NWS daily high (`MaxT`) replaced by NWS hourly max** — `shared/src/main/kotlin/com/weatherwidget/data/remote/NwsDailyMapper.kt` (`applyHourlyMaxHighs`, lines 254–289)
   - Whenever local hours `12:00–16:00` are covered by NWS's combined hourly/gridpoint series, replaces NWS's published daily `MaxT` with the day's hourly maximum (because NWS `MaxT` runs warm relative to its hourly curve). Native `MaxT` is archived separately in `nativeDailyHighTemp`.
4. **Combined daily rain chance (`1 - prod(1 - p_h)`) for Google, WeatherAPI, and Tomorrow.io** — `shared/src/main/kotlin/com/weatherwidget/shared/util/CombinedRainChance.kt` (`MIN_MAX_PERCENT`, `shown`, lines 26–50)
   - Once a window's max hourly rain chance reaches `85%` (Google Weather, Tomorrow.io) or `89%` (WeatherAPI), displays the independent combined "rain in at least one hour" probability (e.g. four `85%` hours -> `100%`) instead of the provider's capped hourly max.
5. **Daily icon overrides & suppression** — `shared/src/main/kotlin/com/weatherwidget/shared/util/DailyIconName.kt` (lines 47–163) & `shared/src/main/kotlin/com/weatherwidget/shared/util/WeatherConditionResolver.kt` (`applyDailyPartlyCloudyFloor`, lines 161–168)
   - `shouldSuppressRainIcon`: turns a provider's rain icon into a cloud icon when the daytime (`8am–8pm`) chance falls below the distance threshold (e.g. Silurian labeling a 5% day `"Rain"`).
   - `applyDailyPartlyCloudyFloor`: downgrades a provider's `"Partly Cloudy"` daily icon toward clear when noon cloud % is below floor.
   - `todayCurrentHourOverride`: replaces today's dry daily icon with rain if header rain % >= `70%`, or flips clear<->cloudy if the current hour is >= 2 cloud steps away from the daily icon.

## 2. Window / Definition Realignments (same API's hourly used instead of its daily summary)

6. **Tomorrow.io daily high/low from `1h` local calendar day (`00:00–24:00`)** — `shared/src/main/kotlin/com/weatherwidget/data/remote/TomorrowIoApi.kt` (`alignDailyToCalendarDay`, lines 218–246)
   - Replaces Tomorrow.io's `06:00->06:00` `1d` `temperatureMax`/`temperatureMin` with its own `1h` local calendar-day extremes (with `00:00–09:00` `morningLow` fallback on partial horizon days).
7. **Google Weather daily low from `forecastHours` local calendar day (`00:00–24:00`) or D-1 shift** — `shared/src/main/kotlin/com/weatherwidget/data/remote/GoogleWeatherApi.kt` (`lowsFiledUnderTheirMorning`, lines 477–508)
   - Replaces Google's `07:00->07:00` `minTemperature` with its own `forecastHours` calendar-day minimum (else `00:00–09:00` `morningLow`, else previous day's `minTemperature`, and shifts `nighttimePrecipProbability` to its ending morning).
8. **Daily rain % and amounts from hourly `8am–8pm` / `8pm–8am` windows** — `shared/src/main/kotlin/com/weatherwidget/shared/util/DailyHourlySummaries.kt` (lines 61–93) & `shared/src/main/kotlin/com/weatherwidget/shared/daily/DailyColumnBuilder.kt` (lines 469–500)
   - Daily column rain labels prefer hourly `8am–8pm` / `8pm–8am` window maxima and sums over providers' midnight-to-midnight daily rain fields (provider daily fields act as fallback beyond hourly reach).
9. **OWM 3-hour interpolation & partial-day gating** — `shared/src/main/kotlin/com/weatherwidget/data/remote/OpenWeatherMapApi.kt` (lines 150–202) & `shared/src/main/kotlin/com/weatherwidget/data/remote/OwmDailyCoverage.kt` (lines 29–77)
   - Linearly interpolates intermediate 1-hour points between OWM's 3-hour slots, and omits partial-day highs/lows (`HIGH_ONLY`, `LOW_ONLY`, `OMIT`) when the 40-slot forward window cuts off the morning or afternoon.
10. **Same-day hindcast hold** — `shared/src/main/kotlin/com/weatherwidget/shared/util/SameDayExtremeCutoff.kt` (lines 45–64)
    - After `07:00` (low) and `17:00` (high) on today, newer values returned by the API are diverted to `hindcastLowTemp` / `hindcastHighTemp` while the pre-cutoff forecast remains the primary value (prevents hindcast cheating).

## 3. Corrupt-Data / Sentinel Guards

11. **NWS temperature sentinel & divergence repair** — `shared/src/main/kotlin/com/weatherwidget/data/remote/NwsTemperaturePlausibility.kt` (lines 24–26) & `shared/src/main/kotlin/com/weatherwidget/data/remote/NwsDailyMapper.kt` (`detectHourlyDivergence`, lines 462–497)
    - Drops NWS temperatures outside `-80..140 °F` (e.g. NWS's `-100 °F` missing-data sentinel) or daily extremes > `20 °F` away from NWS's own hourly series, repairing from NWS hourly.
12. **METAR physical plausibility & trace-precip recovery** — `shared/src/main/kotlin/com/weatherwidget/shared/observations/MetarPlausibility.kt` (lines 58–96) & `shared/src/main/kotlin/com/weatherwidget/shared/observations/NwsObservationMapper.kt` (lines 62–67)
    - Flags METARs outside `-90..140 °F`, malformed `T/Td` groups (e.g. `209/14`), or `dewpoint > temp`; recovers trace rain (`P0000`) from raw METAR remarks when NWS JSON encodes trace as `0.0`.

## 4. Parsers Passing API Numbers Through Verbatim (at Parse Time)

- `shared/src/main/kotlin/com/weatherwidget/data/remote/SilurianApi.kt`
- `shared/src/main/kotlin/com/weatherwidget/data/remote/WeatherApi.kt`
- `shared/src/main/kotlin/com/weatherwidget/data/remote/OpenMeteoApi.kt` (unit conversions and `0..100` clamps only; `VisibleCloudCover` re-weights bands at display/summary time)
- `shared/src/main/kotlin/com/weatherwidget/data/remote/OpenWeatherMapApi.kt` (temperatures as of 2026-12-25 after removing the `temp_kf` override)
