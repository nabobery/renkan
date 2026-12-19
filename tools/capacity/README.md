# Capacity

What a restore and a merge of a backup cost in time, heap, and disk, measured on generated libraries of
1,000 to 200,000 chapters. This is a measurement harness, not a test of behaviour: it measures only when
it is asked to, and an ordinary `./gradlew :shared:jvmTest` measures nothing. The measured results and the
profile they propose are in [docs/capacity/restore-and-merge.md](../../docs/capacity/restore-and-merge.md).

## Prerequisites

- A vendor JDK 21, such as Eclipse Temurin, in `JAVA_HOME`. Homebrew JDKs fail the Compose desktop tasks.
- Android: `ANDROID_HOME` pointing at the SDK for the emulator script. It defaults to `$HOME/Library/Android/sdk` and does not read `local.properties`.
- `python3`, which summarises the results. Nothing else needs installing.

Build the device test once before measuring on a device:

```sh
./gradlew :shared:assembleAndroidDeviceTest
```

## Commands

```sh
sh tools/capacity/run-desktop.sh
sh tools/capacity/run-emulator.sh
python3 tools/capacity/summarize.py shared/build/capacity/desktop/results.jsonl
python3 tools/capacity/summarize.py shared/build/capacity/emulator/results.jsonl
```

What is measured is [matrix.txt](matrix.txt): one `scenario:Shape:chapters` entry per line, with `#`
comments, which both scripts read. Each script takes `RUNS`, `ENTRIES` (a space separated list that
replaces the matrix) and `HEAPS` (MiB) from the environment, and writes `results.jsonl` and, on a device,
`device.txt` under `OUT`. The emulator script boots `AVD` headless when no device is attached, installs the
test APK, and leaves the emulator running; stop it with `$ANDROID_HOME/platform-tools/adb emu kill`.
Everything a run writes stays under `shared/build/capacity/`, which nothing commits. Each line carries
`hostStartedAt` and `hostEndedAt`, the host's UTC times of the process that made it, so that a run's timings
can be checked against anything else the machine ran then.

The emulator and the desktop are summarised in separate tables and never merged: one measures a phone's
heap and its slower storage, the other a laptop's.

A line is only kept for the entry, heap class and run it was asked for. The emulator script clears the
app's data and its result file before every run, and records a failed line of its own when a run left none,
was stopped, or left one for another run. The desktop runner does the same through the child it started, and
writes the same shape of line for an attempt that left none: `processEnded` for a child that was killed,
timed out, crashed or printed nothing, and `setupFailed` for a cold run whose setup restore did not import
the file. A failed run is still a failure of the Gradle task, so the measurement and the failure are both
kept.

## Cold starts

A cold start opens a library that an earlier restore made, in a process of its own. Both hosts pair two
processes: one restore that keeps its library, whose line is only a precondition, and then a fresh process
that opens the kept library and whose line is the one recorded. That precondition has to have passed and to
have imported the file: a setup that was stopped, failed, or ended another way records the cold run as failed
with that reason, and no cold process is started. The kept library is removed after the pair, and a runner
removes what an earlier run that was killed left behind before it starts.

On a small class the preview limits refuse the file before it is written, so there is no library to open
cold. Where the setup restore was refused by those limits and passed, which is what that class expects, the
cold run is recorded as that same `refusedByPreviewLimits` refusal with no timing of its own.

## What each scenario measures

| Scenario | What it does | What it costs |
| --- | --- | --- |
| `restore` | Imports a generated backup into an empty library, with a save and a listing asked for during the write | The import's one transaction, what those competing requests wait, the first listing after the commit, a bookmark's relist, a rescan, a reopen, and both checks |
| `merge` | Imports a tenth of the same library, then compares and merges the rest | The merge transaction, first listing, comparison usage, local chapter setup, mixed and local-only rescans, control setup, reopen, integrity and foreign-key checks |
| `mergeMeasured` | The same merge, given a budget past the usual preview limits that leaves the comparison a 64 MiB allowance (`ALLOWANCE_MIB`), while the ballast keeps the real heap at the class | What a merge really costs, and whether the Java, native and PSS peaks leave headroom |
| `rollback` | Fails the write once the file cannot grow, then applies the same backup where it can | That nothing was left behind, and that the retry works |
| `cold` | Opens a library that an earlier `restore` made, in a process of its own | A cold start |
| `noCapacity` | Refuses the file before writing anything | That the refusal comes before the write |
| `overCap` | Passes the chapter cap by one | That the capacity refuses before the write |

