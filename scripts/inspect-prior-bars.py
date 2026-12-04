#!/usr/bin/env python3
"""Forensic inspector for daily "yesterday's forecast" (prior) bars and source fetch gaps.

Works read-only against:
  - an attached Android device (`--serial <adb-serial>`), pulling its Room DB to a temp dir
  - a desktop SQLite DB (`--db ~/.local/share/weather-widget/weather.db`, the default)
  - an extracted bug-report DB (`--db /path/to/weather_database.db`)

Mirrors `PriorDayForecast.kt` (`resolvePast`, `select`, `selectAsOf`, `isPickStale`,
`isFuturePickStale`) so missing or dashed prior bars can be diagnosed in one command.
"""

from __future__ import annotations

import argparse
import datetime
import json
import math
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path
from zoneinfo import ZoneInfo

SOURCE_ALIASES = {
    "OWM": "OPEN_WEATHER_MAP",
    "OPEN_WEATHER_MAP": "OPEN_WEATHER_MAP",
    "OPENWEATHER": "OPEN_WEATHER_MAP",
    "NWS": "NWS",
    "OM": "OPEN_METEO",
    "OPEN_METEO": "OPEN_METEO",
    "OPENMETEO": "OPEN_METEO",
    "SIL": "SILURIAN",
    "SILURIAN": "SILURIAN",
    "TIO": "TOMORROW_IO",
    "TOMORROW_IO": "TOMORROW_IO",
    "TOMORROW": "TOMORROW_IO",
    "WAPI": "WEATHER_API",
    "WEATHER_API": "WEATHER_API",
    "WEATHERAPI": "WEATHER_API",
    "GW": "GOOGLE_WEATHER",
    "GOOGLE": "GOOGLE_WEATHER",
    "GOOGLE_WEATHER": "GOOGLE_WEATHER",
}

STALE_SLACK_MS = 24 * 3600 * 1000
MAX_PICK_AGE_MS = 48 * 3600 * 1000
FUTURE_LOOKBACK_MS = 24 * 3600 * 1000
SITE_MATCH_RADIUS_KM = 2.0


def find_adb() -> str:
    adb = shutil.which("adb")
    if adb:
        return adb
    sdk_adb = Path.home() / ".Android" / "Sdk" / "platform-tools" / "adb"
    if sdk_adb.exists():
        return str(sdk_adb)
    raise SystemExit("adb not found on PATH or under ~/.Android/Sdk/platform-tools/adb")


def canonical_source(raw: str) -> str:
    key = raw.strip().upper().replace("-", "_")
    return SOURCE_ALIASES.get(key, key)


