# Dynamic Placement of "Upcoming Rainfall" and "Rain Chance Evolution" in Forecast Comparison

## User Prompts

1. `I'd like to change how "Upcoming Rainfall" is positioned in "All sources".  When there is a lot of rain in the forecast over next x days, I'd like it to be under the "All sources" table.  If there is just a few days of rain, maybe 3 then put it under the high and low forecast evolution tables.  If there is just two days of rain, put it above temperature accuracy table".  Move "Rain chance evolution" to be always below "Upcoming Rainfall".`
2. `When there is only one day of rain in the forecast or less put "Upcoming rainfall" at bottom, and put "Rain chance evolution" above it.`

## Current Screen Order (Verified in Code)

Both desktop (`ForecastComparisonWindow.kt`) and Android (`activity_forecast_comparison.xml`) share this vertical section structure:
1. **All sources for `<day>`** (`DaySourceComparisonTable` / `source_comparison_card`)
2. **Today cutoff warning** + **Legend / Mode toggle**
3. **High forecast evolution** + **Low forecast evolution**
4. **Actuals footer** (today/past days only) + desktop 1-line snapshot freshness text
5. **Accuracy (last 30 days):** **Temperature** table, then **Rain amount** table
6. **Bottom** (above Android's `freshness_card`)

## Finalized Shared Placement Rule (`:shared`)

Add `UpcomingRainfallPlacement` (`shared/src/main/kotlin/com/weatherwidget/shared/graph/UpcomingRainfallPlacement.kt`), consumed by both desktop and Android:

Evaluated over **`summary.all`** within the next **7 days** (`today .. today + 6`, inclusive) so toggling `Day | Night | All` never makes the card jump mid-click. Let `wetDays` = count of days in `today .. today + 6` with `medianMm >= UpcomingRainfall.MEASURABLE_MM` (`0.01 in`), and `totalMedianMm` = sum of their `medianMm`:

| Tier | Condition (next 7 days, `summary.all`) | Slot | Relative Order |
|---|---|---|---|
| **Heavy / frequent rain** | `wetDays >= 4` or `totalMedianMm >= 25.4 mm (1.0 in)` | `BELOW_ALL_SOURCES` (under `"All sources"`, above High & Low evolution) | `Upcoming rainfall` → `Rain chance evolution` |
| **Moderate rain (~3 days)** | `wetDays == 3` or `totalMedianMm >= 12.7 mm (0.5 in)` | `BELOW_TEMP_EVOLUTION` (under High & Low evolution, above Actuals footer / Freshness) | `Upcoming rainfall` → `Rain chance evolution` |
| **Light rain (2 days)** | `wetDays == 2` | `ABOVE_ACCURACY` (below Actuals footer / Freshness, right above `"Accuracy (last 30 days)"` / Temperature accuracy) | `Upcoming rainfall` → `Rain chance evolution` |
| **Minimal / dry (≤ 1 day)** | `wetDays <= 1` (including dry weeks with 0 rainy days) | `AT_BOTTOM` (below Accuracy — Temperature + Rain amount) | **`Rain chance evolution` → `Upcoming rainfall`** |

Notes:
- When `"Upcoming rainfall"` is hidden (dry week, `summary.isEmpty`), `"Rain chance evolution"` (if shown, e.g. viewing a past rainy day) still follows `AT_BOTTOM` cleanly with no special case.
- On desktop (`ForecastComparisonWindow.kt`), render the pair via one shared composable helper at the exact `Decision.slot` in `Decision.rainEvolutionBelowUpcoming` order.
- On Android (`ForecastComparisonActivity.kt` & `activity_forecast_comparison.xml`), assign `@+id/comparison_content_container` to the scroll view's vertical `LinearLayout` and reposition `upcoming_rainfall_card` and `rain_graph_card` dynamically using `UpcomingRainfallPlacement.decide(...)`.

## Verification & Testing Plan

### New Integration Tests
- **`ForecastComparisonUpcomingRainfallRoboTest` (`:app`, Robolectric + real Room):** Verify actual child-index ordering in `comparison_content_container` across all 4 tiers (`BELOW_ALL_SOURCES`, `BELOW_TEMP_EVOLUTION`, `ABOVE_ACCURACY`, `AT_BOTTOM` with 1 day and 0 days), verifying `rain_graph_card` sits directly below `upcoming_rainfall_card` in tiers 1–3 and directly above `upcoming_rainfall_card` in `AT_BOTTOM`, and that toggling `Day | Night | All` does not change the slot.

### New Unit / UI Tests
- **`UpcomingRainfallPlacementTest` (`:shared`):** Exhaustive boundary tests for 0, 1, 2, 3, 4+ consensus rainy days, 7-day horizon cutoff (days 8–10 ignored for tier promotion), heavy/moderate volume promotion (`>= 1.0 in` / `>= 0.5 in`), minority-only rain (`wetDays == 0`), and `rainEvolutionBelowUpcoming` flag across all 4 slots.
- **`DesktopForecastComparisonPlacementTest` (`:desktop`, Compose UI test):** Verify rendered Y-coordinate ordering (`getBoundsInRoot().top`) of `All sources`, `High/Low evolution`, `Upcoming rainfall`, `Rain chance evolution`, and `Accuracy` across all 4 slots.

### Existing Tests Updated
- Update any existing `ForecastComparisonUpcomingRainfallRoboTest` assertions if needed for the new dynamic card order.

### Living Docs & End-of-Task Gate
- Update `arch/ARCHITECTURE.md` (Forecast Comparison section).
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh` and verify live on desktop and Android emulator.
