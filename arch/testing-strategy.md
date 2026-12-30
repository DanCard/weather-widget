# Testing Strategy

Use the lightest framework that can exercise the behavior. An integration test is defined by what it connects, not by its framework: a test that connects two or more components is an integration test whether it uses plain JUnit, Robolectric, or Android instrumentation.

## Choose the test layer

1. **Pure JVM first.** Put logic with no Android dependency in `test/` and test it with plain JUnit. Extract pure decisions from Android glue when that gives a meaningful test without reproducing platform behavior. Use `runTest` for coroutine tests.
2. **Robolectric for Android dependencies.** Use it for `Context`, `SharedPreferences`, Room, resources, receivers, and Android-facing coordination that needs the Android API but not real device rendering. In `:app`, extend `com.weatherwidget.test.RobolectricTest` when its defaults fit; it supplies `RobolectricTestRunner`, `@Config(sdk = [35])`, and `LongDuration`. Obtain context with `ApplicationProvider.getApplicationContext()`.
3. **MockK for collaborators the test does not care about, never for the thing under test.** MockK is available in `:app` and `:desktop`; `:shared` has none and stays that way. A relaxed mock is fine for a constructor dependency the test ignores (a log DAO, an API client that must not be called). The object whose behavior the test names is real: the real class with an in-memory Room database, a mock HTTP engine, or a fake. Verifying a call is the right assertion when the outcome is a call (which source is fetched, which work is enqueued, as in `UIUpdateReceiverTest` and `CurrentTempUpdateSchedulerTest`); pair every "never called" check with a case where the call does happen, in a scenario that reaches the same code. Undo `mockkObject`/`mockkStatic` in `@After`. Do not use mocks to simulate launcher sizing, canvas output, or other platform behavior whose real result is the thing under test.
4. **Instrumented tests for real Android behavior.** Use `app/src/androidTest/` for real `Canvas`/`Bitmap` rendering, `RemoteViews` and `performClick`, real `View.measure`/`layout`, and real SQLite migrations. Add a Robolectric counterpart when the same behavior can usefully be covered on the JVM; instrumentation remains the authority for actual rendering and platform integration.

A single-component Robolectric test can be a unit test; a multi-component plain-JVM test can be an integration test. Prefer descriptive backtick test names and cover both happy paths and edge cases. Leave diagnostic logging messages in tests; they are helpful and don't cause harm.

Test mode redirects the database and preference files, and WorkManager's queue outlives the test process. `WidgetWorkScheduler.enqueueFullSync` therefore queues under `testScopedWorkName` (`<name>_test`), so a leftover test job cannot take a real sync's place. A test that reads one of those names in test mode must use the helper too.

## What makes a test worth keeping

A test earns its place by failing when the behavior it names is wrong. Apply these checks when writing or reviewing one:

1. **It fails on the old code.** A test added with a fix must fail before the fix. A test for a provider-field or rule interpretation must use a case that tells the competing readings apart; a case every reading passes proves nothing.
2. **It asserts an outcome.** Assert on returned values, stored rows, rendered geometry, or enqueued work. A test that only runs code, wraps the call in an empty `catch`, or only verifies that a relaxed mock was not called in a scenario that never reaches it, passes whatever the code does. Abstract contract subclasses are the exception: they inherit their assertions.
3. **It names one behavior.** The backtick name states the rule, and a failure message says which input broke it.
4. **It is not a copy.** When a rule moves into `:shared`, its rule tests move with it. The platform keeps only tests of its own `Host` and glue.
5. **Source-reading guard tests back a behavioral test.** A guard that scans `src/main` text enforces a structural rule (a call-site allowlist, a banned SQL form). It does not prove the behavior, so pair it with a test that does.

Delete or merge a test that fails these checks; a test that cannot fail costs run time and gives false confidence. Deleting a test is a reviewed change: say in the commit which other test covers the behavior, or that nothing needs to.

## Time and network in tests

