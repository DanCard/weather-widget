# Usage Counting Server Discussion (2026-11-30)

## User Prompts
1. "I wanted to impliment a usage counting server.  How does that sound?"
2. "Can we track by ip addr?  Are there other tracking markers to use?  Are there free servers?  Can I use my home computer?  O.k. if it fails when my computer is asleep?"
3. "write session summary to summaries dir.  Append file name with "-neon"."

## Summary of Discussion

### Design & Architecture
- Discussed adding a lightweight usage-counting server for `:app` (Android) and `:desktop` (Linux), with client-side ping logic suited for `:shared` (which already uses Ktor) behind a `Host` or settings opt-out flag.
- Clarified scope questions: what to count (daily/monthly active installs vs. specific events), hosting target, privacy/opt-in toggle (`activity_settings.xml` and `SettingsWindow.kt`).

### Tracking Markers
- **IP address:** Not recommended as a primary identifier because mobile IPs change frequently, shared/CGNAT IPs conflate multiple users, and storing raw IPs has privacy implications.
- **Recommended marker:** A random per-install UUID generated on first launch and persisted locally, paired with non-identifying metadata such as `platform` (`android` / `desktop`), `appVersion`, and optional `source` or `widgetCount`.

### Hosting Options
- **Free cloud tiers:** Cloudflare Workers + D1/KV (always on, 100k requests/day free), Firebase / Google Cloud Run, or Render / Fly.io / Supabase.
- **Home computer:** Viable if the client treats telemetry as best-effort (short timeout, e.g., 3–5s, never blocking widget updates or UI, ignoring failures when the host is asleep).
  - Tracking `lastSuccessfulPingDate` allows the client to skip redundant daily pings and naturally catch up when the home PC wakes up.
  - Exposing the home server safely without router port-forwarding can be done via Cloudflare Tunnel (`cloudflared`).

## Files Changed
- Added [261130-usage-counting-server-discussion-neon.md](file:///home/dcar/projects/weather-widget/summaries/261130-usage-counting-server-discussion-neon.md)
