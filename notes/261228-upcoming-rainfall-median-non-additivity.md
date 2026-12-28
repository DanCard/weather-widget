# Upcoming rainfall: why Day median + Night median ≠ All median

Date: 2026-12-28. Status: investigation note; no code changes.

## User Prompts

1. `"forecast comparison" : Upcoming rainfall : should median of day and night add up to all?  It doesn't for wed 30.  Day .34 in + Night 1.1 inch doesn't equal all of: 1.3 inch`
2. `write above to notes/ dir`

## Summary

No — **medians are not additive** (`median(Day) + median(Night) ≠ median(Day + Night)` in general), and display rounding widens the apparent gap further.

Every individual source's `Night + Day` **does** add up to its `All` total in [`UpcomingRainfall.kt`](../shared/src/main/kotlin/com/weatherwidget/shared/graph/UpcomingRainfall.kt), because all three periods sum the same stitched hourly windows (`[(date − 1) 8pm, date 8am)` for Night, `[date 8am, date 8pm)` for Day, and `[(date − 1) 8pm, date 8pm)` for All).

## Verified breakdown for Wed 2026-12-30

Queried from the local desktop database (`~/.local/share/weather-widget/weather.db`, Mountain View `37.4166, -122.0889`) on 2026-12-28 with all 7/7 enabled sources having full 12h + 12h hourly coverage:

| Source | Night (Tue 8p–Wed 8a) | Day (Wed 8a–8p) | All (24h sum) |
|---|---:|---:|---:|
| Open-Meteo | 0.726 in | 0.075 in | 0.800 in |
| NWS | 1.013 in | 0.257 in | 1.270 in |
| OpenWeatherMap | 1.064 in | 0.249 in | 1.313 in |
| Silurian | 0.963 in | 0.351 in | **1.314 in** *(All median → `1.3in`)* |
| WeatherAPI | 1.106 in | **0.340 in** *(Day median → `.34in`)* | 1.446 in |
| Google Weather | **1.059 in** *(Night median → `1.1in`)* | 0.396 in | 1.455 in |
| Tomorrow.io | 1.120 in | 0.400 in | 1.520 in |

## Why `.34 + 1.1` (`1.44`) vs `1.3` happens

1. **Different sources sit at the median (~`0.085 in` of the difference):**
   - Night's median is Google Weather (`1.059 in`), Day's median is WeatherAPI (`0.340 in`), and their unrounded sum is `1.399 in`.
   - Both Google (`1.455 in`) and WeatherAPI (`1.446 in`) are relatively wet in the *other* half too, whereas OpenWeatherMap (`1.064 + 0.249 = 1.313 in`) and Silurian (`0.963 + 0.351 = 1.314 in`) each have one wetter half and one drier half — placing Silurian at the 4th-of-7 median for `All` (`1.314 in`).
2. **1-decimal rounding at `≥ 1 in` (~`0.055 in` of the difference):**
   - [`DailyRainLabels.kt`](../shared/src/main/kotlin/com/weatherwidget/shared/util/DailyRainLabels.kt) formats amounts `≥ 1 in` to 1 decimal place (`< 1 in` to 2 decimal places), so `1.059 in` rounds up to **`1.1in`** while `1.314 in` rounds down to **`1.3in`**.
3. **Additional factor on later days beyond hourly reach:**
   - Past hourly reach, `All` falls back to daily `forecasts.precipAmountMm`, while `Day` and `Night` stay hourly-only so they never mix in 24h totals. Covering source counts can therefore differ between `Day`/`Night` and `All` further out in the 10-day horizon (not a factor on Wed Dec 30, where all 7/7 had full hourly coverage).

## Takeaway

Only the **mean** (average) is strictly additive across periods, at the cost of being skewed by single-source outliers. Keeping the independent median per period is the expected behavior.
