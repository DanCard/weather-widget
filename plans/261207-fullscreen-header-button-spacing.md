# Full-Screen Header Right-Side Button Spacing

## User Prompts

1. `Fold-4 : header row, it would be nice if we could get right side buttons spaced further apart.  What do you think?`
2. `was thinking mostly on the full screen view`

## Evidence & Root Cause

Captured Fold-4 inner display (`SM_F936U1`, `1812×2176 @ 420 dpi`, `690dp × 829dp`) showing `FullscreenWidgetActivity`:

- In `app/src/main/res/layout/activity_fullscreen_widget.xml`, every right-side icon button (`fullscreen_btn_home`, `fullscreen_btn_observations`, `fullscreen_btn_graph_selector`, `fullscreen_btn_months`, `fullscreen_btn_comparison`, `fullscreen_btn_settings`, `fullscreen_btn_close`) is hardcoded to `34dp × 38dp` with `padding="7dp"` (`20dp` icon glyph, only `14dp` visual gap between neighbors).
- `fullscreen_source_pill` has `layout_marginStart="4dp"` and `0dp` end margin, placing the pill capsule only `11dp` from the left neighbor icon and `7dp` from the Settings gear.
- On the `690dp` Fold-4 inner display, all 7 right-side controls pack into ~`256dp` while `fullscreen_header_date` (`Mon, Dec 7`) sits in ~`330dp` of mostly empty space. Touch targets (`34dp × 38dp`) sit well below Android's `48dp` target guideline.
- Meanwhile, on the Fold-4 cover display (`344dp` wide), the same hardcoded `256dp` right cluster crowds out the date when daily delta/rain are visible.
- The home-screen widget and desktop headers already solve width-responsive button air via `:shared` `HeaderButtonZone` (`8/12/20/32dp` air rungs → `52dp` zones at `≥ 450dp`), but `FullscreenWidgetActivity` does not use `HeaderButtonZone`.

## Proposed Fix

### 1. Shared layout rule in `:shared` (`FullscreenHeaderSpacing.kt`)

Add a pure Kotlin sizing planner in `shared/src/main/kotlin/com/weatherwidget/shared/util/FullscreenHeaderSpacing.kt` built directly on `HeaderButtonZone`:

- **Constants**:
  - `ICON_SIZE_DP = 20f` (matches current rendered `20dp` icon glyphs).
  - `BUTTON_HEIGHT_DP = 44f` (larger vertical hit target inside the `48dp`-minHeight header).
  - `MIN_PILL_MARGIN_DP = 2f`, `PILL_MARGIN_FRACTION_OF_AIR = 0.3125f` (gives `10dp` at `32dp` air, `6dp` at `20dp`, `4dp` at `12dp`, `3dp` at `8dp`, `2dp` at `6dp`).
- **Preferred sizing (width-driven, from `HeaderButtonZone`)**:
  - `preferredZoneDp = HeaderButtonZone.zoneDp(ICON_SIZE_DP, headerWidthDp)` → `52dp` (`≥ 450dp`), `40dp` (`420..449dp`), `32dp` (`360..419dp`), `28dp` (`< 360dp`).
  - `preferredPillMarginDp` = `10dp` at `32dp` air (giving `16dp + 10dp = 26dp` visual gap between neighbor icon and pill capsule edge, visually matching the `32dp` icon-to-icon gap).
  - `minZoneDp = HeaderButtonZone.minZoneDp(ICON_SIZE_DP)` (`26dp`).
