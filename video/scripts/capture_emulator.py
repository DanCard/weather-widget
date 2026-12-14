#!/usr/bin/env python3
"""Capture crisp live screenshots & screenrecord walkthrough clips from Medium_Phone_API_36.

Strictly non-destructive: uses only adb screencap, screenrecord, uiautomator dump,
and input tap/swipe/keyevent. Never uninstalls or clears app data.

Usage:
  python3 video/scripts/capture_emulator.py
  python3 video/scripts/capture_emulator.py --only clip_04_fullscreen.mp4
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import shutil
import subprocess
import time
import xml.etree.ElementTree as ET

from PIL import Image

from video_lib import CLIPS_DIR, archive_matching

ADB = str(Path.home() / ".Android/Sdk/platform-tools/adb")
DEFAULT_SERIAL = "emulator-5554"

# Verified Medium_Phone_API_36 (1080x2400) widget coordinates
WIDGET_BOX = (67, 94, 1013, 1036)
TAP_TODAY_TOP = (270, 380)       # Upper half of Today (day2) -> Hourly Temp
TAP_TODAY_BOTTOM = (270, 750)    # Lower half of Today (day2) -> Precip/Cloud
TAP_NAV_LEFT = (105, 565)        # '<' Previous days
TAP_NAV_RIGHT = (975, 565)       # '>' Next days
TAP_DAILY_STATIONS = (556, 121)  # Thermometer icon (daily view)
TAP_DAILY_ACCURACY = (640, 121)  # Forecast Comparison icon (daily & hourly)
TAP_DAILY_FULLSCREEN = (724, 121)
TAP_API_SOURCE = (866, 121)      # 'NWS' source cycle
TAP_SETTINGS = (971, 121)        # Gear icon
TAP_HOURLY_HOME = (388, 126)     # Home icon in hourly view
TAP_HOURLY_GRAPH = (556, 126)    # Graph selector in hourly view
TAP_PRECIP_RADAR = (915, 442)    # Radar pill on precipitation graph
TAP_FS_TODAY = (435, 1000)       # Today (Sun 13) highlighted column in Fullscreen Daily
TAP_FS_NOW_DOT = (612, 922)      # Live NOW fetch dot in Fullscreen Hourly
TAP_FS_DELTA = (540, 1938)       # Forecast delta label in Fullscreen Hourly


def adb(serial: str, *args: str, check: bool = True) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [ADB, "-s", serial, *args],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        check=check,
    )


def tap(serial: str, xy: tuple[int, int], events: list[dict] | None = None, t0: float = 0.0, label: str = "") -> None:
    x, y = xy
    if events is not None:
        events.append({"t": round(time.monotonic() - t0, 3), "x": x, "y": y, "label": label})
    adb(serial, "shell", "input", "tap", str(x), str(y))


def swipe(serial: str, x1: int, y1: int, x2: int, y2: int, ms: int = 550) -> None:
    adb(serial, "shell", "input", "swipe", str(x1), str(y1), str(x2), str(y2), str(ms))


def keyevent(serial: str, code: str) -> None:
    adb(serial, "shell", "input", "keyevent", code)


def dump_ui_xml(serial: str) -> ET.Element | None:
    adb(serial, "shell", "uiautomator", "dump", "/sdcard/ui_probe.xml", check=False)
    xml_out = adb(serial, "shell", "cat", "/sdcard/ui_probe.xml", check=False).stdout
    if not xml_out.strip().startswith("<"):
        return None
    try:
        return ET.fromstring(xml_out)
    except ET.ParseError:
        return None


def find_node_center(serial: str, resource_suffix: str, root: ET.Element | None = None) -> tuple[int, int] | None:
    if root is None:
        root = dump_ui_xml(serial)
    if root is None:
        return None
    for n in root.iter("node"):
        rid = n.attrib.get("resource-id", "")
        if rid.endswith(f"/{resource_suffix}"):
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.attrib.get("bounds", ""))
            if m:
                x0, y0, x1, y1 = map(int, m.groups())
                return ((x0 + x1) // 2, (y0 + y1) // 2)
    return None


def get_active_source_from_prefs(serial: str) -> str:
    out = adb(
        serial, "shell", "run-as", "com.weatherwidget",
        "grep", "-h", "weather_api_source", "shared_prefs/weather_prefs.xml", "shared_prefs/widget_state_prefs.xml",
        check=False,
    ).stdout
    m = re.search(r">([A-Z_]+)<", out)
    return m.group(1) if m else ""


def ensure_widget_visible(serial: str) -> ET.Element:
    """Return to launcher page containing Weather Widget (Page 2 on Medium_Phone_API_36)."""
    root = dump_ui_xml(serial)
    if root is not None and find_node_center(serial, "widget_root", root) is not None:
        return root
    # Try Back first (exits Settings / Fullscreen / Accuracy / Radar straight back to Page 2)
    for _ in range(3):
        keyevent(serial, "KEYCODE_BACK")
        time.sleep(0.9)
        root = dump_ui_xml(serial)
        if root is not None and find_node_center(serial, "widget_root", root) is not None:
            return root
    # Fall back to Home + swipe right-to-left to Page 2
    keyevent(serial, "KEYCODE_HOME")
    time.sleep(0.9)
    for _ in range(3):
        root = dump_ui_xml(serial)
        if root is not None and find_node_center(serial, "widget_root", root) is not None:
            return root
        swipe(serial, 900, 1600, 180, 1600, 280)
        time.sleep(0.9)
    raise RuntimeError("Could not find com.weatherwidget:id/widget_root on emulator home screen!")


def reset_to_daily_home(serial: str, want_nws: bool = False) -> None:
    """Safely navigate to launcher page with Weather Widget and reset to Daily Today (NWS)."""
    root = ensure_widget_visible(serial)
    # Tapping home_touch_zone resets hourly/scrolled-back/non-primary-source back to Daily Today + NWS
    for _ in range(2):
        home_xy = find_node_center(serial, "home_touch_zone", root)
        if home_xy is None:
            break
        tap(serial, home_xy)
        time.sleep(1.5)
        root = ensure_widget_visible(serial)
    if want_nws:
        # If non-default source is still active and home icon appeared, tap it; otherwise verify widget_root
        home_xy = find_node_center(serial, "home_touch_zone", root)
        if home_xy is not None:
            tap(serial, home_xy)
            time.sleep(1.5)


def capture_widget_still(serial: str) -> None:
    reset_to_daily_home(serial, want_nws=True)
    time.sleep(1.0)
    home_path = CLIPS_DIR / "widget_home.png"
    crop_path = CLIPS_DIR / "widget_crop.png"
    raw = subprocess.run([ADB, "-s", serial, "exec-out", "screencap", "-p"], stdout=subprocess.PIPE, check=True).stdout
    home_path.write_bytes(raw)
    im = Image.open(home_path).convert("RGBA")
    crop = im.crop(WIDGET_BOX)
    crop.save(crop_path)
    print(f"  Saved widget home ({im.size}) -> {home_path.name} and crop ({crop.size}) -> {crop_path.name}")


def record_clip(serial: str, out_name: str, actions_fn, max_seconds: int = 24) -> list[dict]:
    """Run adb screenrecord while executing actions_fn(events, t0), pull MP4 cleanly."""
    remote = f"/sdcard/{out_name}"
    local = CLIPS_DIR / out_name
    if local.exists():
        archive_matching(CLIPS_DIR, out_name)

    adb(serial, "shell", "rm", "-f", remote, check=False)
    rec = subprocess.Popen(
        [
            ADB, "-s", serial, "shell", "screenrecord",
            "--bit-rate", "12000000",
            "--time-limit", str(max_seconds),
            remote,
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    time.sleep(0.55)  # allow screenrecord encoder to initialize
    t0 = time.monotonic()
    events: list[dict] = []
    try:
        actions_fn(serial, events, t0)
    finally:
        # Gracefully stop screenrecord via SIGINT inside emulator so moov atom writes cleanly
        adb(serial, "shell", "pkill", "-2", "screenrecord", check=False)
        try:
            rec.wait(timeout=6)
        except subprocess.TimeoutExpired:
            rec.kill()
        time.sleep(0.7)

    adb(serial, "pull", remote, str(local))
    adb(serial, "shell", "rm", "-f", remote, check=False)
    size_mb = local.stat().st_size / (1024 * 1024)
    print(f"  Recorded {out_name:28s} | {size_mb:5.2f} MB | {len(events)} taps")
    return events


def action_02_hourly(serial: str, events: list[dict], t0: float) -> None:
    time.sleep(1.3)
    tap(serial, TAP_TODAY_TOP, events, t0, "Today upper half -> Hourly Temp")
    time.sleep(8.0)
    tap(serial, TAP_HOURLY_GRAPH, events, t0, "Graph selector -> Cloud Cover")
    time.sleep(4.2)
    tap(serial, TAP_HOURLY_GRAPH, events, t0, "Graph selector -> Precipitation")
    time.sleep(5.2)


def action_03_history_sources(serial: str, events: list[dict], t0: float) -> None:
    time.sleep(1.1)
    tap(serial, TAP_NAV_LEFT, events, t0, "Previous days")
    time.sleep(2.4)
    tap(serial, TAP_NAV_LEFT, events, t0, "Previous days again")
    time.sleep(2.4)
    # Home icon appears immediately left of thermometer [514,94] -> [430,94][514,210] => (472, 121)
    tap(serial, (472, 121), events, t0, "Home -> back to Today")
    time.sleep(2.3)
    tap(serial, TAP_API_SOURCE, events, t0, "Switch source -> WAPI")
    time.sleep(3.2)
    tap(serial, TAP_API_SOURCE, events, t0, "Switch source -> Open-Meteo")
    time.sleep(4.2)


def action_04_fullscreen(serial: str, events: list[dict], t0: float) -> None:
    time.sleep(0.8)
    tap(serial, TAP_DAILY_FULLSCREEN, events, t0, "Open Fullscreen")
    time.sleep(2.4)
    tap(serial, TAP_FS_TODAY, events, t0, "Open Fullscreen Hourly")
    time.sleep(2.4)
    tap(serial, TAP_FS_NOW_DOT, events, t0, "Tap live dot -> Stations popup")
    time.sleep(3.8)
    tap(serial, TAP_FS_DELTA, events, t0, "Tap forecast delta -> Math card")
    time.sleep(4.2)
    # Gentle smooth pan right at the end
    swipe(serial, 740, 1250, 420, 1250, 700)
    time.sleep(1.8)


def action_05_stations_radar(serial: str, events: list[dict], t0: float) -> None:
    time.sleep(0.8)
    tap(serial, TAP_DAILY_STATIONS, events, t0, "Open Current Observations")
    time.sleep(3.6)
    swipe(serial, 540, 1650, 540, 1180, 550)
    time.sleep(2.0)
    keyevent(serial, "KEYCODE_BACK")
    time.sleep(1.2)
    tap(serial, TAP_TODAY_TOP, events, t0, "Open Hourly")
    time.sleep(1.4)
    tap(serial, TAP_HOURLY_GRAPH, events, t0, "Cycle to Cloud")
    time.sleep(1.3)
    tap(serial, TAP_HOURLY_GRAPH, events, t0, "Cycle to Precip")
    time.sleep(1.5)
    tap(serial, TAP_PRECIP_RADAR, events, t0, "Open live Radar")
    time.sleep(5.2)


def action_06_accuracy(serial: str, events: list[dict], t0: float) -> None:
    time.sleep(0.9)
    tap(serial, TAP_DAILY_ACCURACY, events, t0, "Open Forecast Comparison")
    time.sleep(5.6)
    swipe(serial, 540, 1900, 540, 720, 650)
    time.sleep(3.8)
    swipe(serial, 540, 1900, 540, 620, 650)
    time.sleep(6.8)


def action_07_settings(serial: str, events: list[dict], t0: float) -> None:
    time.sleep(0.9)
    tap(serial, TAP_SETTINGS, events, t0, "Open Settings")
    time.sleep(5.4)
    swipe(serial, 540, 1850, 540, 820, 650)
    time.sleep(4.6)
    swipe(serial, 540, 1750, 540, 900, 650)
    time.sleep(4.2)


CLIPS_SPEC = [
    ("clip_02_hourly.mp4", action_02_hourly, 22),
    ("clip_03_history_sources.mp4", action_03_history_sources, 20),
    ("clip_04_fullscreen.mp4", action_04_fullscreen, 20),
    ("clip_05_stations_radar.mp4", action_05_stations_radar, 22),
    ("clip_06_accuracy.mp4", action_06_accuracy, 21),
    ("clip_07_settings.mp4", action_07_settings, 19),
]


def main() -> int:
    parser = argparse.ArgumentParser(description="Capture Weather Widget live emulator walkthrough clips.")
    parser.add_argument("--serial", default=DEFAULT_SERIAL, help="ADB emulator serial")
    parser.add_argument("--only", nargs="*", help="Only capture specific clip filenames (or 'still')")
    args = parser.parse_args()

    CLIPS_DIR.mkdir(parents=True, exist_ok=True)
    only = set(args.only) if args.only else None

    tap_meta_path = CLIPS_DIR / "tap_events.json"
    tap_meta: dict[str, list[dict]] = {}
    if tap_meta_path.exists():
        try:
            tap_meta = json.loads(tap_meta_path.read_text(encoding="utf-8"))
        except json.JSONDecodeError:
            tap_meta = {}

    if not only or "still" in only:
        print("Capturing crisp widget home screenshot...")
        capture_widget_still(args.serial)

    for clip_name, fn, max_s in CLIPS_SPEC:
        if only and clip_name not in only:
            continue
        reset_to_daily_home(args.serial, want_nws=True)
        time.sleep(0.8)
        events = record_clip(args.serial, clip_name, fn, max_seconds=max_s)
        tap_meta[clip_name] = events
        # Cleanly restore daily NWS state after each clip
        reset_to_daily_home(args.serial, want_nws=True)

    tap_meta_path.write_text(json.dumps(tap_meta, indent=2), encoding="utf-8")
    print(f"Saved tap metadata -> {tap_meta_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
