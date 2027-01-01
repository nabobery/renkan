---
name: renkan-concurrency-tests
description: Use when writing or changing tests that involve coroutines, threads, background work, StateFlow waits, latches, timeouts or a second database connection in Renkan.
---

# Renkan concurrency tests

A test waits on the **signal** that means the state it asserts. Elapsed time is never that signal. This expands rule 2 of [AGENTS.md](../../../AGENTS.md); reader-specific fakes and orderings are in [renkan-reader-invariants](../renkan-reader-invariants/SKILL.md).

## Rules

Each rule has a pair from this repository: the first line races, the second waits on a signal.

1. **Wait for the state you assert**, not an earlier one that usually comes first.
   ```kotlin
   frame.first { it.state is BackupState.Shown }                 // may still be checking
   frame.first { it.state is BackupState.Shown && it.canReview } // the state review() needs
   ```
2. **Fail fast on terminal failure.** A positive wait also watches for the failed state and reports it.
   ```kotlin
   withTimeout(10_000) { view.first { it is ReaderView.Showing } }   // a failed opening becomes a timeout
   reader.showingUnlessFailed(10.seconds)                           // fails at once with the reason shown
   ```
3. **Order events with barriers, returned jobs or `CoroutineStart.UNDISPATCHED`.** A fake that captures a scripted outcome captures it before it publishes its barrier.
   ```kotlin
   val first = scope.launch { session.close() }; delay(100)
   val first = scope.launch(start = CoroutineStart.UNDISPATCHED) { session.close() } // has begun when this returns
   ```
4. **Block on a `Gate`** (`app.renkan.testing.Gate`, in `jvmAndAndroidTest`) for a timed latch wait. A wait that runs out throws where it waited, and `open()` rethrows it on the test's thread. Call `release()` in `finally`, which opens without throwing so the rest of the cleanup runs, and `open()` once cleanup is done.
   ```kotlin
   release.await(10, TimeUnit.SECONDS)   // runs on as if released once the time is up
   release.pass(10.seconds)              // and `finally { release.release() }`, then `release.open()` after cleanup
   ```
5. **Poll only when no signal exists, and always to a deadline.** Block between checks instead of sleeping or spinning.
   ```kotlin
   while (folder.produced.get() < 1_000) Thread.sleep(1)
   assertEquals(true, withTimeoutOrNull(5_000) { select { folder.reached.onAwait { true }; job.onJoin { false } } })
   ```
6. **Use a bounded `delay` only for a negative assertion**, with a comment naming the completion signal that is missing. When a later call drains the work, assert after it instead.
   ```kotlin
   session.settle(); delay(100); session.close()
   session.settle(); session.close() // close() saves what settle() sent, so a refused save would count
   ```
7. **Find the race.** A longer timeout, a retry or a sleep makes a flaky test pass more often and still hides the defect.
8. **Quiesce before raw SQL on a live library.** The library holds one connection with no busy timeout, so a second one can find the file locked.
   ```kotlin
   rawExecute(databasePath, "ALTER TABLE reading_history RENAME TO history_away")
   controller.rawExecuteBetweenTransactions(databasePath, "ALTER TABLE reading_history RENAME TO history_away")
   ```
   To fail one statement of the library's own, use a driver at the `SQLiteDriver` boundary, as `RestoreDriver` does.
9. **Synchronize through the code under test, not its private fields.** Prefer a job the operation returns or a gate at its I/O boundary. When nothing else says an operation ended, a small `internal` property is acceptable; reflection is not.
   ```kotlin
   ReaderSession::class.java.getDeclaredField("saves")
   session.stoppedTakingSaves
   ```
10. **Read budget and memory counters after the operation's own completion signal**, such as a closed session or a joined job, never after a pause.

## Proving a fix

A fix is proven under contention, not by one green run:

- Break the protected behaviour on purpose and watch the test fail, then restore it.
- Raise `maxParallelForks` above the core count with an init script and pass a `--max-workers` at least as high, since Gradle runs no more forks than workers and `tools/gradle.sh` sets `--max-workers=2` unless given one. Load every core (`yes > /dev/null` per core), run the changed classes with `--rerun` at least 20 times, then the whole `:shared:jvmTest --rerun` 3 times. Any failure fails the fix.

## The check

CI runs `python3 .github/scripts/check_test_waits.py --github-event`, which fails on a new `Thread.sleep(`, `Thread.onSpinWait(`, timed `.await(n, unit)` whose result nothing uses, `getDeclaredField(` or `privateField(` under `shared/src/*Test/`, outside comments and strings. Existing occurrences are listed in `.github/scripts/test_waits_baseline.txt`. A line there that the tree no longer has fails, and so does a line, or a copy of one, that the baseline before the change does not have: a pull request's base branch, the branch a merge queue group merges into, or the branch before a push. Remove lines as you replace waits; never add any. Locally, run it with `--base-ref origin/main`, and its tests with `python3 -m unittest discover -s .github/scripts -p 'test_*.py'`.

The check is a text scan with known limits, so review still applies to every wait it passes. Fix a false positive in the checker, with a fixture in its tests, never by rewording the test code to get past it.
