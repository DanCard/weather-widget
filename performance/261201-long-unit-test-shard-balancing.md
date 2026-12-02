# Long unit-test bucket: duration-balanced shards

## Evidence (2026-12-01, last `testLongDebugUnitTest` run)

- 287 classes, 1,551 tests, 356 s summed class time, **151 s wall** on 4 forks (ideal ≈ 89 s).
- Busy forks per 10 s slice: ~4.0 for 0–50 s, ~2.0 for 60–80 s, **1.0 from 90 s to 150 s**.
  The last ~60 s is one fork alone with 14 classes (`DailyViewHandlerTest`,
  `PositionDailyIconsRoboTest`, `TemperatureTouchRoutingRoboTest`, …).
- Root cause: Gradle's `maxParallelForks` hands test classes to forks round-robin in scan order and
  never rebalances, so one fork can draw a heavy cluster. More forks were measured not to help
  (`app/build.gradle.kts` comment: 4 → 8 and the 2026-10-13 reallocation).

## Change

1. `app/long-test-timings.tsv` (checked in): `seconds<TAB>class` per Long class, plus a
   `# shards: N` header.
2. `app/build.gradle.kts`: `testLongDebugUnitTest[Fresh]` becomes a lifecycle task over
   N single-fork `Test` tasks `testLongShard<i>DebugUnitTest[Fresh]`. Classes are bin-packed
   longest-first onto the lightest shard. The lightest shard after packing is the catch-all: it
   excludes the other shards' classes instead of listing its own, so a class missing from the file
   (new or renamed) still runs. Every shard keeps `includeCategories(LongDuration)`.
   Shard XML/HTML go to `test-results|reports/tests/testLongDebugUnitTest[Fresh]/shard<i>/`.
3. `scripts/unit-tests.sh`: read results recursively; Long starts at the first shard header and is
   done at the lifecycle task header; progress counts PASSED lines across shards. After a Long run,
   warn when the timings file is missing classes or lists removed ones.
4. `scripts/update-long-test-timings.py`: regenerate the file from the newest shard results.
5. Docs: `arch/testing-strategy.md`.

Total Long JVMs stay at 4 (4 shards × 1 fork), so the measured fork ceiling is unchanged.

## Verification

- Full `./scripts/unit-tests.sh --fresh`: same Long test count (1,551) as before, all pass.
- Per-shard wall times and the Long wall time, about 3 runs total; report the spread.
- Cached run reports Long as "cached"; `./scripts/unit-tests.sh Long` alone works.

## Results (2026-12-01)

| Run | Mode | Long wall | Shards (s) | Notes |
|---|---|---|---|---|
| baseline | 1 task × 4 forks | 151 s | — | one fork alone for the last 60 s |
| 1 | static shards, seed from 4-fork run | 86 s | 59 / 87 / 65 / 46 | |
| 2 | static, seed from run 1 | 79 s | 72 / 61 / 79 / 52 | packing predicted 63–64 each |
| 3 | self-balancing (A) | — | — | order-dependent failure, see below |
| 4 | self-balancing | 90 s | 90 / 51 / 76 / 49 | `WidgetRefreshToastIntegrationRoboTest` 14 s → 27 s |
| 5 | self-balancing, non-Fresh tasks | 72 s | 45 / 70 / 72 / 64 | |
| 6 | self-balancing, expected cached | 159 s | 56 / 53 / 159 / 64 | rebalance changed filters → no cache; shard 3 JVM ~4× slower on every test |

- Packing is accurate; the error is per-class run-to-run noise (polling `Thread.sleep` loops vary
  with CPU load) and is too large for timings learned from earlier runs to predict.
- Self-balancing via rewritten filters changes Test task inputs, so each rebalance defeats the next
  cached run.
- Order-dependent tests exposed by the new class order (fixed): `UiTickSchedulingTest` never cleared
  `WeatherDatabase.isTesting`; `ForecastComparisonSourceSyncRoboTest` counted rows another class
  left in the static `WeatherDatabase` singleton.
- Open: the run-6 shard-3 slowdown (uniform ~4×, cause not determined).
- Next candidate: work-stealing (option B): every shard gets all Long classes and claims each one
  atomically at run time (JUnit Platform + Vintage `PostDiscoveryFilter`). Inputs stay stable and a
  slow JVM simply claims fewer classes.

## Option B implemented: work stealing (2026-12-01)

Design changed from the JUnit Platform sketch above: Gradle's JUnit Platform executor discovers a
fork's whole batch up front, so a discovery filter would claim everything at once. The JUnit 4 path
runs classes one at a time, so the stealing lives in a JUnit 4 runner instead:

- `testLongDebugUnitTest[Fresh]` stays one Test task with 4 forks but includes only
  `LongWorkStealingSuite1..4` (one per fork). Each suite claims LongDuration classes with an atomic
  `createNewFile` in `build/long-test-claims/<task>/` (emptied in `doFirst`) and runs what it claims.
- Claim order: longest first by the previous run's durations (`build/long-test-durations/`, read at
  run time, not a task input), unknown classes first.
- Shard tasks, the timings file and its update script were removed; `unit-tests.sh` is unchanged.
- `LongWorkStealingTest` (Short): 4 parallel claimers over fixture classes run each exactly once.

| Run | Long wall | Fork busy (s) |
|---|---|---|
| Long only, nothing learned | 58 s | 56.0 / 56.1 / 56.8 / 58.8 |
| full, learned | ~54 s* | 53.4 / 53.5 / 53.7 / 54.0 |
| full, learned | ~60 s* | 58.8 / 58.9 / 58.9 / 59.8 |
| full, learned | 55 s | 54.9 / 54.9 / 55.2 / 55.4 |
| full, cached | cached | total run 5 s |

\* runs with an order-dependent failure, timings still valid.

Order-dependent tests now surface because the class order varies every run. Fixed:
- `BugReportActivityRobolectricTest`: process-wide `HeaderFitPersistLog.latest`; added
  `resetLatestForTest`.
- `TemperatureViewHandler`'s 200 ms startup follow-up (process-wide scope, no exception handler)
  fired after a test's Robolectric sandbox was gone and failed the next `runTest` in that fork with
  `UncaughtExceptionsBeforeTest`. Cancelling it after each test was not enough (2 of 4 replays still
  failed). Approved fix: the scope now has a `CoroutineExceptionHandler` that logs (`Log.e`, named
  coroutine) — a failed follow-up no longer crashes the process. Replaying the failing fork sequence:
  6 of 6 passed, the handler logged the stray failure once.

- `ForecastDeduplicationBugReproTest`: three saves defaulted `nowMs` to the clock; two in the same
  millisecond share `fetchedAt`, part of the forecasts primary key, and the second replaced the first
  (3 rows expected, 2). Each batch now has its own `nowMs`; forcing equal ones reproduces the failure.
- `ObservationBackfillAttemptIntegrationTest`: a tap another class recorded in the process-wide
  `WidgetTimedRepaintGate` made the worker defer (`busy_at_start`) and return success; setup now
  calls `resetForTesting()`.
- `BugReportActivityRobolectricTest` (display): `createWidget()` ran the provider, whose async resize
  render outlived its test and raced the next test's display setup (`lightZ ... Infinity`). Its three
  tests now only bind the widget (`boundWidget`), which they all needed.

Final gate (`staggered-tests.sh --install`): all passed, installed on 3 devices, 78 s total; two more
fresh unit runs green (Long 56 s and 60 s).
