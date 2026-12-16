# APT Repository (Debian/Ubuntu install)

The desktop app is distributed as a flat, GPG-signed apt repository whose files are **GitHub
Release assets** under the fixed tag `apt` — nothing is committed to any git branch, and the
`.deb` (>100MB, too big for git) lives outside the source tree entirely. Works on any Debian
testing/stable or Ubuntu machine (amd64).

## Installing (end users)

```bash
curl -fsSL https://github.com/DanCard/weather-widget/releases/download/apt/key.gpg | sudo tee /usr/share/keyrings/weather-widget.gpg > /dev/null
echo "deb [signed-by=/usr/share/keyrings/weather-widget.gpg] https://github.com/DanCard/weather-widget/releases/download/apt ./" | sudo tee /etc/apt/sources.list.d/weather-widget.list
sudo apt update
sudo apt install weather-widget-desktop
```

Upgrades then arrive via normal `sudo apt upgrade`. The package installs both
`weather-widget-desktop` and the panel helper `weather-widget-panel` on `/usr/bin` (symlinks owned by
`dpkg`), so XFCE Genmon, Waybar, Polybar, and KDE/i3blocks panel bars work with no separate build step.

The published build ships **without** premium API keys (NWS and Open-Meteo work out of the box,
no key needed). Keys for Silurian, Tomorrow.io, WeatherAPI, OpenWeatherMap, and Google Weather
can be added in Settings.

## Publishing a release (maintainer)

1. Bump `packageVersion` in `desktop/build.gradle.kts`.
2. Run `scripts/apt-repo-publish.sh`.

The script builds the `.deb` with `-PpublicBuild` (bakes **no** API keys — and refuses to
publish if any leak in), assembles the flat repo (deb + `Packages.gz` + signed `InRelease`),
and uploads everything as assets on the `apt` release tag via `gh`, clobbering the indexes.
apt clients see the new version on their next `apt update`.

- **Do not delete the `apt` release/tag** — client sources.list files point at its asset URLs.
- Signing key: local GPG key `4A3DA6424F158FB45EC45ACCEED6F5FF6C716C97`
  ("Weather Widget APT Repo") — no passphrase, lives in `~/.gnupg` on the dev machine.
  Override with `APT_REPO_KEY_ID` if it is ever rotated (re-publish `key.gpg` and tell users
  to re-run the keyring download).
- Layout is flat (no `pool/`/`dists/`): release-asset URLs have no subdirectories, and with a
  single package the Debian-style nesting buys nothing. `Packages` records each `.deb` path
  (`./weather-widget-desktop_<ver>_amd64.deb`) explicitly, so apt never assumes structure.
- Old-version debs stay downloadable as assets but drop out of `Packages`, so apt only offers
  the latest.

## Usage signals

`scripts/github-usage.sh` prints a four-line summary of GitHub usage signals. Add `-v` for the full
breakdown: download counts for each release asset, plus daily repository traffic (clones, views,
referrers, popular pages) for the last 14 days.

- **`.deb` downloads** are real apt installs and upgrades. Each version is a new asset name, so its
  count adds up over the life of that version.
- **`InRelease` / `Packages.gz`** count `apt update` fetches (or crawlers) since the last publish.
  `--clobber` re-uploads them, which resets their counters to zero.
- **Clones** come mostly from bots. Traffic data needs push access, and GitHub keeps only 14 days of it.

`--record` appends a snapshot to `~/.local/share/weather-widget/github-usage.tsv` (override with
`GITHUB_USAGE_LOG`). Record before publishing if you want to keep the index counts and older traffic.
