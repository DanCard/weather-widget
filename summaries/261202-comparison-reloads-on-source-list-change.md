# Session Summary: Forecast Comparison Reloads When Sources Are Added or Removed

## User Prompts

1. `Desktop: When I add or delete weather api sources and return to "Forecast Comparison" window, I'd like the window to auto update with the changed sources.`

## Root Cause

- **Desktop**: `ForecastComparisonContent`'s load `LaunchedEffect` was keyed on `targetDate`, `source`,
  location, `dataUpdateCount`, today-boundary reloads and the rain lookahead, but not on `visibleSources`.
  The list was recomputed from the live config, yet the load never re-ran with it. Removing a source writes
  nothing to the DB, so `dataUpdateCount` never bumped; an added source appeared only once its first fetch
  landed.
- **Android** (same gap, fixed per "fix bugs on both platforms"): `ForecastComparisonActivity` reloads on
  return only through `StoredDataSeen` (a stored-data write), so a removal never reloaded "All sources" or
  the accuracy summary.

## Summary of Changes

1. **[ForecastComparisonViewLogic.kt](../shared/src/main/kotlin/com/weatherwidget/shared/graph/ForecastComparisonViewLogic.kt)** (`:shared`):
   - `sourcesChangedSinceLoad(loaded, current)`: add/remove/reorder is a change; no load yet is not.
   - `sourceForList(current, visible)`: keep the viewed source while enabled, else the first enabled.
   - `logSourcesChangedReload(...)`: INFO `HISTORY_SOURCES_CHANGED_RELOAD from=<ids> to=<ids>`.
2. **[ForecastComparisonWindow.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/ForecastComparisonWindow.kt)**:
   - Added `visibleSources` to the load effect's keys; records `loadedSources` and logs on change.
   - Not added to `ForecastComparisonReload.View`, so the reload swaps data in place (no "Loading…").
3. **[ForecastComparisonActivity.kt](../app/src/main/java/com/weatherwidget/ui/ForecastComparisonActivity.kt)**:
   - `loadData` records `loadedSources`; a new `repeatOnLifecycle(RESUMED)` block runs
     `reloadIfSourcesChanged()`: re-picks the viewed source, updates the source button, reloads data and
     the accuracy summary.
4. **[forecast-and-observation-cadence.md](../arch/forecast-and-observation-cadence.md)**: documented the
   source-list reload next to the stored-data reload rule.

## Tests

1. `ForecastComparisonSourcesChangedTest` (shared, short): 3 tests for the helpers.
2. `DesktopForecastComparisonSourcesTest` (desktop integration, real SQLite + live config):
   `removing and adding a source in Settings updates the open window without a data write`. Verified it
   **fails** with the new effect key removed and passes with it.
3. `ForecastComparisonReloadOnReturnRoboTest` (Android Robolectric):
   `returning after Settings changed the sources reloads once, and a removed viewed source moves on`:
   removing NWS (viewed) reloads once and the button shows Meteo; adding NWS back reloads once more; no
   `SCREEN_RELOAD` (stored-data) reload involved.

## Verification

- End-of-task gate `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh` passed:
  7572 JVM tests, 132/132 emulator tests, `installDebug` on 3 devices, desktop rebuilt and restarted.
- Not yet observed by hand in the running desktop app or on a device; check for
  `HISTORY_SOURCES_CHANGED_RELOAD` in the logs after toggling a source.
