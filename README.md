# Weather Analyzer Widget

**See which weather forecast is actually right where you live.**

[![Get it on Google Play](https://img.shields.io/badge/Google%20Play-Weather%20Analyzer%20Widget-414141?logo=googleplay)](https://play.google.com/store/apps/details?id=com.weatherwidget)
[![Linux APT Repo](https://img.shields.io/badge/Linux%20(Debian%2FUbuntu)-apt%20install-E95420?logo=ubuntu&logoColor=white)](#install-on-linux-debianubuntu)
[![Video Guide](https://img.shields.io/badge/YouTube-2--min%20Walkthrough-FF0000?logo=youtube&logoColor=white)](https://youtu.be/JQdu9zcy-W8)
[![License](https://img.shields.io/badge/License-Source--Available%20(Free%2C%20No%20Ads)-2ea44f)](LICENSE)

A local-first **Linux desktop** and **Android** weather widget that compares up to 7 forecast providers side by side, logs every forecast snapshot into SQLite, and grades each provider's 30-day accuracy against real nearby weather stations.

No ads. No accounts. No tracking. Works out of the box with **NWS** (US) and **Open-Meteo** (worldwide) — no API key needed.

<table>
  <tr>
    <td align="center" width="52%">
      <img src="docs/images/desktop-tour.gif" alt="Linux desktop popup tour: daily view, provider switching, hourly temperature with actuals and ghost curve, and cloud cover" width="100%" />
      <br />
      <sub><b>Linux desktop popup:</b> cycle daily, hourly temperature, cloud cover &amp; providers with keyboard shortcuts</sub>
    </td>
    <td align="center" width="48%">
      <img src="docs/images/desktop-accuracy.png" alt="30-day forecast accuracy table for temperature and rain across 7 providers" width="100%" />
      <br />
      <sub><b>30-day accuracy scoreboard:</b> high/low error, directional bias, ±3° hit rate &amp; rain amount accuracy</sub>
    </td>
  </tr>
</table>

**2-Minute Video Guide:** [Watch on YouTube (16:9)](https://youtu.be/JQdu9zcy-W8) · [Vertical phone cut (9:16)](https://youtube.com/shorts/lGNKJwYAStA)

---

## Quick Install

### Install on Linux (Debian/Ubuntu)

Published as a GPG-signed `apt` repository (`amd64`) — no building required:

```bash
curl -fsSL https://github.com/DanCard/weather-widget/releases/download/apt/key.gpg | sudo tee /usr/share/keyrings/weather-widget.gpg > /dev/null
echo "deb [signed-by=/usr/share/keyrings/weather-widget.gpg] https://github.com/DanCard/weather-widget/releases/download/apt ./" | sudo tee /etc/apt/sources.list.d/weather-widget.list
sudo apt update && sudo apt install weather-widget-desktop
```

Upgrades arrive via normal `sudo apt upgrade`. NWS and Open-Meteo work out of the box; optional API keys for Google Weather, Tomorrow.io, WeatherAPI, Silurian, and OpenWeatherMap can be added in Settings. See [docs/APT_REPO.md](docs/APT_REPO.md) for maintainer details.

> **Desktop Environment Note:** The Linux desktop app is tested daily on **XFCE**, and ships a bundled `weather-widget-panel` CLI helper supporting **XFCE Genmon, Waybar, Polybar, KDE Command Output, i3blocks, and JSON**. Feedback or testing reports on GNOME, KDE Plasma, or Wayland setups are very welcome!

### Install on Android

Available on Google Play: **[Weather Analyzer Widget](https://play.google.com/store/apps/details?id=com.weatherwidget)**

Long-press your home screen → **Widgets** → **Weather Widget**, and resize it anywhere from `1×1` up to `8+` columns (tested on phones, tablets, and foldables).

---

## Why Weather Analyzer?

Most weather apps show a single provider's guess and erase yesterday's miss. Weather Analyzer keeps the receipts.

<table>
  <tr>
    <td align="center" width="50%">
      <img src="docs/images/desktop-hourly-temp.png" alt="Hourly temperature graph showing observed station actuals, dashed forecast curve, shifted ghost projection, dominant station, and forecast delta" width="100%" />
      <br />
      <sub><b>Observed vs. Forecast:</b> pink ground-truth curve from nearby METAR/NWS stations, live delta (<code>-3.1 from forecast</code>), and a shifted ghost projection</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/images/desktop-daily.png" alt="Linux desktop daily forecast view with past actuals, yesterday forecast bars, dense fog glow, cloud splits, and rain chances" width="100%" />
      <br />
      <sub><b>At-a-glance daily view:</b> past actuals (pink) beside yesterday's forecast (yellow), live thermometer bar for today, fog glow, cloud cover splits &amp; rain chances</sub>
    </td>
  </tr>
</table>

### What It Tracks & Displays

* **Forecast Accountability & Evolution:**
  * Captures forecast snapshots continuously so you can watch how a day's predicted high, low, and rain chance drifted over the last 7 days.
  * Compares forecasts against blended nearby official station measurements (NWS & METAR) with solar-anchored cutoffs (5 hours before typical extremes) so late same-day updates can't game the score.
  * Computes 30-day statistics per provider: average absolute error (`±Err`), warm/cool directional bias, percentage of days within `±3°`, and rain amount accuracy.
* **All-Sources Side-by-Side Comparison:**
  * Compare every enabled provider for any day in one sortable table — high, low, near-term/day/night rain %, peak rain hour, noon cloud cover, morning fog lift time, and forecast age.
  * One click on **Set API order** applies your preferred sort order across the app.
* **Real-Time Ground Truth & Radar:**
  * Live observed-vs-forecast delta (`+1.2 from forecast`) and delta from yesterday (`-1.3 from yest`).
  * Live NOAA radar rain-now indicator (teardrop intensity scaled to radar echo strength) and observed radar rain ticks on the hourly rain graph.
  * Built-in animated **Sim Loop** rain maps: **HRRR 3 km** 18-hour high-resolution simulated future radar (CONUS) and global **Open-Meteo** 48-hour precipitation loops.
  * Dense morning fog indicators with predicted lift times.
* **Engineered to Stay Out of Your Way:**
  * **Linux:** Headless background daemon + on-demand Compose UI, local SQLite cache (`~/.local/share/weather-widget/weather.db`), and `strace`-tuned JVM idle settings (`SerialGC`, disabled perf/safepoint/deflation timers) for near-zero idle CPU.
  * **Android:** Adaptive layouts from `1×1` to full foldable/tablet grids, cached UI repaints separated from network syncs, and battery-aware fetch scheduling.

<table>
  <tr>
    <td align="center" width="52%" valign="top">
      <img src="docs/images/desktop-sources-evolution.png" alt="All sources comparison table and 7-day high, low, and rain chance forecast evolution graphs" width="100%" />
      <br />
      <sub><b>All-Sources table &amp; forecast evolution:</b> compare 7 providers for any day and see how predictions shifted over the past week</sub>
    </td>
    <td align="center" width="48%" valign="top">
      <img src="docs/images/android-widget.png" alt="Android home-screen widget showing multi-day forecast bars, past actuals, fog glow, and current temperature delta" width="100%" />
      <br />
      <sub><b>Android home-screen widget:</b> shared core logic and graph layouts across Android and Linux</sub>
    </td>
  </tr>
</table>

---

## Linux Desktop Guide

The `:desktop` app (Compose for Desktop) runs as a lightweight background daemon with a system-tray temperature icon, an on-demand graphical popup, and an optional clock-sized panel readout.

### Keyboard Shortcuts (Main Popup)

| Key | Action |
|-----|--------|
| `Space` | Cycle view: Daily → Temperature → Cloud Cover → Rain → Daily |
| `t` / `c` / `r` | Jump directly to Temperature, Cloud Cover, or Rain graph |
| `↑` / `↓` | Switch weather provider |
| `←` / `→` | Pan backward / forward in time |
| `Home` | Return to today / primary provider |
| `Esc` | Close popup |

Hover over the **Now** dot, observation age label (`10m`), or forecast delta (`-3.1 from forecast`) on the hourly temperature graph for station breakdowns and next-fetch countdowns. Click the dominant station label (`knuq ...`) to open its NWS station readings page.

### Tray Icon & Start on Login

Right-click the system-tray temperature icon for quick access to **Show**, **Forecast Accuracy**, **Settings**, **Update location…**, and **Quit**.

To start automatically when you sign in, open **Settings → Desktop & Startup** and enable **Start on login** (writes `~/.config/autostart/weather-widget-desktop.desktop`).

### Panel Bar Readout (XFCE Genmon, Waybar, Polybar, KDE / i3blocks)

Because system tray icons are constrained to a small square, Weather Analyzer ships a lightweight native C client (`weather-widget-panel`, bundled in the `.deb` on `/usr/bin`) that reads cached output from the running daemon over a Unix domain socket (`< 1 ms`, zero JVM startup, zero extra network calls). Use `weather-widget-panel --show` as your bar's click command to open the popup.

*(Building from source instead of `apt`? Run `make -C genmon` to compile `genmon/weather-widget-panel` and `genmon/genmon-weather-bin`.)*

* **XFCE Panel (Generic Monitor):**
  1. Install `xfce4-genmon-plugin` (`sudo apt install xfce4-genmon-plugin`).
  2. Panel → **Add New Items → Generic Monitor**, set **Command** to `weather-widget-panel`, **Period** to `120`s, and clear the label. Clicking it opens the popup automatically.
* **Waybar (`~/.config/waybar/config.jsonc`):**
  ```jsonc
  "custom/weather": {
    "exec": "weather-widget-panel --format waybar",
    "return-type": "json",
    "interval": 60,
    "on-click": "weather-widget-panel --show"
  }
  ```
  Style states in CSS with `#custom-weather.live`, `.stale`, `.warning`, and `.disconnected`.
* **Polybar:**
  ```ini
  [module/weather]
  type = custom/script
  exec = weather-widget-panel --format polybar
  interval = 60
  click-left = weather-widget-panel --show
  ```
* **KDE Command Output / i3blocks / scripts:**
  * Plain text: `weather-widget-panel --format plain` (e.g. `72.5° +1.2`)
  * Structured JSON: `weather-widget-panel --format json`

You can also copy ready-to-use panel commands straight from **Settings → Desktop & Startup**.

---

## Android Widget Guide

* **Adaptive sizing:** Scales cleanly from `1×1` (high/low + condition icon + current temp) to `1×3` (yesterday/today/tomorrow text), `2×3` (daily graphical bars), and `4+` columns / `2+` rows (full 7+ day graphs, foldables, and tablets).
* **Tap interactions:** Tap any day to zoom into hourly temperature, cloud cover, or precipitation graphs; tap the source name to cycle providers; tap the accuracy/observations buttons for detailed station blends and 30-day accuracy tables.
* **Power-aware sync:** Uses cached repaints for clock updates, interpolates current temperature between observations, and scales back background fetches as battery drops.

---

## Supported Weather Providers

| Provider | Coverage | API Key Required? |
|----------|----------|-------------------|
| **NWS (NOAA)** | United States | No (built in) |
| **Open-Meteo** | Worldwide | No (built in) |
| **Google Weather** | Worldwide | Optional (add in Settings) |
| **Tomorrow.io** | Worldwide | Optional (add in Settings) |
| **WeatherAPI** | Worldwide | Optional (add in Settings) |
| **Silurian** | Worldwide | Optional (add in Settings) |
| **OpenWeatherMap** | Worldwide | Optional (add in Settings) |

---

## Building from Source

Requires **Java 21**. No API keys are needed for NWS and Open-Meteo; optional provider keys can be added in Settings or `local.properties` (e.g. `WEATHER_API_KEY=...`).

### Android

```bash
./gradlew assembleDebug
./gradlew installDebug
```

Or open the repository in Android Studio and run on an emulator or device.

### Linux Desktop

Packaging (`.deb` / AppImage) requires a full JDK with `jpackage` (Android Studio's bundled JBR omits `jpackage` — set `JPACKAGE_HOME` or `-Djpackage.home`, or install OpenJDK 21 at `/usr/lib/jvm/java-21-openjdk-amd64`).

```bash
# Build the repo-local distributable
./gradlew :desktop:createDistributable

# Build, stop any running instance, and launch the updated desktop app
scripts/buildStart-desktop.sh

# Development run without packaging
./gradlew :desktop:run

# Build a .deb installer
./gradlew :desktop:packageDeb
```

Single-instance handoff uses a last-launch-wins trigger file (`.quit-<launchId>`), so relaunching cleanly replaces the running instance without duplicating tray icons.

### Architecture & Tech Stack

The project is split into three Gradle modules so weather logic, accuracy calculations, graph layout, and API clients stay in lockstep across platforms:

* **`:shared`** — Pure JVM Kotlin: weather models, Ktor API clients, forecast/observation runners, IDW station blending, accuracy grading, and shared graph geometry/label placement.
* **`:app`** — Android: Room, Hilt, WorkManager/alarms, adaptive RemoteViews/Canvas rendering, and Material activities.
* **`:desktop`** — Linux: Compose Multiplatform (Skia), local SQLite, Dorkbox SystemTray, Unix-socket panel IPC, and Linux session/power integration.

See [arch/ARCHITECTURE.md](arch/ARCHITECTURE.md) for the full architecture map.

---

## License

**Source-Available — Free, Redistributable, Non-Commercial.**

Copyright (c) 2026 Daniel Cardenas.

The source code is publicly accessible for **viewing, educational, and LLM-training** purposes. **Verbatim redistribution** of the software (source or binary, at no charge) is permitted — including via OS package archives and their mirrors — as is modification solely for packaging/porting. Creating derivative works beyond that, selling the software, or using it commercially (other than LLM training) requires the **express prior written permission** of the copyright holder.

See [LICENSE](LICENSE) for the full terms.
