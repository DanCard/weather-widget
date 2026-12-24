# All sources: dynamic nighttime rain amount column

## User Prompts

1. `Add night time rain amount column dynamically to "Forecast Comparison" "All sources".  Don't add it if there is no room.  Don't add it if all the columns are zero or null.`
2. `Add night time rain amount column dynamically to "Forecast Comparison" "All sources".  Don't add it if there is no room.  Don't add it if all the night rain amounts are zero or null.`

## Verified Evidence

- **`DaySourceComparison` (`shared/.../graph/DaySourceComparison.kt`)**:
  - `load(...)` already fetches stitched hourly rows starting at `DailyRainLabels.nightWindowMs(date, zone).first` (`(date − 1) 20:00`) through `(date + 1) 00:00` (aligned in commit `066dcc322`).
  - `rowFor(...)` currently computes only the daytime 8am–8pm forecast rain total via `DailyRainLabels.dayForecastAmountMm(...)` (`Row.amountMm`), while `DailyRainLabels.nightForecastAmountMm(...)` (`[(date − 1) 20:00, date 08:00)`, exact same stitched window & full-coverage guard used by `DailyColumnBuilder`) already exists in `:shared` (`DailyRainLabels.kt:336`).
  - Current columns under the two-level `"Rain"` group header: `[Now] | Day | [Total] | Peak | Night` (`SortColumn.HEADER_RAIN .. NIGHT_RAIN`).
  - `DaySourceComparison.layout(...)` sizes columns to their measured text widths on both Android (`ForecastComparisonActivity`, re-laid out on render/rotation) and desktop (`DaySourceComparisonTable` inside `BoxWithConstraints`, re-laid out dynamically on every window-width change).
- **Live desktop DB (`~/.local/share/weather-widget/weather.db`, Dec 24–26, 2026)**:
  - All 7 sources have substantial overnight rain forecasts on Dec 24–26 nights (e.g., Dec 25 night: 8.5–16.9 mm / `.33in`–`.66in`; Dec 24 night: 0.2–4.0 mm), providing live cross-source variation to verify against.
  - At `TABLE_FONT_SP = 14f`, a 10-column table with both Day `Total` and Night `Total` requires ~407 dp (~394 dp with whole-degree lows), which fits comfortably on desktop, tablets, foldables unfolded, and Android landscape, while portrait phones (~363 dp table width) drop Night `Total` when Day `Total` is also present — and still have room to show Night `Total` when Day `Total` is absent (dry day, wet night).

## Proposed Design

### 1. Shared model, calculation, and sorting (`:shared` — `DaySourceComparison.kt`)

- **Data (`Row` & `Cells`)**:
  - Add `val nightAmountMm: Float? = null` to `DaySourceComparison.Row`, computed in `rowFor(...)` via `DailyRainLabels.nightForecastAmountMm(hourly = sourceHourly, displaySourceId = source.id, centerLat = lat, centerLon = lon, targetDate = date, zoneId = zone)`.
  - Add `val nightAmount: String = ""` to `DaySourceComparison.Cells`, formatted identically to daytime `amount`: `row.nightAmountMm?.takeIf { it > 0f }?.let { DailyRainLabels.formatPrecipAmount(it) }.orEmpty()`. Zero (`<= 0f`) and `null` values stay blank (`""`, rendered as `"—"` when the column is shown) and sort with blanks.
- **Column placement & Rain group (`SortColumn`)**:
  - Add `SortColumn.NIGHT_AMOUNT(firstDescending = true)` immediately after `SortColumn.NIGHT_RAIN`:
    `Source | High | Low | [Now] | Day | [Total] | Peak | Night | [Total] | Cloud | [Fog] | Age`
  - Add `SortColumn.NIGHT_AMOUNT` to `RAIN_COLUMNS` so `Layout.rainGroupSpan()` and `Layout.rainGroupBounds()` automatically extend the `"Rain"` group header and hairline over Night `Total` whenever it is shown, and retract when it is hidden.
  - Expose `val NIGHT_AMOUNT_COLUMN = SortColumn.NIGHT_AMOUNT.ordinal`.
  - Sort key: `row.nightAmountMm?.takeIf { it > 0f }` (wettest night first on first tap; zero and null sort last). Because `Sort.encode()` uses enum names (`NIGHT_AMOUNT:desc`), existing saved sorts survive the ordinal shift cleanly.
