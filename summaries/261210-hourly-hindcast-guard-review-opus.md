# Session Summary: Review of the Uncommitted Hourly Hindcast Guard `+2 h` Change

Follow-up review, then completion, of the change described in
[261210-hourly-hindcast-guard-plus-2h-margin-neon.md](261210-hourly-hindcast-guard-plus-2h-margin-neon.md)
(evidence, DB queries, and the original verification live there). 

## How to Resume This Session

From the repository root:

```bash
cd /home/dcar/projects/weather-widget
claude --resume 23013dd6-32ae-443f-a91a-f5a0a3350fe3
```

- `claude --continue` also works if no newer Claude Code conversation was started in this directory.
- Transcript: `~/.claude/projects/-home-dcar-projects-weather-widget/23013dd6-32ae-443f-a91a-f5a0a3350fe3.jsonl`
- Web session: https://claude.ai/code/session_01SrtiTbAe5V3NDjS8p2ePi6
- **State:** decided and implemented (see Outcome). Tested and deployed, **not committed**.

## User Prompts

1. `what do you think of current change not committed yet?`
2. `The goal is to allow less slip in.  Does this change do that or does it do something else or more?`
3. `I'm confused.  This seems overly complicated.  Thoughts to make it simple?`
4. `Why 6 hours: I want to evaluate forecasts, not very near forecasts.  In other words changing the forecast at 4 am for a low a couple of hours later seems like cheeting.`
   `Why 8 hours: There was a problem if there wasn't a recent forecast, the cheeting forecast wasn't used.  So instead of using a very stale forecast might be better to use the cheet forecast instead.`
5. `write a session summary to summaries/ dir.  Include instructions how to resume this session.  Append the file name with "-opus".`
6. `What do you think is the correct next step?`
7. `yes.  Delete the slider in settings.`

## The Change Under Review (uncommitted)

- `HindcastGuard`: new `HOURLY_EXTRA_PRIOR_AGE_HOURS = 2` and `hourlyMaxPriorAgeMs`
  (slider + 2 h while enabled, 0 when off).
- `SettledForecastPick.pick` / `backfillOrder`: the default age changes from `maxPriorAgeMs` to
  `hourlyMaxPriorAgeMs`, which is 8 h by default.
- Tests: new `HourlyForecastStitcherTest` case (the 12-10 Tomorrow.io 07:00 replay);
  `ElapsedHourRecoveryTest` now expects 1a/2a to keep the evening forecast and 3a/4a to take the
  refresh; the stale prior in `StitchedHourlyReadContract` moves from 8 h to 9 h old.
- `arch/forecast-and-observation-cadence.md` documents the hourly 8 h.

## Review Findings

1. **Correct and safe.** `HistorySnapshotRetention` keeps the newest pre-hour row and the earliest
   post-hour row whatever the age, so a longer guard never reads pruned rows. Guard off (0 h) still
   means off.
2. **The contract test no longer tells old and new code apart.** A 9 h prior is stale under both 6 h
   and 8 h. Suggested: add a case where a 7 h-old prior holds. This contract runs on real SQLite on
   both platforms.
3. **Side effects.** `CurrentTemperatureResolver` and `DailyNoonCloudCover` also call
   `SettledForecastPick.pick` with the default, so both silently move to 8 h too.
4. **The +2 h applies to all 24 hours,** not only the 07:00–08:00 winter low that motivated it.
5. **Hourly and daily can disagree.** Example: a 23:30 fetch is 6.5 h before the 06:00 daily cutoff,
   so the daily low rejects it, but it is 7.5 h before 07:00, so the hourly graph keeps it. The two
   only agree when the fetch is at 00:00 or later.
6. **The slider label "Max forecast age 6 h" is wrong for hourly,** which is now 8 h.

## Does it "allow less slip in"?

Yes. A longer max prior age can only reduce how often a hindcast is used. Only started hours whose
prior is 6–8 h old change: they keep that forecast instead of the first hindcast. Rain and the
daily low/high are unchanged.

## Clarifying the User's Two Reasons

The code has three separate rules:

