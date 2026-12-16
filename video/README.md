# Weather Analyzer Widget — Explainer Video Pipeline

## Overview

This directory is a self-contained Python + FFmpeg + Pillow + `edge-tts` subproject for generating narrated "how to use the widget" videos for **Weather Analyzer Widget**. It produces both **16:9 landscape (`1920×1080`)** and **9:16 vertical (`1080×1920`)** outputs at locked `30 fps` CFR from the same narration audio and Android emulator captures.

- **Current scope:** Android flagship overview (~2 minutes) captured from the `Medium_Phone_API_36` emulator (`1080×2400`). The shared helpers in `video_lib.py` are structured so follow-up topic videos (graph deep dives, accuracy comparison, Linux desktop companion) can reuse the same framing, tap/pointer overlays, narration timing, and archiving pipeline.
- **How synchronization works:** Instead of recording long variable-framerate `adb screenrecord` clips that drift out of sync with voiceover, `generate_narration.py` saves millisecond-accurate `edge-tts` `WordBoundary` timestamps (`video/audio/word_timings.json`). Both `render_widget_zoomout.py` and `render_synced_shots.py` read those timestamps so callout arrows, animated tap ripples, pointing highlights, and screen transitions land on the exact spoken words.
- **Git tracking:** Scripts and this documentation are tracked in git alongside the app; generated media (`video/clips/`, `video/audio/`, `video/out/`) is excluded in the root `.gitignore`.
- **Background plan:** See [plans/261213-how-to-use-widget-video.md](../plans/261213-how-to-use-widget-video.md).

## Published Videos

- **16:9 Landscape (Play Store, Desktop, Tablets):** https://youtu.be/JQdu9zcy-W8
- **9:16 Vertical (Portrait Phones):** https://youtube.com/shorts/lGNKJwYAStA

Both URLs are shared across Android and Desktop via `com.weatherwidget.shared.util.HelpVideoLinks` (`:shared`) and linked from Settings, Android first-time widget setup (`ConfigActivity`), the root `README.md`, and `fastlane/metadata/android/en-US/video.txt`.

## Layout

```text
video/
  README.md                        # Pipeline overview and commands (this file)
  scripts/
    video_lib.py                   # Shared backdrops, Pixel phone bezel, callout arrows,
                                   # animated tap ripples, phone pointers, watermarks, archiving
    generate_narration.py          # Multi-voice edge-tts narration + WordBoundary JSON + optional score bed
    capture_emulator.py            # Shared ADB helpers, verified tap coordinates, and raw full-clip recorder
    capture_scenes.py              # Non-destructive ADB capture of atomic PNG states & short motion MP4s
    render_widget_zoomout.py       # Procedural 30fps opening: tight widget -> zoom-out with synced arrows
    render_synced_shots.py         # 30fps CFR phone compositor driven by word_timings.json (taps + pointers)
    assemble_overview.py           # Timeline assembler (--aspect 16:9 | 9:16) with automated 30fps sync gate
  clips/                           # Generated captures & synced clips (gitignored)
    scenes/                        # Atomic PNG screen states & short motion loops from capture_scenes.py
    archive/                       # Archived superseded clips
  audio/                           # Generated vo_*.mp3, word_timings.json, optional score_bed.wav (gitignored)
  out/                             # Timestamped final renders (gitignored)
    archive/                       # Older renders moved automatically before each new build
```

## Prerequisites

- **Host tools:** `ffmpeg`, `ffprobe`, `python3`, and ADB (`~/.Android/Sdk/platform-tools/adb`).
- **Python packages:** `edge-tts`, `Pillow`, `numpy`.
- **Fonts:** Noto Sans TTFs in `/usr/share/fonts/truetype/noto/` (falls back to DejaVu Sans).
- **Android emulator:** Boot `Medium_Phone_API_36` (which already has the Weather Widget placed on home-screen page 2):
  ```bash
  ./scripts/emulator-tests.sh -b -e Medium_Phone_API_36
  ```
  Capture scripts are strictly non-destructive (`screencap`, `screenrecord`, `uiautomator dump`, and `input` events only—never uninstalling or clearing app data).

## Full Rebuild Workflow

```bash
# 1. Synthesize multi-voice narration MP3s and word_timings.json
python3 video/scripts/generate_narration.py

# 2. Capture atomic PNG screen states, widget crop, and motion loops from emulator-5554
python3 video/scripts/capture_scenes.py

# 3. Render procedural widget zoom-out opening for both aspect ratios
python3 video/scripts/render_widget_zoomout.py --aspect both

# 4. Render 30fps CFR word-synced phone clips (animated taps + feature pointers)
python3 video/scripts/render_synced_shots.py

# 5. Check timeline assets and assemble 16:9 and 9:16 outputs
python3 video/scripts/assemble_overview.py --check --aspect 16:9
python3 video/scripts/assemble_overview.py --aspect 16:9
python3 video/scripts/assemble_overview.py --aspect 9:16
```

## Fast Iteration

- **Edit one narration line:** Update `LINES` in `generate_narration.py`, then regenerate only that cue (automatically updates `word_timings.json`):
  ```bash
  python3 video/scripts/generate_narration.py --only vo_02_hourly.mp3
  ```
- **Re-render one synced phone shot:**
  ```bash
  python3 video/scripts/render_synced_shots.py --only synced_02_hourly.mp4
  ```
- **Re-assemble one aspect ratio:**
  ```bash
  python3 video/scripts/assemble_overview.py --aspect 16:9
  ```

## Conventions & Verification

- **Audio:** Narration-only by default (alternating `en-US-AvaMultilingualNeural`, `en-US-EmmaMultilingualNeural`, and `en-US-AndrewMultilingualNeural`). Pass `--with-music` to `assemble_overview.py` to mix the optional ambient bed (`score_bed.wav`) at low volume (`0.06`).
- **Versioning & watermarks:** Outputs are timestamped (`weather-widget-overview-<aspect>-YYYYMMDD-HHMMSS.mp4`) and previous renders automatically move to `video/out/archive/`. Source clips carry no watermark; `assemble_overview.py` burns a `20%`-opaque drifting `© Daniel Cardenas` watermark onto clips and a single static `50%`-opaque copyright line onto the closing card.
- **Automated A/V sync gate:** Every segment is encoded at locked `30 fps` (`-framerate 30`, `-r 30`, `-video_track_timescale 15360`) without speed-stretching `synced_*` clips. After concatenation, `assemble_overview.py` verifies with `ffprobe` that `|avg_fps - 30.0| <= 0.15` and `|video_dur - audio_dur| <= 0.30s` and aborts on any mismatch.