def haversine_km(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    r = 6371.0
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = math.radians(lat2 - lat1)
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(min(1.0, math.sqrt(a)))


def pull_android_db(serial: str, tmpdir: Path) -> tuple[Path, tuple[float, float] | None, str | None]:
    adb = find_adb()
    db_path = tmpdir / "weather_database"
    for suffix in ("", "-wal", "-shm"):
        dest = tmpdir / f"weather_database{suffix}"
        proc = subprocess.run(
            [adb, "-s", serial, "exec-out", "run-as", "com.weatherwidget", "cat", f"databases/weather_database{suffix}"],
            capture_output=True,
            check=False,
        )
        if suffix == "" and (proc.returncode != 0 or not proc.stdout):
            raise SystemExit(
                f"Failed to pull weather_database from {serial}: {proc.stderr.decode(errors='replace').strip()}"
            )
        if proc.returncode == 0 and proc.stdout:
            dest.write_bytes(proc.stdout)

    loc: tuple[float, float] | None = None
    loc_proc = subprocess.run(
        [adb, "-s", serial, "exec-out", "run-as", "com.weatherwidget", "cat", "shared_prefs/active_weather_location.xml"],
        capture_output=True,
        check=False,
    )
    if loc_proc.returncode == 0 and loc_proc.stdout:
        try:
            root = ET.fromstring(loc_proc.stdout)
            vals = {el.attrib.get("name"): el.attrib.get("value") for el in root.findall("float")}
            if "latitude" in vals and "longitude" in vals:
                loc = (float(vals["latitude"]), float(vals["longitude"]))
        except ET.ParseError:
            pass

    tz_name: str | None = None
    tz_proc = subprocess.run(
        [adb, "-s", serial, "shell", "getprop", "persist.sys.timezone"],
        capture_output=True,
        text=True,
        check=False,
    )
    if tz_proc.returncode == 0 and tz_proc.stdout.strip():
        tz_name = tz_proc.stdout.strip()

    return db_path, loc, tz_name


def copy_local_db(src: Path, tmpdir: Path) -> Path:
    if not src.exists():
        raise SystemExit(f"Database not found: {src}")
    dest = tmpdir / src.name
    shutil.copy2(src, dest)
    for suffix in ("-wal", "-shm"):
        sidecar = Path(f"{src}{suffix}")
        if sidecar.exists():
            shutil.copy2(sidecar, tmpdir / f"{src.name}{suffix}")
    return dest


def detect_desktop_location() -> tuple[float, float] | None:
    cfg = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")) / "weather-widget" / "config.json"
    if not cfg.exists():
        return None
    try:
        data = json.loads(cfg.read_text())
        if "lat" in data and "lon" in data:
            return (float(data["lat"]), float(data["lon"]))
    except (OSError, ValueError, KeyError):
        pass
    return None


def detect_latest_location(conn: sqlite3.Connection, source: str) -> tuple[float, float]:
    row = conn.execute(
        "SELECT locationLat, locationLon FROM forecasts WHERE source = ? ORDER BY fetchedAt DESC LIMIT 1",
        (source,),
    ).fetchone()
    if row is None:
        row = conn.execute(
            "SELECT locationLat, locationLon FROM forecasts ORDER BY fetchedAt DESC LIMIT 1"
        ).fetchone()
    if row is None:
        raise SystemExit("No rows found in forecasts table; pass --lat and --lon explicitly.")
    return (float(row[0]), float(row[1]))


def fmt_ts(epoch_ms: int, tz: ZoneInfo) -> str:
    return datetime.datetime.fromtimestamp(epoch_ms / 1000.0, tz).strftime("%Y-%m-%d %H:%M")


def fmt_short(epoch_ms: int, tz: ZoneInfo) -> str:
    return datetime.datetime.fromtimestamp(epoch_ms / 1000.0, tz).strftime("%m-%d %H:%M")


def fmt_temp(val: float | None) -> str:
    return "-" if val is None else f"{val:.1f}"


def filter_nearest_site(rows: list[tuple], center_lat: float, center_lon: float, lat_idx: int, lon_idx: int) -> list[tuple]:
    with_dist = []
    for r in rows:
        d = haversine_km(center_lat, center_lon, float(r[lat_idx]), float(r[lon_idx]))
        if d <= SITE_MATCH_RADIUS_KM:
            with_dist.append((d, r))
    if not with_dist:
        return []
    nearest_site = min(
        ((d, round(float(r[lat_idx]), 4), round(float(r[lon_idx]), 4)) for d, r in with_dist),
        key=lambda x: x[0],
    )
    _, best_lat, best_lon = nearest_site
    return [r for _, r in with_dist if round(float(r[lat_idx]), 4) == best_lat and round(float(r[lon_idx]), 4) == best_lon]


def parse_gate_membership(message: str, source: str) -> str:
    on_part = ""
    off_part = ""
    for token in message.split():
        if token.startswith("on="):
            on_part = token[3:]
        elif token.startswith("off="):
            off_part = token[4:]
    on_set = {s for s in on_part.split(",") if s}
    off_set = {s for s in off_part.split(",") if s}
    if source in on_set:
        return "ON"
    if source in off_set:
        return "OFF(on-demand)"
    return "ABSENT(disabled)"


def _extract_bracket_list(message: str, key: str) -> set[str]:
    marker = f"{key}=["
    idx = message.find(marker)
    if idx < 0:
        return set()
    end = message.find("]", idx + len(marker))
    if end < 0:
        return set()
    inner = message[idx + len(marker) : end]
    return {item.strip() for item in inner.split(",") if item.strip()}


def print_fetch_timeline(
    conn: sqlite3.Connection,
    source: str,
    since_ms: int,
    now_ms: int,
    tz: ZoneInfo,
    gap_hours: float,
) -> None:
    print(f"\n=== FORECAST_FETCH timeline for {source} (last {int((now_ms - since_ms) / 3600000)}h) ===")
    rows = conn.execute(
        """
        SELECT timestamp, message FROM app_logs
        WHERE timestamp >= ? AND timestamp <= ?
          AND tag = 'FORECAST_FETCH' AND message LIKE ?
        ORDER BY timestamp
        """,
        (since_ms, now_ms, f"%source={source}%"),
    ).fetchall()
    if not rows:
        print("  (no FORECAST_FETCH rows in app_logs in window)")
        return
    prev_ts: int | None = None
    for ts, msg in rows:
        if prev_ts is not None:
            gap_h = (ts - prev_ts) / 3_600_000.0
            if gap_h >= gap_hours:
                print(f"  *** GAP: {gap_h:.1f}h ({fmt_short(prev_ts, tz)} -> {fmt_short(ts, tz)}) ***")
        print(f"  {fmt_ts(ts, tz)}  {msg}")
        prev_ts = ts
    tail_h = (now_ms - prev_ts) / 3_600_000.0 if prev_ts is not None else 0.0
    if prev_ts is not None and tail_h >= gap_hours:
        print(f"  *** GAP TO NOW: {tail_h:.1f}h ({fmt_short(prev_ts, tz)} -> {fmt_short(now_ms, tz)}) ***")


def print_gate_and_config_transitions(
    conn: sqlite3.Connection,
    source: str,
    since_ms: int,
    now_ms: int,
    tz: ZoneInfo,
) -> None:
    print(f"\n=== Enable/disable & gate transitions for {source} ===")
    rows = conn.execute(
        """
        SELECT timestamp, tag, message FROM app_logs
        WHERE timestamp >= ? AND timestamp <= ?
          AND tag IN ('SOURCE_FETCH_GATE', 'SOURCE_LIST_EDIT', 'SOURCE_ORDER')
        ORDER BY timestamp
        """,
        (since_ms, now_ms),
    ).fetchall()
    last_gate_state: str | None = None
    printed = 0
    for ts, tag, msg in rows:
        if tag == "SOURCE_FETCH_GATE":
            state = parse_gate_membership(msg, source)
            if state != last_gate_state:
                arrow = f"{last_gate_state} -> {state}" if last_gate_state is not None else f"initial {state}"
                print(f"  {fmt_ts(ts, tz)}  SOURCE_FETCH_GATE  {arrow}  ({msg})")
                last_gate_state = state
                printed += 1
        elif tag == "SOURCE_LIST_EDIT":
            added = _extract_bracket_list(msg, "added")
            removed = _extract_bracket_list(msg, "removed")
            if source in added or source in removed:
                action = "ADDED" if source in added else "REMOVED"
                print(f"  {fmt_ts(ts, tz)}  SOURCE_LIST_EDIT   {action}  ({msg})")
                printed += 1
        elif tag == "SOURCE_ORDER" and (msg.startswith(f"Add: {source},") or msg.startswith(f"Remove: {source},")):
            print(f"  {fmt_ts(ts, tz)}  SOURCE_ORDER       {msg}")
            printed += 1
    if printed == 0:
        print("  (no gate or source-list transitions in window)")


def pick_side(
    usable: list[tuple],
    cutoff_ms: int,
    idx: int,
    fallback_to_earliest: bool,
    any_age: bool = False,
) -> tuple[tuple | None, str]:
    with_val = [r for r in usable if r[idx] is not None]
    before = [r for r in with_val if r[2] < cutoff_ms]
    qual = [r for r in before if any_age or (cutoff_ms - min(r[3], cutoff_ms) <= MAX_PICK_AGE_MS)]
    if qual:
        return max(qual, key=lambda r: r[2]), "qual"
    if fallback_to_earliest:
        after = [r for r in with_val if r[2] >= cutoff_ms]
        if after:
            return min(after, key=lambda r: r[2]), "late_fb"
        if before:
            return max(before, key=lambda r: r[2]), "old_fb"
    return None, "none"


def print_prior_bars(
    conn: sqlite3.Connection,
    source: str,
    center_lat: float,
    center_lon: float,
    now_dt: datetime.datetime,
    tz: ZoneInfo,
    days_back: int,
    days_forward: int,
) -> None:
    today = now_dt.date()
    now_ms = int(now_dt.timestamp() * 1000)
    future_cutoff_ms = now_ms - FUTURE_LOOKBACK_MS

    print(
        f"\n=== Prior-bar resolution for {source} "
        f"(now={now_dt.strftime('%Y-%m-%d %H:%M %Z')}, futureCutoff={fmt_short(future_cutoff_ms, tz)}) ==="
    )
    print(f"  {'Date':<10} {'Kind':<6} {'Status':<10} {'Prior Hi/Lo':<12} {'Rows':<4} Details")
    print("  " + "-" * 96)

    for offset in range(-days_back, days_forward + 1):
        d = today + datetime.timedelta(days=offset)
        td_ms = int(datetime.datetime(d.year, d.month, d.day, tzinfo=datetime.timezone.utc).timestamp() * 1000)

        raw_fcst = conn.execute(
            """
            SELECT highTemp, lowTemp, fetchedAt, lastConfirmedAt, hindcastHighTemp, hindcastLowTemp,
                   locationLat, locationLon
            FROM forecasts
            WHERE source = ? AND targetDate = ? AND isClimateNormal = 0
            ORDER BY fetchedAt
            """,
            (source, td_ms),
        ).fetchall()
        site_fcst = filter_nearest_site(raw_fcst, center_lat, center_lon, 6, 7)
        usable = [r for r in site_fcst if not (r[0] is not None and r[1] is not None and r[0] == r[1])]

        if offset < 0:
            raw_dh = conn.execute(
                """
                SELECT priorForecastHighTemp, priorForecastLowTemp, locationLat, locationLon
                FROM daily_history
                WHERE source = ? AND date = ?
                """,
                (source, td_ms),
            ).fetchall()
            site_dh = filter_nearest_site(raw_dh, center_lat, center_lon, 2, 3)
            frozen_hi, frozen_lo = (site_dh[0][0], site_dh[0][1]) if site_dh else (None, None)

            prev_day = d - datetime.timedelta(days=1)
            lo_cut = int(datetime.datetime(prev_day.year, prev_day.month, prev_day.day, 6, 0, tzinfo=tz).timestamp() * 1000)
            hi_cut = int(datetime.datetime(prev_day.year, prev_day.month, prev_day.day, 16, 0, tzinfo=tz).timestamp() * 1000)

            hi_val, hi_fb = (frozen_hi, False) if frozen_hi is not None else (None, False)
            lo_val, lo_fb = (frozen_lo, False) if frozen_lo is not None else (None, False)
            if hi_val is None:
                hr, _ = pick_side(usable, hi_cut, 0, fallback_to_earliest=False)
                if hr is not None:
                    hi_val, hi_fb = hr[0], False
                else:
                    hr2, _ = pick_side(usable, hi_cut, 0, fallback_to_earliest=True)
                    if hr2 is not None:
                        hi_val, hi_fb = hr2[0], True
                    else:
                        hc = [r for r in site_fcst if r[4] is not None]
                        if hc:
                            hi_val, hi_fb = min(hc, key=lambda r: r[2])[4], True
            if lo_val is None:
                lr, _ = pick_side(usable, lo_cut, 1, fallback_to_earliest=False)
                if lr is not None:
                    lo_val, lo_fb = lr[1], False
                else:
                    lr2, _ = pick_side(usable, lo_cut, 1, fallback_to_earliest=True)
                    if lr2 is not None:
                        lo_val, lo_fb = lr2[1], True
                    else:
                        lc = [r for r in site_fcst if r[5] is not None]
                        if lc:
                            lo_val, lo_fb = min(lc, key=lambda r: r[2])[5], True

            if hi_val is not None and lo_val is not None:
                is_fb = hi_fb or lo_fb
                status = "DASHED" if is_fb else "SOLID"
                origin = "fallback" if is_fb else ("frozen daily_history" if frozen_hi is not None and frozen_lo is not None else "live")
                print(f"  {str(d):<10} {'PAST':<6} {status:<10} {fmt_temp(hi_val)+'/'+fmt_temp(lo_val):<12} {len(site_fcst):<4} {origin}")
            else:
                print(f"  {str(d):<10} {'PAST':<6} {'MISSING':<10} {'-':<12} {len(site_fcst):<4} no usable prior rows")

        elif offset == 0:
            prev_day = d - datetime.timedelta(days=1)
            lo_cut = int(datetime.datetime(prev_day.year, prev_day.month, prev_day.day, 6, 0, tzinfo=tz).timestamp() * 1000)
            hi_cut = int(datetime.datetime(prev_day.year, prev_day.month, prev_day.day, 16, 0, tzinfo=tz).timestamp() * 1000)
            hr, hm = pick_side(usable, hi_cut, 0, fallback_to_earliest=True)
            lr, lm = pick_side(usable, lo_cut, 1, fallback_to_earliest=True)
            if hr is not None and lr is not None:
                hi_stale = hi_cut - hr[3] > STALE_SLACK_MS
                lo_stale = lo_cut - lr[3] > STALE_SLACK_MS
                status = "DASHED" if (hi_stale or lo_stale) else "SOLID"
                notes = [
                    f"hi:{hm}@{fmt_short(hr[2], tz)}/conf {fmt_short(hr[3], tz)}" + (" (stale>24h)" if hi_stale else ""),
                    f"lo:{lm}@{fmt_short(lr[2], tz)}/conf {fmt_short(lr[3], tz)}" + (" (stale>24h)" if lo_stale else ""),
                ]
                print(f"  {str(d):<10} {'TODAY':<6} {status:<10} {fmt_temp(hr[0])+'/'+fmt_temp(lr[1]):<12} {len(site_fcst):<4} {'; '.join(notes)}")
            else:
                print(f"  {str(d):<10} {'TODAY':<6} {'MISSING':<10} {'-':<12} {len(site_fcst):<4} hi={hr is not None} lo={lr is not None}")

        else:
            if not site_fcst:
                print(f"  {str(d):<10} {'FUTURE':<6} {'NONE':<10} {'-':<12} {0:<4} no provider rows (beyond horizon / climate filler)")
                continue
            hr, _ = pick_side(usable, future_cutoff_ms, 0, fallback_to_earliest=False, any_age=True)
            lr, _ = pick_side(usable, future_cutoff_ms, 1, fallback_to_earliest=False, any_age=True)
            if hr is not None and lr is not None:
                hi_stale = future_cutoff_ms - hr[3] > STALE_SLACK_MS
                lo_stale = future_cutoff_ms - lr[3] > STALE_SLACK_MS
                status = "DASHED" if (hi_stale or lo_stale) else "SOLID"
                if hr[2] == lr[2] and hr[3] == lr[3]:
                    age_h = max(0.0, (future_cutoff_ms - hr[3]) / 3_600_000.0)
                    detail = f"at {fmt_short(hr[2], tz)} / conf {fmt_short(hr[3], tz)}" + (
                        f" ({age_h:.1f}h before cutoff > 24h)" if (hi_stale or lo_stale) else ""
                    )
                else:
                    detail = f"hi@{fmt_short(hr[2], tz)}, lo@{fmt_short(lr[2], tz)}"
                print(f"  {str(d):<10} {'FUTURE':<6} {status:<10} {fmt_temp(hr[0])+'/'+fmt_temp(lr[1]):<12} {len(site_fcst):<4} {detail}")
            else:
                earliest_ms = min(r[2] for r in site_fcst)
                if earliest_ms >= future_cutoff_ms:
                    wait_at = fmt_short(earliest_ms + FUTURE_LOOKBACK_MS, tz)
                    detail = (
                        f"earliest={fmt_short(earliest_ms, tz)} >= cutoff={fmt_short(future_cutoff_ms, tz)} "
                        f"(appears at {wait_at})"
                    )
                else:
                    detail = f"missing side before cutoff={fmt_short(future_cutoff_ms, tz)} (hi={hr is not None}, lo={lr is not None})"
                print(f"  {str(d):<10} {'FUTURE':<6} {'MISSING':<10} {'-':<12} {len(site_fcst):<4} {detail}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Inspect daily prior-forecast bars and source fetch gaps.")
    src_group = parser.add_mutually_exclusive_group()
    src_group.add_argument("--serial", help="Android adb device serial (pulls weather_database read-only)")
    src_group.add_argument("--db", type=Path, help="Local SQLite DB path (default: desktop weather.db)")
    parser.add_argument("--source", required=True, help="Source ID or alias (e.g. OWM, OPEN_WEATHER_MAP, NWS, SILURIAN, OPEN_METEO)")
    parser.add_argument("--lat", type=float, help="Override center latitude")
    parser.add_argument("--lon", type=float, help="Override center longitude")
    parser.add_argument("--tz", help="IANA timezone (default: device timezone for --serial, else local system tz)")
    parser.add_argument("--now", help="Override 'now' ISO timestamp (e.g. 2026-12-04T05:45)")
    parser.add_argument("--days-back", type=int, default=2, help="Past days to inspect (default: 2)")
    parser.add_argument("--days-forward", type=int, default=7, help="Future days to inspect (default: 7)")
    parser.add_argument("--lookback-hours", type=int, default=72, help="app_logs history window in hours (default: 72)")
    parser.add_argument("--gap-hours", type=float, default=12.0, help="Highlight fetch gaps >= this many hours (default: 12)")
    args = parser.parse_args()

    source = canonical_source(args.source)
    with tempfile.TemporaryDirectory(prefix="weather-prior-inspect-") as tmp:
        tmpdir = Path(tmp)
        detected_loc: tuple[float, float] | None = None
        detected_tz: str | None = None
        if args.serial:
            db_path, detected_loc, detected_tz = pull_android_db(args.serial, tmpdir)
            origin = f"adb:{args.serial}"
        else:
            local_db = args.db or (Path(os.environ.get("XDG_DATA_HOME", Path.home() / ".local/share")) / "weather-widget" / "weather.db")
            db_path = copy_local_db(local_db, tmpdir)
            detected_loc = detect_desktop_location() if args.db is None else None
            origin = str(local_db)

        tz_name = args.tz or detected_tz
        if tz_name:
            tz = ZoneInfo(tz_name)
        else:
            local_tz = datetime.datetime.now().astimezone().tzinfo
            tz = ZoneInfo(getattr(local_tz, "key", "UTC")) if getattr(local_tz, "key", None) else ZoneInfo("America/Los_Angeles")

        if args.now:
            parsed = datetime.datetime.fromisoformat(args.now)
            now_dt = parsed.replace(tzinfo=tz) if parsed.tzinfo is None else parsed.astimezone(tz)
        else:
            now_dt = datetime.datetime.now(tz)

        conn = sqlite3.connect(db_path)
        try:
            if args.lat is not None and args.lon is not None:
                center_lat, center_lon = args.lat, args.lon
            elif detected_loc is not None:
                center_lat, center_lon = detected_loc
            else:
                center_lat, center_lon = detect_latest_location(conn, source)

            now_ms = int(now_dt.timestamp() * 1000)
            since_ms = now_ms - args.lookback_hours * 3_600_000
            print(f"Origin:   {origin}")
            print(f"Source:   {source}")
            print(f"Location: {center_lat:.5f}, {center_lon:.5f}")
            print(f"Now:      {now_dt.strftime('%Y-%m-%d %H:%M %Z')}")

            print_fetch_timeline(conn, source, since_ms, now_ms, tz, args.gap_hours)
            print_gate_and_config_transitions(conn, source, since_ms, now_ms, tz)
            print_prior_bars(conn, source, center_lat, center_lon, now_dt, tz, args.days_back, args.days_forward)
        finally:
            conn.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
