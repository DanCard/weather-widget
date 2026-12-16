#!/usr/bin/env python3
"""Shared video production helpers for Weather Analyzer Widget explainer videos.

Provides:
  - FFmpeg / ffprobe subprocess helpers and timestamped archive rotation
  - Watermark rules (20% drifting "© Daniel Cardenas" on clips, 50% static closing credit)
  - Sleek dark-slate radial gradient backdrops (16:9 and 9:16)
  - Pixel-style phone bezel overlay generator for crisp 1080x2400 emulator footage
  - Smoothly animated Pillow callout cards, arrows, target dots, and pulsing tap ripples
"""

from __future__ import annotations

from datetime import datetime
import json
import math
from pathlib import Path
import re
import shutil
import subprocess
from typing import Iterable

import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageFont

VIDEO_DIR = Path(__file__).resolve().parent.parent
CLIPS_DIR = VIDEO_DIR / "clips"
AUDIO_DIR = VIDEO_DIR / "audio"
OUT_DIR = VIDEO_DIR / "out"

FPS = 30
AUDIO_RATE = 48000

FONT_DIR = Path("/usr/share/fonts/truetype/noto")
FONT_FALLBACK = "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"
FONT_FALLBACK_BOLD = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"

WATERMARK_TEXT = "\u00a9 Daniel Cardenas"
WATERMARK_OPACITY = 0.20
WATERMARK_PATH_SECONDS = 24.0

WATERMARK_PATHS = [
    (0.66, 0.95, 0.96, 0.95),
    (0.95, 0.05, 0.60, 0.05),
    (0.04, 0.05, 0.38, 0.05),
    (0.96, 0.24, 0.96, 0.76),
    (0.03, 0.72, 0.03, 0.22),
    (0.92, 0.94, 0.64, 0.84),
    (0.08, 0.12, 0.30, 0.24),
    (0.52, 0.04, 0.88, 0.10),
]

# Palette tuned to Weather Analyzer Widget's dark theme & accent hues
ACCENT_GOLD = (255, 214, 58)
ACCENT_CORAL = (255, 92, 118)
ACCENT_CYAN = (90, 200, 250)
ACCENT_MINT = (78, 224, 168)
ACCENT_AMBER = (255, 165, 64)
ACCENT_VIOLET = (176, 148, 255)


def font_path(weight: str = "Regular") -> str:
    candidate = FONT_DIR / f"NotoSans-{weight}.ttf"
    if candidate.exists():
        return str(candidate)
    if weight in ("Bold", "SemiBold"):
        return FONT_FALLBACK_BOLD
    return FONT_FALLBACK


def load_font(size: int, weight: str = "Regular") -> ImageFont.FreeTypeFont:
    return ImageFont.truetype(font_path(weight), size)


def ease_out_cubic(t: float) -> float:
    t = max(0.0, min(1.0, t))
    return 1.0 - (1.0 - t) ** 3


def ease_in_out_cubic(t: float) -> float:
    t = max(0.0, min(1.0, t))
    if t < 0.5:
        return 4.0 * t * t * t
    return 1.0 - ((-2.0 * t + 2.0) ** 3) / 2.0


def fade_envelope(t: float, start: float, end: float, fade_in: float = 0.35, fade_out: float = 0.30) -> float:
    if t < start or t > end:
        return 0.0
    a_in = 1.0 if fade_in <= 0 else min(1.0, (t - start) / fade_in)
    a_out = 1.0 if fade_out <= 0 else min(1.0, (end - t) / fade_out)
    return max(0.0, min(a_in, a_out))


def run_ffmpeg(cmd: list[str]) -> None:
    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if proc.returncode != 0:
        raise RuntimeError(f"ffmpeg failed:\n{' '.join(cmd)}\n\n{proc.stderr[-1800:]}")