- **Fit clamping for medium/narrow screens**:
  - Given `headerWidthDp` (inner width after header horizontal padding), `leftClusterWidthDp`, `minDateWidthDp` (date text + breathing gap, e.g. `12dp`), `sourcePillWidthDp` (using the widest enabled source label so cycling sources doesn't shift buttons), and `iconButtonCount` (visible action buttons + Settings + Close):
  - If `iconButtonCount * preferredZoneDp + sourcePillWidthDp + 2 * preferredPillMarginDp <= availableRightDp`, return preferred values unchanged (so on Fold-4 `690dp` and tablets, every button stays pinned at `52dp` with `10dp` pill margins regardless of source/view switches).
  - Otherwise, smoothly clamp `zoneDp` down toward `minZoneDp` (`26dp`) and scale `pillMarginDp` proportionally down to `MIN_PILL_MARGIN_DP` (`2dp`) so the date stays visible and nothing overflows on narrow/medium screens (`344dp` Fold-4 cover, `412dp` phones, `460dp` split-screen).
- **Padding calculation**:
  - Returns `buttonZoneWidthDp`, `buttonHeightDp`, `iconHorizontalPaddingDp = (buttonZoneWidthDp - ICON_SIZE_DP) / 2f`, `iconVerticalPaddingDp = (buttonHeightDp - ICON_SIZE_DP) / 2f`, and `pillHorizontalMarginDp` so `ImageButton` (`scaleType="fitCenter"`) always draws `20dp` icons centered cleanly inside the widened touch zones without distorting icon size.

### 2. Wire into `FullscreenWidgetActivity` & `activity_fullscreen_widget.xml`

- Keep `activity_fullscreen_widget.xml` defaults reasonable (`44dp` button height, `4dp` symmetric pill margins, `paddingVertical="2dp"` on `fullscreen_header` so `44dp` buttons fit cleanly inside the `48dp` header).
- In `FullscreenWidgetActivity`:
  - Add a `fullscreenHeaderView` reference (`R.id.fullscreen_header`) and a layout-change listener so fold/unfold, rotation, and split-screen resizes re-apply header button spacing.
  - Add `applyHeaderButtonSpacing()` called from `bindHeader(...)` (after view visibilities and texts are updated) and on header width change:
    - Measures `leftClusterWidthDp`, `dateWidthDp`, and max visible source pill width (across enabled sources, via `Paint.measureText` + pill horizontal padding & `minWidth`, falling back to current pill text).
    - Calls `FullscreenHeaderSpacing.resolve(...)`.
    - Updates `layoutParams.width`, `layoutParams.height`, and padding on the icon buttons (`btnHome`, `btnObservations`, `btnMonths`, `btnComparison`, `btnSettings`, `btnClose`), width/height on `btnGraphSelector`, and `marginStart`/`marginEnd` on `sourcePillView` (skipping redundant `requestLayout()` when resolved px values are unchanged).
    - Keeps `Log.d` diagnostic trace when resolved spacing changes (width, button count, zone dp, pill margin dp) for easy verification.

### 3. Living Documentation

- Update `arch/ARCHITECTURE.md` in the Android full-screen viewer section to note that `FullscreenWidgetActivity` shares `:shared`'s `HeaderButtonZone` width rungs via `FullscreenHeaderSpacing` for responsive right-side button spacing and touch targets.

## Verification Plan

### New Unit / UI Tests
- `shared/src/test/kotlin/com/weatherwidget/shared/util/FullscreenHeaderSpacingTest.kt` (`ShortDuration`):
  - Fold-4 inner (`690dp`): returns full `52dp` button zones (`16dp` horizontal padding around `20dp` icons) and `10dp` symmetric source pill margins in both hourly and daily (with delta + rain) modes.
  - Fold-4 cover (`344dp`) and medium-wide (`460dp`) tight rows: clamps zone width smoothly down toward `26dp` (`minZoneDp`) and pill margin down toward `2dp` without overflowing the available budget.
  - Standard phone (`412dp`): uses `32dp` preferred rung when room allows, clamps when daily delta + rain tighten the row.
  - Padding invariant: `buttonZoneWidthDp - 2 * iconHorizontalPaddingDp == ICON_SIZE_DP` and `buttonHeightDp - 2 * iconVerticalPaddingDp == ICON_SIZE_DP`.
  - Source stability: passing the widest enabled source pill width keeps button zones identical across `NWS` and longer source labels when room allows.

### New Integration Tests
- Extend `app/src/test/java/com/weatherwidget/ui/FullscreenWidgetRoboTest.kt` (`MediumDuration`):
  - Real `FullscreenWidgetActivity` layout test at `690dp` (Fold-4 inner) vs `344dp` (Fold-4 cover) verifying that `btnHome`/`btnObservations`/`btnComparison`/`btnSettings`/`btnClose` and `sourcePillView` actually receive widened `52dp` zones + `10dp` pill margins on wide screens and clamped narrower zones on cover-screen widths, while keeping icon drawable bounds at `20dp`.

### Existing Tests Updated
- Run existing `:shared`, `:app`, and `:desktop` suites via `./scripts/staggered-tests.sh --install` to ensure zero regressions.

### Runtime Verification
- Install debug APK and visually verify `FullscreenWidgetActivity` header spacing via screenshot on emulator / Fold-4 (if reconnected), checking both daily and hourly views and confirming tap targets (Home, Observations, Graph selector, History, Source pill, Settings, Close).
