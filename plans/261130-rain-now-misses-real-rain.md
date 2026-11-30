# Rain-now dots miss real rain (both platforms)

## Request (user, 2026-11-30)
"On desktop I haven't seen the current rain indicator firing." Then: "there is a bigger problem: It
is often raining and the widget says it is not raining."

## Evidence (desktop DB `radar_frames`, `observations`, autostart logs; NWS WMS replayed live)

1. **Radar "now" read a different pixel from radar history (FIXED in this change).**
   `RadarNowSampler.sample` queried the raw config point (37.4166014, -122.0888722); `fillHistory`
   and the daily label query the quantized site (37.417, -122.089). About 40 m apart, but at a
   shower's edge they fall in different ~1 km pixels. Replayed 2026-11-30: frames 08:51:57–08:56:01
   were dry at the raw point and green at the site; the 08:56:16 "now" sample read dry, so no dots.
   Across both days of overlap, 7 of 53 "now" samples were dry while the history frame was wet
   (Sun 18:23, 18:33; Mon 08:56 ×5); never the reverse.
   Fix: `sample()` reads `LocationMatch.quantize`d coordinates (`RadarNowSamplerTest`).
2. **The station input is dry while it rains.** KNUQ (3.8 km, AUTO) measured `P0011` (2.8 mm) for
   17:55–18:55 Sun, yet its 18:15 and 18:35 reports said `BR` only; its 17:15/17:35 said `HZ`/`BR`.
   The 20-minute reports carry no precip group, so `RainNow.stationLevel` reads dry until the :55
   report, which the NWS API delivers ~60–80 min late. KSJC (15.9 km) said "Light Rain" every 5 min
   from 17:20 to 18:55 but is not an input (nearest station only).
3. **Radar is one ~1 km pixel every 10 min (charging) / 20 min (battery).** A shower clipping the
   site is missed between samples (Mon 09:01:57 wet frame fell between the 08:56 and 09:06 runs).
   Sun 18:16–18:46 radar history was wet in all four frames; the dots were off at 18:23 and 18:35.
4. **The desktop was asleep** 04:56–07:47 Mon; the 06:34–07:23 echoes were backfilled at 07:47. No
   live input exists then; not addressable.
5. Tomorrow.io is an input only while it is the displayed source (by design, user 2026-11-15).

## Proposed changes *(Claude proposal: thresholds open)*
- **A. Radar neighbourhood:** read a small box around the site (e.g. 5×5 px ≈ ±2 km via one
  `GetMap` PNG) and take the strongest echo, instead of the centre pixel only. Catches showers at a
  pixel edge. Same rule for history frames so the label and the dots agree.
- **B. Radar from history as well as "now":** RainNow also takes the newest stored `radar_frames`
  row within `RADAR_MAX_AGE_MS`, so a wet frame read by `fillHistory` lights the dots even when the
  "now" pixel came from a later dry frame.
- **C. Nearby stations:** any official station within N km (e.g. 20 km) reporting RA/DZ in its
  newest report within 30 min lights SPRINKLING ("rain nearby"), not RAINING. KSJC's 5-min reports
  would have lit the dots all of Sun 17:20–18:55.
- **D. (optional)** Faster radar sampling (5 min) while any echo is within the box.

## Tests
- Shared `RainNow` + `RadarNowSampler` integration test (MockEngine PNG/feature info + in-memory
  FrameStore): Sun 2026-11-29 18:00–19:00 and Mon 08:50–09:10 fixtures light the dots.
- Desktop + Android: dots on in a render test for a verdict from each new input.
- Update `arch/` rain-now section.

## Approved (user, 2026-11-30: "I like a, b, and d.") — C (nearby stations) not taken
- **A.** One WMS `GetMap` PNG per read (21×21 px over ±10 km, ≈1 km px, decoded in `:shared` by a
  small PNG reader since `javax.imageio` is not on Android). The site value is the strongest echo
  within 2 km of the site (`RadarArea`); "now" samples and `radar_frames` both store it, so the dots
  and the daily "rain radar" label read the same rule. The same image says whether any echo is within
  10 km (`RadarNowSample.areaEcho`). Replayed 2026-11-30: GetMap pixels equal GetFeatureInfo's
  apart from neighbour-pixel resampling.
- **B.** After each read (`RadarNowSampler.refresh`): the stored radar input is the strongest of the
  new sample and the wet `radar_frames` rows of the last `RainNow.RADAR_MAX_AGE_MS`, stamped with
  the frame's own time so it ages out as before.
- **D.** `RadarWatch`: while the screen is on and the last read saw an echo within 10 km, a
  radar-only read every 5 minutes, riding the existing screen-on ticks (desktop daemon's 60-s presence
  loop while present; Android's screen-on `UiTick`). No new schedules or alarms.