def probe_duration(path: Path) -> float | None:
    proc = subprocess.run(
        [
            "ffprobe", "-v", "error",
            "-show_entries", "format=duration",
            "-of", "default=noprint_wrappers=1:nokey=1",
            str(path),
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    if proc.returncode != 0 or not proc.stdout.strip():
        return None
    try:
        return float(proc.stdout.strip())
    except ValueError:
        return None


def probe_video_info(path: Path) -> dict[str, str]:
    proc = subprocess.run(
        [
            "ffprobe", "-v", "error",
            "-show_entries", "stream=codec_type,codec_name,width,height,r_frame_rate,pix_fmt,sample_rate,channels:format=duration,size",
            "-of", "default=noprint_wrappers=0",
            str(path),
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        check=True,
    )
    info: dict[str, str] = {}
    section = "stream0"
    idx = 0
    for line in proc.stdout.splitlines():
        if line == "[STREAM]":
            section = f"stream{idx}"
            idx += 1
        elif line == "[FORMAT]":
            section = "format"
        elif "=" in line:
            k, v = line.split("=", 1)
            info[f"{section}.{k}"] = v
    return info


def has_audio_stream(path: Path) -> bool:
    proc = subprocess.run(
        [
            "ffprobe", "-v", "error",
            "-select_streams", "a",
            "-show_entries", "stream=codec_type",
            "-of", "csv=p=0",
            str(path),
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    return proc.returncode == 0 and bool(proc.stdout.strip())


def archive_matching(directory: Path, pattern: str) -> list[Path]:
    """Move existing files matching pattern into directory/archive/."""
    archive_dir = directory / "archive"
    moved: list[Path] = []
    for p in sorted(directory.glob(pattern)):
        if p.is_file():
            archive_dir.mkdir(parents=True, exist_ok=True)
            dest = archive_dir / p.name
            if dest.exists():
                stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
                dest = archive_dir / f"{p.stem}-{stamp}{p.suffix}"
            shutil.move(str(p), str(dest))
            moved.append(dest)
    return moved


def timestamped_output(prefix: str, ext: str = ".mp4") -> Path:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    archive_matching(OUT_DIR, f"{prefix}-*{ext}")
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    return OUT_DIR / f"{prefix}-{stamp}{ext}"


def build_watermark_filter(
    tmp_dir: Path,
    tag: str,
    shot_index: int,
    text: str = WATERMARK_TEXT,
    opacity: float = WATERMARK_OPACITY,
    path: tuple[float, float, float, float] | None = None,
    fontsize: int = 20,
) -> str:
    if path is not None:
        x0, y0, x1, y1 = path
    else:
        x0, y0, x1, y1 = WATERMARK_PATHS[(shot_index * 3) % len(WATERMARK_PATHS)]
    wm_file = tmp_dir / f"{tag}_wm.txt"
    wm_file.write_text(text, encoding="utf-8")
    d = WATERMARK_PATH_SECONDS
    return (
        f"drawtext=fontfile='{font_path('Light')}':textfile='{wm_file}':"
        f"fontcolor=white@{opacity:.2f}:fontsize={fontsize}:shadowcolor=black@0.65:shadowx=1:shadowy=1:"
        f"x=(w-tw)*({x0}+({x1}-{x0})*t/{d:.3f}):y=(h-th)*({y0}+({y1}-{y0})*t/{d:.3f})"
    )


def make_gradient_bg(width: int, height: int, glow_center: tuple[float, float] = (0.35, 0.42)) -> Image.Image:
    """Create a sleek deep-slate / twilight-blue radial gradient backdrop (RGBA)."""
    yy, xx = np.mgrid[0:height, 0:width].astype(np.float32)
    nx = xx / max(width - 1, 1)
    ny = yy / max(height - 1, 1)

    gx, gy = glow_center
    dist = np.sqrt(((nx - gx) * 1.15) ** 2 + ((ny - gy) * 1.0) ** 2)
    glow = np.exp(-(dist ** 2) * 2.4)

    # Secondary warm subtle glow opposite corner
    dist2 = np.sqrt(((nx - (1.0 - gx)) * 1.1) ** 2 + ((ny - 0.78) * 1.0) ** 2)
    glow2 = np.exp(-(dist2 ** 2) * 3.0)

    r = np.clip(11.0 + 18.0 * glow + 14.0 * glow2, 0, 255)
    g = np.clip(16.0 + 30.0 * glow + 12.0 * glow2, 0, 255)
    b = np.clip(28.0 + 52.0 * glow + 18.0 * glow2, 0, 255)

    # Gentle vignette toward edges
    vig = 1.0 - 0.28 * (((nx - 0.5) * 1.7) ** 2 + ((ny - 0.5) * 1.7) ** 2)
    vig = np.clip(vig, 0.55, 1.0)
    rgb = np.stack([r * vig, g * vig, b * vig], axis=-1).astype(np.uint8)
    alpha = np.full((height, width, 1), 255, dtype=np.uint8)
    return Image.fromarray(np.concatenate([rgb, alpha], axis=-1), mode="RGBA")


def build_phone_bezel_overlay(
    canvas_w: int,
    canvas_h: int,
    screen_x: int,
    screen_y: int,
    screen_w: int,
    screen_h: int,
    bezel_px: int = 16,
    corner_r: int = 44,
    bg_glow: tuple[float, float] = (0.30, 0.45),
) -> tuple[Image.Image, Image.Image]:
    """Return (background_rgba_with_bezel_shadow, top_bezel_mask_rgba) for fast FFmpeg overlay.

    Layering order in FFmpeg:
      1. background (gradient + drop shadow + outer aluminum body)
      2. scaled phone video placed at (screen_x, screen_y) sized (screen_w, screen_h)
      3. top_bezel_mask (transparent rounded screen cutout + crisp inner rim + camera punch-hole)
    """
    bg = make_gradient_bg(canvas_w, canvas_h, glow_center=bg_glow)

    ox0 = screen_x - bezel_px
    oy0 = screen_y - bezel_px
    ox1 = screen_x + screen_w + bezel_px
    oy1 = screen_y + screen_h + bezel_px
    outer_r = corner_r + bezel_px

    # Soft drop shadow behind phone
    shadow = Image.new("RGBA", (canvas_w, canvas_h), (0, 0, 0, 0))
    sd = ImageDraw.Draw(shadow)
    sd.rounded_rectangle([ox0 + 6, oy0 + 18, ox1 + 14, oy1 + 30], radius=outer_r + 8, fill=(0, 0, 0, 185))
    shadow = shadow.filter(ImageFilter.GaussianBlur(radius=28))
    bg = Image.alpha_composite(bg, shadow)

    # Outer metallic rim + dark chassis behind screen
    body = Image.new("RGBA", (canvas_w, canvas_h), (0, 0, 0, 0))
    bd = ImageDraw.Draw(body)
    bd.rounded_rectangle([ox0 - 3, oy0 - 3, ox1 + 3, oy1 + 3], radius=outer_r + 3, fill=(84, 96, 114, 255))
    bd.rounded_rectangle([ox0, oy0, ox1, oy1], radius=outer_r, fill=(14, 16, 22, 255))
    # Side power/volume hardware buttons on right edge
    btn_x0 = ox1 + 2
    btn_x1 = ox1 + 6
    bd.rounded_rectangle([btn_x0, oy0 + int(screen_h * 0.22), btn_x1, oy0 + int(screen_h * 0.30)], radius=2, fill=(95, 108, 126, 255))
    bd.rounded_rectangle([btn_x0, oy0 + int(screen_h * 0.34), btn_x1, oy0 + int(screen_h * 0.47)], radius=2, fill=(95, 108, 126, 255))
    bg = Image.alpha_composite(bg, body)

    # Top bezel frame: opaque outside the rounded screen cutout so video corners clip cleanly!
    top_frame = Image.new("RGBA", (canvas_w, canvas_h), (0, 0, 0, 0))
    # Draw bezel region on a mask
    bezel_layer = Image.new("RGBA", (canvas_w, canvas_h), (0, 0, 0, 0))
    td = ImageDraw.Draw(bezel_layer)
    td.rounded_rectangle([ox0, oy0, ox1, oy1], radius=outer_r, fill=(14, 16, 22, 255))
    # Cut out the rounded screen interior
    cutout_mask = Image.new("L", (canvas_w, canvas_h), 255)
    cd = ImageDraw.Draw(cutout_mask)
    cd.rounded_rectangle([screen_x, screen_y, screen_x + screen_w, screen_y + screen_h], radius=corner_r, fill=0)
    bezel_alpha = bezel_layer.getchannel("A")
    combined_alpha = Image.fromarray(
        np.minimum(np.array(bezel_alpha), np.array(cutout_mask)), mode="L"
    )
    bezel_layer.putalpha(combined_alpha)
    top_frame = Image.alpha_composite(top_frame, bezel_layer)

    # Subtle inner glass highlight & metallic outer outline + Pixel camera punch-hole
    rim = Image.new("RGBA", (canvas_w, canvas_h), (0, 0, 0, 0))
    rd = ImageDraw.Draw(rim)
    rd.rounded_rectangle([ox0 - 2, oy0 - 2, ox1 + 2, oy1 + 2], radius=outer_r + 2, outline=(120, 136, 158, 190), width=2)
    rd.rounded_rectangle([screen_x, screen_y, screen_x + screen_w, screen_y + screen_h], radius=corner_r, outline=(255, 255, 255, 34), width=2)
    # Tiny centered top camera punch-hole inside status bar
    cam_r = max(6, int(screen_w * 0.015))
    cam_cx = screen_x + screen_w // 2
    cam_cy = screen_y + int(screen_h * 0.019)
    rd.ellipse([cam_cx - cam_r, cam_cy - cam_r, cam_cx + cam_r, cam_cy + cam_r], fill=(8, 10, 14, 235), outline=(42, 48, 60, 180), width=1)
    top_frame = Image.alpha_composite(top_frame, rim)

    return bg, top_frame


def wrap_text(draw: ImageDraw.ImageDraw, text: str, font: ImageFont.FreeTypeFont, max_w: int) -> list[str]:
    words = text.split()
    lines: list[str] = []
    cur = ""
    for w in words:
        cand = f"{cur} {w}".strip()
        bbox = draw.textbbox((0, 0), cand, font=font)
        if bbox[2] - bbox[0] <= max_w or not cur:
            cur = cand
        else:
            lines.append(cur)
            cur = w
    if cur:
        lines.append(cur)
    return lines


def draw_callout_card_and_arrow(
    canvas: Image.Image,
    card_box: tuple[int, int, int, int],
    target_xy: tuple[float, float],
    title: str,
    subtitle: str,
    accent: tuple[int, int, int],
    alpha: float,
    anchor_side: str = "auto",
    elbow: bool = True,
    title_size: int = 25,
    sub_size: int = 19,
) -> Image.Image:
    """Alpha-composite a glass callout badge + crisp leader arrow pointing to target_xy."""
    if alpha <= 0.005:
        return canvas
    a = max(0.0, min(1.0, alpha))
    overlay = Image.new("RGBA", canvas.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(overlay)

    x0, y0, x1, y1 = card_box
    cx = (x0 + x1) / 2.0
    cy = (y0 + y1) / 2.0
    tx, ty = target_xy

    # Choose arrow start edge on the callout card
    if anchor_side == "auto":
        dx = tx - cx
        dy = ty - cy
        if abs(dx) > abs(dy) * 1.1:
            anchor_side = "right" if dx > 0 else "left"
        else:
            anchor_side = "bottom" if dy > 0 else "top"

    if anchor_side == "right":
        sx, sy = float(x1), cy
    elif anchor_side == "left":
        sx, sy = float(x0), cy
    elif anchor_side == "bottom":
        sx, sy = cx, float(y1)
    else:
        sx, sy = cx, float(y0)

    # Slight pull-back from exact target so target ring sits cleanly on feature
    vec_x = tx - sx
    vec_y = ty - sy
    dist = math.hypot(vec_x, vec_y) or 1.0

    # Leader polyline (optional sleek horizontal/vertical elbow)
    if elbow and anchor_side in ("left", "right") and abs(ty - sy) > 26:
        mid_x = sx + (tx - sx) * 0.42
        pts = [(sx, sy), (mid_x, sy), (tx, ty)]
        last_dx, last_dy = tx - mid_x, ty - sy
    elif elbow and anchor_side in ("top", "bottom") and abs(tx - sx) > 26:
        mid_y = sy + (ty - sy) * 0.45
        pts = [(sx, sy), (sx, mid_y), (tx, ty)]
        last_dx, last_dy = tx - sx, ty - mid_y
    else:
        pts = [(sx, sy), (tx, ty)]
        last_dx, last_dy = vec_x, vec_y

    ld = math.hypot(last_dx, last_dy) or 1.0
    ux, uy = last_dx / ld, last_dy / ld
    # Shorten line endpoint slightly so arrowhead tip hits edge of target ring cleanly
    ring_r = 9.0
    tip_x = tx - ux * (ring_r + 2.0)
    tip_y = ty - uy * (ring_r + 2.0)
    pts_line = pts[:-1] + [(tip_x - ux * 10.0, tip_y - uy * 10.0)]

    # Soft dark halo under arrow for readability over bright graph bars
    line_halo = (8, 12, 20, int(195 * a))
    line_col = (*accent, int(245 * a))
    d.line(pts_line, fill=line_halo, width=8, joint="curve")
    d.line(pts_line, fill=line_col, width=4, joint="curve")

    # Filled crisp arrowhead
    head_len = 16.0
    head_w = 8.5
    px, py = -uy, ux
    tri = [
        (tip_x, tip_y),
        (tip_x - ux * head_len + px * head_w, tip_y - uy * head_len + py * head_w),
        (tip_x - ux * head_len - px * head_w, tip_y - uy * head_len - py * head_w),
    ]
    d.polygon(tri, fill=line_col)

    # Target highlight ring + center dot
    d.ellipse(
        [tx - ring_r - 3, ty - ring_r - 3, tx + ring_r + 3, ty + ring_r + 3],
        outline=(8, 12, 20, int(180 * a)),
        width=4,
    )
    d.ellipse(
        [tx - ring_r, ty - ring_r, tx + ring_r, ty + ring_r],
        outline=(*accent, int(250 * a)),
        width=3,
    )
    d.ellipse([tx - 3.5, ty - 3.5, tx + 3.5, ty + 3.5], fill=(*accent, int(255 * a)))

    # Card drop shadow
    d.rounded_rectangle([x0 + 4, y0 + 6, x1 + 4, y1 + 8], radius=16, fill=(0, 0, 0, int(130 * a)))
    # Glass card body
    d.rounded_rectangle(
        [x0, y0, x1, y1],
        radius=16,
        fill=(18, 25, 38, int(228 * a)),
        outline=(*accent, int(185 * a)),
        width=2,
    )
    # Left accent bar
    d.rounded_rectangle([x0 + 10, y0 + 14, x0 + 16, y1 - 14], radius=3, fill=(*accent, int(245 * a)))

    f_title = load_font(title_size, "Bold")
    f_sub = load_font(sub_size, "Regular")
    text_x = x0 + 28
    max_tw = (x1 - x0) - 42

    t_lines = wrap_text(d, title, f_title, max_tw)
    s_lines = wrap_text(d, subtitle, f_sub, max_tw) if subtitle else []

    ty_cur = y0 + 14
    for tl in t_lines:
        d.text((text_x, ty_cur), tl, font=f_title, fill=(248, 251, 255, int(255 * a)))
        ty_cur += title_size + 5
    ty_cur += 3
    for sl in s_lines:
        d.text((text_x, ty_cur), sl, font=f_sub, fill=(198, 212, 230, int(240 * a)))
        ty_cur += sub_size + 5

    return Image.alpha_composite(canvas, overlay)


def load_word_timings() -> dict[str, dict]:
    p = AUDIO_DIR / "word_timings.json"
    if not p.exists():
        return {}
    return json.loads(p.read_text(encoding="utf-8"))


def find_phrase_time(
    timings: dict[str, dict],
    vo_name: str,
    phrase: str,
    vo_delay: float = 0.35,
    fallback: float = 1.0,
    occurrence: int = 1,
) -> float:
    """Return exact video timestamp (including vo_delay) when `phrase` starts in `vo_name`."""
    entry = timings.get(vo_name)
    if not entry or not entry.get("words"):
        return fallback
    norm = lambda s: re.sub(r"[^a-z0-9]+", "", s.lower())
    target = [norm(tok) for tok in phrase.split() if norm(tok)]
    if not target:
        return fallback
    words = entry["words"]
    norm_words = [norm(w["w"]) for w in words]
    found = 0
    for i in range(len(norm_words) - len(target) + 1):
        if norm_words[i : i + len(target)] == target:
            found += 1
            if found == occurrence:
                return round(vo_delay + float(words[i]["t"]), 3)
    # Fallback: match first target word
    for i, nw in enumerate(norm_words):
        if nw == target[0]:
            return round(vo_delay + float(words[i]["t"]), 3)
    return fallback


def draw_phone_pointer(
    canvas: Image.Image,
    target_xy: tuple[float, float] | None,
    label_center: tuple[float, float],
    text: str,
    accent: tuple[int, int, int] = ACCENT_CYAN,
    alpha: float = 1.0,
    box_rect: tuple[float, float, float, float] | None = None,
) -> Image.Image:
    """Draw a high-contrast pointing arrow + glass pill (and optional glowing highlight box) on a phone frame."""
    if alpha <= 0.01:
        return canvas
    a = max(0.0, min(1.0, alpha))
    overlay = Image.new("RGBA", canvas.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(overlay)

    # Optional glowing highlight rectangle around a UI section/card
    if box_rect is not None:
        bx0, by0, bx1, by1 = box_rect
        d.rounded_rectangle([bx0 - 3, by0 - 3, bx1 + 3, by1 + 3], radius=18, outline=(0, 0, 0, int(160 * a)), width=8)
        d.rounded_rectangle([bx0, by0, bx1, by1], radius=16, outline=(*accent, int(245 * a)), width=4)

    f_lbl = load_font(30, "Bold")
    bb = d.textbbox((0, 0), text, font=f_lbl)
    tw, th = bb[2] - bb[0], bb[3] - bb[1]
    pw, ph = tw + 34, th + 22
    lx = max(20, min(canvas.width - pw - 20, int(round(label_center[0] - pw / 2))))
    ly = max(20, min(canvas.height - ph - 20, int(round(label_center[1] - ph / 2))))
    l_cx = lx + pw / 2.0
    l_cy = ly + ph / 2.0

    # Arrow from pill edge to target_xy
    if target_xy is not None:
        tx, ty = target_xy
        # Pick closest top/bottom edge on pill
        sx = l_cx
        sy = float(ly) if ty < l_cy else float(ly + ph)
        dx, dy = tx - sx, ty - sy
        dist = math.hypot(dx, dy) or 1.0
        ux, uy = dx / dist, dy / dist
        ring_r = 12.0
        tip_x = tx - ux * (ring_r + 3.0)
        tip_y = ty - uy * (ring_r + 3.0)
        line_end_x = tip_x - ux * 12.0
        line_end_y = tip_y - uy * 12.0

        d.line([(sx, sy), (line_end_x, line_end_y)], fill=(0, 0, 0, int(185 * a)), width=10)
        d.line([(sx, sy), (line_end_x, line_end_y)], fill=(*accent, int(250 * a)), width=5)

        # Arrowhead
        head_len = 18.0
        head_w = 10.0
        px, py = -uy, ux
        tri = [
            (tip_x, tip_y),
            (tip_x - ux * head_len + px * head_w, tip_y - uy * head_len + py * head_w),
            (tip_x - ux * head_len - px * head_w, tip_y - uy * head_len - py * head_w),
        ]
        d.polygon(tri, fill=(*accent, int(255 * a)))

        # Glowing target ring
        d.ellipse([tx - ring_r - 3, ty - ring_r - 3, tx + ring_r + 3, ty + ring_r + 3], outline=(0, 0, 0, int(190 * a)), width=5)
        d.ellipse([tx - ring_r, ty - ring_r, tx + ring_r, ty + ring_r], outline=(*accent, int(255 * a)), width=4)
        d.ellipse([tx - 4, ty - 4, tx + 4, ty + 4], fill=(255, 255, 255, int(255 * a)))

    # Pill badge
    d.rounded_rectangle([lx + 3, ly + 5, lx + pw + 3, ly + ph + 5], radius=ph // 2, fill=(0, 0, 0, int(145 * a)))
    d.rounded_rectangle(
        [lx, ly, lx + pw, ly + ph],
        radius=ph // 2,
        fill=(14, 21, 34, int(240 * a)),
        outline=(*accent, int(245 * a)),
        width=3,
    )
    d.text((lx + 17, ly + 8), text, font=f_lbl, fill=(250, 252, 255, int(255 * a)))
    return Image.alpha_composite(canvas, overlay)


def draw_tap_animation(
    canvas: Image.Image,
    xy: tuple[float, float],
    t_rel: float,
    accent: tuple[int, int, int] = ACCENT_CYAN,
    label: str = "",
) -> Image.Image:
    """Render an unmistakable animated touch press + expanding double ripple at `xy`.

    t_rel is seconds relative to tap impact:
      -0.32 ..  0.00 : glowing fingertip indicator glides/fades onto target
       0.00 .. +0.16 : tactile press compression + bright white contact flash
      +0.04 .. +0.74 : expanding concentric accent & white ripples
    """
    if t_rel < -0.34 or t_rel > 0.76:
        return canvas

    overlay = Image.new("RGBA", canvas.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(overlay)
    x, y = xy

    # 1. Target fingertip press disc (-0.32 .. +0.28)
    if -0.32 <= t_rel <= 0.30:
        if t_rel < 0.0:
            p = ease_out_cubic((t_rel + 0.32) / 0.32)
            a_disc = p
            r_disc = 42.0 - 10.0 * p  # settles to 32px
            y_off = (1.0 - p) * 28.0   # subtle upward glide onto target
            flash = 0.0
        elif t_rel <= 0.14:
            p = t_rel / 0.14
            a_disc = 1.0
            r_disc = 32.0 - 11.0 * math.sin(p * math.pi)  # tactile squish down to 21px!
            y_off = 0.0
            flash = math.sin(p * math.pi)
        else:
            p = (t_rel - 0.14) / 0.16
            a_disc = max(0.0, 1.0 - p)
            r_disc = 30.0 + 6.0 * p
            y_off = 0.0
            flash = 0.0

        cy = y + y_off
        # Dark outer contrast halo so tap stands out on BOTH dark and light UI
        d.ellipse(
            [x - r_disc - 8, cy - r_disc - 8, x + r_disc + 8, cy + r_disc + 8],
            fill=(0, 0, 0, int(115 * a_disc)),
        )
        # Translucent accent fingertip circle
        d.ellipse(
            [x - r_disc, cy - r_disc, x + r_disc, cy + r_disc],
            fill=(*accent, int((135 + 100 * flash) * a_disc)),
            outline=(255, 255, 255, int(245 * a_disc)),
            width=5,
        )
        # Bright inner core dot
        r_core = 10.0 + 7.0 * flash
        d.ellipse(
            [x - r_core, cy - r_core, x + r_core, cy + r_core],
            fill=(255, 255, 255, int(240 * a_disc)),
        )

    # 2. Expanding double ripples (+0.02 .. +0.74)
    if 0.02 <= t_rel <= 0.74:
        p1 = (t_rel - 0.02) / 0.72
        e1 = ease_out_cubic(p1)
        a1 = max(0.0, 1.0 - p1)
        r1 = 24.0 + 92.0 * e1
        w1 = max(2, int(round(7 * (1.0 - 0.6 * p1))))
        d.ellipse([x - r1 - 2, y - r1 - 2, x + r1 + 2, y + r1 + 2], outline=(0, 0, 0, int(140 * a1)), width=w1 + 4)
        d.ellipse([x - r1, y - r1, x + r1, y + r1], outline=(*accent, int(250 * a1)), width=w1)

        if t_rel >= 0.12:
            p2 = (t_rel - 0.12) / 0.62
            e2 = ease_out_cubic(p2)
            a2 = max(0.0, 1.0 - p2)
            r2 = 20.0 + 68.0 * e2
            d.ellipse([x - r2, y - r2, x + r2, y + r2], outline=(255, 255, 255, int(220 * a2)), width=max(2, int(round(5 * a2))))

    # 3. Optional crisp floating micro-pill ("Tap Today", "Tap NWS", etc.) that stays clear of edges
    if label and -0.28 <= t_rel <= 0.65:
        if t_rel < -0.10:
            a_lbl = (t_rel + 0.28) / 0.18
        elif t_rel > 0.45:
            a_lbl = (0.65 - t_rel) / 0.20
        else:
            a_lbl = 1.0
        a_lbl = max(0.0, min(1.0, a_lbl))
        f_lbl = load_font(34, "Bold")
        bb = d.textbbox((0, 0), label, font=f_lbl)
        tw, th = bb[2] - bb[0], bb[3] - bb[1]
        pw, ph = tw + 36, th + 22
        # Place pill cleanly below the tap (or above if near bottom of screen)
        px = max(28, min(canvas.width - pw - 28, int(round(x - pw / 2))))
        py = int(round(y + 68)) if y < canvas.height - 220 else int(round(y - ph - 68))
        d.rounded_rectangle(
            [px, py, px + pw, py + ph],
            radius=ph // 2,
            fill=(14, 20, 32, int(235 * a_lbl)),
            outline=(*accent, int(235 * a_lbl)),
            width=3,
        )
        d.text((px + 18, py + 8), label, font=f_lbl, fill=(250, 252, 255, int(255 * a_lbl)))

    return Image.alpha_composite(canvas, overlay)


def draw_tap_ripple(canvas: Image.Image, xy: tuple[float, float], progress: float, accent: tuple[int, int, int] = ACCENT_CYAN) -> Image.Image:
    """Draw an expanding animated touch ripple on top of a screen tap (progress in 0..1)."""
    if progress <= 0.0 or progress >= 1.0:
        return canvas
    overlay = Image.new("RGBA", canvas.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(overlay)
    x, y = xy
    p = ease_out_cubic(progress)
    a = 1.0 - progress
    r_outer = 14.0 + 44.0 * p
    r_inner = 10.0 + 18.0 * p
    d.ellipse([x - r_outer, y - r_outer, x + r_outer, y + r_outer], outline=(*accent, int(235 * a)), width=4)
    d.ellipse([x - r_inner, y - r_inner, x + r_inner, y + r_inner], fill=(*accent, int(95 * a)), outline=(255, 255, 255, int(210 * a)), width=2)
    return Image.alpha_composite(canvas, overlay)


def render_side_panel_png(
    out_path: Path,
    canvas_w: int,
    canvas_h: int,
    panel_x: int,
    panel_y: int,
    panel_w: int,
    chapter_tag: str,
    title: str,
    bullets: Iterable[str],
    accent: tuple[int, int, int] = ACCENT_CYAN,
    footer_tip: str = "",
) -> Path:
    """Render a transparent full-canvas PNG containing an editorial right-side explanation panel (16:9)."""
    img = Image.new("RGBA", (canvas_w, canvas_h), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)

    f_tag = load_font(22, "Bold")
    f_title = load_font(48, "Bold")
    f_bullet = load_font(28, "Regular")
    f_tip = load_font(22, "SemiBold")

    y = panel_y
    # Chapter pill
    tb = d.textbbox((0, 0), chapter_tag, font=f_tag)
    pill_w = (tb[2] - tb[0]) + 34
    pill_h = 40
    d.rounded_rectangle([panel_x, y, panel_x + pill_w, y + pill_h], radius=20, fill=(*accent, 42), outline=(*accent, 210), width=2)
    d.text((panel_x + 17, y + 6), chapter_tag, font=f_tag, fill=(*accent, 255))
    y += pill_h + 26

    # Main Title
    for tl in wrap_text(d, title, f_title, panel_w):
        d.text((panel_x, y), tl, font=f_title, fill=(248, 251, 255, 255))
        y += 58

    # Accent divider line
    y += 14
    d.rounded_rectangle([panel_x, y, panel_x + 120, y + 5], radius=3, fill=(*accent, 235))
    y += 38

    # Bullet items inside subtle dark glass cards
    for b in bullets:
        b_lines = wrap_text(d, b, f_bullet, panel_w - 64)
        card_h = max(68, 28 + len(b_lines) * 38)
        d.rounded_rectangle(
            [panel_x, y, panel_x + panel_w, y + card_h],
            radius=16,
            fill=(20, 28, 44, 210),
            outline=(255, 255, 255, 28),
            width=1,
        )
        # Bullet accent dot
        d.ellipse([panel_x + 22, y + 26, panel_x + 36, y + 40], fill=(*accent, 245))
        by = y + 16
        for bl in b_lines:
            d.text((panel_x + 52, by), bl, font=f_bullet, fill=(224, 234, 246, 255))
            by += 38
        y += card_h + 18

    if footer_tip:
        y += 12
        tip_lines = wrap_text(d, footer_tip, f_tip, panel_w - 36)
        th = 22 + len(tip_lines) * 30
        d.rounded_rectangle(
            [panel_x, y, panel_x + panel_w, y + th],
            radius=14,
            fill=(*accent, 28),
            outline=(*accent, 140),
            width=1,
        )
        ty = y + 11
        for tl in tip_lines:
            d.text((panel_x + 18, ty), tl, font=f_tip, fill=(235, 244, 255, 245))
            ty += 30

    out_path.parent.mkdir(parents=True, exist_ok=True)
    img.save(out_path)
    return out_path


def render_vertical_overlay_png(
    out_path: Path,
    canvas_w: int,
    canvas_h: int,
    chapter_tag: str,
    title: str,
    subtitle: str,
    accent: tuple[int, int, int] = ACCENT_CYAN,
) -> Path:
    """Render a transparent 1080x1920 PNG with a sleek top title banner & bottom tip pill (9:16)."""
    img = Image.new("RGBA", (canvas_w, canvas_h), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)

    f_tag = load_font(22, "Bold")
    f_title = load_font(40, "Bold")
    f_sub = load_font(25, "Medium")

    # Top header banner (keeps clear of phone screen starting around y=240)
    margin = 44
    tb = d.textbbox((0, 0), chapter_tag, font=f_tag)
    pill_w = (tb[2] - tb[0]) + 32
    d.rounded_rectangle([margin, 36, margin + pill_w, 74], radius=18, fill=(*accent, 45), outline=(*accent, 215), width=2)
    d.text((margin + 16, 42), chapter_tag, font=f_tag, fill=(*accent, 255))

    y = 88
    for tl in wrap_text(d, title, f_title, canvas_w - margin * 2)[:2]:
        d.text((margin, y), tl, font=f_title, fill=(248, 251, 255, 255))
        y += 48

    # Bottom caption pill (sits cleanly below phone bezel around y=1720..1860)
    if subtitle:
        sub_lines = wrap_text(d, subtitle, f_sub, canvas_w - margin * 2 - 48)[:2]
        box_h = 26 + len(sub_lines) * 34
        by0 = canvas_h - box_h - 54
        d.rounded_rectangle(
            [margin, by0, canvas_w - margin, by0 + box_h],
            radius=18,
            fill=(18, 26, 40, 232),
            outline=(*accent, 180),
            width=2,
        )
        d.rounded_rectangle([margin + 10, by0 + 14, margin + 16, by0 + box_h - 14], radius=3, fill=(*accent, 245))
        sy = by0 + 13
        for sl in sub_lines:
            d.text((margin + 32, sy), sl, font=f_sub, fill=(230, 240, 252, 255))
            sy += 34

    out_path.parent.mkdir(parents=True, exist_ok=True)
    img.save(out_path)
    return out_path
