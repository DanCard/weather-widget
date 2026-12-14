#!/usr/bin/env python3
"""Capture crisp atomic screen states (PNG) and smooth motion loops (MP4) from Medium_Phone_API_36.

Used by render_synced_shots.py to assemble 100% word-synchronized, 30fps CFR phone walkthroughs
with animated tap ripples right when the narration says "Tap ...".

Strictly non-destructive: only screencap, screenrecord, uiautomator dump, and input events.

Usage:
  python3 video/scripts/capture_scenes.py
"""

from __future__ import annotations

import argparse
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET

from PIL import Image

from capture_emulator import (
    ADB,
    DEFAULT_SERIAL,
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
    WIDGET_BOX,
    adb,
    ensure_widget_visible,
    find_node_center,
    keyevent,
    reset_to_daily_home,
    swipe,
    tap,
)
from video_lib import CLIPS_DIR

SCENES_DIR = CLIPS_DIR / "scenes"


def screencap(serial: str, name: str) -> Path:
    SCENES_DIR.mkdir(parents=True, exist_ok=True)
    out = SCENES_DIR / name
    raw = subprocess.run([ADB, "-s", serial, "exec-out", "screencap", "-p"], stdout=subprocess.PIPE, check=True).stdout
    out.write_bytes(raw)
    print(f"  [PNG] {name}")
    return out


