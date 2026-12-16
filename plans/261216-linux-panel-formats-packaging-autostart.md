# Plan: Universal Linux Panel IPC, Bundled Panel Helper in `.deb`, and In-App Autostart Toggle

## User Prompts

1. `What can I do to market, promote, and or improve the widget so people want it?  Especially the linux desktop version.`
2. `Lets start with #1`
3. `commit all then move to #2`

---

## Problem & Evidence

Today, installing the Linux desktop app via `sudo apt install weather-widget-desktop` leaves three friction points for non-XFCE and non-developer users:

1. **XFCE-only panel output:** [PanelIpcServer.kt](../desktop/src/main/kotlin/com/weatherwidget/desktop/PanelIpcServer.kt) serves only XFCE Genmon Pango XML over `~/.local/share/weather-widget/weather.sock`, and [genmon-weather.c](../genmon/genmon-weather.c) has no output format selector or `--show` click action. Waybar, Polybar, i3blocks, KDE Command Output, and scripting users have no clean way to consume the daemon's cached temperature readout without paying JVM startup cost on every poll.
2. **Manual C compilation required after `apt install`:** `dpkg-deb -c` on `weather-widget-desktop_26121201_amd64.deb` confirms it ships only `/opt/weather-widget-desktop/bin/weather-widget-desktop` — no panel helper binary and no `/usr/bin/` symlinks. `README.md` currently asks `apt` users to clone the git repository and run `make -C genmon` with `gcc`.
3. **No in-app login autostart control:** Autostart currently relies on a repo-local script (`scripts/desktop-app-launcher-and-autostart.sh`) and a manually created `~/.config/autostart/weather-widget-desktop.desktop`. Users who install the `.deb` have no toggle in Settings to start the app on login.

---

## Architecture & Changes

### 1. Multi-Format Panel IPC (`PanelOutputFormatter` + `PanelIpcServer`)

* **Pure formatter (`desktop/src/main/kotlin/com/weatherwidget/desktop/PanelOutputFormatter.kt`):**
  * Defines `enum class PanelFormat(val wireName: String)`: `GENMON`, `WAYBAR`, `POLYBAR`, `PLAIN`, `JSON`.
  * Defines immutable `PanelStatusInput` (temp, unit, deltaText, state `LIVE` / `STALE` / `UNAVAILABLE` / `LAUNCHER_MISSING`, detail `"measured"` / `"interpolated"` / `"not configured"` / `"no data"`, age text, tooltip, clickCmd, XFCE font sizes) and `PanelRenderBundle` (holding pre-rendered strings for every `PanelFormat`).
  * Output formats:
    * `genmon`: Preserves existing XFCE Genmon Pango XML verbatim (`<txt>`, `<tool>`, `<txtclick>`).
    * `waybar`: Single-line valid JSON (`{"text":"72.5° +1.2","tooltip":"Weather Widget — measured just now","class":"live"}`) with classes `live`, `stale`, `warning`, `disconnected`, omitting hardcoded light/dark-breaking text colors so it adapts cleanly to any Waybar CSS theme.
    * `polybar`: Polybar formatting tags (`72.5° %{F#FF6B35}+1.2%{F-}`, stale `%{F#888888}72.5°%{F-}`, warning `%{F#FF3333}72.5° ⚠%{F-}`).
    * `plain`: Plain single-line text (`72.5° +1.2`, or `--` when unavailable) for KDE Command Output, i3blocks, dwmblocks, tmux, and shell scripts.
    * `json`: Structured JSON (`{"status":"live","temp":72.5,"unit":"F","tempText":"72.5°","delta":1.2,"deltaText":"+1.2","text":"72.5° +1.2","tooltip":"...","detail":"measured","age":"just now"}`) for custom widgets/bars.
* **Backward-compatible dual-socket IPC (`PanelIpcServer.kt`):**
  * Keep existing **`weather.sock`** unchanged: immediate write of cached `genmon` markup on accept, zero read-wait — 100% compatible with existing `genmon-weather-bin` binaries.
  * Add **`weather-panel.sock`** in the same `appDataDir`: accepts a short format request line (e.g. `waybar\n`, `polybar\n`, `plain\n`, `json\n`, `genmon\n`; 200 ms read timeout defaulting to `genmon`), replies immediately from the cached `PanelRenderBundle`, and closes.
  * Update `findGenmonPluginId()` to recognize both `genmon-weather-bin` and `weather-widget-panel` in XFCE panel configs so live push refreshes keep working with the packaged binary.
  * Keep existing `PanelIpcServer` companion methods (`buildPanelMarkup`, `missingLauncherMarkup`, `unavailableMarkup`) intact for source and test compatibility.

### 2. Unified Tiny C Panel Helper (`genmon/genmon-weather.c` → `weather-widget-panel`)

