#!/usr/bin/env python3
"""Render exact 30fps CFR word-synchronized phone walkthrough clips with animated tap indicators.

Reads:
  - video/audio/word_timings.json (exact edge-tts WordBoundary timestamps)
  - video/clips/scenes/*.png and *.mp4 (captured by capture_scenes.py)

Writes native 1080x2400 @ 30fps CFR clips with zero VFR drift:
  - video/clips/synced_02_hourly.mp4
  - video/clips/synced_03_history_sources.mp4
  - video/clips/synced_04_fullscreen.mp4
  - video/clips/synced_05_stations_radar.mp4
  - video/clips/synced_06_accuracy.mp4
  - video/clips/synced_07_settings.mp4

Every time the narrator says "Tap <button>", an animated fingertip press + double ripple
appears right on that exact button and the screen transitions immediately on tap impact!

Usage:
  python3 video/scripts/render_synced_shots.py
  python3 video/scripts/render_synced_shots.py --only synced_02_hourly.mp4
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from pathlib import Path
import subprocess

from PIL import Image

from capture_emulator import (
    TAP_API_SOURCE,
    TAP_DAILY_ACCURACY,
    TAP_DAILY_FULLSCREEN,
    TAP_DAILY_STATIONS,
    TAP_FS_DELTA,
    TAP_FS_NOW_DOT,
    TAP_FS_TODAY,
    TAP_HOURLY_GRAPH,
    TAP_NAV_LEFT,
    TAP_PRECIP_RADAR,
    TAP_SETTINGS,
    TAP_TODAY_TOP,
)
from video_lib import (
    ACCENT_AMBER,
    ACCENT_CORAL,
    ACCENT_CYAN,
    ACCENT_GOLD,
    ACCENT_MINT,
    ACCENT_VIOLET,
    AUDIO_DIR,
    CLIPS_DIR,
    FPS,
    draw_tap_animation,
    find_phrase_time,
    load_word_timings,
    probe_duration,
)

SCENES_DIR = CLIPS_DIR / "scenes"
PHONE_W = 1080
PHONE_H = 2400
# Render phone stream at 720x1600 (exact 9:20 ratio — >1.5x larger than final 16:9 & 9:16 bezel boxes!)
# for crisp LANCZOS quality and 2.2x faster frame compositing.
RENDER_W = 720
RENDER_H = 1600
SX = RENDER_W / PHONE_W
SY = RENDER_H / PHONE_H


@dataclass(frozen=True)
class TapEvent:
    t: float
    xy: tuple[int, int]  # in 1080x2400 screen coordinates
    accent: tuple[int, int, int] = ACCENT_CYAN
    label: str = ""


@dataclass(frozen=True)
class ScreenSegment:
    start_s: float
    kind: str  # "png" | "mp4"
    filename: str
    transition_s: float = 0.16  # snappy crossfade right on tap impact


def load_png(name: str) -> Image.Image:
    p = SCENES_DIR / name
    if not p.exists():
        raise FileNotFoundError(f"Missing scene PNG: {p}")
    return Image.open(p).convert("RGBA").resize((RENDER_W, RENDER_H), Image.Resampling.LANCZOS)


def decode_mp4_frames(name: str) -> list[Image.Image]:
    """Decode a short motion MP4 into exact 30fps RGB PIL Images at RENDER_W x RENDER_H."""
    p = SCENES_DIR / name
    if not p.exists():
        raise FileNotFoundError(f"Missing scene MP4: {p}")
    cmd = [
        "ffmpeg", "-v", "error",
        "-i", str(p),
        "-vf", f"fps={FPS},scale={RENDER_W}:{RENDER_H}:flags=lanczos",
        "-f", "rawvideo", "-pix_fmt", "rgb24",
        "-",
    ]
    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True)
    raw = proc.stdout
    frame_bytes = RENDER_W * RENDER_H * 3
    count = len(raw) // frame_bytes
    frames: list[Image.Image] = []
    for i in range(count):
        chunk = raw[i * frame_bytes : (i + 1) * frame_bytes]
        frames.append(Image.frombytes("RGB", (RENDER_W, RENDER_H), chunk).convert("RGBA"))
    if not frames:
        raise RuntimeError(f"Decoded 0 frames from {p}")
    return frames


def render_synced_clip(
    out_name: str,
    total_dur: float,
    segments: list[ScreenSegment],
    taps: list[TapEvent],
) -> None:
    out_path = CLIPS_DIR / out_name
    out_path.parent.mkdir(parents=True, exist_ok=True)

    # Pre-load assets for this shot
    loaded: list[tuple[ScreenSegment, Image.Image | list[Image.Image]]] = []
    for seg in sorted(segments, key=lambda s: s.start_s):
        if seg.kind == "png":
            loaded.append((seg, load_png(seg.filename)))
        else:
            loaded.append((seg, decode_mp4_frames(seg.filename)))

    def sample_segment(idx: int, t: float) -> Image.Image:
        seg, data = loaded[idx]
        if seg.kind == "png":
            return data  # type: ignore[return-value]
        frames: list[Image.Image] = data  # type: ignore[assignment]
        rel_f = max(0, int(round((t - seg.start_s) * FPS)))
        return frames[min(rel_f, len(frames) - 1)]

    total_frames = int(round(total_dur * FPS))
    cmd = [
        "ffmpeg", "-y",
        "-f", "rawvideo",
        "-vcodec", "rawvideo",
        "-pix_fmt", "rgb24",
        "-s", f"{RENDER_W}x{RENDER_H}",
        "-r", str(FPS),
        "-i", "-",
        "-c:v", "libx264",
        "-pix_fmt", "yuv420p",
        "-crf", "17",
        "-preset", "medium",
        str(out_path),
    ]
    proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    assert proc.stdin is not None

    try:
        for fi in range(total_frames):
            t = fi / FPS
            # Find active segment
            cur_idx = 0
            for si in range(len(loaded)):
                if t >= loaded[si][0].start_s:
                    cur_idx = si
                else:
                    break
            cur_seg = loaded[cur_idx][0]
            base = sample_segment(cur_idx, t)

            # Snappy crossfade from previous screen right at tap impact
            dt_since = t - cur_seg.start_s
            if cur_idx > 0 and cur_seg.transition_s > 0 and dt_since < cur_seg.transition_s:
                prev_img = sample_segment(cur_idx - 1, t)
                alpha = max(0.0, min(1.0, dt_since / cur_seg.transition_s))
                frame = Image.blend(prev_img, base, alpha)
            else:
                frame = base

            # Overlay any active tap animations
            for tap_ev in taps:
                t_rel = t - tap_ev.t
                if -0.34 <= t_rel <= 0.76:
                    sx_pt = (tap_ev.xy[0] * SX, tap_ev.xy[1] * SY)
                    frame = draw_tap_animation(frame, sx_pt, t_rel, accent=tap_ev.accent, label=tap_ev.label)

            proc.stdin.write(frame.convert("RGB").tobytes())
        proc.stdin.close()
    except BrokenPipeError:
        pass

    _, stderr = proc.communicate()
    if proc.returncode != 0:
        raise RuntimeError(f"ffmpeg failed encoding {out_path}:\n{stderr.decode('utf-8', 'replace')[-1500:]}")
    print(f"  Rendered {out_name:30s} | {total_dur:5.2f}s | {len(loaded)} states | {len(taps)} animated taps")


def shot_duration(vo_name: str, min_dur: float) -> float:
    vo_dur = probe_duration(AUDIO_DIR / vo_name) or min_dur
    return max(min_dur, vo_dur + 1.05)


def build_all(only: set[str] | None = None) -> None:
    wt = load_word_timings()
    if not wt:
        raise RuntimeError("Missing video/audio/word_timings.json — run generate_narration.py first.")

    # ── Shot 02: Hourly Temp -> Cloud Cover -> Precipitation ──
    if not only or "synced_02_hourly.mp4" in only:
        vo = "vo_02_hourly.mp3"
        dur = shot_duration(vo, 17.0)
        t_tap_top = find_phrase_time(wt, vo, "Tap the upper half", fallback=0.45) + 0.30
        t_tap_cloud = find_phrase_time(wt, vo, "Tap the graph button", fallback=11.6) + 0.25
        t_tap_precip = find_phrase_time(wt, vo, "tap again for precipitation", fallback=15.5) + 0.20
        print(f"[Shot 02] taps: Today@{t_tap_top:.2f}s, Cloud@{t_tap_cloud:.2f}s, Precip@{t_tap_precip:.2f}s (dur={dur:.2f}s)")
        render_synced_clip(
            "synced_02_hourly.mp4",
            dur,
            segments=[
                ScreenSegment(0.0, "png", "s_daily_today_nws.png", transition_s=0.0),
                ScreenSegment(t_tap_top + 0.14, "png", "s_hourly_temp.png"),
                ScreenSegment(t_tap_cloud + 0.14, "png", "s_hourly_cloud.png"),
                ScreenSegment(t_tap_precip + 0.14, "png", "s_hourly_precip.png"),
            ],
            taps=[
                TapEvent(t_tap_top, TAP_TODAY_TOP, ACCENT_CORAL, "Tap Today"),
                TapEvent(t_tap_cloud, TAP_HOURLY_GRAPH, ACCENT_CYAN, "Cloud Cover"),
                TapEvent(t_tap_precip, TAP_HOURLY_GRAPH, ACCENT_CYAN, "Precipitation"),
            ],
        )

    # ── Shot 03: History Arrows -> Home -> Source Switching (NWS -> WAPI -> Meteo) ──
    if not only or "synced_03_history_sources.mp4" in only:
        vo = "vo_03_history_sources.mp3"
        dur = shot_duration(vo, 15.5)
        t_arrows = find_phrase_time(wt, vo, "Tap the side arrows", fallback=0.45) + 0.28
        t_arrows2 = t_arrows + 1.55
        t_home = find_phrase_time(wt, vo, "tap Home", fallback=4.10) + 0.20
        t_tap_meteo = find_phrase_time(wt, vo, "Tap the source name", fallback=7.85) + 0.30
        t_tap_silur = find_phrase_time(wt, vo, "Silurian", fallback=13.0) - 0.18
        print(f"[Shot 03] taps: <@{t_arrows:.2f}s & {t_arrows2:.2f}s, Home@{t_home:.2f}s, Meteo@{t_tap_meteo:.2f}s, Silur@{t_tap_silur:.2f}s (dur={dur:.2f}s)")
        render_synced_clip(
            "synced_03_history_sources.mp4",
            dur,
            segments=[
                ScreenSegment(0.0, "png", "s_daily_today_nws.png", transition_s=0.0),
                ScreenSegment(t_arrows + 0.14, "png", "s_daily_past1.png"),
                ScreenSegment(t_arrows2 + 0.14, "png", "s_daily_past2.png"),
                ScreenSegment(t_home + 0.14, "png", "s_daily_today_nws.png"),
                ScreenSegment(t_tap_meteo + 0.14, "png", "s_daily_wapi.png"),
                ScreenSegment(t_tap_silur + 0.14, "png", "s_daily_meteo.png"),
            ],
            taps=[
                TapEvent(t_arrows, TAP_NAV_LEFT, ACCENT_GOLD, "Past Days"),
                TapEvent(t_arrows2, TAP_NAV_LEFT, ACCENT_GOLD, ""),
                TapEvent(t_home, (472, 121), ACCENT_GOLD, "Tap Home"),
                TapEvent(t_tap_meteo, TAP_API_SOURCE, ACCENT_GOLD, "Open-Meteo"),
                TapEvent(t_tap_silur, TAP_API_SOURCE, ACCENT_GOLD, "Silurian"),
            ],
        )

    # ── Shot 04: Fullscreen Daily -> Tap Today -> Pan -> Tap Live Dot -> Tap Delta Card ──
    if not only or "synced_04_fullscreen.mp4" in only:
        vo = "vo_04_fullscreen.mp3"
        dur = shot_duration(vo, 14.5)
        t_fs = find_phrase_time(wt, vo, "Tap the fullscreen icon", fallback=0.45) + 0.28
        t_today = find_phrase_time(wt, vo, "tap Today", fallback=3.70) + 0.22
        t_pan = find_phrase_time(wt, vo, "smooth panning", fallback=5.90) - 0.35
        t_dot = find_phrase_time(wt, vo, "Tap the live temperature dot", fallback=7.16) + 0.25
        t_delta = find_phrase_time(wt, vo, "or the forecast delta", fallback=8.82) + 0.28
        # Detect if dot card actually opened a distinct popup; if not, tap delta right at t_delta!
        has_dot_card = (SCENES_DIR / "s_fs_dot_card.png").exists()
        print(f"[Shot 04] taps: FS@{t_fs:.2f}s, Today@{t_today:.2f}s, Pan@{t_pan:.2f}s, Dot@{t_dot:.2f}s, Delta@{t_delta:.2f}s (dur={dur:.2f}s)")
        segs = [
            ScreenSegment(0.0, "png", "s_daily_today_nws.png", transition_s=0.0),
            ScreenSegment(t_fs + 0.14, "png", "s_fs_daily.png"),
            ScreenSegment(t_today + 0.14, "png", "s_fs_hourly.png"),
            ScreenSegment(max(t_today + 0.7, t_pan), "mp4", "m_fs_pan.mp4", transition_s=0.10),
            ScreenSegment(t_dot - 0.35, "png", "s_fs_hourly.png", transition_s=0.15),
        ]
        if has_dot_card:
            segs.append(ScreenSegment(t_dot + 0.14, "png", "s_fs_dot_card.png"))
        segs.append(ScreenSegment(t_delta + 0.14, "png", "s_fs_delta_card.png"))
        render_synced_clip(
            "synced_04_fullscreen.mp4",
            dur,
            segments=segs,
            taps=[
                TapEvent(t_fs, TAP_DAILY_FULLSCREEN, ACCENT_CYAN, "Fullscreen"),
                TapEvent(t_today, TAP_FS_TODAY, ACCENT_CYAN, "Tap Today"),
                TapEvent(t_dot, TAP_FS_NOW_DOT, ACCENT_CYAN, "Live Dot"),
                TapEvent(t_delta, TAP_FS_DELTA, ACCENT_CYAN, "Forecast Delta"),
            ],
        )

    # ── Shot 05: Thermometer -> Stations Scroll -> Precip Graph -> Tap Radar -> Live Radar Loop ──
    if not only or "synced_05_stations_radar.mp4" in only:
        vo = "vo_05_stations_radar.mp3"
        dur = shot_duration(vo, 12.2)
        t_therm = find_phrase_time(wt, vo, "Tap the thermometer icon", fallback=0.45) + 0.28
        t_precip = find_phrase_time(wt, vo, "from the precipitation graph", fallback=4.92) - 0.10
        t_radar = find_phrase_time(wt, vo, "tap Radar", fallback=6.66) + 0.20
        print(f"[Shot 05] taps: Stations@{t_therm:.2f}s, Precip@{t_precip:.2f}s, Radar@{t_radar:.2f}s (dur={dur:.2f}s)")
        render_synced_clip(
            "synced_05_stations_radar.mp4",
            dur,
            segments=[
                ScreenSegment(0.0, "png", "s_daily_today_nws.png", transition_s=0.0),
                ScreenSegment(t_therm + 0.14, "mp4", "m_stations_scroll.mp4"),
                ScreenSegment(t_precip, "png", "s_hourly_precip.png", transition_s=0.22),
                ScreenSegment(t_radar + 0.14, "mp4", "m_radar_loop.mp4"),
            ],
            taps=[
                TapEvent(t_therm, TAP_DAILY_STATIONS, ACCENT_MINT, "Stations"),
                TapEvent(t_radar, TAP_PRECIP_RADAR, ACCENT_MINT, "Tap Radar"),
            ],
        )

    # ── Shot 06: Accuracy Chart -> All Sources Table -> Scroll to 30-Day Accuracy ──
    if not only or "synced_06_accuracy.mp4" in only:
        vo = "vo_06_accuracy.mp3"
        dur = shot_duration(vo, 15.0)
        t_chart = find_phrase_time(wt, vo, "Tap the chart icon", fallback=4.18) + 0.25
        t_scroll = find_phrase_time(wt, vo, "scroll down", fallback=8.93) - 0.20
        print(f"[Shot 06] taps: Accuracy@{t_chart:.2f}s, Scroll@{t_scroll:.2f}s (dur={dur:.2f}s)")
        render_synced_clip(
            "synced_06_accuracy.mp4",
            dur,
            segments=[
                ScreenSegment(0.0, "png", "s_daily_today_nws.png", transition_s=0.0),
                ScreenSegment(t_chart + 0.14, "png", "s_accuracy_top.png"),
                ScreenSegment(t_scroll, "mp4", "m_accuracy_scroll.mp4", transition_s=0.08),
            ],
            taps=[
                TapEvent(t_chart, TAP_DAILY_ACCURACY, ACCENT_AMBER, "Accuracy"),
            ],
        )

    # ── Shot 07: Gear Icon -> Settings -> Scroll Sources & Notifications ──
    if not only or "synced_07_settings.mp4" in only:
        vo = "vo_07_settings.mp3"
        dur = shot_duration(vo, 14.5)
        t_gear = find_phrase_time(wt, vo, "Tap the gear icon", fallback=7.14) + 0.25
        t_scroll = find_phrase_time(wt, vo, "drag to reorder", fallback=9.06) - 0.25
        print(f"[Shot 07] taps: Gear@{t_gear:.2f}s, Scroll@{t_scroll:.2f}s (dur={dur:.2f}s)")
        render_synced_clip(
            "synced_07_settings.mp4",
            dur,
            segments=[
                ScreenSegment(0.0, "png", "s_daily_today_nws.png", transition_s=0.0),
                ScreenSegment(t_gear + 0.14, "png", "s_settings_top.png"),
                ScreenSegment(t_scroll, "mp4", "m_settings_scroll.mp4", transition_s=0.08),
            ],
            taps=[
                TapEvent(t_gear, TAP_SETTINGS, ACCENT_VIOLET, "Settings"),
            ],
        )


def main() -> int:
    parser = argparse.ArgumentParser(description="Render word-synced 30fps CFR phone clips with tap animations.")
    parser.add_argument("--only", nargs="*", help="Only render specific synced_XX_*.mp4 filenames")
    args = parser.parse_args()
    build_all(set(args.only) if args.only else None)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