def record_motion(serial: str, name: str, actions_fn, max_s: int = 12) -> Path:
    SCENES_DIR.mkdir(parents=True, exist_ok=True)
    remote = f"/sdcard/scene_{name}"
    local = SCENES_DIR / name
    adb(serial, "shell", "rm", "-f", remote, check=False)
    rec = subprocess.Popen(
        [ADB, "-s", serial, "shell", "screenrecord", "--bit-rate", "12000000", "--time-limit", str(max_s), remote],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    time.sleep(0.55)
    try:
        actions_fn()
    finally:
        adb(serial, "shell", "pkill", "-2", "screenrecord", check=False)
        try:
            rec.wait(timeout=6)
        except subprocess.TimeoutExpired:
            rec.kill()
        time.sleep(0.6)
    adb(serial, "pull", remote, str(local))
    adb(serial, "shell", "rm", "-f", remote, check=False)
    print(f"  [MP4] {name} ({local.stat().st_size / (1024 * 1024):.2f} MB)")
    return local


def main() -> int:
    parser = argparse.ArgumentParser(description="Capture atomic screens & motion loops for synced video.")
    parser.add_argument("--serial", default=DEFAULT_SERIAL)
    args = parser.parse_args()
    serial = args.serial

    print("=== 1. Daily Today (NWS) + Widget Crop ===")
    reset_to_daily_home(serial, want_nws=True)
    time.sleep(1.0)
    home_png = screencap(serial, "s_daily_today_nws.png")
    im = Image.open(home_png).convert("RGBA")
    im.save(CLIPS_DIR / "widget_home.png")
    im.crop(WIDGET_BOX).save(CLIPS_DIR / "widget_crop.png")
    print("  Updated widget_home.png and widget_crop.png")

    print("=== 2. Hourly States (Temp -> Cloud -> Precip) ===")
    tap(serial, TAP_TODAY_TOP)
    time.sleep(2.0)
    screencap(serial, "s_hourly_temp.png")
    tap(serial, TAP_HOURLY_GRAPH)
    time.sleep(1.8)
    screencap(serial, "s_hourly_cloud.png")
    tap(serial, TAP_HOURLY_GRAPH)
    time.sleep(1.8)
    screencap(serial, "s_hourly_precip.png")

    print("=== 3. Radar Live Motion Loop (from Precip) ===")
    tap(serial, TAP_PRECIP_RADAR)
    time.sleep(2.5)
    record_motion(serial, "m_radar_loop.mp4", lambda: time.sleep(6.2), max_s=9)
    reset_to_daily_home(serial, want_nws=True)

    print("=== 4. History Navigation & Source Switching ===")
    tap(serial, TAP_NAV_LEFT)
    time.sleep(1.6)
    screencap(serial, "s_daily_past1.png")
    tap(serial, TAP_NAV_LEFT)
    time.sleep(1.6)
    screencap(serial, "s_daily_past2.png")
    home_xy = find_node_center(serial, "home_touch_zone") or (472, 121)
    tap(serial, home_xy)
    time.sleep(1.6)
    tap(serial, TAP_API_SOURCE)
    time.sleep(2.0)
    screencap(serial, "s_daily_wapi.png")
    tap(serial, TAP_API_SOURCE)
    time.sleep(2.0)
    screencap(serial, "s_daily_meteo.png")
    reset_to_daily_home(serial, want_nws=True)

    print("=== 5. Fullscreen Daily, Hourly, Pan & Explanation Cards ===")
    tap(serial, TAP_DAILY_FULLSCREEN)
    time.sleep(2.0)
    screencap(serial, "s_fs_daily.png")
    tap(serial, TAP_FS_TODAY)
    time.sleep(2.0)
    screencap(serial, "s_fs_hourly.png")

    # Record gentle smooth pan inside Fullscreen Hourly (forward and back)
    def pan_fs():
        time.sleep(0.4)
        swipe(serial, 760, 1250, 420, 1250, 750)
        time.sleep(0.7)
        swipe(serial, 420, 1250, 760, 1250, 750)
        time.sleep(0.6)

    record_motion(serial, "m_fs_pan.mp4", pan_fs, max_s=6)

    # Re-open Fullscreen cleanly on Today so live dot & delta coordinates are exact!
    reset_to_daily_home(serial, want_nws=True)
    tap(serial, TAP_DAILY_FULLSCREEN)
    time.sleep(1.8)
    tap(serial, TAP_FS_TODAY)
    time.sleep(1.8)
    # Tap forecast delta at bottom -> Forecast Delta explanation card!
    tap(serial, TAP_FS_DELTA)
    time.sleep(1.2)
    screencap(serial, "s_fs_delta_card.png")
    # Tap live fetch dot -> Nearby Stations card (try dot center; we verify visually!)
    tap(serial, TAP_FS_NOW_DOT)
    time.sleep(1.2)
    screencap(serial, "s_fs_dot_card.png")
    reset_to_daily_home(serial, want_nws=True)

    print("=== 6. Current Observations (Stations) ===")
    tap(serial, TAP_DAILY_STATIONS)
    time.sleep(2.0)
    screencap(serial, "s_stations_top.png")

    def scroll_stations():
        time.sleep(1.0)
        swipe(serial, 540, 1720, 540, 1120, 900)
        time.sleep(1.8)
        swipe(serial, 540, 1120, 540, 1720, 900)
        time.sleep(1.0)

    record_motion(serial, "m_stations_scroll.mp4", scroll_stations, max_s=8)
    reset_to_daily_home(serial, want_nws=True)

    print("=== 7. Forecast Comparison & 30-Day Accuracy ===")
    tap(serial, TAP_DAILY_ACCURACY)
    time.sleep(2.2)
    screencap(serial, "s_accuracy_top.png")

    def scroll_accuracy():
        time.sleep(0.6)
        swipe(serial, 540, 1920, 540, 680, 900)
        time.sleep(1.8)
        swipe(serial, 540, 1920, 540, 620, 900)
        time.sleep(3.5)

    record_motion(serial, "m_accuracy_scroll.mp4", scroll_accuracy, max_s=10)
    reset_to_daily_home(serial, want_nws=True)

    print("=== 8. Settings ===")
    tap(serial, TAP_SETTINGS)
    time.sleep(1.8)
    screencap(serial, "s_settings_top.png")

    def scroll_settings():
        time.sleep(0.8)
        swipe(serial, 540, 1850, 540, 820, 950)
        time.sleep(2.2)
        swipe(serial, 540, 1750, 540, 950, 900)
        time.sleep(2.2)

    record_motion(serial, "m_settings_scroll.mp4", scroll_settings, max_s=10)
    reset_to_daily_home(serial, want_nws=True)

    print("ALL ATOMIC SCENES CAPTURED!")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