* Extend `genmon/genmon-weather.c` (zero external dependencies, <20 KB ELF, <1 ms execution, zero JVM startup):
  * Default (no args): connects to `weather.sock` and prints XFCE Genmon markup (100% backward compatible).
  * `--format <genmon|waybar|polybar|plain|json>` (and `--format=<fmt>`):
    * `genmon` uses `weather.sock`.
    * `waybar`, `polybar`, `plain`, `json` connect to `weather-panel.sock`, send `<format>\n`, read the full cached response, and print it.
  * `--show`: touches `${XDG_DATA_HOME:-$HOME/.local/share}/weather-widget/.show` (creating the directory if needed) so panel click handlers (`"on-click": "weather-widget-panel --show"`) open the popup without hardcoding paths.
  * `--help` / `-h`: prints concise usage and exits `0`.
  * Format-aware fallback when the daemon is not running (valid JSON for `waybar`/`json`, Polybar dimmed `--` for `polybar`, `--` for `plain`, existing `<txt>`/`<tool>`/`<txtclick>` for `genmon`).
* Update `genmon/Makefile` to build both `genmon-weather-bin` and `weather-widget-panel` (same binary; keeps existing `genmon/genmon-weather-bin` workflow and autostart script working seamlessly).

### 3. Bundling the Panel Helper & `/usr/bin/` Symlinks in `.deb` (`desktop/build.gradle.kts`)

* Add a Gradle task `compilePanelHelper` in `desktop/build.gradle.kts` that compiles `genmon/genmon-weather.c` into `desktop/build/panel-resources/common/weather-widget-panel` (with executable permissions) and wire it into `compose.desktop.application.nativeDistributions.appResourcesRootDir`.
  * This automatically includes `weather-widget-panel` inside `createDistributable`, `packageDeb` (`/opt/weather-widget-desktop/lib/app/resources/weather-widget-panel`), and `packageAppImage`.
* Add a post-step on `packageDeb` that unpacks the generated `.deb` with `dpkg-deb -R`, adds dpkg-owned symlinks:
  * `/usr/bin/weather-widget-desktop -> /opt/weather-widget-desktop/bin/weather-widget-desktop`
  * `/usr/bin/weather-widget-panel -> /opt/weather-widget-desktop/lib/app/resources/weather-widget-panel`
  and repacks with `dpkg-deb -b`, so `sudo apt install weather-widget-desktop` puts both commands on `$PATH` cleanly and `apt remove` cleans them up automatically without fragile custom `postinst` hacks.
* Guard: verify in the build task that `weather-widget-panel` is executable and present in the `.deb`.

### 4. In-App "Start on Login" (XDG Autostart) Toggle & Panel Command Card

* **Shared Settings catalogue (`shared/src/main/kotlin/com/weatherwidget/shared/settings/SettingsSection.kt`):**
  * Add `DESKTOP_INTEGRATION("Desktop & Startup", platforms = setOf(Platform.DESKTOP))` right after `HEADER` (keeps all shared section order identical to Android while explicitly declaring the desktop-only card).
  * Update `HardcodedUserFacingStringTest.kt` allowlist and `SettingsSectionTest.kt` to document and pin `DESKTOP_INTEGRATION` as the intentional desktop-only section.
* **XDG Autostart manager (`desktop/src/main/kotlin/com/weatherwidget/desktop/DesktopAutostart.kt`):**
  * Manages `${XDG_CONFIG_HOME:-$HOME/.config}/autostart/weather-widget-desktop.desktop`.
  * `readState()`: inspects the file — reports enabled (`true` when present and neither `Hidden=true` nor `X-GNOME-Autostart-enabled=false`), plus whether an existing custom `Exec=` is present.
  * `resolveExecCommand()`:
    1. If `APPIMAGE` env var is set and exists → use that path (supports AppImage cleanly).
    2. Else if `jpackage.app-path` system property is set and exists → use that path (supports `.deb` and repo-local distributable).
    3. Else → `null` (unpackaged `./gradlew :desktop:run` dev mode; toggle still shows status and explains that an installed/packaged binary is required to enable).
  * `setEnabled(enabled: Boolean)`:
    * `true`: creates parent directory and writes a clean XDG `.desktop` entry (`Type=Application`, `Name=Weather Widget`, `Comment=Tray temperature + forecast accuracy`, properly escaped `Exec=...`, `Icon=weather-widget-desktop`, `X-GNOME-Autostart-enabled=true`). If a valid custom entry already exists and is disabled via `Hidden=true` / `X-GNOME-Autostart-enabled=false`, re-enables cleanly; when running from the repo-local distributable, preserves a custom repo launcher script only if already present and enabled (never silently overwrites on read).
    * `false`: removes `~/.config/autostart/weather-widget-desktop.desktop` (with safe no-op if already absent).
* **Desktop Settings UI (`desktop/src/main/kotlin/com/weatherwidget/desktop/SettingsWindow.kt`):**
  * Add `SettingsCard(title = SettingsSection.DESKTOP_INTEGRATION.title)` containing:
    * **"Start on login"** toggle (`testTag("autostart_switch")`) wired directly to `DesktopAutostart` (immediate filesystem write like `DominantTempNotifyToggle`, with clear status/error message and graceful disabled state when running unpackaged).
    * **Panel bar integration** helper showing ready-to-copy commands (`weather-widget-panel` for XFCE Genmon, `weather-widget-panel --format waybar` for Waybar, `--format polybar`, `--format plain`, `--show` for click action) with a one-click Copy button.

