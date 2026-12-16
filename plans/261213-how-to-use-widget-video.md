# Plan: Weather Analyzer Widget — "How to Use the Widget" Video Pipeline & Flagship Overview (16:9 → 9:16)

## User Prompts

1. `I'd like to create video(s) that explains how to use the widget.  Look at: ~/projects/colonize-other-solar-systems/ for ideas.`
2. Answers to scoping questions:
   - **Scope:** Start with Video 1 (2-min Flagship Overview), structured so follow-up deep dives reuse the same pipeline.
   - **Format & Opening:** Start with 16:9 and then redo for 9:16. Expect to start with an image of the widget, then zoom out with text and arrows explaining different things.
   - **Platform:** Android only for now. If good, do something similar for desktop later.
   - **Capture source:** Pixel-sized emulator (`Medium_Phone_API_36`, `1080×2400` @ 420 dpi) that already has the widget placed on the home screen.
3. `proceed, should we create a separate directory for this sub project?`
4. `Remove the music or lower substantially music volume.`
5. `Sometimes what the narration is talking about, isn't what is shown on the screen.  Can we get those in sync?  Especially when they say "tap" <something>. would be nice to show some kind of tapping animation and screen change.`
6. `Don't use marketing words like honest and clean. / 41 seconds: dotted ghost line, but there is no dotted ghost line on the screen. / Should highlight what is being talked about. When talking about the dotted ghost line should at least point to it.`

---

## Verified Starting State

- Inspected `~/projects/colonize-other-solar-systems/` video pipeline (`neon/scripts/assemble_trailer_neon.py`, `neon/scripts/generate_narration_neon.py`, `neon/handoff.md`, `AGENTS.md`).
- Verified installed host tools: `ffmpeg`, `ffprobe`, `python3`, `edge-tts`, `numpy`, `PIL` (Pillow), `adb`.
- Booted `Medium_Phone_API_36` (`emulator-5554`, `1080×2400`, 420 dpi) and captured its live home screen, confirming the active 7-day graphical Weather Widget is already placed at the top of the home screen showing:
  - Header: current condition icon, live temperature (`40.1°`), delta from yesterday (`-3.4 from yest`), **Current Stations** (thermometer), **Forecast Comparison** (chart), **Fullscreen** (`[ ]`), active source (`NWS`), and **Settings** (gear).
  - Daily columns (`Sat`–`Fri`): Yesterday's actual (red/magenta bar + highs/lows) beside prior-day forecast (thin yellow bar); Today's highlighted column with prior-day forecast bar, current forecast bar, actuals bar + bright red live dot + `+Δ fcst`; future color-coded bars (sun yellow, cloud grey, rain blue) + night rain `%` label (`13%`); `<` and `>` history/horizon arrows.
- Verified real touch zones in `app/src/main/res/layout/widget_weather.xml`:
  - Upper half of any day column → **Hourly Temperature** graph.
  - Lower half of any day column → **Precipitation / Cloud Cover** graph (with **Radar** pill, **Sim / Rain Loop** pill, and bottom **Radar strip**).
  - Top-right source label → switch active weather source (`NWS`, `Open-Meteo`, etc.).

---

## Architecture & Directory Layout

Create a reusable `video/` pipeline (modeled on `colonize-other-solar-systems/neon/`) designed to produce Video 1 in both **16:9 (`1920×1080` @ 30fps)** and **9:16 (`1080×1920` @ 30fps)** from the **exact same raw recordings and voiceover tracks**, and scale cleanly to future deep-dive videos (e.g., Reading Graphs, Comparing Sources, Linux Desktop):

```text
video/
  scripts/
    video_lib.py               # Shared FFmpeg/Pillow helpers: phone bezel framing, callout arrows,
                               # animated zoom-out, banners, watermarks, timestamped archiving
    capture_emulator.py        # Reproducible ADB capture helper (screenshots + adb screenrecord
                               # scripted taps/swipes on emulator-5554, zero destructive commands)
    render_widget_zoomout.py   # Procedural 30fps animated opening: tight widget shot -> smooth
                               # zoom-out -> timed callout arrows & labels (supports 16:9 & 9:16)
    generate_narration.py      # Multi-voice edge-tts VO generator (--only support) + bright,
                               # subtle numpy stereo ambient music bed (score_bed.wav)
    assemble_overview.py       # Declarative TIMELINE assembler for Video 1 (--aspect 16:9 | 9:16,
                               # --check, --no-banners)
  clips/                       # Raw un-watermarked emulator screenrecord MP4s & widget PNGs
    archive/                   # Automatically archived superseded clips
  audio/                       # Synthesized vo_*.mp3 + score_bed.wav
  out/                         # Timestamped rendered videos:
                               #   weather-widget-overview-16x9-YYYYMMDD-HHMMSS.mp4
                               #   weather-widget-overview-9x16-YYYYMMDD-HHMMSS.mp4
    archive/                   # Automatically archived older renders
```

