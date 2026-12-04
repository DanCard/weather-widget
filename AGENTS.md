# Weather Widget agent guide

Weather Widget is an Android home-screen widget and Linux desktop app. The Gradle modules are
`:app` (Android), `:shared` (pure JVM weather logic and API clients), and `:desktop` (Compose for
Desktop). Keep user-visible behavior consistent across Android and desktop unless the user explicitly
limits a task to one platform.

## Working rules

1. **Verify before diagnosing or changing behavior.** Use logs, database queries, screenshots, API
   responses, or targeted instrumentation. Do not guess what ran or what a widget displays. If the
   database or logs are not accessible, stop and ask for the exact missing command or data. When the
   user says the widget still looks wrong, the emulator/device screenshot and renderer logcat outrank
   code inspection; add targeted logging before choosing a fix.
2. **Plan significant changes; just describe small ones.**
   - **Significant** (plan file in `plans/`, present evidence/root cause/fix, wait for approval):
     new features or UI, graph label placement or collision rules, schema/migration changes,
     new or restructured shared runners/Hosts, changes to a rule's logic or ordering, fixes whose
     root cause is still uncertain, or work spanning more than a few files beyond tests and docs.
   - **Small** (no plan file): tuning a constant or list (timeouts, retry delays, cadences,
     thresholds, font sizes), adding or adjusting logging, a localized fix with a verified root
     cause, and test-only or doc-only changes. Give the evidence and the one-line change in chat.
     If the user already asked for it, proceed; otherwise ask once and continue on "yes".
   - Exempt entirely: routine releases and single-purpose instructions ("run tests", "commit").
   - Small changes still follow rules 3 and 9 and the Definition of Done (device/desktop
     verification, living docs, tests).
   After approval, continue through verification without unnecessary check-ins.
3. **Verify runtime changes on a device/emulator or in the desktop app.** A successful build alone
   does not prove rendering, scheduling, persistence, or interaction behavior.
4. **Do not commit unless explicitly requested.** Never make mid-task commits.
5. **Preserve user state.** Never uninstall the app or clear app data (`adb uninstall`,
   `pm uninstall`, `pm clear`) without explicit user instruction. This destroys widget bindings and
   customized placements.
6. **Do not cancel a running `WeatherWidgetWorker`.** Immediate unique work uses `KEEP` or
   `APPEND_OR_REPLACE`, never `REPLACE`; delayed work may use `REPLACE`, and periodic work uses
   `UPDATE`. Cancellation can cause a native ART crash that bypasses the JVM crash logger. See
   [operations](arch/operations.md) for diagnosis and safe recovery.
7. **Leave `leaveApksInstalledAfterRun` enabled.** Removing it can uninstall test APKs and remove
   home-screen widgets.
8. **Never run `./gradlew connectedDebugAndroidTest`.** It targets every connected device, including
   physical phones, and can remove their widgets. Use `./scripts/emulator-tests.sh` instead.
9. **Keep living documentation current.** Whenever behavior, cadences, timeouts, retries, schemas,
   or workflows change, check `arch/` (including `arch/ARCHITECTURE.md` and the relevant topic doc)
   and update it in the same change.
10. **Always fix test flakes.** Never dismiss or simply re-run past a flaky test failure, even if
    it looks unrelated to the current change. Investigate its root cause from logs/code and fix it.

### Definition of Done (before reporting completion)

- [ ] **Shared code maximized** — any rule, availability/routing decision, UI state machine,
  formatting, legend/display model, or visual style constant used by both platforms lives in
  `:shared` (with `:app` and `:desktop` kept as thin UI/storage/lifecycle shells).
- [ ] **Integration test included** for multi-component changes (real SQLite DAO, Ktor pipeline, or
  shared runner + platform host), not only mocked/in-memory unit tests.
- [ ] **Living docs checked & deduplicated** (`rg` `arch/` for affected constants/behaviors, update the
  single canonical doc, and link from other docs rather than repeating numbers).
- [ ] **Doc names & links verified** when a doc's scope outgrows its filename.
- [ ] **End-of-task gate run** (`./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`
  for cross-platform changes).

## Architecture rules

- **Always maximize shared code in `:shared`.** Never write parallel Android and desktop copies of
  logic that can live in pure JVM Kotlin. This applies not only to weather runners (windows, source
  scope, ordering, gates, and logging) with platform `Host` adapters, but also to **UI/interaction
  state machines, feature availability and routing rules, playback/zoom loops, readout/unit/time
  formatting, legend/display models, and shared visual constants** (colors, radii, stroke widths,
  thresholds). Keep `:app` and `:desktop` as thin shells for Android/Compose rendering, platform
  storage, localization templates, and lifecycle. When touching existing duplicated code on both
  platforms, actively consolidate it into `:shared` rather than editing both copies in parallel.
  A shared planner with substantial per-platform glue is not sufficient.
