# Tap a row in "All sources" to make it the current source

## User Prompts

1. 1: "forecast Comparison" : "All sources" Can we make it so clicking on a source sets that source to the current source?
   2: In high forecast evolution, increase he font size of the current API indicator.  Maybe double the font size.
2. right above the label "High forecast evolution" is a api indicator.  Double the font size of that API indicator.

(Item 2 is a constant change, done separately without a plan: shared
`ForecastEvolutionStyle.SOURCE_LEGEND_TEXT_SIZE_SP` = 22 sp. This plan covers item 1 only.)

## Evidence: what "current source" already means on this screen

- The Forecast Comparison source pill (top right, e.g. "Silur") **already switches the main source**:
  the widget/panel's displayed source follows it, counted as `SourceViewTrigger.COMPARISON`
  (plans/261119-sync-data-screen-sources-with-main.md; `DesktopDataScreenSourceSyncTest`
  "comparison pill switches the main source"; Android `ForecastComparisonSourceSyncRoboTest`).
  - Desktop: `cycleDisplaySource(config, forward, COMPARISON, saves.sourceSwitch)` →
    `DesktopSourceSwitch.switchTo(config, next, trigger, onUpdateConfig)`.
  - Android: `ForecastComparisonActivity.cycleApiSource()` → sets `cachedRequestedSource`, repaints,
    `DataScreenSourceSwitch.launch(..., SwitchKind.COMPARISON, nextSource)`, `loadData(...)`.
- The "All sources" rows are the visible sources (`DaySourceComparison.load` over `visibleSources`),
  so every row is a source the pill can reach. The viewed source's row is already **bold**.
- Today rows are not clickable on either platform; only headers are (sort).

So the feature is: **tapping a row does exactly what the pill does, but jumps straight to that row's
source** instead of cycling to the next one.

## Fix

1. **`:shared` decision** — `DaySourceComparison.rowTapTarget(row, viewedSourceId, switchableIds): WeatherSource?`
   returns the source to switch to, or null when the row is already the viewed source or is not in the
   current visible list (defensive; prevents a switch to a source the pill could not reach). Logged at the
   existing `SOURCE_SWITCH` / source-view tally points through the platform switch paths (no new tag).
2. **Desktop** — `DaySourceComparisonTable` gets `onRowTap: (WeatherSource) -> Unit`; each value row is
   `clickable` (pointer cursor) with a test tag `source_compare_row_<id>`. `ForecastComparisonContent`
   wires it to `DesktopSourceSwitch.switchTo(config, target, SourceViewTrigger.COMPARISON, saves.sourceSwitch)`
   (the pill's save path, so "only the pill's save may change the source" still holds — the row uses the
   same save).
3. **Android** — split `cycleApiSource()` into `cycleApiSource()` → `switchToSource(next)`;
   `comparisonRow(...)` for value rows gets an `onClick` that calls `switchToSource(target)` when
   `rowTapTarget` returns non-null. Ripple background on the row as touch feedback.
4. **Trigger accounting** — row taps count as `SourceViewTrigger.COMPARISON`, the same as the pill
   (*Claude proposal*; a separate `COMPARISON_ROW` trigger is possible if you want them told apart in
   `SOURCE_VIEW_PROBABILITY`).
5. **Docs** — `arch/ARCHITECTURE.md` `DaySourceComparison` entry: rows are tappable and switch the
   current source like the pill.

Not included (not requested): a hint line in the table legend saying rows are tappable.

## Tests

- `:shared` unit: `rowTapTarget` — other visible source → that source; viewed source → null; source
  not in the visible list → null.
- Desktop integration (Compose + real SQLite, extends `DesktopDataScreenSourceSyncTest`): open the
  comparison on SILURIAN, click the `NWS` row → saved config's display source is NWS, counted as
  `COMPARISON`, the pill reads NWS and the NWS row is bold; clicking the bold row changes nothing.
- Android integration (Robolectric + Room, extends `ForecastComparisonSourceSyncRoboTest`): click the
  NWS row → widget source switched through the shared runner, pill text updates, data reloads for NWS.

## Verification

- `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.
- Desktop: open Forecast Comparison, click a row, confirm the panel/widget source changes
  (`SOURCE_SWITCH` / `SOURCE_VIEW` rows in `app_logs`).
- Android: same on a device, confirming the widget's API indicator follows.
