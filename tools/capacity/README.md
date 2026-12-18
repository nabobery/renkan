# Capacity

What a restore and a merge of a backup cost in time, heap, and disk, measured on generated libraries of
1,000 to 200,000 chapters. This is a measurement harness, not a test of behaviour: it measures only when
it is asked to, and an ordinary `./gradlew :shared:jvmTest` measures nothing.

## Prerequisites

- A vendor JDK 21, such as Eclipse Temurin, in `JAVA_HOME`. Homebrew JDKs fail the Compose desktop tasks.
- Android: `ANDROID_HOME` (or `sdk.dir` in `local.properties`) pointing at the SDK, for the emulator.
- `python3`, which summarises the results. Nothing else needs installing.

Build the device test once before measuring on a device:

```sh
./gradlew :shared:assembleAndroidDeviceTest
```

## Commands

```sh
tools/capacity/run-desktop.sh
tools/capacity/run-emulator.sh
python3 tools/capacity/summarize.py shared/build/capacity/desktop/results.jsonl
python3 tools/capacity/summarize.py shared/build/capacity/emulator/results.jsonl
```

Each script takes `RUNS`, `ENTRIES` (`scenario:Shape:chapters`, space separated) and `HEAPS` (MiB) from the
environment, and writes `results.jsonl` and, on a device, `device.txt` under `OUT`. The emulator script boots
`AVD` headless when no device is attached, installs the test APK, and leaves the emulator running; stop it
with `$ANDROID_HOME/platform-tools/adb emu kill`. Everything a run writes stays under `shared/build/capacity/`,
which nothing commits.

The emulator and the desktop are summarised in separate tables and never merged: one measures a phone's
heap and its slower storage, the other a laptop's.

## What each scenario measures

| Scenario | What it does | What it costs |
| --- | --- | --- |
| `restore` | Imports a generated backup into an empty library, with a save and a listing asked for during the write | The import's one transaction, what those competing requests wait, the first listing after the commit, a bookmark's relist, a rescan, a reopen, and both checks |
| `merge` | Imports a tenth of the same library, then compares and merges the rest | The same, plus the local chapters and the rescan of a library without them, and the comparison's own cost |
| `mergeMeasured` | The same merge, given a budget past the usual preview limits that leaves the comparison a 64 MiB allowance (`ALLOWANCE_MIB`), while the ballast keeps the real heap at the class | What a merge really costs, and whether the Java, native and PSS peaks leave headroom |
| `rollback` | Fails the write once the file cannot grow, then applies the same backup where it can | That nothing was left behind, and that the retry works |
| `cold` | Opens a library that an earlier `restore` made, in a process of its own | A cold start |
| `noCapacity` | Refuses the file before writing anything | That the refusal comes before the write |
| `overCap` | Passes the chapter cap by one | That the capacity refuses before the write |

`mergeMeasured` states `admissibleUnderCurrentAccounting: false`, because production accounting reserves
the whole budget for the preview on any class below about 508 MiB of budget. A measured merge is given a
budget past that, so its preview uses the usual limits and the comparison gets the allowance. Only the
accounting is lifted: the ballast still holds the real heap at the class, so a merge that does not fit
records `outOfMemory`.
A class above the heap the run really had is not modelled, so its Java headroom is marked `n.a.`.

The Java peak of every run is reported both raw and less the ballast, which is the part of the heap above
the run's class that the run takes and holds for its whole length.

## Gates

The summary marks each provisional gate as pass, fail or n.a. A gate holds only when every run of its group
holds it, since a gate asks what the worst run still costs. They are provisional: they say what the harness
measured, not what the app promises.

| Gate | Bound |
| --- | --- |
| Transaction, competing save, competing listing, first listing | 2000 ms |
| Bookmark relist | 1000 ms |
| Cold start, disconnected rescan | 5000 ms |
| Java headroom | `javaPeak - ballast` at most 80% of the heap class |
| Native headroom | reported, not gated |
| Passing runs | at least 5 |
