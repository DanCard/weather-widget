#!/usr/bin/env python3
"""Render exact 30fps CFR word-synchronized phone walkthrough clips with animated taps & callout pointers.

Reads:
  - video/audio/word_timings.json (exact edge-tts WordBoundary timestamps)
  - video/clips/scenes/*.png and *.mp4 (captured by capture_scenes.py)

Writes 720x1600 @ 30fps CFR clips with zero VFR drift:
  - video/clips/synced_02_hourly.mp4
  - video/clips/synced_03_history_sources.mp4
  - video/clips/synced_04_fullscreen.mp4
  - video/clips/synced_05_stations_radar.mp4
  - video/clips/synced_06_accuracy.mp4
  - video/clips/synced_07_settings.mp4

Every time the narrator says "Tap <button>", an animated fingertip press + double ripple
appears on that exact button and the screen transitions right on impact. Whenever the
narrator names a specific curve, label, card, or table, a pointing arrow or highlight box
calls it out on screen in sync with the words.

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
    draw_phone_pointer,
    draw_tap_animation,
    fade_envelope,
    find_phrase_time,
    load_word_timings,
    probe_duration,
)

SCENES_DIR = CLIPS_DIR / "scenes"
PHONE_W = 1080
PHONE_H = 2400
RENDER_W = 720
RENDER_H = 1600
SX = RENDER_W / PHONE_W
SY = RENDER_H / PHONE_H


@dataclass(frozen=True)
class TapEvent:
    t: float
    xy: tuple[int, int]  # 1080x2400 coordinates
    accent: tuple[int, int, int] = ACCENT_CYAN
    label: str = ""


@dataclass(frozen=True)
class HighlightEvent:
    start_s: float
    end_s: float
    target_xy: tuple[int, int] | None  # 1080x2400 coordinates (None = box + pill only)
    label_xy: tuple[int, int]          # 1080x2400 pill center
    text: str
    accent: tuple[int, int, int] = ACCENT_CYAN
    box_rect: tuple[int, int, int, int] | None = None  # optional 1080x2400 highlight box


@dataclass(frozen=True)
class ScreenSegment:
    start_s: float
    kind: str  # "png" | "mp4"
    filename: str
    transition_s: float = 0.16


def load_png(name: str) -> Image.Image:
    p = SCENES_DIR / name
    if not p.exists():
        raise FileNotFoundError(f"Missing scene PNG: {p}")
    return Image.open(p).convert("RGBA").resize((RENDER_W, RENDER_H), Image.Resampling.LANCZOS)


def decode_mp4_frames(name: str) -> list[Image.Image]:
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
    highlights: list[HighlightEvent] | None = None,
) -> None:
    out_path = CLIPS_DIR / out_name
    out_path.parent.mkdir(parents=True, exist_ok=True)
    highlights = highlights or []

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
        "-r", str(FPS),
        "-video_track_timescale", "15360",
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
            cur_idx = 0
            for si in range(len(loaded)):
                if t >= loaded[si][0].start_s:
                    cur_idx = si
                else:
                    break
            cur_seg = loaded[cur_idx][0]
            base = sample_segment(cur_idx, t)

            dt_since = t - cur_seg.start_s
            if cur_idx > 0 and cur_seg.transition_s > 0 and dt_since < cur_seg.transition_s:
                prev_img = sample_segment(cur_idx - 1, t)
                alpha = max(0.0, min(1.0, dt_since / cur_seg.transition_s))
                frame = Image.blend(prev_img, base, alpha)
            else:
                frame = base

            # Active feature-pointing highlights
            for hl in highlights:
                ha = fade_envelope(t, hl.start_s, hl.end_s, fade_in=0.22, fade_out=0.22)
                if ha > 0.0:
                    tgt = (hl.target_xy[0] * SX, hl.target_xy[1] * SY) if hl.target_xy else None
                    lbl = (hl.label_xy[0] * SX, hl.label_xy[1] * SY)
                    box = (
                        (hl.box_rect[0] * SX, hl.box_rect[1] * SY, hl.box_rect[2] * SX, hl.box_rect[3] * SY)
                        if hl.box_rect else None
                    )
                    frame = draw_phone_pointer(frame, tgt, lbl, hl.text, accent=hl.accent, alpha=ha, box_rect=box)

            # Active animated tap presses & ripples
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
    print(f"  Rendered {out_name:30s} | {total_dur:5.2f}s | {len(loaded)} states | {len(taps)} taps | {len(highlights)} pointers")


def shot_duration(vo_name: str, min_dur: float) -> float:
    vo_dur = probe_duration(AUDIO_DIR / vo_name) or min_dur
    return max(min_dur, vo_dur + 1.05)


def build_all(only: set[str] | None = None) -> None:
    wt = load_word_timings()
    if not wt:
        raise RuntimeError("Missing video/audio/word_timings.json — run generate_narration.py first.")

    # ── Shot 02: Hourly Temp (point to Pink Observed, White Forecast, Dotted Ghost!) -> Cloud -> Precip ──
    if not only or "synced_02_hourly.mp4" in only:
        vo = "vo_02_hourly.mp3"
        dur = shot_duration(vo, 17.0)
        t_tap_top = find_phrase_time(wt, vo, "Tap the upper half", fallback=0.45) + 0.30
        t_obs = find_phrase_time(wt, vo, "measured observations", fallback=4.3)
        t_fcst = find_phrase_time(wt, vo, "white dashed forecast", fallback=6.5)
        t_ghost = find_phrase_time(wt, vo, "dotted ghost line", fallback=8.2)
        t_tap_cloud = find_phrase_time(wt, vo, "Tap the graph button", fallback=12.4) + 0.25
        t_tap_precip = find_phrase_time(wt, vo, "tap again for precipitation", fallback=15.6) + 0.20
        print(f"[Shot 02] Today@{t_tap_top:.2f}s | obs@{t_obs:.2f}s fcst@{t_fcst:.2f}s ghost@{t_ghost:.2f}s | "
              f"Cloud@{t_tap_cloud:.2f}s Precip@{t_tap_precip:.2f}s (dur={dur:.2f}s)")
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
            highlights=[
                HighlightEvent(
                    start_s=t_obs - 0.15, end_s=t_fcst - 0.15,
                    target_xy=(280, 775), label_xy=(500, 1170),
                    text="Observed temperature (pink)", accent=ACCENT_CORAL,
                ),
                HighlightEvent(
                    start_s=t_fcst - 0.15, end_s=t_ghost - 0.15,
                    target_xy=(625, 480), label_xy=(540, 1170),
                    text="Forecast curve (white dashed)", accent=ACCENT_GOLD,
                ),
                HighlightEvent(
                    start_s=t_ghost - 0.15, end_s=t_tap_cloud - 0.25,
                    target_xy=(815, 290), label_xy=(540, 1170),
                    text="Dotted ghost line (+1.0° offset)", accent=ACCENT_CYAN,
                ),
                HighlightEvent(
                    start_s=t_tap_cloud + 0.65, end_s=t_tap_precip - 0.25,
                    target_xy=(420, 710), label_xy=(540, 1170),
                    text="Hourly cloud cover (%)", accent=ACCENT_CYAN,
                ),
                HighlightEvent(
                    start_s=t_tap_precip + 0.65, end_s=dur - 0.20,
                    target_xy=(890, 445), label_xy=(540, 1170),
                    text="Precipitation + Radar & Sim loop", accent=ACCENT_CYAN,
                ),
            ],
        )

    # ── Shot 03: History Arrows -> Home -> Source Switching (NWS -> Meteo -> Silur) ──
    if not only or "synced_03_history_sources.mp4" in only:
        vo = "vo_03_history_sources.mp3"
        dur = shot_duration(vo, 14.5)
        t_arrows = find_phrase_time(wt, vo, "Tap the side arrows", fallback=0.45) + 0.28
        t_arrows2 = t_arrows + 1.50
        t_home = find_phrase_time(wt, vo, "tap Home", fallback=4.10) + 0.20
        t_tap_meteo = find_phrase_time(wt, vo, "Open-Meteo", fallback=11.0) - 0.25
        t_tap_silur = find_phrase_time(wt, vo, "Silurian", fallback=12.4) - 0.20
        t_src_intro = find_phrase_time(wt, vo, "Tap the source name", fallback=6.5)
        print(f"[Shot 03] <@{t_arrows:.2f}s & {t_arrows2:.2f}s, Home@{t_home:.2f}s, "
              f"srcHint@{t_src_intro:.2f}s, Meteo@{t_tap_meteo:.2f}s, Silur@{t_tap_silur:.2f}s (dur={dur:.2f}s)")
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
            highlights=[
                HighlightEvent(
                    start_s=t_src_intro - 0.10, end_s=t_tap_meteo - 0.30,
                    target_xy=(866, 145), label_xy=(650, 1170),
                    text="Current source: NWS", accent=ACCENT_GOLD,
                    box_rect=(795, 92, 932, 168),
                ),
                HighlightEvent(
                    start_s=t_tap_meteo + 0.50, end_s=t_tap_silur - 0.25,
                    target_xy=(866, 145), label_xy=(650, 1170),
                    text="Switched to Open-Meteo", accent=ACCENT_GOLD,
                    box_rect=(795, 92, 932, 168),
                ),
                HighlightEvent(
                    start_s=t_tap_silur + 0.50, end_s=dur - 0.20,
                    target_xy=(866, 145), label_xy=(650, 1170),
                    text="Switched to Silurian", accent=ACCENT_GOLD,
                    box_rect=(795, 92, 932, 168),
                ),
            ],
        )

    # ── Shot 04: Fullscreen Daily -> Tap Today -> Pan -> Tap Live Dot -> Tap Forecast Delta ──
    if not only or "synced_04_fullscreen.mp4" in only:
        vo = "vo_04_fullscreen.mp3"
        dur = shot_duration(vo, 14.0)
        t_fs = find_phrase_time(wt, vo, "Tap the fullscreen icon", fallback=0.45) + 0.28
        t_today = find_phrase_time(wt, vo, "tap Today", fallback=3.5) + 0.22
        t_pan = find_phrase_time(wt, vo, "pan across", fallback=5.5) - 0.35
        t_dot = find_phrase_time(wt, vo, "Tap the live temperature dot", fallback=7.2) + 0.25
        t_delta = find_phrase_time(wt, vo, "or the forecast delta", fallback=9.2) + 0.28
        print(f"[Shot 04] FS@{t_fs:.2f}s, Today@{t_today:.2f}s, Pan@{t_pan:.2f}s, "
              f"Dot@{t_dot:.2f}s, Delta@{t_delta:.2f}s (dur={dur:.2f}s)")
        render_synced_clip(
            "synced_04_fullscreen.mp4",
            dur,
            segments=[
                ScreenSegment(0.0, "png", "s_daily_today_nws.png", transition_s=0.0),
                ScreenSegment(t_fs + 0.14, "png", "s_fs_daily.png"),
                ScreenSegment(t_today + 0.14, "png", "s_fs_hourly.png"),
                ScreenSegment(max(t_today + 0.7, t_pan), "mp4", "m_fs_pan.mp4", transition_s=0.10),
                ScreenSegment(t_dot - 0.35, "png", "s_fs_hourly.png", transition_s=0.15),
                ScreenSegment(t_dot + 0.14, "png", "s_fs_dot_card.png"),
                ScreenSegment(t_delta + 0.14, "png", "s_fs_delta_card.png"),
            ],
            taps=[
                TapEvent(t_fs, TAP_DAILY_FULLSCREEN, ACCENT_CYAN, "Fullscreen"),
                TapEvent(t_today, TAP_FS_TODAY, ACCENT_CYAN, "Tap Today"),
                TapEvent(t_dot, TAP_FS_NOW_DOT, ACCENT_CYAN, "Live Dot"),
                TapEvent(t_delta, TAP_FS_DELTA, ACCENT_CYAN, "Forecast Delta"),
            ],
            highlights=[
                HighlightEvent(
                    start_s=t_dot + 0.35, end_s=t_delta - 0.25,
                    target_xy=None, label_xy=(540, 1560),
                    text="Nearest official station (KNUQ)", accent=ACCENT_CYAN,
                    box_rect=(12, 1650, 645, 1890),
                ),
                HighlightEvent(
                    start_s=t_delta + 0.35, end_s=dur - 0.25,
                    target_xy=None, label_xy=(540, 960),
                    text="Observed - Forecast calculation", accent=ACCENT_CYAN,
                    box_rect=(12, 460, 710, 865),
                ),
            ],
        )

    # ── Shot 05: Thermometer -> Stations Scroll -> Precip Graph -> Tap Radar -> Live Radar Loop ──
    if not only or "synced_05_stations_radar.mp4" in only:
        vo = "vo_05_stations_radar.mp3"
        dur = shot_duration(vo, 11.5)
        t_therm = find_phrase_time(wt, vo, "Tap the thermometer icon", fallback=0.45) + 0.28
        t_precip = find_phrase_time(wt, vo, "From the precipitation graph", fallback=4.8) - 0.10
        t_radar = find_phrase_time(wt, vo, "tap Radar", fallback=6.4) + 0.20
        print(f"[Shot 05] Stations@{t_therm:.2f}s, Precip@{t_precip:.2f}s, Radar@{t_radar:.2f}s (dur={dur:.2f}s)")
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
            highlights=[
                HighlightEvent(
                    start_s=t_therm + 0.80, end_s=t_precip - 0.25,
                    target_xy=None, label_xy=(540, 2060),
                    text="Nearby METAR & official stations", accent=ACCENT_MINT,
                    box_rect=(36, 740, 1044, 1060),
                ),
                HighlightEvent(
                    start_s=t_radar + 0.75, end_s=dur - 0.25,
                    target_xy=None, label_xy=(540, 1860),
                    text="NOAA / NWS animated radar loop", accent=ACCENT_MINT,
                    box_rect=(22, 680, 1058, 1720),
                ),
            ],
        )

    # ── Shot 06: Accuracy Chart -> All Sources Table -> Scroll to 30-Day Accuracy ──
    if not only or "synced_06_accuracy.mp4" in only:
        vo = "vo_06_accuracy.mp3"
        dur = shot_duration(vo, 14.5)
        t_chart = find_phrase_time(wt, vo, "tap the chart icon", fallback=3.8) + 0.25
        t_scroll = find_phrase_time(wt, vo, "scroll down", fallback=8.5) - 1.25
        t_30d = find_phrase_time(wt, vo, "thirty-day", fallback=11.4)
        print(f"[Shot 06] Accuracy@{t_chart:.2f}s, Scroll@{t_scroll:.2f}s, 30d@{t_30d:.2f}s (dur={dur:.2f}s)")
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
            highlights=[
                HighlightEvent(
                    start_s=t_chart + 0.65, end_s=t_scroll - 0.15,
                    target_xy=None, label_xy=(540, 1410),
                    text="All weather sources side by side", accent=ACCENT_AMBER,
                    box_rect=(30, 240, 1050, 860),
                ),
                HighlightEvent(
                    start_s=max(t_scroll + 3.6, t_30d - 0.10), end_s=dur - 0.25,
                    target_xy=None, label_xy=(540, 725),
                    text="30-day temperature & rain accuracy", accent=ACCENT_AMBER,
                    box_rect=(30, 795, 1050, 2320),
                ),
            ],
        )

    # ── Shot 07: Gear Icon -> Settings -> Highlight Drag-Reorder & Notifications ──
    if not only or "synced_07_settings.mp4" in only:
        vo = "vo_07_settings.mp3"
        dur = shot_duration(vo, 14.0)
        t_gear = find_phrase_time(wt, vo, "Tap the gear icon", fallback=6.0) + 0.25
        t_reorder = find_phrase_time(wt, vo, "reorder sources", fallback=8.0)
        t_notif = find_phrase_time(wt, vo, "station notifications", fallback=9.8)
        print(f"[Shot 07] Gear@{t_gear:.2f}s, Reorder@{t_reorder:.2f}s, Notif@{t_notif:.2f}s (dur={dur:.2f}s)")
        render_synced_clip(
            "synced_07_settings.mp4",
            dur,
            segments=[
                ScreenSegment(0.0, "png", "s_daily_today_nws.png", transition_s=0.0),
                ScreenSegment(t_gear + 0.14, "png", "s_settings_top.png"),
                ScreenSegment(t_reorder + 0.35, "mp4", "m_settings_scroll.mp4", transition_s=0.08),
            ],
            taps=[
                TapEvent(t_gear, TAP_SETTINGS, ACCENT_VIOLET, "Settings"),
            ],
            highlights=[
                HighlightEvent(
                    start_s=t_reorder - 0.10, end_s=t_notif - 0.20,
                    target_xy=(105, 1485), label_xy=(540, 1280),
                    text="Drag handles to reorder sources", accent=ACCENT_VIOLET,
                ),
                HighlightEvent(
                    start_s=t_notif - 0.10, end_s=dur - 0.30,
                    target_xy=(880, 1830), label_xy=(540, 1600),
                    text="Dominant station notifications", accent=ACCENT_VIOLET,
                ),
            ],
        )


def main() -> int:
    parser = argparse.ArgumentParser(description="Render word-synced 30fps CFR phone clips with taps & pointers.")
    parser.add_argument("--only", nargs="*", help="Only render specific synced_XX_*.mp4 filenames")
    args = parser.parse_args()
    build_all(set(args.only) if args.only else None)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