| Rule | Where | What it does |
|---|---|---|
| **No-cheating line** | Live views (`SettledForecastPick`, `SameDayExtremeCutoff`) | Honest = fetched before the hour starts (hourly) or before 06:00/16:00 (daily). **No minimum lead:** a 4 am fetch counts for a 7 am hour and for the daily low. |
| **Staleness fallback** (`HindcastGuard`, the slider) | Live views | If the last honest forecast is more than N h old (or missing), use the first hindcast. |
| **Minimum lead time** (`AccuracyBreakdown.LEAD_TIME_HOURS = 6`) | 30-day accuracy table only | Cutoffs 00:00 (lows) / 09:00 (highs), so near-term fetches don't score. |

- Reason 1 ("4 am → 7 am low is cheating") is about **minimum lead time**. For scoring it is already
  enforced by `AccuracyBreakdown`. Live views have no such rule, and the 6 h guard never provided
  one. (Correction: during the session I said no rule anywhere required lead time; I had missed
  `AccuracyBreakdown`.)
- Reason 2 ("prefer the cheat over a very stale forecast") is the **staleness fallback**. Raising N
  from 6 to 8 goes the *other* way: it keeps more stale forecasts and uses fewer cheats. That is a
  legitimate trade-off, but it is "fewer cheats", not "less stale".

## Simplification Proposed, Then Retracted

I first suggested dropping the +2 h and using one age N for hourly and daily (slider at 8 h, or
default 8). **That was wrong:** the daily low measures age at 06:00 but hourly measures it at each
hour (07:00, 08:00), so with one N a 22:30 fetch is 7.5 h old at 06:00 (daily keeps it) but 8.5 h at
07:00 (hourly takes the hindcast). That is the original 43.1-vs-42.4 split again, just at a
different fetch time. The +2 h is exactly the 06:00 → 08:00 gap: any fetch the daily low keeps is
also kept for the morning hours. What remains is the milder reverse case (a 23:00–00:00 fetch is
kept by hourly, rejected by daily).

The user's "no near forecasts" reason is already covered where it matters (the accuracy table's
`LEAD_TIME_HOURS`), so no minimum lead time was added to live views.

## Outcome (user: "yes. Delete the slider in settings.")

Kept the 6 h daily / 8 h hourly guard and removed the temporary Settings → Experimental slider on
both platforms:

- `HindcastGuard` is now constants: `MAX_PRIOR_AGE_HOURS = 6`, `HOURLY_EXTRA_PRIOR_AGE_HOURS = 2`,
  `maxPriorAgeMs`, `hourlyMaxPriorAgeMs`. The setter, `enabled`, `formatMaxPriorAge`, and the 0 h
  "off" mode are gone (`SameDayExtremeCutoff.Reason.GUARD_OFF` removed; `SettledForecastPick` no
  longer special-cases 0; rain uses a fixed `RAIN_MAX_PRIOR_AGE_MS = Long.MAX_VALUE`).
- Removed: `DisplaySettings.hindcastMaxPriorAgeHours` / `HINDCAST_MAX_PRIOR_AGE`,
  `SettingsSection.EXPERIMENTAL`; on Android the layout card, the `experimental_title` and
  `hindcast_guard_*` strings in all 20 locale files, `setupHindcastGuard`, the prefs accessors and key,
  and the startup wiring in `WeatherWidgetApp`; on desktop `HindcastGuardSlider`, the
  `DesktopSettings` field, the `DesktopActualsPreference` publish, and the bug-report line.
  Old configs still load (`ignoreUnknownKeys`); a stored Android pref value is simply ignored.
- Tests: deleted `HindcastGuardSettingRoboTest`, `DesktopHindcastGuardSettingTest`, and the three
  guard-off tests; `HistorySnapshotRetentionTest` checks the fixed age; **added** the contract case
  `a past hour keeps a 7 h-old prior over the first hindcast` (real SQLite on both platforms, fails
  at 6 h).
- Docs: `arch/forecast-and-observation-cadence.md` (fixed ages, slider removed 2026-12-10) and
  `arch/data-pruning.md`.

### Verification

- `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`: 7,812 JVM tests passed;
  133/133 emulator tests on `Generic_Foldable_API36`; `installDebug` on 2 devices (emulator + Pixel
  7 Pro; Fold-4 not attached); desktop rebuilt and showed its window.
- Emulator Settings scrolled to the bottom: ends at **Header**, no Experimental card.
- Desktop autostart log: no config errors.
- **Not committed.** Fold-4 still needs `./gradlew installDebug` when it is connected.