### Design Rules Carried Over from `colonize-other-solar-systems`
- **No overwrites:** Every render is timestamped; older renders automatically move to `video/out/archive/`.
- **Watermarking at assembly time only:** Subtle `20%`-opaque slowly drifting `"© Daniel Cardenas"` on clips (never baked into raw recordings); closing credit card carries a single static `50%`-opaque `"© 2026 Daniel Cardenas · All rights reserved"`.
- **Narration voice casting:** Alternate scene-by-scene across crisp, friendly voices, preferring higher-pitched women's voices (`en-US-AvaMultilingualNeural` `+2%` `+6Hz`, `en-US-EmmaMultilingualNeural` `+2%` `+5Hz`) alternating with a warm male voice (`en-US-AndrewMultilingualNeural` `+2%` `+0Hz`).
- **Auto-paced timeline:** Each shot automatically expands to `max(shot.duration, vo_dur + 1.0s)` (`0.35s` lead-in + full VO + `0.65s` breath) so narration never clips or rushes.
- **Git hygiene:** Keep Python scripts and shot docs tracked in git; ignore heavy generated media (`video/clips/`, `video/audio/`, `video/out/`) in `.gitignore` unless explicitly requested otherwise.

---

## Video 1 Storyboard: "Meet Weather Analyzer Widget" (~115–130s)

### Visual Composition Strategy
- **Shot 01 (Opening — Widget Close-Up → Zoom-Out with Arrows):**
  - **16:9:** Begins cropped tightly on the crisp, high-res home-screen widget filling the 16:9 frame over a sleek dark-slate radial backdrop → smoothly zooms out so the widget centers with generous breathing room on left, right, and bottom → crisp animated leader lines, arrowheads, and callout badges fade in one-by-one synced to narration, pointing to the exact pixel coordinates on the widget!
  - **9:16:** Same widget zoom-out tailored vertically, placing callout badges cleanly above and below the widget.
- **Shots 02–07 (Live Emulator Walkthroughs):**
  - **16:9:** The `1080×2400` emulator recording sits cleanly inside a sleek rounded dark phone bezel positioned slightly left-of-center (or center-left), leaving the right side of the 16:9 canvas for clean, animated step titles, bulleted feature highlights, and directional pointer arrows highlighting exact tap targets (pulsing touch ring on the screen where the tap happens!).
  - **9:16:** Near full-bleed phone screen with compact top chapter header, pulsing touch rings, and bottom callout pill.

### Shot-by-Shot Timeline (~2 minutes total)

| Shot | Approx. Dur | Visual & Action (on `Medium_Phone_API_36`) | Voice | Core Narration & Callouts |
|------|-------------|--------------------------------------------|-------|---------------------------|
| **01a** | ~9s | **Hero Widget Zoom-Out (Part 1: Reading Daily Bars)** — Tight crop on widget → smooth zoom-out → animated arrows point to: (1) top-left current temp + `from yest` delta, (2) yesterday's red actual bar vs. thin yellow forecast bar, (3) today's live red dot & `+Δ fcst`. | Ava | *"Weather Analyzer Widget puts dense, honest weather right on your Android home screen. At a glance, you see the live temperature, how it compares to yesterday, and yesterday's actual highs and lows right beside what was predicted."* |
| **01b** | ~10s | **Hero Widget Zoom-Out (Part 2: Colors, Rain & Header)** — Continues zoomed-out widget view as arrows shift to: (4) yellow/grey/blue color-coded future bars & night rain `%`, (5) `<` `>` history arrows, (6) top header icons (Stations, Accuracy, Fullscreen, Source, Settings). | Emma | *"Color-coded bars show sun, clouds, and rain across the week—with night rain chances tucked cleanly underneath. And every icon along the top unlocks a deeper view in one tap."* |
| **02** | ~16s | **Tap for Hourly Graphs (Temp, Rain & Clouds)** — Live clip: tap upper half of Today (`Sun`) → Hourly Temperature curve opens. Highlight solid observed line, forecast curve, dotted future "ghost" projection, NOW dot + age, and `+Δ from forecast`. Tap lower half / graph selector → Hourly Rain & Cloud Cover! | Andrew | *"Tap the upper half of any day for an hourly temperature curve—tracking real observations against the forecast, plus a dotted ghost line adjusted for today's trend. Tap the lower half or graph button to switch to hourly rain and cloud cover."* |
| **03** | ~14s | **Browse History & Switch Sources Instantly** — Live clip: tap `<` arrow to step back into past days, tap Home icon to snap back to today, then tap `NWS` top-right to switch to `Open-Meteo` (and back) right on the home screen. | Ava | *"Use the side arrows to scroll back up to thirty days of history—or tap the source name in the corner to flip between the National Weather Service, Open-Meteo, and other providers right on your widget."* |
| **04** | ~16s | **Interactive Fullscreen & Explanation Cards** — Live clip: tap Fullscreen `[ ]` icon → opens Fullscreen viewer. Zoom/pan across days, then tap the NOW fetch dot / age / forecast delta to show the station & math breakdown popup cards! | Emma | *"Need a closer look? Open Fullscreen mode to pinch, zoom, and pan smoothly. Tap the live dot or forecast delta to inspect the exact nearby weather stations and math behind every number."* |
| **05** | ~14s | **Live Radar, Rain Loop & Local Stations** — Live clip: show the **Radar** / **Rain Loop** animated precipitation map from the rain graph, plus tap the **Thermometer** icon to view Current Observations from nearby stations. | Andrew | *"Check approaching storms with the built-in animated Radar and Rain Loop—or tap the thermometer icon to see live readings from surrounding weather stations."* |
| **06** | ~16s | **Forecast Comparison & 30-Day Accuracy** — Live clip: tap the **Accuracy** chart icon → opens Forecast Comparison showing the **All Sources** side-by-side table (tap a row to switch sources!) and 30-day **Temperature & Rain Accuracy** tables. | Ava | *"Wondering which weather source is actually right where you live? Open Forecast Comparison to see all sources side-by-side—and track real thirty-day temperature and rain accuracy against station actuals."* |
| **07** | ~11s | **Customize Sources & Settings (Free, No Ads)** — Live clip: tap the **Gear** icon → quick scroll through drag-to-reorder sources, built-in keyless NWS & Open-Meteo (with optional keys for more providers), location modes, and °F/°C units. | Emma | *"NWS and Open-Meteo work out of the box with no API keys, no accounts, and no ads. Reorder sources, add optional keys, or pin any location in Settings."* |
| **08** | ~7s | **Closing Title & Credits Card** — Clean dark-gradient card: **Weather Analyzer Widget**, *"Free · No Ads · Open Source · Available on Google Play"*, plus subtle note *"Also available for Linux Desktop"*, and static `50%` `© 2026 Daniel Cardenas · All rights reserved`. | Ava | *"Weather Analyzer Widget. Honest forecasts, right on your home screen."* |

