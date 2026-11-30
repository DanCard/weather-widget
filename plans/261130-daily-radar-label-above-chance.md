# Daily radar label: keep the chance % and peak hour, radar on top (both platforms)

## Request (user, 2026-11-30)
1. "Desktop: daily desktop view: "rain (radar)" wiping out % rain not helpful. Why "rain (radar)"?
   Maybe also add % rain chance? Reduce font of "rain (radar)" and shorten to (rain radar)."
2. "keep the peak hour also"

## Evidence
- Desktop 2026-11-30 (Mon 30): `DailyRainLabelLayout` logged `text="rain (radar)"` for today, no
  gauge rain, NWS chance present; the % and the peak hour were both suppressed.
- Cause: `DailyRainLabels.buildDailyRainLabel` orders measured amount → radar → chance %, and
  `DailyColumnBuilder` drops the peak hour under a radar label (plans/261129-radar-observed-rain-history.md).

## Done already (small change)
- "rain (radar)" → "rain radar"; radar labels drawn at `DailyRainLabels.RADAR_FONT_SCALE` (0.75).

## Change
- Day window only. When radar would have won the day label and a chance/forecast label exists
  without it, the column keeps that label (and its peak hour) and carries the radar word in a new
  `DailyColumn.dailyRainRadarLabelText`.
- Shared `DailyRainLabelLayout.layoutDay` stacks it: % (high label) → peak hour → radar, the radar
  line at the base scale × `RADAR_FONT_SCALE`, in `RadarRain.LABEL_ARGB`, kept within `peakCeiling`
  like the peak hour (dropped, with a log, if it would leave the drawable area).
- Radar still takes the main slot when there is no other label (e.g. a past day with no chance).
- A measured gauge amount still wins outright; no radar line beside it.
- Night (user, 2026-11-30: "For night, show % and rain radar. Shorten rain radar to just rain, and
  just a tiny font. Shouldn't be wider than % rain."): the night % stays; radar's word ("rain" for a
  green echo, `RadarRain.Kind.nightStackLabel`) at `NIGHT_RADAR_STACK_SCALE` (0.6) of the %'s size,
  shrunk further to be no wider than the %.
- Revised (user, 2026-11-30: "rain should go below %. The % is more interesting... if there isn't
  room for rain then it shouldn't show."): the % is placed exactly as without radar; the word goes
  1 dp under its ink (`Placed.below`) only when its ink is clear of all obstacles/earlier labels and
  inside the canvas, else it is dropped and logged (`nightRadarWord skipped`).

## Tests
- `DailyColumnRadarTest`: builder → column → shared layout: chance + peak + radar line, order and scales.
- `DailyRainLabelLayoutTest`: radar line placement above the peak, and above the % without a peak.
- Desktop + Android draw `labels.radar`; verify on the desktop app and installDebug.
