# Header Weather Icon: Use Live Observed Cloud Cover

## User Prompts

1. "What are the rules for current weather icon?  It is not sunny."
2. "Does proposed plan , suggest to use current cloud cover?  It is 100% cloud cover."
3. "Lets keep this simple.  Lets just use the current cloud cover in determining current weather indicator icon."

## Evidence & Root Cause (2026-12-27 ~10:40 PST, Mountain View)

1. **Ground truth outside (`~/.local/share/weather-widget/weather.db`):**
   - `KNUQ` (3.8 km, `10:15`): `METAR KNUQ 271815Z AUTO 02004KT 1/2SM FG OVC003 09/09` (`cloudCoverLow = 100%`).
   - `KPAO` (6.1 km, `09:47`): `1SM FG OVC003` (`cloudCoverLow = 100%`).
   - `KSJC` (15.9 km, `09:53`): `3SM BR OVC005` (`cloudCoverLow = 100%`).
   - `MetarCloudBlender` blends this to **100% observed cloud cover**.
2. **What the desktop Daily header showed (`~/.local/state/weather-widget/autostart-20261227-083643.log`):**
   - `10:40:43.315 I/HEADER_CONTENT: source=NWS view=CLOUD_COVER icon=ic_weather_fog_light ... fog=Fog lift 12p`
   - `10:40:51.085 I/HEADER_CONTENT: source=NWS view=DAILY       icon=ic_weather_mostly_clear ... fog=Fog lift 12p`
3. **Why:**
   - Priority 1 (`RainNow`) was `null` and Priority 2 (`observedDenseFog`, `≤ ¼ SM FG`) was `false` because `KNUQ`'s `1/2SM FG` (`0.5 mi`) is above `0.25 mi` after an earlier mist break.
   - Priority 3 (`HeaderConditionIcon`) ignored live observed cloud cover completely. In Daily view at `10:40`, `preferNextHour = true` + half-up rounding picked NWS's `12:00` row (`Mostly Sunny`, 44% cloud), which resolved directly to `ic_weather_mostly_clear` (sunny) despite 100% observed cloud cover right outside.

## Simple Design (Shared in `:shared`, Thin Wiring on Android & Desktop)

Keep the existing precedence intact and fold live blended observed cloud cover directly into the forecast icon step:

1. **Compute live observed cloud cover in `:shared` (`MetarCloudBlender` + `ActiveFogLift.HeaderFogState`):**
   - Add `MetarCloudBlender.latestObservedCloudCover(observations: List<ObservationReading>, nowMs: Long): Int?` — blends fresh station sky reports (`[nowMs - RainNow.STATION_MAX_AGE_MS, nowMs + RainNow.FUTURE_SKEW_MS]`, `providerApi = NWS`, `supplementalProviderApis = {METAR}`) using the existing `MetarCloudBlender.blend` (IDW, `VisibleCloudCover`, QC, and `CeilometerBlindSpot` filtering) and returns the latest blended percentage (`0..100`), or `null` when no fresh station reported cloud cover.
   - Expose `val observedCloudCover: Int? = null` on `ActiveFogLift.HeaderFogState`, populated inside `ActiveFogLift.resolveHeaderState(...)` from the `observations` already loaded at every header call site (zero extra DB queries or network calls).
