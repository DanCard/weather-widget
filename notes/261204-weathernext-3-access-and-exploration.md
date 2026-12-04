# Google WeatherNext 3 Access, Live Exploration, and Integration Ideas

Date: 2026-12-04
GCP project: `fun-weather-widget` (`daniel.cardenas@gmail.com`)
Reference site: Mountain View, CA (`37.4166, -122.0889`)

## User Prompts

1. `Check my email inbox, I got access to some google weather thing`
2. `Yes explore and give ideas on how can be used`
3. `What is meant by earth engine initialized ?`
4. `yes`
5. `should we try a weather next source?  What information does it have?  Is rain chance on there?`
6. `Would anything change if I enabled gcp billing, but try to use free tier?`
7. `write a session summary to notes/ dir`

## Summary

Confirmed approval for **Google DeepMind WeatherNext** experimental datasets (`weathernext@google.com`, accepted 2026-11-01 from the 2026-10-25 request), enabled and registered **Google Earth Engine** on `fun-weather-widget`, verified live access to both **WeatherNext 3** Earth Engine collections (`0.05°` and `0.1°`) and the free **GCS statistics Zarr** bucket, pulled a live 5-day Mountain View forecast for comparison against local `weather.db` providers, and reviewed the **Terms of Use** and **GCP billing / free-tier** trade-offs.

## Access & Environment Verified

1. **Approval email (`1a1977a4cc912bdc`):** Subject *"Your Google WeatherNext data access request has been accepted."* (`Sun, 1 Nov 2026`), granting access to WeatherNext 2, WeatherNext 2 Mean, and WeatherNext 3 across Earth Engine, BigQuery, and Google Cloud Storage (Zarr) for `Daniel.Cardenas@gmail.com` and `Daniel.thnker@gmail.com` (submitted Oct 25 with `https://play.google.com/store/apps/details?id=com.weatherwidget` listed in use case).
2. **Earth Engine (`fun-weather-widget`):** Enabled `earthengine.googleapis.com` via `gcloud` and registered the project for Unpaid / Noncommercial use. Verified direct Python queries via `uv run --with earthengine-api` using existing `gcloud` OAuth credentials (~10s for 120 hourly timesteps across both grids).
3. **Google Cloud Storage (Zarr):**
   - `gs://weathernext3_statistics_spatial/weathernext_3_0_0_statistics/zarr/` — **Requester Pays OFF**; verified accessible right now with no billing account (`2024/`, `2025/`, `2026_to_present/`, plus `weathernext_3_0_0_statistics_spatial.pdf`).
   - `gs://weathernext3_spatial/weathernext_3_0_0/zarr/` (region `us-east1`) — **Requester Pays ON**; returned HTTP 403 (`billing account ... is disabled`) on `fun-weather-widget`.
4. **BigQuery:** `bigquery.googleapis.com` is already enabled on `fun-weather-widget` (tables `weathernext_3_0_0_0p1deg` and `weathernext_3_0_0_0p05deg` are distributed via BigQuery Analytics Hub).

## WeatherNext 3 Dataset Specs & Variables

Verified live from Earth Engine on 2026-12-04:

1. **Collections & bands:**
   - `projects/gcp-public-data-weathernext/assets/weathernext_3_0_0_0p05deg` — **12 bands** (`0.05°` / ~5 km station-calibrated head): `station_head_temperature_2m_*`, `station_head_dewpoint_temperature_2m_*` × `mean, p10, p25, p50, p75, p90` (Kelvin).
   - `projects/gcp-public-data-weathernext/assets/weathernext_3_0_0_0p1deg` — **114 bands** (`0.1°` / ~10 km gridded, 19 variables × `mean, p10, p25, p50, p75, p90`):
     - `temperature_2m`, `dewpoint_temperature_2m` (K)
     - 3 hourly precipitation products (meters/hr): `imerg_tp_1hr` (NASA IMERG-calibrated), `total_precipitation_1hr`, `experimental_tp_1hr`
     - 4 cloud cover bands (0–1): `total_cloud_cover`, `low_cloud_cover`, `medium_cloud_cover`, `high_cloud_cover` (matching existing `hourly_forecasts.cloudCover{Low,Mid,High}` columns)
     - Wind (m/s): `wind_speed_10m`, `u/v_component_of_wind_10m`, `wind_speed_100m`, `u/v_component_of_wind_100m`
     - Pressure / ocean / solar: `mean_sea_level_pressure`, `sea_surface_temperature`, `surface_solar_radiation_downwards_1hr`, `total_sky_direct_solar_radiation_at_surface_1hr`
2. **Run cadence observed (2026-12-04):**
   - `00Z` and `06Z` (6-hourly cycles): **360 hourly timesteps (15 days)**
   - Interim hourly cycles (`01Z`–`05Z`, `07Z`–`11Z`): **48 hourly timesteps**
3. **Rain chance & missing consumer fields:**
   - **No direct rain probability (`%`) band**, weather icon/condition text, thunderstorm flag, visibility/fog miles, or station observations (forecast-only, like `SILURIAN` and `GOOGLE_WEATHER`).
   - **Derived hourly rain chance:** Sampled Seattle (`47.6062, -122.3321`) rainy hours and verified that `p10, p25, p50, p75, p90` on `imerg_tp_1hr` / `total_precipitation_1hr` bracket `P(rain >= threshold)` cleanly (e.g., Seattle hr 1 `imerg_tp_1hr`: `mean=0.171, p10=0, p25=0, p50=0.047, p75=0.244, p90=0.448 mm/hr`). Interpolating where a measurable threshold crosses `(p10..p90)` yields a smooth 0–100% hourly rain chance; exact 64-member day/night rain probability requires the raw `weathernext3_spatial` Zarr bucket.