- `:shared` must remain free of Android `Context`, Room, RemoteViews, and widget preferences.
- `:app` owns Android lifecycle, Room, Hilt, scheduling, activities, and RemoteViews glue.
- `:desktop` owns Compose UI and Linux integration, using its desktop SQLite host implementations.
- Mirror feature, preference, default, and settings-layout changes on both platforms. In particular,
  keep `activity_settings.xml` and `SettingsWindow.kt` consistent.
- Preserve location identity: coordinate-keyed writes and reads must follow the shared `LocationMatch`
  quantization and site-matching rules.

See [architecture](arch/ARCHITECTURE.md) for the current structural map.

## Code and persistence conventions

- Use idiomatic Kotlin, data classes for values, constructor injection, structured coroutines, and
  `suspend` functions for asynchronous work.
- Use `goAsync()` for non-trivial `BroadcastReceiver` work and finish the pending result in `finally`.
- Do not silently swallow exceptions. Preserve cancellation and log other failures with context.
- Define `private const val TAG = "ClassName"` where appropriate and keep useful diagnostic logging.
- Use `Log.v` for high-frequency render/tick/poll traces; VERBOSE stays out of the persistent DB log.
  `Log.d` and above may persist to `app_logs`, so keep those events sparse and queryable. Use
  `Log.e(TAG, message, exception)` for errors.
- Log important state transitions and API calls through the existing logging facilities.
- Add a Room migration for every Android schema change and make the corresponding desktop SQLite
  schema/migration change. Keep exported Room schemas current and test migrations with real SQLite.
  The authoritative definitions are `WeatherDatabase.kt` and `DesktopWeatherDatabase.kt`; do not copy
  their version numbers into documentation.
- Add migrations rather than relying on destructive fallback for normal upgrades.
- Migrations must run on `minSdk`'s SQLite, which ships with the OS. Recreate the table instead of using
  `ALTER TABLE ... RENAME COLUMN` or `DROP COLUMN`. `MigrationSqliteCompatGuardTest` enforces this.

## Build and test

Use Java 21 and plain `./gradlew` commands:

```bash
./gradlew assembleDebug                 # Android debug APK
./gradlew installDebug                  # install on connected targets
./gradlew :desktop:createDistributable  # desktop app used by autostart
./gradlew :desktop:run                  # desktop development run

./scripts/unit-tests.sh                 # JVM tests in all modules
./scripts/emulator-tests.sh             # instrumented tests on connected emulators
./scripts/staggered-tests.sh            # full JVM + emulator gate
./scripts/staggered-tests.sh --install  # install only after the gate passes
./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh  # end-of-task cross-platform gate + deploy
```

Prefer pure JVM tests, Robolectric for Android dependencies, and instrumented tests only for real
rendering, view/RemoteViews behavior, or SQLite migrations. Prefer thorough automated tests—including
integration tests across collaborating components (such as real SQLite DAOs, Ktor client pipelines,
or shared runners wired to platform hosts)—rather than relying only on isolated or mocked unit
tests. Every test must follow the repository's
category rules. Use `scripts/emulator-tests.sh -c <fully.qualified.TestClass>` for focused device
iterations. Do not run `installDebug` concurrently with instrumentation. Leave diagnostic logging
messages in tests; they are helpful and don't cause harm. See
[testing strategy](arch/testing-strategy.md) for categories, runner behavior, and focused commands.

## Runtime and release references

- [Operations](arch/operations.md): device evidence, debug adb hooks, desktop command-line hooks, source toggles, worker
  recovery, desktop autostart/single-instance behavior, and releases.
- [Forecast and observation cadence](arch/forecast-and-observation-cadence.md): forecast cadence,
  worker ticks, observations, and repaint behavior.
- [Retention and pruning](arch/data-pruning.md): active data, settled history, and snapshot cleanup.
- [Daily-history extremes](arch/daily-history-extremes.md): actuals provenance and accuracy baselines.
- [APT repository](docs/APT_REPO.md): desktop installation and publishing.

When changing documented behavior, update the relevant living document in the same change.

## Documentation and commits

- Write a plan to `plans/` (`YYMMDD-kebab-title.md`; `performance/` for performance
  investigations) only for significant changes as defined in rule 2. Do not overwrite an
  existing plan.
- Dated plans, summaries, notes, and session logs are historical records, not current documentation.
  Link to them for evidence without treating their old behavior as authoritative.
- Plans and session logs include the user's prompts verbatim in a `## User Prompts` section near the
  top (a numbered list, one entry per prompt), updated as later prompts in the session refine the plan.
  Prefer numbered lists for long sequences.
- Commit messages use an imperative summary under 72 characters followed by a concise bulleted body
  that **leads with high-level, user-visible improvements and outcomes** (what got better and why)
  rather than exhaustive mechanical file/class listings. Keep implementation details brief, reference
  associated plan paths, and include a short Verification summary when tests/runtime checks were run.