2. **Apply `observedCloudCover` in `HeaderContent` / `HeaderConditionIcon` (`:shared`):**
   - Add optional `observedCloudCover: Int? = null` parameter to `HeaderContent.build(...)`, `HeaderContent.iconName(...)`, and `HeaderConditionIcon.iconName(...)`.
   - Priorities 1 (`RainNow`) and 2 (`observedDenseFog`) remain unchanged.
   - In Priority 3 (`HeaderConditionIcon.iconName` and Daily's `dailyFallback`):
     - Compute `effectiveCloud = maxOf(row.cloudCover, observedCloudCover)` when `observedCloudCover != null` (observed cloud acts as a **floor**: real 100% observed overcast always overrides a sunny/partly-cloudy forecast, while an automated ASOS station's `CLR` blind spot above 12,000 ft cannot force a fake sunny icon over a cloudy forecast — preserving the 2026-10-21 fix).
     - Pass `effectiveCloud` to `WeatherConditionResolver.resolveIconName(...)` (so chance-of-rain icons also reflect observed cloudiness).
     - For **sky-only** icons (`IC_CLEAR`, `IC_NIGHT`, `IC_MOSTLY_CLEAR`, `IC_HORIZON_SUN`, `IC_PARTLY_CLOUDY`, `IC_PARTLY_CLOUDY_NIGHT`, `IC_MOSTLY_CLOUDY`, `IC_MOSTLY_CLOUDY_NIGHT`, `IC_CLOUDY`) — leaving rain, storm, snow, fog, and wind icons untouched — if `observedCloudCover != null`, upgrade the icon whenever `WeatherConditionResolver.getCloudCoverIcon(isNight, effectiveCloud)` is cloudier than the resolved forecast icon:
       - `91–100%` → `ic_weather_cloudy`
       - `75–90%` → `ic_weather_mostly_cloudy` / `ic_weather_mostly_cloudy_night`
       - `26–74%` → `ic_weather_partly_cloudy` / `ic_weather_partly_cloudy_night`
     - Example outcome on today's 10:40 data:
       - NWS Daily (`12:00 Mostly Sunny 44%`, observed `100%`) → **`ic_weather_cloudy`** (instead of `ic_weather_mostly_clear`).
       - NWS Cloud/Temp (`11:00 Patchy Fog 40%`, observed `100%`) → stays **`ic_weather_fog_light`** (fog icon untouched).
       - 2026-10-21 (`KNUQ AUTO CLR` 0%, Google `Cloudy 99%`) → stays **`ic_weather_cloudy`** (floor prevents false clear).
3. **Wire `headerFog.observedCloudCover` across all 6 header call sites (thin 1-line pass-throughs):**
   - Android: `DailyViewHandler.kt` → `DailyHeaderResolver.kt`, `TemperatureStateResolver.kt` → `TemperatureHeaderStateBuilder.kt`, `PrecipViewHandler.kt`, `CloudCoverViewHandler.kt`, `FullscreenWidgetActivity.kt`.
   - Desktop: `DesktopWidgetHeader.kt` (`desktopHeaderContent`).
4. **Living documentation:**
   - Update the header icon precedence bullets in `arch/ARCHITECTURE.md` to document observed cloud cover as the sky-icon cloudiness floor in Priority 3.

## Verification & Testing Plan

### New Integration Tests
1. **Cross-Platform Header Observed Cloud Integration Test (`shared` + `desktop`):** Replay today's 2026-12-27 `KNUQ` (`1/2SM FG OVC003`, 100% low cloud) + `KPAO` + `KSJC` observations alongside NWS (`11:00 Patchy Fog`, `12:00 Mostly Sunny 44%`) and Open-Meteo (`12:00 Mostly Clear 43%`) hourly rows through `ActiveFogLift.resolveHeaderState` → `HeaderContent.build` / `desktopHeaderContent`, verifying Daily view resolves to `ic_weather_cloudy`, Hourly view keeps `ic_weather_fog_light`, and `RainNow` / `observedDenseFog` still take precedence.
2. **Android Header Observed Cloud Integration Test (`app` Robolectric with real Room DB):** Seed Room `observations` with `KNUQ OVC003` (100% cloud) and `hourly_forecasts` with NWS `Mostly Sunny 44%`, run `AndroidActiveFogLift.resolveHeaderState` → `DailyHeaderResolver`, and verify the resolved header icon drawable is `ic_weather_cloudy`.

### New Unit / UI Tests
1. **`MetarCloudBlenderTest` (`shared`):** Verify `latestObservedCloudCover` returns blended % for fresh `NWS`/`METAR` rows, handles `CeilometerBlindSpot`, and returns `null` when reports are stale (`> 75 min`) or carry no cloud layers.
2. **`HeaderConditionIconTest` / `HeaderContentTest` (`shared`):**
   - Sunny / Mostly Sunny / Partly Cloudy / Horizon Sun daytime and Clear night forecast icons upgrade to `ic_weather_cloudy` (91–100%), `ic_weather_mostly_cloudy(_night)` (75–90%), or `ic_weather_partly_cloudy(_night)` (26–74%) when `observedCloudCover` is higher.
   - `AUTO CLR` (`observedCloudCover = 0`) never downgrades an overcast forecast (`99%` stays `ic_weather_cloudy`).
   - Fog (`ic_weather_fog_light`), Rain (`ic_weather_rain`), Storm, Snow, and Wind icons are not replaced by a cloud icon, while chance-of-rain icons upgrade their cloud tier (`partly_cloudy_slight_chance_rain` → `cloudy_slight_chance_rain`) at 100% observed cloud.
   - Daily `dailyFallback` (empty hourly) also honors `observedCloudCover`.

### Existing Tests Updated
- `DesktopHeaderIconTest.kt`: add a case confirming `AUTO CLR` observation in `rawObservations` does not downgrade 99% forecast cloud, while `OVC003` (100%) upgrades a `Mostly Sunny` forecast to `ic_weather_cloudy`.

### Runtime Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live desktop header (`HEADER_CONTENT` in `~/.local/state/weather-widget/autostart-*.log`) and Android emulator widget screenshot/logcat show the updated icon consistent with live observed cloud cover.