The two requests asked for during an import's write are issued from inside the write, on the writing
thread, so that each is measured from where it was asked and not from where dispatch happened to start it.
The `postCommitPublication` wait ends at the first newer listing seen after commit, regardless of which request published it. It runs from the request during the write, so includes the remaining write time. Older results name this same observation `competingListing`, which the summary also accepts. A run
checks that both requests began inside the write, and fails when either began after it.

`mergeMeasured` states `usesProductionAccounting: false`. This field names the budget mode; `admitted` is true only when the requested import or merge commits. Production accounting reserves
the whole budget for the preview on any class below about 508 MiB of budget. A measured merge is given a
budget past that, so its preview uses the usual limits and the comparison gets the allowance. Only the
accounting is lifted: the ballast still holds the real heap at the class, so a merge that does not fit
records `outOfMemory` and does not pass.
If any run had less heap than the requested class, the group does not model that class and its Java headroom is marked `n.a.`.

## Outcomes

Desktop runners hold an exclusive lock in the temporary directory through cleanup and all child runs; a concurrent runner refuses before cleanup.

A run reports `passed` only when it did what its scenario claims and measured every figure its scenario
gates on. An outcome is accepted only where the scenario expects that exact outcome for that exact reason:

| Outcome | Accepted for |
| --- | --- |
| `imported` | `restore`, `cold` |
| `merged` | `merge`, `mergeMeasured` |
| `refusedByPreviewLimits` | `restore`, `cold`, `merge`, `mergeMeasured`, `rollback`, refused with `PreviewProblem.TooLarge` because of the preview limits |
| `refused` | `noCapacity`, when every ask of the capacity returned null; `overCap`, when an ask saw more chapters than the cap and was declined |
| `refusedNoMergeRoom` | `merge`, `mergeMeasured`, when the library's own reservation of the comparison bytes refuses them, which is what a small class does |
| `notApplied` | `rollback` |

Every refusal also requires that nothing was written, and that what had to refuse it did: `noCapacity`
requires an ask of the capacity that was declined, `overCap` an ask that saw more chapters than the cap, and
a comparison requires the ask that the reservation then refused. A refusal of another problem, or one given
before the capacity was asked, fails the run. A comparison that refuses is run through the library's own
window and compared rather than predicted, so its refusal and the figures around it are what the library
answered; another answer is recorded as it came and fails the run. A merge that accounting should have
refused, and that the library instead admitted, is recorded as it came and fails. `outOfMemory` is recorded
when the heap runs out, and does not pass. A refusal the scenario does not expect, an out-of-memory, a
first listing that never arrives, or a check that does not hold each fail the run, with the reason kept.

The Java peak of every run is reported both raw and less the ballast, which is the part of the heap above
the run's class that the run takes and holds for its whole length. The pages the process holds are read on
a thread of its own, since reading them stalls the 20 ms loop that reads the heap.

## Gates

The summary marks each provisional gate as pass, fail, `n.a.` or `undefined`. A gate holds only when every
run of its group holds it, since a gate asks what the worst run still costs. They are provisional: they say
what the harness measured, not what the app promises.

| Gate | Bound |
| --- | --- |
| Transaction, competing save, post-commit publication, first listing | 2000 ms |
| Bookmark relist | 1000 ms |
| Cold start, disconnected rescan | 5000 ms |
| Passing runs | at least 5 distinct runs passed, and every run that was performed passed |
| No failures | no run was killed, timed out or crashed, and none recorded a failing check |
| Java headroom | `javaPeak - ballast` at most 80% of the heap class |

A timing gate holds only when every run that passed measured its figure, where the scenario records that
figure at all; the summary keeps, per scenario, the figures a run of it records. A required figure that a
passing run does not carry fails the gate, and a gate on a figure the scenario does not measure is `n.a.`
A group the preview refused before writing, and that left no figure and no growth, is `n.a.` for every
timing gate and for `freeSpace`; `passingRuns` and `noFailures` still say whether the group did what it
claimed. Scenario names are read as the harness writes them, in lowercase, and a scenario that the summary
has no figures for is an error rather than a verdict.

`nativeHeadroom` reads `undefined`: the run reports what the native heap took, and no native budget is
defined yet, so this gate cannot qualify anything. It needs a budget from whoever owns that bound before
it can pass or fail.

## Its own tests

```sh
python3 -B -m unittest tools/capacity/test_summarize.py tools/capacity/test_runner_scripts.py
```

`-B` keeps the run from writing `tools/capacity/__pycache__/`, which nothing commits.
