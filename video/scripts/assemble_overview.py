#!/usr/bin/env python3
"""Assemble Weather Analyzer Widget Flagship Overview video (16:9 and 9:16 @ 30fps).

Reuses the exact same raw emulator clips and multi-voice narration for both aspect ratios:
  - 16:9 (1920x1080): Full-frame widget zoom-out opening + phone in sleek bezel on left
                      paired with crisp animated chapter/bullet panel on right.
  - 9:16 (1080x1920): Vertical widget zoom-out opening + centered phone bezel framed with
                      clean top chapter header and bottom caption pill.

Follows the canon watermark & versioning rules from colonize-other-solar-systems:
  - Clips: 20% opaque slowly drifting "© Daniel Cardenas" (unique path per shot).
  - Closing credit card: static 50% opaque "© 2026 Daniel Cardenas · All rights reserved"
    (no second drifting watermark).
  - Timestamped output filenames with older renders auto-moved to video/out/archive/.

Usage:
  python3 video/scripts/assemble_overview.py --check
  python3 video/scripts/assemble_overview.py --aspect 16:9
  python3 video/scripts/assemble_overview.py --aspect 9:16
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from pathlib import Path
import subprocess
import tempfile

from PIL import Image, ImageDraw

from video_lib import (
    ACCENT_AMBER,
    ACCENT_CORAL,
    ACCENT_CYAN,
    ACCENT_GOLD,
    ACCENT_MINT,
    ACCENT_VIOLET,
    AUDIO_DIR,
    AUDIO_RATE,
    CLIPS_DIR,
    FPS,
    OUT_DIR,
    build_phone_bezel_overlay,
    build_watermark_filter,
    font_path,
    load_font,
    make_gradient_bg,
    probe_duration,
    probe_video_info,
    render_side_panel_png,
    render_vertical_overlay_png,
    run_ffmpeg,
    timestamped_output,
)


@dataclass(frozen=True)
class Shot:
    kind: str  # "fullframe" | "phone" | "outro"
    clip_base: str
    vo_name: str
    min_duration: float
    chapter_tag: str = ""
    title: str = ""
    bullets: tuple[str, ...] = ()
    vertical_sub: str = ""
    footer_tip: str = ""
    accent: tuple[int, int, int] = ACCENT_CYAN
    trim_start: float = 0.0
    fit_clip: bool = False
    fade_in: float = 0.30
    fade_out: float = 0.30
    label: str = ""


TIMELINE: list[Shot] = [
    Shot(
        kind="fullframe",
        clip_base="clip_01a_zoomout_{tag}.mp4",
        vo_name="vo_01a_zoomout.mp3",
        min_duration=14.5,
        fade_in=0.45,
        fade_out=0.0,
        label="Shot 01a — Hero Widget Zoom-Out (Daily Bars)",
    ),
    Shot(
        kind="fullframe",
        clip_base="clip_01b_zoomout_{tag}.mp4",
        vo_name="vo_01b_zoomout.mp3",
        min_duration=16.0,
        fade_in=0.0,
        fade_out=0.35,
        label="Shot 01b — Hero Widget Zoom-Out (Colors & Tools)",
    ),
    Shot(
        kind="phone",
        clip_base="synced_02_hourly.mp4",
        vo_name="vo_02_hourly.mp3",
        min_duration=17.0,
        chapter_tag="01  ·  HOURLY GRAPHS",
        title="Tap Any Day for Hourly Curves",
        bullets=(
            "Tap the upper half of a day for Hourly Temperature",
            "Red observed line vs. white forecast + dotted future ghost line",
            "Tap the graph button for Hourly Cloud Cover & Precipitation",
        ),
        vertical_sub="Tap Today for Temp · Tap graph button for Clouds & Rain",
        footer_tip="Tip: Tap the Home icon anytime to jump straight back to Daily view.",
        accent=ACCENT_CORAL,
        label="Shot 02 — Hourly Temp, Cloud & Precip",
    ),
    Shot(
        kind="phone",
        clip_base="synced_03_history_sources.mp4",
        vo_name="vo_03_history_sources.mp3",
        min_duration=15.5,
        chapter_tag="02  ·  HISTORY & MULTI-SOURCE",
        title="30-Day History & Instant Source Switch",
        bullets=(
            "Tap < and > arrows to browse up to 30 days of past actuals",
            "Tap Home to snap immediately back to Today",
            "Tap the source name (NWS) top-right to flip providers in place",
        ),
        vertical_sub="Tap < > for 30-day history · Tap source name to switch providers",
        footer_tip="Includes NWS & Open-Meteo built in — plus optional API-key sources.",
        accent=ACCENT_GOLD,
        label="Shot 03 — History Navigation & Source Switching",
    ),
    Shot(
        kind="phone",
        clip_base="synced_04_fullscreen.mp4",
        vo_name="vo_04_fullscreen.mp3",
        min_duration=14.5,
        chapter_tag="03  ·  INTERACTIVE FULLSCREEN",
        title="Pan, Zoom & Inspect the Math",
        bullets=(
            "Tap the Fullscreen icon for edge-to-edge daily & hourly views",
            "Tap Today to open hourly curves with smooth panning",
            "Tap the live dot or forecast delta for station & formula cards",
        ),
        vertical_sub="Tap Fullscreen & Today · Tap live dot or delta for detail cards",
        footer_tip="Every number shows its exact nearby weather station & calculation.",
        accent=ACCENT_CYAN,
        label="Shot 04 — Fullscreen Viewer & Tap Cards",
    ),
    Shot(
        kind="phone",
        clip_base="synced_05_stations_radar.mp4",
        vo_name="vo_05_stations_radar.mp3",
        min_duration=12.2,
        chapter_tag="04  ·  STATIONS & LIVE RADAR",
        title="Local Stations & Animated Radar",
        bullets=(
            "Tap the thermometer icon to see surrounding weather stations",
            "View official METAR reports, distances & fetch timestamps",
            "Tap Radar from the precipitation graph for live animated storms",
        ),
        vertical_sub="Tap thermometer for METAR stations · Tap Radar for live map",
        footer_tip="Automatically blends nearby official stations when one stalls.",
        accent=ACCENT_MINT,
        label="Shot 05 — Current Observations & Radar",
    ),
    Shot(
        kind="phone",
        clip_base="synced_06_accuracy.mp4",
        vo_name="vo_06_accuracy.mp3",
        min_duration=15.0,
        chapter_tag="05  ·  FORECAST ACCURACY",
        title="See Which Source Is Actually Right",
        bullets=(
            "Tap the chart icon to compare All Sources side-by-side",
            "Scroll down to inspect how high/low forecasts evolved over time",
            "Review 30-day temperature & rain accuracy against station actuals",
        ),
        vertical_sub="Tap chart icon for All Sources · Scroll for 30-day accuracy",
        footer_tip="Fair solar-based cutoffs prevent last-minute forecast cheating.",
        accent=ACCENT_AMBER,
        label="Shot 06 — Forecast Comparison & 30-Day Accuracy",
    ),
    Shot(
        kind="phone",
        clip_base="synced_07_settings.mp4",
        vo_name="vo_07_settings.mp3",
        min_duration=14.5,
        chapter_tag="06  ·  SETTINGS & SOURCES",
        title="No Ads or Accounts Required",
        bullets=(
            "NWS (US) & Open-Meteo (worldwide) work without API keys",
            "Tap the gear icon to reorder sources & configure notifications",
            "Follow GPS, search, or pin coordinates — switch °F / °C anytime",
        ),
        vertical_sub="No ads or accounts · Tap gear to reorder sources & set °F / °C",
        footer_tip="Source-available on GitHub · Linux Desktop companion also available.",
        accent=ACCENT_VIOLET,
        label="Shot 07 — Settings & Customization",
    ),
    Shot(
        kind="outro",
        clip_base="",
        vo_name="vo_08_outro.mp3",
        min_duration=6.2,
        fade_in=0.55,
        fade_out=1.0,
        label="Shot 08 — Closing Title & Credits Card",
    ),
]


def target_duration(shot: Shot) -> float:
    dur = shot.min_duration
    vo_path = AUDIO_DIR / shot.vo_name if shot.vo_name else None
    if vo_path and vo_path.exists():
        vo_dur = probe_duration(vo_path)
        if vo_dur is not None:
            dur = max(dur, vo_dur + 1.05)
    return dur


def render_outro_card_png(out_path: Path, width: int, height: int, aspect: str) -> Path:
    bg = make_gradient_bg(width, height, glow_center=(0.50, 0.42))
    d = ImageDraw.Draw(bg)

    # Small crisp widget preview badge above the title!
    crop_path = CLIPS_DIR / "widget_crop.png"
    if crop_path.exists():
        w_img = Image.open(crop_path).convert("RGBA")
        thumb = 240 if aspect == "16:9" else 310
        w_img = w_img.resize((thumb, thumb), Image.Resampling.LANCZOS)
        mask = Image.new("L", (thumb, thumb), 0)
        ImageDraw.Draw(mask).rounded_rectangle([0, 0, thumb - 1, thumb - 1], radius=28, fill=255)
        card = Image.new("RGBA", (thumb, thumb), (0, 0, 0, 0))
        card.paste(w_img, (0, 0), mask)
        ImageDraw.Draw(card).rounded_rectangle([1, 1, thumb - 2, thumb - 2], radius=28, outline=(255, 255, 255, 80), width=2)
        ty_card = 150 if aspect == "16:9" else 420
        bg.alpha_composite(card, ((width - thumb) // 2, ty_card))
        title_y = ty_card + thumb + 56
    else:
        title_y = height // 2 - 140

    f_main = load_font(68 if aspect == "16:9" else 62, "Bold")
    f_sub = load_font(30 if aspect == "16:9" else 30, "Medium")
    f_meta = load_font(24 if aspect == "16:9" else 25, "Regular")
    f_copy = load_font(22 if aspect == "16:9" else 23, "Light")

    def draw_centered(text: str, y: int, font, fill) -> int:
        bb = d.textbbox((0, 0), text, font=font)
        tw = bb[2] - bb[0]
        d.text(((width - tw) / 2, y), text, font=font, fill=fill)
        return y + (bb[3] - bb[1])

    y = draw_centered("Weather Analyzer Widget", title_y, f_main, (248, 251, 255, 255))
    y += 28
    y = draw_centered("Forecasts and station readings on your home screen.", y, f_sub, (*ACCENT_CYAN, 245))
    y += 46
    y = draw_centered("Free  ·  No Ads  ·  No Accounts  ·  Available on Google Play", y, f_meta, (210, 224, 242, 235))
    y += 22
    y = draw_centered("github.com/DanCard/weather-widget  ·  Also for Linux Desktop", y, f_meta, (165, 185, 210, 220))

    # Canon static 50% opacity copyright on closing card (no second drifting watermark)
    copy_y = height - (92 if aspect == "16:9" else 130)
    draw_centered("\u00a9 2026 Daniel Cardenas  \u00b7  All rights reserved", copy_y, f_copy, (255, 255, 255, 128))

    out_path.parent.mkdir(parents=True, exist_ok=True)
    bg.convert("RGB").save(out_path)
    return out_path


def build_segment(
    idx: int,
    shot: Shot,
    aspect: str,
    width: int,
    height: int,
    tmp_dir: Path,
    bezel_bg_path: Path,
    bezel_top_path: Path,
    phone_rect: tuple[int, int, int, int],
    use_vo: bool,
) -> tuple[Path, float]:
    tag = "16x9" if aspect == "16:9" else "9x16"
    out_path = tmp_dir / f"seg_{idx:02d}.mp4"
    dur = target_duration(shot)
    vo_path = AUDIO_DIR / shot.vo_name if (use_vo and shot.vo_name) else None
    if vo_path and not vo_path.exists():
        vo_path = None

    if shot.kind == "outro":
        card_png = render_outro_card_png(tmp_dir / f"outro_{tag}.png", width, height, aspect)
        vf_parts = [f"fps={FPS}", "setsar=1"]
        if shot.fade_in > 0:
            vf_parts.append(f"fade=t=in:st=0:d={shot.fade_in:.3f}")
        if shot.fade_out > 0:
            vf_parts.append(f"fade=t=out:st={max(0.0, dur - shot.fade_out):.3f}:d={shot.fade_out:.3f}")
        cmd = [
            "ffmpeg", "-y",
            "-loop", "1", "-framerate", str(FPS), "-t", f"{dur:.3f}", "-i", str(card_png),
        ]
        if vo_path:
            cmd.extend([
                "-i", str(vo_path),
                "-vf", ",".join(vf_parts),
                "-af", f"aresample={AUDIO_RATE},aformat=channel_layouts=stereo,adelay=400|400,apad=whole_dur={dur:.3f},volume=1.18",
                "-map", "0:v:0", "-map", "1:a:0",
            ])
        else:
            cmd.extend([
                "-f", "lavfi", "-t", f"{dur:.3f}", "-i", f"anullsrc=r={AUDIO_RATE}:cl=stereo",
                "-vf", ",".join(vf_parts),
                "-map", "0:v:0", "-map", "1:a:0",
            ])
        cmd.extend([
            "-t", f"{dur:.3f}", "-r", str(FPS), "-video_track_timescale", "15360",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", "-crf", "17",
            "-c:a", "aac", "-b:a", "192k", str(out_path),
        ])
        run_ffmpeg(cmd)
        return out_path, dur

    clip_name = shot.clip_base.format(tag=tag)
    clip_path = CLIPS_DIR / clip_name
    if not clip_path.exists():
        raise FileNotFoundError(f"Missing clip {clip_path}")
    clip_dur = probe_duration(clip_path) or dur
    avail = max(0.5, clip_dur - shot.trim_start)

    wm_filter = build_watermark_filter(tmp_dir, f"seg_{idx:02d}", idx, fontsize=20 if aspect == "16:9" else 22)

    if shot.kind == "fullframe":
        vf_parts = [f"scale={width}:{height}", f"fps={FPS}", "setsar=1"]
        if avail < dur:
            vf_parts.append(f"tpad=stop_mode=clone:stop_duration={dur - avail:.3f}")
        vf_parts.append(wm_filter)
        if shot.fade_in > 0:
            vf_parts.append(f"fade=t=in:st=0:d={shot.fade_in:.3f}")
        if shot.fade_out > 0:
            vf_parts.append(f"fade=t=out:st={max(0.0, dur - shot.fade_out):.3f}:d={shot.fade_out:.3f}")

        cmd = ["ffmpeg", "-y", "-ss", f"{shot.trim_start:.3f}", "-i", str(clip_path)]
        if vo_path:
            cmd.extend([
                "-i", str(vo_path),
                "-vf", ",".join(vf_parts),
                "-af", f"aresample={AUDIO_RATE},aformat=channel_layouts=stereo,adelay=350|350,apad=whole_dur={dur:.3f},volume=1.18",
                "-map", "0:v:0", "-map", "1:a:0",
            ])
        else:
            cmd.extend([
                "-f", "lavfi", "-t", f"{dur:.3f}", "-i", f"anullsrc=r={AUDIO_RATE}:cl=stereo",
                "-vf", ",".join(vf_parts),
                "-map", "0:v:0", "-map", "1:a:0",
            ])
        cmd.extend([
            "-t", f"{dur:.3f}", "-r", str(FPS), "-video_track_timescale", "15360",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", "-crf", "17",
            "-c:a", "aac", "-b:a", "192k", str(out_path),
        ])
        run_ffmpeg(cmd)
        return out_path, dur

    # kind == "phone": Composite 720x1600 synced CFR footage into bezel + info overlay!
    sx, sy, sw, sh = phone_rect
    panel_png = tmp_dir / f"panel_{idx:02d}_{tag}.png"
    if aspect == "16:9":
        render_side_panel_png(
            panel_png,
            width, height,
            panel_x=790, panel_y=130, panel_w=1040,
            chapter_tag=shot.chapter_tag,
            title=shot.title,
            bullets=shot.bullets,
            accent=shot.accent,
            footer_tip=shot.footer_tip,
        )
    else:
        render_vertical_overlay_png(
            panel_png,
            width, height,
            chapter_tag=shot.chapter_tag,
            title=shot.title,
            subtitle=shot.vertical_sub,
            accent=shot.accent,
        )

    # Never speed-stretch word-synced CFR clips; only pad trailing static frame if dur > avail
    pts_part = ""
    pad_part = ""
    if clip_name.startswith("synced_"):
        if avail < dur:
            pad_part = f",tpad=stop_mode=clone:stop_duration={dur - avail:.3f}"
    elif shot.fit_clip and avail > dur:
        factor = dur / avail
        pts_part = f"setpts={factor:.4f}*PTS,"
    elif avail < dur:
        slow = min(1.25, dur / avail)
        pts_part = f"setpts={slow:.4f}*PTS,"
        out_dur = avail * slow
        if out_dur < dur:
            pad_part = f",tpad=stop_mode=clone:stop_duration={dur - out_dur:.3f}"

    post_filters = [f"fps={FPS}", wm_filter]
    if shot.fade_in > 0:
        post_filters.append(f"fade=t=in:st=0:d={shot.fade_in:.3f}")
    if shot.fade_out > 0:
        post_filters.append(f"fade=t=out:st={max(0.0, dur - shot.fade_out):.3f}:d={shot.fade_out:.3f}")

    fc = (
        f"[1:v]{pts_part}fps={FPS},scale={sw}:{sh}:flags=lanczos{pad_part},setsar=1[phone];"
        f"[0:v][phone]overlay={sx}:{sy}:shortest=1[v1];"
        f"[v1][2:v]overlay=0:0[v2];"
        f"[v2][3:v]overlay=0:0,{','.join(post_filters)}[vout]"
    )

    cmd = [
        "ffmpeg", "-y",
        "-loop", "1", "-framerate", str(FPS), "-t", f"{dur:.3f}", "-i", str(bezel_bg_path),
        "-ss", f"{shot.trim_start:.3f}", "-i", str(clip_path),
        "-loop", "1", "-framerate", str(FPS), "-t", f"{dur:.3f}", "-i", str(bezel_top_path),
        "-loop", "1", "-framerate", str(FPS), "-t", f"{dur:.3f}", "-i", str(panel_png),
    ]
    if vo_path:
        cmd.extend([
            "-i", str(vo_path),
            "-filter_complex", fc,
            "-map", "[vout]", "-map", "4:a:0",
            "-af", f"aresample={AUDIO_RATE},aformat=channel_layouts=stereo,adelay=350|350,apad=whole_dur={dur:.3f},volume=1.18",
        ])
    else:
        cmd.extend([
            "-f", "lavfi", "-t", f"{dur:.3f}", "-i", f"anullsrc=r={AUDIO_RATE}:cl=stereo",
            "-filter_complex", fc,
            "-map", "[vout]", "-map", "4:a:0",
        ])
    cmd.extend([
        "-t", f"{dur:.3f}", "-r", str(FPS), "-video_track_timescale", "15360",
        "-c:v", "libx264", "-pix_fmt", "yuv420p", "-crf", "17",
        "-c:a", "aac", "-b:a", "192k",
        str(out_path),
    ])
    run_ffmpeg(cmd)
    return out_path, dur


def check_assets(aspect: str) -> bool:
    tag = "16x9" if aspect == "16:9" else "9x16"
    print(f"Weather Analyzer Widget — Overview Asset Check ({aspect})")
    ok = True
    total = 0.0
    for s in TIMELINE:
        dur = target_duration(s)
        total += dur
        vo = AUDIO_DIR / s.vo_name if s.vo_name else None
        vo_state = f"VO {probe_duration(vo):.2f}s" if (vo and vo.exists()) else "NO VO"
        if s.kind == "outro":
            c_state = "CARD"
        else:
            cp = CLIPS_DIR / s.clip_base.format(tag=tag)
            if cp.exists():
                cd = probe_duration(cp) or 0.0
                c_state = f"CLIP {cd:.2f}s ({cp.name})"
            else:
                c_state = f"MISSING ({cp.name})"
                ok = False
        print(f"  {s.label:48s} | {dur:5.2f}s | {c_state:36s} | {vo_state}")
    score = AUDIO_DIR / "score_bed.wav"
    print(f"  Score bed: {'OK' if score.exists() else 'MISSING'} ({score.name})")
    print(f"  Estimated total runtime: {total:.2f}s")
    return ok


def assemble(aspect: str, use_vo: bool = True, use_music: bool = False) -> Path:
    if aspect == "16:9":
        W, H = 1920, 1080
        # Phone centered cleanly on left third: 423x940 (exact 1080:2400 = 9:20 ratio!)
        phone_rect = (185, 70, 423, 940)
        bezel_px, corner_r = 16, 40
        bg_glow = (0.24, 0.48)
    else:
        W, H = 1080, 1920
        # Phone centered cleanly between top header (0..220) and bottom pill (1720..1920): 639x1420 (exact 9:20!)
        phone_rect = (220, 232, 639, 1420)
        bezel_px, corner_r = 18, 48
        bg_glow = (0.50, 0.45)

    tag = "16x9" if aspect == "16:9" else "9x16"
    out_file = timestamped_output(f"weather-widget-overview-{tag}")

    with tempfile.TemporaryDirectory(prefix=f"ww_vid_{tag}_") as tmp:
        tmp_dir = Path(tmp)
        bg_img, top_img = build_phone_bezel_overlay(
            W, H, *phone_rect, bezel_px=bezel_px, corner_r=corner_r, bg_glow=bg_glow
        )
        bezel_bg_path = tmp_dir / "bezel_bg.png"
        bezel_top_path = tmp_dir / "bezel_top.png"
        bg_img.convert("RGB").save(bezel_bg_path)
        top_img.save(bezel_top_path)

        seg_paths: list[Path] = []
        total_dur = 0.0
        for idx, shot in enumerate(TIMELINE):
            seg_path, dur = build_segment(
                idx, shot, aspect, W, H, tmp_dir, bezel_bg_path, bezel_top_path, phone_rect, use_vo=use_vo
            )
            seg_paths.append(seg_path)
            total_dur += dur
            print(f"  [{idx + 1}/{len(TIMELINE)}] {shot.label:48s} -> {dur:5.2f}s")

        concat_list = tmp_dir / "concat.txt"
        concat_list.write_text("\n".join(f"file '{p}'" for p in seg_paths) + "\n", encoding="utf-8")

        raw_concat = tmp_dir / "concat.mp4"
        run_ffmpeg([
            "ffmpeg", "-y",
            "-f", "concat", "-safe", "0", "-i", str(concat_list),
            "-c:v", "copy", "-c:a", "aac", "-b:a", "192k",
            str(raw_concat),
        ])

        score_path = AUDIO_DIR / "score_bed.wav"
        if use_music and score_path.exists():
            # Mix subtle ambient music bed cleanly beneath narration (soft ducking volume=0.22)
            fade_out_st = max(0.0, total_dur - 2.8)
            fc = (
                f"[0:a]aresample={AUDIO_RATE},aformat=channel_layouts=stereo[vo];"
                f"[1:a]aresample={AUDIO_RATE},aformat=channel_layouts=stereo,"
                f"atrim=0:{total_dur:.3f},afade=t=in:st=0:d=1.2,afade=t=out:st={fade_out_st:.3f}:d=2.8,"
                f"volume=0.06[bed];"
                f"[vo][bed]amix=inputs=2:duration=first:normalize=0,alimiter=limit=0.95[aout]"
            )
            run_ffmpeg([
                "ffmpeg", "-y",
                "-i", str(raw_concat),
                "-stream_loop", "-1", "-i", str(score_path),
                "-filter_complex", fc,
                "-map", "0:v:0", "-map", "[aout]",
                "-c:v", "copy",
                "-c:a", "aac", "-b:a", "192k",
                "-movflags", "+faststart",
                str(out_file),
            ])
        else:
            run_ffmpeg([
                "ffmpeg", "-y", "-i", str(raw_concat),
                "-c", "copy", "-movflags", "+faststart",
                str(out_file),
            ])

    info = probe_video_info(out_file)
    size_mb = out_file.stat().st_size / (1024 * 1024)
    # Automated A/V sync & CFR verification gate (catches 25fps vs 30fps concat bugs immediately!)
    chk = subprocess.run(
        [
            "ffprobe", "-v", "error",
            "-show_entries", "stream=codec_type,avg_frame_rate,duration,nb_frames",
            "-of", "default=noprint_wrappers=1",
            str(out_file),
        ],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, check=True,
    ).stdout
    v_fps = 0.0
    v_dur = 0.0
    a_dur = 0.0
    cur_type = ""
    for line in chk.splitlines():
        if line.startswith("codec_type="):
            cur_type = line.split("=", 1)[1].strip()
        elif line.startswith("avg_frame_rate=") and cur_type == "video":
            num, den = line.split("=", 1)[1].split("/")
            v_fps = float(num) / max(float(den), 1.0)
        elif line.startswith("duration="):
            val = float(line.split("=", 1)[1])
            if cur_type == "video":
                v_dur = val
            elif cur_type == "audio":
                a_dur = val
    print(f"\nAssembled ({aspect}): {out_file}")
    print(f"  Duration: v={v_dur:.2f}s a={a_dur:.2f}s | avg_fps={v_fps:.3f} | Size: {size_mb:.2f} MB | "
          f"Video: {info.get('stream0.width')}x{info.get('stream0.height')} {info.get('stream0.codec_name')} {info.get('stream0.pix_fmt')} | "
          f"Audio: {info.get('stream1.codec_name')} {info.get('stream1.sample_rate')}Hz {info.get('stream1.channels')}ch")
    if abs(v_fps - FPS) > 0.15:
        raise RuntimeError(f"SYNC GATE FAILED: video avg_fps={v_fps:.3f} != {FPS} (mixed frame rate concat bug!)")
    if abs(v_dur - a_dur) > 0.30:
        raise RuntimeError(f"SYNC GATE FAILED: video duration ({v_dur:.2f}s) != audio duration ({a_dur:.2f}s)")
    return out_file


def main() -> int:
    parser = argparse.ArgumentParser(description="Assemble Weather Analyzer Widget Flagship Overview video.")
    parser.add_argument("--aspect", choices=("16:9", "9:16"), default="16:9")
    parser.add_argument("--check", action="store_true", help="Check asset status without rendering")
    parser.add_argument("--no-vo", action="store_true")
    parser.add_argument("--with-music", action="store_true", help="Mix very quiet ambient bed beneath narration")
    args = parser.parse_args()

    if args.check:
        ok = check_assets(args.aspect)
        return 0 if ok else 1

    assemble(args.aspect, use_vo=not args.no_vo, use_music=args.with_music)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