### 5. Living Documentation Updates

* [arch/ARCHITECTURE.md](file:///home/dcar/projects/weather-widget/arch/ARCHITECTURE.md): document `PanelOutputFormatter`, `weather-panel.sock`, `DesktopAutostart`, and `SettingsSection.DESKTOP_INTEGRATION`.
* [arch/operations.md](file:///home/dcar/projects/weather-widget/arch/operations.md): update Desktop operation section with `weather-panel.sock`, `weather-widget-panel` CLI flags, `.deb` `/usr/bin/` symlinks, and in-app XDG autostart management.
* [docs/APT_REPO.md](file:///home/dcar/projects/weather-widget/docs/APT_REPO.md): note that the `.deb` bundles `/usr/bin/weather-widget-desktop` and `/usr/bin/weather-widget-panel`.
* [README.md](file:///home/dcar/projects/weather-widget/README.md): replace the manual `make -C genmon` instructions for `apt` users with `weather-widget-panel`, add concise copy-paste snippets for **XFCE Genmon**, **Waybar**, **Polybar**, and **KDE / i3blocks (`--format plain`)**, and mention the in-app **Start on login** toggle.

---

## Verification Plan

### New Integration Tests
* **`desktop/src/test/kotlin/com/weatherwidget/desktop/PanelIpcSocketIntegrationTest.kt`** (`@Category(ShortDuration::class)`):
  * Starts a real `PanelIpcServer` on a temp Unix socket directory, exercises both `weather.sock` (no-request backward-compatible genmon read) and `weather-panel.sock` (`waybar`, `polybar`, `plain`, `json`, `genmon`, and invalid/empty format fallback), and executes the real compiled `weather-widget-panel` C binary against the live socket (including `--format waybar`, `--format polybar`, `--format plain`, `--format json`, `--show` creating `.show`, and daemon-offline fallback JSON validity).
* **`desktop/src/test/kotlin/com/weatherwidget/desktop/DesktopAutostartIntegrationTest.kt`** (`@Category(ShortDuration::class)`):
  * Exercises `DesktopAutostart` against a real temp `XDG_CONFIG_HOME` directory: enable creates valid `.desktop` file, `readState()` reflects enabled, special-character/space `Exec=` paths are properly escaped per Desktop Entry spec, disable removes file, `Hidden=true` and `X-GNOME-Autostart-enabled=false` are treated as disabled, and missing executable path returns an actionable unavailable state.

### New Unit / UI Tests
* **`desktop/src/test/kotlin/com/weatherwidget/desktop/PanelOutputFormatterTest.kt`** (`@Category(ShortDuration::class)`):
  * Tests all 5 output formats across `LIVE`, `STALE`, `UNAVAILABLE`, `LAUNCHER_MISSING`, Celsius/Fahrenheit, positive/negative/zero delta, and JSON-special characters in tooltips (quotes, backslashes, newlines).
* **Compose UI coverage in `SettingsWindowSectionsTest.kt`** (`@Category(LongDuration::class)`):
  * Asserts the `Desktop & Startup` card renders in order, displays the `Start on login` toggle (`testTag("autostart_switch")`) and panel command helper, and toggles autostart cleanly against an injected temp `DesktopAutostart`.

### Existing Tests Updated
* **`shared/src/test/kotlin/com/weatherwidget/shared/settings/SettingsSectionTest.kt`**: update platform-exclusive assertion to expect `DESKTOP_INTEGRATION` as the intentional desktop-only section.
* **`app/src/test/java/com/weatherwidget/util/HardcodedUserFacingStringTest.kt`**: add `"Desktop & Startup"` canonical `SettingsSection` title to the allowlist.
* **`desktop/src/test/kotlin/com/weatherwidget/desktop/PanelIpcServerTest.kt`**: keep all existing tests passing and add coverage for `findGenmonPluginId` matching both `genmon-weather-bin` and `weather-widget-panel` command strings.

### Runtime, Packaging & End-of-Task Gate
1. Build `.deb` with `./gradlew :desktop:packageDeb -PpublicBuild` and verify via `dpkg-deb -c` that `/opt/weather-widget-desktop/lib/app/resources/weather-widget-panel`, `/usr/bin/weather-widget-panel`, and `/usr/bin/weather-widget-desktop` are present and executable.
2. Run `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh` (full JVM + emulator gate + live desktop deploy).
3. Verify live against the running desktop daemon:
   * Run `genmon/weather-widget-panel` with no args, `--format waybar`, `--format polybar`, `--format plain`, `--format json`, and `--show`.
   * Open Desktop Settings visually and verify the **Desktop & Startup** card renders cleanly and reflects the existing autostart state without clobbering the dev launcher.