- **No sleeps to wait for work.** Use `runTest` virtual time (`advanceTimeBy`, `advanceUntilIdle`) for coroutines, and a latch or `CompletableDeferred` with a timeout for real threads. `Thread.sleep` is acceptable only where the thing under test is wall-clock time itself, such as two rows needing distinct timestamps, and the sleep says so in a comment.
- **Tests use fixtures, not the network.** API clients are tested against a mock engine with recorded responses. Parallel fetches need a concurrent capture list.
- **Liveness tests are the one exception.** A `*LivenessTest` checks that a real provider endpoint still answers in the shape the parser expects; it never tests app logic. It is categorized `LongDuration`, and it calls `assumeTrue` to skip, not fail, when the network or the provider is unreachable. `AviationWeatherLivenessTest` shows the pattern. A skipped liveness test is not evidence that the provider is healthy.

## Mutation testing

`./gradlew :shared:pitest` runs Pitest over `:shared`: it changes the compiled code one small step at a time and reports each change no test noticed. It is manual and report-only; no script or gate runs it, and it takes about four minutes for the module. Use `-PpitestTarget='com.weatherwidget.shared.graph.*'` for one package, then `scripts/pitest_summary.py` (or `--class Name` for one class's survivors). The HTML report is in `shared/build/reports/pitest/`.

Read the score as a floor: only `:shared`'s own tests run, so a mutant killed only by an app or desktop test still counts as surviving. A class with high line coverage and low test strength is run by tests that do not check its result.

## Shared Host contract tests

Shared runners own cross-platform rules; Android and desktop implement their `Host`/`Store` ports. Test both sides of that boundary:

- Put an abstract JUnit contract in `shared/src/testFixtures/kotlin/com/weatherwidget/shared/contract/` for every shared runner `Host` or `Store` port.
- Extend it in `app/src/test/` against the real Room implementation, normally with Robolectric and an in-memory test database.
- Extend the same contract in `desktop/src/test/` against the real desktop SQLite implementation and a temporary database.
- Categorize each concrete subclass in its own module. The abstract fixture itself is not a standalone test class.
- Keep runner-rule tests separate: fakes are useful there, but they do not prove that either platform's SQL implements the port correctly.

`desktop/src/test/kotlin/com/weatherwidget/desktop/HostContractCoverageTest.kt` enforces this arrangement. Its `PENDING` set is empty and may only shrink; adding a new shared port without both concrete contract suites fails the test. `ForecastPersistHostContract` and its `RoomForecastPersistHostContractTest` / `DesktopForecastPersistHostContractTest` subclasses show the pattern.

## Required categories

Every test class in **all three modules** must declare exactly one category. Validation runs before each module's test tasks and rejects missing, duplicate, multiple, or unknown categories. The validators scan `*Test.kt` and `*Benchmark.kt` in each module's test source tree.

Duration buckets use the class's measured wall time: **Short < 0.2 s, Medium 0.2–2 s, Long ≥ 2 s**. App `ShortDuration` tests must be pure JVM tests without Robolectric; move Android-dependent tests to Medium or Long as measured.

| Module | Allowed categories | Markers |
|---|---|---|
| `:app` | `ShortDuration`, `MediumDuration`, `LongDuration`, **or `Localization`** | `app/src/test/java/com/weatherwidget/test/category/` |
| `:desktop` | `ShortDuration`, `MediumDuration`, or `LongDuration` | `desktop/src/test/kotlin/com/weatherwidget/test/category/` |
| `:shared` | `ShortDuration`, `MediumDuration`, or `LongDuration` | `shared/src/test/kotlin/com/weatherwidget/test/category/` |

`Localization` is a topic bucket, not a fourth duration. An app localization test declares it **instead of**, never alongside, a duration category. All app category tasks, including `testByDurationDebugUnitTest`, include Localization. The category names share the package `com.weatherwidget.test.category` in every module.

Useful Gradle tasks when not using the scripts:

| Module | One category | All categories |
|---|---|---|
| `:app` | `./gradlew :app:testShortDebugUnitTest` (or `Medium`, `Long`, `Localization`) | `./gradlew :app:testByDurationDebugUnitTest` |
| `:desktop` | `./gradlew :desktop:testShortDesktop` | `./gradlew :desktop:testByDurationDesktop` |
| `:shared` | `./gradlew :shared:testShortShared` | `./gradlew :shared:testByDurationShared` |

`:shared` is almost entirely Short; its few Medium and Long classes are desktop SQLite tests and liveness tests. Whole-module `:shared:test` and `:desktop:test` also run category validation.

### App Long bucket: work stealing

`:app:testLongDebugUnitTest[Fresh]` does not hand classes to its forks. It runs only `LongWorkStealingSuite1..4` (`app/src/test/java/com/weatherwidget/test/LongWorkStealingSuite.kt`), one per fork, and each suite claims and runs `LongDuration` classes until none are left, so every fork ends within about a second of the others. Claims are files in `app/build/long-test-claims/<task>/`, emptied at the start of every run. Classes are claimed longest first, using the durations the previous run saved in `app/build/long-test-durations/`; Gradle does not track those, so they never invalidate a cached run. Evidence and timings: `performance/261201-long-unit-test-shard-balancing.md`.

- Gradle reports each class under its own name (one XML per class) and prefixes log lines with the suite: `LongWorkStealingSuite3 > SomeTest > case PASSED`.
- `--tests` on the Long task matches only the suites, so it runs nothing. Run one class with `./gradlew :app:testDebugUnitTest --tests '*SomeTest'`.
- The class order changes from run to run, so state one class leaves in the JVM (statics, singletons, stray coroutines) can fail a different class each time. Reset that state in the class that owns or reads it; don't rely on the order.
- To diagnose a Long failure that passes alone, rebuild its fork's class sequence from the unit log (the `LongWorkStealingSuiteN >` lines before it) and replay those classes in order in one JVM, for example from a temporary test that calls `JUnitCore().run(...)` for each one. A `kotlinx.coroutines.test.UncaughtExceptionsBeforeTest` carries the stray exception as a suppressed exception. A failure that a replay can't reproduce usually comes from background work (a coroutine or provider job) that outlived its test.

## Canonical test commands

Run the full gate from the repository root:

```bash
./scripts/staggered-tests.sh
./scripts/staggered-tests.sh --sequential
./scripts/staggered-tests.sh --install
./scripts/staggered-tests.sh --emulator-args "-c com.weatherwidget.widget.SomeTest"
```

`staggered-tests.sh` currently works as follows:

- It runs all app categories plus the `:shared` and `:desktop` suites. If no emulator is running, it boots one beside the unit tests in either mode, rotating through the installed `Generic_Foldable_API36`, `Medium_Phone_API_36`, and `Pixel_Tablet_API36` targets.
- By default, the unit run also builds the app and androidTest APKs. Emulator tests start during Long's tail only after both APKs exist and Short, Medium, and Localization have reported without a failure. The emulator phase therefore never overlaps the full Short/Medium/Long/Localization load.
- A Long failure can happen **after emulator tests have already started or finished**. A Short, Medium, or Localization failure prevents the early start, and emulator tests are skipped after a failed unit run that never started them. Do not assume “unit failed” means no emulator phase ran.
- `--sequential` restores the old ordering: instrumentation starts only after all unit tests pass.
- Connected emulators run in parallel after one APK build. Transient emulator/runner disconnects are retried up to three attempts.
- `--install` defers `installDebug` until both phases pass. Do not run `unit-tests.sh --install` beside instrumentation: installation broadcasts to every connected device and can force-stop the test process.
- Logs are in `logs/staggered-tests/`, including the readable `summary-<timestamp>.log`; files older than 14 days are pruned.

For individual layers:

```bash
./scripts/unit-tests.sh                    # all app categories + shared + desktop (cached by default)
./scripts/unit-tests.sh Short              # only this app category
./scripts/unit-tests.sh Localization       # only app localization tests
./scripts/unit-tests.sh --cached           # default: allow up-to-date test tasks
./scripts/unit-tests.sh --fresh            # force app category tasks to execute
./scripts/emulator-tests.sh                # all instrumented tests on connected emulators (cached by default)
./scripts/emulator-tests.sh --fresh        # force tests to execute on emulator (bypass cache)
./scripts/emulator-tests.sh -c com.weatherwidget.util.RainAnalyzerIntegrationTest
./scripts/emulator-tests.sh -e Medium_Phone_API_36 -c com.weatherwidget.widget.SomeTest
./scripts/staggered-tests.sh --fresh       # force fresh unit and emulator test execution
```

With no arguments, `unit-tests.sh` includes all four app categories and runs `:shared:test` and `:desktop:test`. Selecting one or more categories runs only those app categories. Both `unit-tests.sh` and `emulator-tests.sh` (and `staggered-tests.sh`) report cached results per AVD when code and test inputs are unchanged (a booting/offline emulator or an unidentified AVD never hits another AVD's cache); use `--fresh` to force execution. When no emulator is running and `-e` is omitted, `emulator-tests.sh` skips as cached only after **all** installed rotating API 36 AVDs have passed on the current inputs, otherwise booting the next uncached AVD in rotation order via `scripts/lib/emulator-boot.sh` (shared with `staggered-tests.sh` and `verify-apk-dex.sh`; running on an already-open or `-e`-selected API 36 AVD also advances the rotation pointer), enables virtual AC power, and syncs the emulator clock to host time when quick-boot snapshot drift exceeds 60 s (`cmd time_detector suggest_telephony_time`). Emulator logs go to `logs/emulator-tests/`; emulators remain running after the script exits.

Before instrumenting, the gate's per-emulator path (`emulator-tests.sh`'s `verify_app_dex`) ART-verifies
the app APK with `scripts/verify-apk-dex.sh` (dex2oat `--compiler-filter=verify` on a pushed copy) and
fails that emulator's run on any `Verification error` in `com.weatherwidget`, naming the method. Release
bundles get the same check in Fastlane's `build` lane. A class is verified only when first loaded, so a rejected
class otherwise crashes only the runs that happen to load it. `staggered-tests.sh` then lists the methods
over the dex size budget (`scripts/dex-method-budget.sh`: 6,000 instructions or 150 registers) and fails
the gate when any is over; split the method rather than raise the budget (`REPORT_ONLY=1` measures
without failing). See [operations](operations.md#art-verifyerror) for diagnosis.

Test runs are serialized per checkout by `scripts/lib/test-lock.sh`, because concurrent Gradle builds of one project corrupt shared `build/` outputs. A second `unit-tests.sh`, `emulator-tests.sh`, or `staggered-tests.sh` queues for up to 6 minutes (`WW_TEST_LOCK_WAIT`), then exits 75, and a run holding the lock has its process tree stopped after 5 minutes (`WW_TEST_TIMEOUT`). `emulator-tests.sh -d` raises its own limit; raise `WW_TEST_TIMEOUT` for a cold build or a long `staggered-tests.sh`. Emulator cache hits and `--boot-only` skip the lock. Direct `./gradlew` calls and other scripts do not take it.

An emulator pass is cached only if the source fingerprint at the end of the run matches the one taken before the build, so editing during a run costs a rerun rather than recording a pass for untested code.

Always use `emulator-tests.sh` for instrumentation. **Never run `./gradlew connectedDebugAndroidTest` directly**: it targets **all** connected devices, including physical phones, and can remove their widgets.

### Old-Android compatibility targets

`Medium_Phone_API_28` (SQLite 3.22) and `Medium_Phone_API_30` (SQLite 3.28) catch failures that the API 36 targets cannot, because Android's SQLite ships with the OS and `minSdk` is 26. They are not in the `staggered-tests.sh` boot rotation; start them before a run that touches migrations or SQL. Connected emulators all run in parallel. To target one, set `EMULATOR_TESTS_TARGET_SERIAL=<serial>`: `-e` is ignored while any emulator is already running.

`MigrationSqliteCompatGuardTest` rejects `ALTER TABLE ... RENAME COLUMN` (needs SQLite 3.25) and `DROP COLUMN` (needs 3.35) on every unit run. Recreate the table instead, as `MIGRATION_81_82` does. Tests that read REAL columns with `getString()` should use non-whole values, because API 28 returns `"70"` where newer Android returns `"70.0"`.

`gradle.properties` sets `android.injected.androidTest.leaveApksInstalledAfterRun=true`, and `emulator-tests.sh` preserves APKs by default. Keep that protection: uninstalling the app removes launcher widget instances. See [operations.md](operations.md) for runtime inspection and device-safety procedures.
