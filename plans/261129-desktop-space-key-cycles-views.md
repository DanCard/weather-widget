# Desktop: Space cycles the main window's views

User, 2026-11-29: a key to move to the next graph, plus `t`/`c`/`r` to jump to temperature/cloud/rain
(added mid-task). Enter considered, not wanted. Space on Daily → Temperature; Space on Rain chance → Daily.

## Behavior

- Space in the main popup: `DAILY → TEMPERATURE → CLOUD_COVER → PRECIPITATION → DAILY`.
  Temperature → Cloud → Rain is the header graph selector's existing order (`GraphSelector.next`);
  Space adds Daily at both ends.
- Changes `viewMode` only, like the header taps (months zoom, date offset and source untouched).
- `t`/`c`/`r` jump to TEMPERATURE / CLOUD_COVER / PRECIPITATION (`GraphSelector.forKey`); pressing
  the current view's key does nothing.
- Home = the header's home button (hourly → daily; daily → reset source or recentre on today), added
  later the same day. One `homeClick` in `WidgetHeader` serves both; the header registers it with
  the window like the ←/→ handler. No home action → key not consumed.
- Main popup only; Forecast Comparison and Current Observations keep their keys.

## Design

1. `:shared` `GraphSelector.nextWithDaily(current)`: the cycle rule, next to `next`/`previous`.
2. `:desktop` `handlePopupPreviewKeyEvent`, wired to the popup `Window`'s `onPreviewKeyEvent`: Space
   is taken before a focused header button can treat it as a click. The popup has no text fields
   (the location picker is its own window), so nothing loses typed spaces.
3. Log `VIEW_KEY space <from> -> <to>` at debug level (one per key press).

## Tests

- `HeaderButtonsTest`: the cycle, from each view.
- Desktop Compose test: a focused clickable plus the real preview handler; pressing Space cycles
  the view through all four and never clicks the button.
- Live check: Space in the running desktop app, screenshots of each view.

## Docs

`arch/operations.md` / desktop docs: list the popup's keys (Esc, ←/→, ↑/↓, Space).
