# Capacity

What a restore and a merge of a backup cost in time, heap, and disk, measured on generated libraries of
1,000 to 200,000 chapters. This is a measurement harness, not a test of behaviour: it measures only when
it is asked to, and an ordinary `./gradlew :shared:jvmTest` measures nothing. The measured results and the
profile they propose are in [docs/capacity/restore-and-merge.md](../../docs/capacity/restore-and-merge.md).

## Prerequisites

- A vendor JDK 21, such as Eclipse Temurin, in `JAVA_HOME`. Homebrew JDKs fail the Compose desktop tasks.
- Android: `ANDROID_HOME` pointing at the SDK for the emulator script. It defaults to `$HOME/Library/Android/sdk` and does not read `local.properties`.
- `python3`, which summarises the results. Nothing else needs installing.

Build the default device test before measuring on an emulator. For a phone, use the
[normal-heap build](#normal-heap-android-runs).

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
`device.txt` under `OUT`. The emulator script boots the virtual device named by `AVD` (default `renkan_capacity`;
create one with that name or set `AVD=<name>`) headless when no emulator is attached. With several
emulators, set `ANDROID_SERIAL` to the intended `emulator-<port>`. The script checks the APK package
with the SDK's `aapt`, installs it on that emulator and prints the command to stop it afterwards.
Everything a run writes stays under `shared/build/capacity/`, which nothing commits. Each line carries
`hostStartedAt` and `hostEndedAt`, the host's UTC times of the process that made it, so that a run's timings
can be checked against anything else the machine ran then.

The emulator and desktop have separate tables. Both use the host's storage.

A line is only kept for the entry, heap class and run it was asked for. The emulator script clears the
app's data and its result file before every run, and records a failed line of its own when a run left none,
was stopped, or left one for another run. The desktop runner does the same through the child it started, and
writes the same shape of line for an attempt that left none: `processEnded` for a child that was killed,
timed out, crashed or printed nothing, and `setupFailed` for a cold run whose setup restore did not import
the file. A failed run is still a failure of the Gradle task, so the measurement and the failure are both
kept.

## Normal-heap Android runs

Use only a designated disposable test device. Before collecting evidence, verify the build reports
background memory failures as `outOfMemory`. Record the revision, APK digest, model, Android version,
storage and thermal state. Pick a unique batch name for each device, build and test condition. Keep
serial numbers out of reports. A normal heap alone says nothing about whether the device is physical.

Build with the switch below. Both builds use the same output path. Check the package name before
installing and rebuild without the switch for the emulator or the full device suite.

```sh
./gradlew :shared:assembleAndroidDeviceTest -Prenkan.capacityNormalHeap=true || exit 1
apk=shared/build/outputs/apk/androidTest/shared-androidTest.apk
package=app.renkan.shared.capacity
adb="$ANDROID_HOME/platform-tools/adb"
git rev-parse HEAD
shasum -a 256 "$apk"
"$adb" devices -l
"$adb" -s "${serial:?set the designated test serial}" shell pm list packages "$package"
```

Run `aapt dump xmltree "$apk" AndroidManifest.xml` from your SDK build tools. Check that
`largeHeap` is false and both the package and instrumentation target are `app.renkan.shared.capacity`.
Check that the package list is empty and the serial matches the designated device.
Stop if any check fails. Start a fresh batch and run one restore.

Measure with the harness in front and the screen on, as a person would restore. Each run of a
batch starts the test's `ForegroundActivity`, which keeps the screen on, and fails if that activity
leaves the resumed state before the run ends. It refuses to start while the screen is off or the
phone is locked, so unlock the phone first. Keep it from locking with `svc power stayon usb` while
it charges over USB. Record `settings get global stay_on_while_plugged_in` first and put that value
back afterwards. `-e renkan.capacityForeground false` leaves the activity out, for a control run only.

Measure only while the phone is otherwise quiet. Before each attempt, check that `dumpsys power`
reports `mWakefulness=Awake`, that `dumpsys window` reports `isKeyguardShowing=false`, and that the
phone's CPU was at most about 15% busy over 3 s, from two readings of the first line of `/proc/stat`.
Stop if the phone locks or disconnects. On the phone measured, runs while its CPU was busy with
other work took up to 14 times as long. Before each batch, record the battery level and charging
state from `dumpsys battery`, the thermal status from `dumpsys thermalservice` and the free space on
`/data`. Pause below 15% battery. Stop at thermal status 3 or above.

Each result line records, under `scheduling`, the test process's cgroups, `oom_score_adj` and
importance at the start and end of the run. A foreground run should read `top-app` and importance 100.
To confirm from the host during a run, read `/proc/<pid>/cgroup` for the test package's process and
`dumpsys activity processes app.renkan.shared.capacity`. Read nothing of other packages beyond the
name of the top activity.

```sh
batch=lab-a-01
out=shared/build/capacity/$batch
mkdir -p shared/build/capacity
mkdir "$out" || exit 1
"$adb" -s "$serial" shell settings get global stay_on_while_plugged_in >"$out/stay-on-before.txt"
"$adb" -s "$serial" shell svc power stayon usb
"$adb" -s "$serial" install -t "$apk" || exit 1
entry=restore:Uniform:1000
run=1
"$adb" -s "$serial" shell am instrument -w -r \
    -e class app.renkan.capacity.CapacityDeviceTest \
    -e renkan.capacityBatch "$batch" -e renkan.capacityRun "$run" -e renkan.capacity "$entry" \
    "$package/androidx.test.runner.AndroidJUnitRunner" >"$out/$entry-$run.log" 2>&1
```

Repeat only the instrumentation command. Change `entry` and `run` for each attempt.
Cover the restore and merge rows of [matrix.txt](matrix.txt) at 1,000 and 20,000 chapters,
five runs each. Keep every log. Stop on a crash, missing result path or missing `OK (1 test)`.
Record the attempt as a failure even if Android killed the process before it wrote a line.
Pull the cumulative file once per batch, using the path printed as `capacityResult`. Afterwards, put
the stay-on setting back, for example with
`"$adb" -s "$serial" shell settings put global stay_on_while_plugged_in "$(cat "$out/stay-on-before.txt")"`.

```sh
"$adb" -s "$serial" pull "/sdcard/Android/data/$package/files/capacity-result.jsonl" "$out/results.jsonl"
python3 -B tools/capacity/summarize.py "$out/results.jsonl"
```

Match each log to one result by entry and run. A missing line, inaccessible file or failed
instrumentation disqualifies the batch even if the remaining lines pass. The summary sees only
the file. It rejects mixed batches, adjusted heaps and passing runs missing Java, native or PSS
peaks. The three share columns show the maxima among passing runs.

This APK refuses heap overrides and requires the runtime maximum to match the regular memory
class. That leaves zero bytes for ballast. The harness still budgets 112/192 of the class for
the experiment. The Android app currently subtracts 48 MiB of reader input and 32 MiB of other
heap for preview. At 128 MiB those calculations leave 74.7 and 48 MiB respectively.

## Profiling SQLite

Use a separate batch for diagnostics. The opt-in probe loads a test-only SQLite extension through
[BundledSQLiteDriver.addExtension](https://developer.android.com/reference/kotlin/androidx/sqlite/driver/bundled/BundledSQLiteDriver).
It uses the API table supplied by the bundled engine, without linking a system SQLite. The extension
reads [SQLITE_DBSTATUS_CACHE_USED](https://sqlite.org/c3ref/c_dbstatus_options.html) from the handle
executing the query. SQLite reports approximate current heap bytes across that connection's pager
caches and supplies no high-water mark. A configured cache size, database size, process PSS and native
heap are different measures. Never add these overlapping readings or infer a native reserve from them.

Use a C compiler and upstream SQLite development headers (3.30 or later, including `sqlite3ext.h`).
On macOS the SDK headers disable extension loading. For example, with Homebrew SQLite installed,
run these commands from the repository root with the JDK and SDK set as above.

```sh
export SQLITE_INCLUDE="$(brew --prefix sqlite)/include"
sh tools/capacity/build-cache.sh desktop
RENKAN_CAPACITY_SQLITE=true tools/gradle.sh :shared:jvmTest --rerun \
    --tests 'app.renkan.capacity.CapacityHarnessTest.sqliteProfilesOnlyTheRequestedWriteAndItsListing' \
    --tests 'app.renkan.capacity.CapacityObservationTest'
RENKAN_CAPACITY_SQLITE=true RUNS=1 HEAPS=512 OUT=shared/build/capacity/profile \
    ENTRIES='restore:Uniform:20000 merge:Uniform:20000' sh tools/capacity/run-desktop.sh
python3 -B tools/capacity/summarize.py shared/build/capacity/profile/results.jsonl
```

Use a fresh output directory for each batch. Repeat without `RENKAN_CAPACITY_SQLITE` in another
directory for ordinary timings. Profile only restore and merge. Rebuild the extension after a clean
or a change to its source. Build the diagnostic APK for **arm64-v8a** with the Android NDK, for example

```sh
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.1.12297006"
sh tools/capacity/build-cache.sh android
tools/gradle.sh :shared:assembleAndroidDeviceTest -Prenkan.capacityNormalHeap=true -Prenkan.capacitySqlite=true
```

Verify the APK contains `lib/arm64-v8a/librenkan_cache.so`. Follow the normal-heap safeguards above
using this APK and a new batch, adding `-e renkan.capacitySqlite true` to the instrumentation command.
Check each pulled line for `sqliteProfile`. An ordinary APK lacks the extension. A load failure or a
missing sample invalidates that diagnostic attempt. Keep its log. Do not reuse a batch for a second APK.

The driver samples synchronously before the first statement in the write, every 512 statements
thereafter and before COMMIT. It repeats this from the first post-commit `LibraryDisplay.members`
query through that read's COMMIT. It identifies the query by its ordering clause. This captures the
listing read even when a competing save runs first. It excludes opening the database, the merge's
setup import, subsequent listings, the control database and separate integrity checks. Each maximum
is the largest sample observed. Short spikes within statements can be missed.

Statement times are wall times for prepare and step calls inside the write, grouped by the two
chapter inserts and everything else. Counts include every step, including the final one after a
RETURNING row. BEGIN and COMMIT time just their steps. Other time is the rest of the transaction,
including binding, reading rows, closing statements, Kotlin work, scheduling and probe overhead.
Neither step time nor COMMIT alone measures physical disk I/O. The summary prints each profile
separately, omits gate verdicts for diagnostic runs and rejects pooling them with ordinary timings.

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
| `restore` | Imports a generated backup into an empty library, with a category save, a reading-place save and a listing asked for during the write | The import's one transaction, what those competing requests wait, the first listing after the commit, a bookmark's relist, a rescan, a reopen, and both checks |
| `merge` | Imports a tenth of the same library, then compares and merges the rest, with a reading-place save asked for during the write | The merge transaction, what the reading-place save waits, first listing, comparison usage, both shares, the merge reservation peak, local chapter setup, mixed and local-only rescans, control setup, reopen, integrity and foreign-key checks |
| `rollback` | Fails the write once the file cannot grow, then applies the same backup where it can | That nothing was left behind, and that the retry works |
| `cold` | Opens a library that an earlier `restore` made, in a process of its own | A cold start |
| `noCapacity` | Refuses the file before writing anything | That the refusal comes before the write |
| `overCap` | Passes the chapter cap by one | That the capacity refuses before the write |

The requests asked for during an import's write are issued from inside the write, on the writing
thread, so that each is measured from where it was asked and not from where dispatch happened to start it.
`competingSave` is a proxy: it makes a category and waits until the listing shows it. `readingPlaceSave`
times the save a reader makes, `LibraryDatabase.saveReadingPosition`, from the ask until its own write
returns. A merge saves a place in the first of its local chapters and checks that it was stored. A fresh
restore writes into an empty library, so the same save waits its turn and then finds no chapter, and the run
checks that it found none.
The `postCommitPublication` wait ends at the first newer listing seen after commit, regardless of which request published it. It runs from the request during the write, so includes the remaining write time. Older results name this same observation `competingListing`, which the summary also accepts. A run
checks that every request began inside the write, and fails when one began after it.

Every run states the two shares of its budget: `previewShareBytes`, which the decoded file and a fresh
restore reserve from, and `mergeShareBytes`, which the comparisons of a merge reserve from. A run that
offers no merge has the whole budget as its preview share and `0` as its merge share. `admitted` is true
only when the requested import or merge commits. `mergeReservedPeakBytes` is the most the merge share held
at once, read from the library's own budget rather than sampled, and the kept bytes of a comparison are not
reported: nothing outside it reads them today.
If any run had less heap than the requested class, the group does not model that class and its Java headroom is marked `n.a.`.

## Outcomes

Desktop runners hold an exclusive lock in the temporary directory through cleanup and all child runs; a concurrent runner refuses before cleanup.

A run reports `passed` only when it did what its scenario claims and measured every figure its scenario
gates on. An outcome is accepted only where the scenario expects that exact outcome for that exact reason:

| Outcome | Accepted for |
| --- | --- |
| `imported` | `restore`, `cold` |
| `merged` | `merge` |
| `refusedByPreviewLimits` | `restore`, `cold`, `merge`, `rollback`, refused with `PreviewProblem.TooLarge` because of the preview limits |
| `refused` | `noCapacity`, when every ask of the capacity returned null; `overCap`, when an ask saw more chapters than the cap and was declined |
| `notApplied` | `rollback` |

Every refusal also requires that nothing was written, and that what had to refuse it did: `noCapacity`
requires an ask of the capacity that was declined, and `overCap` an ask that saw more chapters than the cap.
A refusal of another problem, or one given before the capacity was asked, fails the run. A merge reserves
from a share of its own, so no merge scenario expects a refusal: a merge the library refuses at any step is
recorded with the problem it named and fails the run. `outOfMemory` is recorded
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
| Transaction, competing save (a proxy), reading-place save, post-commit publication, first listing | 2000 ms |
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
