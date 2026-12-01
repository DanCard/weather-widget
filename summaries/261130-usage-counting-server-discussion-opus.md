# Usage counting server — discussion (no code changes)

_Date: 2026-11-30 · Model: Opus 5.5_

## User prompts

1. "I wanted to impliment a usage counting server. How does that sound?"
2. "I don't want an ID from user. Can we track by ip addr? Are there other tracking markers to use?
   Are there free servers? Can I use my home computer? O.k. if it fails when my computer is asleep?"
3. "write session summary to summaries dir. Append file name with "-opus"."

## Evidence gathered

1. `PRIVACY_POLICY.md` says the app "has no weather server of its own" and has "no accounts, ads,
   usage-analytics service". A usage server would require a policy update.
2. `app/build.gradle.kts:494` deliberately omits firebase-analytics (Crashlytics only) to keep the
   Play Data Safety form simple.
3. `UsageStatsActivity` already records API/network usage locally on each device; nothing leaves it.
4. `notes/260529-monetization-strategy.md` notes the app has no server costs today.

## Points discussed

1. **Existing alternatives:** Play Console (installs, active devices, versions), Crashlytics
   crash-free users, and APT repo access logs for desktop may answer "how many users" with no server.
2. **IP tracking rejected as a counter:** carrier-grade NAT undercounts, Wi-Fi/cellular switching
   overcounts, and IPs are personal data under GDPR.
3. **Recommended: count pings, not people.** Each install sends one ping per day, with the "already
   reported today" check enforced by a local date on the client. Payload is `{platform, appVersion, day}`.
   There's no ID, the IP is never stored, and the server only increments counters. Trade-off: daily
   active installs only, with no unique-user counts across days.
4. **Avoid fingerprinting** (model/screen/OS combos): Google Play treats it as tracking.
5. **Free hosting:** Cloudflare Workers + D1 (recommended, always on), Google Apps Script → Sheet,
   Oracle Cloud Always Free VM.
6. **Home computer:** viable via Cloudflare Tunnel or Tailscale Funnel (no open ports, home IP hidden).
7. **Server asleep is acceptable** if the client keeps "last successfully reported day", retries on the
   next worker tick, and sends the reported day in the payload so late pings land on the right date.
   Pings are lost only for installs that are active solely on days the server is off the whole day.
8. **Architecture notes:** put the ping runner in `:shared` with platform Hosts. On Android,
   piggyback on the existing `WeatherWidgetWorker` tick rather than adding a new unique-work job. Add
   a Settings opt-out on both platforms (`activity_settings.xml`, `SettingsWindow.kt`).
9. **Process:** this is a significant change under AGENTS.md rule 2, so it needs a plan in `plans/`
   and approval before implementation.

## Open decisions (user)

1. Hosting: Cloudflare Worker vs. home computer behind a tunnel.
2. Goal of the counts: users only, feature/source usage, or provider-quota usage.
3. Final privacy-policy wording and Play Data Safety classification.

## Outcome

No code, docs, or plans were changed. Next step: the user picks a host, then a plan is written to `plans/`.
