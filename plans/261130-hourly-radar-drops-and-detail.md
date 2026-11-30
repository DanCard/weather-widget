# Hourly rain graph: radar drops at real times, time spans, tap/hover detail (both platforms)

## Request (user, 2026-11-30)
1. "I'd like to be able to see details of when rain radar was active. Should we put more info on
   the hourly rain graph?"
2. "Would it look good if we changed the ticks to tear drop shape, like a rain drop?"
3. "Yes, do all proposals" — real-time marks coloured by strength, time span in the label,
   tap/hover detail, drops with a tick fallback.

## Before
`RadarTicks`: one tick per hour along the bottom edge, from the hour's start, as long as its wet
minutes; pale/thin for a light echo, solid otherwise. The label ("radar rain") had no times.

## Change *(Claude proposal: sizes and colours open)*
- **Marks at real times** (shared `RadarTicks.build`): one mark per wet 10-min frame, in the frame's
  own slot `[t, t+10 min)` of its hour. `RadarRain.Summary.frames` carries the hour's frames, so the
  platforms' existing hour lists bring them along with no new data path.
- **Strength colours:** light echo pale blue, sprinkles (station-confirmed) blue, rain green, heavy
  yellow (new `RadarRain.markArgb`).
- **Drops:** a teardrop (shared outline `RadarDrop.outline`, a polygon both platforms fill) when a
  10-min slot is at least `DROP_MIN_SLOT_DP` wide; below that the slot's tick (same colours).
  Drop height grows with strength.
- **Time spans in the label** (`RainPeriodSelection.radarPeriods`): "radar rain 6:34–7:23a" from the
  run's first to last wet frame ("8:53a" for one).
- **Detail** (shared `RadarDetail.text`): "Radar 6:34a echo · 6:54a rain · 7:04–7:23a echo · 8:53a rain".
  Desktop: hovering the strip shows it for the stretch under the pointer. Android: a touch zone over
  the strip (API 31+, as the Radar pill) shows it in the widget's message banner for the visible window.

## Tests
- Shared: marks at frame times, drop vs tick by slot width, colours/heights, label span, detail text.
- Desktop render test: drops drawn at their times; hover detail.
- Android Robolectric: renderer draws marks; tap action sets the banner text.
- Docs: `arch/ARCHITECTURE.md` radar section.
