# Rain-now dots stay on after a shower has passed (both platforms)

## Request (user, 2026-11-30 21:00)
"fold-4 : why current rain?" — the Fold 4 header showed the rain-now dots while it was dry.
Fix approved ("ok") after the evidence below.

## Evidence (Fold 4 logcat + `radar_frames`, 2026-11-30)
1. Site frames: 20:22 green, 20:31 green-teal (RAINING), 20:42 blue, 20:51 dry; the 20:54
   screen-on read dry (`255,255,255,0`, nearest echo 2.1 km); KNUQ dry.
2. `RADAR_NOW reason=radar_watch frame outranks read: frame=04:31:55Z rgba=83,210,167,255
   level=RAINING read=255,255,255,0` — `RadarNowSampler.refresh` keeps the **strongest** wet frame of
   the last 25 min, so the 20:31 frame beat two newer dry/weaker frames and the dry read.
3. Flicker: `sample()` stores the dry read, a render at 20:54:23.364 logged `level=off`, then the
   promotion overwrote it and the next render logged `RAINING` again.
4. The 20:31 frame expired at 20:57, but the 20:58 and 21:00 UI ticks logged
   `WIDGET_PAINT state=skipped_ui_only`: the daily view skips same-day UI-only repaints, so the dots
   stayed until the next data paint. Desktop re-reads rain-now every minute and is not affected.

## Changes
- **A (shared, both platforms).** `RadarNowSampler.refresh` promotes only the **newest** stored
  frame in the last `RainNow.RADAR_MAX_AGE_MS`, and only when it is wet and outranks the read. A
  newer dry frame (`FrameStore.newestFrameMs` after the newest wet one) ends the shower. The
  2026-11-29 18:23 case (newest frame wet, read dry) still lights the dots.
- **A2.** `refresh` stores its result once (the read, or the promoted frame), so a render between the
  two writes cannot flash the other value.
- **B (Android).** A UI-only daily repaint is no longer skipped when the rain-now level resolved now
  differs from the one recorded at the last daily paint (`WidgetRenderer.dailyPaintedRainNow`), so
  the dots clear when the radar sample ages out. Logs `WIDGET_PAINT state=rain_now_changed`.

## Tests
- `RadarWatchTest`: replay of 2026-11-30 20:22/20:31/20:42/20:51 frames + dry read → no promotion,
  `RainNow` off; existing 11-29 replay still promotes.
- `RadarNowSamplerTest`/`RadarWatchTest`: store written once per refresh.
- `WidgetRendererDailyUiOnlyRepaintTest`: pure predicate + Robolectric render through
  `updateWidgetWithData` with a stored radar sample that changes level → UI-only tick repaints.
- Docs: `arch/forecast-and-observation-cadence.md` (promotion rule), `arch/ARCHITECTURE.md`
  (daily UI-only skip exception).
