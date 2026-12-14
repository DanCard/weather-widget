# Weather Analyzer Widget — Explainer Video Pipeline

Reusable Python + FFmpeg + Pillow + `edge-tts` video production subproject inside `video/`, inspired by `~/projects/colonize-other-solar-systems/neon/`.

## Layout

```text
video/
  scripts/
    video_lib.py               # Shared framing, callouts, arrows, watermarks, archive helpers
    generate_narration.py      # Multi-voice edge-tts VO + subtle stereo ambient bed
    capture_emulator.py        # Reproducible ADB screenrecord + screenshot captures
    render_widget_zoomout.py   # Procedural 30fps widget close-up -> zoom-out with arrows
    assemble_overview.py       # Timeline assembler (--aspect 16:9 | 9:16)
  clips/                       # Raw un-watermarked captures (gitignored)
  audio/                       # Synthesized VO MP3s + score_bed.wav (gitignored)
  out/                         # Timestamped final renders + archive/ (gitignored)
```

## Quick Workflow

```bash
# 1. Synthesize multi-voice narration & subtle ambient score
python3 video/scripts/generate_narration.py

# 2. Capture live widget still + walkthrough clips from Medium_Phone_API_36
python3 video/scripts/capture_emulator.py

# 3. Render procedural opening (widget zoom-out + callout arrows)
python3 video/scripts/render_widget_zoomout.py --aspect 16:9
python3 video/scripts/render_widget_zoomout.py --aspect 9:16

# 4. Assemble final 16:9 and 9:16 videos (older renders auto-archive to video/out/archive/)
python3 video/scripts/assemble_overview.py --aspect 16:9
python3 video/scripts/assemble_overview.py --aspect 9:16
```
