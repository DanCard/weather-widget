#!/usr/bin/env python3
"""Render procedural 30fps opening clips: tight widget close-up -> smooth zoom-out with animated arrows.

Generates two seamless opening clips for the chosen aspect ratio:
  - video/clips/clip_01a_zoomout_<aspect>.mp4  (tight close-up -> zoom out + left callouts)
  - video/clips/clip_01b_zoomout_<aspect>.mp4  (zoomed-out widget + right/top callouts)

Usage:
  python3 video/scripts/render_widget_zoomout.py --aspect 16:9
  python3 video/scripts/render_widget_zoomout.py --aspect 9:16
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from pathlib import Path
import subprocess

from PIL import Image, ImageDraw, ImageFilter

from video_lib import (
    ACCENT_AMBER,
    ACCENT_CORAL,
    ACCENT_CYAN,
    ACCENT_GOLD,
    ACCENT_MINT,
    AUDIO_DIR,
    CLIPS_DIR,
    FPS,
    draw_callout_card_and_arrow,
    ease_in_out_cubic,
    ease_out_cubic,
    fade_envelope,
    load_font,
    make_gradient_bg,
    probe_duration,
)


@dataclass(frozen=True)
class Callout:
    start_s: float
    end_s: float
    u: float  # normalized X inside widget_crop (0..1)
    v: float  # normalized Y inside widget_crop (0..1)
    box: tuple[int, int, int, int]
    title: str
    subtitle: str
    accent: tuple[int, int, int]
    anchor_side: str = "auto"


def round_widget_card(widget_rgba: Image.Image, target_w: int, target_h: int, corner_r: int) -> Image.Image:
    resized = widget_rgba.resize((target_w, target_h), Image.Resampling.LANCZOS)
    mask = Image.new("L", (target_w, target_h), 0)
    md = ImageDraw.Draw(mask)
    md.rounded_rectangle([0, 0, target_w - 1, target_h - 1], radius=corner_r, fill=255)
    out = Image.new("RGBA", (target_w, target_h), (0, 0, 0, 0))
    out.paste(resized, (0, 0), mask)
    # Subtle crisp glass border
    bd = ImageDraw.Draw(out)
    bd.rounded_rectangle([1, 1, target_w - 2, target_h - 2], radius=corner_r, outline=(255, 255, 255, 62), width=2)
    return out


def paste_widget_with_shadow(
    bg: Image.Image,
    widget_rgba: Image.Image,
    cx: float,
    cy: float,
    w: int,
    h: int,
    corner_r: int,
) -> Image.Image:
    card = round_widget_card(widget_rgba, w, h, corner_r)
    x0 = int(round(cx - w / 2.0))
    y0 = int(round(cy - h / 2.0))

    canvas = bg.copy()
    shadow_layer = Image.new("RGBA", bg.size, (0, 0, 0, 0))
    sd = ImageDraw.Draw(shadow_layer)
    sd.rounded_rectangle([x0 + 6, y0 + 16, x0 + w + 10, y0 + h + 24], radius=corner_r + 6, fill=(0, 0, 0, 165))
    shadow_layer = shadow_layer.filter(ImageFilter.GaussianBlur(radius=24))
    canvas = Image.alpha_composite(canvas, shadow_layer)

    widget_layer = Image.new("RGBA", bg.size, (0, 0, 0, 0))
    widget_layer.paste(card, (x0, y0), card)
    return Image.alpha_composite(canvas, widget_layer)


def draw_header_title(canvas: Image.Image, width: int, aspect: str, alpha: float, subtitle_text: str) -> Image.Image:
    if alpha <= 0.01:
        return canvas
    overlay = Image.new("RGBA", canvas.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(overlay)
    a = max(0.0, min(1.0, alpha))

    title = "WEATHER ANALYZER WIDGET"
    if aspect == "16:9":
        f_title = load_font(34, "Bold")
        f_sub = load_font(22, "Regular")
        tb = d.textbbox((0, 0), title, font=f_title)
        tw = tb[2] - tb[0]
        d.text(((width - tw) / 2, 28), title, font=f_title, fill=(248, 251, 255, int(245 * a)))
        sb = d.textbbox((0, 0), subtitle_text, font=f_sub)
        sw = sb[2] - sb[0]
        d.text(((width - sw) / 2, 72), subtitle_text, font=f_sub, fill=(140, 208, 255, int(230 * a)))
    else:
        f_title = load_font(40, "Bold")
        f_sub = load_font(25, "Regular")
        tb = d.textbbox((0, 0), title, font=f_title)
        tw = tb[2] - tb[0]
        d.text(((width - tw) / 2, 54), title, font=f_title, fill=(248, 251, 255, int(245 * a)))
        sb = d.textbbox((0, 0), subtitle_text, font=f_sub)
        sw = sb[2] - sb[0]
        d.text(((width - sw) / 2, 108), subtitle_text, font=f_sub, fill=(140, 208, 255, int(230 * a)))
    return Image.alpha_composite(canvas, overlay)


def encode_frames_to_mp4(out_path: Path, width: int, height: int, total_frames: int, frame_fn) -> None:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    cmd = [
        "ffmpeg", "-y",
        "-f", "rawvideo",
        "-vcodec", "rawvideo",
        "-pix_fmt", "rgb24",
        "-s", f"{width}x{height}",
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
        for i in range(total_frames):
            img = frame_fn(i, i / FPS).convert("RGB")
            proc.stdin.write(img.tobytes())
        proc.stdin.close()
    except BrokenPipeError:
        pass
    _, stderr = proc.communicate()
    if proc.returncode != 0:
        raise RuntimeError(f"ffmpeg failed encoding {out_path}:\n{stderr.decode('utf-8', 'replace')[-1500:]}")
    print(f"  Rendered {out_path.name} ({total_frames / FPS:.2f}s, {width}x{height} @ {FPS}fps)")


def render_aspect(aspect: str) -> None:
    crop_path = CLIPS_DIR / "widget_crop.png"
    if not crop_path.exists():
        raise FileNotFoundError(f"Missing {crop_path}. Run capture_emulator.py first.")
    widget = Image.open(crop_path).convert("RGBA")

    vo_a = probe_duration(AUDIO_DIR / "vo_01a_zoomout.mp3") or 13.9
    vo_b = probe_duration(AUDIO_DIR / "vo_01b_zoomout.mp3") or 15.55
    dur_a = max(14.5, vo_a + 1.15)
    dur_b = max(16.0, vo_b + 1.15)

    tag = "16x9" if aspect == "16:9" else "9x16"
    if aspect == "16:9":
        W, H = 1920, 1080
        start_size = 980     # Tight, dramatic close-up filling ~91% of 1080p height
        end_size = 710       # Zoomed out cleanly with wide side margins for callouts
        start_cx, start_cy = W / 2.0, H / 2.0
        end_cx, end_cy = W / 2.0, 580.0
        corner_start, corner_end = 42, 34

        callouts_a = [
            Callout(
                start_s=3.4, end_s=dur_a + 0.5,
                u=0.220, v=0.068,
                box=(60, 195, 515, 340),
                title="Live Temp & Yesterday Delta",
                subtitle="Current reading plus how much warmer or cooler it is vs. yesterday.",
                accent=ACCENT_AMBER,
                anchor_side="right",
            ),
            Callout(
                start_s=7.2, end_s=dur_a + 0.5,
                u=0.072, v=0.335,
                box=(60, 425, 515, 570),
                title="Actual vs. Forecast Bars",
                subtitle="Red station actuals sit right beside yesterday's thin yellow forecast bar.",
                accent=ACCENT_CORAL,
                anchor_side="right",
            ),
            Callout(
                start_s=10.6, end_s=dur_a + 0.5,
                u=0.218, v=0.665,
                box=(60, 675, 515, 820),
                title="Today's Live Tracker",
                subtitle="Highlighted pill tracks today's actuals and real-time forecast delta.",
                accent=ACCENT_GOLD,
                anchor_side="right",
            ),
        ]

        callouts_b = [
            Callout(
                start_s=0.15, end_s=5.2,
                u=0.218, v=0.665,
                box=(60, 465, 515, 615),
                title="Today: Forecast vs. Live",
                subtitle="Thin yellow prior forecast, full forecast bar, and live red thermometer.",
                accent=ACCENT_CORAL,
                anchor_side="right",
            ),
            Callout(
                start_s=4.5, end_s=dur_b + 0.5,
                u=0.648, v=0.475,
                box=(1405, 415, 1860, 560),
                title="Color-Coded Daily Bars",
                subtitle="Yellow sun, grey clouds, and blue rain painted inside each day's bar.",
                accent=ACCENT_GOLD,
                anchor_side="left",
            ),
            Callout(
                start_s=8.5, end_s=dur_b + 0.5,
                u=0.968, v=0.505,
                box=(1405, 650, 1860, 795),
                title="Tap Days & 30-Day History",
                subtitle="Tap any day for hourly graphs, or use < > arrows to browse 30 days.",
                accent=ACCENT_CYAN,
                anchor_side="left",
            ),
            Callout(
                start_s=11.4, end_s=dur_b + 0.5,
                u=0.690, v=0.068,
                box=(1405, 155, 1860, 300),
                title="One-Tap Header Tools",
                subtitle="Stations, 30-day Accuracy, Fullscreen, Weather Source & Settings.",
                accent=ACCENT_MINT,
                anchor_side="left",
            ),
        ]
    else:
        W, H = 1080, 1920
        start_size = 1020
        end_size = 760
        start_cx, start_cy = W / 2.0, H / 2.0
        end_cx, end_cy = W / 2.0, 955.0
        corner_start, corner_end = 44, 34

        callouts_a = [
            Callout(
                start_s=3.4, end_s=dur_a + 0.5,
                u=0.220, v=0.068,
                box=(56, 200, 1024, 340),
                title="Live Temp & Yesterday Delta",
                subtitle="Current reading plus how much warmer or cooler it is vs. yesterday.",
                accent=ACCENT_AMBER,
                anchor_side="bottom",
            ),
            Callout(
                start_s=7.2, end_s=dur_a + 0.5,
                u=0.072, v=0.335,
                box=(42, 1440, 522, 1690),
                title="Actual vs. Forecast",
                subtitle="Red station actuals sit beside yesterday's thin yellow forecast bar.",
                accent=ACCENT_CORAL,
                anchor_side="top",
            ),
            Callout(
                start_s=10.6, end_s=dur_a + 0.5,
                u=0.218, v=0.665,
                box=(558, 1440, 1038, 1690),
                title="Today's Live Tracker",
                subtitle="Highlighted pill tracks live readings and real-time forecast delta.",
                accent=ACCENT_GOLD,
                anchor_side="top",
            ),
        ]

        callouts_b = [
            Callout(
                start_s=0.15, end_s=4.3,
                u=0.218, v=0.665,
                box=(56, 1440, 1024, 1595),
                title="Today: Forecast vs. Live",
                subtitle="Prior forecast, live forecast bar, and real-time thermometer reading.",
                accent=ACCENT_CORAL,
                anchor_side="top",
            ),
            Callout(
                start_s=4.5, end_s=dur_b + 0.5,
                u=0.648, v=0.475,
                box=(42, 1440, 522, 1690),
                title="Color-Coded Bars",
                subtitle="Yellow sun, grey clouds, and blue rain painted inside each day.",
                accent=ACCENT_GOLD,
                anchor_side="top",
            ),
            Callout(
                start_s=8.5, end_s=dur_b + 0.5,
                u=0.968, v=0.505,
                box=(558, 1440, 1038, 1690),
                title="Tap & Browse History",
                subtitle="Tap any day for hourly graphs, or use < > arrows for 30 days.",
                accent=ACCENT_CYAN,
                anchor_side="top",
            ),
            Callout(
                start_s=11.4, end_s=dur_b + 0.5,
                u=0.690, v=0.068,
                box=(56, 200, 1024, 340),
                title="One-Tap Header Tools",
                subtitle="Stations, 30-day Accuracy, Fullscreen, Weather Source & Settings.",
                accent=ACCENT_MINT,
                anchor_side="bottom",
            ),
        ]

    bg = make_gradient_bg(W, H, glow_center=(0.50, 0.48))
    # Pre-render the settled zoomed-out widget base once so static zoomed-out frames render ~10x faster!
    settled_base = paste_widget_with_shadow(bg, widget, end_cx, end_cy, end_size, end_size, corner_end)

    zoom_start_s = 1.35
    zoom_end_s = 3.15

    def frame_a(idx: int, t: float) -> Image.Image:
        if t <= zoom_start_s:
            # Gentle subtle breathing push-in before zoom-out
            p = ease_out_cubic(t / max(zoom_start_s, 0.01))
            sz = int(round(start_size - 16 * p))
            frame = paste_widget_with_shadow(bg, widget, start_cx, start_cy, sz, sz, corner_start)
            hdr_a = 0.0
        elif t < zoom_end_s:
            p = ease_in_out_cubic((t - zoom_start_s) / (zoom_end_s - zoom_start_s))
            sz = int(round((start_size - 16) + (end_size - (start_size - 16)) * p))
            cx = start_cx + (end_cx - start_cx) * p
            cy = start_cy + (end_cy - start_cy) * p
            cr = int(round(corner_start + (corner_end - corner_start) * p))
            frame = paste_widget_with_shadow(bg, widget, cx, cy, sz, sz, cr)
            hdr_a = max(0.0, (p - 0.45) / 0.55)
        else:
            frame = settled_base.copy()
            hdr_a = 1.0

        frame = draw_header_title(frame, W, aspect, hdr_a, "Live Android Home-Screen Widget  ·  At a Glance")

        wx0 = end_cx - end_size / 2.0
        wy0 = end_cy - end_size / 2.0
        for c in callouts_a:
            ca = fade_envelope(t, c.start_s, c.end_s, fade_in=0.42, fade_out=0.35)
            if ca > 0.0:
                tx = wx0 + c.u * end_size
                ty = wy0 + c.v * end_size
                frame = draw_callout_card_and_arrow(
                    frame,
                    c.box,
                    (tx, ty),
                    c.title,
                    c.subtitle,
                    c.accent,
                    ca,
                    anchor_side=c.anchor_side,
                    title_size=24 if aspect == "16:9" else 27,
                    sub_size=18 if aspect == "16:9" else 21,
                )
        return frame

    def frame_b(idx: int, t: float) -> Image.Image:
        frame = settled_base.copy()
        frame = draw_header_title(frame, W, aspect, 1.0, "Color-Coded Forecast Bars & One-Tap Tools")
        wx0 = end_cx - end_size / 2.0
        wy0 = end_cy - end_size / 2.0
        for c in callouts_b:
            ca = fade_envelope(t, c.start_s, c.end_s, fade_in=0.42, fade_out=0.35)
            if ca > 0.0:
                tx = wx0 + c.u * end_size
                ty = wy0 + c.v * end_size
                frame = draw_callout_card_and_arrow(
                    frame,
                    c.box,
                    (tx, ty),
                    c.title,
                    c.subtitle,
                    c.accent,
                    ca,
                    anchor_side=c.anchor_side,
                    title_size=24 if aspect == "16:9" else 27,
                    sub_size=18 if aspect == "16:9" else 21,
                )
        return frame

    print(f"Rendering procedural widget zoom-out opening ({aspect})...")
    encode_frames_to_mp4(CLIPS_DIR / f"clip_01a_zoomout_{tag}.mp4", W, H, int(round(dur_a * FPS)), frame_a)
    encode_frames_to_mp4(CLIPS_DIR / f"clip_01b_zoomout_{tag}.mp4", W, H, int(round(dur_b * FPS)), frame_b)


def main() -> int:
    parser = argparse.ArgumentParser(description="Render Weather Widget opening zoom-out with animated arrows.")
    parser.add_argument("--aspect", choices=("16:9", "9:16", "both"), default="16:9")
    args = parser.parse_args()
    aspects = ("16:9", "9:16") if args.aspect == "both" else (args.aspect,)
    for asp in aspects:
        render_aspect(asp)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
