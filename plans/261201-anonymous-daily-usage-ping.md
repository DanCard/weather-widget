# Anonymous daily usage ping

_Date: 2026-12-01 · Status: proposed, awaiting approval_

## Goal

Answer "is the desktop app used by anyone besides me?" (and the same for Android), without user IDs
or stored IPs. Prior discussion: `summaries/261130-usage-counting-server-discussion-opus.md`.

## Evidence already available (no code)

GitHub release-asset download counts on tag `apt`, queried 2026-12-01 22:33 UTC:

1. Every `weather-widget-desktop_*.deb` ever published: **0 downloads**. These assets are never
   overwritten, so their counts are cumulative. No one has installed or upgraded through apt.
2. `InRelease`: 15 hits since it was re-uploaded at 07:48 UTC today. `Packages.gz`: 2.
   The dev machine has no apt source for the repo, so these hits came from somewhere else:
   `apt update` on another machine, or crawlers. `--clobber` resets these counters on every publish.
3. Repository traffic over 14 days: 114 unique cloners (mostly bots, usually), 5 unique viewers,
   with referrers Google (2) and reddit.com (1).

Limit: these numbers count downloads, not running installs. Building from source shows up only as
an anonymous clone.

## Design

1. **Payload:** `POST {platform: "android"|"desktop", appVersion, day: "YYYY-MM-DD"}`. No install ID,
   no location, no API-source list, no device model (Play treats that as fingerprinting).
2. **Client rule (`:shared` `UsagePingRunner`):** send at most one ping per local day. Store
   `lastReportedDay` only after a 2xx response. On failure, retry on the next tick. Each ping carries
   the day it reports, so a late retry is counted on the right date. Use a 5 s timeout and never
   block a fetch or a render. Log the outcome at `Log.d` (one line per day).
3. **Host interface:** `isEnabled()`, `lastReportedDay()` / `setLastReportedDay()`, `appVersion`,
   `platform`, `today()`. The runner owns the gate, the retry, the HTTP call (Ktor), and logging.
4. **Android:** call the runner from the existing `WeatherWidgetWorker` tick. No new WorkManager job.
   Store state in widget prefs.
5. **Desktop:** call the runner from the existing hourly housekeeping loop. Store state in desktop
   settings.
6. **Setting:** "Send anonymous daily usage count", on by default, in `activity_settings.xml` and
   `SettingsWindow.kt`, with a one-line explanation. Debug builds and the dev machine set this off,
   or send `"dev": true`, so the developer's own installs are not counted.
7. **Server: Cloudflare Worker + D1** (recommended: free, always on, no home-network exposure).
   Table `daily_counts(day, platform, app_version, count)` with
   `INSERT … ON CONFLICT DO UPDATE SET count = count + 1`. The worker never writes the IP to storage
   or logs. A `GET /stats` endpoint protected by a token returns the counts. Source lives in `server/`
   in this repo, deployed with `wrangler`.
   - Alternative: a home PC behind Cloudflare Tunnel. This works because clients retry, but it adds
     a service to keep running.
8. **Abuse:** counts can be inflated by anyone who reads the source. That is acceptable for a
   curiosity metric. Reject unknown platforms and malformed days.

## Docs and policy

- `PRIVACY_POLICY.md`: replace "no usage-analytics service" with an exact description of the ping
  and the opt-out.
- Play Data Safety: "App info and performance → other", not linked to a user, not used for tracking.
- New `arch/usage-ping.md`, linked from `arch/ARCHITECTURE.md` and `arch/operations.md` (how to read
  the stats).

## Tests

1. `:shared` JVM: `UsagePingRunner` with a fake host and a Ktor `MockEngine`. Cases: one ping per day,
   no state change on failure, retry carries the original day, disabled sends nothing.
2. Integration: the runner wired to the desktop SQLite or settings host plus the Ktor pipeline.
   Android: a Robolectric test of the worker → runner → prefs host path.
3. Worker: a `wrangler`/Miniflare test for increment, validation, and stats auth.
4. Verification: an emulator and the desktop app each send one ping (seen in `/stats` and `app_logs`),
   and a second tick the same day sends nothing.

## Open decisions

1. Host: Cloudflare Worker (recommended) or home PC.
2. Default: opt-out (on by default; recommended, because opt-in counts mostly measure who opens
   Settings) or opt-in.
