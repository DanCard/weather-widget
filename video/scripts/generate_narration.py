#!/usr/bin/env python3
"""Generate multi-voice neural narration & light ambient music bed for Weather Analyzer Widget.

Voices (edge-tts, alternating scene-by-scene with higher-pitched women's voices + warm male voice):
  - AVA:    en-US-AvaMultilingualNeural    (+3%, +6Hz) -- bright, crisp lead narrator
  - EMMA:   en-US-EmmaMultilingualNeural   (+2%, +5Hz) -- clear, warm co-narrator
  - ANDREW: en-US-AndrewMultilingualNeural (+2%, +0Hz) -- friendly, conversational narrator

Usage:
  python3 video/scripts/generate_narration.py
  python3 video/scripts/generate_narration.py --only vo_01a_zoomout.mp3
"""

from __future__ import annotations

import argparse
import asyncio
import json
import math
from pathlib import Path
import wave

import edge_tts
import numpy as np

from video_lib import AUDIO_DIR, probe_duration

VOICES: dict[str, tuple[str, str, str]] = {
    "AVA": ("en-US-AvaMultilingualNeural", "+3%", "+6Hz"),
    "EMMA": ("en-US-EmmaMultilingualNeural", "+2%", "+5Hz"),
    "ANDREW": ("en-US-AndrewMultilingualNeural", "+2%", "+0Hz"),
}

# Each entry: (output_filename, speaker, text)
LINES: list[tuple[str, str, str]] = [
    (
        "vo_01a_zoomout.mp3",
        "AVA",
        "Weather Analyzer Widget puts dense, honest weather right on your Android home screen. "
        "At a glance, you see the live temperature, how it compares to yesterday, "
        "and yesterday's actual weather-station highs and lows right beside what was predicted.",
    ),
    (
        "vo_01b_zoomout.mp3",
        "EMMA",
        "Today's highlighted column tracks real readings against the forecast in real time. "
        "Color-coded bars show sun, clouds, and rain across the week — with daily highs, lows, and icons tucked cleanly underneath — "
        "and every icon along the top unlocks a deeper view in one tap.",
    ),
    (
        "vo_02_hourly.mp3",
        "ANDREW",
        "Tap the upper half of any day for an hourly temperature curve — tracking actual observations against the forecast, "
        "plus a dotted ghost line projected forward from today's trend. "
        "Tap the graph button to switch to hourly cloud cover, and tap again for precipitation.",
    ),
    (
        "vo_03_history_sources.mp3",
        "AVA",
        "Tap the side arrows to browse up to thirty days of past weather, then tap Home to jump right back to today. "
        "Need a second opinion? Tap the source name in the top corner to switch between the National Weather Service, "
        "Open-Meteo, and Silurian right on your widget.",
    ),
    (
        "vo_04_fullscreen.mp3",
        "EMMA",
        "Tap the fullscreen icon for an edge-to-edge view, then tap Today to explore hourly curves with smooth panning. "
        "Tap the live temperature dot or the forecast delta label "
        "to inspect the exact nearby weather stations and math behind every number.",
    ),
    (
        "vo_05_stations_radar.mp3",
        "ANDREW",
        "Tap the thermometer icon to check live readings from surrounding weather stations. "
        "And from the precipitation graph, tap Radar to watch the built-in animated map for approaching storms.",
    ),
    (
        "vo_06_accuracy.mp3",
        "AVA",
        "Wondering which weather source is actually most accurate where you live? "
        "Tap the chart icon for Forecast Comparison — see every source side by side, "
        "then scroll down to inspect forecast evolution and real thirty-day temperature and rain accuracy.",
    ),
    (
        "vo_07_settings.mp3",
        "EMMA",
        "The National Weather Service and Open-Meteo work out of the box with no API keys, no accounts, and no ads. "
        "Tap the gear icon for Settings — drag to reorder sources, enable notifications, switch units, or pin any location.",
    ),
    (
        "vo_08_outro.mp3",
        "AVA",
        "Weather Analyzer Widget. Honest forecasts, right on your home screen.",
    ),
]


async def synth_segment(text: str, speaker: str, out_path: Path) -> list[dict]:
    """Synthesize MP3 via edge-tts and return millisecond-accurate WordBoundary list."""
    voice, rate, pitch = VOICES[speaker]
    last_err: Exception | None = None
    words: list[dict] = []
    for attempt in range(1, 5):
        try:
            words = []
            comm = edge_tts.Communicate(
                text=text, voice=voice, rate=rate, pitch=pitch, boundary="WordBoundary"
            )
            audio_chunks: list[bytes] = []
            async for chunk in comm.stream():
                ctype = chunk["type"]
                if ctype == "audio":
                    audio_chunks.append(chunk["data"])
                elif ctype == "WordBoundary":
                    words.append({
                        "t": round(chunk["offset"] / 1e7, 3),
                        "d": round(chunk["duration"] / 1e7, 3),
                        "w": chunk["text"],
                    })
            out_path.write_bytes(b"".join(audio_chunks))
            last_err = None
            break
        except Exception as exc:
            last_err = exc
            print(f"  [retry {attempt}/4] {out_path.name} ({speaker}): {type(exc).__name__}")
            await asyncio.sleep(1.5 * attempt)
    if last_err is not None:
        raise last_err
    return words


