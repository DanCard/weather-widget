# Daily rain icon tier uses day/night precip chances (2026-11-30)

Current behavior: `arch/ARCHITECTURE.md` (daily icon resolution).

## User prompts

1. "For tomorrow: silurian api: why is there a cloud icon with 3 rain drops?"
2. "implement fix"
3. "write session summary to summaries/ dir"
4. "be more verbose about the issue and fix in the summary file"

## Issue & Root Cause

The Silurian daily forecast column for tomorrow (`Tue 2026-12-01`) showed `5%` on top of the bar,
yet rendered the full 3-drop rain icon (`ic_weather_rain`).

### Database evidence (`~/.local/share/weather-widget/weather.db`)

1. **Daily row (`/forecast/daily`, fetched `2026-11-30 16:17:18`)** for `targetDate = 2026-12-01`:
   - `condition = "Rain"`, `nativeDailyIconToken = "Rain"`
   - `precipProbability = 85`
   - `daytimePrecipProbability = 5`, `nighttimePrecipProbability = 0`
   - `hourlyDayPrecipMax = 5`, `hourlyNightPrecipMax = 0`, `hourlyDayPrecipCombined = 23`
   - `precipAmountMm = 1.26`
   - `noonCloudPercent = 83`
2. **Hourly rows (`/forecast/hourly`, fetched `2026-11-30 20:53:04`)** for `2026-12-01`:
   - **Pre-dawn (`00:00–07:00`, which belongs to tonight's 8pm–8am night window)**:
     `00:00` 85% (0.315 mm), `01:00` 80% (0.287 mm), `02:00` 80% (0.274 mm), `03:00` 70% (0.180 mm), `04:00` 60% (0.112 mm), `05:00` 35% (0.035 mm), `06:00` 20% (0.020 mm), `07:00` 10% (0.010 mm).
   - **Daytime (`08:00–19:00`, tomorrow's day window)**:
     `08:00–12:00` each `5%` (0.005–0.007 mm, cloud 78–96%), `13:00–19:00` `0%` (0.0 mm, clearing from 83% to 26% cloud).
   - **Tomorrow night (`20:00` Dec 1 – `07:00` Dec 2)**:
     all `0%` (0.0 mm, clear).

### Why the old code produced the 3-drop icon

The app splits each day's rain into **daytime (8am–8pm)** and **nighttime (8pm–8am next day)**, so `00:00–07:00` on `2026-12-01` belongs to **tonight** (`Nov 30` night), not tomorrow (`Dec 1`). However, providers like Silurian report a **midnight-to-midnight calendar-day** `precipProbability` (`85%`) and `weather_code` (`"rain"`) on `2026-12-01`'s daily row.

Previously, two steps in `DailyIconName.resolve` combined to let the 3-drop icon slip through:

1. **Rain-icon tier selection used the calendar-day `precipProbability` (`85%`) instead of the day's own windows (`5%` / `0%`)**:
   - `DailyColumnBuilder` passed `iconRow.precipProbability` (`85`) alongside `dayPrecipProbability = 5` and `nightPrecipProbability = 0` into `DailyIconName.resolve`.
   - `DailyIconName.resolve` forwarded the raw `precipProbability = 85` into `nativeTokenIcon` → `WeatherConditionResolver.resolveIconName` → `WeatherConditionResolver.getPrecipitationIcon`.
   - `getPrecipitationIcon` uses four tiers: `< 8%` → cloud-cover icon, `8–59%` → slight-chance rain (1 drop), `60–79%` → chance rain (2 drops), `>= 80%` → full `baseRainIcon` (`ic_weather_rain`, 3 drops). Because `85 >= 80`, it picked `ic_weather_rain`.
2. **Post-resolution rain suppression barely missed (`5%` vs `5%` threshold)**:
   - `DailyIconName.shouldSuppressRainIcon` replaces a rain icon with a cloud-cover icon only when **both** `dayPrecipProbability` and `nightPrecipProbability` are strictly below `DailyRainLabels.getMinimumPrecipProbabilityDay(daysFromToday)` (`4 * daysFromToday + 1`).
   - For tomorrow (`daysFromToday = 1`), the threshold is `4 * 1 + 1 = 5%`.
   - Tomorrow's daytime max was `5%` and night was `0%`. Because `5 < 5` is `false`, suppression did not fire, leaving the 3-drop `ic_weather_rain` icon intact.

## Fix

In `shared/src/main/kotlin/com/weatherwidget/shared/util/DailyIconName.kt` (`DailyIconName.resolve`), compute:

```kotlin
val effectivePrecipProbability =
    listOfNotNull(dayPrecipProbability, nightPrecipProbability).maxOrNull() ?: precipProbability
```

and pass `effectivePrecipProbability` (instead of raw `precipProbability`) into `nativeTokenIcon` and `WeatherConditionResolver.resolveIconName`.

### How this behaves across cases

1. **Overnight rain before a near-dry day (Silurian `2026-12-01`: daily `85%`, day `5%`, night `0%`, noon cloud `83%`)**:
   `effectivePrecipProbability = max(5, 0) = 5`. In `getPrecipitationIcon`, `5 < 8` returns `getCloudCoverIcon(false, 83)` → `ic_weather_mostly_cloudy`.
2. **Overnight rain before a light-chance day (daily `85%`, day `25%`, night `0%`, noon cloud `83%`)**:
   `effectivePrecipProbability = max(25, 0) = 25` → `ic_weather_cloudy_slight_chance_rain` (1 drop), instead of 3-drop full rain.
3. **Calendar-day `>= 80%` with a `70%` daytime peak (parity fixture `rainy-days.txt` `2026-10-23`: day `70%`, night `0%`, noon cloud `95%`)**:
   `effectivePrecipProbability = max(70, 0) = 70` (60–79% band) → `ic_weather_cloudy_chance_rain` (2 drops), instead of 3-drop full rain.
4. **Dry day followed by heavy rain tomorrow night (day `5%`, night `85%`)**:
   `effectivePrecipProbability = max(5, 85) = 85` → `ic_weather_rain` (3 drops), preserving the existing OR semantics where either day or night rain keeps the rain icon.
5. **Far-future days or callers without day/night window chances (`day = null`, `night = null`)**:
   `maxOrNull()` is `null`, so `effectivePrecipProbability` falls back to the row's `precipProbability`, preserving existing behavior.
6. **Cross-platform scope**:
   Because both Android (`DailyForecastIconResolver.resolveIcon` / `DailyColumnBuilder`) and desktop (`DailyColumnBuilder`) delegate to `:shared` `DailyIconName.resolve`, both platforms get the exact same fix automatically. All probability-tiered providers (`SILURIAN`, `NWS`, `OPEN_METEO`, `GOOGLE_WEATHER`, `TOMORROW_IO`) benefit.

## Summary of Changes

- `shared/src/main/kotlin/com/weatherwidget/shared/util/DailyIconName.kt`: `DailyIconName.resolve` now computes `effectivePrecipProbability = listOfNotNull(dayPrecipProbability, nightPrecipProbability).maxOrNull() ?: precipProbability` and uses it for `nativeTokenIcon` and `WeatherConditionResolver.resolveIconName`.
- `shared/src/test/kotlin/com/weatherwidget/shared/daily/DailyColumnOvernightRainIconTest.kt` (new): integration tests through `DailyColumnBuilder` covering the Silurian `2026-12-01` overnight-85% / daytime-5% / night-0% case (`ic_weather_mostly_cloudy`), daytime-25% (`ic_weather_cloudy_slight_chance_rain`), night-85% (`ic_weather_rain`), and far-day fallback without hourly/day/night chances (`ic_weather_rain`).
- `shared/src/testFixtures/resources/daily-parity/rainy-days.txt`: updated the shared Android/desktop parity golden for `2026-10-23` (`dayRain=70`, `nightRain=0`, `noonCloud=95`), which now resolves to `ic_weather_cloudy_chance_rain` instead of `ic_weather_rain` (0 differing fields between Android and desktop).
- `arch/ARCHITECTURE.md`: documented the `max(day, night)` rain-icon tier sizing rule under daily icon resolution.

## Verification

1. `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`:
   - 7,554 JVM unit tests passed (1 skipped), including `DailyColumnOvernightRainIconTest`, `DailyForecastIconResolverTest`, and `AndroidDailyParityTest`.
   - 132 emulator tests passed on `emulator-5554`.
   - `installDebug` installed on all 3 connected Android devices.
   - Desktop distributable rebuilt and restarted.
2. Live desktop screenshot on Silurian (`37.417, -122.089`):
   - Tonight's gap (between `Today` and `Tue`) shows `85% rain`.
   - `Tue` (`61° / 54°`, `5%`) displays `ic_weather_mostly_cloudy` instead of the 3-drop rain cloud.
   - `Thu` (`.17in`) still shows 3-drop rain and `Fri` (`35%`) shows 1-drop slight-chance rain.

Not committed.
