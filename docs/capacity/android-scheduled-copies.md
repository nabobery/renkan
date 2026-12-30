# Android scheduled copy trial

Use a disposable API 30+ lab device or emulator with an empty primary Documents folder, a normal heap of at least 128 MiB and at least 128 MiB free on both volumes. Use no personal device, library or backup. The [device test](../../shared/src/androidDeviceTest/kotlin/app/renkan/backup/ScheduledCopyCapacityDeviceTest.kt) does nothing without `renkan.scheduledCopy`. It shares only test utilities and the normal-heap APK with the restore and merge trials.

## Run one trial

Follow the [build guide](../building.md), put the SDK's `aapt` on your path and set `serial` to the designated device. Both heap configurations write to the same APK path. Check the build and device before installation as in the [capacity guide](../../tools/capacity/README.md).

```sh
tools/gradle.sh --offline :shared:assembleAndroidDeviceTest -Prenkan.capacityNormalHeap=true || exit 1
apk=shared/build/outputs/apk/androidTest/shared-androidTest.apk
git rev-parse HEAD
shasum -a 256 "$apk"
adb devices -l
adb -s "${serial:?set the lab serial}" shell pm list packages app.renkan.shared.capacity
aapt dump xmltree "$apk" AndroidManifest.xml
```

Stop if any check fails. Confirm the lab serial matches, the package list is empty, `largeHeap` is false and the APK package and instrumentation target are both `app.renkan.shared.capacity`. Install once per batch.

```sh
adb -s "${serial:?}" install -t "$apk" || exit 1
```

Use a new suffix of 1–32 ASCII letters or digits for every run. Stop if either creation fails. Pick **only** the newly created folder within two minutes. Keep the screen orientation fixed while picking and the folder exclusive through the run.

```sh
trial=RenkanTrial-A01
out=shared/build/capacity/scheduled
mkdir -p "$out" && mkdir "$out/$trial" || exit 1
adb -s "${serial:?}" shell mkdir "/sdcard/Documents/$trial" || exit 1
adb -s "$serial" shell am instrument -w -r \
  -e class app.renkan.backup.ScheduledCopyCapacityDeviceTest \
  -e renkan.scheduledCopy "encrypted:100:$trial" \
  app.renkan.shared.capacity/androidx.test.runner.AndroidJUnitRunner \
  > "$out/$trial/instrumentation.txt" 2>&1 || exit 1
```

Repeat in separate instrumentation processes with `plain` and `encrypted` and 1–500 chapters, each with 20 synthetic page records. Keep the revision, APK digest, device build and raw output together. Accept a run only with all eight phase records, `"verified":true` and `OK (1 test)`. A ten-minute coroutine deadline cannot interrupt every provider call. Stop the batch on a hang, crash or partial output and record the failure. The test releases its grant and removes its private scratch data on normal unwinding. It leaves all SAF files in place. Retire the disposable environment after the batch.

## Read the evidence

Each `scheduledCopy` status carries JSON. Durations are nanoseconds and sizes are bytes. The system picker, persisted grant, primary-storage provider, SQLite and `TreeSchedule` are real. The clock, library, one-byte competing budget reservation and receipt-insert abort are synthetic. Encryption uses a fresh in-memory secret and checks the v2 envelope.

- `budgetConflict` checks refusal without advancing the last success. `snapshot` measures the reserved read alone. `snapshotWithSave` repeats it while a reading-position save queues on the same connection. This phase includes checking the snapshot and awaiting the save. `saveWaitNanos` runs from submission to entry into the write transaction. `competingSaveNanos` includes dispatch, commit and return.
- `writeAndReadBack` includes another snapshot, writing run 3, verification and retention checks. `folderScan` verifies all three from a fresh journal. Retention is two. Run 3 succeeds independently of `CleanupIncomplete` because SAF cannot conditionally delete. Final logical file lengths are in run order.
- `rollback` and `recovery` each include reading the chosen file. The test checks for an empty target after rollback, then checks the receipt, saved position and digest of all portable rows. `listingQueries` reads membership, chapters and progress only.

The sampler observes process heap, native allocation and file sizes about every 20 ms and PSS about every 250 ms. Peaks include boundary readings for memory, the schedule directory and the main database file where applicable. Only phases using SQLite report database sizes. Brief journal or WAL files can escape sampling. Missing memory readings are null. Android keeps the snapshot in memory. The 64 MiB reservation accounts for admission only.

These trial bounds establish no production limits. Provider allocation, full UI refresh, active reader pressure, other providers, manual cleanup and restart still need separate evidence. See [ADR 0022](../adr/0022-scheduled-backups-in-a-renkan-format.md).