- **Dynamic visibility & width fit order (`DaySourceComparison.layout`)**:
  - Add `val showNightAmount: Boolean = false` to `DaySourceComparison.Layout`.
  - Gate on data: `val anyNightAmount = cells.any { it.nightAmount.isNotEmpty() }`. When every row's night amount is `null` or `<= 0f`, `anyNightAmount` is `false` and the column is never offered.
  - Gate on room (`MIN_COLUMN_GAP_DP = 5f`, `HEADER_RAIN_MIN_GAP_DP = 10f`), tried in order:
    1. If `anyHeaderRain`: widest day step + `withNow = true` + `withNightAmount = anyNightAmount` at `HEADER_RAIN_MIN_GAP_DP` (`10 dp`). (`Now` always drops first if there isn't plenty of width.)
    2. If `anyNightAmount`: `steps.take(2)` with `withNow = false`, `withNightAmount = true` at `MIN_COLUMN_GAP_DP` (`5 dp`):
       - When `anyAmount` is true: tries `(Day Total + Night Total + decimal lows)` then `(Day Total + Night Total + whole-degree lows)`.
       - When `anyAmount` is false (dry day, rainy night): tries `(Night Total + decimal lows)` then `(Night Total + whole-degree lows)`.
    3. Without Night `Total` (`withNightAmount = false`, `withNow = false`) at `MIN_COLUMN_GAP_DP`: existing step-down (`ALL` → `WHOLE_LOWS` → `NO_AMOUNT` → `NO_AMOUNT_WHOLE_LOWS`, filtered by `anyAmount`), restoring decimal lows when Night `Total` drops.
    4. Narrowest fallback (`withFog = false` if `anyFog`) never includes Night `Total` — if there is no room, Night `Total` is guaranteed omitted.
  - Add `nightAmt=$withNightAmount` to the `DAY_SOURCE_LAYOUT` verbose log line.
- **Legend (`legendColumns`)**:
  - Add `showNightAmount: Boolean = false` parameter to `DaySourceComparison.legendColumns(...)`, inserting `SortColumn.NIGHT_AMOUNT` directly after `SortColumn.NIGHT_RAIN` only when `showNightAmount` is true.

### 2. Platform UI & localization (`:desktop` & `:app`)

Both platforms remain thin presentation shells over the shared layout and legend selection:

- **Column header**: **`Total`** right beside **`Night`** (mirroring **`Total`** right beside **`Day`** under the shared `"Rain"` group header). Android reuses the already-localized `R.string.source_compare_col_amount`.
- **Desktop (`DaySourceComparisonTable.kt`)**:
  - Insert `"Total"` after `"Night"` in `HEADERS`.
  - Add `SortColumn.NIGHT_AMOUNT to "forecast total, 8pm–8am"` to `LEGEND_TEXT` and helper `nightAmountLegend(targetDate, use24HourClock)` returning `"forecast total, ${ForecastEvolutionGeometry.nightWindowSpanLabel(targetDate, use24HourClock)}"` (e.g. `"forecast total, Thu 8p–Fri 8a"`).
  - Pass `showNightAmount = layout.showNightAmount` into `legendText(...)` and `DaySourceComparison.legendColumns(...)`.
  - Because `DaySourceComparisonTable` already lays out inside `BoxWithConstraints`, resizing the desktop window dynamically shows and hides Night `Total` automatically.
- **Android (`ForecastComparisonActivity.kt` & `res/values*/strings.xml`)**:
  - Insert `R.string.source_compare_col_amount` after `R.string.source_compare_col_night` in `names`.
  - Add `source_compare_legend_night_amount` (`"forecast total, 8pm–8am"`) and `source_compare_legend_night_amount_span` (`"forecast total, %1$s"`) across all 20 `strings.xml` locales (matching `source_compare_legend_amount` and `source_compare_legend_night` / `source_compare_legend_night_span`).
  - Pass `showNightAmount = layout.showNightAmount` into `sourceComparisonLegend(...)` and `DaySourceComparison.legendColumns(...)`, formatting `NIGHT_AMOUNT` with `ForecastEvolutionGeometry.nightWindowSpanLabel(targetDate, use24HourClock)` when `targetDate != null`.

### 3. Living documentation (`arch/ARCHITECTURE.md`)

- Update the `DaySourceComparison` paragraph in `arch/ARCHITECTURE.md` to document the dynamic Night `Total` column (preceding `(date − 1) 8pm–date 8am` hourly sum, hidden when all zero/null or when width is insufficient, included under the `"Rain"` group header, sortable wettest-first, and reflected in the legend) and remove the stale mention of the removed 30-day high bias column.

## Verification Plan

### New Integration Tests
1. **`DaySourceComparisonHostContract`** (runs against real Room in `RoomDaySourceComparisonHostContractTest` and real SQLite in `DesktopDaySourceComparisonHostContractTest`):
   - Seed full preceding-night hourly rows `[(date − 1) 20:00, date 08:00)` with positive `precipAmountMm` for one source, all-zero `precipAmountMm` for a second source, and only partial 4-hour evening rows for a third; verify `DaySourceComparison.load(...)` populates the exact 12-hour `nightAmountMm` for the covered source, `0f` for the zero-rain source, and `null` for the partial source.

### New Unit / UI Tests
1. **`DaySourceComparisonTest`** (`:shared`, pure JVM):
   - `rowFor` computes `nightAmountMm` from the preceding 8pm–8am night window (distinct from daytime 8am–8pm `amountMm`), leaving `0f` / `null` cells blank (`""`).
   - Layout omits Night `Total` whenever all rows are `null` or `0f` (even at very wide widths).
   - Layout with both Day `Total` and Night `Total`: shows both when wide, rounds Low to whole degrees to keep both when slightly tight, drops Night `Total` (restoring decimal lows and keeping Day `Total`) when narrower, then drops Day `Total` when even narrower.
   - Layout with ONLY Night `Total` (dry day, rainy night): shows Night `Total` when wide, rounds Low when slightly tight, and drops Night `Total` (restoring decimal lows) when too narrow.
   - `Rain` group span and bounds include Night `Total` when shown and retract to `Night` when hidden.
   - Sorting by `SortColumn.NIGHT_AMOUNT` orders wettest first on first tap, reverses on second tap, keeps zeros and nulls last in both directions, and round-trips `NIGHT_AMOUNT:desc`/`asc`.
   - `legendColumns` includes `SortColumn.NIGHT_AMOUNT` right after `NIGHT_RAIN` only when `showNightAmount = true`.
2. **`DesktopForecastComparisonSourcesTest`** (`:desktop`, Compose UI + real SQLite):
   - Dynamic resize test with real preceding-night hourly rain: at wide width, Night `Total` column and its legend line appear under `"Rain"`; narrowing the window drops Night `Total` and its legend line; widening brings it back.
   - All-zero / null night amounts test: Night `Total` stays hidden even at wide width (`1000 dp`).
3. **`ForecastComparisonSourcesRoboTest`** (`:app`, Robolectric + real Room + native font metrics):
   - Portrait vs landscape rotation with both Day and Night rain amounts: portrait drops Night `Total` (no room) while keeping Day `Total`; landscape adds both `Now` and Night `Total` under the `"Rain"` group with its legend line.
   - Dry day + rainy night on portrait phone: Night `Total` appears when Day `Total` is absent, and stays hidden when all night amounts are zero/null.

### Existing Tests Updated
- `DaySourceComparisonTest`: update expected `SortColumn.entries.size` (`11 -> 12`), `FOG_COLUMN` ordinal (`9 -> 10`), `layoutHeaders`, and `c.values()` list to include the `NIGHT_AMOUNT` column slot.
- `DesktopForecastComparisonSourcesTest`: pass `showNightAmount = true` in the `LEGEND_TEXT.keys` completeness assertion.
- `ForecastComparisonSourcesRoboTest`: update the landscape Rain group right-edge assertion in `today's Now column stays out in portrait and appears after rotating to landscape` (whose fixture seeds wet night hours `-6..33`) to assert Night `Total` is shown in landscape and dropped in portrait.

### Runtime & End-of-Task Verification
- Run full cross-platform gate and deploy: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Verify live rendering on both platforms with screenshots:
  - Desktop Forecast Comparison window on Dec 25 / Dec 26 (wide showing Night `Total`, narrowed dropping Night `Total`, and a dry-night day omitting it).
  - Android emulator Forecast Comparison screen (portrait and landscape) verifying no clipping and correct legend text.
