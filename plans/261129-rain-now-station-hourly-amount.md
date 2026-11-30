# Rain-now dots: a station's measured hourly amount, and radar samples skipped by side runs

User, 2026-11-29: "It has been raining on and off for a few hours. Disappointing the current rain
indicators aren't firing." Approved: "Yes lets do it. If no amount comes off, I suppose that should
turn things off, if there are no other indicators."

## Evidence (desktop DB + autostart logs, 2026-11-29)

1. **Radar saw nothing over the site 19:56–21:37.** Every NWS `conus_bref_qcd` frame still served,
   read both with the app's 3×3 GetFeatureInfo and a 500×400 box, was `0,0,0,0`. Echoes arrived at
   21:43. Meanwhile KNUQ (3.8 km) measured rain: `18:55 RA … P0011`, `19:55 … P0002`,
   `20:35 -RA BR`, `20:55 … P0001`. Shallow showers under the beam.
2. **Station input only reads present weather.** The :55 reports with `P0002`/`P0001` had no
   present-weather group, so `RainNow.stationLevel` said dry. Dots fired only on the 20:35 `-RA`
   (`RAIN_NOW level=RAINING` at 20:48).
3. **Desktop side runs skip the radar sample.** `DaemonRuntime` builds `DesktopWeatherRepository`
   for non-primary actuals (and forecast) refreshes without `radarNowSampler`; their
   `refreshObservations()` runs `CurrentConditionsRun` with `radarNow = null` yet stamp the site's
   5-min freshness gate. 21:55:01–06 six `obs_refresh` runs, then 21:55:08
   `CURR_FETCH_FRESH_SKIP reason=charging_loop ageMs=1800`: no radar sample while radar had been
   wet since 21:43. 1–2 charging-loop runs an hour were skipped this way today.

## Rule change (shared `RainNow`, both platforms)

The nearest official station's newest report still decides the station input. In addition to
present weather (unchanged), **a report with a measured last-hour amount (more than trace) and no
rain falling reads SPRINKLING**. An hourly total says nothing about the rate now, so it never
reads higher.

- The amount is the row's `precipAmountMm` (METAR `Pxxxx` or NWS `precipitationLastHour`), falling
  back to the decoded METAR's `hourlyPrecipMm`. Trace (`P0000`) does not count.
- Off: the station's next report with no rain falling and no amount turns this input off. At KNUQ
  that is the :15 report (20 min); at an hourly-only station (KPAO) the next hourly. Radar and
  Tomorrow.io still turn the dots on independently. `STATION_MAX_AGE_MS` (75 min) still caps it.
- Tonight's replay: on 19:55→20:15 (P0002), raining 20:35→20:55 (`-RA`), on 20:55→21:15 (P0001).

## Sampler fix (desktop)

`DesktopWeatherRepository.radarNowSampler` defaults to the sampler its `DesktopWeatherService`
already owns, so every production repository — including the two `DaemonRuntime` side-run sites —
samples radar in every run that stamps the gate. Test mocks (`WeatherApiClient`) still get null.
Android has one Hilt `CurrentTempRepository` with the sampler: unaffected.

## Tests

- `RainNowTest`: amount → SPRINKLING, trace → dry, present weather beats the amount, next report
  without amount turns it off, NWS row without METAR uses `precipAmountMm`, 2026-11-29 replay.
- `DesktopSideRunRadarSampleTest` (integration): a real `DesktopWeatherService` (MockEngine) +
  real desktop SQLite DAO + repository built as `DaemonRuntime`'s side run (no sampler argument);
  `refreshObservations()` writes the radar sample file.

## Docs

`arch/` rain-now description (station input) and the radar-sample-per-run note.
