# Session Summary: Long Unit-Test Bucket — Work Stealing

**Date:** 2026-12-01
**Plan / evidence:** `performance/261201-long-unit-test-shard-balancing.md`

## User Prompts
1. "Long tests, part of unit tests, takes a long time to run. Would like to see brainstorm ideas to speed things up. Wondering if increased parallization would help."
2. "implement #1" (duration-balanced shards)
3. "Is there someway we can make the sharding dynamic and self balancing rather than hard coded?"
4. "do it" (option A: self-rebalancing shard lists)
5. "Option B" (work stealing)
6. "Yes handle open item 1" (logging exception handler on `TemperatureViewHandler`'s scope)
7. "1" (keep work stealing and keep fixing order-dependent tests, rather than revert to fixed shards)

## Findings
1. Baseline Long run: 287 classes, 1,551 tests, 356 s of class time, **151 s wall** on 4 forks. For the last ~60 s only one fork was busy.
2. Cause: Gradle hands test classes to forks round-robin as it scans them and never rebalances. Raising `maxParallelForks` had already been measured not to help (`app/build.gradle.kts` comment).
3. #1 fixed duration-balanced shards: 86 s and 79 s. Each shard was predicted at 63–64 s, but per-class times swing run to run (e.g. `WidgetRefreshToastIntegrationRoboTest` 14 s vs 27 s).
4. A, self-rebalancing shard lists: noise still dominated (72–90 s, one 159 s outlier), and every rebalance changed task inputs, so the next run lost Gradle's cache. Reverted.
5. B, work stealing: the four forks finish within ~0.3–1 s of each other, and Long takes **~55–60 s**.
6. Gradle's JUnit Platform executor discovers a fork's whole batch up front, so B was built as a JUnit 4 runner instead of a Platform discovery filter. No test-framework migration was needed.
7. Because the class order now varies every run, hidden test-isolation bugs surfaced one per run. They were diagnosed by replaying a fork's class sequence (from the `LongWorkStealingSuiteN >` log prefixes) in one JVM and bisecting.

## Changes Made
1. **Work-stealing runner** (`app/src/test/java/com/weatherwidget/test/LongWorkStealingSuite.kt`):
   - `LongWorkStealingSuite1..4` run one per fork.
   - Each claims `LongDuration` classes with an atomic `createNewFile` in `build/long-test-claims/<task>/`, longest first, using the durations the previous run saved in `build/long-test-durations/` (read at run time, not a Gradle input).
   - Steps live in `internal object LongWorkStealing` so they can be tested.
2. **Gradle** (`app/build.gradle.kts`):
   - The Long task includes only the suites and drops the category filter.
   - It passes claim/durations dirs and class dirs (lazily, through a `CommandLineArgumentProvider`) and empties the claim dir in `doFirst`.
3. **Tests:** `LongWorkStealingTest` (Short) with `LongWorkStealingFixtures` covers:
   - 4 parallel claimers running each class exactly once,
   - a stale claim skipping its class,
   - candidate filtering, including an inherited category,
   - dir and jar scanning,
   - duration ordering.
4. **Production:** `TemperatureViewHandler`'s `asyncScope` has a `CoroutineExceptionHandler` that logs (`Log.e`, with a named coroutine). A failed follow-up no longer crashes the process.
5. **Test-isolation fixes:**
   - `UiTickSchedulingTest`: added `@After` that closes the DB and calls `WeatherDatabase.setIsTesting(false)`.
   - `ForecastComparisonSourceSyncRoboTest`: resets the `WeatherDatabase` singleton before and after each test.
   - `BugReportActivityRobolectricTest`:
     - resets `HeaderFitPersistLog.latest` (new `resetLatestForTest`);
     - `boundWidget()` binds without running the provider, whose async resize raced the next test's display setup (`lightZ ... Infinity`).
   - `ForecastDeduplicationBugReproTest`: each batch now has its own `nowMs`. Same-millisecond saves had shared `fetchedAt`, which is part of the primary key, so one replaced the other. Forcing equal values reproduced the failure.
   - `ObservationBackfillAttemptIntegrationTest`: setup now calls `WidgetTimedRepaintGate.gate.resetForTesting()`. A tap left by another class had made the worker defer.
6. **Docs:**
   - `arch/testing-strategy.md`: new "App Long bucket: work stealing" section (mechanism, `--tests` caveat, order-dependence, how to replay a fork's sequence).
   - The plan file has all measurements and root causes.

## Verification
1. `./scripts/staggered-tests.sh --install`: all unit tests passed, 132 of 132 emulator tests passed, installed on 3 devices, 78 s total.
2. Two more `./scripts/unit-tests.sh --fresh` runs: all passed (7,567 tests). Long took 56 s and 60 s.
3. A cached run reports every bucket as "cached" (5 s total).
4. Long tests that pass alone but fail in a full run likely mean another order-dependent bug. The replay method in `arch/testing-strategy.md` covers it.

## Not Done
- Nothing committed (not requested).