---

## Execution Phases

1. **Phase 1 — Pipeline Scaffold & `.gitignore` Hygiene**
   - Add `video/clips/`, `video/audio/`, `video/out/` to `.gitignore` (keeping `video/scripts/` and docs version-controlled).
   - Build `video/scripts/video_lib.py` (bezel renderer, crisp Pillow callout/arrow overlays, pulsing tap-ring indicator, FFmpeg segment builders, lower-third banners, watermarks, timestamped output archiver).
2. **Phase 2 — Narration & Ambient Bed**
   - Write `video/scripts/generate_narration.py` with the full script above, alternating higher-pitched `Ava`/`Emma` and `Andrew` voices, plus a light, modern stereo ambient chord pad (`score_bed.wav`).
   - Run it and inspect exact per-shot audio durations (`ffprobe`).
3. **Phase 3 — Live Emulator Capture (`Medium_Phone_API_36`)**
   - Write `video/scripts/capture_emulator.py` using `adb -s emulator-5554` (`screencap`, `screenrecord`, `input tap` / `input swipe`) — strictly read/interact only, never uninstalling or clearing app data.
   - Capture the clean high-res widget still (`widget_home.png`) + live clips for Shots 02–07; visually inspect key frames from every captured clip to confirm crisp data, zero accidental touches, and clean timing.
4. **Phase 4 — Procedural Hero Zoom-Out Opening (`render_widget_zoomout.py`)**
   - Render `clip_01_zoomout_16x9.mp4` (30fps, 1080p) starting tight on the live widget, smoothly zooming out with eased camera motion, and animating crisp arrows + text labels locked to the verified pixel coordinates of the widget elements.
5. **Phase 5 — Assemble & Verify 16:9 Master**
   - Write `video/scripts/assemble_overview.py` supporting `--aspect 16:9` (and `--aspect 9:16`).
   - Render `video/out/weather-widget-overview-16x9-YYYYMMDD-HHMMSS.mp4`.
   - Extract verification frames across every shot (opening tight crop, mid zoom-out, all callout arrows, every phone walkthrough shot, closing card) and inspect them visually + check audio sync and loudness via `ffprobe`/`ffmpeg`.
6. **Phase 6 — Render & Verify 9:16 Vertical Version**
   - Once the 16:9 cut looks great, run `render_widget_zoomout.py --aspect 9:16` and `assemble_overview.py --aspect 9:16` reusing the same clips and narration to produce `video/out/weather-widget-overview-9x16-YYYYMMDD-HHMMSS.mp4`, and visually inspect verification frames.

---

## Verification Plan

- **New Unit / Pipeline Smoke Tests:**
  - `video/scripts/assemble_overview.py --check` validates all clips, stills, VO files, and score bed exist and prints per-shot duration sync table.
  - Automated `ffprobe` assertion verifying output resolution (`1920×1080` for 16:9, `1080×1920` for 9:16), framerate (`30 fps`), `yuv420p` H.264 compatibility, AAC stereo 48 kHz audio, and non-silent audio track.
- **Visual Frame Inspection:**
  - Extract contact-sheet / keyframe PNGs from each shot in the final rendered MP4(s) and inspect them via `read_file` to verify arrow targets align pixel-accurately with the widget, zero text clipping/overlap, clean phone bezel framing, and proper watermark opacity.
- **New Integration Tests / Existing Tests Updated:**
  - Not applicable (no Android/shared/desktop production code changes; standalone media pipeline in `video/` + `.gitignore`).
