# What "Mist" (`BR`) means on NWS station observations (KNUQ)

Date: 2026-12-10

## Question

> https://www.weather.gov/wrh/timeseries?site=KNUQ
> What does it mean when it says mist?
> I'm looking outside and I don't see mist.

## Meaning of "Mist" (`BR`)

In NWS/aviation weather observations (METAR / FMH-1), **"Mist"** (code **`BR`**, from the French *brume*) does not mean fine drizzle or visible falling spray. It means **light fog / damp haze** — microscopic suspended water droplets reducing horizontal visibility to **between 5/8 statute mile and 6 statute miles**.

| Visibility | Humidity / spread | METAR code | NWS display |
|---|---|---|---|
| `< 5/8 SM` | Humid | `FG` | Fog |
| `5/8 SM` – `6 SM` | Humid (small temp–dewpoint spread) | `BR` | Mist (or Fog/Mist) |
| `5/8 SM` – `6 SM` | Drier (larger temp–dewpoint spread) | `HZ` | Haze |
| `≥ 7 SM` | Any | *(none)* | No obstruction reported |

## Live KNUQ observations (2026-12-10)

KNUQ (Moffett Federal Airfield) is an automated station (`AUTO ... RMK AO2`). Rather than a human observer, a forward-scatter visibility sensor measures light scattered in the air at the airfield and pairs that reading with temperature and dewpoint to assign weather codes.

Tonight's METAR progression shows KNUQ crossing the 6-mile visibility threshold as radiative cooling under calm winds brought the temperature close to the dewpoint:

| Local time (PST) | UTC | Raw METAR | Visibility | Temp / Dewpoint | Code |
|---|---|---|---|---|---|
| 11:35 PM (Dec 9) | `0735Z` | `KNUQ 100735Z AUTO 00000KT 7SM CLR 09/07 A3036 RMK AO2` | 7 SM | 9°C / 7°C (~87% RH) | *(none)* |
| 11:55 PM (Dec 9) | `0755Z` | `KNUQ 100755Z AUTO 26003KT 6SM BR CLR 09/07 A3035 RMK AO2` | 6 SM | 9°C / 7°C (~87% RH) | `BR` (Mist) |
| 12:35 AM (Dec 10) | `0835Z` | `KNUQ 100835Z AUTO 00000KT 5SM BR FEW004 09/07 A3034 RMK AO2` | 5 SM | 9°C / 7°C (~87% RH) | `BR` (Mist) |
| 1:15 AM (Dec 10) | `0915Z` | `KNUQ 100915Z AUTO 00000KT 4SM BR CLR 07/06 A3033 RMK AO2` | 4 SM | 7°C / 6°C (~93% RH) | `BR` (Mist) |

## Why it isn't visible looking outside

1. **4–6 miles of visibility still looks clear up close.** Across a street, yard, or neighborhood block — especially at night — air with 4–6 miles of visibility looks transparent. The only visual clue is usually a faint halo around distant streetlights or softened distant hills miles away.
2. **Moffett Field microclimate.** KNUQ sits on open, flat ground adjacent to the bay and marshes, where calm (`00000KT`), humid, shallow cool air pools earlier and thicker than in nearby residential or built-up areas.
