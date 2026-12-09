# Rain Amount Accuracy Table & Larger Accuracy Fonts

## User Prompts

1. `Yes, do the rain amount table.  Lets try still bigger fonts for Temperature forecast accuracy.`

## Evidence & Current Behavior

1. **Temperature Accuracy table font sizes:**
   - Currently `TemperatureAccuracyTable.TABLE_FONT_SP = 14f` and `LEGEND_FONT_SP = 13f`.
   - On both `emulator-5554` (1080×2400 / 360dp width) and desktop (520dp default width), the 7-column Temperature Accuracy table still has generous inter-column whitespace, so bumping to `16sp` (table) and `14sp` (legend) improves readability without crowding.
2. **Rain amount accuracy section (`RainAccuracySummary.kt`, `ForecastComparisonActivity.kt:896-933`, `DesktopRainAccuracyText.kt`):**
   - Currently renders a multi-line sentence per source (`1. Open-Meteo: off by .077in on avg · wet +.02in · rain/no-rain right 80% · 15 rain days`), which wraps onto 2–3 lines per source on Android and is harder to compare across sources than a columnar table.

## Proposed Design

### 1. Larger Shared Accuracy Font Sizes (`TemperatureAccuracyTable.kt` in `:shared`)

- Increase shared accuracy table typography (used by both Temperature and Rain amount tables on both platforms):
  - `TABLE_FONT_SP`: `14f` → `16f`
  - `LEGEND_FONT_SP`: `13f` → `14f`
- Bump section headings to match (`16sp` bold on Android, `15sp` bold on desktop; `Accuracy (last 30 days)` title `17sp` / `16sp`).

### 2. Shared Rain Amount Table Model & Layout (`RainAccuracyTable.kt` in `:shared`)

Mirror `TemperatureAccuracyTable` in `:shared`:

- **6 columns (`Column`: `RANK`, `SOURCE`, `ERR`, `BIAS`, `HIT`, `DAYS`):**
  ```
  #   Source    ±Err     Bias    Hit   Days
  1   Meteo    .077in  +.02in    80%     15
  2   Tmrw     .082in  +.041in   89%     11
  3   Silur    .13in   −.026in   88%     11
  4   NWS      .13in   −.039in   85%     12
  ```
  - `RANK`: 1-based rank for `ScoreLine.Ranked`, `"—"` for `TooFewRainDays` / `NoScoredDays`.
  - `SOURCE`: `source.shortDisplayName`, left-aligned; viewed source row bolded (matching Temperature Accuracy and "All sources").
  - `±Err`: `RainAccuracySummary.amount(meanAbsErrorMm)` (inches or mm per locale), `"—"` when unranked.
  - `Bias`: `RainAccuracySummary.signedAmount(biasMm)` (`+` = too wet, `−` = too dry, `"0"` when even), `"—"` when unranked. Matches the `forecast − actual` sign convention of the Temperature table directly above it.
  - `Hit`: `RainAccuracySummary.percent(hitRate)` when available, `"—"` otherwise.
  - `Days`: `rainDays` for `Ranked` and `TooFewRainDays`, `"—"` for `NoScoredDays`.
- **Content-sized layout (`RainAccuracyTable.layout`):**
  - Pure JVM layout sizing all 6 columns to their widest header or bold cell, distributing spare width evenly across the 5 inter-column gaps, and shrinking proportionally if narrower than content.
- **Viewed-day line + Legend (right below the table on both platforms):**
  - Keep the viewed-date line (`rainDayText` / `DesktopRainAccuracyText.day`, e.g., `"Today: scored after midnight"` or `"Sun, Dec 6: actual .14in …"`) directly below the table so navigating days still updates it without reloading.
  - Add a compact legend (bold terms, `14sp`):
    - **1d prior** forecasts from the previous day, graded against rain gauges
    - **±Err** average absolute error on rain days, last 30 days
    - **Bias** average forecast minus measured (`+` = too wet, `−` = too dry)
    - **Hit** % of days rain / no-rain matched
    - **Days** rain days scored (needs ≥ 3 to rank)

### 3. Platform UI Integration (Thin Shells)

- **Android (`activity_forecast_comparison.xml`, `ForecastComparisonActivity.kt`, `strings.xml` + all 19 locales):**
  - Add `accuracy_rain_container` inside `accuracy_card` with `accuracy_rain_heading`, `accuracy_rain_table`, `accuracy_rain_day_text`, and `accuracy_rain_legend` (leaving `accuracy_summary_text` for loading / error / empty states).
  - Reuse `comparisonTextMeasurer(TemperatureAccuracyTable.TABLE_FONT_SP)` and `sourceCompareTableWidthPx()`.
  - Add new short string keys to `values/strings.xml` and all 19 locale `values-*/strings.xml` files.
- **Desktop (`RainAccuracyTableView.kt`, `ForecastComparisonWindow.kt`):**
  - Add thin Compose `RainAccuracyTableView` inside a `DataCard` (matching `TemperatureAccuracyTableView`), passing the `RainAccuracyReport` directly in `ComparisonData` so switching dates updates the viewed-day line cleanly and switching sources updates row bolding.

### 4. Living Documentation

- Update `arch/daily-history-extremes.md` ("Rain amount accuracy" section) to mention the shared `RainAccuracyTable`.

## Verification Plan

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/stats/RainAccuracyTableTest.kt`:
  - Cell formatting for `Ranked`, `TooFewRainDays`, `NoScoredDays`, wet/dry/even bias, and empty-report detection.
  - Content-sized column layout (`layout`) summing to `tableWidth` and narrow-width proportional shrinking.
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopRainAccuracyTableTest.kt`:
  - Compose UI test verifying ranked rows, viewed-day line, 1d-prior legend, and empty state render in `RainAccuracyTableView`.

### New Integration Tests
- Verify existing `RainAccuracyHostContract` / `RoomRainAccuracyHostContractTest` / `DesktopRainAccuracyHost` output feeds `RainAccuracyTable.rows(report)` cleanly (covered in `RainAccuracyTableTest` + existing SQLite contract tests).

### Existing Tests Updated
- `app/src/test/java/com/weatherwidget/util/LocaleResourceParityTest.kt` (verified passing with all new rain table strings).
- Keep `DesktopRainAccuracyText.day` / `DesktopRainAccuracyTextTest` passing.

### Runtime & Gate Verification
- Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Visually verify both Temperature Accuracy (`16sp`) and Rain amount (`16sp`) tables and legends on `emulator-5554` and the live desktop app.