## Live Mountain View Comparison (2026-12-04 to 2026-12-08)

WeatherNext 3 (`2026-12-04T06:00Z` run: `0.05°` station-head highs/lows & `0.1°` noon cloud) vs. latest forecasts in `~/.local/share/weather-widget/weather.db`:

| Date | WeatherNext 3 (`0.05°`) | WN3 High `p10`–`p90` | NWS | Google | Open-Meteo | Silurian |
|---|---|---|---|---|---|---|
| **Fri 12/04** | **57.4° / 44.9°** · 37% cld | 55.0° – 60.1° | 59.0° / 44.0° · 33% | 58.0° / 46.2° · 30% | 56.6° / 43.9° · 2% | 56.6° / 46.7° · 56% |
| **Sat 12/05** | **59.4° / 41.6°** · 35% cld | 56.9° – 61.9° | 58.0° / 40.0° · 6% | 60.2° / 40.5° · 31% | 58.0° / 41.2° · 1% | 57.6° / 43.0° · 14% |
| **Sun 12/06** | **55.7° / 42.9°** · 46% cld | 53.3° – 58.3° | 57.0° / 42.0° · 41% | 57.0° / 43.0° · 30% | 59.3° / 48.3° · 36% | 56.2° / 44.1° · 75% |
| **Mon 12/07** | **58.4° / 41.8°** · 1% cld | 55.5° – 61.1° | 58.0° / 38.0° · 3% | 59.2° / 40.3° · 65% | 60.0° / 47.1° · 0% | 59.9° / 41.6° · 2% |
| **Tue 12/08** | **60.2° / 40.0°** · 18% cld | 56.6° – 63.7° | 60.0° / 39.0° · 13% | 61.4° / 38.2° · 3% | 62.8° / 48.7° · 1% | 62.0° / 42.6° · 3% |

Notes:
- The `0.05°` station head (`44.9° → 57.4°` on 12/04) showed a noticeably sharper local diurnal range than the `0.1°` grid (`46.6° → 56.3°`).
- High-temperature uncertainty (`p10`–`p90`) widened smoothly from ~5°F on day 0 to ~7°F on day 4.

## Terms of Use Constraints

Reviewed [GDM Real-Time Weather Forecasting Experimental Data Terms of Use](https://storage.googleapis.com/weathernext-public/terms-of-use.pdf) (last modified 3 Sep 2026):

- **Personal / internal use (Section 2a):** Permitted.
- **Historical data (`>= 1 hour ago`):** Licensed under **CC BY 4.0** (permissive for accuracy benchmarks and backtesting).
- **Public Play Store / consumer distribution of real-time data (`< 1 hour ago` and future):** Restricted under standard terms.
  - Serving raw forecasts, re-colored/formatted maps, geographic subsets, or custom parameter/timestep combinations explicitly does **not** qualify as a Value Added Service (VAS) and cannot be publicly redistributed.
  - Public sharing is only allowed for a **Non-Retrievable VAS** (raw values cannot be reverse-engineered), with mandatory copyright/experimental disclaimer text and Restricted Country exclusions (JP, KR, ID, CU, IR, KP, Crimea, Donetsk/Luhansk).
  - Section 6(a) notes *"not intended for consumer use"*, while page 1 invites emailing `weathernext@google.com` to request permission for uses outside the standard terms.

## GCP Billing & Free-Tier Trade-offs

- **No billing needed today:** Earth Engine (`0.05°` + `0.1°`) and `gs://weathernext3_statistics_spatial` Zarr already work for free with no billing account.
- **What enabling billing unlocks:**
  1. **`gs://weathernext3_spatial` (`us-east1`, Requester Pays ON):** Raw 64-member ensembles (exact multi-hour Day/Night rain probabilities) and 13 upper-air pressure levels (`0.25°`, needed for IVT / 850 hPa frontal layers in `WeatherNextLayer.kt`). Note: GCS Always Free does **not** cover Requester Pays on Google's bucket—home egress is ~$0.12/GB + ops, whereas same-region `us-east1` compute has $0 transfer fee (only Class B ops at $0.004/10k).
  2. **Cloud Run Always Free tier:** Requires billing attached even at $0 usage (2M req/mo, 180k vCPU-sec/mo, 1 GB NA egress/mo)—useful as a tiny personal proxy in `us-east1` serving compact JSON/PNGs to both Android and desktop without putting GCP OAuth/Zarr on Android.
- **Unchanged by billing:** Same Terms of Use and same missing consumer fields (icons, thunderstorm codes, visibility/fog miles).

## Candidate Next Steps

1. **30-day historical accuracy shootout (zero billing, CC BY 4.0):** Grade archived WeatherNext 3 `0.05°` temps and `0.1°` IMERG precip against local `weather.db` `daily_history` actuals vs. NWS, Google, Open-Meteo, Silurian, Tomorrow.io, and WeatherAPI.
2. **Replace the dead `ajoros.github.io/ai-weather-guy` Sim Loop backend** (for personal use) by rendering `qpf1_imerg` / `pcp6` / `qpf_acc` frames from `weathernext3_statistics_spatial` (or Earth Engine).
3. **Prototype a personal `WEATHER_NEXT` source** (with optional `p10`–`p90` confidence bands and low/mid/high clouds) if the accuracy shootout justifies it; email `weathernext@google.com` before shipping anything WeatherNext-backed in public Play Store builds.