async def synth_all(only: set[str] | None = None) -> None:
    AUDIO_DIR.mkdir(parents=True, exist_ok=True)
    timings_path = AUDIO_DIR / "word_timings.json"
    timings: dict[str, dict] = {}
    if timings_path.exists():
        try:
            timings = json.loads(timings_path.read_text(encoding="utf-8"))
        except json.JSONDecodeError:
            timings = {}

    total = 0.0
    for filename, speaker, text in LINES:
        if only and filename not in only:
            continue
        out_path = AUDIO_DIR / filename
        words = await synth_segment(text, speaker, out_path)
        dur = probe_duration(out_path) or 0.0
        total += dur
        timings[filename] = {"speaker": speaker, "duration": round(dur, 3), "text": text, "words": words}
        print(f"  {filename:26s} | {speaker:6s} | {dur:5.2f}s | {len(words):2d} words | {text[:58]}...")
        await asyncio.sleep(0.25)

    timings_path.write_text(json.dumps(timings, indent=2), encoding="utf-8")
    print(f"  Saved word timings -> {timings_path}")
    if not only:
        print(f"  Total narration audio: {total:.2f}s across {len(LINES)} cues")


def generate_ambient_score(out_wav: Path, duration_s: float = 165.0, sr: int = 48000) -> None:
    """Synthesize a clean, uplifting, unobtrusive modern-app stereo chord pad & gentle pulse."""
    n = int(duration_s * sr)
    t = np.linspace(0.0, duration_s, n, endpoint=False, dtype=np.float64)

    # Bright, warm Cmaj9 -> Gadd9 -> Am9 -> Fmaj7 progression (clean weather/tech explainer vibe)
    chords = [
        (130.81, 196.00, 246.94, 293.66, 329.63),  # Cmaj9
        (98.00, 146.83, 196.00, 220.00, 293.66),   # Gadd9
        (110.00, 164.81, 196.00, 246.94, 329.63),  # Am9
        (87.31, 130.81, 164.81, 220.00, 261.63),   # Fmaj7
    ]
    seg = 8.0
    left = np.zeros(n, dtype=np.float64)
    right = np.zeros(n, dtype=np.float64)

    # Gentle soft-pulse arpeggio shimmer (2 Hz eighth-note feel, very subtle)
    arp_env = (0.5 + 0.5 * np.sin(2.0 * math.pi * t * 1.5)) ** 4

    for idx in range(int(math.ceil(duration_s / seg)) + 1):
        chord = chords[idx % len(chords)]
        center = idx * seg + seg * 0.5
        dist = np.abs(t - center)
        w = np.where(dist < seg, 0.5 * (1.0 + np.cos(math.pi * dist / seg)), 0.0)
        if not np.any(w > 1e-4):
            continue
        pad_l = np.zeros(n, dtype=np.float64)
        pad_r = np.zeros(n, dtype=np.float64)
        weights = (0.24, 0.18, 0.14, 0.10, 0.08)
        for fi, (freq, amp) in enumerate(zip(chord, weights)):
            detune = 1.0 + (0.0014 if fi % 2 == 0 else -0.0014)
            phase = fi * 0.7
            pad_l += amp * np.sin(2.0 * math.pi * freq * t + phase)
            pad_r += amp * np.sin(2.0 * math.pi * (freq * detune) * t + phase + 0.30)
            if fi >= 2:
                # Subtle bright electric-piano overtone pulse
                pad_l += (amp * 0.16) * np.sin(2.0 * math.pi * (freq * 2.0) * t + phase) * arp_env
                pad_r += (amp * 0.16) * np.sin(2.0 * math.pi * (freq * 2.0 * detune) * t + phase) * arp_env
        left += pad_l * w
        right += pad_r * w

    fade_in = np.clip(t / 1.8, 0.0, 1.0)
    fade_out = np.clip((duration_s - t) / 3.0, 0.0, 1.0)
    left *= fade_in * fade_out
    right *= fade_in * fade_out

    peak = max(float(np.max(np.abs(left))), float(np.max(np.abs(right))), 1e-9)
    scale = 0.22 / peak
    stereo = np.stack([left * scale, right * scale], axis=-1)
    pcm = np.clip(stereo * 32767.0, -32768, 32767).astype(np.int16)

    out_wav.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(out_wav), "wb") as wf:
        wf.setnchannels(2)
        wf.setsampwidth(2)
        wf.setframerate(sr)
        wf.writeframes(pcm.tobytes())
    print(f"  Generated ambient score bed ({duration_s:.0f}s) -> {out_wav}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate Weather Analyzer Widget narration & ambient bed.")
    parser.add_argument("--only", nargs="*", help="Only regenerate specific VO filenames (skip score bed).")
    parser.add_argument("--regen-score", action="store_true", help="Force regenerate ambient score_bed.wav")
    args = parser.parse_args()

    only = set(args.only) if args.only else None
    print("Synthesizing Weather Analyzer Widget multi-voice narration (with WordBoundary timings)...")
    asyncio.run(synth_all(only=only))
    score_wav = AUDIO_DIR / "score_bed.wav"
    if not only and (args.regen_score or not score_wav.exists()):
        generate_ambient_score(score_wav)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
