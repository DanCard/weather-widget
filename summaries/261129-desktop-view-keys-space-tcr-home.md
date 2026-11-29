# Desktop main-window keys: Space, t/c/r, Home (2026-11-29)

Plan: `plans/261129-desktop-space-key-cycles-views.md`. Current behavior: `arch/ARCHITECTURE.md`
("Desktop main-window keys").

## User prompts

1. "Desktop: I'd like a key to toggle or jump between temperature, cloud cover, and rain chance.
   Maybe t, c, and r. But what about a simple code just to move to the next graph? Can we have space
   bar do that or do you suggest something else?"
2. "Could enter work instead of space, or is space better?"
3. "Lets go with just space for now. If I hit space on the daily graph, lets toggle to temperature.
   If I hit space on rain chance, lets toggle to daily graph."
4. (mid-task) "I wanted the t, c, and r keys also"
5. "Have the home key work the same as the home button."
6. "Write a session summary to summaries/"

## Decisions

1. **Space, not Enter.** In Compose Desktop a focused button treats both Space and Enter as a click,
   so neither avoids that. Space usually means "next" and is easier to hit. Enter stays free for
   confirming things later.
2. **Space order:** Daily → Temperature → Cloud → Rain → Daily. This is the header graph button's
   existing Temperature → Cloud → Rain order (`GraphSelector.next`), with Daily added at both ends to
   match the user's two rules.
3. **t / c / r** jump to Temperature / Cloud / Rain. Pressing the key for the view already shown does
   nothing. No `d` key, because it wasn't asked for.
4. **Home = the header's home button.** From a graph it goes to Daily. In Daily it either resets to
   the preferred source or recentres on yesterday and today. When the button has no action, the key
   isn't consumed.
5. **Main popup only.** Forecast Comparison and Current Observations keep their own keys.

## Implementation

1. `:shared` `GraphSelector.nextWithDaily` (the Space order) and `GraphSelector.forKey` (the letters)
   in `HeaderButtons.kt`.
2. `:desktop` `handlePopupPreviewKeyEvent` is connected to the popup `Window`'s `onPreviewKeyEvent`.
   Space and the letters are caught before focused content sees them, including on key release. The
   popup has no text field (the location picker is its own window).
3. Home: `WidgetHeader` builds one `homeClick`, which the button uses and which it registers with the
   window through `onRegisterHomeKeyHandler`. The window holds it in an `AtomicReference`, not
   Compose state, because the header re-registers on every composition. `handlePopupKeyEvent` handles
   `Key.MoveHome`.
4. Each key press logs `VIEW_KEY <key> <from> -> <to>` (Home: view, dateOffset and source) at debug
   level.

## Evidence

1. `DesktopPopupViewKeysTest` (3 tests), using real Compose key dispatch with a focused clickable:
   - Space went through DAILY, TEMPERATURE, CLOUD_COVER, PRECIPITATION, DAILY with `buttonClicks=0`.
   - The letters r, t, c, c, r gave the expected views.
   - Control: with no preview handler, the focused button took Space as a click (`buttonClicks=1`),
     which shows why the handler is needed.
2. `DesktopHomeKeyTest` (4 tests) renders the real `WidgetHeader`. For the graph, recentre and
   source-reset cases, clicking the home button and pressing Home end in the same config. With no
   home action, the key is not consumed.
3. `HeaderButtonsTest` covers `nextWithDaily` and `forKey`.
4. Live desktop app (xdotool, real key presses on the focused window):
   - Space and t/c/r produced the right views; screenshots and `VIEW_KEY` log lines matched.
   - Home took the Rain graph to Daily.
   - With today panned off screen, Home recentred on yesterday and today.
   - Gotcha: `xdotool key --window` sends synthetic X events, which Java ignores. Activate the window
     and send plain `xdotool key` instead.
5. `./scripts/unit-tests.sh`: 7436 passed. The emulator gate was skipped because Android only gained
   unused shared functions.

## Files

- `shared/src/main/kotlin/com/weatherwidget/shared/util/HeaderButtons.kt`
- `shared/src/test/kotlin/com/weatherwidget/shared/util/HeaderButtonsTest.kt`
- `desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopWindowHosts.kt`
- `desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopWidgetHeader.kt`
- `desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopWidgetPopup.kt`
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopPopupViewKeysTest.kt` (new)
- `desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopHomeKeyTest.kt` (new)
- `arch/ARCHITECTURE.md`, `plans/261129-desktop-space-key-cycles-views.md`

Not committed.
