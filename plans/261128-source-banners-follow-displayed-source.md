# Source banners follow the displayed source (both platforms)

User, 2026-11-28: "Desktop: When I'm wapi for next tuesday it says no data for rain chance graph, I then
switch to nws api and the warning continues to display. API specific messages should disappear when
changing api." Then: "Fix it everywhere always."

## Evidence

1. **Desktop, no-hourly banner** (`app_logs`, 11:00): 11:00:03 switch to WEATHER_API → 11:00:04
   `HOURLY_PAN_CHECK action=NoDataMessage(date=2026-12-01) displaySource=WEATHER_API` → 11:00:06
   `CONFIG_SAVE weatherSource: WEATHER_API -> NWS`. `noHourlyMessage` was `remember { }` with no key,
   so it stayed up for its 8 s (`NoHourlyChecker.MESSAGE_DURATION_MS`).
   **Already fixed in the working tree:** keyed on `config.displaySource`. The regression test
   `switchingSourceDropsTheOldSourcesNoHourlyBanner` fails without the key and passes with it.
2. **Android, same bug, seen on the emulator** (Generic_Foldable_API36, widget 64, 11:23:40–43):
   `FetchBanner: show text=Silur refreshed` → 1.3 s later a `TOGGLE_API` switch
   (`SOURCE_SWITCH_E2E … to=NWS phase=critical paintMs=86`). The screenshot after the switch shows the
   NWS graph with **"Silur refreshed" still over it**.
3. **Root cause on Android:** one transient slot (`WidgetPresentationStateStore`
   `setTransientMessage`) holds both source messages (no-hourly banners, refresh notices) and
   source-neutral ones ("Getting weather for {place}…"). Nothing records which source a message
   belongs to, and `DailyViewHandler.bindTransientMessage` rebinds whatever is there on every paint,
   including the switch's paint.
4. **Desktop refresh notices, from reading the code:** `RefreshNoticeState.Shown` holds only text, so
   "Silur refreshed" would outlive a switch for its 3 s (`RefreshNotice.DURATION_MS`) the same way.

## Fix: each message records its source and shows only under that source

Filter at draw time rather than clearing at the switch. That covers every way the source can change
(API button, daily home button, data screens, Settings changing the visible sources) without a new
`SourceSwitchRunner.Host` step. Desktop's switch host has no access to the popup's Compose state, so
the step would be a no-op there anyway.

1. **:shared**: `SourceBanner.showsUnder(ownerSourceId: String?, displayedSourceId: String)`, true
   when the owner is null (source-neutral) or matches. Both platforms call it, plus one log-line
   formatter for `SOURCE_BANNER_HIDDEN owner=… displayed=… text=…` (VERBOSE, called per paint).
2. **Android**
   - The transient slot stores an optional owner source id beside the text and expiry.
     `FetchBanner.show(…, sourceId: String? = null)`.
   - Owners: `WidgetDayClickCoordinator` (all four no-hourly writers) passes the widget's display
     source, `RefreshToast` passes the notice's source (null for Settings' all-sources refresh), and
     `LocationChangeBanner` passes none.
   - `bindTransientMessage` and `RefreshToast`'s "slot busy?" check read through the filter, so a
     hidden Silur notice neither shows over NWS nor blocks NWS's own notice.
   - `completeOnDemand`: a result whose fetch source is no longer displayed logs `superseded` and
     shows nothing. Today the switch would leave the slot empty and let the old result through.
3. **Desktop**
   - `RefreshNoticeState.Shown` gains `ownerSourceId`, and `textFor` filters by the displayed source.
     The callers in `DesktopUiApplication` already have the `WeatherSource`.
   - No-hourly banner: keep the `remember(config.displaySource)` key that is already in place. It
     drops the state outright, so a pending fetch for the old source completes into nothing.

Switching back to the old source within a message's lifetime shows it again, since it is still that
source's news. This is a side effect of filtering rather than clearing, not something you asked for.

## Tests

- **:shared**: `SourceBannerTest`, covering null owner, matching owner and other owner.
- **Android Robolectric integration** (real `WidgetStateManager` prefs, `FetchBanner`,
  `bindTransientMessage` on real RemoteViews):
  - A Silur-owned notice is hidden after the display source is set to NWS.
  - A location banner survives the switch.
  - An NWS notice is not blocked by a hidden Silur one.
  - `completeOnDemand` for the old source is superseded.
  All four must fail on the current code.
- **Desktop**: the existing compose test, plus a `RefreshNoticeState` + popup test in which a Silur
  "refreshed" notice disappears when the config switches to NWS.
- **Emulator**: repeat the reproduction above (refresh, then `TOGGLE_API` within 3 s) and take a
  screenshot.
- **Desktop app**: `buildStart-desktop.sh`, then check by hand.
- **Gate**: `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`.

## Docs

`arch/forecast-and-observation-cadence.md` (the no-hourly banner paragraph, already noted for desktop)
gets the both-platform rule. `rg` `arch/` for the refresh notice doc and link to that paragraph rather
than repeating it.
