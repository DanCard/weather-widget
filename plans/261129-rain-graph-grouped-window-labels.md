# Rain graph: one grouped label block per day/night window (both platforms)

User, 2026-11-29: "The two actuals on emulator are confusing. Should we say night act and day act, or
do you have other ideas? 'night act' can be in a smaller font. Can split up text on multiple lines if
that helps." Then: "I like 8a-8p. What if we grouped Predicted and actual text with the 8a-8p text or
night / day text? I think using a smaller font for 'Pred' will help."

## Evidence

Emulator 21:08 (logcat `PrecipGraphRenderer`): four separate labels, "Pred .13in" and "Act .11in"
for the day, "Pred .02in" and "Act .02in" for the night. Nothing names the windows; only the dotted
8pm line hints at the split, so two "Act" labels look like a duplicate.

## Design

In day/night mode (`RainPeriodSelection.Mode.DAY_NIGHT`: desktop always, Android at the zooms that use
it), each window gets one block instead of separate Pred / Act / radar labels:

```
   8a–8p          (heading: user's choice of hours; small, muted)
 Pred .13in       ("Pred" small, amount full size, white)
 Act  .11in       ("Act" small, amount full size, orange)
 radar sprinkles  (only when radar saw rain no gauge measured; muted blue)
```

1. **Heading:** "8a–8p" for the day window and "8p–8a" for the night *(Claude proposal: the same
   text while the night is under way, not "8p–now")*. 12/24-hour follows the existing hour-label
   format (`HourlyFooterLabels`), e.g. "20–08".
2. **Lines:** only the ones with something to show. A future night has no Act line; a dry window with
   only a forecast amount shows a heading and a Pred line.
3. **Sizes** *(Claude proposal)*: heading and the words "Pred"/"Act" at 0.7× the amount size; amounts
   unchanged.
4. **Placement:** the block is placed as one box by the shared `RainAmountLabelPlacer`, anchored over
   its window as Pred/Act are today. It avoids the curve and other labels with the same rules, and a
   block that cannot fit falls back the same way a label does now.
5. **Other modes unchanged:** the window-total and per-hour modes keep their single-line labels.

## Shared vs platform

- `:shared` builds the block: the lines, each line's text runs (small word + amount), colours, and
  the block's size from per-run measurements, then places it. A new `RainWindowLabel` in
  `RainPeriodSelection`'s package replaces the three period lists for DAY_NIGHT.
- Android (`PrecipitationGraphRenderer`) and desktop (`PrecipitationGraph`) only measure text runs and
  draw them where the shared layout says.

## Tests

- Shared: block lines for today's case (day: Pred .13 / Act .11; night: Pred .02 / Act .02), a future
  night (no Act), a radar-only window, the 24-hour heading.
- Shared: block placement avoids the curve, as the existing placer tests do for single labels.
- Android Robolectric (`RadarRainGraphRoboTest` style) and desktop: the same blocks from the same
  hours through each platform's layout.
- Live: emulator and desktop screenshots of this evening's graph.

## Docs

`arch/ARCHITECTURE.md` (Rendering and interaction: rain graph labels).
